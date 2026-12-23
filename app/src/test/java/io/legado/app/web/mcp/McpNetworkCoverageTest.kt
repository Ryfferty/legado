package io.legado.app.web.mcp

import io.legado.app.help.http.HttpLogRecord
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpNetworkCoverageTest {

    private fun fakeFeed(): McpPackEventFeed = object : McpPackEventFeed {
        override fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent> = emptyList()
        override fun exists(packId: String): Boolean = true
    }

    @Test
    fun coverageMarksUncoveredStacksAndReflectsProviderAvailability() {
        val withFeed = McpDiagnosticsSource(
            recordingEnabledProvider = { true },
            packEventFeedProvider = { fakeFeed() },
        ).coverage()
        val global = withFeed["globalOkHttp"]!!.jsonObject
        assertTrue(global["available"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(global["recording"]!!.jsonPrimitive.content.toBoolean())
        val packHttp = withFeed["packHttp"]!!.jsonObject
        assertTrue(packHttp["available"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("framework-mediated", packHttp["scope"]!!.jsonPrimitive.content)
        val sourceHttp = withFeed["sourceHttp"]!!.jsonObject
        assertEquals("partially-observable", sourceHttp["status"]!!.jsonPrimitive.content)
        assertTrue(sourceHttp["reason"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals("not-covered", withFeed["webView"]!!.jsonPrimitive.content)
        assertEquals("not-covered", withFeed["importDownloader"]!!.jsonPrimitive.content)
        assertEquals("not-covered", withFeed["nativeSockets"]!!.jsonPrimitive.content)
        assertEquals(
            "best-effort-process-local",
            withFeed["crashDelivery"]!!.jsonPrimitive.content,
        )

        val withoutFeed = McpDiagnosticsSource(
            recordingEnabledProvider = { false },
            packEventFeedProvider = { null },
        ).coverage()
        assertFalse(withoutFeed["globalOkHttp"]!!.jsonObject["recording"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(withoutFeed["packHttp"]!!.jsonObject["available"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("not-covered", withoutFeed["webView"]!!.jsonPrimitive.content)
    }

    @Test
    fun networkSummaryProjectionRestoresTypesAndDropsAllOtherDetails() {
        val details = mapOf(
            "httpSequence" to "12",
            "hop" to "2",
            "transport" to "proxy",
            "proxyEndpoint" to "http://user:pass@proxy.local:8080/path?token=leak-proxy",
            "targetHost" to "api.example.com",
            "method" to "POST",
            "outcome" to "ok",
            "status" to "201",
            "elapsedMs" to "88",
            "url" to "https://api.example.com/secret?token=leak-url",
            "headers" to "Cookie: sid=leak-cookie",
            "cacheKey" to "leak-cache",
            "authorization" to "Bearer leak-auth",
        )
        val summary = McpPackEventProjector.projectNetwork("http.completed", details)
            ?: error("expected network summary")
        assertEquals("http.completed", summary.event)
        assertEquals("12", summary.httpSequence)
        assertEquals(2, summary.hop)
        assertEquals("proxy", summary.transport)
        assertEquals("http://proxy.local:8080", summary.proxyEndpoint)
        assertEquals("api.example.com", summary.targetHost)
        assertEquals("POST", summary.method)
        assertEquals("ok", summary.outcome)
        assertEquals(201, summary.status)
        assertEquals(88L, summary.elapsedMs)
        val json = summary.toJson()
        assertEquals(
            setOf(
                "event",
                "httpSequence",
                "hop",
                "transport",
                "proxyEndpoint",
                "targetHost",
                "method",
                "outcome",
                "status",
                "elapsedMs",
            ),
            json.keys,
        )
        assertTrue(json["httpSequence"]!!.jsonPrimitive.isString)
        assertFalse(json["hop"]!!.jsonPrimitive.isString)
        assertFalse(json["status"]!!.jsonPrimitive.isString)
        assertFalse(json["elapsedMs"]!!.jsonPrimitive.isString)
        val serialized = json.toString()
        listOf("leak-proxy", "leak-url", "leak-cookie", "leak-cache", "leak-auth", "pass@").forEach {
            assertFalse("leaked $it in $serialized", serialized.contains(it))
        }

        val direct = McpPackEventProjector.projectNetwork(
            "http.transport.selected",
            mapOf(
                "httpSequence" to "1",
                "hop" to "1",
                "transport" to "direct",
                "proxyEndpoint" to "http://should-not-appear:8080",
                "targetHost" to "example.com",
                "method" to "GET",
                "outcome" to "direct",
            ),
        ) ?: error("expected direct summary")
        assertNull(direct.proxyEndpoint)
        assertNull(direct.status)
        assertNull(direct.elapsedMs)
        assertFalse(direct.toJson().toString().contains("should-not-appear"))

        assertNull(McpPackEventProjector.projectNetwork("http.completed", details - "httpSequence"))
        assertNull(
            McpPackEventProjector.projectNetwork(
                "http.completed",
                details + ("httpSequence" to "01"),
            ),
        )
        assertNull(
            McpPackEventProjector.projectNetwork(
                "http.completed",
                details + ("hop" to "x"),
            ),
        )
        assertNull(
            McpPackEventProjector.projectNetwork(
                "http.completed",
                details + ("transport" to "ftp"),
            ),
        )
        assertNull(
            McpPackEventProjector.projectNetwork(
                "http.completed",
                details + ("targetHost" to "  "),
            ),
        )
        assertNull(
            McpPackEventProjector.projectNetwork(
                "http.completed",
                details + ("method" to " "),
            ),
        )
        assertNull(McpPackEventProjector.projectNetwork("http.unknown", details))
    }

    @Test
    fun packEventProjectionUsesClosedFieldsAndNeverPassesDetailsThrough() {
        val ref = PackRef(
            id = PackId.require("demo.pack"),
            revision = RevisionId.require("a".repeat(64)),
            epoch = 3L,
        )
        val networkEvent = DiagnosticEvent(
            timestampEpochMs = 500L,
            level = PackLogLevel.WARN,
            message = "http.failed",
            code = null,
            packRef = ref,
            requestId = "req-1",
            path = "mcpTools.demo",
            details = mapOf(
                "httpSequence" to "4",
                "hop" to "1",
                "transport" to "proxy",
                "proxyEndpoint" to "http://proxy.local:8080",
                "targetHost" to "target.example.com",
                "method" to "GET",
                "outcome" to "failed",
                "status" to "500",
                "elapsedMs" to "250",
                "url" to "https://target.example.com/secret?token=secret-1",
                "cookie" to "sid=secret-2",
                "body" to "password=secret-3",
            ),
        )
        val projected = McpPackEventProjector.project(networkEvent)
        assertEquals(500L, projected.atEpochMs)
        assertEquals("network", projected.kind)
        assertEquals("WARN", projected.level)
        assertEquals("req-1", projected.requestId)
        assertEquals("demo.pack", projected.pack?.id)
        assertEquals("a".repeat(64), projected.pack?.revision)
        assertEquals("3", projected.pack?.epoch)
        assertTrue(projected.network != null)
        val json = projected.toJson()
        assertEquals(
            setOf(
                "atEpochMs",
                "pack",
                "requestId",
                "kind",
                "code",
                "level",
                "message",
                "path",
                "network",
            ),
            json.keys,
        )
        val serialized = json.toString()
        listOf("secret-1", "secret-2", "secret-3", "password").forEach {
            assertFalse("leaked $it in $serialized", serialized.contains(it))
        }

        val diagnostic = DiagnosticEvent(
            timestampEpochMs = 600L,
            level = PackLogLevel.DEBUG,
            message = "load failed token=secret-4",
            code = PackErrorCode.LOAD_FAILED,
            packRef = ref,
            requestId = null,
            path = null,
            details = mapOf("token" to "secret-5", "url" to "https://x.example/secret"),
        )
        val diagProjected = McpPackEventProjector.project(diagnostic)
        assertEquals("diagnostic", diagProjected.kind)
        assertEquals("INFO", diagProjected.level)
        assertEquals("LOAD_FAILED", diagProjected.code)
        assertNull(diagProjected.network)
        assertFalse(diagProjected.message.contains("secret-4"))
        assertFalse(diagProjected.toJson().toString().contains("secret-5"))
        assertFalse(diagProjected.toJson().toString().contains("x.example"))
        assertEquals(
            setOf("atEpochMs", "pack", "requestId", "kind", "code", "level", "message", "path", "network"),
            diagProjected.toJson().keys,
        )
    }

    @Test
    fun httpPayloadProjectionWhitelistsFieldsOnly() = kotlinx.coroutines.runBlocking {
        val record = HttpLogRecord(
            id = 7L,
            time = 1_234L,
            method = "GET",
            path = "/secret/path",
            url = "https://user:pass@api.example.com:8443/secret/path?token=query-secret#frag",
            statusCode = 200,
            duration = 55L,
            requestHeaders = "Authorization: Bearer header-secret",
            requestBody = "password=body-secret",
            responseHeaders = "Set-Cookie: sid=cookie-secret",
            responseBody = "token=response-secret",
            error = null,
        )
        val sender = RecordingSender()
        val active = McpEventBroker(sender = sender, expireScheduler = false)
        try {
            assertTrue(active.subscribe("s1", listOf("http"), null, null, 60) is McpResult.Ok)
            assertTrue(active.publishHttpRecord(record))
            sender.awaitCount(1)
            val data = sender.dataAt(0)
            val event = data["event"]!!.jsonObject
            assertEquals("http", event["topic"]!!.jsonPrimitive.content)
            val payload = event["payload"]!!.jsonObject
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
                payload.keys,
            )
            assertEquals("7", payload["recordId"]!!.jsonPrimitive.content)
            assertTrue(payload["recordId"]!!.jsonPrimitive.isString)
            assertEquals("GET", payload["method"]!!.jsonPrimitive.content)
            assertEquals("api.example.com", payload["host"]!!.jsonPrimitive.content)
            assertEquals("200", payload["status"]!!.jsonPrimitive.content)
            assertEquals("55", payload["durationMs"]!!.jsonPrimitive.content)
            assertTrue(payload["errorType"] is JsonNull)
            assertEquals("global-okhttp", payload["stack"]!!.jsonPrimitive.content)
            assertTrue(payload["redacted"]!!.jsonPrimitive.content.toBoolean())
            val serialized = data.toString()
            listOf(
                "query-secret",
                "header-secret",
                "body-secret",
                "cookie-secret",
                "response-secret",
                "user:pass",
                "/secret/path",
                "Authorization",
                "Cookie",
            ).forEach { sentinel ->
                assertFalse("leaked $sentinel in $serialized", serialized.contains(sentinel))
            }
        } finally {
            active.closeAll()
        }
    }
}
