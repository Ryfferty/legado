package io.legado.app.web.mcp


import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.sse.ServerSentEvent
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.sse
import io.ktor.server.testing.testApplication
import io.legado.app.constant.AppLog
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
/**
 * 批九 W4-B G 组回归（`McpDebugControlDeviceTest.appEventSubscriptionPushesNotificationAndCleansUpOverRealSse`
 * 「DELETE 会话后订阅监听器应摘除」超时的 JVM 复现）。
 *
 * 真实 `mcpStreamableHttp` 传输下会话有两个互不相同的 id：客户端看到的
 * `Mcp-Session-Id`（`StreamableHttpServerTransport.sessionId`）与 SDK
 * `ServerSession.sessionId`（`Server.sessions` 的键，也是工具处理器里的
 * `ClientConnection.sessionId`；订阅与导入预览都以它为键）。`DELETE /mcp`
 * 拦截器只能拿到前者，而 SDK 在拦截器运行前就已把会话从 `Server.sessions`
 * 移除。本测试用与 `McpService` 同形的接线（`trackMcpSessionTermination` →
 * `lifecycle.closeSession`）证明：通过真实 HTTP `DELETE /mcp` 终止会话后，
 * 按 `ServerSession` id 记账的订阅、监听器与导入预览全部被释放。
 *
 * 批九 W7 P1-01 回归
 * （`sseStreamCloseWithoutDeleteReleasesSubscriptionsAndImportPreview`）：真实
 * `GET /mcp` 事件流建立后客户端直接断开、不发 `DELETE /mcp`，该会话的订阅、
 * 监听器与导入预览同样必须被释放（接线 `trackMcpSseSessionEnd` →
 * `lifecycle.onSseSessionEnded`）；带同一会话 id 但被拒绝的 GET 不得释放。
 */
class McpSessionTerminationMappingTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun deleteOverRealTransportReleasesSubscriptionsKeyedByServerSessionId() = testApplication {
        val root = temp.newFolder()
        val authState = McpAuthState(McpAuthSnapshot(required = true, token = TOKEN, generation = 7L))
        val importManager = RecordingImportManager()
        val importCacheDir = File(root, "import-cache")
        lateinit var sdkServer: Server
        lateinit var eventBroker: McpEventBroker
        lateinit var previewStore: McpImportPreviewStore
        lateinit var runtimeLifecycle: McpRuntimeLifecycle

        application {
            // One shared Server for every client session, like McpToolServer.create().
            sdkServer = newServer()
            eventBroker = McpEventBroker(
                sender = McpEventSender { _, _ -> true },
                sessionPresent = { sdkServer.sessions.containsKey(it) },
                expireScheduler = false,
            )
            previewStore = McpImportPreviewStore()
            val importTools = McpPackImportTools(
                managerProvider = { importManager },
                store = previewStore,
                cacheDirProvider = { importCacheDir },
                sessionPresent = { sdkServer.sessions.containsKey(it) },
            )
            runtimeLifecycle = McpRuntimeLifecycle(server = sdkServer, broker = eventBroker, importTools = importTools)
            val diagnosticsSource = McpDiagnosticsSource(
                processEpoch = "ep-session-termination",
                wallClock = { 1L },
                recordingEnabledProvider = { true },
                packEventFeedProvider = { null },
                crashReader = McpCrashReader(crashDirProvider = { null }),
            )
            val registry = McpToolRegistry(
                host = SessionTrackingToolHost(SdkServerToolHost(sdkServer), runtimeLifecycle),
                reservedNames = emptySet(),
                authSnapshotProvider = { authState.snapshot() },
                builtinPermissionsProvider = { McpBuiltinPermissionStore(File(root, "builtin.json")) },
            )
            McpWaveNineWiring.registerDiagnosticAndEventTools(
                registry,
                McpDiagnosticsTools(diagnosticsSource),
                McpEventTools(eventBroker, diagnosticsSource),
            )
            importTools.register(registry)
            sdkServer.onClose { runtimeLifecycle.closeAll() }

            configureMcp(
                authSnapshotProvider = { authState.snapshot() },
                unauthorizedMessage = { "unauthorized" },
                allowedHosts = listOf("localhost"),
                allowedOrigins = listOf("http://localhost"),
            ) {
                sdkServer
            }
            // Same wiring as McpService.upMcpServer(): the interceptor sees the
            // transport session id (Mcp-Session-Id header), never the ServerSession id.
            trackMcpSessionTermination { sessionId ->
                runtimeLifecycle.closeSession(sessionId)
            }
        }

        try {
            // ---- initialize over the real transport ----
            val headerSessionId = initializeSession(client)
            assertTrue(headerSessionId.isNotBlank())
            assertEquals(1, sdkServer.sessions.size)
            val serverSessionId = sdkServer.sessions.keys.single()
            assertNotEquals(
                "Mcp-Session-Id header must differ from the ServerSession id",
                serverSessionId,
                headerSessionId,
            )
            assertFalse(
                "the transport id must not be a Server.sessions key",
                sdkServer.sessions.containsKey(headerSessionId),
            )
            val transport = sdkServer.sessions.getValue(serverSessionId).transport
            assertTrue("expected a Streamable HTTP transport", transport is StreamableHttpServerTransport)
            assertEquals(
                "the header id is the transport session id",
                headerSessionId,
                (transport as StreamableHttpServerTransport).sessionId,
            )
            assertTrue(runtimeLifecycle.trackedSessionIds().isEmpty())

            // ---- subscribe: keyed by the ServerSession id ----
            val subscribe = callTool(
                client,
                id = 2,
                name = "subscribe_app_events",
                arguments = buildJsonObject {
                    put("topics", buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 60)
                },
                sessionId = headerSessionId,
            )
            assertEquals("subscribe failed: $subscribe", "OK", envelopeCode(subscribe))
            assertEquals(1, eventBroker.activeSubscriptionCount())
            assertNotNull("the subscription must attach the AppLog listener", AppLog.eventListener)
            assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())
            assertFalse(headerSessionId in runtimeLifecycle.trackedSessionIds())

            // ---- pending import preview: keyed by the ServerSession id ----
            importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.session-termination") }
            val prepare = callTool(
                client,
                id = 3,
                name = "pack_import_prepare",
                arguments = prepareBytesArguments(byteArrayOf(1, 2, 3)),
                sessionId = headerSessionId,
            )
            assertEquals("prepare failed: $prepare", "OK", envelopeCode(prepare))
            assertEquals(1, previewStore.activeCount())
            assertEquals(1, previewStore.sessionActiveCount(serverSessionId))
            assertEquals(0, previewStore.sessionActiveCount(headerSessionId))
            val discardsBefore = importManager.discardCalls.size

            // ---- DELETE /mcp carries the transport session id ----
            val delete = client.request(McpAccess.PATH) {
                method = HttpMethod.Delete
                header(HttpHeaders.Host, "localhost")
                header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, headerSessionId)
                header(McpAccess.TOKEN_HEADER, TOKEN)
            }
            assertTrue("DELETE /mcp must succeed, was ${delete.status}", delete.status.value in 200..299)
            assertTrue(
                "the SDK removes the closed session before the interceptor runs",
                sdkServer.sessions.isEmpty(),
            )

            awaitUntil(5_000, "DELETE /mcp must release the session's subscriptions and listeners") {
                eventBroker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
            }
            awaitUntil(5_000, "DELETE /mcp must drop the closed session from the lifecycle") {
                serverSessionId !in runtimeLifecycle.trackedSessionIds()
            }
            // The import release runs asynchronously on the lifecycle scope.
            awaitUntil(5_000, "DELETE /mcp must release the pending import preview") {
                previewStore.activeCount() == 0 &&
                    importManager.discardCalls.size == discardsBefore + 1
            }
            assertNull(AppLog.eventListener)
        } finally {
            runCatching { runtimeLifecycle.closeAll() }
            runCatching { runBlocking { sdkServer.close() } }
        }
    }

    /**
     * 批九 W7 P1-01 回归：已建立的真实 `GET /mcp` 事件流在客户端直接断开（不发
     * `DELETE /mcp`）后，该会话按 `ServerSession` id 记账的订阅、监听器与导入
     * 预览必须被释放；被拒绝的 GET 带同一会话 id 不得释放。接线与
     * `McpService.upMcpServer()` 同形（`trackMcpSseSessionEnd` →
     * `lifecycle.onSseSessionEnded`）。
     *
     * 使用真实 CIO 引擎而不是 `testApplication`：进程内测试引擎在事件流结束前
     * 不会把 `GET /mcp` 的响应交给客户端，无法“先确认流建立、再由客户端断开”。
     * CIO 只有向连接写入时才能发现对端已断开，所以事件流带 SDK 心跳（这里用很短
     * 的周期以便有界等待，生产为 [MCP_SSE_HEARTBEAT_PERIOD]）。
     */
    @Test
    fun sseStreamCloseWithoutDeleteReleasesSubscriptionsAndImportPreview() = runBlocking {
        val root = temp.newFolder()
        val authState = McpAuthState(McpAuthSnapshot(required = true, token = TOKEN, generation = 7L))
        val importManager = RecordingImportManager()
        val importCacheDir = File(root, "import-cache")
        // One shared Server for every client session, like McpToolServer.create().
        val sdkServer = newServer()
        // No TTL scheduler: whatever is released below is released by the stream end.
        val eventBroker = McpEventBroker(
            sender = McpEventSender { _, _ -> true },
            sessionPresent = { sdkServer.sessions.containsKey(it) },
            expireScheduler = false,
        )
        val previewStore = McpImportPreviewStore()
        val importTools = McpPackImportTools(
            managerProvider = { importManager },
            store = previewStore,
            cacheDirProvider = { importCacheDir },
            sessionPresent = { sdkServer.sessions.containsKey(it) },
        )
        val runtimeLifecycle = McpRuntimeLifecycle(server = sdkServer, broker = eventBroker, importTools = importTools)
        val diagnosticsSource = McpDiagnosticsSource(
            processEpoch = "ep-sse-stream-close",
            wallClock = { 1L },
            recordingEnabledProvider = { true },
            packEventFeedProvider = { null },
            crashReader = McpCrashReader(crashDirProvider = { null }),
        )
        val registry = McpToolRegistry(
            host = SessionTrackingToolHost(SdkServerToolHost(sdkServer), runtimeLifecycle),
            reservedNames = emptySet(),
            authSnapshotProvider = { authState.snapshot() },
            builtinPermissionsProvider = { McpBuiltinPermissionStore(File(root, "builtin.json")) },
        )
        McpWaveNineWiring.registerDiagnosticAndEventTools(
            registry,
            McpDiagnosticsTools(diagnosticsSource),
            McpEventTools(eventBroker, diagnosticsSource),
        )
        importTools.register(registry)
        sdkServer.onClose { runtimeLifecycle.closeAll() }

        val allowedHosts = McpAccess.allowedHosts(emptyList())
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            configureMcp(
                authSnapshotProvider = { authState.snapshot() },
                unauthorizedMessage = { "unauthorized" },
                allowedHosts = allowedHosts,
                allowedOrigins = McpAccess.allowedOrigins(allowedHosts),
                sseHeartbeatPeriod = 200.milliseconds,
            ) {
                sdkServer
            }
            trackMcpSessionTermination { sessionId ->
                runtimeLifecycle.closeSession(sessionId)
            }
            // Same wiring as McpService.upMcpServer(): the observer sees the
            // transport session id (Mcp-Session-Id header) of the stream.
            trackMcpSseSessionEnd { sessionId ->
                runtimeLifecycle.onSseSessionEnded(sessionId)
            }
        }
        server.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().first().port
            val endpoint = "http://127.0.0.1:$port${McpAccess.PATH}"

            // (status, body, Mcp-Session-Id header) of one JSON-RPC POST.
            suspend fun postMcp(body: String, sessionId: String? = null): Triple<Int, String, String?> =
                withContext(Dispatchers.IO) {
                    val connection = URI(endpoint).toURL().openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "POST"
                        connection.connectTimeout = 5_000
                        connection.readTimeout = 5_000
                        connection.setRequestProperty("Accept", "application/json, text/event-stream")
                        connection.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
                        sessionId?.let { connection.setRequestProperty("Mcp-Session-Id", it) }
                        connection.setRequestProperty(McpAccess.TOKEN_HEADER, TOKEN)
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        val status = connection.responseCode
                        val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                            ?.bufferedReader(Charsets.UTF_8)
                            ?.use { it.readText() }
                            .orEmpty()
                        Triple(status, text, connection.getHeaderField("Mcp-Session-Id"))
                    } finally {
                        connection.disconnect()
                    }
                }

            /** Calls one tool over the real transport and returns its `structuredContent` envelope. */
            suspend fun callTool(id: Int, name: String, arguments: JsonObject, sessionId: String): JsonObject {
                val (status, body, _) = postMcp(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        put("method", "tools/call")
                        put(
                            "params",
                            buildJsonObject {
                                put("name", name)
                                put("arguments", arguments)
                            },
                        )
                    }.toString(),
                    sessionId,
                )
                assertEquals("tools/call $name HTTP status", HttpStatusCode.OK.value, status)
                val result = Json.parseToJsonElement(body).jsonObject["result"]?.jsonObject
                assertNotNull("tools/call $name returned no result: $body", result)
                val envelope = result!!["structuredContent"]?.jsonObject
                assertNotNull("tools/call $name returned no structuredContent: $result", envelope)
                return envelope!!
            }

            /**
             * The empty `data:` frame the SDK sends once it accepted a `GET /mcp` stream.
             * The `: heartbeat` comment frames of the SSE heartbeat carry no data.
             */
            fun isStreamFlushFrame(line: String): Boolean =
                line.startsWith("data:") && line.removePrefix("data:").isBlank()

            // ---- initialize over the real transport ----
            val (initStatus, _, sessionIdHeader) = postMcp(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"w7-p1-01-test","version":"1"}}}""",
            )
            assertEquals(HttpStatusCode.OK.value, initStatus)
            assertNotNull("initialize must return Mcp-Session-Id", sessionIdHeader)
            val headerSessionId: String = sessionIdHeader!!
            val (initializedStatus, _, _) = postMcp(
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                headerSessionId,
            )
            assertTrue("initialized notification must be accepted, was $initializedStatus", initializedStatus in 200..299)
            assertEquals(1, sdkServer.sessions.size)
            val serverSessionId = sdkServer.sessions.keys.single()

            // ---- subscribe: keyed by the ServerSession id ----
            val subscribe = callTool(
                id = 2,
                name = "subscribe_app_events",
                arguments = buildJsonObject {
                    put("topics", buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 60)
                },
                sessionId = headerSessionId,
            )
            assertEquals("subscribe failed: $subscribe", "OK", envelopeCode(subscribe))
            assertEquals(1, eventBroker.activeSubscriptionCount())
            assertNotNull("the subscription must attach the AppLog listener", AppLog.eventListener)
            assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())

            // ---- pending import preview: keyed by the ServerSession id ----
            importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.sse-stream-close") }
            val prepare = callTool(
                id = 3,
                name = "pack_import_prepare",
                arguments = prepareBytesArguments(byteArrayOf(1, 2, 3)),
                sessionId = headerSessionId,
            )
            assertEquals("prepare failed: $prepare", "OK", envelopeCode(prepare))
            assertEquals(1, previewStore.activeCount())
            assertEquals(1, previewStore.sessionActiveCount(serverSessionId))
            assertEquals(0, previewStore.sessionActiveCount(headerSessionId))
            val discardsBefore = importManager.discardCalls.size

            // ---- open the real GET /mcp event stream of that session ----
            val stream = withContext(Dispatchers.IO) {
                val connection = URI(endpoint).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Accept", "text/event-stream")
                connection.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
                connection.setRequestProperty("Mcp-Session-Id", headerSessionId)
                connection.setRequestProperty(McpAccess.TOKEN_HEADER, TOKEN)
                assertEquals("GET /mcp must open the event stream", HttpStatusCode.OK.value, connection.responseCode)
                assertTrue(
                    "GET /mcp must answer with text/event-stream, was ${connection.contentType}",
                    connection.contentType.orEmpty().contains("text/event-stream", ignoreCase = true),
                )
                connection
            }
            try {
                // The SDK flushes the stream with an empty `data:` frame once it accepted
                // the session and the Accept header; the `: heartbeat` comment frames of
                // the (shortened) SSE heartbeat may come first and carry no data.
                val flushFrame = withContext(Dispatchers.IO) {
                    val reader = stream.inputStream.bufferedReader(Charsets.UTF_8)
                    (1..20).firstNotNullOfOrNull {
                        reader.readLine()?.takeIf { line -> isStreamFlushFrame(line) }
                    }
                }
                assertTrue("expected the SDK's stream flush frame", flushFrame != null)
                // An open stream releases nothing.
                assertEquals(1, eventBroker.activeSubscriptionCount())
                assertNotNull("the open stream must keep the AppLog listener", AppLog.eventListener)
                assertEquals(1, previewStore.activeCount())
                assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())
            } finally {
                // No DELETE /mcp: the client simply goes away.
                runCatching { stream.disconnect() }
            }

            // The end of the stream alone must release the session's resources.
            awaitUntil(5_000, "closing the SSE stream must release the subscriptions and listeners") {
                eventBroker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
            }
            awaitUntil(5_000, "closing the SSE stream must drop the session from the lifecycle") {
                serverSessionId !in runtimeLifecycle.trackedSessionIds()
            }
            // The import release runs asynchronously on the lifecycle scope.
            awaitUntil(5_000, "closing the SSE stream must release the pending import preview") {
                previewStore.activeCount() == 0 &&
                    importManager.discardCalls.size == discardsBefore + 1
            }
            assertNull(AppLog.eventListener)
            assertEquals(0, previewStore.sessionActiveCount(serverSessionId))
            // No DELETE was sent, so the SDK session itself is still alive.
            assertEquals(listOf(serverSessionId), sdkServer.sessions.keys.toList())

            // ---- reverse: re-subscribe, then a rejected GET with the same session id ----
            val resubscribe = callTool(
                id = 4,
                name = "subscribe_app_events",
                arguments = buildJsonObject {
                    put("topics", buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 60)
                },
                sessionId = headerSessionId,
            )
            assertEquals("re-subscribe after the stream end must work: $resubscribe", "OK", envelopeCode(resubscribe))
            assertEquals(1, eventBroker.activeSubscriptionCount())
            assertNotNull("the new subscription must re-attach the AppLog listener", AppLog.eventListener)
            assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())

            val rejectedStatus = withContext(Dispatchers.IO) {
                val connection = URI(endpoint).toURL().openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = 5_000
                    connection.readTimeout = 5_000
                    connection.setRequestProperty("Accept", "text/event-stream")
                    connection.setRequestProperty(McpWaveNineWiring.MCP_SESSION_ID_HEADER, headerSessionId)
                    connection.setRequestProperty(McpAccess.TOKEN_HEADER, "wrong-token")
                    connection.responseCode
                } finally {
                    connection.disconnect()
                }
            }
            assertEquals(HttpStatusCode.Unauthorized.value, rejectedStatus)
            // Give a wrong release time to surface before asserting it did not happen.
            delay(300)
            assertEquals(
                "an unauthorized GET with the same session id must not release the subscription",
                1,
                eventBroker.activeSubscriptionCount(),
            )
            assertNotNull(AppLog.eventListener)
            assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())

            // ---- reverse: a non-SSE GET (authorized, same session id, no text/event-stream) ----
            // The SDK rejects it inside the SSE handler, after the Ktor SSE plugin committed
            // the event-stream response, so the client sees a `200 text/event-stream`
            // response that ends without the SDK's flush frame. No stream was established
            // and nothing may be released.
            val nonSseGet = withContext(Dispatchers.IO) {
                val connection = URI(endpoint).toURL().openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = 5_000
                    connection.readTimeout = 5_000
                    connection.setRequestProperty("Accept", "application/json")
                    connection.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
                    connection.setRequestProperty(McpWaveNineWiring.MCP_SESSION_ID_HEADER, headerSessionId)
                    connection.setRequestProperty(McpAccess.TOKEN_HEADER, TOKEN)
                    val status = connection.responseCode
                    val contentType = connection.contentType.orEmpty()
                    // Reading the body to its end lets the server finish the rejected stream.
                    val flushFrameSeen = runCatching {
                        connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            var seen = false
                            while (!seen) {
                                val line = reader.readLine() ?: break
                                seen = isStreamFlushFrame(line)
                            }
                            seen
                        }
                    }.getOrDefault(false)
                    Triple(status, contentType, flushFrameSeen)
                } finally {
                    connection.disconnect()
                }
            }
            assertEquals(
                "a rejected GET still carries the committed SSE response",
                HttpStatusCode.OK.value,
                nonSseGet.first,
            )
            assertTrue(
                "a rejected GET still carries the committed SSE response, was ${nonSseGet.second}",
                nonSseGet.second.contains("text/event-stream", ignoreCase = true),
            )
            assertFalse(
                "a GET without text/event-stream must not establish an event stream",
                nonSseGet.third,
            )
            delay(300)
            assertEquals(
                "a rejected GET with the same session id must not release the subscription",
                1,
                eventBroker.activeSubscriptionCount(),
            )
            assertNotNull(AppLog.eventListener)
            assertEquals(listOf(serverSessionId), runtimeLifecycle.trackedSessionIds())
        } finally {
            runCatching { server.stop(100, 500) }
            runCatching { runtimeLifecycle.closeAll() }
            runCatching { sdkServer.close() }
        }
    }

    // ------------------------------------------------------------------
    // Batch 9 W7 re-review (r2): stream-end release boundaries
    // ------------------------------------------------------------------

    /**
     * 批九 W7 再核 P1-01-A：被 SDK 拒绝的 `GET /mcp`（没有通过校验、从未发送 data 帧）即使在
     * Ktor SSE 插件已提交 `200 text/event-stream` 之后以 `CancellationException` 结束，也不得
     * 释放 `Mcp-Session-Id` 所指会话的订阅、监听器与导入预览；而被 SDK 接受（已收到 data
     * 帧）的流以取消结束时仍然释放。
     *
     * SDK 的校验路径没有可供测试挂起等待的钩子，因此“校验期间被取消”无法用真实 SDK 确定性
     * 复现；这里用真实的 Ktor `sse` 路由与真实的 `trackMcpSseSessionEnd` 观察者，只把 SDK
     * 的处理器换成一个按字节码事实回放的可控替身（`StreamableHttpServerTransport.
     * handleGetRequest`：先启动心跳，再校验，校验通过后才 `flushSse` 发送空 data 帧并挂起）。
     * 测试引擎在响应体写完后才把响应交给客户端，所以流的结束由替身自己取消来确定，断言
     * 不依赖时序。
     */
    @Test
    fun cancelledRejectedGetDoesNotReleaseSession() = testApplication {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        // The SDK stand-in for `GET /mcp`; each case installs its own handler.
        val streamHandler = AtomicReference<suspend ServerSSESession.() -> Unit>()
        try {
            val connection = newSessionConnection(assembly.server)
            val sessionId = connection.sessionId
            val subscribed = invokeTool(
                assembly,
                connection,
                "subscribe_app_events",
                buildJsonObject {
                    put("topics", buildJsonArray { add(JsonPrimitive("app_log")) })
                    put("ttlSec", 60)
                },
            )
            assertEquals("subscribe failed: $subscribed", "OK", envelopeCode(envelopeOf(subscribed)))
            assembly.importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.rejected-get") }
            val prepared = invokeTool(
                assembly,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(1, 2, 3)),
            )
            assertEquals("prepare failed: $prepared", "OK", envelopeCode(envelopeOf(prepared)))
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(1, assembly.importStore.activeCount())
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())

            application {
                // The SDK's mcpStreamableHttp installs the SSE plugin and
                // answers GET /mcp through its `sse` route; only the handler differs.
                install(SSE)
                routing {
                    sse(McpAccess.PATH) {
                        streamHandler.get().invoke(this)
                    }
                }
                // Same wiring as McpService.upMcpServer(); the observer receives the
                // Mcp-Session-Id header value, which here is the live session's id.
                trackMcpSseSessionEnd { id ->
                    assembly.lifecycle.onSseSessionEnded(id)
                }
            }

            /**
             * One `GET /mcp` against the SDK stand-in. The test engine returns once the
             * response body was written, i.e. once the stream ended.
             */
            suspend fun openStream(): HttpResponse {
                val attempt = runCatching {
                    client.request(McpAccess.PATH) {
                        method = HttpMethod.Get
                        header(HttpHeaders.Host, "localhost")
                        header(HttpHeaders.Accept, "text/event-stream")
                        header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, sessionId)
                    }
                }
                assertTrue("GET /mcp failed: ${attempt.exceptionOrNull()}", attempt.isSuccess)
                return attempt.getOrThrow()
            }

            // ---- a GET the SDK rejects, cancelled while it is still validating ----
            streamHandler.set {
                // The SDK starts the heartbeat before it validates the request,
                // so a comment frame (data == null) may already be on the wire.
                send(ServerSentEvent(data = null, comments = "heartbeat"))
                // Validation did not pass: no data frame is ever sent. The
                // engine stops / the client goes away right now.
                currentCoroutineContext().cancel()
            }
            val rejected = openStream()
            assertEquals(
                "the rejected GET still carries the committed SSE status",
                HttpStatusCode.OK,
                rejected.status,
            )
            val rejectedType = rejected.headers[HttpHeaders.ContentType]
            assertTrue(
                "the rejected GET still carries the committed SSE response, was $rejectedType",
                rejectedType.orEmpty().contains("text/event-stream", ignoreCase = true),
            )
            // The observer ran inside the stream's end; give a wrong release time to surface.
            delay(300)
            assertEquals(
                "a cancelled rejected GET must not release the subscription",
                1,
                assembly.broker.activeSubscriptionCount(),
            )
            assertNotNull(AppLog.eventListener)
            assertEquals(
                "a cancelled rejected GET must not release the import preview",
                1,
                assembly.importStore.activeCount(),
            )
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())

            // ---- an accepted stream (data frame received) ends by cancellation ----
            val discardsBefore = assembly.importManager.discardCalls.size
            streamHandler.set {
                // handleGetRequest after its validation: the empty `data:` flush
                // frame, then the stream is parked until it is cancelled.
                send(data = "")
                delay(50)
                currentCoroutineContext().cancel()
            }
            val accepted = openStream()
            assertEquals(HttpStatusCode.OK, accepted.status)
            awaitUntil(5_000, "the end of an accepted stream must release the subscriptions and listeners") {
                assembly.broker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
            }
            awaitUntil(5_000, "the end of an accepted stream must release the pending import preview") {
                assembly.importStore.activeCount() == 0 &&
                    assembly.importManager.discardCalls.size == discardsBefore + 1
            }
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
        } finally {
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 P1-02：工具处理器阻塞期间该会话的事件流结束，处理器随后才创建订阅与导入
     * 预览；处理器结束后这些资源必须被释放，会话不得残留在跟踪表中。工具经真实
     * `McpToolRegistry` / `SessionTrackingToolHost` 调用，时序全部由信号控制。
     */
    @Test
    fun inFlightToolCallDuringStreamEndDoesNotLeakResources() = runBlocking {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val connection = newSessionConnection(assembly.server)
        val sessionId = connection.sessionId
        assembly.importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.in-flight") }
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val result = CompletableDeferred<CallToolResult>()
        assembly.registerBlockingTool(inFlightTestTool) { request ->
            entered.complete(Unit)
            proceed.await()
            // Resources created by the in-flight call AFTER the stream ended.
            val subscription = assembly.broker.subscribe(sessionId, listOf("app_log"), null, null, 60)
            assertTrue("subscription in the handler failed: $subscription", subscription is McpResult.Ok)
            assembly.importTools.prepareResult(sessionId, request.arguments)
        }
        val call = launch(Dispatchers.Default) {
            result.complete(
                invokeTool(assembly, connection, inFlightTestTool, prepareBytesArguments(byteArrayOf(7, 8, 9))),
            )
        }
        try {
            assertNotNull("the tool call did not start", withTimeoutOrNull(5_000) { entered.await() })
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            val discardsBefore = assembly.importManager.discardCalls.size

            // The event stream ends while the handler is still blocked.
            assembly.lifecycle.onSseSessionEnded(sessionId)
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())

            // The handler continues and creates its resources after the stream end.
            proceed.complete(Unit)
            val envelope = withTimeoutOrNull(5_000) { result.await() }
            assertNotNull("the tool call did not finish", envelope)
            assertEquals(
                "the tool call failed: $envelope",
                "OK",
                envelopeCode(envelopeOf(envelope!!)),
            )
            assertEquals("the handler must have prepared its preview", 1, assembly.importManager.prepareCalls.size)

            // The call that was in flight releases the session again when it ends.
            assertEquals(
                "the subscription created after the stream end must be released",
                0,
                assembly.broker.activeSubscriptionCount(),
            )
            assertNull("the listener created after the stream end must be detached", AppLog.eventListener)
            assertEquals(
                "the preview created after the stream end must be removed",
                0,
                assembly.importStore.activeCount(),
            )
            awaitUntil(5_000, "the staging of the removed preview must be discarded") {
                assembly.importManager.discardCalls.size == discardsBefore + 1
            }
            assertTrue(
                "a terminated session must not stay tracked after its last in-flight call",
                sessionId !in assembly.lifecycle.trackedSessionIds(),
            )
        } finally {
            proceed.complete(Unit)
            runCatching { call.cancelAndJoin() }
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 P1-01-B：事件流结束后，旧释放任务的异步暂存清理尚未运行时，同一会话重新
     * `pack_import_prepare` 的新预览不得被旧清理删除（旧清理只能处理结束那一刻摘除的快照）。
     * 生命周期作用域使用手工调度的 dispatcher，使旧清理确定性地在新预览之后才运行。
     */
    @Test
    fun previewPreparedAfterStreamEndIsNotRemovedByOldCleanup() = runBlocking {
        val dispatcher = ManualDispatcher()
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + dispatcher))
        try {
            val connection = newSessionConnection(assembly.server)
            val sessionId = connection.sessionId
            assembly.importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.preview-snapshot") }

            // A pending preview of the session ...
            val first = invokeTool(
                assembly,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(1, 2, 3)),
            )
            assertEquals("first prepare failed: $first", "OK", envelopeCode(envelopeOf(first)))
            assertEquals(1, assembly.importStore.activeCount())
            val firstToken = assembly.importManager.prepareCalls.single().preview.token

            // ... and the end of its event stream. The staging cleanup of what the
            // session had is queued on the lifecycle scope, not run yet.
            assembly.lifecycle.onSseSessionEnded(sessionId)

            // The same session prepares again BEFORE that cleanup runs.
            val second = invokeTool(
                assembly,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(4, 5, 6)),
            )
            assertEquals("re-prepare after the stream end failed: $second", "OK", envelopeCode(envelopeOf(second)))
            val secondPreviewId = envelopeOf(second).getValue("data").jsonObject
                .getValue("previewId").jsonPrimitive.content
            assertEquals(1, assembly.importStore.activeCount())
            val secondToken = assembly.importManager.prepareCalls.last().preview.token
            assertNotEquals(firstToken, secondToken)

            // Now the old cleanup runs: it must only discard the first preview's staging.
            awaitUntil(5_000, "the old cleanup must discard the staging of the preview it detached") {
                dispatcher.runAll()
                assembly.importManager.discardCalls.contains(firstToken)
            }
            delay(200)
            dispatcher.runAll()
            assertEquals(
                "the old cleanup must only discard what it detached",
                listOf(firstToken),
                assembly.importManager.discardCalls.toList(),
            )
            assertNotNull(
                "the preview prepared after the stream end must survive the old cleanup",
                assembly.importStore.findActive(secondPreviewId),
            )
            assertEquals(1, assembly.importStore.sessionActiveCount(sessionId))
            assertEquals(
                "the re-registered session stays tracked",
                listOf(sessionId),
                assembly.lifecycle.trackedSessionIds(),
            )
        } finally {
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 P1-02 的另一半：事件流结束时仍有同会话的工具调用在途，此后新开始的同会话
     * 调用必须排在那些在途调用之后（等它们结束并再次释放），它自己创建的资源不会被在途调用
     * 结束时的释放误删。两个工具都经真实 `McpToolRegistry` / `SessionTrackingToolHost` 调用。
     */
    @Test
    fun callStartedAfterStreamEndWaitsForInFlightCallAndKeepsItsResources() = runBlocking {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val connection = newSessionConnection(assembly.server)
        val sessionId = connection.sessionId
        val staleEntered = CompletableDeferred<Unit>()
        val staleProceed = CompletableDeferred<Unit>()
        val staleResult = CompletableDeferred<CallToolResult>()
        val freshEntered = CompletableDeferred<Unit>()
        val freshProceed = CompletableDeferred<Unit>()
        val freshResult = CompletableDeferred<CallToolResult>()
        // The call that is in flight when the stream ends: blocked, then it subscribes.
        assembly.registerBlockingTool(staleCallTool) { _ ->
            staleEntered.complete(Unit)
            staleProceed.await()
            val subscription = assembly.broker.subscribe(sessionId, listOf("app_log"), null, null, 60)
            assertTrue("subscription of the stale call failed: $subscription", subscription is McpResult.Ok)
            McpToolServer.ok("stale call finished")
        }
        // The call that starts after the stream ends: it reports that its handler
        // started, and subscribes only when the test lets it.
        assembly.registerBlockingTool(freshCallTool) { _ ->
            freshEntered.complete(Unit)
            freshProceed.await()
            val subscription = assembly.broker.subscribe(sessionId, listOf("http"), null, null, 60)
            assertTrue("subscription of the fresh call failed: $subscription", subscription is McpResult.Ok)
            McpToolServer.ok("fresh call finished")
        }
        val staleCall = launch(Dispatchers.Default) {
            staleResult.complete(invokeTool(assembly, connection, staleCallTool, buildJsonObject { }))
        }
        var freshCall: Job? = null
        try {
            assertNotNull("the stale call did not start", withTimeoutOrNull(5_000) { staleEntered.await() })
            // The event stream ends while the first call is still blocked.
            assembly.lifecycle.onSseSessionEnded(sessionId)

            // Only now does the later call of the same session start.
            freshCall = launch(Dispatchers.Default) {
                freshResult.complete(invokeTool(assembly, connection, freshCallTool, buildJsonObject { }))
            }
            // Give a call that does not wait enough time to (wrongly) run its handler.
            delay(300)
            assertTrue(
                "a call that starts after the stream end must wait for the calls that were in flight",
                !freshEntered.isCompleted,
            )

            // The in-flight call finishes: it creates a subscription and releases
            // it again before its result is returned. (The later call may now be
            // inside its handler, but it has not subscribed yet.)
            staleProceed.complete(Unit)
            assertEquals(
                "the in-flight call must finish",
                "OK",
                envelopeCode(envelopeOf(withTimeoutOrNull(5_000) { staleResult.await() }!!)),
            )
            assertEquals(
                "the subscription of the in-flight call must be released before the call ends",
                0,
                assembly.broker.activeSubscriptionCount(),
            )

            // Only now does the later call create its own resource, which survives.
            assertNotNull("the later call did not run", withTimeoutOrNull(5_000) { freshEntered.await() })
            freshProceed.complete(Unit)
            assertEquals(
                "the later call must finish",
                "OK",
                envelopeCode(envelopeOf(withTimeoutOrNull(5_000) { freshResult.await() }!!)),
            )
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())
        } finally {
            staleProceed.complete(Unit)
            freshProceed.complete(Unit)
            runCatching { staleCall.cancelAndJoin() }
            runCatching { freshCall?.cancelAndJoin() }
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // Batch 9 W7 re-review (r3): accepted-stream counting, marking after the
    // send, and the release barrier of a termination
    // ------------------------------------------------------------------

    /**
     * 批九 W7 再核 r3 P1-01-A 残留：被 SDK 拒绝的 `GET /mcp`（只发注释帧、从未写出 data 帧）不得压住
     * 同会话已接受流的结束回调。已接受流 A 与被拒绝的 GET B 同时运行，A 先以取消结束时，即使 B 仍在
     * 运行，也必须释放 A 所在会话的订阅、监听器与导入预览；随后 B 结束既不得报错，也不得影响其他会话。
     *
     * 真实 Ktor `sse` 路由、真实 `trackMcpSseSessionEnd` 观察者与真实生命周期；只有 SDK 的 GET 处理器换成
     * 由测试信号控制的替身（A：写出空 data 帧后挂起；B：只发注释帧后挂起）。两条流的开始与结束都由
     * 信号决定，等待均有界，断言不依赖时序。
     */
    @Test
    fun acceptedStreamEndIsNotSuppressedByOverlappingRejectedGet() = testApplication {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        // The SDK stand-in for `GET /mcp`; each GET takes the handler installed when it starts.
        val streamHandler = AtomicReference<suspend ServerSSESession.() -> Unit>()
        // Every stream end the observer reported, in order.
        val endedSessions = ConcurrentLinkedQueue<String>()
        try {
            // The session of the two overlapping GETs, with its resources.
            val connection = newSessionConnection(assembly.server)
            val sessionId = connection.sessionId
            subscribeAppLog(assembly, connection)
            preparePreview(assembly, connection, "demo.overlap-accepted-first")
            // Another session with a pending preview of its own: nothing that ends for the
            // first session may touch it.
            val other = newSessionConnection(assembly.server)
            val otherPreviewId = previewIdOf(preparePreview(assembly, other, "demo.overlap-other-session"))
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(2, assembly.importStore.activeCount())
            assertEquals(
                setOf(sessionId, other.sessionId),
                assembly.lifecycle.trackedSessionIds().toSet(),
            )
            val discardsBefore = assembly.importManager.discardCalls.size

            application {
                // The SDK's mcpStreamableHttp installs the SSE plugin and answers
                // GET /mcp through its `sse` route; only the handler differs.
                install(SSE)
                routing {
                    sse(McpAccess.PATH) {
                        streamHandler.get().invoke(this)
                    }
                }
                // Same wiring as McpService.upMcpServer(); the observer receives the
                // Mcp-Session-Id header value, which here is the live session's id.
                trackMcpSseSessionEnd { id ->
                    endedSessions.add(id)
                    assembly.lifecycle.onSseSessionEnded(id)
                }
            }

            coroutineScope {
                // ---- stream A: accepted (the SDK's flush frame was written), then parked ----
                val acceptedRunning = CompletableDeferred<Unit>()
                val acceptedFinish = CompletableDeferred<Unit>()
                streamHandler.set {
                    send(data = "")
                    acceptedRunning.complete(Unit)
                    acceptedFinish.await()
                    currentCoroutineContext().cancel()
                }
                val acceptedStream = openStreamLater(client, sessionId)
                assertNotNull(
                    "the accepted stream did not start",
                    withTimeoutOrNull(5_000) { acceptedRunning.await() },
                )

                // ---- GET B: rejected (only a comment frame, never a data frame), parked ----
                val rejectedRunning = CompletableDeferred<Unit>()
                val rejectedFinish = CompletableDeferred<Unit>()
                streamHandler.set {
                    // The SDK starts the heartbeat before it validates the request,
                    // so a comment frame (data == null) may already be on the wire.
                    send(ServerSentEvent(data = null, comments = "heartbeat"))
                    rejectedRunning.complete(Unit)
                    rejectedFinish.await()
                    // Validation did not pass: the handler returns without a data frame.
                }
                val rejectedGet = openStreamLater(client, sessionId)
                assertNotNull(
                    "the rejected GET did not start",
                    withTimeoutOrNull(5_000) { rejectedRunning.await() },
                )

                // ---- A ends first, while B is still running ----
                acceptedFinish.complete(Unit)
                val acceptedResponse = withTimeoutOrNull(5_000) { acceptedStream.await() }
                assertNotNull("the accepted stream did not end", acceptedResponse)
                assertEquals(HttpStatusCode.OK, acceptedResponse!!.status)
                // B is still parked on `rejectedFinish`, so everything below is observed
                // while B runs: the end of A must not be held back by it.
                awaitUntil(
                    5_000,
                    "the end of the accepted stream must release its session while the rejected GET runs",
                ) {
                    assembly.broker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
                }
                assertEquals(0, assembly.importStore.sessionActiveCount(sessionId))
                assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
                assertEquals(listOf(sessionId), endedSessions.toList())
                // The other session keeps its preview.
                assertNotNull(assembly.importStore.findActive(otherPreviewId))
                assertTrue(other.sessionId in assembly.lifecycle.trackedSessionIds())
                // Give a wrong release (again of that session, or of the other one) time to surface.
                delay(300)
                assertEquals(1, assembly.importStore.activeCount())
                assertEquals(0, assembly.broker.activeSubscriptionCount())
                assertEquals(listOf(sessionId), endedSessions.toList())

                // ---- B ends: a rejected GET that ends is neither an error nor a release ----
                rejectedFinish.complete(Unit)
                val rejectedResponse = withTimeoutOrNull(5_000) { rejectedGet.await() }
                assertNotNull("the rejected GET did not end", rejectedResponse)
                assertEquals(HttpStatusCode.OK, rejectedResponse!!.status)
                assertTrue(
                    "the rejected GET still carries the committed SSE response, was " +
                        "${rejectedResponse.headers[HttpHeaders.ContentType]}",
                    rejectedResponse.headers[HttpHeaders.ContentType].orEmpty()
                        .contains("text/event-stream", ignoreCase = true),
                )
                // The staging cleanup of the preview released at A's end runs meanwhile.
                awaitUntil(5_000, "the end of the accepted stream must discard the staging of its preview") {
                    assembly.importManager.discardCalls.size == discardsBefore + 1
                }
                delay(300)
                assertEquals(
                    "a rejected GET that ends must not be reported as a stream end",
                    listOf(sessionId),
                    endedSessions.toList(),
                )
                assertEquals(discardsBefore + 1, assembly.importManager.discardCalls.size)
                assertNotNull(
                    "the other session's preview must survive both stream ends",
                    assembly.importStore.findActive(otherPreviewId),
                )
                assertEquals(1, assembly.importStore.activeCount())
                assertEquals(0, assembly.broker.activeSubscriptionCount())
                assertEquals(0, assembly.importStore.sessionActiveCount(sessionId))
                assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
            }
        } finally {
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 r3 P1-01-A 残留（反向顺序）：被拒绝的 GET B 先结束（只发过注释帧、以取消结束）时
     * 既不得释放资源，也不得影响同会话仍在运行的已接受流 A；A 随后结束时必须释放。
     */
    @Test
    fun rejectedStreamEndDoesNotSuppressAcceptedStreamRelease() = testApplication {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val streamHandler = AtomicReference<suspend ServerSSESession.() -> Unit>()
        val endedSessions = ConcurrentLinkedQueue<String>()
        try {
            val connection = newSessionConnection(assembly.server)
            val sessionId = connection.sessionId
            subscribeAppLog(assembly, connection)
            preparePreview(assembly, connection, "demo.overlap-rejected-first")
            val other = newSessionConnection(assembly.server)
            val otherPreviewId = previewIdOf(preparePreview(assembly, other, "demo.overlap-other-session"))
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(2, assembly.importStore.activeCount())
            val discardsBefore = assembly.importManager.discardCalls.size

            application {
                install(SSE)
                routing {
                    sse(McpAccess.PATH) {
                        streamHandler.get().invoke(this)
                    }
                }
                trackMcpSseSessionEnd { id ->
                    endedSessions.add(id)
                    assembly.lifecycle.onSseSessionEnded(id)
                }
            }

            coroutineScope {
                // ---- stream A: accepted, parked until the test ends it ----
                val acceptedRunning = CompletableDeferred<Unit>()
                val acceptedFinish = CompletableDeferred<Unit>()
                streamHandler.set {
                    send(data = "")
                    acceptedRunning.complete(Unit)
                    acceptedFinish.await()
                    currentCoroutineContext().cancel()
                }
                val acceptedStream = openStreamLater(client, sessionId)
                assertNotNull(
                    "the accepted stream did not start",
                    withTimeoutOrNull(5_000) { acceptedRunning.await() },
                )

                // ---- GET B: rejected, cancelled while the SDK would still be validating it ----
                val rejectedRunning = CompletableDeferred<Unit>()
                val rejectedFinish = CompletableDeferred<Unit>()
                streamHandler.set {
                    send(ServerSentEvent(data = null, comments = "heartbeat"))
                    rejectedRunning.complete(Unit)
                    rejectedFinish.await()
                    currentCoroutineContext().cancel()
                }
                val rejectedGet = openStreamLater(client, sessionId)
                assertNotNull(
                    "the rejected GET did not start",
                    withTimeoutOrNull(5_000) { rejectedRunning.await() },
                )

                // ---- B ends first: nothing is released ----
                rejectedFinish.complete(Unit)
                val rejectedResponse = withTimeoutOrNull(5_000) { rejectedGet.await() }
                assertNotNull("the rejected GET did not end", rejectedResponse)
                assertEquals(HttpStatusCode.OK, rejectedResponse!!.status)
                // The observer ran inside B's end; give a wrong release time to surface.
                delay(300)
                assertTrue(
                    "a rejected GET that ended must not be reported as a stream end",
                    endedSessions.isEmpty(),
                )
                assertEquals(
                    "the accepted stream of the session must keep its subscription",
                    1,
                    assembly.broker.activeSubscriptionCount(),
                )
                assertNotNull(AppLog.eventListener)
                assertEquals(1, assembly.importStore.sessionActiveCount(sessionId))
                assertEquals(
                    setOf(sessionId, other.sessionId),
                    assembly.lifecycle.trackedSessionIds().toSet(),
                )
                assertNotNull(assembly.importStore.findActive(otherPreviewId))
                assertEquals(discardsBefore, assembly.importManager.discardCalls.size)

                // ---- A ends: the session is released ----
                acceptedFinish.complete(Unit)
                val acceptedResponse = withTimeoutOrNull(5_000) { acceptedStream.await() }
                assertNotNull("the accepted stream did not end", acceptedResponse)
                assertEquals(HttpStatusCode.OK, acceptedResponse!!.status)
                awaitUntil(5_000, "the end of the accepted stream must release its subscriptions and listeners") {
                    assembly.broker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
                }
                assertEquals(0, assembly.importStore.sessionActiveCount(sessionId))
                assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
                awaitUntil(5_000, "the end of the accepted stream must discard the staging of its preview") {
                    assembly.importManager.discardCalls.size == discardsBefore + 1
                }
                delay(300)
                assertEquals(listOf(sessionId), endedSessions.toList())
                assertNotNull(
                    "the other session's preview must survive",
                    assembly.importStore.findActive(otherPreviewId),
                )
                assertEquals(1, assembly.importStore.activeCount())
                assertEquals(discardsBefore + 1, assembly.importManager.discardCalls.size)
            }
        } finally {
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 r3 P1-01：data 帧的 `send` 在成功返回之前被取消（或以其他异常失败）时，流不得被记为
     * 已接受：它以 `CancellationException` 结束时不得释放该会话的订阅、监听器与导入预览。`send` 正常
     * 返回的流（SDK 的 flush 帧）以取消结束时仍然释放。
     *
     * 真实 Ktor `sse` 路由与真实观察者；观察者的测试缝（`installSseSessionEndTracking` 的
     * `wrapSession`）在 Ktor 会话外包一层视图，让 data 帧的 `send` 在写入之前就抛出指定异常。
     */
    @Test
    fun cancelledSendBeforeDataFrameDoesNotReleaseSession() = testApplication {
        val assembly = newLifecycleAssembly(temp.newFolder(), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val streamHandler = AtomicReference<suspend ServerSSESession.() -> Unit>()
        // What the session view throws instead of writing a data frame; null passes the frame through.
        val dataFrameFailure = AtomicReference<Throwable?>(null)
        val endedSessions = ConcurrentLinkedQueue<String>()
        try {
            val connection = newSessionConnection(assembly.server)
            val sessionId = connection.sessionId
            subscribeAppLog(assembly, connection)
            preparePreview(assembly, connection, "demo.cancelled-data-frame")
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(1, assembly.importStore.activeCount())
            val discardsBefore = assembly.importManager.discardCalls.size

            application {
                install(SSE)
                routing {
                    sse(McpAccess.PATH) {
                        streamHandler.get().invoke(this)
                    }
                }
                // The observer `trackMcpSseSessionEnd` installs, with its session seam.
                McpWaveNineWiring.installSseSessionEndTracking(
                    this,
                    { id ->
                        endedSessions.add(id)
                        assembly.lifecycle.onSseSessionEnded(id)
                    },
                ) { session ->
                    dataFrameFailure.get()?.let { FailingDataFrameSession(session, it) } ?: session
                }
            }

            /** One `GET /mcp`; the test engine returns once the stream's handler ended. */
            suspend fun openStream(): HttpResponse = client.request(McpAccess.PATH) {
                method = HttpMethod.Get
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Accept, "text/event-stream")
                header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, sessionId)
            }

            // ---- (1) the flush frame's send is cancelled before it returns ----
            dataFrameFailure.set(CancellationException("data frame send cancelled before it returned"))
            streamHandler.set {
                send(ServerSentEvent(data = null, comments = "heartbeat"))
                // The SDK's flush after its validation: the send never returns normally.
                send(data = "")
            }
            val cancelledSend = openStream()
            assertEquals(HttpStatusCode.OK, cancelledSend.status)
            assertTrue(
                "the stream still carries the committed SSE response, was " +
                    "${cancelledSend.headers[HttpHeaders.ContentType]}",
                cancelledSend.headers[HttpHeaders.ContentType].orEmpty()
                    .contains("text/event-stream", ignoreCase = true),
            )
            // The observer ran inside the stream's end; give a wrong release time to surface.
            delay(300)
            assertTrue(
                "a stream whose data frame was never written must not be reported as ended",
                endedSessions.isEmpty(),
            )
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(1, assembly.importStore.activeCount())
            assertEquals(discardsBefore, assembly.importManager.discardCalls.size)
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())

            // ---- (2) the flush frame's send fails with another exception, then the stream is cancelled ----
            dataFrameFailure.set(IllegalStateException("data frame send failed"))
            streamHandler.set {
                send(ServerSentEvent(data = null, comments = "heartbeat"))
                runCatching { send(data = "") }
                // The client goes away right after.
                currentCoroutineContext().cancel()
            }
            assertEquals(HttpStatusCode.OK, openStream().status)
            delay(300)
            assertTrue(endedSessions.isEmpty())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(1, assembly.importStore.activeCount())
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())

            // ---- (3) the send returns normally: the stream is accepted and its end releases ----
            dataFrameFailure.set(null)
            streamHandler.set {
                send(data = "")
                delay(50)
                currentCoroutineContext().cancel()
            }
            assertEquals(HttpStatusCode.OK, openStream().status)
            awaitUntil(5_000, "the end of an accepted stream must release the subscriptions and listeners") {
                assembly.broker.activeSubscriptionCount() == 0 && AppLog.eventListener == null
            }
            awaitUntil(5_000, "the end of an accepted stream must release the pending import preview") {
                assembly.importStore.activeCount() == 0 &&
                    assembly.importManager.discardCalls.size == discardsBefore + 1
            }
            assertEquals(listOf(sessionId), endedSessions.toList())
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
        } finally {
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 r3 终止释放 P1：终止发生时该会话没有在途工具调用（`currentCalls == 0`），终止的同步
     * 释放尚未完成时，同会话新开始的工具调用不得进入处理器；释放完成后它才进入并创建自己的订阅与导入
     * 预览，这些资源存活，旧资源已被清掉。用生命周期的测试缝（`releaseGate`）把终止的同步释放确定性地
     * 暂停在生命周期锁之外。
     */
    @Test
    fun callStartedDuringTerminationReleaseWaitsAndKeepsItsResources() = runBlocking {
        val gate = AtomicReference<() -> Unit>({ })
        val assembly = newLifecycleAssembly(
            temp.newFolder(),
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ) { gate.get().invoke() }
        val connection = newSessionConnection(assembly.server)
        val sessionId = connection.sessionId
        val freshEntered = CompletableDeferred<Unit>()
        val freshProceed = CompletableDeferred<Unit>()
        val freshResult = CompletableDeferred<CallToolResult>()
        // Whether the handler of the new call found resources of the terminated session still there.
        val staleResourcesAtEntry = AtomicReference<Boolean>()
        val pause = ReleasePause()
        var termination: Job? = null
        var freshCall: Job? = null
        try {
            // Resources of the session, left by calls that have already ended: no call is in flight.
            subscribeAppLog(assembly, connection)
            preparePreview(assembly, connection, "demo.release-barrier")
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())
            val oldToken = assembly.importManager.prepareCalls.single().preview.token
            val discardsBefore = assembly.importManager.discardCalls.size

            // The call that starts during the release; it creates its resources only when the test lets it.
            assembly.registerBlockingTool(freshCallTool) { request ->
                staleResourcesAtEntry.set(
                    assembly.broker.activeSubscriptionCount() != 0 || assembly.importStore.activeCount() != 0,
                )
                freshEntered.complete(Unit)
                freshProceed.await()
                val subscription = assembly.broker.subscribe(sessionId, listOf("http"), null, null, 60)
                assertTrue("subscription of the new call failed: $subscription", subscription is McpResult.Ok)
                assembly.importTools.prepareResult(sessionId, request.arguments)
                McpToolServer.ok("fresh call finished")
            }

            // ---- the termination, held inside its synchronous release ----
            gate.set { pause.hold() }
            termination = launch(Dispatchers.IO) { assembly.lifecycle.closeSession(sessionId) }
            assertNotNull(
                "the termination did not reach its release",
                withTimeoutOrNull(5_000) { pause.reached.await() },
            )
            // The session is marked terminated and no longer tracked, but nothing is released yet.
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertEquals(1, assembly.importStore.activeCount())

            // ---- a new call of the same session starts now ----
            freshCall = launch(Dispatchers.Unconfined) {
                freshResult.complete(
                    invokeTool(assembly, connection, freshCallTool, prepareBytesArguments(byteArrayOf(7, 8, 9))),
                )
            }
            // `Unconfined` runs the call in this thread up to its first suspension: a call that
            // does not wait would have run its handler by now.
            assertTrue(
                "a call that starts during the release must not run its handler",
                !freshEntered.isCompleted,
            )
            delay(300)
            assertTrue(
                "a call that starts during the release must not run its handler",
                !freshEntered.isCompleted,
            )
            assertFalse("the waiting call must not have a result", freshResult.isCompleted)
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())

            // ---- the release finishes; only then does the call continue ----
            pause.resume.complete(Unit)
            assertNotNull("the termination did not finish", withTimeoutOrNull(5_000) { termination!!.join() })
            // What the session had is gone.
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertEquals(0, assembly.importStore.activeCount())
            awaitUntil(5_000, "the staging of the released preview must be discarded") {
                assembly.importManager.discardCalls.size == discardsBefore + 1
            }
            assertEquals(listOf(oldToken), assembly.importManager.discardCalls.toList())
            // The waiting call runs its handler now, and only now creates its resources.
            assertNotNull(
                "the call did not run once the release was over",
                withTimeoutOrNull(5_000) { freshEntered.await() },
            )
            assertFalse(
                "the handler must not start before the release removed the old resources",
                staleResourcesAtEntry.get(),
            )
            freshProceed.complete(Unit)
            val result = withTimeoutOrNull(5_000) { freshResult.await() }
            assertNotNull("the waiting call did not finish", result)
            assertEquals("the waiting call failed: $result", "OK", envelopeCode(envelopeOf(result!!)))
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(1, assembly.importStore.activeCount())
            assertEquals(listOf(sessionId), assembly.lifecycle.trackedSessionIds())
            // The staging cleanup of the old preview never touches the new one.
            awaitUntil(5_000, "the new call must have prepared its preview") {
                assembly.importManager.prepareCalls.size == 2
            }
            val newToken = assembly.importManager.prepareCalls.last().preview.token
            assertNotEquals(oldToken, newToken)
            delay(300)
            assertEquals(listOf(oldToken), assembly.importManager.discardCalls.toList())
            assertEquals(
                "the preview of the new call must survive the cleanup of the old one",
                1,
                assembly.importStore.sessionActiveCount(sessionId),
            )

            // ---- a call cancelled while it waits: the cancellation is propagated ----
            val cancelledPause = ReleasePause()
            val cancelledHandlerRan = AtomicReference(false)
            assembly.registerBlockingTool(cancelledWaitTool) { _ ->
                cancelledHandlerRan.set(true)
                McpToolServer.ok("must not run")
            }
            gate.set { cancelledPause.hold() }
            val secondTermination = launch(Dispatchers.IO) { assembly.lifecycle.closeSession(sessionId) }
            assertNotNull(
                "the termination did not reach its release",
                withTimeoutOrNull(5_000) { cancelledPause.reached.await() },
            )
            val cancelledOutcome = CompletableDeferred<Throwable?>()
            val cancelledCall = launch(Dispatchers.Unconfined) {
                cancelledOutcome.complete(
                    runCatching {
                        invokeTool(assembly, connection, cancelledWaitTool, buildJsonObject { })
                    }.exceptionOrNull(),
                )
            }
            delay(300)
            assertFalse("a waiting call must not run its handler", cancelledHandlerRan.get())
            cancelledCall.cancel()
            assertNotNull(
                "a cancelled waiting call must return",
                withTimeoutOrNull(5_000) { cancelledCall.join() },
            )
            val outcome = withTimeoutOrNull(5_000) { cancelledOutcome.await() }
            assertTrue(
                "the cancellation of the caller must be propagated, got $outcome",
                outcome is CancellationException,
            )
            assertFalse(cancelledHandlerRan.get())
            // The barrier of the second termination is still up for everyone else.
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
            cancelledPause.resume.complete(Unit)
            assertNotNull("the termination did not finish", withTimeoutOrNull(5_000) { secondTermination.join() })
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            awaitUntil(5_000, "the staging of the released preview must be discarded") {
                assembly.importManager.discardCalls.size == discardsBefore + 2
            }

            // ---- a release that fails is swallowed and still ends the barrier ----
            gate.set { throw IllegalStateException("release failed") }
            // The lifecycle swallows the failure: this must not throw.
            assembly.lifecycle.closeSession(sessionId)
            assertTrue(sessionId !in assembly.lifecycle.trackedSessionIds())
            // Nothing holds calls of the session back any more.
            assertNotNull(
                "a call after a failed release must not wait",
                withTimeoutOrNull(5_000) {
                    invokeTool(assembly, connection, cancelledWaitTool, buildJsonObject { })
                },
            )
            assertTrue(cancelledHandlerRan.get())
        } finally {
            pause.resume.complete(Unit)
            gate.set { }
            freshProceed.complete(Unit)
            runCatching { freshCall?.cancelAndJoin() }
            runCatching { termination?.join() }
            assembly.close()
        }
    }

    /**
     * 批九 W7 再核 r3 终止释放 P1 的 `closeAll` 路径：服务停止式的全量释放尚未完成时，任何会话（包括
     * 生命周期从未跟踪过的会话）新开始的工具调用都不得进入处理器；释放完成后它们才进入，各自创建的
     * 订阅与导入预览存活，旧资源已被清掉。
     */
    @Test
    fun callStartedDuringCloseAllReleaseWaitsAndKeepsItsResources() = runBlocking {
        val gate = AtomicReference<() -> Unit>({ })
        val assembly = newLifecycleAssembly(
            temp.newFolder(),
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ) { gate.get().invoke() }
        // A session the lifecycle tracks (it owns resources), and one it never saw.
        val trackedConnection = newSessionConnection(assembly.server)
        val untrackedConnection = newSessionConnection(assembly.server)
        val trackedId = trackedConnection.sessionId
        val untrackedId = untrackedConnection.sessionId
        val sessionIds = listOf(trackedId, untrackedId)
        val entered = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val staleResourcesAtEntry = ConcurrentHashMap<String, Boolean>()
        val results = ConcurrentHashMap<String, CallToolResult>()
        val proceed = CompletableDeferred<Unit>()
        val pause = ReleasePause()
        var closeAll: Job? = null
        val calls = ArrayList<Job>()
        try {
            subscribeAppLog(assembly, trackedConnection)
            preparePreview(assembly, trackedConnection, "demo.close-all-barrier")
            assertEquals(listOf(trackedId), assembly.lifecycle.trackedSessionIds())
            val oldToken = assembly.importManager.prepareCalls.single().preview.token
            val discardsBefore = assembly.importManager.discardCalls.size
            sessionIds.forEach { entered[it] = CompletableDeferred() }

            // One tool for both sessions: it reports that it started and creates its own resources.
            assembly.registerBlockingTool(freshCallTool) { request ->
                val own = sessionId
                staleResourcesAtEntry[own] =
                    assembly.broker.activeSubscriptionCount() != 0 || assembly.importStore.activeCount() != 0
                entered.getValue(own).complete(Unit)
                proceed.await()
                val subscription = assembly.broker.subscribe(own, listOf("http"), null, null, 60)
                assertTrue("subscription of the new call failed: $subscription", subscription is McpResult.Ok)
                assembly.importTools.prepareResult(own, request.arguments)
                McpToolServer.ok("fresh call finished")
            }

            // ---- closeAll, held inside its synchronous release ----
            gate.set { pause.hold() }
            closeAll = launch(Dispatchers.IO) { assembly.lifecycle.closeAll() }
            assertNotNull("closeAll did not reach its release", withTimeoutOrNull(5_000) { pause.reached.await() })
            assertTrue(assembly.lifecycle.trackedSessionIds().isEmpty())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertEquals(1, assembly.importStore.activeCount())

            // ---- new calls of both sessions start now ----
            for (connection in listOf(trackedConnection, untrackedConnection)) {
                calls += launch(Dispatchers.Unconfined) {
                    results[connection.sessionId] = invokeTool(
                        assembly,
                        connection,
                        freshCallTool,
                        prepareBytesArguments(byteArrayOf(7, 8, 9)),
                    )
                }
            }
            // `Unconfined` ran both calls in this thread up to their first suspension: calls that
            // do not wait would have run their handlers by now.
            for (id in sessionIds) {
                assertTrue(
                    "a call of $id that starts during the release must not run its handler",
                    !entered.getValue(id).isCompleted,
                )
            }
            delay(300)
            for (id in sessionIds) {
                assertTrue(
                    "a call of $id that starts during the release must not run its handler",
                    !entered.getValue(id).isCompleted,
                )
            }
            assertTrue(results.isEmpty())
            assertTrue(assembly.lifecycle.trackedSessionIds().isEmpty())

            // ---- the release finishes; only then do the calls continue ----
            pause.resume.complete(Unit)
            assertNotNull("closeAll did not finish", withTimeoutOrNull(5_000) { closeAll!!.join() })
            // What the tracked session had is gone.
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertNull(AppLog.eventListener)
            assertEquals(0, assembly.importStore.activeCount())
            awaitUntil(5_000, "the staging of the released preview must be discarded") {
                assembly.importManager.discardCalls.size == discardsBefore + 1
            }
            assertEquals(listOf(oldToken), assembly.importManager.discardCalls.toList())
            for (id in sessionIds) {
                assertNotNull(
                    "the call of $id did not run once the release was over",
                    withTimeoutOrNull(5_000) { entered.getValue(id).await() },
                )
                assertFalse(
                    "the handler of $id must not start before the release removed the old resources",
                    staleResourcesAtEntry.getValue(id),
                )
            }
            proceed.complete(Unit)
            for (call in calls) {
                assertNotNull("a call did not finish", withTimeoutOrNull(5_000) { call.join() })
            }
            for (id in sessionIds) {
                assertEquals(
                    "the call of $id failed: ${results[id]}",
                    "OK",
                    envelopeCode(envelopeOf(results.getValue(id))),
                )
            }
            assertEquals(2, assembly.broker.activeSubscriptionCount())
            assertNotNull(AppLog.eventListener)
            assertEquals(2, assembly.importStore.activeCount())
            assertEquals(1, assembly.importStore.sessionActiveCount(trackedId))
            assertEquals(1, assembly.importStore.sessionActiveCount(untrackedId))
            assertEquals(sessionIds.toSet(), assembly.lifecycle.trackedSessionIds().toSet())
            // The staging cleanup of the old preview never touches the new ones.
            awaitUntil(5_000, "both calls must have prepared their previews") {
                assembly.importManager.prepareCalls.size == 3
            }
            delay(300)
            assertEquals(
                "only the staging of the released preview may be discarded",
                listOf(oldToken),
                assembly.importManager.discardCalls.toList(),
            )
            for (id in sessionIds) {
                assertEquals(
                    "the preview of the new call of $id must survive the cleanup of the old one",
                    1,
                    assembly.importStore.sessionActiveCount(id),
                )
            }
        } finally {
            pause.resume.complete(Unit)
            gate.set { }
            proceed.complete(Unit)
            for (call in calls) runCatching { call.cancelAndJoin() }
            runCatching { closeAll?.join() }
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // Helpers of the W7 re-review (r2) regressions
    // ------------------------------------------------------------------

    /** Names of the host tools the regressions install on the assembly's registry. */
    private val inFlightTestTool = "test_in_flight_tool"
    private val staleCallTool = "test_stale_call"
    private val freshCallTool = "test_fresh_call"
    private val cancelledWaitTool = "test_cancelled_wait"

    /** The shared runtime of one test: server, broker, import tools and lifecycle. */
    private class LifecycleAssembly(
        val server: Server,
        val broker: McpEventBroker,
        val importStore: McpImportPreviewStore,
        val importTools: McpPackImportTools,
        val importManager: RecordingImportManager,
        val lifecycle: McpRuntimeLifecycle,
        val registry: McpToolRegistry,
        private val lifecycleScope: CoroutineScope,
    ) {
        /** Installs a host tool [name] whose handler is chosen by the test at call time. */
        fun registerBlockingTool(
            name: String,
            handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
        ) {
            registry.registerHost(
                McpToolDescriptor(
                    name = name,
                    description = "test tool: runs the handler the test installed",
                    inputSchema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
                    toolAnnotations = ToolAnnotations(readOnlyHint = true, openWorldHint = false),
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.READ_DIAGNOSTIC,
                    handler = handler,
                ),
            )
        }

        suspend fun close() {
            runCatching { lifecycle.closeAll() }
            runCatching { server.close() }
            lifecycleScope.cancel()
        }
    }

    /**
     * The shared runtime of one test: server, broker, import tools and lifecycle.
     * [releaseGate] is passed to the lifecycle as its release seam (a no-op unless a test sets it).
     */
    private fun newLifecycleAssembly(
        root: File,
        lifecycleScope: CoroutineScope,
        releaseGate: () -> Unit = { },
    ): LifecycleAssembly {
        val authState = McpAuthState(McpAuthSnapshot(required = true, token = TOKEN, generation = 7L))
        // One shared Server for every client session, like McpToolServer.create().
        val server = newServer()
        // No TTL scheduler: whatever is released below is released by the lifecycle.
        val broker = McpEventBroker(
            sender = McpEventSender { _, _ -> true },
            sessionPresent = { server.sessions.containsKey(it) },
            expireScheduler = false,
        )
        val importStore = McpImportPreviewStore()
        val importManager = RecordingImportManager()
        val importTools = McpPackImportTools(
            managerProvider = { importManager },
            store = importStore,
            cacheDirProvider = { File(root, "import-cache") },
            sessionPresent = { server.sessions.containsKey(it) },
        )
        val lifecycle = McpRuntimeLifecycle(
            server = server,
            broker = broker,
            importTools = importTools,
            scope = lifecycleScope,
            releaseGate = releaseGate,
        )
        val diagnosticsSource = McpDiagnosticsSource(
            processEpoch = "ep-w7fix-r2",
            wallClock = { 1L },
            recordingEnabledProvider = { true },
            packEventFeedProvider = { null },
            crashReader = McpCrashReader(crashDirProvider = { null }),
        )
        val registry = McpToolRegistry(
            host = SessionTrackingToolHost(SdkServerToolHost(server), lifecycle),
            reservedNames = emptySet(),
            authSnapshotProvider = { authState.snapshot() },
            builtinPermissionsProvider = { McpBuiltinPermissionStore(File(root, "builtin.json")) },
        )
        McpWaveNineWiring.registerDiagnosticAndEventTools(
            registry,
            McpDiagnosticsTools(diagnosticsSource),
            McpEventTools(broker, diagnosticsSource),
        )
        importTools.register(registry)
        server.onClose { lifecycle.closeAll() }
        return LifecycleAssembly(
            server = server,
            broker = broker,
            importStore = importStore,
            importTools = importTools,
            importManager = importManager,
            lifecycle = lifecycle,
            registry = registry,
            lifecycleScope = lifecycleScope,
        )
    }

    /** A session created like McpRegistryContractTest's `newConnection`, without an HTTP transport. */
    private suspend fun newSessionConnection(server: Server): ClientConnection {
        val session = server.createSession(NoopTransport())
        return server.clientConnection(session.sessionId)
    }

    /** Calls a registered tool handler directly, carrying the authenticated marker of the assembly. */
    private suspend fun invokeTool(
        assembly: LifecycleAssembly,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
    ): CallToolResult = assembly.server.tools.getValue(name).handler(
        connection,
        CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = arguments,
                meta = RequestMeta(markerMeta()),
            ),
        ),
    )

    private fun markerMeta(): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            buildJsonObject {
                put("authenticated", true)
                put("tokenGeneration", 7L)
            },
        )
    }

    /** `structuredContent` envelope of a tool result. */
    private fun envelopeOf(result: CallToolResult): JsonObject =
        result.structuredContent as JsonObject

    /** Minimal in-memory transport of a session whose tools are only called directly. */
    private class NoopTransport : Transport {
        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() = Unit

        override fun onClose(block: () -> Unit) = Unit

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
    }

    /** Runs what was dispatched to it only when the test says so. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun runAll() {
            while (true) {
                val block = queue.poll() ?: break
                block.run()
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers of the W7 re-review (r3) regressions
    // ------------------------------------------------------------------

    /** Subscribes the session of [connection] to `app_log` (attaches the AppLog listener). */
    private suspend fun subscribeAppLog(assembly: LifecycleAssembly, connection: ClientConnection) {
        val subscribed = invokeTool(
            assembly,
            connection,
            "subscribe_app_events",
            buildJsonObject {
                put("topics", buildJsonArray { add(JsonPrimitive("app_log")) })
                put("ttlSec", 60)
            },
        )
        assertEquals("subscribe failed: $subscribed", "OK", envelopeCode(envelopeOf(subscribed)))
    }

    /** Prepares a bytes import preview for the session of [connection] and returns its `prepare` envelope. */
    private suspend fun preparePreview(
        assembly: LifecycleAssembly,
        connection: ClientConnection,
        demoId: String,
    ): JsonObject {
        assembly.importManager.manifestProvider = { _, _, _ -> importSimpleManifest(demoId) }
        val prepared = invokeTool(
            assembly,
            connection,
            "pack_import_prepare",
            prepareBytesArguments(byteArrayOf(1, 2, 3)),
        )
        assertEquals("prepare failed: $prepared", "OK", envelopeCode(envelopeOf(prepared)))
        return envelopeOf(prepared)
    }

    /** `previewId` of a `pack_import_prepare` envelope. */
    private fun previewIdOf(prepareEnvelope: JsonObject): String =
        prepareEnvelope.getValue("data").jsonObject.getValue("previewId").jsonPrimitive.content

    /**
     * A `GET /mcp` against the SDK stand-in, started in the receiver scope. The
     * test engine hands the response over once the stream's handler ended, so
     * the deferred completes when the stream ends.
     */
    private fun CoroutineScope.openStreamLater(client: HttpClient, sessionId: String): Deferred<HttpResponse> =
        async {
            client.request(McpAccess.PATH) {
                method = HttpMethod.Get
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Accept, "text/event-stream")
                header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, sessionId)
            }
        }

    /**
     * A lifecycle release seam that reports [reached] and then holds the release
     * (outside the lifecycle lock, on the thread that terminates) until [resume]
     * is completed.
     */
    private class ReleasePause {
        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        fun hold() {
            reached.complete(Unit)
            runBlocking { resume.await() }
        }
    }

    /**
     * Ktor session view that makes every data frame (`data != null`) fail with
     * [failure] instead of being written, like a `send` that is cancelled or
     * fails before it returns; comment frames pass through.
     */
    private class FailingDataFrameSession(
        private val delegate: ServerSSESession,
        private val failure: Throwable,
    ) : ServerSSESession by delegate {

        override suspend fun send(event: ServerSentEvent) {
            if (event.data != null) throw failure
            delegate.send(event)
        }

        override suspend fun send(
            data: String?,
            event: String?,
            id: String?,
            retry: Long?,
            comments: String?,
        ) {
            if (data != null) throw failure
            delegate.send(data, event, id, retry, comments)
        }
    }

    // ------------------------------------------------------------------
    // Helpers (minimal copies of McpLayerAuthorizationTest's transport helpers)
    // ------------------------------------------------------------------

    private suspend fun postMcp(
        client: HttpClient,
        body: String,
        sessionId: String? = null,
    ): HttpResponse = client.request(McpAccess.PATH) {
        method = HttpMethod.Post
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        header("MCP-Protocol-Version", "2025-03-26")
        if (sessionId != null) header("Mcp-Session-Id", sessionId)
        header(McpAccess.TOKEN_HEADER, TOKEN)
        contentType(ContentType.Application.Json)
        setBody(body.encodeToByteArray())
    }

    /** Runs the MCP initialize handshake and returns the `Mcp-Session-Id` header. */
    private suspend fun initializeSession(client: HttpClient): String {
        val init = postMcp(
            client,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"fix6-test","version":"1"}}}""",
        )
        assertEquals(HttpStatusCode.OK, init.status)
        val sessionId = init.headers["Mcp-Session-Id"]
        assertNotNull("initialize must return Mcp-Session-Id", sessionId)
        val initialized = postMcp(
            client,
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            sessionId,
        )
        assertTrue(
            "initialized notification must be accepted, was ${initialized.status}",
            initialized.status.value in 200..299,
        )
        return sessionId!!
    }

    /** Calls one tool over the real transport and returns its `structuredContent` envelope. */
    private suspend fun callTool(
        client: HttpClient,
        id: Int,
        name: String,
        arguments: JsonObject,
        sessionId: String,
    ): JsonObject {
        val response = postMcp(
            client,
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "tools/call")
                put(
                    "params",
                    buildJsonObject {
                        put("name", name)
                        put("arguments", arguments)
                    },
                )
            }.toString(),
            sessionId,
        )
        assertEquals("tools/call $name HTTP status", HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        val result = Json.parseToJsonElement(body).jsonObject["result"]?.jsonObject
        assertNotNull("tools/call $name returned no result: $body", result)
        val envelope = result!!["structuredContent"]?.jsonObject
        assertNotNull("tools/call $name returned no structuredContent: $result", envelope)
        return envelope!!
    }

    /** `code` of the `{code,data,message,isError}` envelope shared by host tools. */
    private fun envelopeCode(envelope: JsonObject): String? =
        (envelope["code"] as? JsonPrimitive)?.content

    /** Polls [condition] every 25 ms; fails with [message] after [timeoutMs]. */
    private suspend fun awaitUntil(timeoutMs: Long, message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) fail(message)
            delay(25)
        }
    }

    private fun newServer(): Server = Server(
        serverInfo = Implementation(name = "test", version = "1"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = true),
                resources = ServerCapabilities.Resources(),
                logging = ServerCapabilities.Logging,
            ),
        ),
    )

    private companion object {
        const val TOKEN = "secret"
    }
}
