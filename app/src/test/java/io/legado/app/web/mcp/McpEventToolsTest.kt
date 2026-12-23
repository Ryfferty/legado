package io.legado.app.web.mcp

import io.legado.pack.api.DiagnosticEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpEventToolsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun feedWith(vararg ids: String): McpPackEventFeed = object : McpPackEventFeed {
        override fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent> = emptyList()
        override fun exists(packId: String): Boolean = packId in ids
    }

    private fun source(
        feed: McpPackEventFeed? = feedWith("demo.pack"),
        crashDir: File? = null,
    ): McpDiagnosticsSource = McpDiagnosticsSource(
        processEpoch = "ep-tools",
        wallClock = { 1L },
        recordingEnabledProvider = { true },
        packEventFeedProvider = { feed },
        crashReader = if (crashDir == null) {
            McpCrashReader(crashDirProvider = { null })
        } else {
            McpCrashReader(crashDirProvider = { crashDir })
        },
    )

    @Test
    fun subscribeReturnsFieldsCoverageAndRejectsInvalidArguments() = runBlocking {
        val broker = McpEventBroker(
            sender = RecordingSender(),
            clock = { 1_000L },
            expireScheduler = false,
            processEpoch = "ep-tools",
        )
        try {
            val tools = McpEventTools(broker, source())
            val result = tools.subscribeAppEvents(
                "s1",
                buildJsonObject {
                    putJsonArray("topics") {
                        add(JsonPrimitive("app_log"))
                        add(JsonPrimitive("http"))
                    }
                    put("ttlSec", 30)
                },
            )
            assertEquals("OK", result.codeName())
            assertFalse(result.isError == true)
            val data = result.dataJson()
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(data["subscriptionId"]!!.jsonPrimitive.content.isNotBlank())
            assertEquals("ep-tools", data["processEpoch"]!!.jsonPrimitive.content)
            assertEquals("v1:ep-tools:0", data["cursor"]!!.jsonPrimitive.content)
            assertEquals(31_000L, data["expiresAtEpochMs"]!!.jsonPrimitive.content.toLong())
            assertEquals(
                listOf("app_log", "http"),
                data["topics"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            val coverage = data["coverage"]!!.jsonObject
            assertEquals("not-covered", coverage["webView"]!!.jsonPrimitive.content)
            assertEquals("not-covered", coverage["importDownloader"]!!.jsonPrimitive.content)
            assertEquals("not-covered", coverage["nativeSockets"]!!.jsonPrimitive.content)
            assertEquals(
                "best-effort-process-local",
                coverage["crashDelivery"]!!.jsonPrimitive.content,
            )
            assertTrue(
                coverage["globalOkHttp"]!!.jsonObject["recording"]!!.jsonPrimitive.content.toBoolean(),
            )
            assertTrue(
                coverage["packHttp"]!!.jsonObject["available"]!!.jsonPrimitive.content.toBoolean(),
            )

            suspend fun invalid(args: JsonObject) {
                val response = tools.subscribeAppEvents("s2", args)
                assertEquals("INVALID_REQUEST", response.codeName())
                assertTrue(response.isError == true)
                val failureData = response.dataJson()
                assertEquals(1, failureData["schemaVersion"]!!.jsonPrimitive.content.toInt())
                assertTrue(failureData["reason"]!!.jsonPrimitive.content.isNotBlank())
                assertTrue(failureData["guidance"] is JsonNull)
            }
            invalid(buildJsonObject { })
            invalid(
                buildJsonObject {
                    putJsonArray("topics") { }
                },
            )
            invalid(
                buildJsonObject {
                    putJsonArray("topics") {
                        add(JsonPrimitive("app_log"))
                        add(JsonPrimitive("app_log"))
                    }
                },
            )
            invalid(buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("bogus")) } })
            invalid(buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("app_log")) }; put("ttlSec", 4) })
            invalid(buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("app_log")) }; put("ttlSec", 301) })
            invalid(
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("packId", "demo.pack")
                },
            )
            invalid(
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("extra", true)
                },
            )
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun subscribePackIdRequiresKnownPackWhenFeedIsAvailable() = runBlocking {
        val broker = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-pack",
        )
        try {
            val tools = McpEventTools(broker, source(feed = feedWith("demo.pack")))
            val ok = tools.subscribeAppEvents(
                "s1",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("pack")) }
                    put("packId", "demo.pack")
                },
            )
            assertEquals("OK", ok.codeName())
            val missing = tools.subscribeAppEvents(
                "s1",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("pack")) }
                    put("packId", "unknown.pack")
                },
            )
            assertEquals("PACK_NOT_FOUND", missing.codeName())
            assertTrue(missing.isError == true)
            assertEquals(1, missing.dataJson()["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(missing.dataJson()["reason"]!!.jsonPrimitive.content.isNotBlank())
            val invalid = tools.subscribeAppEvents(
                "s1",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("pack")) }
                    put("packId", "Bad Id")
                },
            )
            assertEquals("INVALID_REQUEST", invalid.codeName())
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun unsubscribeAndGetAppEventsEnvelopes() = runBlocking {
        val broker = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-tools",
            clock = { 1_000L },
        )
        try {
            val tools = McpEventTools(broker, source())
            val subResult = tools.subscribeAppEvents(
                "s1",
                buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("app_log")) } },
            )
            val subId = subResult.dataJson()["subscriptionId"]!!.jsonPrimitive.content

            val removed = tools.unsubscribeAppEvents(
                "s1",
                buildJsonObject { put("subscriptionId", subId) },
            )
            assertEquals("OK", removed.codeName())
            val removedData = removed.dataJson()
            assertEquals(1, removedData["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertEquals(subId, removedData["subscriptionId"]!!.jsonPrimitive.content)
            assertTrue(removedData["removed"]!!.jsonPrimitive.content.toBoolean())

            val repeated = tools.unsubscribeAppEvents(
                "s1",
                buildJsonObject { put("subscriptionId", subId) },
            )
            assertEquals("OK", repeated.codeName())
            assertFalse(repeated.dataJson()["removed"]!!.jsonPrimitive.content.toBoolean())

            val wrongSession = tools.unsubscribeAppEvents(
                "s2",
                buildJsonObject { put("subscriptionId", subId) },
            )
            assertEquals("SUBSCRIPTION_NOT_FOUND", wrongSession.codeName())
            assertTrue(wrongSession.isError == true)
            assertEquals(1, wrongSession.dataJson()["schemaVersion"]!!.jsonPrimitive.content.toInt())

            val unknown = tools.unsubscribeAppEvents(
                "s1",
                buildJsonObject { put("subscriptionId", "sub_unknown") },
            )
            assertEquals("SUBSCRIPTION_NOT_FOUND", unknown.codeName())

            val events = tools.getAppEvents()
            assertEquals("OK", events.codeName())
            val eventsData = events.dataJson()
            assertEquals(1, eventsData["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertEquals("ep-tools", eventsData["processEpoch"]!!.jsonPrimitive.content)
            assertTrue(eventsData["events"] is JsonArray)
            assertEquals(0, eventsData["events"]!!.jsonArray.size)
            assertTrue(eventsData["nextCursor"]!!.jsonPrimitive.content.startsWith("v1:ep-tools:"))
            assertFalse(eventsData["hasMore"]!!.jsonPrimitive.content.toBoolean())
            assertTrue(eventsData["coverage"]!!.jsonObject.containsKey("webView"))

            assertEquals(
                "INVALID_REQUEST",
                tools.getAppEvents(buildJsonObject { put("after", "bad") }).codeName(),
            )
            assertEquals(
                "INVALID_REQUEST",
                tools.getAppEvents(buildJsonObject { put("limit", 201) }).codeName(),
            )
            assertEquals(
                "INVALID_REQUEST",
                tools.getAppEvents(buildJsonObject { putJsonArray("topics") { } }).codeName(),
            )
            assertEquals(
                "INVALID_REQUEST",
                tools.getAppEvents(
                    buildJsonObject {
                        putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                        put("packId", "demo.pack")
                    },
                ).codeName(),
            )
            assertEquals(
                "OK",
                tools.getAppEvents(
                    buildJsonObject {
                        putJsonArray("topics") { add(JsonPrimitive("pack")) }
                        put("packId", "demo.pack")
                    },
                ).codeName(),
            )
            val expired = tools.getAppEvents(buildJsonObject { put("after", "v1:other:0") })
            assertEquals("CURSOR_EXPIRED", expired.codeName())
            val expiredData = expired.dataJson()
            assertEquals(1, expiredData["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertEquals("cursor-expired", expiredData["reason"]!!.jsonPrimitive.content)
            assertFalse(expiredData["guidance"] is JsonNull)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun firstCrashSubscriptionReplaysExistingSummariesAsReplayedOnlyOnce() = runBlocking {
        val crashDir = temp.newFolder("event-crash")
        File(crashDir, "crash-2026-01-01-00-00-00-1767225600000.log")
            .writeText("java.lang.Boom: token=replay-secret")
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 5_000L },
            expireScheduler = false,
            processEpoch = "ep-crash",
        )
        try {
            val tools = McpEventTools(broker, source(crashDir = crashDir))
            val first = tools.subscribeAppEvents(
                "s1",
                buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("crash")) } },
            )
            assertEquals("OK", first.codeName())
            sender.awaitCount(1)
            val data = sender.dataAt(0)
            assertEquals(
                first.dataJson()["subscriptionId"]!!.jsonPrimitive.content,
                data["subscriptionId"]!!.jsonPrimitive.content,
            )
            val event = data["event"]!!.jsonObject
            assertEquals("crash", event["topic"]!!.jsonPrimitive.content)
            val payload = event["payload"]!!.jsonObject
            assertEquals("crash-2026-01-01-00-00-00-1767225600000.log", payload["id"]!!.jsonPrimitive.content)
            assertEquals("replayed", payload["phase"]!!.jsonPrimitive.content)
            assertFalse(payload["summary"]!!.jsonPrimitive.content.contains("replay-secret"))
            assertFalse(payload["truncated"]!!.jsonPrimitive.content.toBoolean())
            assertTrue(payload["summary"]!!.jsonPrimitive.content.contains("Boom"))

            val second = tools.subscribeAppEvents(
                "s2",
                buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("crash")) } },
            )
            assertEquals("OK", second.codeName())
            delay(200L)
            assertEquals(1, sender.notifications.size)
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun crashReplayClaimIsReleasedWhenSubscriptionDisappearsBeforeDelivery() = runBlocking {
        val crashDir = temp.newFolder("event-crash-claim")
        File(crashDir, "crash-2026-01-01-00-00-00-1767225600000.log")
            .writeText("java.lang.Boom: token=replay-secret")
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 5_000L },
            expireScheduler = false,
            processEpoch = "ep-claim",
        )
        var closeDuringRead = true
        val reader = McpCrashReader(
            crashDirProvider = {
                if (closeDuringRead) {
                    closeDuringRead = false
                    // The claiming subscription disappears between claim and
                    // delivery; the one-time replay claim must not be consumed.
                    broker.closeSession("s1")
                }
                crashDir
            },
        )
        val src = McpDiagnosticsSource(
            processEpoch = "ep-claim",
            wallClock = { 1L },
            recordingEnabledProvider = { true },
            packEventFeedProvider = { null },
            crashReader = reader,
        )
        try {
            val tools = McpEventTools(broker, src)
            val first = tools.subscribeAppEvents(
                "s1",
                buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("crash")) } },
            )
            assertEquals("OK", first.codeName())
            assertEquals(0, broker.activeSubscriptionCount())
            delay(100L)
            assertTrue(sender.notifications.isEmpty())

            val second = tools.subscribeAppEvents(
                "s2",
                buildJsonObject { putJsonArray("topics") { add(JsonPrimitive("crash")) } },
            )
            assertEquals("OK", second.codeName())
            sender.awaitCount(1)
            val payload = sender.dataAt(0)["event"]!!.jsonObject["payload"]!!.jsonObject
            assertEquals("replayed", payload["phase"]!!.jsonPrimitive.content)
            assertFalse(payload["summary"]!!.jsonPrimitive.content.contains("replay-secret"))
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun subscribeRejectsExpiredAfterCursor() = runBlocking {
        val broker = McpEventBroker(
            sender = RecordingSender(),
            expireScheduler = false,
            processEpoch = "ep-tools",
        )
        try {
            val tools = McpEventTools(broker, source())
            val result = tools.subscribeAppEvents(
                "s1",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("after", "v1:other-process:0")
                },
            )
            assertEquals("CURSOR_EXPIRED", result.codeName())
            val data = result.dataJson()
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
            assertFalse(data["guidance"] is JsonNull)
        } finally {
            broker.closeAll()
        }
    }
}
