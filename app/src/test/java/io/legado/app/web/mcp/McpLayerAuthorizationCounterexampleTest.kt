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
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import io.legado.app.api.controller.BookSourceController
import io.legado.app.help.LifecycleSnapshot
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState as ConfigAuthState
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackId
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * W4-A independent counterexample suite for the layered authorization matrix
 * (方案 §3.1 / §3.2 / §7.3 / §八“分层授权全矩阵”):
 *
 * - real Streamable HTTP transport + unified registry, independent helpers;
 * - protection on/off x token empty/non-empty x header missing/wrong/correct
 *   x R/C/E/LEGACY/O7 (O7 switch on and off);
 * - 401 before parsing/dispatch, Host/Origin 403 in every state;
 * - client-forged `_meta["io.legado.mcp/requestAuth"]` shapes (`string`,
 *   `boolean`, number, array, batch, invalid JSON, unquoted keys;
 * - generation/rotation interleaving during the token comparison;
 * - old LEGACY entry points never gated by the new lock / O7 switch;
 * - R tools consult neither the auth snapshot nor the per-tool store.
 */
class McpLayerAuthorizationCounterexampleTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    // ------------------------------------------------------------------
    // HTTP matrix: protection on, missing/wrong token
    // ------------------------------------------------------------------

    @Test
    fun httpMatrixProtectionOnRejectsMissingAndWrongTokenBeforeParsing() = testApplication {
        val state = ConfigAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore("matrix-on.json")
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(calls),
                servers = servers,
            )
        }
        try {
            val validCall = toolsCallBody("probe_control")
            val headers = listOf(null, "", "wrong", "SECRET", "secret ")
            headers.forEach { provided ->
                val response = postMcp(client, validCall, provided)
                assertEquals("token=$provided", HttpStatusCode.Unauthorized, response.status)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            }
            // 401 happens before the body is parsed: malformed JSON still gets 401.
            val malformed = postMcp(client, "{not json", "wrong")
            assertEquals(HttpStatusCode.Unauthorized, malformed.status)
            // 401 happens before JSON-RPC method dispatch as well.
            assertEquals(
                HttpStatusCode.Unauthorized,
                postMcp(client, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", null).status,
            )
            assertEquals("no handler may run before auth", 0, calls.get())

            val sessionId = initializeSession(client, "secret")
            val allowed = postMcp(client, validCall, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, allowed.status)
            assertEquals("OK", structuredContentOf(allowed).str("code"))
            assertEquals(1, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // HTTP matrix: protection on, valid token across policies + O7 switch
    // ------------------------------------------------------------------

    @Test
    fun httpMatrixProtectionOnValidTokenAllowsPoliciesAndGatesO7BySwitch() = testApplication {
        val state = ConfigAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 5L))
        val store = newStore("matrix-on-valid.json")
        val calls = AtomicInteger()
        val capturedControl = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(calls, capturedControl),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, "secret")

            listOf("probe_legacy", "probe_read", "probe_control", "probe_exec").forEach { name ->
                val payload = structuredContentOf(
                    postMcp(client, toolsCallBody(name), "secret", sessionId),
                )
                assertEquals(name, "OK", payload.str("code"))
                assertFalse(name, payload.bool("isError"))
            }
            assertEquals(4, calls.get())

            // Host marker is injected even when the client tried to forge one,
            // and non-internal `_meta` fields are preserved.
            val forged = McpRequestAuthMarker(999L).toJson()
            val forgedBody = toolsCallBody(
                "probe_control",
                meta = buildJsonObject {
                    put("progressToken", "keep-me")
                    put(McpLayer.REQUEST_AUTH_META_KEY, forged)
                },
            )
            val forgedResponse = postMcp(client, forgedBody, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, forgedResponse.status)
            assertEquals("OK", structuredContentOf(forgedResponse).str("code"))
            val meta = capturedControl.get()
            assertNotNull(meta)
            assertEquals(McpRequestAuthMarker(5L).toJson(), meta!![McpLayer.REQUEST_AUTH_META_KEY])
            assertEquals("keep-me", meta["progressToken"]?.jsonPrimitive?.content)

            // O7 tool is disabled by default -> exact TOOL_DISABLED failure body.
            val disabled = structuredContentOf(
                postMcp(client, toolsCallBody("save_source"), "secret", sessionId),
            )
            assertToolDisabled(disabled, McpLayer.BUILTIN_TOOL_DISABLED, McpLayer.TOOL_DISABLED_GUIDANCE)

            // UI/store enabled -> LEGACY semantics, handler reached (empty args
            // are rejected by the handler itself, never by the layer gate).
            assertTrue(store.setEnabled("save_source", true))
            val enabled = structuredContentOf(
                postMcp(client, toolsCallBody("save_source"), "secret", sessionId),
            )
            assertEquals("INVALID_REQUEST", enabled.str("code"))
            assertFalse(enabled.str("code") == McpLayer.TOOL_DISABLED)

            assertTrue(store.setEnabled("save_source", false))
            val disabledAgain = structuredContentOf(
                postMcp(client, toolsCallBody("save_source"), "secret", sessionId),
            )
            assertToolDisabled(disabledAgain, McpLayer.BUILTIN_TOOL_DISABLED, McpLayer.TOOL_DISABLED_GUIDANCE)
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // HTTP matrix: protection off, header present or absent
    // ------------------------------------------------------------------

    @Test
    fun httpMatrixProtectionOffLocksControlExecutionButAllowsLegacyReadAndUiO7() = testApplication {
        val state = ConfigAuthState(McpAuthSnapshot(required = false, token = "secret", generation = 2L))
        val store = newStore("matrix-off.json")
        assertTrue(store.setEnabled("save_source", true))
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(calls),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            listOf("secret", null).forEach { headerToken ->
                listOf("probe_control", "probe_exec").forEach { name ->
                    val payload = structuredContentOf(
                        postMcp(client, toolsCallBody(name), headerToken, sessionId),
                    )
                    assertControlLocked(payload)
                }
                listOf("probe_legacy", "probe_read").forEach { name ->
                    val payload = structuredContentOf(
                        postMcp(client, toolsCallBody(name), headerToken, sessionId),
                    )
                    assertEquals(name, "OK", payload.str("code"))
                }
                val o7Enabled = structuredContentOf(
                    postMcp(client, toolsCallBody("save_source"), headerToken, sessionId),
                )
                assertEquals("INVALID_REQUEST", o7Enabled.str("code"))
                assertTrue(store.setEnabled("save_source", false))
                val o7Disabled = structuredContentOf(
                    postMcp(client, toolsCallBody("save_source"), headerToken, sessionId),
                )
                assertToolDisabled(o7Disabled, McpLayer.BUILTIN_TOOL_DISABLED, McpLayer.TOOL_DISABLED_GUIDANCE)
                assertTrue(store.setEnabled("save_source", true))
            }
            // control + exec were locked in both header modes.
            assertEquals(4, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // Empty / blank configured token
    // ------------------------------------------------------------------

    @Test
    fun emptyAndBlankConfiguredTokenRejectRequestsAndLockControlLayer() = runBlocking {
        listOf(null, "", "   ").forEach { configuredToken ->
            val state = ConfigAuthState(
                McpAuthSnapshot(required = true, token = configuredToken, generation = 7L),
            )
            val snapshot = state.snapshot()
            assertTrue("blank token must normalize away", snapshot.token.isNullOrBlank())
            assertFalse(snapshot.tokenConfigured)
            assertFalse(snapshot.newControlAvailable)
            listOf(7L, 0L, 1L).forEach { generation ->
                assertFalse(
                    "marker generation=$generation must not authenticate an empty token",
                    McpLayerGate.isRequestAuthenticated(markerMeta(generation), snapshot),
                )
            }
        }

        // Even a locally hand-crafted marker with the current generation is
        // locked at the registry gate while the configured token is empty.
        val state = ConfigAuthState(McpAuthSnapshot(required = true, token = null, generation = 3L))
        val store = newStore("empty-token.json")
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            reservedNames = emptySet(),
            authSnapshotProvider = { state.snapshot() },
            builtinPermissionsProvider = { store },
        )
        registry.registerHostAll(probeDescriptors(AtomicInteger()))
        val directServer = newServer()
        try {
            val connection = newConnection(directServer)
            val locked = invokeTool(host, connection, "probe_control", markerMeta(3L))
            assertControlLocked(structuredContentOf(locked))
        } finally {
            directServer.close()
        }
    }

    @Test
    fun emptyConfiguredTokenHttpRejectsAnyHeaderWith401() = testApplication {
        val state = ConfigAuthState(McpAuthSnapshot(required = true, token = null, generation = 3L))
        val store = newStore("empty-token-http.json")
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(calls),
                servers = servers,
            )
        }
        try {
            listOf(null, "", "anything", "   ").forEach { provided ->
                val response = postMcp(client, toolsCallBody("probe_control"), provided)
                assertEquals("provided=$provided", HttpStatusCode.Unauthorized, response.status)
            }
            val init = postMcp(client, initializeBody(), "anything")
            assertEquals(HttpStatusCode.Unauthorized, init.status)
            assertEquals(0, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // Host / Origin validation stays 403 in every protection state
    // ------------------------------------------------------------------

    @Test
    fun hostAndOriginValidationReturns403RegardlessOfProtectionState() = testApplication {
        val state = ConfigAuthState(
            McpAuthSnapshot(required = true, token = "secret", generation = 4L),
        )
        val store = newStore("host-origin.json")
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(calls),
                servers = servers,
            )
        }
        try {
            // Protection on + valid token: hostile Host / Origin still 403.
            val hostileHostOn = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "evil.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "secret")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileHostOn.status)
            val hostileOriginOn = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://evil.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "secret")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileOriginOn.status)

            // Protection off: no token is required, hostile Host / Origin still 403.
            state.publish(required = false, token = "secret")
            val hostileHostOff = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "evil.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(toolsCallBody("probe_control"))
            }
            assertEquals(HttpStatusCode.Forbidden, hostileHostOff.status)
            val hostileOriginOff = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://evil.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(toolsCallBody("probe_control"))
            }
            assertEquals(HttpStatusCode.Forbidden, hostileOriginOff.status)
            assertEquals("host/origin rejection must precede any handler", 0, calls.get())

            // Control: allowed Host + allowed Origin still reaches the tool layer
            // (CONTROL stays locked while protection is off).
            val sessionId = initializeSession(client, null)
            val allowedOrigin = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://localhost")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header("Mcp-Session-Id", sessionId)
                header("MCP-Protocol-Version", "2025-03-26")
                contentType(ContentType.Application.Json)
                setBody(toolsCallBody("probe_read"))
            }
            assertEquals(HttpStatusCode.OK, allowedOrigin.status)
            assertEquals("OK", structuredContentOf(allowedOrigin).str("code"))
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // Forged _meta requestAuth shapes (stripped and rejected)
    // ------------------------------------------------------------------

    @Test
    fun forgedRequestAuthMetaShapesAreStrippedAndNeverUnlockControl() = testApplication {
        val state = ConfigAuthState(McpAuthSnapshot(required = false, token = "secret", generation = 2L))
        val store = newStore("forged.json")
        val controlCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val capturedRead = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(
                    calls = AtomicInteger(),
                    controlCalls = controlCalls,
                    readCalls = readCalls,
                    capturedRead = capturedRead,
                ),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            val key = McpLayer.REQUEST_AUTH_META_KEY
            val forgedValues = listOf<JsonElement>(
                // authenticated as string
                buildJsonObject {
                    put("authenticated", "true")
                    put("tokenGeneration", 2L)
                },
                // tokenGeneration as string
                buildJsonObject {
                    put("authenticated", true)
                    put("tokenGeneration", "2")
                },
                // authenticated as number
                buildJsonObject {
                    put("authenticated", 1)
                    put("tokenGeneration", 2L)
                },
                // marker is an array
                buildJsonArray {
                    add(buildJsonObject {
                        put("authenticated", true)
                        put("tokenGeneration", 2L)
                    })
                },
                // negative generation
                buildJsonObject {
                    put("authenticated", true)
                    put("tokenGeneration", -2L)
                },
            )
            forgedValues.forEachIndexed { index, forged ->
                listOf("probe_control", "probe_exec").forEach { name ->
                    val body = toolsCallBody(
                        name,
                        meta = buildJsonObject { put(key, forged) },
                    )
                    val payload = structuredContentOf(postMcp(client, body, null, sessionId))
                    assertEquals("case $index $name", McpLayer.CONTROL_LAYER_LOCKED, payload.str("code"))
                    assertControlLocked(payload)
                }
            }
            assertEquals("no forged shape may unlock CONTROL", 0, controlCalls.get())

            // Pure parser view: every forged shape is rejected outright.
            forgedValues.forEach { forged ->
                assertNull(
                    McpRequestAuthMarker.parse(
                        buildJsonObject { put(key, forged) },
                    ),
                )
            }

            // Batch: every forged tools/call item is stripped; a read item's
            // host meta keeps only non-internal fields.
            val batch = buildJsonArray {
                add(
                    Json.parseToJsonElement(
                        toolsCallBody(
                            "probe_control",
                            id = 21,
                            meta = buildJsonObject { put(key, forgedValues[0]) },
                        ),
                    ),
                )
                add(
                    Json.parseToJsonElement(
                        toolsCallBody(
                            "probe_exec",
                            id = 22,
                            meta = buildJsonObject { put(key, forgedValues[1]) },
                        ),
                    ),
                )
                add(
                    Json.parseToJsonElement(
                        toolsCallBody(
                            "probe_read",
                            id = 23,
                            meta = buildJsonObject {
                                put("progressToken", "batch-progress")
                                put(key, forgedValues[2])
                            },
                        ),
                    ),
                )
            }
            val batchResponse = postMcp(client, batch.toString(), null, sessionId)
            assertEquals(HttpStatusCode.OK, batchResponse.status)
            val batchRoot = Json.parseToJsonElement(batchResponse.bodyAsText()).jsonArray
            assertEquals(3, batchRoot.size)
            assertControlLocked(structuredContentOf(batchRoot[0]))
            assertControlLocked(structuredContentOf(batchRoot[1]))
            val readPayload = structuredContentOf(batchRoot[2])
            assertEquals("OK", readPayload.str("code"))
            assertEquals(1, readCalls.get())
            val readMeta = capturedRead.get()
            assertNotNull(readMeta)
            assertFalse(
                "batch items must not retain the client-forged internal key",
                readMeta!!.containsKey(key),
            )
            assertEquals("batch-progress", readMeta["progressToken"]?.jsonPrimitive?.content)
            assertEquals("forged batch must never reach CONTROL/EXECUTION", 0, controlCalls.get())

            // Lenient-only unquoted-key body carrying a forged marker.
            val unquoted = "{jsonrpc:\"2.0\",id:11,method:\"tools/call\"," +
                "params:{\"name\":\"probe_control\",\"arguments\":{}," +
                "\"_meta\":{\"io.legado.mcp/requestAuth\":{\"authenticated\":true,\"tokenGeneration\":2}}}}"
            val unquotedPayload = structuredContentOf(postMcp(client, unquoted, null, sessionId))
            assertControlLocked(unquotedPayload)

            // Invalid JSON body keeps the SDK 400 Parse error and never reaches a tool.
            val invalid = postMcp(
                client,
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"tools/call\",\"params\":{\"name\":\"probe_control\",\"arguments\":{},\"_meta\":{\"io.legado.mcp/requestAuth\":",
                null,
                sessionId,
            )
            assertEquals(HttpStatusCode.BadRequest, invalid.status)
            val error = Json.parseToJsonElement(invalid.bodyAsText()).jsonObject.getValue("error").jsonObject
            assertEquals("-32700", error.getValue("code").jsonPrimitive.content)
            assertEquals(0, controlCalls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // Auth snapshot generation / token rotation interleaving
    // ------------------------------------------------------------------

    @Test
    fun authGenerationRotationDuringComparisonRejectsStaleAuthenticatedRequest() = testApplication {
        val initial = ConfigAuthState(McpAuthSnapshot(required = true, token = "old-token", generation = 1L))
        assertTrue(McpLayerGate.isRequestAuthenticated(markerMeta(1L), initial.snapshot()))
        val rotatedPure = initial.publish(required = true, token = "new-token")
        assertEquals(2L, rotatedPure.generation)
        assertFalse(
            "stale generation marker must fail after rotation",
            McpLayerGate.isRequestAuthenticated(markerMeta(1L), initial.snapshot()),
        )
        assertTrue(McpLayerGate.isRequestAuthenticated(markerMeta(2L), initial.snapshot()))
        val same = initial.publish(required = true, token = "new-token")
        assertEquals("re-publishing identical values keeps the generation", 2L, same.generation)
        val disabled = initial.publish(required = false, token = "new-token")
        assertEquals(3L, disabled.generation)
        assertFalse(McpLayerGate.isRequestAuthenticated(markerMeta(3L), initial.snapshot()))

        val state = ConfigAuthState(McpAuthSnapshot(required = true, token = "old-token", generation = 1L))
        val store = newStore("rotation.json")
        val controlCalls = AtomicInteger()
        val capturedControl = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        val compareEntered = CompletableDeferred<Unit>()
        val compareRelease = CompletableDeferred<Unit>()
        val latchArmed = AtomicBoolean(false)
        val lastExpected = AtomicReference<String?>(null)
        application {
            installRealMcp(
                state = state,
                store = store,
                extraDescriptors = probeDescriptors(
                    controlCalls = controlCalls,
                    capturedControl = capturedControl,
                ),
                servers = servers,
                tokenMatcher = { expected, provided ->
                    lastExpected.set(expected)
                    if (latchArmed.get()) {
                        compareEntered.complete(Unit)
                        compareRelease.await()
                    }
                    BookSourceController.matchesJsSourceApiToken(expected, provided)
                },
            )
        }
        try {
            val sessionId = initializeSession(client, "old-token")
            coroutineScope {
                latchArmed.set(true)
                val pending = async {
                    postMcp(client, toolsCallBody("probe_control"), "old-token", sessionId)
                }
                compareEntered.await()
                assertEquals("the comparison must use the snapshot token", "old-token", lastExpected.get())
                // Rotate the token while the comparison for the old snapshot is in flight.
                val rotated = state.publish(required = true, token = "new-token")
                assertEquals(2L, rotated.generation)
                compareRelease.complete(Unit)
                val response = pending.await()
                assertEquals(HttpStatusCode.OK, response.status)
                val payload = structuredContentOf(response)
                assertEquals(McpLayer.CONTROL_LAYER_LOCKED, payload.str("code"))
                assertControlLocked(payload)
                assertEquals("stale-generation request must not reach the handler", 0, controlCalls.get())
                latchArmed.set(false)
            }

            // After rotation the old token is rejected at HTTP auth.
            assertEquals(
                HttpStatusCode.Unauthorized,
                postMcp(client, toolsCallBody("probe_control"), "old-token", sessionId).status,
            )
            // The new token with the new generation succeeds end-to-end.
            val fresh = postMcp(client, toolsCallBody("probe_control"), "new-token", sessionId)
            assertEquals(HttpStatusCode.OK, fresh.status)
            assertEquals("OK", structuredContentOf(fresh).str("code"))
            assertEquals(1, controlCalls.get())
            assertEquals(
                McpRequestAuthMarker(2L).toJson(),
                capturedControl.get()?.get(McpLayer.REQUEST_AUTH_META_KEY),
            )
        } finally {
            latchArmed.set(false)
            compareRelease.complete(Unit)
            for (server in servers) server.close()
        }
    }

    // ------------------------------------------------------------------
    // Registry gate pure behavior / missing providers
    // ------------------------------------------------------------------

    @Test
    fun registryGateEvaluatesPoliciesWithoutTouchingStoresForLegacyAndRead() = runBlocking {
        val host = RecordingToolHost()
        val counters = probeCounterMap()
        val registry = McpToolRegistry(
            host = host,
            reservedNames = emptySet(),
            authSnapshotProvider = { error("auth snapshot must not be read for LEGACY/READ/O7") },
            builtinPermissionsProvider = { error("permission store must not be read for LEGACY/READ/CONTROL") },
        )
        registry.registerHostAll(
            listOf(
                probeDescriptor("probe_legacy", McpLayerPolicy.LEGACY, counters.getValue("probe_legacy")),
                probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, counters.getValue("probe_read")),
                probeDescriptor("probe_control", McpLayerPolicy.CONTROL, counters.getValue("probe_control")),
                probeDescriptor("probe_exec", McpLayerPolicy.EXECUTION, counters.getValue("probe_exec")),
                probeDescriptor("save_source", McpLayerPolicy.LEGACY_O7, counters.getValue("save_source")),
            ),
        )
        val server = newServer()
        val connection = newConnection(server)
        try {
            assertEquals("OK", codeOf(invokeTool(host, connection, "probe_legacy", null)))
            assertEquals("OK", codeOf(invokeTool(host, connection, "probe_read", null)))
            assertEquals(1, counters.getValue("probe_legacy").get())
            assertEquals(1, counters.getValue("probe_read").get())

            assertControlLocked(structuredContentOf(invokeTool(host, connection, "probe_control", markerMeta(1L))))
            assertControlLocked(structuredContentOf(invokeTool(host, connection, "probe_exec", null)))

            // O7 provider throwing means "store unavailable" -> fail-closed red card.
            val o7 = structuredContentOf(invokeTool(host, connection, "save_source", null))
            assertToolDisabled(
                o7,
                McpLayer.PERMISSION_STORE_UNAVAILABLE,
                McpLayer.PERMISSION_STORE_GUIDANCE,
            )
            assertTrue(o7.str("message").isNotBlank())
            assertEquals("blocked calls must not reach handlers", 0, counters.getValue("save_source").get())
            assertEquals(0, counters.getValue("probe_control").get())
            assertEquals(0, counters.getValue("probe_exec").get())
        } finally {
            server.close()
        }
    }

    // ------------------------------------------------------------------
    // Legacy entry points: eval_js / debug_source / pack_selftest /
    // set_http_log_recording never gated by the new lock or O7 switch
    // ------------------------------------------------------------------

    @Test
    fun legacyEntryPointsRemainOutsideControlLockAndO7Switch() = runBlocking {
        val state = ConfigAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore("legacy.json")
        val server = newServer()
        val manager = FakePackManager()
        val registry = McpToolRegistry(
            host = SdkServerToolHost(server),
            reservedNames = emptySet(),
            authSnapshotProvider = { state.snapshot() },
            builtinPermissionsProvider = { store },
        )
        try {
            McpToolServer.registerTools(
                registry = registry,
                saveDeclarativeSource = { source -> source },
                loadBookSourcePart = { _ -> null },
                loadBookSource = { _ -> null },
            )
            McpPackTools(
                managerProvider = { manager },
                permissions = PackToolPermissionStore(File(temp.newFolder(), "tool-permissions.json")),
                metricsReaderProvider = { null },
            ).register(registry)

            val legacyEntries = listOf(
                "eval_js",
                "debug_source",
                "pack_selftest",
                "set_http_log_recording",
            )
            legacyEntries.forEach { name ->
                val descriptor = registry.descriptorFor(name)
                assertNotNull("missing descriptor $name", descriptor)
                assertEquals("$name must stay LEGACY", McpLayerPolicy.LEGACY, descriptor!!.policy)
            }
            // The four O7 tools are the only legacy descriptors with LEGACY_O7.
            McpBuiltinPermissionStore.BUILTIN_TOOLS.forEach { name ->
                assertEquals(
                    "$name must be LEGACY_O7",
                    McpLayerPolicy.LEGACY_O7,
                    registry.descriptorFor(name)!!.policy,
                )
            }
            assertEquals(McpLayerPolicy.LEGACY, registry.descriptorFor("check_source")!!.policy)
            assertEquals(McpLayerPolicy.LEGACY, registry.descriptorFor("pack_set_enabled")!!.policy)

            val connection = newConnection(server)
            // Protection off, no marker, O7 switches all disabled.
            legacyEntries.forEach { name ->
                val result = invokeServerTool(server, connection, name, buildJsonObject { })
                assertEquals(
                    "legacy entry $name must reach its handler, not the layer gate",
                    "INVALID_REQUEST",
                    codeOf(result),
                )
            }
            // Protection on + valid marker: these entries stay untouched too.
            state.publish(required = true, token = "secret")
            legacyEntries.forEach { name ->
                val result = invokeServerTool(server, connection, name, buildJsonObject { }, markerMeta(2L))
                assertEquals(
                    "legacy entry $name must not be locked under protection on",
                    "INVALID_REQUEST",
                    codeOf(result),
                )
            }
        } finally {
            server.close()
        }
    }

    // ------------------------------------------------------------------
    // R layer: no per-tool authorization gate
    // ------------------------------------------------------------------

    @Test
    fun readDiagnosticToolsBypassPerToolStoresAndControlLock() = runBlocking {
        val state = ConfigAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val corruptFile = File(temp.newFolder("corrupt-store"), "builtin.json")
        corruptFile.writeText("not-json", Charsets.UTF_8)
        val corruptStore = McpBuiltinPermissionStore(corruptFile)
        assertFalse(corruptStore.isReadable())

        val server = newServer()
        val registry = McpToolRegistry(
            host = SdkServerToolHost(server),
            reservedNames = emptySet(),
            authSnapshotProvider = { state.snapshot() },
            builtinPermissionsProvider = { corruptStore },
        )
        val diagnostics = McpDiagnosticsSource(
            processEpoch = "ep-read-gate",
            wallClock = { 1_700_000_000_000L },
            appInfoProvider = {
                McpAppInfo(
                    applicationId = "io.legado.ryz",
                    versionName = "3.13.0",
                    versionCode = 12345L,
                    targetSdk = 36,
                )
            },
            lifecycleProvider = {
                LifecycleSnapshot(
                    foreground = true,
                    topActivity = null,
                    activities = emptyList(),
                    services = emptyList(),
                    activitiesTruncated = false,
                    servicesTruncated = false,
                )
            },
            taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
            packCountsProvider = { null },
            authProvider = {
                McpAuthState(state.snapshot().required, state.snapshot().tokenConfigured)
            },
            recordingEnabledProvider = { false },
            packEventFeedProvider = { null },
            crashReader = McpCrashReader(crashDirProvider = { null }),
        )
        try {
            McpWaveNineWiring.registerDiagnosticAndEventTools(
                registry,
                McpDiagnosticsTools(diagnostics),
                McpEventTools(McpEventBroker(expireScheduler = false), diagnostics),
            )
            // Then the real permission tool (get_mcp_permissions) as well.
            McpPermissionTools(
                authSnapshotProvider = { state.snapshot() },
                builtinPermissions = corruptStore,
                managerProvider = { FakePackManager() },
                packCommandGrants = null,
            ).register(registry)

            HostMcpToolNames.READ_DIAGNOSTIC.forEach { name ->
                val descriptor = registry.descriptorFor(name)
                assertNotNull("missing R descriptor $name", descriptor)
                assertEquals("$name must be READ_DIAGNOSTIC", McpLayerPolicy.READ_DIAGNOSTIC, descriptor!!.policy)
            }
            val connection = newConnection(server)
            // Even with protection off, corrupt permission store, and no marker,
            // read tools are not blocked by any per-tool gate.
            val appState = invokeServerTool(server, connection, "get_app_state", buildJsonObject { })
            assertEquals("OK", codeOf(appState))
            assertFalse(appState.isError == true)
            val appStateData = dataJson(appState)
            assertEquals("ep-read-gate", appStateData.str("processEpoch"))
            assertTrue(appStateData.getValue("packs").jsonObject.getValue("installedCount") is JsonNull)

            val permissions = invokeServerTool(
                server,
                connection,
                "get_mcp_permissions",
                buildJsonObject { },
            )
            assertEquals("OK", codeOf(permissions))
            val legacyWrites = dataJson(permissions).getValue("legacyWrites").jsonArray
            assertEquals(4, legacyWrites.size)
            assertTrue(legacyWrites.all { !it.jsonObject.getValue("enabled").jsonPrimitive.content.toBoolean() })
            assertTrue(dataJson(permissions).str("guidance").contains("内置权限存储不可读"))

            // CONTROL tool on the same registry stays locked.
            assertControlLocked(
                structuredContentOf(invokeServerTool(server, connection, "set_mcp_tool_enabled", buildJsonObject { })),
            )
        } finally {
            server.close()
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun newStore(name: String): McpBuiltinPermissionStore =
        McpBuiltinPermissionStore(File(temp.newFolder(name), "builtin.json"))

    private fun probeCounterMap(): Map<String, AtomicInteger> = mapOf(
        "probe_legacy" to AtomicInteger(),
        "probe_read" to AtomicInteger(),
        "probe_control" to AtomicInteger(),
        "probe_exec" to AtomicInteger(),
        "save_source" to AtomicInteger(),
    )

    private fun probeDescriptors(
        calls: AtomicInteger = AtomicInteger(),
        capturedControl: AtomicReference<JsonObject?>? = null,
        controlCalls: AtomicInteger? = null,
        readCalls: AtomicInteger? = null,
        capturedRead: AtomicReference<JsonObject?>? = null,
    ): List<McpToolDescriptor> {
        val controlCounter = controlCalls ?: calls
        val readCounter = readCalls ?: calls
        return listOf(
            probeDescriptor("probe_legacy", McpLayerPolicy.LEGACY, calls),
            probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, readCounter, capturedRead),
            probeDescriptor("probe_control", McpLayerPolicy.CONTROL, controlCounter, capturedControl),
            probeDescriptor("probe_exec", McpLayerPolicy.EXECUTION, controlCounter),
        )
    }

    private fun probeDescriptor(
        name: String,
        policy: McpLayerPolicy,
        counter: AtomicInteger,
        capturedMeta: AtomicReference<JsonObject?>? = null,
    ): McpToolDescriptor = McpToolDescriptor(
        name = name,
        description = "w4a probe $name",
        inputSchema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
        toolAnnotations = ToolAnnotations(
            readOnlyHint = policy == McpLayerPolicy.READ_DIAGNOSTIC,
            openWorldHint = false,
        ),
        owner = McpToolOwner.HOST,
        policy = policy,
        handler = { request ->
            counter.incrementAndGet()
            capturedMeta?.set(request.meta?.json)
            PackMcpJson.success(
                buildJsonObject {
                    put("tool", name)
                    put("policy", policy.name)
                },
            )
        },
    )

    private fun Application.installRealMcp(
        state: ConfigAuthState,
        store: McpBuiltinPermissionStore,
        extraDescriptors: List<McpToolDescriptor>,
        servers: MutableList<Server>,
        snapshotProvider: () -> McpAuthSnapshot = { state.snapshot() },
        tokenMatcher: suspend (String?, String?) -> Boolean = { expected, provided ->
            BookSourceController.matchesJsSourceApiToken(expected, provided)
        },
    ) {
        configureMcp(
            authSnapshotProvider = snapshotProvider,
            unauthorizedMessage = { "unauthorized" },
            allowedHosts = listOf("localhost"),
            allowedOrigins = listOf("http://localhost"),
            tokenMatcher = tokenMatcher,
        ) {
            val server = newServer()
            val registry = McpToolRegistry(
                host = SdkServerToolHost(server),
                reservedNames = emptySet(),
                authSnapshotProvider = { state.snapshot() },
                builtinPermissionsProvider = { store },
            )
            McpToolServer.registerTools(
                registry = registry,
                saveDeclarativeSource = { source -> source },
                loadBookSourcePart = { _ -> null },
                loadBookSource = { _ -> null },
            )
            McpPackTools(
                managerProvider = { FakePackManager() },
                permissions = PackToolPermissionStore(File(temp.newFolder(), "perm.json")),
                metricsReaderProvider = { null },
            ).register(registry)
            registry.registerHostAll(extraDescriptors)
            servers += server
            server
        }
    }

    private suspend fun postMcpRaw(
        client: HttpClient,
        body: ByteArray,
        token: String?,
        sessionId: String? = null,
    ): HttpResponse = client.request(McpAccess.PATH) {
        method = HttpMethod.Post
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        header("MCP-Protocol-Version", "2025-03-26")
        if (sessionId != null) header("Mcp-Session-Id", sessionId)
        if (token != null) header(McpAccess.TOKEN_HEADER, token)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun postMcp(
        client: HttpClient,
        body: String,
        token: String?,
        sessionId: String? = null,
    ): HttpResponse = postMcpRaw(client, body.encodeToByteArray(), token, sessionId)

    private fun initializeBody(): String =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"w4a-counterexample","version":"1"}}}"""

    private suspend fun initializeSession(client: HttpClient, token: String?): String {
        val init = postMcp(client, initializeBody(), token)
        assertEquals(HttpStatusCode.OK, init.status)
        val sessionId = init.headers["Mcp-Session-Id"]
        assertNotNull("initialize must return Mcp-Session-Id", sessionId)
        val initialized = postMcp(
            client,
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            token,
            sessionId,
        )
        assertTrue(
            "initialized notification must be accepted, was ${initialized.status}",
            initialized.status.value in 200..299,
        )
        return sessionId!!
    }

    private fun toolsCallBody(
        name: String,
        meta: JsonObject? = null,
        arguments: JsonObject = buildJsonObject { },
        id: Int = 1,
    ): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
            if (meta != null) put("_meta", meta)
        })
    }.toString()

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(McpLayer.REQUEST_AUTH_META_KEY, McpRequestAuthMarker(generation).toJson())
    }

    private suspend fun structuredContentOf(response: HttpResponse): JsonObject {
        val text = response.bodyAsText()
        return structuredContentOf(Json.parseToJsonElement(text))
    }

    private fun structuredContentOf(result: CallToolResult): JsonObject =
        result.structuredContent!!

    private fun structuredContentOf(element: JsonElement): JsonObject =
        element.jsonObject.getValue("result").jsonObject
            .getValue("structuredContent").jsonObject

    private fun JsonObject.str(key: String): String =
        getValue(key).jsonPrimitive.content

    private fun JsonObject.bool(key: String): Boolean =
        getValue(key).jsonPrimitive.content.toBoolean()

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataJson(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun assertControlLocked(payload: JsonObject) {
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, payload.str("code"))
        assertTrue(payload.bool("isError"))
        val data = payload.getValue("data").jsonObject
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("1", data.getValue("schemaVersion").jsonPrimitive.content)
        assertEquals(McpLayer.TOKEN_PROTECTION_REQUIRED, data.str("reason"))
        assertEquals(McpLayer.CONTROL_GUIDANCE, data.str("guidance"))
        assertTrue(payload.str("message").isNotBlank())
    }

    private fun assertToolDisabled(
        payload: JsonObject,
        expectedReason: String,
        expectedGuidance: String,
    ) {
        assertEquals(McpLayer.TOOL_DISABLED, payload.str("code"))
        assertTrue(payload.bool("isError"))
        val data = payload.getValue("data").jsonObject
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("1", data.getValue("schemaVersion").jsonPrimitive.content)
        assertEquals(expectedReason, data.str("reason"))
        assertEquals(expectedGuidance, data.str("guidance"))
        assertTrue(payload.str("message").isNotBlank())
    }

    private suspend fun invokeTool(
        host: RecordingToolHost,
        connection: ClientConnection,
        name: String,
        meta: JsonObject?,
        arguments: JsonObject = buildJsonObject { },
    ): CallToolResult = host.handlers.getValue(name)(
        connection,
        CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = arguments,
                meta = meta?.let { RequestMeta(it) },
            ),
        ),
    )

    private suspend fun invokeServerTool(
        server: Server,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
        meta: JsonObject? = null,
    ): CallToolResult = server.tools.getValue(name).handler(
        connection,
        CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = arguments,
                meta = meta?.let { RequestMeta(it) },
            ),
        ),
    )

    private fun newServer(): Server = Server(
        serverInfo = Implementation(name = "w4a-auth", version = "1"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = true),
                resources = ServerCapabilities.Resources(),
                logging = ServerCapabilities.Logging,
            ),
        ),
    )

    private suspend fun newConnection(server: Server): ClientConnection {
        val session = server.createSession(NoopTransport())
        return server.clientConnection(session.sessionId)
    }

    private class RecordingToolHost : McpToolHost {
        val tools = LinkedHashMap<String, Tool>()
        val handlers = LinkedHashMap<String, suspend ClientConnection.(CallToolRequest) -> CallToolResult>()

        override fun addTool(
            tool: Tool,
            handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
        ) {
            tools[tool.name] = tool
            handlers[tool.name] = handler
        }

        override fun removeTool(name: String): Boolean {
            handlers.remove(name)
            return tools.remove(name) != null
        }
    }

    private class NoopTransport : Transport {
        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() = Unit

        override fun onClose(block: () -> Unit) = Unit

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
    }
}
