package io.legado.app.web.mcp

import io.legado.app.constant.AppLog
import io.legado.app.help.CrashHandler
import io.legado.app.help.http.HttpLogRecord
import io.legado.app.help.http.HttpLogStore
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * W4-A independent counterexample suite for the event broker and observation
 * tools (方案 §3.4 / §5 / §7.2):
 *
 * - exact 64-event subscription queue boundary + overflow gap ordering;
 * - real default 500 ms send timeout non-blocking producer + drop accounting;
 * - 1000-event ring and 2 MiB ring byte boundaries with exact eviction/cursor;
 * - cursor expiry across epochs/future/evicted/foreign boundaries;
 * - tool-level limit 200 / hasMore / nextCursor, topic & packId validation;
 * - per-session 2 / service 16 limits, TTL release, ownership concealment;
 * - redaction before 16 KiB truncation; no-subscription zero work;
 * - idle tracker untouched; closeSession/closeAll monotonic seq & isolation.
 */
class McpEventSlowConsumerCounterexampleTest {

    // ------------------------------------------------------------------
    // 1. Queue capacity 64 boundary + overflow drops oldest exactly once
    // ------------------------------------------------------------------

    @Test
    fun queueBoundaryAt64DoesNotDropAndOverflowDropsOldestOnceWithGap() = runBlocking {
        val entered1 = CompletableDeferred<Unit>()
        val gate1 = CompletableDeferred<Unit>()
        val entered2 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        val sender = ProbeSender { index, _ ->
            if (index == 1) {
                entered1.complete(Unit)
                gate1.await()
            }
            if (index == 66) {
                entered2.complete(Unit)
                gate2.await()
            }
            true
        }
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-q64",
            sendTimeoutMs = 5_000L,
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            // Block the sender on event 1, then fill exactly 64 queued events (2..65).
            assertTrue(broker.publishAppLog(1L, "m1", null))
            withTimeout(3_000L) { entered1.await() }
            for (index in 2..65) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            gate1.complete(Unit)
            sender.awaitCount(65, 6_000L)
            assertEquals(
                "64 queued events must not drop anything",
                (1..65).map { it.toString() },
                (0 until 65).map { seqOf(sender.dataAt(it)) },
            )
            assertTrue("no gap without overflow", (0 until 65).none { isGap(sender.dataAt(it)) })

            // Block the sender on event 66, fill 64 queued events (67..130),
            // then one more (131) overflows by exactly one event.
            assertTrue(broker.publishAppLog(66L, "m66", null))
            withTimeout(3_000L) { entered2.await() }
            for (index in 67..130) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            assertTrue(broker.publishAppLog(131L, "m131", null))
            gate2.complete(Unit)
            sender.awaitCount(131, 8_000L)

            // 0..64 events 1..65, 65 event 66, 66 gap(1), 67..130 events 68..131.
            assertEquals("66", seqOf(sender.dataAt(65)))
            val gapData = sender.dataAt(66)
            assertTrue(gapData["event"] is JsonNull)
            val gap = gapData["gap"]!!.jsonObject
            assertEquals(1, gap["dropped"]!!.jsonPrimitive.content.toInt())
            assertEquals("slow-consumer", gap["reason"]!!.jsonPrimitive.content)
            assertEquals(
                "oldest queued event (67) must be the only drop; order resumes at 68",
                (68..131).map { it.toString() },
                (67 until sender.notifications.size).map { seqOf(sender.dataAt(it)) },
            )
            assertEquals(1, broker.activeSubscriptionCount())
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 2. Default 500 ms send timeout: non-blocking + drop accounting
    // ------------------------------------------------------------------

    @Test
    fun default500msSendTimeoutDoesNotBlockProducerAndCountsDropped() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val sender = ProbeSender { index, _ ->
            if (index == 1) {
                entered.complete(Unit)
                delay(900L)
            }
            true
        }
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-timeout-default",
            // sendTimeoutMs intentionally left at its production default (500 ms).
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val started = System.nanoTime()
            assertTrue(broker.publishAppLog(1L, "first", null))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("producer blocked for ${elapsedMs}ms", elapsedMs < 250L)
            withTimeout(3_000L) { entered.await() }
            // Wait past the 500 ms send timeout, then publish the next event.
            delay(700L)
            assertEquals(1, broker.activeSubscriptionCount())
            assertTrue(broker.publishAppLog(2L, "second", null))
            sender.awaitCount(2, 4_000L)
            val gapData = sender.dataAt(0)
            assertTrue(gapData["event"] is JsonNull)
            val gap = gapData["gap"]!!.jsonObject
            assertEquals(1, gap["dropped"]!!.jsonPrimitive.content.toInt())
            assertEquals("slow-consumer", gap["reason"]!!.jsonPrimitive.content)
            assertEquals("2", seqOf(sender.dataAt(1)))
            assertEquals(1, broker.activeSubscriptionCount())
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 3. Replay ring 1000-event boundary
    // ------------------------------------------------------------------

    @Test
    fun replayRingEventLimit1000EvictsOldestAndExpiresEvictedCursor() {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-ring1000",
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..1000) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            // Exactly 1000 events fit in the ring: cursor at 0 is a valid boundary.
            val boundaryPage = broker.getAppEvents("v1:ep-ring1000:0", null, null, 200).okOrFail()
            assertEquals((1..200).map { it.toString() }, boundaryPage.events.map(::seqOfEvent))
            assertTrue(boundaryPage.hasMore)
            assertEquals("v1:ep-ring1000:200", boundaryPage.nextCursor)
            val tail = broker.getAppEvents(null, listOf("app_log"), null, 5).okOrFail()
            assertEquals((996..1000).map { it.toString() }, tail.events.map(::seqOfEvent))
            assertTrue(tail.hasMore)
            assertEquals("v1:ep-ring1000:1000", tail.nextCursor)

            // The 1001st event evicts seq 1 from the ring.
            assertTrue(broker.publishAppLog(1001L, "m1001", null))
            val expired = broker.getAppEvents("v1:ep-ring1000:0", null, null, 200)
            assertFailureCode(expired, McpDiagnosticCodes.CURSOR_EXPIRED)
            val failure = (expired as McpResult.Failure).failure
            assertEquals("cursor-expired", failure.reason)
            assertTrue(!failure.guidance.isNullOrBlank())

            // Evicted boundary cursor 1 (earliest - 1) stays readable without skips.
            val afterBoundary = broker.getAppEvents("v1:ep-ring1000:1", null, null, 1000).okOrFail()
            assertEquals(1000, afterBoundary.events.size)
            assertEquals("2", seqOfEvent(afterBoundary.events.first()))
            assertEquals("1001", seqOfEvent(afterBoundary.events.last()))
            assertFalse(afterBoundary.hasMore)
            assertEquals("v1:ep-ring1000:1001", afterBoundary.nextCursor)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun replayRingByteLimit2MiBBoundaryEvictsOldestAndExpiresCursor() {
        val epoch = "ep-ring-bytes"
        val probeLength = 100
        val bigLength = 8 * 1024
        val delta = bigLength - probeLength
        val atEpochMs = 7L

        // Measure the exact serialized event sizes for 1-digit, 2-digit and
        // 3-digit sequence numbers with the same epoch/clock/message shape.
        val measure = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = epoch,
        )
        val size1: Int
        val size2: Int
        val size3: Int
        try {
            measure.subscribe("s1", listOf("app_log"), null, null, 300).okOrFail()
            val message = "y".repeat(probeLength)
            for (index in 1..100) {
                assertTrue(measure.publishAppLog(atEpochMs, message, null))
            }
            val all = measure.getAppEvents(null, listOf("app_log"), null, 1000).okOrFail().events
            fun sizeOf(seq: Int): Int =
                all.first { seqOfEvent(it) == seq.toString() }.toString().toByteArray(Charsets.UTF_8).size
            size1 = sizeOf(1) + delta
            size2 = sizeOf(10) + delta
            size3 = sizeOf(100) + delta
        } finally {
            measure.closeAll()
        }
        fun bigSize(seq: Int): Int = when {
            seq < 10 -> size1
            seq < 100 -> size2
            else -> size3
        }
        val limit = 2 * 1024 * 1024
        var cumulative = 0
        var crossing = 0
        for (seq in 1..1000) {
            cumulative += bigSize(seq)
            if (cumulative > limit) {
                crossing = seq
                break
            }
        }
        assertTrue("crossing must stay inside 3-digit seq range: $crossing", crossing in 101..999)

        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = epoch,
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 300).okOrFail()
            val message = "x".repeat(bigLength)
            for (seq in 1 until crossing) {
                assertTrue(broker.publishAppLog(atEpochMs, message, null))
            }
            // Exactly at/below 2 MiB: cursor 0 valid, full ring readable.
            val atBoundary = broker.getAppEvents("v1:$epoch:0", null, null, 1000).okOrFail()
            assertEquals(crossing - 1, atBoundary.events.size)
            assertEquals("1", seqOfEvent(atBoundary.events.first()))
            assertEquals((crossing - 1).toString(), seqOfEvent(atBoundary.events.last()))

            // Publishing one more event crosses 2 MiB and evicts the oldest events.
            assertTrue(broker.publishAppLog(atEpochMs, message, null))
            var suffixBytes = 0
            var earliestKept = crossing
            for (seq in crossing downTo 1) {
                if (suffixBytes + bigSize(seq) > limit) break
                suffixBytes += bigSize(seq)
                earliestKept = seq
            }
            assertTrue("eviction must move the earliest kept event: $earliestKept", earliestKept > 1)
            assertFailureCode(
                broker.getAppEvents("v1:$epoch:${earliestKept - 2}", null, null, 1000),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            val kept = broker.getAppEvents("v1:$epoch:${earliestKept - 1}", null, null, 1000).okOrFail()
            assertEquals(crossing - earliestKept + 1, kept.events.size)
            assertEquals(earliestKept.toString(), seqOfEvent(kept.events.first()))
            assertEquals(crossing.toString(), seqOfEvent(kept.events.last()))
            assertFalse(kept.hasMore)
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 5. Cursor expiry matrix
    // ------------------------------------------------------------------

    @Test
    fun cursorExpirationAcrossProcessEpochFutureSeqAndEvictedBoundaries() {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-a",
            ringMaxEvents = 3,
        )
        val other = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-b",
            ringMaxEvents = 3,
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..5) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            // Ring holds 3,4,5; lastSeq=5.
            assertFailureCode(
                broker.getAppEvents("v1:ep-a:1", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.getAppEvents("v1:ep-a:0", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            // Future / out-of-range seq is also expired, never silently skipped.
            assertFailureCode(
                broker.getAppEvents("v1:ep-a:6", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.getAppEvents("v1:ep-a:999", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            // Cross-process / foreign broker epoch.
            assertFailureCode(
                broker.getAppEvents("v1:ep-b:3", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                other.getAppEvents("v1:ep-a:5", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            // Boundary cursors: earliest-1 and lastSeq are valid and lossless.
            val boundary = broker.getAppEvents("v1:ep-a:2", null, null, 10).okOrFail()
            assertEquals(listOf("3", "4", "5"), boundary.events.map(::seqOfEvent))
            assertEquals("v1:ep-a:5", boundary.nextCursor)
            val tail = broker.getAppEvents("v1:ep-a:5", null, null, 10).okOrFail()
            assertTrue(tail.events.isEmpty())
            assertFalse(tail.hasMore)
            assertEquals("v1:ep-a:5", tail.nextCursor)

            // Malformed cursors are rejected as INVALID_REQUEST, not silently treated as expired.
            listOf(
                "v1:ep-a:",
                "v1::5",
                "v2:ep-a:1",
                "v1:ep-a:-1",
                "v1:ep-a:01",
                "x".repeat(129),
            ).forEach { malformed ->
                val result = broker.getAppEvents(malformed, null, null, 10)
                assertFailureCode(result, McpDiagnosticCodes.INVALID_REQUEST)
                assertEquals(
                    malformed,
                    "invalid-cursor",
                    (result as McpResult.Failure).failure.reason,
                )
            }

            // subscribe(after=...) uses the same rules.
            assertFailureCode(
                broker.subscribe("s9", listOf("app_log"), null, "v1:ep-a:1", 60),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.subscribe("s9", listOf("app_log"), null, "v1:ep-a:6", 60),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.subscribe("s9", listOf("app_log"), null, "v1:ep-b:3", 60),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.subscribe("s9", listOf("app_log"), null, "broken", 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            val replayed = broker.subscribe("s9", listOf("app_log"), null, "v1:ep-a:2", 60).okOrFail()
            assertEquals("v1:ep-a:5", replayed.cursor)
            val emptyReplay = broker.subscribe("s10", listOf("app_log"), null, "v1:ep-a:5", 60).okOrFail()
            assertEquals("v1:ep-a:5", emptyReplay.cursor)
        } finally {
            broker.closeAll()
            other.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 6. Tool-level limit 200 / paging / hasMore
    // ------------------------------------------------------------------

    @Test
    fun getAppEventsToolLimit200PagingBoundaryAndHasMoreSemantics() = runBlocking {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-tool200",
        )
        try {
            val tools = McpEventTools(broker, diagnosticsSource("ep-tool200"))
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..200) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            // Default limit 50 reads the tail: last 50 of 200, hasMore=true.
            val defaultTail = toolData(tools.getAppEvents())
            assertEquals((151..200).map { it.toString() }, eventsSeqs(defaultTail))
            assertTrue(defaultTail["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:200", defaultTail["nextCursor"]!!.jsonPrimitive.content)

            // limit 200 exactly equals the available count: hasMore=false.
            val exact200 = toolData(tools.getAppEvents(buildJsonObject { put("limit", 200) }))
            assertEquals(200, exact200["events"]!!.jsonArray.size)
            assertEquals((1..200).map { it.toString() }, eventsSeqs(exact200))
            assertFalse(exact200["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:200", exact200["nextCursor"]!!.jsonPrimitive.content)

            // 201st event: default tail takes last 200 (2..201) with hasMore=true;
            // cursor paging from 0 returns 1..200 + hasMore + nextCursor :200.
            assertTrue(broker.publishAppLog(201L, "m201", null))
            val tail201 = toolData(tools.getAppEvents(buildJsonObject { put("limit", 200) }))
            assertEquals(200, tail201["events"]!!.jsonArray.size)
            assertEquals("2", eventsSeqs(tail201).first())
            assertEquals("201", eventsSeqs(tail201).last())
            assertTrue(tail201["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:201", tail201["nextCursor"]!!.jsonPrimitive.content)

            val page1 = toolData(
                tools.getAppEvents(buildJsonObject {
                    put("after", "v1:ep-tool200:0")
                    put("limit", 200)
                }),
            )
            assertEquals(200, page1["events"]!!.jsonArray.size)
            assertEquals("1", eventsSeqs(page1).first())
            assertEquals("200", eventsSeqs(page1).last())
            assertTrue(page1["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:200", page1["nextCursor"]!!.jsonPrimitive.content)

            val page2 = toolData(
                tools.getAppEvents(buildJsonObject {
                    put("after", page1["nextCursor"]!!.jsonPrimitive.content)
                    put("limit", 200)
                }),
            )
            assertEquals(listOf("201"), eventsSeqs(page2))
            assertFalse(page2["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:201", page2["nextCursor"]!!.jsonPrimitive.content)

            val page1Size = toolData(
                tools.getAppEvents(buildJsonObject {
                    put("after", "v1:ep-tool200:0")
                    put("limit", 1)
                }),
            )
            assertEquals(listOf("1"), eventsSeqs(page1Size))
            assertTrue(page1Size["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("v1:ep-tool200:1", page1Size["nextCursor"]!!.jsonPrimitive.content)

            // Limit bounds are strict: no silent clamping.
            listOf<JsonObject>(
                buildJsonObject { put("limit", 0) },
                buildJsonObject { put("limit", 201) },
                buildJsonObject { put("limit", "200") },
                buildJsonObject { put("limit", 1.5) },
            ).forEach { args ->
                val result = tools.getAppEvents(args)
                assertEquals("args=$args", "INVALID_REQUEST", toolCode(result))
                assertTrue(result.isError == true)
            }
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 7. Topic / packId validation at tool boundaries
    // ------------------------------------------------------------------

    @Test
    fun eventToolRejectsUnknownDuplicateAndOverflowTopicsAndPackIdCombinations() = runBlocking {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-tool-validate",
        )
        try {
            val tools = McpEventTools(broker, diagnosticsSource("ep-tool-validate", setOf("demo.pack")))
            suspend fun assertInvalid(args: JsonObject?, reason: String? = null) {
                val result = tools.subscribeAppEvents("sV", args)
                assertEquals("args=$args", "INVALID_REQUEST", toolCode(result))
                assertTrue(result.isError == true)
                if (reason != null) {
                    assertEquals("args=$args", reason, toolData(result)["reason"]!!.jsonPrimitive.content)
                }
            }
            assertInvalid(null, "missing-argument")
            assertInvalid(buildJsonObject { }, "missing-argument")
            assertInvalid(buildJsonObject { put("topics", JsonPrimitive("app_log")) })
            assertInvalid(buildJsonObject { put("topics", 1) })
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { })
                },
                "invalid-array-size",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("app_log"))
                        add(JsonPrimitive("http"))
                        add(JsonPrimitive("crash"))
                        add(JsonPrimitive("pack"))
                        add(JsonPrimitive("app_log"))
                    })
                },
                "invalid-array-size",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("app_log"))
                        add(JsonPrimitive("app_log"))
                    })
                },
                "duplicate-item",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("bogus")) })
                },
                "invalid-topic",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("packId", "demo.pack")
                },
                "pack-id-without-pack-topic",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("pack")) })
                    put("packId", "Bad Id")
                },
                "invalid-pack-id",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 4)
                },
                "argument-out-of-range",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 301)
                },
                "argument-out-of-range",
            )
            assertInvalid(
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("extra", true)
                },
                "unknown-argument",
            )
            val unknownPack = tools.subscribeAppEvents(
                "sV",
                buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("pack")) })
                    put("packId", "unknown.pack")
                },
            )
            assertEquals("PACK_NOT_FOUND", toolCode(unknownPack))
            assertTrue(unknownPack.isError == true)

            // get_app_events validation mirrors the same whitelist/bounds.
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.getAppEvents(buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("bogus")) })
                })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.getAppEvents(buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("app_log"))
                        add(JsonPrimitive("app_log"))
                    })
                })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.getAppEvents(buildJsonObject {
                    put("topics", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("packId", "demo.pack")
                })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.getAppEvents(buildJsonObject { put("packId", "Bad Id") })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.getAppEvents(buildJsonObject { put("extra", 1) })),
            )
            // Default topics include pack, so packId alone is legal for reads.
            assertEquals(
                "OK",
                toolCode(tools.getAppEvents(buildJsonObject { put("packId", "demo.pack") })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.unsubscribeAppEvents("sV", buildJsonObject { })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.unsubscribeAppEvents("sV", buildJsonObject { put("subscriptionId", "") })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.unsubscribeAppEvents("sV", buildJsonObject { put("subscriptionId", "a".repeat(65)) })),
            )
            assertEquals(
                "INVALID_REQUEST",
                toolCode(tools.unsubscribeAppEvents("sV", buildJsonObject {
                    put("subscriptionId", "sub_x")
                    put("extra", true)
                })),
            )
            val unknownSub = tools.unsubscribeAppEvents(
                "sV",
                buildJsonObject { put("subscriptionId", "sub_missing") },
            )
            assertEquals("SUBSCRIPTION_NOT_FOUND", toolCode(unknownSub))
            assertEquals("subscription-not-found", toolData(unknownSub)["reason"]!!.jsonPrimitive.content)
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 8. Per-session 2 / service 16 boundaries
    // ------------------------------------------------------------------

    @Test
    fun subscriptionLimitPerSession2AndService16Boundary() {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 10_000L },
            expireScheduler = false,
            processEpoch = "ep-limit",
        )
        try {
            val s1a = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            broker.subscribe("s1", listOf("http"), null, null, 60).okOrFail()
            val perSession = broker.subscribe("s1", listOf("crash"), null, null, 60)
            assertFailureCode(perSession, McpDiagnosticCodes.SUBSCRIPTION_LIMIT)
            val sessionFailure = (perSession as McpResult.Failure).failure
            assertEquals("subscription-limit", sessionFailure.reason)
            assertTrue(!sessionFailure.guidance.isNullOrBlank())
            assertEquals(2, broker.activeSubscriptionCount())

            // Fill the remaining 14 slots with 7 sessions x 2.
            for (session in 2..8) {
                assertTrue(broker.subscribe("s$session", listOf("app_log"), null, null, 60) is McpResult.Ok)
                assertTrue(broker.subscribe("s$session", listOf("http"), null, null, 60) is McpResult.Ok)
            }
            assertEquals(16, broker.activeSubscriptionCount())
            val serviceLimit = broker.subscribe("s9", listOf("app_log"), null, null, 60)
            assertFailureCode(serviceLimit, McpDiagnosticCodes.SUBSCRIPTION_LIMIT)

            // Freeing one slot allows a new session, and fills the service cap again.
            assertTrue(broker.unsubscribe("s1", s1a.subscriptionId).okOrFail())
            assertEquals(15, broker.activeSubscriptionCount())
            broker.subscribe("s9", listOf("app_log"), null, null, 60).okOrFail()
            assertEquals(16, broker.activeSubscriptionCount())
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log"), null, null, 60),
                McpDiagnosticCodes.SUBSCRIPTION_LIMIT,
            )
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 9. TTL expiry releases resources and leaves no tombstone
    // ------------------------------------------------------------------

    @Test
    fun ttlExpiryReleasesQueueSenderListenerAndLeavesNoTombstone() = runBlocking {
        var now = 10_000L
        val sender = ProbeSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { now },
            expireScheduler = false,
            processEpoch = "ep-ttl",
        )
        try {
            val sub = broker.subscribe("s1", listOf("app_log", "http", "crash"), null, null, 5).okOrFail()
            assertEquals(15_000L, sub.expiresAtEpochMs)
            assertNotNull(AppLog.eventListener)
            assertNotNull(HttpLogStore.recordListener)
            assertNotNull(CrashHandler.crashEventListener)

            now = 14_999L
            assertTrue(broker.publishAppLog(now, "within ttl", null))
            sender.awaitCount(1)
            assertEquals(1, broker.activeSubscriptionCount())

            now = 15_000L
            broker.expireDue()
            assertEquals(0, broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishAppLog(now, "after expiry", null))
            assertFalse(
                broker.publishHttpRecord(
                    HttpLogRecord(
                        id = 1L,
                        time = now,
                        method = "GET",
                        path = "/",
                        url = "https://example.com/",
                        statusCode = 200,
                        duration = 1L,
                        requestHeaders = "",
                        requestBody = "",
                        responseHeaders = "",
                        responseBody = "",
                        error = null,
                    ),
                ),
            )
            assertFalse(broker.publishCrashRecorded("crash-1.log", now, "boom"))
            assertEquals(1, sender.notifications.size)
            // Expired ids have no tombstone: unsubscribe reports unknown, not removed=false.
            assertFailureCode(
                broker.unsubscribe("s1", sub.subscriptionId),
                McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
            )
            // The freed per-session capacity is usable immediately.
            assertTrue(broker.subscribe("s1", listOf("app_log"), null, null, 60) is McpResult.Ok)
            assertTrue(broker.subscribe("s1", listOf("http"), null, null, 60) is McpResult.Ok)
        } finally {
            broker.closeAll()
        }
        assertNull(AppLog.eventListener)
        assertNull(HttpLogStore.recordListener)
        assertNull(CrashHandler.crashEventListener)
    }

    // ------------------------------------------------------------------
    // 10. Unsubscribe idempotency + ownership concealment
    // ------------------------------------------------------------------

    @Test
    fun unsubscribeRepeatsRemovedFalseAndConcealsForeignOwnership() {
        val broker = McpEventBroker(
            sender = FastSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-unsub",
        )
        try {
            val own = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val foreign = broker.subscribe("s2", listOf("app_log"), null, null, 60).okOrFail()
            val foreignAttempt = broker.unsubscribe("s2", own.subscriptionId)
            val unknownAttempt = broker.unsubscribe("s1", "sub_unknown")
            assertFailureCode(foreignAttempt, McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND)
            assertFailureCode(unknownAttempt, McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND)
            val foreignFailure = (foreignAttempt as McpResult.Failure).failure
            val unknownFailure = (unknownAttempt as McpResult.Failure).failure
            assertEquals("ownership must not leak via reason", unknownFailure.reason, foreignFailure.reason)
            assertEquals("ownership must not leak via message", unknownFailure.message, foreignFailure.message)
            assertEquals(2, broker.activeSubscriptionCount())

            assertTrue(broker.unsubscribe("s1", own.subscriptionId).okOrFail())
            assertFalse(broker.unsubscribe("s1", own.subscriptionId).okOrFail())
            assertFailureCode(
                broker.unsubscribe("s2", own.subscriptionId),
                McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
            )
            assertEquals(1, broker.activeSubscriptionCount())
            // The foreign subscription remained owned and active.
            assertTrue(broker.unsubscribe("s2", foreign.subscriptionId).okOrFail())
            assertEquals(0, broker.activeSubscriptionCount())
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 11. Redaction precedes truncation; 16 KiB event bound
    // ------------------------------------------------------------------

    @Test
    fun eventRedactionPrecedes16KiBTruncationBoundary() = runBlocking {
        val sender = ProbeSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-redact",
        )
        try {
            broker.subscribe("s1", listOf("app_log", "http", "crash"), null, null, 60).okOrFail()

            // Secret placed so that truncate-first would leave part of it
            // visible near the 8 KiB message budget.
            val boundaryMessage = "a".repeat(8_170) + " token=TOPSECRET," + "b".repeat(200)
            assertTrue(broker.publishAppLog(1L, boundaryMessage, null))
            sender.awaitCount(1)
            val boundaryPayload = sender.dataAt(0)["event"]!!.jsonObject["payload"]!!.jsonObject
            val message = boundaryPayload["message"]!!.jsonPrimitive.content
            assertFalse(message.contains("TOPSECRET"))
            assertTrue("redaction marker must survive before truncation", message.contains("[redacted]"))
            assertTrue(message.toByteArray(Charsets.UTF_8).size <= 8 * 1024)
            assertTrue(boundaryPayload["truncated"]!!.jsonPrimitive.content.toBoolean())

            val huge = "x".repeat(50_000) + " Authorization: Bearer abcdef password=SECRETSTACK"
            assertTrue(
                broker.publishAppLog(
                    2L,
                    huge,
                    IllegalStateException("token=THROWAWAY-SECRET"),
                ),
            )
            sender.awaitCount(2)
            val event = sender.dataAt(1)["event"]!!.jsonObject
            assertTrue(event.toString().toByteArray(Charsets.UTF_8).size <= 16 * 1024)
            val payload = event["payload"]!!.jsonObject
            assertFalse(payload.toString().contains("SECRETSTACK"))
            assertFalse(payload.toString().contains("THROWAWAY-SECRET"))
            assertFalse(payload.toString().contains("abcdef"))
            assertTrue(payload["truncated"]!!.jsonPrimitive.content.toBoolean())

            // HTTP projection is whitelisted: no query/userinfo/headers/body leak.
            assertTrue(
                broker.publishHttpRecord(
                    HttpLogRecord(
                        id = 77L,
                        time = 3L,
                        method = "POST",
                        path = "/path?token=HTTP-QUERY-SECRET",
                        url = "https://user:pass@example.com/path?token=HTTP-QUERY-SECRET",
                        statusCode = 500,
                        duration = 12L,
                        requestHeaders = "Cookie: session=COOKIE-SECRET",
                        requestBody = "body-secret",
                        responseHeaders = "",
                        responseBody = "",
                        error = "Authorization: Bearer HTTP-BEARER-SECRET",
                    ),
                ),
            )
            sender.awaitCount(3)
            val httpEvent = sender.dataAt(2)["event"]!!.jsonObject
            val httpPayload = httpEvent["payload"]!!.jsonObject
            assertEquals(
                setOf(
                    "recordId",
                    "method",
                    "host",
                    "status",
                    "durationMs",
                    "errorType",
                    "stack",
                    "redacted",
                ),
                httpPayload.keys,
            )
            assertEquals("example.com", httpPayload["host"]!!.jsonPrimitive.content)
            assertEquals("global-okhttp", httpPayload["stack"]!!.jsonPrimitive.content)
            assertTrue(httpPayload["redacted"]!!.jsonPrimitive.content.toBoolean())
            val rendered = httpEvent.toString()
            listOf("HTTP-QUERY-SECRET", "HTTP-BEARER-SECRET", "COOKIE-SECRET", "body-secret").forEach {
                assertFalse("HTTP event leaked $it", rendered.contains(it))
            }

            // Crash summary is redacted before its 512-byte budget is applied.
            assertTrue(
                broker.publishCrashRecorded(
                    "crash-*.log",
                    4L,
                    "java.lang.Boom: token=CRASH-SECRET, " + "z".repeat(2_000),
                ),
            )
            sender.awaitCount(4)
            val crashPayload = sender.dataAt(3)["event"]!!.jsonObject["payload"]!!.jsonObject
            val summary = crashPayload["summary"]!!.jsonPrimitive.content
            assertFalse(summary.contains("CRASH-SECRET"))
            assertTrue(summary.toByteArray(Charsets.UTF_8).size <= 512)
            assertTrue(crashPayload["truncated"]!!.jsonPrimitive.content.toBoolean())
            assertFalse(crashPayload["id"]!!.jsonPrimitive.content.contains("*"))
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 12. No subscriptions: zero listeners / recording / empty tail
    // ------------------------------------------------------------------

    @Test
    fun noSubscriptionZeroListenersNoRecordingEmptyTailAndCurrentEpoch() {
        val sender = FastSender()
        val registrar = CountingTapRegistrar()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 5_000L },
            expireScheduler = false,
            processEpoch = "ep-zero",
            packTapRegistrar = registrar,
        )
        try {
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertEquals(0, registrar.attaches.get())
            assertFalse(broker.publishAppLog(1L, "nobody", null))
            assertFalse(
                broker.publishHttpRecord(
                    HttpLogRecord(
                        id = 1L,
                        time = 1L,
                        method = "GET",
                        path = "/",
                        url = "https://example.com/",
                        statusCode = 200,
                        duration = 1L,
                        requestHeaders = "",
                        requestBody = "",
                        responseHeaders = "",
                        responseBody = "",
                        error = null,
                    ),
                ),
            )
            assertFalse(broker.publishCrashRecorded("crash-1.log", 1L, "boom"))
            assertFalse(
                broker.publishPackEvent(
                    DiagnosticEvent(
                        timestampEpochMs = 1L,
                        level = PackLogLevel.INFO,
                        message = "no pack subscriber",
                        packRef = packRef("demo.pack"),
                        requestId = "req-1",
                    ),
                ),
            )
            val page = broker.getAppEvents(null, null, null, 50).okOrFail()
            assertTrue(page.events.isEmpty())
            assertFalse(page.hasMore)
            assertEquals("v1:ep-zero:0", page.nextCursor)
            assertEquals("ep-zero", broker.currentProcessEpoch())

            // First subscription starts at seq 0; the ignored publishes above
            // must not have consumed sequence numbers.
            val sub = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertEquals("v1:ep-zero:0", sub.cursor)
            assertNotNull(AppLog.eventListener)
            assertTrue(broker.publishAppLog(2L, "first recorded", null))
            val after = broker.getAppEvents(null, listOf("app_log"), null, 10).okOrFail()
            assertEquals(listOf("1"), after.events.map(::seqOfEvent))
        } finally {
            broker.closeAll()
        }
        assertNull(AppLog.eventListener)
        assertNull(HttpLogStore.recordListener)
        assertNull(CrashHandler.crashEventListener)
        assertEquals(0, registrar.attaches.get())
    }

    // ------------------------------------------------------------------
    // 13. Idle tracker is never refreshed by subscribe / delivery / TTL
    // ------------------------------------------------------------------

    @Test
    fun subscriptionAndExpiryNeverRefreshIdleTracker() = runBlocking {
        var nowNanos = 1_000_000_000L
        val tracker = McpIdleTracker { nowNanos }
        tracker.reset()
        var now = 1_000L
        val sender = ProbeSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { now },
            expireScheduler = false,
            processEpoch = "ep-idle",
        )
        try {
            broker.subscribe("s1", listOf("app_log", "http", "crash"), null, null, 5).okOrFail()
            assertTrue(broker.publishAppLog(1L, "m1", null))
            sender.awaitCount(1)
            now = 6_001L
            broker.expireDue()
            assertEquals(0, broker.activeSubscriptionCount())
            assertFalse(tracker.hasActiveRequests())
            nowNanos += 30L * 60L * 1_000_000_000L
            assertTrue("subscription/delivery/TTL must not refresh McpIdleTracker", tracker.isIdleFor(30L * 60_000L))
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // 14. closeSession / closeAll / restart: release, monotonic seq, isolation
    // ------------------------------------------------------------------

    @Test
    fun closeSessionCloseAllReleaseResourcesKeepSeqMonotonicAndIsolateSessions() = runBlocking {
        val sender = ProbeSender()
        val registrar = CountingTapRegistrar()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-close",
            packTapRegistrar = registrar,
        )
        try {
            val s1 = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val s2 = broker.subscribe("s2", listOf("app_log", "pack"), null, null, 60).okOrFail()
            assertEquals(2, broker.activeSubscriptionCount())
            assertEquals(1, registrar.attaches.get())

            assertTrue(broker.publishAppLog(1L, "hello", null))
            sender.awaitCount(2)
            assertEquals(
                setOf(s1.subscriptionId, s2.subscriptionId),
                (0 until 2).map { sender.dataAt(it)["subscriptionId"]!!.jsonPrimitive.content }.toSet(),
            )
            assertEquals(listOf("1", "1"), (0 until 2).map { seqOf(sender.dataAt(it)) })

            // Pack event only reaches the subscription that includes pack.
            assertTrue(
                broker.publishPackEvent(
                    DiagnosticEvent(
                        timestampEpochMs = 2L,
                        level = PackLogLevel.INFO,
                        message = "pack diagnostic",
                        packRef = packRef("demo.pack"),
                        requestId = "req-pack",
                    ),
                ),
            )
            sender.awaitCount(3)
            assertEquals(s2.subscriptionId, sender.dataAt(2)["subscriptionId"]!!.jsonPrimitive.content)
            assertEquals("2", seqOf(sender.dataAt(2)))

            // Closing s2 releases its subscriptions and detaches the pack tap only.
            broker.closeSession("s2")
            assertEquals(1, broker.activeSubscriptionCount())
            assertEquals(1, registrar.detaches.get())
            assertTrue(registrar.attached.isEmpty())
            assertNotNull(AppLog.eventListener)

            assertTrue(broker.publishAppLog(3L, "after s2 close", null))
            sender.awaitCount(4)
            assertEquals(s1.subscriptionId, sender.dataAt(3)["subscriptionId"]!!.jsonPrimitive.content)
            assertEquals("3", seqOf(sender.dataAt(3)))

            val preCloseCursor = broker.getAppEvents(null, listOf("app_log"), null, 1).okOrFail().nextCursor
            assertEquals("v1:ep-close:3", preCloseCursor)
            assertTrue(broker.unsubscribe("s1", s1.subscriptionId).okOrFail())
            assertEquals(0, broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)

            // Service close/restart: ring cleared, old boundary cursor valid,
            // evicted pre-close cursor expired, sequence stays monotonic.
            broker.closeAll()
            assertFailureCode(
                broker.getAppEvents("v1:ep-close:2", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            val boundary = broker.getAppEvents(preCloseCursor, null, null, 10).okOrFail()
            assertTrue(boundary.events.isEmpty())
            assertEquals(preCloseCursor, boundary.nextCursor)

            val s3 = broker.subscribe("s3", listOf("app_log"), null, null, 60).okOrFail()
            assertEquals("v1:ep-close:3", s3.cursor)
            assertTrue(broker.publishAppLog(4L, "after restart", null))
            sender.awaitCount(5)
            assertEquals(s3.subscriptionId, sender.dataAt(4)["subscriptionId"]!!.jsonPrimitive.content)
            assertEquals("4", seqOf(sender.dataAt(4)))
            val fromBoundary = broker.getAppEvents(preCloseCursor, null, null, 10).okOrFail()
            assertEquals(listOf("4"), fromBoundary.events.map(::seqOfEvent))
            assertFalse(fromBoundary.hasMore)
        } finally {
            broker.closeAll()
        }
        assertNull(AppLog.eventListener)
        assertNull(HttpLogStore.recordListener)
        assertNull(CrashHandler.crashEventListener)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun diagnosticsSource(
        epoch: String,
        packs: Set<String> = setOf("demo.pack"),
    ): McpDiagnosticsSource = McpDiagnosticsSource(
        processEpoch = epoch,
        wallClock = { 1L },
        recordingEnabledProvider = { false },
        packEventFeedProvider = {
            object : McpPackEventFeed {
                override fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent> = emptyList()
                override fun exists(packId: String): Boolean = packId in packs
            }
        },
        crashReader = McpCrashReader(crashDirProvider = { null }),
    )

    private fun packRef(id: String): PackRef = PackRef(
        id = PackId.require(id),
        revision = RevisionId.require("a".repeat(64)),
        epoch = 3L,
    )

    private fun toolCode(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun toolData(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun eventsSeqs(data: JsonObject): List<String> =
        data.getValue("events").jsonArray.map { it.jsonObject.getValue("seq").jsonPrimitive.content }

    private fun seqOf(data: JsonObject): String =
        data["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content

    private fun seqOfEvent(event: JsonObject): String =
        event.getValue("seq").jsonPrimitive.content

    private fun isGap(data: JsonObject): Boolean = data["event"] is JsonNull

    private fun <T> McpResult<T>.okOrFail(): T = when (this) {
        is McpResult.Ok -> value
        is McpResult.Failure -> error("unexpected failure ${failure.code}/${failure.reason}")
    }

    private fun assertFailureCode(result: McpResult<*>, code: String) {
        val failure = when (result) {
            is McpResult.Failure -> result.failure
            is McpResult.Ok -> error("expected failure $code but got Ok")
        }
        assertEquals(code, failure.code)
        assertTrue(failure.reason.isNotBlank())
    }

    private suspend fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() <= deadline) {
                "condition not met within ${timeoutMs}ms"
            }
            delay(5)
        }
    }

    private class ProbeSender(
        private val onSend: (suspend (Int, LoggingMessageNotification) -> Boolean)? = null,
    ) : McpEventSender {
        val notifications = CopyOnWriteArrayList<LoggingMessageNotification>()
        private val calls = AtomicInteger(0)
        val callCount: Int get() = calls.get()

        override suspend fun send(
            sessionId: String,
            notification: LoggingMessageNotification,
        ): Boolean {
            val index = calls.incrementAndGet()
            val custom = onSend
            if (custom != null) {
                val delivered = custom(index, notification)
                if (delivered) notifications.add(notification)
                return delivered
            }
            notifications.add(notification)
            return true
        }

        fun dataAt(index: Int): JsonObject =
            notifications[index].params.data as JsonObject

        suspend fun awaitCount(expected: Int, timeoutMs: Long = 4_000L) {
            awaitUntil(timeoutMs) { notifications.size >= expected }
        }
    }

    private class FastSender : McpEventSender {
        val count = AtomicInteger()
        override suspend fun send(
            sessionId: String,
            notification: LoggingMessageNotification,
        ): Boolean {
            count.incrementAndGet()
            return true
        }
    }

    private class CountingTapRegistrar : McpPackTapRegistrar {
        val attached = CopyOnWriteArrayList<PackDiagnosticListener>()
        val attaches = AtomicInteger()
        val detaches = AtomicInteger()
        override fun attach(listener: PackDiagnosticListener): () -> Unit {
            attaches.incrementAndGet()
            attached += listener
            return {
                detaches.incrementAndGet()
                attached.remove(listener)
            }
        }
    }
}
