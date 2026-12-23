package io.legado.app.web.mcp

import io.legado.app.constant.AppLog
import io.legado.app.help.CrashHandler
import io.legado.app.help.http.HttpLogStore
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class McpEventBrokerTest {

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

    private fun packRef(id: String, epoch: Long = 3L): PackRef = PackRef(
        id = PackId.require(id),
        revision = RevisionId.require("a".repeat(64)),
        epoch = epoch,
    )

    @Test
    fun subscribeEnforcesPerSessionAndServiceLimitsAndValidatesInput() {
        val broker = McpEventBroker(
            sender = RecordingSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep",
        )
        try {
            val first = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertEquals(61_000L, first.expiresAtEpochMs)
            assertEquals("ep", first.processEpoch)
            assertEquals("v1:ep:0", first.cursor)
            assertTrue(first.subscriptionId.length <= 64)
            assertTrue(broker.subscribe("s1", listOf("http"), null, null, 60) is McpResult.Ok)
            assertFailureCode(
                broker.subscribe("s1", listOf("crash"), null, null, 60),
                McpDiagnosticCodes.SUBSCRIPTION_LIMIT,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log"), null, null, 4),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log"), null, null, 301),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", emptyList(), null, null, 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log", "app_log"), null, null, 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("bogus"), null, null, 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log"), "demo.pack", null, 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.subscribe("s10", listOf("app_log"), null, "bad", 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )

            for (session in 2..8) {
                assertTrue(broker.subscribe("s$session", listOf("app_log"), null, null, 60) is McpResult.Ok)
                assertTrue(broker.subscribe("s$session", listOf("http"), null, null, 60) is McpResult.Ok)
            }
            assertFailureCode(
                broker.subscribe("s9", listOf("app_log"), null, null, 60),
                McpDiagnosticCodes.SUBSCRIPTION_LIMIT,
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun unsubscribeOnlyOwnSessionAndDuplicateReturnsRemovedFalse() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep",
        )
        try {
            val sub1 = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val sub2 = broker.subscribe("s2", listOf("app_log"), null, null, 60).okOrFail()
            assertFailureCode(
                broker.unsubscribe("s2", sub1.subscriptionId),
                McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
            )
            assertFailureCode(
                broker.unsubscribe("s1", "sub_unknown"),
                McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
            )
            assertTrue(broker.unsubscribe("s1", sub1.subscriptionId).okOrFail())
            assertFalse(broker.unsubscribe("s1", sub1.subscriptionId).okOrFail())
            assertFailureCode(
                broker.unsubscribe("s2", sub1.subscriptionId),
                McpDiagnosticCodes.SUBSCRIPTION_NOT_FOUND,
            )
            assertTrue(broker.publishAppLog(5L, "still active", null))
            sender.awaitCount(1)
            val data = sender.dataAt(0)
            assertEquals(sub2.subscriptionId, data["subscriptionId"]!!.jsonPrimitive.content)
            val event = data["event"]!!.jsonObject
            assertEquals("1", event["seq"]!!.jsonPrimitive.content)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun ttlExpiryReleasesSubscriptionAndDetachesListeners() = runBlocking {
        var now = 1_000L
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { now },
            expireScheduler = false,
            processEpoch = "ep",
        )
        try {
            broker.subscribe("s1", listOf("app_log", "http", "crash"), null, null, 5).okOrFail()
            assertNotNull(AppLog.eventListener)
            assertNotNull(HttpLogStore.recordListener)
            assertNotNull(CrashHandler.crashEventListener)

            now += 1_000L
            assertTrue(broker.publishAppLog(now, "within ttl", null))
            sender.awaitCount(1)
            assertEquals(1, broker.activeSubscriptionCount())

            now = 6_001L
            broker.expireDue()
            assertEquals(0, broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishAppLog(now, "after expiry", null))
            assertEquals(1, sender.notifications.size)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun noSubscriptionsMeansNoListenersNoRecordingAndEmptyTail() {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 5_000L },
            expireScheduler = false,
            processEpoch = "ep-empty",
        )
        try {
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishAppLog(1L, "nobody subscribed", null))
            val page = broker.getAppEvents(null, null, null, 50).okOrFail()
            assertTrue(page.events.isEmpty())
            assertEquals("v1:ep-empty:0", page.nextCursor)
            assertFalse(page.hasMore)

            val sub = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertEquals("v1:ep-empty:0", sub.cursor)
            assertNotNull(AppLog.eventListener)
            assertNotNull(HttpLogStore.recordListener)
            assertNotNull(CrashHandler.crashEventListener)
        } finally {
            broker.closeAll()
        }
        assertNull(AppLog.eventListener)
        assertNull(HttpLogStore.recordListener)
        assertNull(CrashHandler.crashEventListener)
    }

    @Test
    fun appLogEventIsRedactedAndBoundedTo16KiBAndTruncated() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-log",
            clock = { 2_000L },
        )
        try {
            val sub = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val huge = "x".repeat(50_000) + " token=supersecret Authorization: Bearer abcdef"
            assertTrue(broker.publishAppLog(1_234L, huge, RuntimeException("password=throwable-secret")))
            sender.awaitCount(1)
            val notification = sender.notifications[0]
            assertEquals("legado.app_events", notification.params.logger)
            assertEquals(
                io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel.Info,
                notification.params.level,
            )
            val data = sender.dataAt(0)
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertEquals(sub.subscriptionId, data["subscriptionId"]!!.jsonPrimitive.content)
            assertTrue(data["gap"] is JsonNull)
            val event = data["event"]!!.jsonObject
            assertEquals(
                setOf("schemaVersion", "processEpoch", "seq", "atEpochMs", "topic", "type", "payload"),
                event.keys,
            )
            assertEquals("ep-log", event["processEpoch"]!!.jsonPrimitive.content)
            assertEquals("1", event["seq"]!!.jsonPrimitive.content)
            assertTrue(event["seq"]!!.jsonPrimitive.isString)
            assertEquals(1_234L, event["atEpochMs"]!!.jsonPrimitive.content.toLong())
            assertEquals("app_log", event["topic"]!!.jsonPrimitive.content)
            assertEquals("app_log", event["type"]!!.jsonPrimitive.content)
            val payload = event["payload"]!!.jsonObject
            assertEquals(
                setOf("atEpochMs", "message", "errorType", "stack", "truncated"),
                payload.keys,
            )
            val message = payload["message"]!!.jsonPrimitive.content
            val stack = payload["stack"]!!.jsonPrimitive.content
            assertFalse(message.contains("supersecret"))
            assertFalse(message.contains("abcdef"))
            assertFalse(stack.contains("throwable-secret"))
            assertTrue(payload["truncated"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("java.lang.RuntimeException", payload["errorType"]!!.jsonPrimitive.content)
            assertTrue(event.toString().toByteArray(Charsets.UTF_8).size <= 16 * 1024)

            assertTrue(broker.publishAppLog(2_000L, "second", null))
            sender.awaitCount(2)
            assertEquals("2", sender.dataAt(1)["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun queueOverflowDropsOldestAndEmitsGapBeforeRemainingEvents() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val sender = RecordingSender { index, _ ->
            if (index == 1) {
                entered.complete(Unit)
                gate.await()
            }
            true
        }
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-queue",
            sendTimeoutMs = 5_000L,
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "m1", null))
            withTimeout(3_000L) { entered.await() }
            for (index in 2..71) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            gate.complete(Unit)
            sender.awaitCount(66, 6_000L)

            val first = sender.dataAt(0)
            assertEquals("1", first["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content)
            val gapData = sender.dataAt(1)
            assertTrue(gapData["event"] is JsonNull)
            val gap = gapData["gap"]!!.jsonObject
            assertEquals(6, gap["dropped"]!!.jsonPrimitive.content.toInt())
            assertEquals("slow-consumer", gap["reason"]!!.jsonPrimitive.content)
            val seqs = (2 until sender.notifications.size).map { index ->
                sender.dataAt(index)["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content
            }
            assertEquals((8..71).map { it.toString() }, seqs)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun slowSenderTimeoutDoesNotBlockProducerAndCountsDrop() = runBlocking {
        val sender = RecordingSender { index, _ ->
            if (index == 1) {
                delay(1_000L)
            }
            true
        }
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-timeout",
            sendTimeoutMs = 100L,
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val started = System.nanoTime()
            assertTrue(broker.publishAppLog(1L, "first", null))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("producer blocked for ${elapsedMs}ms", elapsedMs < 500L)
            awaitUntil(3_000L) { sender.callCount >= 1 }
            delay(300L)
            assertEquals(1, broker.activeSubscriptionCount())
            assertTrue(broker.publishAppLog(2L, "second", null))
            sender.awaitCount(2, 4_000L)
            val gapData = sender.dataAt(0)
            assertTrue(gapData["event"] is JsonNull)
            val gap = gapData["gap"]!!.jsonObject
            assertEquals(1, gap["dropped"]!!.jsonPrimitive.content.toInt())
            assertEquals("slow-consumer", gap["reason"]!!.jsonPrimitive.content)
            val eventData = sender.dataAt(1)
            assertEquals("2", eventData["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun getAppEventsReadsTailAndPagesWithCursor() {
        val sender = RecordingSender()
        var now = 1_000L
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-page",
            clock = { now },
        )
        try {
            val sub = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..5) {
                now += 1L
                assertTrue(broker.publishAppLog(now, "m$index", null))
            }
            val tail = broker.getAppEvents(null, null, null, 3).okOrFail()
            assertEquals(
                listOf("3", "4", "5"),
                tail.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertTrue(tail.hasMore)
            assertEquals("v1:ep-page:5", tail.nextCursor)

            val page1 = broker.getAppEvents(sub.cursor, null, null, 2).okOrFail()
            assertEquals(
                listOf("1", "2"),
                page1.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertTrue(page1.hasMore)
            assertEquals("v1:ep-page:2", page1.nextCursor)

            val page2 = broker.getAppEvents(page1.nextCursor, null, null, 10).okOrFail()
            assertEquals(
                listOf("3", "4", "5"),
                page2.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertFalse(page2.hasMore)
            assertEquals("v1:ep-page:5", page2.nextCursor)

            val empty = broker.getAppEvents(page2.nextCursor, null, null, 10).okOrFail()
            assertTrue(empty.events.isEmpty())
            assertFalse(empty.hasMore)
            assertEquals("v1:ep-page:5", empty.nextCursor)

            assertFailureCode(
                broker.getAppEvents("not-a-cursor", null, null, 10),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
            assertFailureCode(
                broker.getAppEvents("v1:other-process:5", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun cursorExpiresWhenRingEvictsEventsAndAcrossProcessEpoch() {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-ring",
            ringMaxEvents = 5,
            clock = { 1_000L },
        )
        val other = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-other",
            clock = { 1_000L },
        )
        try {
            val sub = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "1", null))
            assertTrue(broker.publishAppLog(2L, "2", null))
            val page = broker.getAppEvents(sub.cursor, null, null, 1).okOrFail()
            assertEquals("1", page.events[0]["seq"]!!.jsonPrimitive.content)
            assertEquals("v1:ep-ring:1", page.nextCursor)

            for (index in 3..9) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            val expired = broker.getAppEvents(page.nextCursor, null, null, 10)
            assertFailureCode(expired, McpDiagnosticCodes.CURSOR_EXPIRED)
            val failure = (expired as McpResult.Failure).failure
            assertEquals("cursor-expired", failure.reason)
            assertTrue(!failure.guidance.isNullOrBlank())

            val boundary = broker.getAppEvents("v1:ep-ring:4", null, null, 10).okOrFail()
            assertEquals(
                listOf("5", "6", "7", "8", "9"),
                boundary.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertFalse(boundary.hasMore)

            assertFailureCode(
                other.getAppEvents("v1:ep-ring:9", null, null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
        } finally {
            broker.closeAll()
            other.closeAll()
        }
    }

    @Test
    fun getAppEventsFiltersTopicsAndPackId() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-filter",
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("app_log", "pack"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "app log message", null))
            val demoEvent = DiagnosticEvent(
                timestampEpochMs = 10L,
                level = PackLogLevel.INFO,
                message = "demo diagnostic",
                packRef = packRef("demo.pack"),
                requestId = "req-demo",
            )
            val otherEvent = DiagnosticEvent(
                timestampEpochMs = 20L,
                level = PackLogLevel.WARN,
                message = "other diagnostic",
                packRef = packRef("other.pack"),
                requestId = "req-other",
            )
            assertTrue(broker.publishPackEvent(demoEvent))
            assertTrue(broker.publishPackEvent(otherEvent))
            sender.awaitCount(3)

            val packOnly = broker.getAppEvents(null, listOf("pack"), null, 10).okOrFail()
            assertEquals(
                listOf("2", "3"),
                packOnly.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            val demoOnly = broker.getAppEvents(null, listOf("pack"), "demo.pack", 10).okOrFail()
            assertEquals(1, demoOnly.events.size)
            assertEquals("2", demoOnly.events[0]["seq"]!!.jsonPrimitive.content)
            assertEquals(
                "demo.pack",
                demoOnly.events[0]["payload"]!!.jsonObject["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content,
            )
            assertEquals("v1:ep-filter:3", demoOnly.nextCursor)
            val appOnly = broker.getAppEvents(null, listOf("app_log"), null, 10).okOrFail()
            assertEquals(1, appOnly.events.size)
            assertEquals("1", appOnly.events[0]["seq"]!!.jsonPrimitive.content)
            assertFailureCode(
                broker.getAppEvents(null, listOf("app_log"), "demo.pack", 10),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun subscribeWithAfterCursorReplaysMatchingEventsInOrder() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-replay",
            clock = { 1_000L },
        )
        try {
            val sub1 = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..3) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            sender.awaitCount(3)
            val cursorAfterFirst = broker.getAppEvents(sub1.cursor, null, null, 1).okOrFail()
            assertEquals("v1:ep-replay:1", cursorAfterFirst.nextCursor)

            val sub2 = broker.subscribe("s2", listOf("app_log"), null, cursorAfterFirst.nextCursor, 60).okOrFail()
            sender.awaitCount(5)
            assertTrue(broker.publishAppLog(4L, "m4", null))
            sender.awaitCount(7)

            val sub2Seqs = (0 until sender.notifications.size).mapNotNull { index ->
                val data = sender.dataAt(index)
                val id = data["subscriptionId"]!!.jsonPrimitive.content
                if (id == sub2.subscriptionId) {
                    data["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content
                } else {
                    null
                }
            }
            assertEquals(listOf("2", "3", "4"), sub2Seqs)
            assertTrue(sub1.subscriptionId != sub2.subscriptionId)

            assertFailureCode(
                broker.subscribe("s3", listOf("app_log"), null, "v1:other:1", 60),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.subscribe("s3", listOf("app_log"), null, "broken", 60),
                McpDiagnosticCodes.INVALID_REQUEST,
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun closeSessionAndCloseAllReleaseResourcesAndIsolateSessions() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-isolation",
            clock = { 1_000L },
        )
        try {
            val sub1a = broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            val sub1b = broker.subscribe("s1", listOf("http"), null, null, 60).okOrFail()
            val sub2 = broker.subscribe("s2", listOf("app_log"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "hello", null))
            sender.awaitCount(2)
            val ids = (0 until 2).map { sender.dataAt(it)["subscriptionId"]!!.jsonPrimitive.content }
            assertTrue(ids.contains(sub1a.subscriptionId))
            assertTrue(ids.contains(sub2.subscriptionId))
            assertEquals(2, ids.toSet().size)

            assertTrue(
                broker.publishHttpRecord(
                    io.legado.app.help.http.HttpLogRecord(
                        id = 9L,
                        time = 2L,
                        method = "GET",
                        path = "/",
                        url = "https://example.com/",
                        statusCode = 200,
                        duration = 3L,
                        requestHeaders = "",
                        requestBody = "",
                        responseHeaders = "",
                        responseBody = "",
                        error = null,
                    ),
                ),
            )
            sender.awaitCount(3)
            assertEquals(
                sub1b.subscriptionId,
                sender.dataAt(2)["subscriptionId"]!!.jsonPrimitive.content,
            )

            broker.closeSession("s2")
            assertTrue(broker.publishAppLog(3L, "after close", null))
            sender.awaitCount(4)
            assertEquals(
                sub1a.subscriptionId,
                sender.dataAt(3)["subscriptionId"]!!.jsonPrimitive.content,
            )
            assertTrue(broker.unsubscribe("s1", sub1a.subscriptionId).okOrFail())
            assertTrue(broker.unsubscribe("s1", sub1b.subscriptionId).okOrFail())
            assertEquals(0, broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
        } finally {
            broker.closeAll()
        }
        assertNull(AppLog.eventListener)
    }

    @Test
    fun crashEventDeliveryIsNonBlockingBestEffortAndPayloadIsRedacted() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val sender = RecordingSender { index, _ ->
            if (index == 1) {
                entered.complete(Unit)
                gate.await()
            }
            true
        }
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-crash",
            sendTimeoutMs = 5_000L,
            clock = { 1_000L },
        )
        try {
            assertFalse(broker.publishCrashRecorded("crash-none.log", 1L, "no subscriber"))
            broker.subscribe("s1", listOf("crash"), null, null, 60).okOrFail()
            assertNotNull(CrashHandler.crashEventListener)
            // Let the independent sender coroutine park on its signal so the
            // crash-path tryLock has no transient startup contention.
            delay(50L)
            val started = System.nanoTime()
            assertTrue(
                broker.publishCrashRecorded(
                    "crash-1.log",
                    1_234L,
                    "java.lang.Boom: token=crash-secret",
                ),
            )
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("crash publish blocked for ${elapsedMs}ms", elapsedMs < 200L)
            withTimeout(3_000L) { entered.await() }
            gate.complete(Unit)
            sender.awaitCount(1)
            val data = sender.dataAt(0)
            val event = data["event"]!!.jsonObject
            assertEquals("crash", event["topic"]!!.jsonPrimitive.content)
            assertEquals("crash", event["type"]!!.jsonPrimitive.content)
            val payload = event["payload"]!!.jsonObject
            assertEquals("crash-1.log", payload["id"]!!.jsonPrimitive.content)
            assertEquals("recorded", payload["phase"]!!.jsonPrimitive.content)
            assertFalse(payload["summary"]!!.jsonPrimitive.content.contains("crash-secret"))
            assertFalse(payload["truncated"]!!.jsonPrimitive.content.toBoolean())
        } finally {
            broker.closeAll()
        }
        assertNull(CrashHandler.crashEventListener)
    }

    @Test
    fun crashPayloadSummaryIsRedactedAndTruncatedAt512Bytes() = runBlocking {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-crash-trunc",
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("crash"), null, null, 60).okOrFail()
            delay(50L)
            assertTrue(
                broker.publishCrashRecorded(
                    "crash-2.log",
                    2_000L,
                    "token=secret-token\n" + "z".repeat(2_000),
                ),
            )
            sender.awaitCount(1)
            val payload = sender.dataAt(0)["event"]!!.jsonObject["payload"]!!.jsonObject
            val summary = payload["summary"]!!.jsonPrimitive.content
            assertFalse(summary.contains("secret-token"))
            assertTrue(summary.toByteArray(Charsets.UTF_8).size <= 512)
            assertTrue(payload["truncated"]!!.jsonPrimitive.content.toBoolean())
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun sendFailureAndSessionDisappearanceCloseSubscriptionWithoutProducerErrors() = runBlocking {
        val sender = RecordingSender { _, _ -> false }
        val present = AtomicBoolean(true)
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            sessionPresent = { present.get() },
            processEpoch = "ep-gone",
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "m1", null))
            awaitUntil(3_000L) { sender.callCount >= 1 }
            delay(100L)
            assertEquals(1, broker.activeSubscriptionCount())
            present.set(false)
            assertTrue(broker.publishAppLog(2L, "m2", null))
            awaitUntil(3_000L) { broker.activeSubscriptionCount() == 0 }
            assertNull(AppLog.eventListener)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun closeAllKeepsSequenceMonotonicAndOldCursorsExpiredOrBoundary() {
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-close-all",
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 1..200) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            val cursorAt200 = broker.getAppEvents(null, listOf("app_log"), null, 1).okOrFail().nextCursor
            assertEquals("v1:ep-close-all:200", cursorAt200)
            for (index in 201..500) {
                assertTrue(broker.publishAppLog(index.toLong(), "m$index", null))
            }
            val cursorAt500 = broker.getAppEvents(null, listOf("app_log"), null, 1).okOrFail().nextCursor
            assertEquals("v1:ep-close-all:500", cursorAt500)

            broker.closeAll()
            // Pre-close cursor whose tail was cleared is expired (no silent skip).
            assertFailureCode(
                broker.getAppEvents(cursorAt200, listOf("app_log"), null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            // Cursor at the pre-close tail is a valid boundary with no events yet.
            val boundary = broker.getAppEvents(cursorAt500, listOf("app_log"), null, 10).okOrFail()
            assertTrue(boundary.events.isEmpty())
            assertFalse(boundary.hasMore)
            assertEquals("v1:ep-close-all:500", boundary.nextCursor)

            // New-cycle events continue at 501 (never reuse 1..), so the old
            // cursor cannot skip them and the pre-close cursor stays expired.
            broker.subscribe("s2", listOf("app_log"), null, null, 60).okOrFail()
            for (index in 501..503) {
                assertTrue(broker.publishAppLog(index.toLong(), "new-$index", null))
            }
            val fromBoundary = broker.getAppEvents(cursorAt500, listOf("app_log"), null, 10).okOrFail()
            assertEquals(
                listOf("501", "502", "503"),
                fromBoundary.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertFailureCode(
                broker.getAppEvents(cursorAt200, listOf("app_log"), null, 10),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            assertFailureCode(
                broker.subscribe("s3", listOf("app_log"), null, cursorAt200, 60),
                McpDiagnosticCodes.CURSOR_EXPIRED,
            )
            val replayed = broker.subscribe("s3", listOf("app_log"), null, cursorAt500, 60).okOrFail()
            assertEquals("v1:ep-close-all:503", replayed.cursor)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun senderExceptionReleasesSubscriptionAndListeners() = runBlocking {
        val testThread = Thread.currentThread()
        val failOnSenderThread = AtomicBoolean(false)
        val broker = McpEventBroker(
            sender = RecordingSender(),
            clock = {
                if (failOnSenderThread.get() && Thread.currentThread() !== testThread) {
                    throw IllegalStateException("sender clock failure")
                }
                1_000L
            },
            expireScheduler = false,
            processEpoch = "ep-sender-fail",
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            assertNotNull(AppLog.eventListener)
            failOnSenderThread.set(true)
            // Wake a parked sender (or let it fail on its first clock call).
            broker.publishAppLog(1L, "wake sender", null)
            awaitUntil(3_000L) { broker.activeSubscriptionCount() == 0 }
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishAppLog(2L, "after failure", null))
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun productionExpirySchedulerReleasesSubscriptionAfterTtl() = runBlocking {
        val now = AtomicLong(1_000L)
        val requestedDelays = CopyOnWriteArrayList<Long>()
        val broker = McpEventBroker(
            sender = RecordingSender(),
            clock = { now.get() },
            expireScheduler = true,
            ttlDelay = { requested ->
                requestedDelays.add(requested)
                now.addAndGet(requested)
            },
            processEpoch = "ep-ttl-prod",
        )
        try {
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            awaitUntil(3_000L) { broker.activeSubscriptionCount() == 0 }
            assertEquals(listOf(60_000L), requestedDelays.toList())
            assertNull(AppLog.eventListener)
            assertNull(HttpLogStore.recordListener)
            assertNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishAppLog(2L, "after expiry", null))
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun subscriptionAndDeliveryDoNotRefreshIdleTracker() = runBlocking {
        var nowNanos = 1_000_000_000L
        val tracker = McpIdleTracker { nowNanos }
        tracker.reset()
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-idle",
            clock = { 1_000L },
        )
        try {
            broker.subscribe("s1", listOf("app_log", "http", "crash"), null, null, 60).okOrFail()
            assertTrue(broker.publishAppLog(1L, "m1", null))
            sender.awaitCount(1)
            nowNanos += 30L * 60L * 1_000_000_000L
            assertFalse(tracker.hasActiveRequests())
            assertTrue(tracker.isIdleFor(30L * 60_000L))
        } finally {
            broker.closeAll()
        }
    }

    // ------------------------------------------------------------------
    // Batch 9 W3-I: the live `pack` topic is fed by the pack framework's tap
    // ------------------------------------------------------------------

    /**
     * Stand-in for the pack framework's tap registry: it records which
     * listener identities the broker attached or detached and can deliver
     * an event the way `PackDiagnosticsStore` does (synchronously, on the
     * calling thread, one listener after another).
     */
    private class RecordingPackTapRegistrar : McpPackTapRegistrar {
        val attached = CopyOnWriteArrayList<PackDiagnosticListener>()
        val attaches = AtomicInteger()
        val detaches = AtomicInteger()
        var failAttach = false
        var failDetach = false

        override fun attach(listener: PackDiagnosticListener): () -> Unit {
            attaches.incrementAndGet()
            if (failAttach) throw IllegalStateException("tap registrar unavailable")
            attached += listener
            return {
                detaches.incrementAndGet()
                val index = attached.indexOfFirst { it === listener }
                if (index >= 0) attached.removeAt(index)
                if (failDetach) throw IllegalStateException("tap registrar lost the registration")
            }
        }

        /** Delivers [event] to every attached listener; false when one threw. */
        fun emit(event: DiagnosticEvent): Boolean {
            var delivered = false
            for (listener in attached.toList()) {
                delivered = true
                try {
                    listener.onDiagnosticEvent(event)
                } catch (_: Throwable) {
                    return false
                }
            }
            return delivered
        }
    }

    private fun packDiagnostic(id: String?, message: String): DiagnosticEvent = DiagnosticEvent(
        timestampEpochMs = 10L,
        level = PackLogLevel.INFO,
        message = message,
        packRef = id?.let { packRef(it) },
        requestId = "req-$message",
    )

    @Test
    fun packSubscriptionAttachesTheTapOnlyWhileAPackTopicIsSubscribed() = runBlocking {
        val sender = RecordingSender()
        val registrar = RecordingPackTapRegistrar()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-tap",
            packTapRegistrar = registrar,
        )
        try {
            // No subscription: nothing is registered anywhere.
            assertEquals(0, registrar.attaches.get())
            assertNull(AppLog.eventListener)
            assertFalse(registrar.emit(packDiagnostic("demo.pack", "nobody")))

            // Subscriptions without the pack topic attach the app listeners
            // (existing behaviour) but never the pack tap.
            broker.subscribe("s1", listOf("app_log"), null, null, 60).okOrFail()
            broker.subscribe("s2", listOf("http", "crash"), null, null, 60).okOrFail()
            assertEquals("no pack topic: no tap", 0, registrar.attaches.get())
            assertNotNull(AppLog.eventListener)
            assertNotNull(HttpLogStore.recordListener)
            assertNotNull(CrashHandler.crashEventListener)
            // A pack event with no pack subscriber is not recorded.
            assertFalse(broker.publishPackEvent(packDiagnostic("demo.pack", "ignored")))
            assertTrue(
                broker.getAppEvents(null, listOf("pack"), null, 10).okOrFail().events.isEmpty(),
            )

            // The first subscription with the pack topic attaches the tap once.
            broker.subscribe("s3", listOf("pack"), null, null, 60).okOrFail()
            assertEquals(1, registrar.attaches.get())
            assertEquals(1, registrar.attached.size)
            // A second pack subscription does not attach it again.
            broker.subscribe("s4", listOf("app_log", "pack"), null, null, 60).okOrFail()
            assertEquals(1, registrar.attaches.get())

            // The registered listener is the broker's pack path: an event
            // delivered through the tap reaches every pack subscriber.
            assertTrue(registrar.emit(packDiagnostic("demo.pack", "through the tap")))
            sender.awaitCount(2)
            val seqs = (0 until 2).map { index ->
                sender.dataAt(index)["event"]!!.jsonObject["seq"]!!.jsonPrimitive.content
            }
            assertEquals(listOf("1", "1"), seqs)
            val receivers = (0 until 2).map { index ->
                sender.dataAt(index)["subscriptionId"]!!.jsonPrimitive.content
            }
            assertEquals(2, receivers.toSet().size)
            // The other subscriptions recorded nothing for it.
            assertEquals(
                1,
                broker.getAppEvents(null, listOf("pack"), null, 10).okOrFail().events.size,
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun lastPackSubscriptionRemovalDetachesTheTapOnUnsubscribeOrTtlExpiry() = runBlocking {
        var now = 1_000L
        val registrar = RecordingPackTapRegistrar()
        val broker = McpEventBroker(
            sender = RecordingSender(),
            clock = { now },
            expireScheduler = false,
            processEpoch = "ep-tap-unsub",
            packTapRegistrar = registrar,
        )
        try {
            val packOnly = broker.subscribe("s1", listOf("pack"), null, null, 5).okOrFail()
            val packAndLog = broker.subscribe("s1", listOf("app_log", "pack"), null, null, 5).okOrFail()
            val crashOnly = broker.subscribe("s2", listOf("crash"), null, null, 300).okOrFail()
            assertEquals(1, registrar.attaches.get())

            // Removing one of two pack subscriptions keeps the tap.
            assertTrue(broker.unsubscribe("s1", packOnly.subscriptionId).okOrFail())
            assertEquals(0, registrar.detaches.get())
            assertEquals(1, registrar.attached.size)
            assertTrue(registrar.emit(packDiagnostic("demo.pack", "still subscribed")))

            // The last pack subscription takes the tap with it; the crash
            // subscription keeps its own listener.
            assertTrue(broker.unsubscribe("s1", packAndLog.subscriptionId).okOrFail())
            assertEquals(1, registrar.detaches.get())
            assertTrue(registrar.attached.isEmpty())
            assertNotNull(CrashHandler.crashEventListener)
            assertEquals(1, broker.activeSubscriptionCount())
            assertFalse(broker.publishPackEvent(packDiagnostic("demo.pack", "after last pack subscription")))

            // A new pack subscription attaches it again.
            broker.subscribe("s3", listOf("pack"), null, null, 5).okOrFail()
            assertEquals(2, registrar.attaches.get())
            assertEquals(1, registrar.attached.size)

            // TTL expiry of the last pack subscription detaches it while the
            // long-lived crash subscription stays.
            now = 6_001L
            broker.expireDue()
            assertEquals(2, registrar.detaches.get())
            assertTrue(registrar.attached.isEmpty())
            assertEquals(1, broker.activeSubscriptionCount())
            assertNotNull(CrashHandler.crashEventListener)
            assertFalse(broker.publishPackEvent(packDiagnostic("demo.pack", "after ttl")))
        } finally {
            broker.closeAll()
        }
        assertNull(CrashHandler.crashEventListener)
        assertEquals(2, registrar.detaches.get())
    }

    @Test
    fun lastPackSubscriptionRemovalDetachesTheTapOnSessionCloseOrCloseAll() = runBlocking {
        val registrar = RecordingPackTapRegistrar()
        val present = AtomicBoolean(true)
        val broker = McpEventBroker(
            sender = RecordingSender(),
            sessionPresent = { present.get() },
            expireScheduler = false,
            processEpoch = "ep-tap-close",
            clock = { 1_000L },
            packTapRegistrar = registrar,
        )
        try {
            broker.subscribe("s1", listOf("pack"), null, null, 60).okOrFail()
            broker.subscribe("s2", listOf("app_log", "pack"), null, null, 60).okOrFail()
            broker.subscribe("s3", listOf("http"), null, null, 60).okOrFail()
            assertEquals(1, registrar.attaches.get())

            // Closing one of two pack sessions keeps the tap.
            broker.closeSession("s1")
            assertEquals(0, registrar.detaches.get())
            assertEquals(1, registrar.attached.size)

            // Closing the session of the last pack subscription detaches it.
            broker.closeSession("s2")
            assertEquals(1, registrar.detaches.get())
            assertTrue(registrar.attached.isEmpty())
            assertNotNull(HttpLogStore.recordListener)

            // A session that disappears is released by its sender, which
            // detaches the tap as well. A queued event wakes a parked sender;
            // a sender that has not checked its session yet releases on its
            // own. Either way every subscription is gone afterwards.
            broker.subscribe("s4", listOf("pack"), null, null, 60).okOrFail()
            assertEquals(2, registrar.attaches.get())
            present.set(false)
            broker.publishPackEvent(packDiagnostic("demo.pack", "wake s4"))
            broker.publishHttpRecord(
                io.legado.app.help.http.HttpLogRecord(
                    id = 11L,
                    time = 3L,
                    method = "GET",
                    path = "/",
                    url = "https://example.com/",
                    statusCode = 200,
                    duration = 3L,
                    requestHeaders = "",
                    requestBody = "",
                    responseHeaders = "",
                    responseBody = "",
                    error = null,
                ),
            )
            awaitUntil(3_000L) { broker.activeSubscriptionCount() == 0 }
            assertEquals(2, registrar.detaches.get())
            assertTrue(registrar.attached.isEmpty())
            assertNull(HttpLogStore.recordListener)

            // closeAll always takes the tap back.
            present.set(true)
            broker.subscribe("s5", listOf("pack"), null, null, 60).okOrFail()
            assertEquals(3, registrar.attaches.get())
        } finally {
            broker.closeAll()
        }
        assertEquals(3, registrar.detaches.get())
        assertTrue(registrar.attached.isEmpty())
        assertNull(AppLog.eventListener)
        assertNull(HttpLogStore.recordListener)
        assertNull(CrashHandler.crashEventListener)
    }

    @Test
    fun packTapEventsEnterTheRingAndFollowPackSubscriptionFilters() = runBlocking {
        val sender = RecordingSender()
        val registrar = RecordingPackTapRegistrar()
        val broker = McpEventBroker(
            sender = sender,
            expireScheduler = false,
            processEpoch = "ep-tap-ring",
            clock = { 1_000L },
            packTapRegistrar = registrar,
        )
        try {
            val demoOnly = broker.subscribe("s1", listOf("pack"), "demo.pack", null, 60).okOrFail()
            val allPacks = broker.subscribe("s2", listOf("app_log", "pack"), null, null, 60).okOrFail()
            val noPack = broker.subscribe("s3", listOf("crash"), null, null, 60).okOrFail()

            assertTrue(registrar.emit(packDiagnostic("demo.pack", "demo diagnostic")))
            assertTrue(registrar.emit(packDiagnostic("other.pack", "other diagnostic")))
            assertTrue(registrar.emit(packDiagnostic(null, "global diagnostic")))
            // demoOnly receives 1 event, allPacks all 3, noPack none.
            sender.awaitCount(4)

            // Each pack subscription receives exactly the events it matches.
            val bySubscription = sender.notifications.indices
                .map { sender.dataAt(it) }
                .groupBy { it["subscriptionId"]!!.jsonPrimitive.content }
            assertEquals(setOf(demoOnly.subscriptionId, allPacks.subscriptionId), bySubscription.keys)
            assertEquals(1, bySubscription.getValue(demoOnly.subscriptionId).size)
            assertEquals(3, bySubscription.getValue(allPacks.subscriptionId).size)
            assertFalse(bySubscription.containsKey(noPack.subscriptionId))
            assertEquals(
                "demo.pack",
                bySubscription.getValue(demoOnly.subscriptionId).single()["event"]!!.jsonObject["payload"]!!
                    .jsonObject["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content,
            )

            // The notification payload is the whitelisted PackEvent shape.
            val event = bySubscription.getValue(allPacks.subscriptionId)[0]["event"]!!.jsonObject
            assertEquals("pack", event["topic"]!!.jsonPrimitive.content)
            assertEquals("pack.diagnostic", event["type"]!!.jsonPrimitive.content)
            val payload = event["payload"]!!.jsonObject
            assertEquals(
                setOf("atEpochMs", "pack", "requestId", "kind", "code", "level", "message", "path", "network"),
                payload.keys,
            )
            assertEquals("demo.pack", payload["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("demo diagnostic", payload["message"]!!.jsonPrimitive.content)
            assertEquals("req-demo diagnostic", payload["requestId"]!!.jsonPrimitive.content)

            // The ring holds all three in order, readable by topic.
            fun packIdOf(ringEvent: JsonObject): String? =
                (ringEvent["payload"]!!.jsonObject["pack"] as? JsonObject)
                    ?.get("id")?.jsonPrimitive?.content
            val page = broker.getAppEvents(null, listOf("pack"), null, 10).okOrFail()
            assertEquals(
                listOf("1", "2", "3"),
                page.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertEquals(
                listOf("demo.pack", "other.pack", null),
                page.events.map { packIdOf(it) },
            )
            assertEquals(
                listOf("demo diagnostic", "other diagnostic", "global diagnostic"),
                page.events.map { it["payload"]!!.jsonObject["message"]!!.jsonPrimitive.content },
            )
            assertEquals(
                1,
                broker.getAppEvents(null, listOf("pack"), "demo.pack", 10).okOrFail().events.size,
            )
            assertTrue(
                broker.getAppEvents(null, listOf("crash"), null, 10).okOrFail().events.isEmpty(),
            )
            assertEquals("v1:ep-tap-ring:3", page.nextCursor)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun packTapNeverBlocksTheCallerOnLockContentionOrFailure() = runBlocking {
        val holdOnce = AtomicBoolean(false)
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val sender = RecordingSender()
        val registrar = RecordingPackTapRegistrar()
        // The sender coroutine evaluates sessionPresent() while holding the
        // broker lock; parking that call once keeps the lock held by another
        // thread. The producers' own paths never call it, so the test thread
        // is never the one that parks.
        val broker = McpEventBroker(
            sender = sender,
            sessionPresent = { sessionId ->
                if (sessionId == "s-hold" && holdOnce.compareAndSet(true, false)) {
                    lockHeld.countDown()
                    releaseLock.await(5, TimeUnit.SECONDS)
                }
                true
            },
            expireScheduler = false,
            processEpoch = "ep-tap-lock",
            clock = { 1_000L },
            packTapRegistrar = registrar,
        )
        try {
            broker.subscribe("s-hold", listOf("pack"), null, null, 60).okOrFail()
            assertEquals(1, registrar.attached.size)

            // Wake the sender so it re-enters the lock; it then parks inside
            // it. The non-blocking publish is used so this step itself never
            // waits for the lock, whichever thread gets there first.
            holdOnce.set(true)
            broker.publishPackEvent(packDiagnostic("demo.pack", "wake"), waitForLock = false)
            assertTrue("the sender did not take the broker lock", lockHeld.await(3, TimeUnit.SECONDS))

            // While another thread holds the broker lock, the tap path and
            // the non-blocking publish neither wait nor throw. The event is
            // handed off to the next lock owner instead of being published
            // now, so nothing is lost and the order is kept.
            val started = System.nanoTime()
            val viaTap = registrar.emit(packDiagnostic("demo.pack", "contended"))
            val direct = broker.publishPackEvent(packDiagnostic("demo.pack", "contended"), waitForLock = false)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("the tap listener must not throw under contention", viaTap)
            assertTrue("a contended lock hands the event off instead of waiting", direct)
            assertTrue("the tap path blocked for ${elapsedMs}ms", elapsedMs < 500L)
            assertEquals(1, registrar.attached.size)

            releaseLock.countDown()
            // The lock owner drains the handed-off events on its own, in
            // arrival order and without anyone else touching the lock.
            awaitUntil(4_000L) { sender.notifications.size >= 3 }
            // A newer event published afterwards stays behind them.
            assertTrue(broker.publishPackEvent(packDiagnostic("demo.pack", "after release")))
            awaitUntil(4_000L) {
                sender.notifications.isNotEmpty() &&
                    sender.dataAt(sender.notifications.size - 1)["event"]!!.jsonObject["payload"]!!
                        .jsonObject["message"]!!.jsonPrimitive.content == "after release"
            }
            val recorded = broker.getAppEvents(null, listOf("pack"), null, 10).okOrFail()
            fun messageOf(ringEvent: JsonObject): String =
                ringEvent["payload"]!!.jsonObject["message"]!!.jsonPrimitive.content
            assertEquals(
                listOf("wake", "contended", "contended", "after release"),
                recorded.events.map { messageOf(it) },
            )
            assertEquals(
                listOf("1", "2", "3", "4"),
                recorded.events.map { it["seq"]!!.jsonPrimitive.content },
            )
            assertEquals(4, sender.notifications.size)
        } finally {
            releaseLock.countDown()
            broker.closeAll()
        }

        // A registrar that fails to attach never breaks subscribe and never
        // throws into the caller: there is simply no tap.
        val failing = RecordingPackTapRegistrar().apply { failAttach = true }
        val withFailingRegistrar = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-tap-fail",
            clock = { 1_000L },
            packTapRegistrar = failing,
        )
        try {
            val sub = withFailingRegistrar.subscribe("s1", listOf("pack"), null, null, 60).okOrFail()
            assertEquals(1, withFailingRegistrar.activeSubscriptionCount())
            assertEquals(1, failing.attaches.get())
            assertTrue(failing.attached.isEmpty())
            assertFalse(failing.emit(packDiagnostic("demo.pack", "no listener")))
            assertTrue(withFailingRegistrar.unsubscribe("s1", sub.subscriptionId).okOrFail())
        } finally {
            withFailingRegistrar.closeAll()
        }
        assertEquals("nothing was registered, so nothing is detached", 0, failing.detaches.get())

        // A registrar whose detach throws never breaks unsubscribe/closeAll.
        val failingDetach = RecordingPackTapRegistrar().apply { failDetach = true }
        val withFailingDetach = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-tap-fail-detach",
            clock = { 1_000L },
            packTapRegistrar = failingDetach,
        )
        try {
            withFailingDetach.subscribe("s1", listOf("pack"), null, null, 60).okOrFail()
            withFailingDetach.closeSession("s1")
            assertEquals(1, failingDetach.detaches.get())
            assertTrue(failingDetach.attached.isEmpty())
        } finally {
            withFailingDetach.closeAll()
        }
        assertEquals(1, failingDetach.detaches.get())
    }
}
