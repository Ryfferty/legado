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
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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

class McpLayerAuthorizationTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    // ---------- Pure transform tests ----------

    @Test
    fun clientForgedMetaKeysAreStrippedBeforeInjection() {
        val marker = McpRequestAuthMarker(7L)
        val forged = buildJsonObject {
            put(McpLayer.AUTHENTICATED_FIELD, true)
            put(McpLayer.TOKEN_GENERATION_FIELD, 999L)
        }

        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", "save_source")
                put("arguments", buildJsonObject { })
                put("_meta", buildJsonObject {
                    put("progressToken", "p1")
                    put(McpLayer.REQUEST_AUTH_META_KEY, forged)
                })
            })
        }
        val injected = McpRequestBodyAuth.transformBytes(request.toString().encodeToByteArray(), marker)
        assertNotNull(injected)
        val injectedMeta = metaOf(Json.parseToJsonElement(injected!!.decodeToString()))
        assertEquals(marker.toJson(), injectedMeta.getValue(McpLayer.REQUEST_AUTH_META_KEY))
        assertEquals("p1", injectedMeta.getValue("progressToken").jsonPrimitive.content)

        // Protection off / unauthenticated branch: client key stripped, nothing injected.
        val stripped = McpRequestBodyAuth.transformBytes(request.toString().encodeToByteArray(), null)
        assertNotNull(stripped)
        val strippedMeta = metaOf(Json.parseToJsonElement(stripped!!.decodeToString()))
        assertFalse(strippedMeta.containsKey(McpLayer.REQUEST_AUTH_META_KEY))
        assertEquals("p1", strippedMeta.getValue("progressToken").jsonPrimitive.content)

        // Client metadata is not rewritten when there is neither a forged key nor a marker.
        val clean = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 2)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", "get_source")
                put("arguments", buildJsonObject { })
            })
        }
        assertNull(McpRequestBodyAuth.transformBytes(clean.toString().encodeToByteArray(), null))

        // No injection into non-tools/call methods; forged key still stripped.
        val toolsList = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 3)
            put("method", "tools/list")
            put("params", buildJsonObject {
                put("_meta", buildJsonObject { put(McpLayer.REQUEST_AUTH_META_KEY, forged) })
            })
        }
        val strippedList = McpRequestBodyAuth.transformBytes(toolsList.toString().encodeToByteArray(), marker)
        assertNotNull(strippedList)
        val listRoot = Json.parseToJsonElement(strippedList!!.decodeToString()).jsonObject
        val listParams = listRoot.getValue("params").jsonObject
        assertFalse(listParams.containsKey("_meta"))

        val listClean = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 4)
            put("method", "tools/list")
        }
        assertNull(McpRequestBodyAuth.transformBytes(listClean.toString().encodeToByteArray(), marker))

        // Batch arrays are transformed per item.
        val batch = buildJsonArray {
            add(request)
            add(clean)
            add(toolsList)
        }
        val transformedBatch = McpRequestBodyAuth.transformBytes(batch.toString().encodeToByteArray(), marker)
        assertNotNull(transformedBatch)
        val batchRoot = Json.parseToJsonElement(transformedBatch!!.decodeToString()).jsonArray
        assertEquals(3, batchRoot.size)
        assertEquals(
            marker.toJson(),
            metaOf(batchRoot[0]).getValue(McpLayer.REQUEST_AUTH_META_KEY),
        )
        assertEquals(
            marker.toJson(),
            metaOf(batchRoot[1]).getValue(McpLayer.REQUEST_AUTH_META_KEY),
        )
        assertFalse(
            (batchRoot[2].jsonObject.getValue("params").jsonObject).containsKey("_meta")
        )

        // [W1-H B1] Empty / unparseable bodies are rewritten to the SDK-rejected
        // sentinel, never passed through unchanged. A valid empty array needs no
        // rewrite, and lenient-parsable scalars are handed through unchanged so
        // the SDK keeps its existing 400 Invalid Request semantics for them.
        assertEquals(
            McpRequestBodyAuth.INVALID_BODY_SENTINEL,
            McpRequestBodyAuth.transformBytes(ByteArray(0), marker)?.decodeToString(),
        )
        assertEquals(
            McpRequestBodyAuth.INVALID_BODY_SENTINEL,
            McpRequestBodyAuth.transformBytes("{jsonrpc:".encodeToByteArray(), marker)?.decodeToString(),
        )
        assertNull(McpRequestBodyAuth.transformBytes("not-json".encodeToByteArray(), marker))
        assertNull(McpRequestBodyAuth.transformBytes("[]".encodeToByteArray(), marker))
    }

    @Test
    fun markerParsingIsStrict() {
        val valid = buildJsonObject {
            put(McpLayer.AUTHENTICATED_FIELD, true)
            put(McpLayer.TOKEN_GENERATION_FIELD, 5L)
        }
        assertEquals(
            McpRequestAuthMarker(5L),
            McpRequestAuthMarker.parse(buildJsonObject {
                put(McpLayer.REQUEST_AUTH_META_KEY, valid)
            }),
        )
        assertNull(McpRequestAuthMarker.parse(null))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject { }))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject {
            put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, "true")
                put(McpLayer.TOKEN_GENERATION_FIELD, 5L)
            })
        }))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject {
            put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, true)
                put(McpLayer.TOKEN_GENERATION_FIELD, "5")
            })
        }))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject {
            put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, true)
                put(McpLayer.TOKEN_GENERATION_FIELD, 1.5)
            })
        }))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject {
            put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, false)
                put(McpLayer.TOKEN_GENERATION_FIELD, 5L)
            })
        }))
        assertNull(McpRequestAuthMarker.parse(buildJsonObject {
            put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, true)
                put(McpLayer.TOKEN_GENERATION_FIELD, -1L)
            })
        }))
    }

    @Test
    fun authStatePublishesGenerationWithSnapshotValues() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 3L))
        val initial = state.snapshot()
        assertEquals(3L, initial.generation)
        assertEquals("secret", initial.token)
        assertTrue(initial.toString().contains("tokenConfigured=true"))
        assertFalse(initial.toString().contains("secret"))

        // sync with unchanged values keeps the generation.
        assertEquals(3L, state.sync(true, "secret").generation)
        // sync with changed values advances the generation.
        val changed = state.sync(false, "secret")
        assertEquals(4L, changed.generation)
        assertFalse(changed.required)
        // [W1-H N3] publish with identical values keeps the generation so
        // re-saving the same token does not reject in-flight snapshots.
        val repeated = state.publish(false, "secret")
        assertEquals(4L, repeated.generation)
        assertFalse(repeated.required)
        // publish with changed values advances the generation inside the same section.
        val rotated = state.publish(true, " rotated ")
        assertEquals(5L, rotated.generation)
        assertEquals("rotated", rotated.token)
        assertTrue(rotated.newControlAvailable)
        assertEquals(McpAuthSnapshot(true, "rotated", 5L), state.snapshot())
    }

    @Test
    fun authStateDefaultGenerationIsRandomNonZero63Bit() {
        val first = McpAuthState().snapshot()
        val second = McpAuthState().snapshot()
        listOf(first, second).forEach { snapshot ->
            assertTrue("initial generation must be positive", snapshot.generation > 0L)
            assertTrue(
                "initial generation must stay a non-negative 63-bit value with room to advance",
                snapshot.generation < Long.MAX_VALUE,
            )
        }
        assertTrue(
            "independent default states must not share a predictable generation",
            first.generation != second.generation,
        )
        assertTrue(first.required)
        assertNull(first.token)
    }

    @Test
    fun unparseableTransformRewritesToSdkRejectedSentinel() {
        val marker = McpRequestAuthMarker(3L)
        listOf(
            ByteArray(0),
            "{jsonrpc:".encodeToByteArray(),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x7B.toByte()),
        ).forEach { invalid ->
            val out = McpRequestBodyAuth.transformBytes(invalid, marker)
            val rewritten = requireNotNull(out) { "unparseable body must not be passed through" }
            assertFalse("must not return the original bytes", rewritten.contentEquals(invalid))
            assertEquals(McpRequestBodyAuth.INVALID_BODY_SENTINEL, rewritten.decodeToString())
        }
        // The sentinel is rejected by the SDK's own lenient parser, so the SDK
        // answers with its existing 400 Parse error semantics.
        var sdkThrew = false
        try {
            McpJson.parseToJsonElement(McpRequestBodyAuth.INVALID_BODY_SENTINEL)
        } catch (_: Exception) {
            sdkThrew = true
        }
        assertTrue("SDK parser must reject the sentinel", sdkThrew)

        // A lenient-parsable scalar is not a JSON-RPC message; it passes
        // through unchanged and the SDK rejects it with its existing 400
        // Invalid Request response.
        assertNull(McpRequestBodyAuth.transformBytes("not-json".encodeToByteArray(), marker))

        // A clean valid body still passes through unchanged.
        val clean = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        assertNull(McpRequestBodyAuth.transformBytes(clean.encodeToByteArray(), marker))
        // The host understands the same lenient JSON surface as the SDK, so an
        // unquoted-key request with nothing to strip/inject needs no rewrite.
        val cleanUnquoted = """{jsonrpc:"2.0",id:2,method:"tools/list"}"""
        assertNull(McpRequestBodyAuth.transformBytes(cleanUnquoted.encodeToByteArray(), marker))

        // A lenient-only unquoted-key body carrying a forged marker is parsed
        // (not passed through) and the internal key is stripped.
        val forgedUnquoted = """{jsonrpc:"2.0","id":3,"method":"tools/call","params":{"name":"probe_control","arguments":{},"_meta":{"io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":7}}}}"""
        val rewritten = McpRequestBodyAuth.transformBytes(forgedUnquoted.encodeToByteArray(), null)
        assertNotNull(rewritten)
        val rewrittenRoot = Json.parseToJsonElement(rewritten!!.decodeToString()).jsonObject
        val rewrittenParams = rewrittenRoot.getValue("params").jsonObject
        assertFalse(
            (rewrittenParams["_meta"] as? JsonObject)
                ?.containsKey(McpLayer.REQUEST_AUTH_META_KEY) ?: false,
        )
    }

    // ---------- Registry gate matrix ----------

    @Test
    fun controlAndExecutionGateMatrix() = runBlocking {
        val server = newServer()
        val connection = newConnection(server)
        try {
            listOf(
                "probe_control" to McpLayerPolicy.CONTROL,
                "probe_exec" to McpLayerPolicy.EXECUTION,
            ).forEach { (name, policy) ->
                val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 5L))
                val store = newStore()
                val host = RecordingToolHost()
                val counter = AtomicInteger()
                val registry = newRegistry(host, state, store)
                registry.registerHostAll(listOf(probeDescriptor(name, policy, counter)))

                assertOk(invoke(host, connection, name, markerMeta(5L)))
                assertEquals(1, counter.get())

                listOf<JsonObject?>(
                    null,
                    markerMeta(4L),
                    markerMeta(6L),
                    buildJsonObject {
                        put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                            put(McpLayer.AUTHENTICATED_FIELD, "true")
                            put(McpLayer.TOKEN_GENERATION_FIELD, 5L)
                        })
                    },
                    buildJsonObject {
                        put(McpLayer.REQUEST_AUTH_META_KEY, buildJsonObject {
                            put(McpLayer.AUTHENTICATED_FIELD, true)
                            put(McpLayer.TOKEN_GENERATION_FIELD, "5")
                        })
                    },
                ).forEach { meta ->
                    assertLocked(invoke(host, connection, name, meta))
                }
                assertEquals("locked calls must not reach the handler", 1, counter.get())

                // required=false locks even with a marker carrying the current generation.
                val off = state.publish(required = false, token = "secret")
                assertLocked(invoke(host, connection, name, markerMeta(off.generation)))
                assertLocked(invoke(host, connection, name, null))

                // required=true with blank token locks.
                val blank = state.publish(required = true, token = "   ")
                assertLocked(invoke(host, connection, name, markerMeta(blank.generation)))

                // Fresh authenticated snapshot allows again.
                val fresh = state.publish(required = true, token = "secret")
                assertOk(invoke(host, connection, name, markerMeta(fresh.generation)))
                assertEquals(2, counter.get())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun legacyReadDiagnosticAndO7GatesStayIndependent() = runBlocking {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val host = RecordingToolHost()
        val legacyCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val o7Calls = AtomicInteger()
        val registry = newRegistry(host, state, store)
        registry.registerHostAll(
            listOf(
                probeDescriptor("probe_legacy", McpLayerPolicy.LEGACY, legacyCalls),
                probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, readCalls),
                probeDescriptor("save_source", McpLayerPolicy.LEGACY_O7, o7Calls),
            )
        )
        val server = newServer()
        val connection = newConnection(server)
        try {
            // Protection off: LEGACY and READ_DIAGNOSTIC still run without any marker.
            assertOk(invoke(host, connection, "probe_legacy", null))
            assertOk(invoke(host, connection, "probe_read", null))
            assertEquals(1, legacyCalls.get())
            assertEquals(1, readCalls.get())

            // O7: disabled by default, enabled only via the builtin store.
            val disabled = invoke(host, connection, "save_source", null)
            assertEquals(McpLayer.TOOL_DISABLED, codeOf(disabled))
            assertEquals(0, o7Calls.get())
            assertTrue(store.setEnabled("save_source", true))
            assertOk(invoke(host, connection, "save_source", null))
            assertEquals(1, o7Calls.get())
            assertTrue(store.setEnabled("save_source", false))
            assertEquals(
                McpLayer.TOOL_DISABLED,
                codeOf(invoke(host, connection, "save_source", null)),
            )

            // Corrupt store fails closed.
            val corruptFile = File(temp.newFolder(), "corrupt.json")
            corruptFile.writeText("bad", Charsets.UTF_8)
            val corruptHost = RecordingToolHost()
            val corruptRegistry = newRegistry(
                corruptHost,
                state,
                McpBuiltinPermissionStore(corruptFile),
            )
            corruptRegistry.registerHostAll(
                listOf(probeDescriptor("save_source", McpLayerPolicy.LEGACY_O7, o7Calls))
            )
            val corrupt = invoke(corruptHost, connection, "save_source", null)
            assertEquals(McpLayer.TOOL_DISABLED, codeOf(corrupt))
            assertEquals(McpLayer.PERMISSION_STORE_UNAVAILABLE, dataOf(corrupt).getValue("reason").jsonPrimitive.content)

            // Protection on with valid token header but no host marker: LEGACY / READ stay open.
            val enabled = state.publish(required = true, token = "secret")
            assertOk(invoke(host, connection, "probe_legacy", null))
            assertOk(invoke(host, connection, "probe_read", null))
            assertOk(invoke(host, connection, "probe_legacy", markerMeta(enabled.generation)))
        } finally {
            server.close()
        }
    }

    // ---------- HTTP wiring tests (real mcpStreamableHttp transport) ----------

    @Test
    fun httpMissingOrWrongTokenRejectsBeforeParsingAndHostOriginStillChecked() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls)),
                servers = servers,
            )
        }
        try {
            val validBody = toolsCallBody("probe_control")
            listOf(null, "wrong").forEach { token ->
                val response = postMcp(client, validBody, token)
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            }
            assertEquals("401 must happen before any tool handler runs", 0, calls.get())

            // Valid token initializes the real transport and reaches the CONTROL tool.
            val sessionId = initializeSession(client, "secret")
            val ok = postMcp(client, validBody, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, ok.status)
            assertEquals("OK", structuredContentOf(ok).getValue("code").jsonPrimitive.content)
            assertEquals(1, calls.get())

            // Empty configured token behaves like the previous comparison: reject even with a header.
            val emptyState = McpAuthState(McpAuthSnapshot(required = true, token = null, generation = 2L))
            assertTrue(
                McpLayerGate.isRequestAuthenticated(
                    buildJsonObject {
                        put(McpLayer.REQUEST_AUTH_META_KEY, McpRequestAuthMarker(2L).toJson())
                    },
                    emptyState.snapshot(),
                ).not()
            )

            // Host / Origin protections remain unchanged on /mcp.
            val hostileHost = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "example.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "secret")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileHost.status)

            val hostileOrigin = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://example.test")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "secret")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileOrigin.status)
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun httpValidTokenInjectsMarkerAndGatedToolReceivesIt() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 4L))
        val store = newStore()
        val calls = AtomicInteger()
        val captured = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls, captured),
                    probeDescriptor("probe_exec", McpLayerPolicy.EXECUTION, calls),
                    probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, calls),
                ),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, "secret")
            val forged = buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, true)
                put(McpLayer.TOKEN_GENERATION_FIELD, 999L)
            }
            val body = toolsCallBody(
                "probe_control",
                meta = buildJsonObject {
                    put("progressToken", "p1")
                    put(McpLayer.REQUEST_AUTH_META_KEY, forged)
                },
            )
            val response = postMcp(client, body, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = structuredContentOf(response)
            assertEquals("OK", payload.getValue("code").jsonPrimitive.content)
            assertEquals(
                McpRequestAuthMarker(4L).toJson(),
                captured.get()?.getValue(McpLayer.REQUEST_AUTH_META_KEY),
            )
            assertEquals("p1", captured.get()?.getValue("progressToken")?.jsonPrimitive?.content)

            val execResponse = postMcp(client, toolsCallBody("probe_exec"), "secret", sessionId)
            assertEquals(HttpStatusCode.OK, execResponse.status)
            assertEquals(
                "OK",
                structuredContentOf(execResponse).getValue("code").jsonPrimitive.content,
            )

            val readResponse = postMcp(client, toolsCallBody("probe_read"), "secret", sessionId)
            assertEquals(HttpStatusCode.OK, readResponse.status)
            assertEquals(3, calls.get())

            val unauthenticated = postMcp(client, toolsCallBody("probe_control"), null, sessionId)
            assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun protectionOffWithCorrectTokenHeaderLocksControlButAllowsLegacyAndUiO7() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = "secret", generation = 2L))
        val store = newStore()
        assertTrue(store.setEnabled("save_source", true))
        val calls = AtomicInteger()
        val captured = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls),
                    probeDescriptor("probe_exec", McpLayerPolicy.EXECUTION, calls),
                    probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, calls, captured),
                    probeDescriptor("probe_legacy", McpLayerPolicy.LEGACY, calls),
                    probeDescriptor("save_source", McpLayerPolicy.LEGACY_O7, calls),
                ),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, "secret")
            val forgedBody = toolsCallBody(
                "probe_control",
                meta = buildJsonObject {
                    put(McpLayer.REQUEST_AUTH_META_KEY, McpRequestAuthMarker(2L).toJson())
                },
            )
            val controlResponse = postMcp(client, forgedBody, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, controlResponse.status)
            val controlPayload = structuredContentOf(controlResponse)
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                controlPayload.getValue("code").jsonPrimitive.content,
            )
            val controlData = controlPayload.getValue("data").jsonObject
            assertEquals(
                McpLayer.TOKEN_PROTECTION_REQUIRED,
                controlData.getValue("reason").jsonPrimitive.content,
            )
            assertEquals(
                McpLayer.CONTROL_GUIDANCE,
                controlData.getValue("guidance").jsonPrimitive.content,
            )
            assertEquals("locked CONTROL call must not reach the handler", 0, calls.get())

            // Client-forged internal key is stripped even while protection is off.
            val readBody = toolsCallBody(
                "probe_read",
                meta = buildJsonObject {
                    put("progressToken", "r1")
                    put(McpLayer.REQUEST_AUTH_META_KEY, McpRequestAuthMarker(2L).toJson())
                },
            )
            val readResponse = postMcp(client, readBody, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, readResponse.status)
            assertEquals("OK", structuredContentOf(readResponse).getValue("code").jsonPrimitive.content)
            assertEquals("r1", captured.get()?.getValue("progressToken")?.jsonPrimitive?.content)
            assertFalse(
                "client-forged internal meta key must be stripped",
                captured.get()?.containsKey(McpLayer.REQUEST_AUTH_META_KEY) ?: false,
            )
            assertEquals(1, calls.get())

            val execResponse = postMcp(client, toolsCallBody("probe_exec"), "secret", sessionId)
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                structuredContentOf(execResponse).getValue("code").jsonPrimitive.content,
            )

            listOf("probe_read", "probe_legacy").forEach { name ->
                val payload = structuredContentOf(
                    postMcp(client, toolsCallBody(name), "secret", sessionId)
                )
                assertEquals(name, "OK", payload.getValue("code").jsonPrimitive.content)
            }

            // UI-enabled O7 builtin write tool stays callable as LEGACY while protection is off.
            val o7Payload = structuredContentOf(
                postMcp(client, toolsCallBody("save_source"), "secret", sessionId)
            )
            assertEquals("OK", o7Payload.getValue("code").jsonPrimitive.content)
            assertTrue(store.setEnabled("save_source", false))
            val o7Disabled = structuredContentOf(
                postMcp(client, toolsCallBody("save_source"), "secret", sessionId)
            )
            assertEquals(McpLayer.TOOL_DISABLED, o7Disabled.getValue("code").jsonPrimitive.content)
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun httpBatchStripsForgedKeysAndInjectsEveryToolsCall() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 3L))
        val store = newStore()
        val calls = AtomicInteger()
        val capturedControl = AtomicReference<JsonObject?>(null)
        val capturedExec = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls, capturedControl),
                    probeDescriptor("probe_exec", McpLayerPolicy.EXECUTION, calls, capturedExec),
                ),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, "secret")
            val forged = buildJsonObject {
                put(McpLayer.AUTHENTICATED_FIELD, true)
                put(McpLayer.TOKEN_GENERATION_FIELD, 42L)
            }
            val batch = buildJsonArray {
                add(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", "tools/call")
                    put("params", buildJsonObject {
                        put("name", "probe_control")
                        put("arguments", buildJsonObject { })
                        put("_meta", buildJsonObject {
                            put("progressToken", "a")
                            put(McpLayer.REQUEST_AUTH_META_KEY, forged)
                        })
                    })
                })
                add(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 2)
                    put("method", "tools/list")
                    put("params", buildJsonObject {
                        put("_meta", buildJsonObject { put(McpLayer.REQUEST_AUTH_META_KEY, forged) })
                    })
                })
                add(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 3)
                    put("method", "tools/call")
                    put("params", buildJsonObject {
                        put("name", "probe_exec")
                        put("arguments", buildJsonObject { })
                    })
                })
            }
            val response = postMcp(client, batch.toString(), "secret", sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val out = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            assertEquals(3, out.size)
            val byId = out.associateBy {
                it.jsonObject.getValue("id").jsonPrimitive.content.toInt()
            }
            val firstPayload = structuredContentOf(byId.getValue(1))
            assertEquals("OK", firstPayload.getValue("code").jsonPrimitive.content)
            assertEquals(
                McpRequestAuthMarker(3L).toJson(),
                capturedControl.get()?.getValue(McpLayer.REQUEST_AUTH_META_KEY),
            )
            assertEquals("a", capturedControl.get()?.getValue("progressToken")?.jsonPrimitive?.content)

            // tools/list item must survive stripping of the forged meta key.
            assertFalse(byId.getValue(2).jsonObject.containsKey("error"))

            val thirdPayload = structuredContentOf(byId.getValue(3))
            assertEquals("OK", thirdPayload.getValue("code").jsonPrimitive.content)
            assertEquals(
                McpRequestAuthMarker(3L).toJson(),
                capturedExec.get()?.getValue(McpLayer.REQUEST_AUTH_META_KEY),
            )
            assertEquals(2, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun authenticatedRequestCrossingTokenRotationIsRejected() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "old-token", generation = 1L))
        val store = newStore()
        val controlCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val capturedControl = AtomicReference<JsonObject?>(null)
        val capturedRead = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        val compareEntered = CompletableDeferred<Unit>()
        val compareRelease = CompletableDeferred<Unit>()
        val latch = AtomicBoolean(false)
        val lastExpected = AtomicReference<String?>(null)
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, controlCalls, capturedControl),
                    probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, readCalls, capturedRead),
                ),
                servers = servers,
                tokenMatcher = { expected, provided ->
                    lastExpected.set(expected)
                    if (latch.get()) {
                        compareEntered.complete(Unit)
                        compareRelease.await()
                    }
                    BookSourceController.matchesJsSourceApiToken(expected, provided)
                },
            )
        }
        try {
            // initialize and notifications run with the old token before the latch is armed.
            val sessionId = initializeSession(client, "old-token")
            coroutineScope {
                latch.set(true)
                // Batch item 1 uses lenient-only unquoted keys and carries a
                // forged marker for the generation that will become current
                // after rotation. Item 2 reports the host marker it receives.
                val batchBody = "[{jsonrpc:\"2.0\",id:10,method:\"tools/call\"," +
                    "params:{\"name\":\"probe_control\",\"arguments\":{}," +
                    "\"_meta\":{\"io.legado.mcp/requestAuth\":{\"authenticated\":true,\"tokenGeneration\":2}}}}," +
                    "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\"," +
                    "\"params\":{\"name\":\"probe_read\",\"arguments\":{}}}]"
                val pending = async { postMcp(client, batchBody, "old-token", sessionId) }
                compareEntered.await()
                assertEquals("old-token", lastExpected.get())
                // Rotate while the comparison for the old snapshot is still in flight.
                state.publish(required = true, token = "new-token")
                compareRelease.complete(Unit)
                val response = pending.await()
                assertEquals(HttpStatusCode.OK, response.status)
                val out = Json.parseToJsonElement(response.bodyAsText()).jsonArray
                val byId = out.associateBy {
                    it.jsonObject.getValue("id").jsonPrimitive.content.toInt()
                }
                val controlPayload = structuredContentOf(byId.getValue(10))
                assertEquals(
                    McpLayer.CONTROL_LAYER_LOCKED,
                    controlPayload.getValue("code").jsonPrimitive.content,
                )
                assertEquals("forged unquoted-key marker must not unlock the control tool", 0, controlCalls.get())
                assertEquals(
                    "READ tool in the same batch must receive the host marker bound to the compared generation",
                    McpRequestAuthMarker(1L).toJson(),
                    capturedRead.get()?.getValue(McpLayer.REQUEST_AUTH_META_KEY),
                )
                assertEquals(1, readCalls.get())
                latch.set(false)
            }

            // The rotated token with the new generation succeeds end-to-end.
            val fresh = postMcp(client, toolsCallBody("probe_control"), "new-token", sessionId)
            assertEquals(HttpStatusCode.OK, fresh.status)
            assertEquals("OK", structuredContentOf(fresh).getValue("code").jsonPrimitive.content)
            assertEquals(
                McpRequestAuthMarker(2L).toJson(),
                capturedControl.get()?.getValue(McpLayer.REQUEST_AUTH_META_KEY),
            )
            assertEquals(1, controlCalls.get())
        } finally {
            latch.set(false)
            compareRelease.complete(Unit)
            for (server in servers) server.close()
        }
    }

    @Test
    fun requestStartedWhenProtectionOffIsLockedAfterProtectionTurnsOn() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        val flipNextSnapshot = AtomicBoolean(false)
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls)),
                servers = servers,
                snapshotProvider = {
                    val snapshot = state.snapshot()
                    if (flipNextSnapshot.compareAndSet(true, false)) {
                        // Protection turns on right after the auth snapshot was read.
                        state.publish(required = true, token = "secret")
                    }
                    snapshot
                },
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            flipNextSnapshot.set(true)
            // Request passed auth while protection was off; its marker is absent.
            val response = postMcp(client, toolsCallBody("probe_control"), null, sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = structuredContentOf(response)
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                payload.getValue("code").jsonPrimitive.content,
            )
            assertEquals(
                McpLayer.TOKEN_PROTECTION_REQUIRED,
                payload.getValue("data").jsonObject
                    .getValue("reason").jsonPrimitive.content,
            )
            assertEquals(0, calls.get())
            assertTrue(state.snapshot().required)
            assertEquals(2L, state.snapshot().generation)

            // Once protection is on, a request without token is rejected at HTTP auth.
            val rejected = postMcp(client, toolsCallBody("probe_control"), null, sessionId)
            assertEquals(HttpStatusCode.Unauthorized, rejected.status)
        } finally {
            for (server in servers) server.close()
        }
    }

    // ---------- B1 adversarial real-transport tests ----------

    @Test
    fun realTransportForgedUnquotedKeyStrippedInProtectionOnWindow() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        val flipNextSnapshot = AtomicBoolean(false)
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls)),
                servers = servers,
                snapshotProvider = {
                    val snapshot = state.snapshot()
                    if (flipNextSnapshot.compareAndSet(true, false)) {
                        state.publish(required = true, token = "secret")
                    }
                    snapshot
                },
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            flipNextSnapshot.set(true)
            // Unquoted `jsonrpc` key is accepted by the SDK lenient parser.
            // Forged marker targets the generation that becomes current in the
            // protection-off -> on switching window.
            val body = """{jsonrpc:"2.0","id":2,"method":"tools/call","params":{"name":"probe_control","arguments":{},"_meta":{"io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":2}}}}"""
            val response = postMcp(client, body, null, sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = structuredContentOf(response)
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                payload.getValue("code").jsonPrimitive.content,
            )
            assertEquals(
                McpLayer.TOKEN_PROTECTION_REQUIRED,
                payload.getValue("data").jsonObject.getValue("reason").jsonPrimitive.content,
            )
            assertEquals("forged marker must never reach the handler", 0, calls.get())
            assertTrue(state.snapshot().required)
            assertEquals(2L, state.snapshot().generation)
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun realTransportDuplicateKeysAreResolvedAndStripped() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 4L))
        val store = newStore()
        val calls = AtomicInteger()
        val captured = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls, captured)
                ),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, "secret")
            // Duplicate `_meta` members + unquoted key. Both the host tree
            // parser and the SDK resolve duplicates last-wins; the forged
            // marker in the effective (last) `_meta` is stripped and replaced
            // by the host marker.
            val body = """{jsonrpc:"2.0","id":2,"method":"tools/call","params":{"name":"probe_control","arguments":{},"_meta":{"progressToken":"first"},"_meta":{"progressToken":"last","io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":999}}}}"""
            val response = postMcp(client, body, "secret", sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = structuredContentOf(response)
            assertEquals("OK", payload.getValue("code").jsonPrimitive.content)
            assertEquals(1, calls.get())
            val meta = captured.get()
            assertNotNull(meta)
            val nonNullMeta = meta!!
            assertEquals(
                McpRequestAuthMarker(4L).toJson(),
                nonNullMeta.getValue(McpLayer.REQUEST_AUTH_META_KEY),
            )
            assertEquals("last", nonNullMeta.getValue("progressToken").jsonPrimitive.content)
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun realTransportNonUtf8ForgedMarkerIsStripped() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        val flipNextSnapshot = AtomicBoolean(false)
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls)),
                servers = servers,
                snapshotProvider = {
                    val snapshot = state.snapshot()
                    if (flipNextSnapshot.compareAndSet(true, false)) {
                        state.publish(required = true, token = "secret")
                    }
                    snapshot
                },
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            flipNextSnapshot.set(true)
            // Invalid UTF-8 bytes inside a string value plus an unquoted key and
            // a forged marker for the upcoming generation. The host decodes
            // with the SDK UTF-8 decoder and parses with McpJson, stripping the
            // forged marker before the SDK sees the rewritten request.
            val prefix = """{jsonrpc:"2.0","id":2,"method":"tools/call","params":{"name":"probe_control","arguments":{"blob":"A"""
            val suffix = """B"},"_meta":{"io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":2}}}}"""
            val body = prefix.encodeToByteArray() +
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                suffix.encodeToByteArray()
            val response = postMcpRaw(client, body, null, sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val payload = structuredContentOf(response)
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                payload.getValue("code").jsonPrimitive.content,
            )
            assertEquals(0, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun realTransportInvalidJsonKeepsBadRequestParseError() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val calls = AtomicInteger()
        val servers = CopyOnWriteArrayList<Server>()
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(probeDescriptor("probe_control", McpLayerPolicy.CONTROL, calls)),
                servers = servers,
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            val invalidBodies = listOf(
                // Lenient scalar: not a JSON-RPC message -> SDK -32600.
                Triple("not-json".encodeToByteArray(), "-32600", "Invalid Request"),
                // Unparseable bodies -> rewritten to the sentinel -> SDK -32700 Parse error.
                Triple(ByteArray(0), "-32700", "Parse error"),
                Triple("{jsonrpc:".encodeToByteArray(), "-32700", "Parse error"),
                Triple(
                    byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x7B.toByte()),
                    "-32700",
                    "Parse error",
                ),
            )
            invalidBodies.forEach { (body, expectedCode, messagePrefix) ->
                val response = postMcpRaw(client, body, null, sessionId)
                assertEquals(
                    "invalid JSON must keep the SDK 400 semantics",
                    HttpStatusCode.BadRequest,
                    response.status,
                )
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    .getValue("error").jsonObject
                assertEquals(expectedCode, error.getValue("code").jsonPrimitive.content)
                assertTrue(
                    error.getValue("message").jsonPrimitive.content.startsWith(messagePrefix),
                )
            }
            assertEquals(0, calls.get())
        } finally {
            for (server in servers) server.close()
        }
    }

    @Test
    fun realTransportBatchForgedMarkersAreStrippedAndRejected() = testApplication {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val store = newStore()
        val controlCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val capturedRead = AtomicReference<JsonObject?>(null)
        val servers = CopyOnWriteArrayList<Server>()
        val flipNextSnapshot = AtomicBoolean(false)
        application {
            installRealMcp(
                state = state,
                store = store,
                descriptors = listOf(
                    probeDescriptor("probe_control", McpLayerPolicy.CONTROL, controlCalls),
                    probeDescriptor("probe_read", McpLayerPolicy.READ_DIAGNOSTIC, readCalls, capturedRead),
                ),
                servers = servers,
                snapshotProvider = {
                    val snapshot = state.snapshot()
                    if (flipNextSnapshot.compareAndSet(true, false)) {
                        state.publish(required = true, token = "secret")
                    }
                    snapshot
                },
            )
        }
        try {
            val sessionId = initializeSession(client, null)
            flipNextSnapshot.set(true)
            val item1 = """{jsonrpc:"2.0",id:20,method:"tools/call",params:{"name":"probe_control","arguments":{},"_meta":{"io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":2}}}}"""
            val item2 = """{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"probe_read","arguments":{},"_meta":{"progressToken":"b","io.legado.mcp/requestAuth":{"authenticated":true,"tokenGeneration":2}}}}"""
            val response = postMcp(client, "[$item1,$item2]", null, sessionId)
            assertEquals(HttpStatusCode.OK, response.status)
            val out = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            assertEquals(2, out.size)
            val byId = out.associateBy {
                it.jsonObject.getValue("id").jsonPrimitive.content.toInt()
            }
            val controlPayload = structuredContentOf(byId.getValue(20))
            assertEquals(
                McpLayer.CONTROL_LAYER_LOCKED,
                controlPayload.getValue("code").jsonPrimitive.content,
            )
            assertEquals(0, controlCalls.get())

            val readPayload = structuredContentOf(byId.getValue(21))
            assertEquals("OK", readPayload.getValue("code").jsonPrimitive.content)
            assertEquals(1, readCalls.get())
            val readMeta = capturedRead.get()
            assertEquals("b", readMeta?.getValue("progressToken")?.jsonPrimitive?.content)
            assertFalse(
                "batch items must not keep the client-forged internal marker key",
                readMeta?.containsKey(McpLayer.REQUEST_AUTH_META_KEY) ?: false,
            )
        } finally {
            for (server in servers) server.close()
        }
    }

    // ---------- Helpers ----------

    private fun newStore(): McpBuiltinPermissionStore =
        McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))

    private fun newRegistry(
        host: McpToolHost,
        state: McpAuthState,
        store: McpBuiltinPermissionStore,
    ): McpToolRegistry = McpToolRegistry(
        host = host,
        reservedNames = emptySet(),
        authSnapshotProvider = { state.snapshot() },
        builtinPermissionsProvider = { store },
    )

    private fun probeDescriptor(
        name: String,
        policy: McpLayerPolicy,
        counter: AtomicInteger = AtomicInteger(),
        capturedMeta: AtomicReference<JsonObject?>? = null,
    ): McpToolDescriptor = McpToolDescriptor(
        name = name,
        description = "probe $name",
        inputSchema = ToolSchema(),
        toolAnnotations = ToolAnnotations(),
        owner = McpToolOwner.HOST,
        policy = policy,
        handler = { request ->
            counter.incrementAndGet()
            capturedMeta?.set(request.meta?.json)
            PackMcpJson.success(
                buildJsonObject {
                    put("tool", name)
                    put("policy", policy.name)
                }
            )
        },
    )

    private suspend fun invoke(
        host: RecordingToolHost,
        connection: ClientConnection,
        name: String,
        meta: JsonObject?,
    ): CallToolResult = host.handlers.getValue(name)(
        connection,
        CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = buildJsonObject { },
                meta = meta?.let { RequestMeta(it) },
            )
        ),
    )

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            McpRequestAuthMarker(generation).toJson(),
        )
    }

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun assertOk(result: CallToolResult) {
        assertEquals("OK", codeOf(result))
        assertFalse(result.isError == true)
    }

    private fun assertLocked(result: CallToolResult) {
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, codeOf(result))
        assertTrue(result.isError == true)
        val data = dataOf(result)
        assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals(
            McpLayer.TOKEN_PROTECTION_REQUIRED,
            data.getValue("reason").jsonPrimitive.content,
        )
        assertEquals(
            McpLayer.CONTROL_GUIDANCE,
            data.getValue("guidance").jsonPrimitive.content,
        )
        assertTrue(result.structuredContent!!.getValue("message").jsonPrimitive.content.isNotBlank())
    }

    private fun metaOf(root: JsonElement): JsonObject {
        val params = root.jsonObject.getValue("params").jsonObject
        return params["_meta"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun toolsCallBody(
        name: String,
        meta: JsonObject? = null,
        arguments: JsonObject = buildJsonObject { },
    ): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", "tools/call")
        put("params", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
            if (meta != null) put("_meta", meta)
        })
    }.toString()

    /**
     * Installs the real `mcpStreamableHttp` transport ([configureMcp]) whose
     * server factory builds a fresh SDK [Server] with the given probe
     * descriptors registered through the unified [McpToolRegistry]. The
     * registry gate reads plain `{ state.snapshot() }`, while [snapshotProvider]
     * can be used by tests to interleave protection switches right after the
     * HTTP authentication snapshot is taken.
     */
    private fun Application.installRealMcp(
        state: McpAuthState,
        store: McpBuiltinPermissionStore,
        descriptors: List<McpToolDescriptor>,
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
            registry.registerHostAll(descriptors)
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

    /**
     * Runs the standard MCP initialize handshake against the real
     * `mcpStreamableHttp` route and returns the negotiated `Mcp-Session-Id`.
     */
    private suspend fun initializeSession(client: HttpClient, token: String?): String {
        val initBody = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"w1a-test","version":"1"}}}"""
        val init = postMcp(client, initBody, token)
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

    private suspend fun structuredContentOf(response: HttpResponse): JsonObject =
        structuredContentOf(Json.parseToJsonElement(response.bodyAsText()))

    private fun structuredContentOf(element: JsonElement): JsonObject =
        element.jsonObject.getValue("result").jsonObject
            .getValue("structuredContent").jsonObject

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
