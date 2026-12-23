package io.legado.app.web.mcp

import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import java.security.SecureRandom

/**
 * Raw download summary exposed by `pack_import_prepare`:
 * `download:{initialHost,finalHost,bytes(十进制字符串),sha256}`.
 *
 * `sha256` is the SHA-256 of the downloaded/decoded bytes (`sha256sum` style),
 * not the framework content-tree digest (`contentSha256`).
 */
internal data class McpImportDownloadSummary(
    val initialHost: String?,
    val finalHost: String?,
    val bytes: Long,
    val sha256: String,
)

internal data class McpImportRequirements(
    val trustConfirmation: Boolean,
    val networkOpenApproval: Boolean,
    val upgradeConfirmation: Boolean,
)

internal data class McpImportCleanupRedCard(
    val previewId: String,
    val atEpochMs: Long,
    val message: String,
)

/**
 * One pending MCP import preview.
 *
 * It internally binds the original prepare token, content hash, permission
 * hash, pre-install ref and session. [importPreview] is deliberately private
 * and never rendered by [toString]: `ImportPreview.toString()` contains the
 * raw prepare token (`PackLifecycle.kt:86`), which must never be serialized
 * into tool responses, logs or diagnostics.
 */
internal class McpImportPreviewEntry(
    val previewId: String,
    val sessionId: String,
    private val importPreview: ImportPreview,
    val download: McpImportDownloadSummary,
    val oldPackRef: PackRef?,
    val enabledOnCommit: Boolean,
    val requirements: McpImportRequirements,
    val risks: List<String>,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
) {
    val manifest: PackManifest get() = importPreview.manifest
    val packId: PackId get() = importPreview.manifest.id
    val contentSha256: String get() = importPreview.contentSha256.value
    val permissionHash: String get() = importPreview.permissionHash

    /** Passed back to the host manager only; never serialized or logged. */
    internal val previewToken: String get() = importPreview.token

    override fun toString(): String =
        "McpImportPreviewEntry(previewId=$previewId, packId=${importPreview.manifest.id.value})"
}

internal sealed interface McpImportTakeResult {
    /** Active, same-session, unexpired entry (for peek: still active; for claim/take: removed). */
    class Taken(val entry: McpImportPreviewEntry) : McpImportTakeResult

    /** Entry was expired and removed by this call; [entry] is returned for staging cleanup. */
    class Expired(val entry: McpImportPreviewEntry) : McpImportTakeResult

    /** Entry exists and is unexpired but belongs to another session; it was not removed. */
    class ForeignActive(val entry: McpImportPreviewEntry) : McpImportTakeResult

    /** Same session already discarded this preview id (idempotent repeat). */
    data object AlreadyDiscarded : McpImportTakeResult

    data object NotFound : McpImportTakeResult
}

internal sealed interface McpImportCapacityResult {
    data object Available : McpImportCapacityResult
    data class Rejected(val reason: String) : McpImportCapacityResult
}

/**
 * In-memory preview table for the three-step MCP import tools.
 *
 * Limits (方案 §3.5 导入管理器):
 * * at most 2 uncommitted previews per session and 8 per service;
 * * TTL 5 minutes from prepare;
 * * random opaque preview ids (24 random bytes -> 48 lower-case hex chars, ≤64
 *   bytes), bound to the invoking session id.
 *
 * There is no timer, scheduler, thread or background scan: expiration and
 * disconnected-session release happen lazily when the next preview operation
 * calls [removeExpired] / [removeSessionsAbsent] / [releaseSession]. Callers
 * perform host staging cleanup (`PackManager.discardImport`) for every removed
 * entry; cleanup failures are recorded as red cards via
 * [recordCleanupFailure] and never silently dropped.
 *
 * Thread-safety: all state is guarded by one private monitor. Callers must
 * perform `suspend` host cleanup outside this class.
 */
internal class McpImportPreviewStore(
    private val clock: () -> Long = { System.currentTimeMillis() },
    val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxPerSession: Int = DEFAULT_MAX_PER_SESSION,
    private val maxTotal: Int = DEFAULT_MAX_TOTAL,
    private val idGenerator: () -> String = { McpImportPreviewStore.generatePreviewId() },
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
        require(maxPerSession > 0) { "maxPerSession must be positive" }
        require(maxTotal > 0) { "maxTotal must be positive" }
    }

    private val lock = Any()
    private val active = LinkedHashMap<String, McpImportPreviewEntry>()
    private val discarded = LinkedHashMap<String, LinkedHashSet<String>>()
    private val redCards = ArrayDeque<McpImportCleanupRedCard>()

    fun now(): Long = clock()

    fun activeCount(): Int = synchronized(lock) { active.size }

    fun sessionActiveCount(sessionId: String): Int = synchronized(lock) {
        active.values.count { it.sessionId == sessionId }
    }

    fun findActive(previewId: String): McpImportPreviewEntry? = synchronized(lock) { active[previewId] }

    /** Generates a fresh opaque preview id that does not collide with retained entries/tombstones. */
    fun newPreviewId(): String = synchronized(lock) {
        var candidate = idGenerator()
        var attempts = 0
        while (!isUsableIdLocked(candidate)) {
            attempts += 1
            candidate = if (attempts < ID_ATTEMPTS) idGenerator() else generatePreviewId()
        }
        candidate
    }

    private fun isUsableIdLocked(candidate: String): Boolean =
        candidate.isNotEmpty() &&
            candidate.toByteArray(Charsets.UTF_8).size <= MAX_PREVIEW_ID_BYTES &&
            candidate !in active &&
            discarded.values.none { candidate in it }

    fun checkCapacity(sessionId: String): McpImportCapacityResult = synchronized(lock) {
        val sessionCount = active.values.count { it.sessionId == sessionId }
        when {
            sessionCount >= maxPerSession ->
                McpImportCapacityResult.Rejected(REASON_SESSION_LIMIT)

            active.size >= maxTotal ->
                McpImportCapacityResult.Rejected(REASON_SERVICE_LIMIT)

            else -> McpImportCapacityResult.Available
        }
    }

    fun add(entry: McpImportPreviewEntry): McpImportCapacityResult = synchronized(lock) {
        if (!isUsableIdLocked(entry.previewId)) {
            return@synchronized McpImportCapacityResult.Rejected(REASON_ID_UNAVAILABLE)
        }
        val sessionCount = active.values.count { it.sessionId == entry.sessionId }
        if (sessionCount >= maxPerSession) {
            return@synchronized McpImportCapacityResult.Rejected(REASON_SESSION_LIMIT)
        }
        if (active.size >= maxTotal) {
            return@synchronized McpImportCapacityResult.Rejected(REASON_SERVICE_LIMIT)
        }
        active[entry.previewId] = entry
        McpImportCapacityResult.Available
    }

    fun removeActive(previewId: String): McpImportPreviewEntry? = synchronized(lock) {
        active.remove(previewId)
    }

    /**
     * Removes entries whose TTL has elapsed and returns them to the caller for
     * host staging cleanup. [exceptPreviewId] lets discard/commit handle their
     * own target explicitly (so expiry and cleanup failures can be reported
     * accurately for that preview).
     */
    fun removeExpired(
        now: Long = clock(),
        exceptPreviewId: String? = null,
    ): List<McpImportPreviewEntry> = synchronized(lock) {
        val removed = ArrayList<McpImportPreviewEntry>()
        val iterator = active.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.previewId == exceptPreviewId) continue
            if (now >= entry.expiresAtEpochMs) {
                iterator.remove()
                removed += entry
            }
        }
        removed
    }

    /**
     * Removes entries belonging to sessions that are no longer present (lazy
     * disconnect cleanup, no background monitor). [present] is evaluated
     * outside the store lock.
     */
    fun removeSessionsAbsent(
        present: (String) -> Boolean,
        exceptPreviewId: String? = null,
    ): List<McpImportPreviewEntry> {
        val sessions = synchronized(lock) {
            (active.values.map { it.sessionId } + discarded.keys).toSet()
        }
        if (sessions.isEmpty()) return emptyList()
        val absent = sessions.filterTo(HashSet()) { session -> !present(session) }
        if (absent.isEmpty()) return emptyList()
        return synchronized(lock) {
            val removed = ArrayList<McpImportPreviewEntry>()
            val keptSessions = HashSet<String>()
            val iterator = active.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.sessionId in absent && entry.previewId != exceptPreviewId) {
                    iterator.remove()
                    removed += entry
                } else if (entry.sessionId in absent) {
                    keptSessions += entry.sessionId
                }
            }
            (absent - keptSessions).forEach { discarded.remove(it) }
            removed
        }
    }

    /**
     * Explicit session release (disconnect / server close hook): removes all
     * active previews and same-session tombstones for [sessionId] and returns
     * the removed entries for host staging cleanup.
     */
    fun releaseSession(sessionId: String): List<McpImportPreviewEntry> = synchronized(lock) {
        val removed = active.values.filter { it.sessionId == sessionId }
        removed.forEach { active.remove(it.previewId) }
        discarded.remove(sessionId)
        removed
    }

    /**
     * Non-consuming lookup for commit: validates session/expiry before the
     * caller checks hashes and confirmations (so a mismatch keeps the preview
     * retryable, matching `DefaultPackManager`'s grant retry semantics).
     */
    fun peekForCommit(
        sessionId: String,
        previewId: String,
        now: Long = clock(),
    ): McpImportTakeResult = synchronized(lock) {
        val entry = active[previewId]
        if (entry == null) {
            return@synchronized if (isDiscardedLocked(sessionId, previewId)) {
                McpImportTakeResult.AlreadyDiscarded
            } else {
                McpImportTakeResult.NotFound
            }
        }
        if (now >= entry.expiresAtEpochMs) {
            active.remove(previewId)
            return@synchronized McpImportTakeResult.Expired(entry)
        }
        if (entry.sessionId != sessionId) {
            return@synchronized McpImportTakeResult.ForeignActive(entry)
        }
        McpImportTakeResult.Taken(entry)
    }

    /**
     * Atomically consumes a preview for commit right before the host
     * `commitImport` call. Only one caller can win; a second concurrent claim
     * sees the entry removed and returns [McpImportTakeResult.NotFound].
     */
    fun claimForCommit(
        sessionId: String,
        previewId: String,
        now: Long = clock(),
    ): McpImportTakeResult = synchronized(lock) {
        val entry = active[previewId]
        if (entry == null) {
            return@synchronized if (isDiscardedLocked(sessionId, previewId)) {
                McpImportTakeResult.AlreadyDiscarded
            } else {
                McpImportTakeResult.NotFound
            }
        }
        if (now >= entry.expiresAtEpochMs) {
            active.remove(previewId)
            return@synchronized McpImportTakeResult.Expired(entry)
        }
        if (entry.sessionId != sessionId) {
            return@synchronized McpImportTakeResult.ForeignActive(entry)
        }
        active.remove(previewId)
        McpImportTakeResult.Taken(entry)
    }

    /**
     * Atomically consumes a same-session active preview for discard and writes
     * a same-session tombstone so a repeated discard answers `discarded=false`.
     * Foreign, expired and unknown ids are distinguished for the caller.
     */
    fun takeForDiscard(
        sessionId: String,
        previewId: String,
        now: Long = clock(),
    ): McpImportTakeResult = synchronized(lock) {
        val entry = active[previewId]
        if (entry == null) {
            return@synchronized if (isDiscardedLocked(sessionId, previewId)) {
                McpImportTakeResult.AlreadyDiscarded
            } else {
                McpImportTakeResult.NotFound
            }
        }
        if (now >= entry.expiresAtEpochMs) {
            active.remove(previewId)
            return@synchronized McpImportTakeResult.Expired(entry)
        }
        if (entry.sessionId != sessionId) {
            return@synchronized McpImportTakeResult.ForeignActive(entry)
        }
        active.remove(previewId)
        addTombstoneLocked(sessionId, previewId)
        McpImportTakeResult.Taken(entry)
    }

    private fun isDiscardedLocked(sessionId: String, previewId: String): Boolean =
        discarded[sessionId]?.contains(previewId) == true

    private fun addTombstoneLocked(sessionId: String, previewId: String) {
        if (sessionId !in discarded && discarded.size >= TOMBSTONE_SESSIONS) {
            val oldest = discarded.keys.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
        }
        val ids = discarded.getOrPut(sessionId) { LinkedHashSet() }
        if (previewId !in ids && ids.size >= TOMBSTONES_PER_SESSION) {
            val oldest = ids.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            }
        }
        ids.add(previewId)
    }

    /** Bounded red-card record; failure messages must not carry raw tokens. */
    fun recordCleanupFailure(
        previewId: String,
        message: String,
        atEpochMs: Long = clock(),
    ) {
        synchronized(lock) {
            redCards.addLast(McpImportCleanupRedCard(previewId, atEpochMs, message))
            while (redCards.size > MAX_RED_CARDS) {
                redCards.removeFirst()
            }
        }
    }

    fun cleanupRedCards(): List<McpImportCleanupRedCard> = synchronized(lock) {
        redCards.toList()
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 5L * 60L * 1000L
        const val DEFAULT_MAX_PER_SESSION: Int = 2
        const val DEFAULT_MAX_TOTAL: Int = 8
        const val MAX_PREVIEW_ID_BYTES: Int = 64

        const val REASON_SESSION_LIMIT: String = "PREVIEW_SESSION_LIMIT"
        const val REASON_SERVICE_LIMIT: String = "PREVIEW_SERVICE_LIMIT"
        const val REASON_ID_UNAVAILABLE: String = "PREVIEW_ID_UNAVAILABLE"

        private const val TOMBSTONE_SESSIONS = 64
        private const val TOMBSTONES_PER_SESSION = 32
        private const val MAX_RED_CARDS = 32
        private const val PREVIEW_ID_RANDOM_BYTES = 24
        private const val ID_ATTEMPTS = 8
        private const val HEX_ALPHABET = "0123456789abcdef"

        private val RANDOM = SecureRandom()

        /** Random opaque id: 24 random bytes -> 48 lower-case hex chars (≤64 bytes). */
        fun generatePreviewId(): String {
            val bytes = ByteArray(PREVIEW_ID_RANDOM_BYTES)
            RANDOM.nextBytes(bytes)
            return buildString(bytes.size * 2) {
                bytes.forEach { byte ->
                    val value = byte.toInt() and 0xff
                    append(HEX_ALPHABET[value ushr 4])
                    append(HEX_ALPHABET[value and 0x0f])
                }
            }
        }
    }
}
