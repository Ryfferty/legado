package io.legado.app.web.mcp

import io.legado.app.constant.AppLog
import io.legado.app.constant.AppLogEventListener
import io.legado.app.help.CrashHandler
import io.legado.app.help.CrashEventListener
import io.legado.app.help.http.HttpLogRecord
import io.legado.app.help.http.HttpLogRecordListener
import io.legado.app.help.http.HttpLogStore
import io.legado.app.help.http.httpHostFromUrl
import io.legado.app.help.pack.PackHost
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackDiagnosticListener
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotificationParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val MCP_APP_EVENTS_LOGGER = "legado.app_events"

internal val MCP_EVENT_TOPICS: List<String> = listOf("app_log", "http", "crash", "pack")

internal val MCP_EVENT_TOPIC_SET: Set<String> = MCP_EVENT_TOPICS.toSet()

internal fun interface McpEventSender {
    suspend fun send(sessionId: String, notification: LoggingMessageNotification): Boolean
}

/**
 * Production sender backed by the shared MCP [Server] session registry.
 * Missing sessions and send failures return false; the caller turns failures
 * into a slow-consumer gap without blocking producers.
 */
internal class McpServerEventSender(private val server: Server) : McpEventSender {
    override suspend fun send(
        sessionId: String,
        notification: LoggingMessageNotification,
    ): Boolean {
        if (!server.sessions.containsKey(sessionId)) return false
        return try {
            server.sendLoggingMessage(sessionId, notification)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Where the broker gets its live `pack` events from (Batch 9, O4 / W3-I).
 *
 * [attach] registers [listener] on the pack framework's diagnostic event tap
 * and returns the callback that removes exactly that registration (by
 * identity; calling it again is a no-op). The listener is invoked
 * synchronously on the thread that recorded the event (a pack worker), so
 * the broker treats it as a non-blocking, best-effort producer path.
 *
 * Injectable so JVM tests can observe attach/detach without the host; the
 * production wiring passes [McpHostPackTapRegistrar].
 */
internal fun interface McpPackTapRegistrar {
    fun attach(listener: PackDiagnosticListener): () -> Unit
}

/**
 * Production registrar: routes the broker's pack listener through
 * [PackHost.addPackEventListener], the host's non-constructing registry. The
 * registration never resolves or initializes the pack manager: while no
 * manager is resolved it is only recorded, and it is attached to the manager
 * automatically once one exists.
 */
internal object McpHostPackTapRegistrar : McpPackTapRegistrar {
    override fun attach(listener: PackDiagnosticListener): () -> Unit =
        PackHost.addPackEventListener(listener)
}

internal data class AppEventsPage(
    val events: List<JsonObject>,
    val nextCursor: String,
    val hasMore: Boolean,
)

internal data class EventSubscriptionInfo(
    val subscriptionId: String,
    val processEpoch: String,
    val cursor: String,
    val expiresAtEpochMs: Long,
    val topics: List<String>,
)

/**
 * Process-memory event broker behind subscribe_app_events /
 * unsubscribe_app_events / get_app_events.
 *
 * * No subscriptions -> no listeners attached, no ring recording, no timer.
 * * Per session max 2 subscriptions, whole service max 16; TTL 5..300s
 *   (validated by the tool layer) never refreshes the idle tracker.
 * * Bounded replay ring (1000 events / 2 MiB) and per-subscription queue
 *   (64 events); every event is redacted before byte budgets are applied and
 *   is <= 16 KiB serialized.
 * * Each subscription has an independent sender coroutine; a send attempt is
 *   capped at 500 ms and never runs on the logging/package-worker thread.
 * * Slow consumers drop the oldest queued events and receive a `gap`
 *   notification (reason `slow-consumer`) before the next delivered event.
 * * The live `pack` topic is fed by the pack framework's diagnostic event tap
 *   (Batch 9, O4 / W3-I). The tap is registered through [McpPackTapRegistrar]
 *   only while at least one active subscription includes `pack`, and is
 *   removed — by identity, never touching another owner's registration — as
 *   soon as the last such subscription goes away. With no `pack` subscriber
 *   nothing is registered, recorded or sent for pack events. The tap runs on
 *   a pack worker thread and never waits for the broker lock: an event that
 *   finds the lock busy is handed off to the next lock owner (see
 *   [publishPackEvent]).
 */
internal class McpEventBroker(
    private val sender: McpEventSender? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val sessionPresent: (String) -> Boolean = { true },
    private val processEpoch: String = McpProcessEpoch.current,
    private val sendTimeoutMs: Long = 500L,
    private val maxPerSession: Int = 2,
    private val maxTotal: Int = 16,
    private val queueCapacity: Int = 64,
    private val ringMaxEvents: Int = 1000,
    private val ringMaxBytes: Int = 2 * 1024 * 1024,
    private val maxEventBytes: Int = 16 * 1024,
    private val expireScheduler: Boolean = true,
    private val ttlDelay: suspend (Long) -> Unit = { delay(it) },
    /**
     * Source of live `pack` events. `null` (the JVM-test default) means the
     * broker never registers a pack tap; production passes
     * [McpHostPackTapRegistrar].
     */
    private val packTapRegistrar: McpPackTapRegistrar? = null,
) {

    private class Subscription(
        val id: String,
        val sessionId: String,
        val topics: Set<String>,
        val packId: String?,
        val expiresAtEpochMs: Long,
    ) {
        val queue = ArrayDeque<JsonObject>()
        var dropped: Int = 0
        var closed: Boolean = false
        val signal = Channel<Unit>(Channel.CONFLATED)
        @Volatile
        var senderJob: Job? = null
        @Volatile
        var expiryJob: Job? = null
    }

    private class StoredEvent(
        val seq: Long,
        val topic: String,
        val packId: String?,
        val json: JsonObject,
        val bytes: Int,
    )

    /** One pack event waiting for the next lock owner (already projected). */
    private class PackHandoffEvent(
        val type: String,
        val payload: JsonObject,
        val packId: String?,
        val atEpochMs: Long,
    )

    private sealed interface Delivery {
        data object Closed : Delivery
        data object Empty : Delivery
        data class Gap(val dropped: Int) : Delivery
        data class Event(val event: JsonObject) : Delivery
    }

    private data class ParsedCursor(
        val epoch: String,
        val seq: Long,
    )

    private val lock = ReentrantLock()
    private val subscriptions = LinkedHashMap<String, Subscription>()
    private val sessions = LinkedHashMap<String, LinkedHashSet<String>>()
    private val tombstones = LinkedHashMap<String, LinkedHashSet<String>>()
    private val ring = ArrayDeque<StoredEvent>()
    private var ringBytes = 0
    private var lastSeq = 0L
    private var crashReplayClaimed = false
    private var listenersAttached = false

    private val appLogListener = AppLogEventListener { atEpochMs, message, throwable ->
        publishAppLog(atEpochMs, message, throwable)
    }
    private val httpRecordListener = HttpLogRecordListener { record ->
        publishHttpRecord(record)
    }
    private val crashListener = CrashEventListener { id, atEpochMs, summary ->
        publishCrashRecorded(id, atEpochMs, summary)
    }

    /**
     * Live pack events (Batch 9, O4 / W3-I). Registered on the pack
     * framework's diagnostic tap only while a `pack` subscriber exists. It
     * runs synchronously on the thread that recorded the event (a pack
     * worker), so it must never wait for the broker lock and nothing it does
     * may throw back into the pack call.
     */
    private val packTapListener = PackDiagnosticListener { event ->
        runCatching { publishPackEvent(event, waitForLock = false) }
    }

    /** Detach callback of the registered pack tap; null while it is not registered. */
    private var packTapDetach: (() -> Unit)? = null

    /**
     * Pack events that arrived while another thread held [lock] (Batch 9,
     * O4). The pack tap never waits for the lock, so it hands such an event
     * over to whoever takes the lock next; that owner publishes the queue in
     * arrival order before anything newer. The queue is bounded — see
     * [MAX_PACK_HANDOFF_EVENTS] — and is normally drained within one lock
     * hold, because a subscription's sender loop takes the lock right after
     * every delivery. Lock-free for the producer; [packHandoffSize] and
     * [packHandoffDropped] are maintained by the producers.
     */
    private val packHandoff = ConcurrentLinkedQueue<PackHandoffEvent>()
    private val packHandoffSize = AtomicInteger()
    private val packHandoffDropped = AtomicInteger()

    // -----------------------------------------------------------------------
    // Subscriptions and reading
    // -----------------------------------------------------------------------

    fun subscribe(
        sessionId: String,
        topics: List<String>,
        packId: String?,
        after: String?,
        ttlSec: Int,
    ): McpResult<EventSubscriptionInfo> {
        val topicSet = topics.toSet()
        if (topicSet.isEmpty() || topicSet.size != topics.size || topicSet.any { it !in MCP_EVENT_TOPIC_SET }) {
            return McpResult.Failure(
                McpFailure(
                    McpDiagnosticCodes.INVALID_REQUEST,
                    "topics 必须为 1..4 个不重复的合法主题",
                    "invalid-topics",
                ),
            )
        }
        if (packId != null && "pack" !in topicSet) {
            return McpResult.Failure(
                McpFailure(
                    McpDiagnosticCodes.INVALID_REQUEST,
                    "packId 仅在 topics 包含 pack 时合法",
                    "pack-id-without-pack-topic",
                ),
            )
        }
        if (ttlSec < 5 || ttlSec > 300) {
            return McpResult.Failure(
                McpFailure(
                    McpDiagnosticCodes.INVALID_REQUEST,
                    "ttlSec 必须在 5..300 之间",
                    "invalid-ttl",
                ),
            )
        }
        val now = clock()
        var failure: McpFailure? = null
        var created: Subscription? = null
        var cursor = ""
        var replayEvents: List<JsonObject> = emptyList()
        lock.withLock {
            // Handed-off pack events enter the ring first so a replay from
            // `after` and the new cursor cover them.
            drainPackHandoffLocked()
            expireDueLocked(now)
            val sessionActive = sessions[sessionId]?.count { subscriptions[it]?.closed == false } ?: 0
            if (sessionActive >= maxPerSession || subscriptions.size >= maxTotal) {
                failure = McpFailure(
                    McpDiagnosticCodes.SUBSCRIPTION_LIMIT,
                    "订阅数已达上限（每会话 $maxPerSession，全服务 $maxTotal）",
                    "subscription-limit",
                    "请先取消已有订阅或缩短保留时间后重试",
                )
                return@withLock
            }
            var afterSeq: Long? = null
            if (after != null) {
                val parsed = parseCursor(after)
                if (parsed == null) {
                    failure = McpFailure(
                        McpDiagnosticCodes.INVALID_REQUEST,
                        "游标格式非法",
                        "invalid-cursor",
                    )
                    return@withLock
                }
                if (parsed.epoch != processEpoch || !isCursorValidLocked(parsed.seq)) {
                    failure = cursorExpiredFailure()
                    return@withLock
                }
                afterSeq = parsed.seq
            }
            val id = newSubscriptionIdLocked()
            val expiresAt = now + ttlSec * 1000L
            val subscription = Subscription(
                id = id,
                sessionId = sessionId,
                topics = topicSet,
                packId = packId,
                expiresAtEpochMs = expiresAt,
            )
            subscriptions[id] = subscription
            sessions.getOrPut(sessionId) { LinkedHashSet() }.add(id)
            cursor = encodeCursor(lastSeq)
            if (afterSeq != null) {
                val fromSeq = afterSeq
                replayEvents = ring
                    .filter { it.seq > fromSeq && matchesFilter(it, topicSet, packId) }
                    .map { it.json }
            }
            replayEvents.forEach { enqueueLocked(subscription, it) }
            attachListenersLocked()
            syncPackTapLocked()
            created = subscription
        }
        val subscription = created ?: return McpResult.Failure(
            failure ?: McpFailure(
                McpDiagnosticCodes.INTERNAL,
                "无法创建订阅",
                "subscribe-failed",
            ),
        )
        val expiryJob = if (expireScheduler) {
            scope.launch {
                try {
                    while (true) {
                        val remaining = subscription.expiresAtEpochMs - clock()
                        if (remaining <= 0L) break
                        ttlDelay(remaining)
                    }
                    expireSubscription(subscription.id)
                } catch (_: CancellationException) {
                    // Cancelled by unsubscribe/close.
                }
            }
        } else {
            null
        }
        val senderJob = scope.launch { runSender(subscription) }
        lock.withLock {
            if (subscription.closed) {
                // Unsubscribed/closed while the jobs were being launched.
                runCatching { expiryJob?.cancel() }
                runCatching { senderJob.cancel() }
            } else {
                subscription.expiryJob = expiryJob
                subscription.senderJob = senderJob
            }
        }
        return McpResult.Ok(
            EventSubscriptionInfo(
                subscriptionId = subscription.id,
                processEpoch = processEpoch,
                cursor = cursor,
                expiresAtEpochMs = subscription.expiresAtEpochMs,
                topics = topics.toList(),
            ),
        )
    }

    fun unsubscribe(sessionId: String, subscriptionId: String): McpResult<Boolean> {
        lock.withLock {
            expireDueLocked(clock())
            val subscription = subscriptions[subscriptionId]
            if (subscription == null) {
                if (tombstones[sessionId]?.contains(subscriptionId) == true) {
                    return McpResult.Ok(false)
                }
                return McpResult.Failure(
                    McpFailure(
                        McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
                        "未找到订阅",
                        "subscription-not-found",
                    ),
                )
            }
            if (subscription.sessionId != sessionId) {
                return McpResult.Failure(
                    McpFailure(
                        McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
                        "未找到订阅",
                        "subscription-not-found",
                    ),
                )
            }
            removeSubscriptionLocked(subscription, recordTombstone = true)
            return McpResult.Ok(true)
        }
    }

    fun getAppEvents(
        after: String?,
        topics: List<String>?,
        packId: String?,
        limit: Int,
    ): McpResult<AppEventsPage> {
        val topicSet = (topics ?: MCP_EVENT_TOPICS).toSet()
        if (topicSet.isEmpty() || topicSet.size != (topics ?: MCP_EVENT_TOPICS).size ||
            topicSet.any { it !in MCP_EVENT_TOPIC_SET }
        ) {
            return McpResult.Failure(
                McpFailure(
                    McpDiagnosticCodes.INVALID_REQUEST,
                    "topics 必须为 1..4 个不重复的合法主题",
                    "invalid-topics",
                ),
            )
        }
        if (packId != null && "pack" !in topicSet) {
            return McpResult.Failure(
                McpFailure(
                    McpDiagnosticCodes.INVALID_REQUEST,
                    "packId 仅在 topics 包含 pack 时合法",
                    "pack-id-without-pack-topic",
                ),
            )
        }
        lock.withLock {
            // Reads see the pack events that were handed off to the next
            // lock owner before anything else.
            drainPackHandoffLocked()
            expireDueLocked(clock())
            var afterSeq: Long? = null
            if (after != null) {
                val parsed = parseCursor(after)
                    ?: return McpResult.Failure(
                        McpFailure(
                            McpDiagnosticCodes.INVALID_REQUEST,
                            "游标格式非法",
                            "invalid-cursor",
                        ),
                    )
                if (parsed.epoch != processEpoch || !isCursorValidLocked(parsed.seq)) {
                    return McpResult.Failure(cursorExpiredFailure())
                }
                afterSeq = parsed.seq
            }
            val tailSeq = ring.lastOrNull()?.seq ?: lastSeq
            val filtered = ring.filter { matchesFilter(it, topicSet, packId) }
            if (afterSeq == null) {
                val page = if (filtered.size > limit) filtered.takeLast(limit) else filtered
                val hasMore = filtered.size > limit
                return McpResult.Ok(
                    AppEventsPage(
                        events = page.map { it.json },
                        nextCursor = encodeCursor(tailSeq),
                        hasMore = hasMore,
                    ),
                )
            }
            val candidates = filtered.filter { it.seq > afterSeq }
            val page = candidates.take(limit)
            val hasMore = candidates.size > limit
            val nextSeq = if (hasMore) page.last().seq else maxOf(tailSeq, afterSeq)
            return McpResult.Ok(
                AppEventsPage(
                    events = page.map { it.json },
                    nextCursor = encodeCursor(nextSeq),
                    hasMore = hasMore,
                ),
            )
        }
    }

    // -----------------------------------------------------------------------
    // Lifecycle / resource release
    // -----------------------------------------------------------------------

    fun expireDue() {
        lock.withLock { expireDueLocked(clock()) }
    }

    fun closeSession(sessionId: String) {
        lock.withLock {
            val ids = sessions.remove(sessionId)
            ids?.toList()?.forEach { id ->
                subscriptions[id]?.let { removeSubscriptionLocked(it, recordTombstone = false) }
            }
            tombstones.remove(sessionId)
            if (subscriptions.isEmpty()) detachListenersLocked()
        }
    }

    fun closeAll() {
        lock.withLock {
            subscriptions.values.toList().forEach { removeSubscriptionLocked(it, recordTombstone = false) }
            sessions.clear()
            tombstones.clear()
            detachListenersLocked()
            syncPackTapLocked()
            clearPackHandoffLocked()
            ring.clear()
            ringBytes = 0
            // lastSeq stays monotonic: sequence numbers are never reused within
            // a process, so a pre-close cursor either stays a valid boundary
            // (new events start at lastSeq + 1, nothing skipped) or reports
            // CURSOR_EXPIRED; it can never revive and skip newer events.
            crashReplayClaimed = false
        }
    }

    /** First crash-topic subscription may replay existing crash summaries once. */
    fun claimCrashReplay(): Boolean = lock.withLock {
        if (crashReplayClaimed) {
            false
        } else {
            crashReplayClaimed = true
            true
        }
    }

    /** Releases a crash replay claim when the claiming subscription received nothing. */
    fun releaseCrashReplayClaim() {
        lock.withLock { crashReplayClaimed = false }
    }

    fun activeSubscriptionCount(): Int = lock.withLock { subscriptions.size }

    fun currentProcessEpoch(): String = processEpoch

    // -----------------------------------------------------------------------
    // Producer entry points (listener / integration hooks)
    // -----------------------------------------------------------------------

    fun publishAppLog(atEpochMs: Long, message: String, throwable: Throwable?): Boolean {
        if (!hasSubscriber("app_log", null)) return false
        val payload = buildLogPayload(atEpochMs, message, throwable)
        return lock.withLock {
            publishLocked("app_log", "app_log", payload, null, atEpochMs)
        }
    }

    fun publishHttpRecord(record: HttpLogRecord): Boolean {
        if (!hasSubscriber("http", null)) return false
        val payload = buildHttpPayload(record)
        return lock.withLock {
            publishLocked("http", "http", payload, null, record.time)
        }
    }

    /**
     * Crash-path entry: uses tryLock only and returns immediately, never
     * opens network/SSE, scans files or reads package state. A contended
     * lock drops the event (best-effort).
     */
    fun publishCrashRecorded(id: String, atEpochMs: Long, rawSummary: String): Boolean {
        // Crash path must never block: tryLock only, drop under contention.
        if (!lock.tryLock()) return false
        return try {
            if (!subscriptions.values.any { matchesTopic(it, "crash", null) }) {
                return false
            }
            val payload = buildCrashPayload(id, "recorded", rawSummary, false)
            publishLocked("crash", "crash", payload, null, atEpochMs)
        } catch (_: Throwable) {
            false
        } finally {
            lock.unlock()
        }
    }

    /**
     * Publishes one pack diagnostic event (Batch 9, O4). The payload is the
     * same whitelisted projection `get_pack_events` returns; `details` are
     * never passed through.
     *
     * [waitForLock] selects how the broker lock is taken:
     * * `true` — direct callers: wait for the lock, like every other producer
     *   entry point.
     * * `false` — the pack tap, which runs on a pack worker thread: [tryLock]
     *   only, so the worker is never delayed. When the lock is held by someone
     *   else the event is *handed off*: it is queued and the next owner of
     *   lock (a sender loop, a reader or the next producer) publishes it
     *   before anything newer, so the order of events is kept and nothing is
     *   lost. Only a full hand-off queue drops an event, and that drop is
     *   reported to the pack subscribers as a gap. Nothing is sent on the
     *   calling thread and no exception escapes into the pack call.
     *
     * Returns true when the event was published into the ring or queued for
     * hand-off, false when no subscription matches it (or it was dropped).
     */
    fun publishPackEvent(event: DiagnosticEvent, waitForLock: Boolean = true): Boolean {
        val projected = McpPackEventProjector.project(event)
        val packId = projected.pack?.id
        val type = if (projected.kind == "network") "pack.network" else "pack.diagnostic"
        val payload = projected.toJson()
        if (waitForLock) {
            if (!hasSubscriber("pack", packId)) return false
            return lock.withLock {
                drainPackHandoffLocked()
                publishLocked("pack", type, payload, packId, projected.atEpochMs)
            }
        }
        if (!lock.tryLock()) return offerPackHandoff(type, payload, packId, projected.atEpochMs)
        return try {
            drainPackHandoffLocked()
            publishLocked("pack", type, payload, packId, projected.atEpochMs)
        } catch (_: Throwable) {
            false
        } finally {
            lock.unlock()
        }
    }

    /** Never waits: queues the event for the next lock owner, or drops it when the queue is full. */
    private fun offerPackHandoff(
        type: String,
        payload: JsonObject,
        packId: String?,
        atEpochMs: Long,
    ): Boolean {
        if (packHandoffSize.incrementAndGet() > MAX_PACK_HANDOFF_EVENTS) {
            packHandoffSize.decrementAndGet()
            packHandoffDropped.incrementAndGet()
            return false
        }
        packHandoff.add(PackHandoffEvent(type, payload, packId, atEpochMs))
        // The lock holder may have released it meanwhile: publish the queue
        // now instead of leaving it for whoever takes the lock next. Still a
        // single non-blocking attempt.
        if (lock.tryLock()) {
            try {
                drainPackHandoffLocked()
            } finally {
                lock.unlock()
            }
        }
        return true
    }

    /**
     * Publishes the handed-off pack events in arrival order. Requires
     * [lock]; the events a lock owner publishes afterwards are therefore
     * newer than everything drained here.
     */
    private fun drainPackHandoffLocked() {
        if (packHandoffSize.get() == 0) return
        var drained = 0
        while (true) {
            val next = packHandoff.poll() ?: break
            packHandoffSize.decrementAndGet()
            publishLocked("pack", next.type, next.payload, next.packId, next.atEpochMs)
            // Bounded work per lock hold; a sender loop drains the rest next.
            if (++drained >= MAX_PACK_HANDOFF_EVENTS) break
        }
        // Events dropped because the hand-off queue was full are reported to
        // every pack subscriber as a gap (best-effort, like slow-consumer drops).
        val dropped = packHandoffDropped.getAndSet(0)
        if (dropped > 0) {
            subscriptions.values
                .filter { !it.closed && "pack" in it.topics }
                .forEach { subscription ->
                    subscription.dropped += dropped
                    subscription.signal.trySend(Unit)
                }
        }
    }

    /** Forgets every handed-off pack event (service close); requires [lock]. */
    private fun clearPackHandoffLocked() {
        packHandoff.clear()
        packHandoffSize.set(0)
        packHandoffDropped.set(0)
    }

    /**
     * Publishes replayed crash summaries. Returns false when nothing could be
     * delivered to [subscriptionId] (or to any crash subscriber when null), so
     * the caller can release the one-time replay claim instead of consuming it
     * without delivery.
     */
    fun publishCrashReplays(items: List<CrashReplayItem>, subscriptionId: String? = null): Boolean {
        if (items.isEmpty()) {
            return lock.withLock {
                subscriptionId == null || isCrashTargetLocked(subscriptionId)
            }
        }
        var delivered = false
        for (item in items) {
            val payload = buildCrashPayload(item.id, "replayed", item.summary, item.truncated)
            val atEpochMs = item.atEpochMs ?: clock()
            val published = lock.withLock {
                if (subscriptionId != null && !isCrashTargetLocked(subscriptionId)) {
                    return@withLock false
                }
                publishLocked("crash", "crash", payload, null, atEpochMs)
            }
            if (published) {
                delivered = true
            } else if (!delivered) {
                return false
            } else {
                break
            }
        }
        return delivered
    }

    private fun isCrashTargetLocked(subscriptionId: String): Boolean {
        expireDueLocked(clock())
        val subscription = subscriptions[subscriptionId] ?: return false
        if (subscription.closed) return false
        return "crash" in subscription.topics
    }

    // -----------------------------------------------------------------------
    // Internal state (all *Locked functions require lock)
    // -----------------------------------------------------------------------

    private fun hasSubscriber(topic: String, packId: String?): Boolean {
        lock.withLock {
            if (subscriptions.isEmpty()) return false
            expireDueLocked(clock())
            return subscriptions.values.any { matchesTopic(it, topic, packId) }
        }
    }

    private fun matchesTopic(subscription: Subscription, topic: String, packId: String?): Boolean {
        if (subscription.closed || topic !in subscription.topics) return false
        if (topic == "pack" && subscription.packId != null) {
            return subscription.packId == packId
        }
        return true
    }

    private fun matchesFilter(stored: StoredEvent, topics: Set<String>, packId: String?): Boolean {
        if (stored.topic !in topics) return false
        if (stored.topic == "pack" && packId != null && stored.packId != packId) return false
        return true
    }

    private fun attachListenersLocked() {
        if (listenersAttached) return
        listenersAttached = true
        AppLog.eventListener = appLogListener
        HttpLogStore.recordListener = httpRecordListener
        CrashHandler.crashEventListener = crashListener
    }

    private fun detachListenersLocked() {
        if (!listenersAttached) return
        listenersAttached = false
        if (AppLog.eventListener === appLogListener) AppLog.eventListener = null
        if (HttpLogStore.recordListener === httpRecordListener) HttpLogStore.recordListener = null
        if (CrashHandler.crashEventListener === crashListener) CrashHandler.crashEventListener = null
    }

    private fun expireDueLocked(now: Long) {
        if (subscriptions.isEmpty()) return
        val expired = subscriptions.values.filter { it.expiresAtEpochMs <= now }
        expired.forEach { removeSubscriptionLocked(it, recordTombstone = false) }
        if (subscriptions.isEmpty()) detachListenersLocked()
    }

    private fun expireSubscription(id: String) {
        lock.withLock {
            val subscription = subscriptions[id] ?: return
            if (subscription.expiresAtEpochMs <= clock()) {
                removeSubscriptionLocked(subscription, recordTombstone = false)
                if (subscriptions.isEmpty()) detachListenersLocked()
            }
        }
    }

    private fun removeSubscriptionLocked(subscription: Subscription, recordTombstone: Boolean) {
        if (subscription.closed) return
        subscription.closed = true
        subscriptions.remove(subscription.id)
        val sessionSet = sessions[subscription.sessionId]
        if (sessionSet != null) {
            sessionSet.remove(subscription.id)
            if (sessionSet.isEmpty()) sessions.remove(subscription.sessionId)
        }
        if (recordTombstone) {
            addTombstoneLocked(subscription.sessionId, subscription.id)
        }
        runCatching { subscription.signal.close() }
        runCatching { subscription.senderJob?.cancel() }
        runCatching { subscription.expiryJob?.cancel() }
        if (subscriptions.isEmpty()) detachListenersLocked()
        syncPackTapLocked()
    }

    /**
     * Keeps the pack tap registered exactly while at least one active
     * subscription includes the `pack` topic (Batch 9, O4 / W3-I). Requires
     * [lock].
     *
     * Registration and removal go through [McpPackTapRegistrar] under the
     * broker lock, so two concurrent subscriptions cannot register twice and
     * a removal always takes back this broker's own registration (by
     * identity). A registrar failure leaves the tap unregistered and never
     * affects subscriptions or producers. With no registrar or no `pack`
     * subscriber this is a no-op: nothing is registered, recorded or sent.
     */
    private fun syncPackTapLocked() {
        val registrar = packTapRegistrar ?: return
        val wanted = subscriptions.values.any { !it.closed && "pack" in it.topics }
        if (wanted == (packTapDetach != null)) return
        if (wanted) {
            packTapDetach = runCatching { registrar.attach(packTapListener) }.getOrNull()
        } else {
            val detach = packTapDetach ?: return
            packTapDetach = null
            runCatching(detach)
        }
    }

    private fun addTombstoneLocked(sessionId: String, subscriptionId: String) {
        if (tombstones.size >= MAX_TOMBSTONE_SESSIONS && sessionId !in tombstones) {
            tombstones.remove(tombstones.keys.first())
        }
        val set = tombstones.getOrPut(sessionId) { LinkedHashSet() }
        if (set.size >= MAX_TOMBSTONES_PER_SESSION) {
            set.remove(set.first())
        }
        set.add(subscriptionId)
    }

    private fun newSubscriptionIdLocked(): String {
        while (true) {
            val candidate = "sub_" + UUID.randomUUID().toString().replace("-", "")
            if (candidate !in subscriptions) return candidate
        }
    }

    private fun encodeCursor(seq: Long): String = "v1:$processEpoch:$seq"

    private fun parseCursor(raw: String): ParsedCursor? {
        if (raw.length > 128) return null
        val prefix = "v1:"
        if (!raw.startsWith(prefix)) return null
        val rest = raw.substring(prefix.length)
        val separator = rest.indexOf(':')
        if (separator <= 0 || separator >= rest.length - 1) return null
        val epoch = rest.substring(0, separator)
        val seqText = rest.substring(separator + 1)
        if (!DECIMAL.matches(seqText)) return null
        val seq = seqText.toLongOrNull() ?: return null
        return ParsedCursor(epoch, seq)
    }

    private fun isCursorValidLocked(seq: Long): Boolean {
        if (seq < 0L || seq > lastSeq) return false
        if (seq == lastSeq) return true
        if (ring.isEmpty()) return false
        val earliest = ring.first().seq
        return seq >= earliest - 1
    }

    private fun cursorExpiredFailure(): McpFailure = McpFailure(
        code = McpDiagnosticCodes.CURSOR_EXPIRED,
        message = "事件游标已过期或来自其他进程",
        reason = "cursor-expired",
        guidance = "请重新调用 get_app_events（不带 after）获取当前尾部游标后再继续；不会静默跳过丢失事件",
    )

    private fun enqueueLocked(subscription: Subscription, event: JsonObject) {
        if (subscription.closed) return
        subscription.queue.addLast(event)
        while (subscription.queue.size > queueCapacity) {
            subscription.queue.removeFirst()
            subscription.dropped++
        }
        subscription.signal.trySend(Unit)
    }

    private fun publishLocked(
        topic: String,
        type: String,
        payload: JsonObject,
        packId: String?,
        atEpochMs: Long,
    ): Boolean {
        expireDueLocked(clock())
        val matching = subscriptions.values.filter { matchesTopic(it, topic, packId) }
        if (matching.isEmpty()) return false
        var adjusted = payload
        var eventJson = buildEventJson(lastSeq + 1, topic, type, atEpochMs, adjusted)
        var bytes = utf8Size(eventJson.toString())
        var attempts = 0
        while (bytes > maxEventBytes && attempts < 12) {
            val shrunk = shrinkPayload(adjusted) ?: return false
            adjusted = shrunk
            eventJson = buildEventJson(lastSeq + 1, topic, type, atEpochMs, adjusted)
            bytes = utf8Size(eventJson.toString())
            attempts++
        }
        if (bytes > maxEventBytes) return false
        val seq = lastSeq + 1
        lastSeq = seq
        ring.addLast(StoredEvent(seq, topic, packId, eventJson, bytes))
        ringBytes += bytes
        while (ring.size > ringMaxEvents || ringBytes > ringMaxBytes) {
            val removed = ring.removeFirst()
            ringBytes -= removed.bytes
        }
        matching.forEach { enqueueLocked(it, eventJson) }
        return true
    }

    private fun buildEventJson(
        seq: Long,
        topic: String,
        type: String,
        atEpochMs: Long,
        payload: JsonObject,
    ): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("processEpoch", processEpoch)
        put("seq", seq.toString())
        put("atEpochMs", atEpochMs)
        put("topic", topic)
        put("type", type)
        put("payload", payload)
    }

    private fun buildLogPayload(
        atEpochMs: Long,
        message: String,
        throwable: Throwable?,
    ): JsonObject {
        val (boundedMessage, messageTruncated) = McpDiagnosticRedaction.redactAndTruncate(
            message,
            EVENT_LOG_FIELD_BYTES,
        )
        val errorType = throwable?.javaClass?.name?.let { name ->
            McpDiagnosticRedaction.redactAndTruncate(name, 256).first.takeIf { it.isNotEmpty() }
        }
        var stack: String? = null
        var stackTruncated = false
        if (throwable != null) {
            val rawStack = runCatching { throwable.stackTraceToString() }.getOrNull()
            if (rawStack != null) {
                val cut = McpDiagnosticRedaction.redactAndTruncate(rawStack, EVENT_LOG_FIELD_BYTES)
                stack = cut.first.takeIf { it.isNotEmpty() }
                stackTruncated = cut.second
            }
        }
        return buildJsonObject {
            put("atEpochMs", atEpochMs)
            put("message", boundedMessage)
            put("errorType", errorType?.let { JsonPrimitive(it) } ?: JsonNull)
            put("stack", stack?.let { JsonPrimitive(it) } ?: JsonNull)
            put("truncated", messageTruncated || stackTruncated)
        }
    }

    private fun buildHttpPayload(record: HttpLogRecord): JsonObject {
        val method = record.method.trim()
            .filter { it.code in 0x21..0x7e }
            .let { McpDiagnosticRedaction.truncateUtf8(it, 16).first }
            .ifEmpty { "UNKNOWN" }
        val host = McpDiagnosticRedaction.sanitizeHost(httpHostFromUrl(record.url)) ?: "unknown"
        val status = record.statusCode.takeIf { it > 0 }
        val durationMs = record.duration.takeIf { it >= 0L }
        val errorType = record.error?.let { error ->
            McpDiagnosticRedaction.redactAndTruncate(error, 128).first.takeIf { it.isNotEmpty() }
        }
        return buildJsonObject {
            put("recordId", record.id.toString())
            put("method", method)
            put("host", host)
            put("status", status?.let { JsonPrimitive(it) } ?: JsonNull)
            put("durationMs", durationMs?.let { JsonPrimitive(it) } ?: JsonNull)
            put("errorType", errorType?.let { JsonPrimitive(it) } ?: JsonNull)
            put("stack", "global-okhttp")
            put("redacted", true)
        }
    }

    private fun buildCrashPayload(
        id: String,
        phase: String,
        rawSummary: String,
        alreadyTruncated: Boolean,
    ): JsonObject {
        val safeId = McpDiagnosticRedaction.redactAndTruncate(id, McpCrashReader.MAX_ID_LENGTH).first
            .takeIf { isValidCrashId(it) } ?: "crash"
        val (summary, summaryTruncated) = McpDiagnosticRedaction.redactAndTruncate(
            rawSummary,
            CRASH_SUMMARY_BYTES,
        )
        return buildJsonObject {
            put("id", safeId)
            put("phase", phase)
            put("summary", summary.ifBlank { "crash report" })
            put("truncated", alreadyTruncated || summaryTruncated)
        }
    }

    private fun shrinkPayload(payload: JsonObject): JsonObject? {
        val candidates = listOf("message", "stack", "summary", "path")
        var bestKey: String? = null
        var bestBytes = 0
        for (key in candidates) {
            val element = payload[key] as? JsonPrimitive ?: continue
            if (!element.isString) continue
            val size = utf8Size(element.content)
            if (size > bestBytes) {
                bestBytes = size
                bestKey = key
            }
        }
        val targetKey = bestKey ?: return null
        val original = (payload[targetKey] as? JsonPrimitive)?.content ?: return null
        if (original.isEmpty()) return null
        val (bounded, _) = McpDiagnosticRedaction.truncateUtf8(
            original,
            (utf8Size(original) / 2).coerceAtLeast(1),
        )
        return buildJsonObject {
            payload.forEach { (key, value) ->
                when (key) {
                    targetKey -> put(key, bounded)
                    "truncated" -> put(key, true)
                    else -> put(key, value)
                }
            }
        }
    }

    private fun buildEventData(subscriptionId: String, event: JsonObject): JsonObject =
        buildJsonObject {
            put("schemaVersion", 1)
            put("subscriptionId", subscriptionId)
            put("event", event)
            put("gap", JsonNull)
        }

    private fun buildGapData(subscriptionId: String, dropped: Int): JsonObject =
        buildJsonObject {
            put("schemaVersion", 1)
            put("subscriptionId", subscriptionId)
            put("event", JsonNull)
            put(
                "gap",
                buildJsonObject {
                    put("dropped", dropped)
                    put("reason", "slow-consumer")
                },
            )
        }

    // -----------------------------------------------------------------------
    // Sender loop
    // -----------------------------------------------------------------------

    private suspend fun runSender(subscription: Subscription) {
        try {
            while (true) {
                val delivery = lock.withLock {
                    // Pack events handed off by producers that found the lock
                    // busy are published first, in arrival order.
                    drainPackHandoffLocked()
                    if (subscription.closed) return@withLock Delivery.Closed
                    if (clock() >= subscription.expiresAtEpochMs) {
                        removeSubscriptionLocked(subscription, recordTombstone = false)
                        if (subscriptions.isEmpty()) detachListenersLocked()
                        return@withLock Delivery.Closed
                    }
                    if (!sessionPresentSafe(subscription.sessionId)) {
                        removeSubscriptionLocked(subscription, recordTombstone = false)
                        if (subscriptions.isEmpty()) detachListenersLocked()
                        return@withLock Delivery.Closed
                    }
                    when {
                        subscription.dropped > 0 && subscription.queue.isNotEmpty() -> {
                            val dropped = subscription.dropped
                            subscription.dropped = 0
                            Delivery.Gap(dropped)
                        }

                        subscription.queue.isNotEmpty() ->
                            Delivery.Event(subscription.queue.removeFirst())

                        else -> Delivery.Empty
                    }
                }
                when (delivery) {
                    Delivery.Closed -> return
                    Delivery.Empty -> {
                        // A pack event may have been handed off between the
                        // drain inside the lock and its release by a sender
                        // that then parks; drain it now rather than parking
                        // on an event nobody else will publish.
                        if (packHandoffSize.get() != 0) continue
                        val result = subscription.signal.receiveCatching()
                        if (result.isClosed) return
                    }

                    is Delivery.Gap -> {
                        // On a failed gap send, do not tight-loop; the next
                        // queued event or reconnect will report a new gap.
                        sendWithTimeout(
                            subscription.sessionId,
                            buildGapData(subscription.id, delivery.dropped),
                        )
                    }

                    is Delivery.Event -> {
                        val delivered = sendWithTimeout(
                            subscription.sessionId,
                            buildEventData(subscription.id, delivery.event),
                        )
                        if (!delivered) {
                            lock.withLock {
                                if (!subscription.closed) subscription.dropped += 1
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Sender failures never propagate to producers, but the dead
            // subscription is released instead of lingering until TTL.
            runCatching {
                lock.withLock {
                    removeSubscriptionLocked(subscription, recordTombstone = false)
                }
            }
        }
    }

    private suspend fun sendWithTimeout(sessionId: String, data: JsonObject): Boolean {
        val notification = LoggingMessageNotification(
            LoggingMessageNotificationParams(
                level = LoggingLevel.Info,
                data = data,
                logger = MCP_APP_EVENTS_LOGGER,
            ),
        )
        val currentSender = sender ?: return false
        return try {
            withTimeoutOrNull(sendTimeoutMs) { currentSender.send(sessionId, notification) } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    private fun sessionPresentSafe(sessionId: String): Boolean = try {
        sessionPresent(sessionId)
    } catch (_: Throwable) {
        false
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private companion object {
        const val EVENT_LOG_FIELD_BYTES = 8 * 1024
        const val CRASH_SUMMARY_BYTES = 512
        const val MAX_TOMBSTONE_SESSIONS = 64
        const val MAX_TOMBSTONES_PER_SESSION = 32

        /**
         * Upper bound of pack events waiting for the next lock owner. Each is
         * already projected and bounded by [maxEventBytes]; the queue is
         * drained within one lock hold, so this is only a safety net.
         */
        const val MAX_PACK_HANDOFF_EVENTS = 256
        val DECIMAL = Regex("^(0|[1-9][0-9]*)$")
    }
}
