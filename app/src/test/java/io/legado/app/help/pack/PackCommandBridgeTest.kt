package io.legado.app.help.pack

import io.legado.app.web.mcp.McpLayerPolicy
import io.legado.app.web.mcp.McpToolOwner
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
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
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PackCommandBridgeTest {

    private val validInfo: PackInfo = PackFixtures.info()

    @Test
    fun descriptorDeclaresPackCallWithExecutionPolicyAndAnnotations() {
        val descriptor = PackCommandBridge(
            managerProvider = { FakePackManager(listOf(validInfo)) },
            prepareAuthorization = { },
        ).descriptor()
        assertEquals("pack_call", descriptor.name)
        assertEquals(McpToolOwner.HOST, descriptor.owner)
        assertEquals(McpLayerPolicy.EXECUTION, descriptor.policy)
        assertNull(descriptor.packRef)
        assertTrue(descriptor.description.isNotBlank())
        val annotations = descriptor.toolAnnotations
        assertNotNull(annotations)
        assertEquals(false, annotations!!.readOnlyHint)
        assertEquals(true, annotations.openWorldHint)
        assertEquals(listOf("id", "command"), descriptor.inputSchema.required)
        assertEquals(
            setOf("id", "command", "argJson", "timeoutMs"),
            descriptor.inputSchema.properties!!.keys,
        )
    }

    @Test
    fun strictValidationRejectsUnknownForbiddenAndIllTypedArguments() = runBlocking {
        val manager = RecordingRuntimeManager()
        var prepared = 0
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { prepared++ },
        )

        val invalidArgs = mutableListOf<JsonObject>()
        invalidArgs += JsonObject(emptyMap())
        invalidArgs += rawArgs("id" to JsonPrimitive("demo.pack"))
        invalidArgs += rawArgs("command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive(12), "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonNull, "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive(""), "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive(" "), "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive("Bad Id"), "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive("a".repeat(65)), "command" to JsonPrimitive("add"))
        invalidArgs += rawArgs("id" to JsonPrimitive("demo.pack"), "command" to JsonPrimitive(12))
        invalidArgs += rawArgs("id" to JsonPrimitive("demo.pack"), "command" to JsonPrimitive(""))
        invalidArgs += rawArgs("id" to JsonPrimitive("demo.pack"), "command" to JsonPrimitive("Bad Command"))
        invalidArgs += rawArgs("id" to JsonPrimitive("demo.pack"), "command" to JsonPrimitive("add_"))
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "argJson" to JsonPrimitive(1),
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "argJson" to JsonPrimitive(true),
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "argJson" to JsonNull,
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "timeoutMs" to JsonPrimitive("1000"),
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "timeoutMs" to JsonPrimitive(1.5),
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "timeoutMs" to JsonPrimitive(true),
        )
        invalidArgs += rawArgs(
            "id" to JsonPrimitive("demo.pack"),
            "command" to JsonPrimitive("add"),
            "timeoutMs" to JsonNull,
        )
        invalidArgs += args(timeoutMs = 0L)
        invalidArgs += args(timeoutMs = -5L)
        val forbidden = listOf(
            "sourceKey",
            "url",
            "proxy",
            "network",
            "caller",
            "component",
            "path",
            "isWrite",
            "readOnly",
            "extra",
        )
        forbidden.forEach { key ->
            invalidArgs += buildJsonObject {
                put("id", "demo.pack")
                put("command", "add")
                put(key, JsonPrimitive("x"))
            }
        }

        invalidArgs.forEachIndexed { index, arguments ->
            val result = bridge.invokeCommand(arguments, "session-1")
            assertEquals("case $index: ${arguments}", "INVALID_REQUEST", codeOf(result))
            assertTrue(result.isError == true)
            val payload = result.structuredContent!!
            assertEquals(setOf("code", "data", "message", "isError"), payload.keys)
            assertTrue(payload.getValue("message").jsonPrimitive.content.isNotBlank())
            val data = dataOf(result)
            assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
            assertEquals("INVALID_REQUEST", data.getValue("reason").jsonPrimitive.content)
            assertTrue(data.getValue("guidance") is JsonNull)
        }
        assertTrue("bridge validation must fail before touching the manager", manager.runtimeCalls.isEmpty())
        assertTrue(manager.legacyInvocationCalls.isEmpty())
        assertEquals(0, prepared)
    }

    @Test
    fun argJsonValidationAcceptsBlankPrimitivesAndArraysAndRejectsBareIdentifiers() = runBlocking {
        val manager = RecordingRuntimeManager()
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        val valid: List<Pair<String?, String>> = listOf(
            null to "",
            "" to "",
            "   " to "",
            "123" to "123",
            "-0.5e2" to "-0.5e2",
            "true" to "true",
            "false" to "false",
            "null" to "null",
            "\"text\"" to "\"text\"",
            "[1,{\"a\":\"b\"}]" to "[1,{\"a\":\"b\"}]",
            "{\"x\":1}" to "{\"x\":1}",
        )
        valid.forEachIndexed { index, (raw, expected) ->
            val before = manager.runtimeCalls.size
            val arguments = if (raw == null) {
                args()
            } else {
                args(argJson = raw)
            }
            val result = bridge.invokeCommand(arguments, "session-1")
            assertEquals("valid case $index", "OK", codeOf(result))
            assertEquals(before + 1, manager.runtimeCalls.size)
            assertEquals(expected, manager.runtimeCalls.last().invocation.argJson)
        }

        val invalid = listOf(
            "{bad",
            "{",
            "not-json",
            "{\"a\":foo}",
            "[bare]",
            "NaN",
            "\"unterminated",
            "{'a':1}",
        )
        invalid.forEachIndexed { index, raw ->
            val before = manager.runtimeCalls.size
            val result = bridge.invokeCommand(args(argJson = raw), "session-1")
            assertEquals("invalid case $index: $raw", "INVALID_REQUEST", codeOf(result))
            assertEquals("invalid argJson must not reach the manager", before, manager.runtimeCalls.size)
            assertEquals("INVALID_REQUEST", dataOf(result).getValue("reason").jsonPrimitive.content)
        }
    }

    @Test
    fun argJsonEnforcesCharacterUtf8ByteAndDepthBounds() = runBlocking {
        val manager = RecordingRuntimeManager()
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )

        val maxChars = "\"" + "a".repeat(1_048_574) + "\""
        assertEquals(1_048_576, maxChars.length)
        assertEquals("boundary char/byte limit is accepted", "OK", codeOf(
            bridge.invokeCommand(args(argJson = maxChars), "session-1")
        ))

        val overChars = "\"" + "a".repeat(1_048_575) + "\""
        assertEquals(1_048_577, overChars.length)
        assertEquals("INVALID_REQUEST", codeOf(
            bridge.invokeCommand(args(argJson = overChars), "session-1")
        ))

        val overBytes = "\"" + "汉".repeat(350_000) + "\""
        assertTrue(overBytes.length < 1_048_576)
        assertTrue(overBytes.toByteArray(Charsets.UTF_8).size > 1_048_576)
        assertEquals("INVALID_REQUEST", codeOf(
            bridge.invokeCommand(args(argJson = overBytes), "session-1")
        ))

        val depth64 = "[".repeat(64) + "0" + "]".repeat(64)
        assertEquals("depth 64 is accepted", "OK", codeOf(
            bridge.invokeCommand(args(argJson = depth64), "session-1")
        ))
        val depth65 = "[".repeat(65) + "0" + "]".repeat(65)
        assertEquals("INVALID_REQUEST", codeOf(
            bridge.invokeCommand(args(argJson = depth65), "session-1")
        ))

        val bracketsInString = "{\"s\":\"" + "[".repeat(100) + "\"}"
        assertEquals("brackets inside strings do not count as depth", "OK", codeOf(
            bridge.invokeCommand(args(argJson = bracketsInString), "session-1")
        ))

        assertEquals(3, manager.runtimeCalls.size)
    }

    @Test
    fun timeoutDefaultsToTenSecondsAndCapsAtThirtySecondsAndRejectsNonPositive() = runBlocking {
        val manager = RecordingRuntimeManager()
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        assertEquals("OK", codeOf(bridge.invokeCommand(args(), "session-1")))
        assertEquals(10_000L, manager.runtimeCalls.last().invocation.timeoutMs)

        assertEquals("OK", codeOf(bridge.invokeCommand(args(timeoutMs = 1_500L), "session-1")))
        assertEquals(1_500L, manager.runtimeCalls.last().invocation.timeoutMs)

        assertEquals("OK", codeOf(bridge.invokeCommand(args(timeoutMs = 30_000L), "session-1")))
        assertEquals(30_000L, manager.runtimeCalls.last().invocation.timeoutMs)

        assertEquals("OK", codeOf(bridge.invokeCommand(args(timeoutMs = 60_000L), "session-1")))
        assertEquals(30_000L, manager.runtimeCalls.last().invocation.timeoutMs)

        assertEquals("OK", codeOf(bridge.invokeCommand(args(timeoutMs = Int.MAX_VALUE.toLong()), "session-1")))
        assertEquals(30_000L, manager.runtimeCalls.last().invocation.timeoutMs)

        val before = manager.runtimeCalls.size
        listOf(0L, -1L).forEach { value ->
            val result = bridge.invokeCommand(args(timeoutMs = value), "session-1")
            assertEquals("INVALID_REQUEST", codeOf(result))
        }
        assertEquals(before, manager.runtimeCalls.size)
    }

    @Test
    fun preAdmissionFailuresUseSchemaFailureWithoutFakeRequestId() = runBlocking {
        val missingPackManager = RecordingRuntimeManager(emptyList())
        val bridge = PackCommandBridge(
            managerProvider = { missingPackManager },
            prepareAuthorization = { },
        )
        val missing = bridge.invokeCommand(args(), "session-1")
        assertEquals("PACK_NOT_FOUND", codeOf(missing))
        assertTrue(missing.isError == true)
        val payload = missing.structuredContent!!
        assertEquals(setOf("code", "data", "message", "isError"), payload.keys)
        assertFalse(payload.containsKey("requestId"))
        assertFalse(payload.containsKey("elapsedMs"))
        val data = dataOf(missing)
        assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals("PACK_NOT_FOUND", data.getValue("reason").jsonPrimitive.content)
        assertTrue(data.getValue("guidance") is JsonNull)
        assertTrue(payload.getValue("message").jsonPrimitive.content.isNotBlank())
        assertTrue(missingPackManager.runtimeCalls.isEmpty())
        assertTrue(missingPackManager.legacyInvocationCalls.isEmpty())

        val invalidManager = RecordingRuntimeManager()
        val invalidBridge = PackCommandBridge(
            managerProvider = { invalidManager },
            prepareAuthorization = { },
        )
        val invalid = invalidBridge.invokeCommand(rawArgs("id" to JsonPrimitive("Bad Id")), "session-1")
        assertEquals("INVALID_REQUEST", codeOf(invalid))
        assertFalse(invalid.structuredContent!!.containsKey("requestId"))
    }

    @Test
    fun bridgeBuildsMcpCommandInvocationWithCurrentRefSnapshotAndDirectRuntime() = runBlocking {
        val manager = RecordingRuntimeManager()
        var prepared = 0
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { prepared++ },
        )
        val result = bridge.invokeCommand(
            args(argJson = "{\"x\":1}", timeoutMs = 1_500L),
            "session-xyz",
        )
        assertEquals("OK", codeOf(result))
        assertFalse(result.isError == true)
        val payload = result.structuredContent!!
        assertEquals("req-42", payload.getValue("requestId").jsonPrimitive.content)
        assertEquals(7L, payload.getValue("elapsedMs").jsonPrimitive.long)
        assertTrue(payload.getValue("message") is JsonNull)
        val data = payload.getValue("data").jsonObject
        assertEquals(true, data.getValue("actual").jsonPrimitive.boolean)
        assertFalse("data must be the pack JSON, not a nested result", data.containsKey("result"))
        assertEquals(1, prepared)

        val call = manager.runtimeCalls.single()
        assertSame("MCP command side-load must be fixed Direct", PackRuntimeNetwork.Direct, call.network)
        val invocation = call.invocation
        assertEquals(validInfo.ref, invocation.expectedRef)
        assertEquals(PackEntryPoint.McpCommand("add"), invocation.entry)
        assertEquals("{\"x\":1}", invocation.argJson)
        assertEquals(PackCaller.Mcp("session-xyz"), invocation.caller)
        assertEquals(1_500L, invocation.timeoutMs)
        assertTrue(manager.legacyInvocationCalls.isEmpty())
        assertTrue(manager.legacyIdCalls.isEmpty())

        // A test double without PackRuntimeInvoker may only use the
        // entry-aware invoke overload, still with expectedRef (never the
        // convenience overload without expectedRef).
        val fake = FakePackManager(listOf(validInfo))
        val fallback = PackCommandBridge(
            managerProvider = { fake },
            prepareAuthorization = { },
        )
        val fallbackResult = fallback.invokeCommand(
            args(argJson = "{\"y\":2}"),
            "session-fallback",
        )
        assertEquals("OK", codeOf(fallbackResult))
        val observed = fake.lastInvocation
        assertNotNull(observed)
        assertEquals(validInfo.ref, observed!!.expectedRef)
        assertEquals(PackEntryPoint.McpCommand("add"), observed.entry)
        assertEquals(PackCaller.Mcp("session-fallback"), observed.caller)
        assertEquals("{\"y\":2}", observed.argJson)
    }

    @Test
    fun managerPackFailuresKeepPackResultProjectionWithRequestId() = runBlocking {
        val manager = RecordingRuntimeManager()
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        val codes = listOf(
            PackErrorCode.COMMAND_NOT_FOUND,
            PackErrorCode.PERMISSION_DENIED,
            PackErrorCode.INVALID_REQUEST,
            PackErrorCode.PACK_DISABLED,
            PackErrorCode.NEEDS_RESTART,
            PackErrorCode.TIMEOUT,
            PackErrorCode.COMPONENT_MISSING,
        )
        codes.forEach { code ->
            manager.resultFactory = {
                PackResult.failure("manager-req-9", PackDiagnostic(code, "failure ${code.wire}"), 3L)
            }
            val result = bridge.invokeCommand(args(), "session-1")
            val payload = result.structuredContent!!
            assertTrue(result.isError == true)
            assertEquals(code.wire, payload.getValue("code").jsonPrimitive.content)
            assertEquals(JsonNull, payload.getValue("data"))
            assertEquals("failure ${code.wire}", payload.getValue("message").jsonPrimitive.content)
            assertTrue(payload.getValue("isError").jsonPrimitive.boolean)
            assertEquals("manager-req-9", payload.getValue("requestId").jsonPrimitive.content)
            assertEquals(3L, payload.getValue("elapsedMs").jsonPrimitive.long)
            assertEquals(
                setOf("code", "data", "message", "isError", "requestId", "elapsedMs"),
                payload.keys,
            )
        }

        manager.resultFactory = {
            throw PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "io broke"))
        }
        val thrown = bridge.invokeCommand(args(), "session-1")
        assertEquals("IO_FAILED", codeOf(thrown))
        assertEquals(setOf("code", "data", "message", "isError"), thrown.structuredContent!!.keys)
        assertEquals("IO_FAILED", dataOf(thrown).getValue("reason").jsonPrimitive.content)
    }

    @Test
    fun handlerWiresCoroutineCancellationToInvocationSignal() = runBlocking {
        val manager = SuspendingRuntimeManager(validInfo)
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        val handler = bridge.descriptor().handler
        val server = newServer()
        val connection = newConnection(server)
        try {
            val child = launch(Dispatchers.Default) {
                handler.invoke(
                    connection,
                    CallToolRequest(
                        CallToolRequestParams(
                            name = "pack_call",
                            arguments = args(),
                            meta = null,
                        ),
                    ),
                )
            }
            assertTrue("handler must enter the manager", manager.entered.await(3, TimeUnit.SECONDS))
            child.cancel()
            child.join()
            val signal = manager.capturedCancellation
            assertNotNull(signal)
            assertTrue("coroutine cancellation must cancel the invocation signal", signal!!.isCancelled)
            assertEquals("MCP request cancelled", signal.reason)
        } finally {
            server.close()
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun args(
        argJson: String? = null,
        timeoutMs: Long? = null,
    ): JsonObject = buildJsonObject {
        put("id", "demo.pack")
        put("command", "add")
        if (argJson != null) put("argJson", argJson)
        if (timeoutMs != null) put("timeoutMs", timeoutMs)
    }

    private fun rawArgs(vararg pairs: Pair<String, JsonElement>): JsonObject =
        buildJsonObject {
            pairs.forEach { (key, value) -> put(key, value) }
        }

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private class RecordingRuntimeManager(
        initial: List<PackInfo> = listOf(PackFixtures.info()),
    ) : PackManager by FakePackManager(initial), PackRuntimeInvoker {

        val runtimeCalls = CopyOnWriteArrayList<PackRuntimeInvocation>()
        val legacyInvocationCalls = CopyOnWriteArrayList<PackInvocation>()
        val legacyIdCalls = CopyOnWriteArrayList<String>()

        var resultFactory: (PackInvocation) -> PackResult = {
            PackResult.ok("req-42", "{\"actual\":true}", 7L)
        }

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return resultFactory(call.invocation)
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return resultFactory(call.invocation)
        }

        override suspend fun invoke(invocation: PackInvocation): PackResult {
            legacyInvocationCalls += invocation
            return resultFactory(invocation)
        }

        override fun invokeBlocking(invocation: PackInvocation): PackResult {
            legacyInvocationCalls += invocation
            return resultFactory(invocation)
        }

        override suspend fun invoke(
            id: PackId,
            command: String,
            argJson: String,
            caller: PackCaller,
            timeoutMs: Long?,
            cancellation: CancellationSignal,
        ): PackResult {
            legacyIdCalls += "suspend:$command"
            return PackResult.failure(
                "unexpected",
                PackDiagnostic(PackErrorCode.INTERNAL, "convenience overload without expectedRef used"),
                0L,
            )
        }

        override fun invokeBlocking(
            id: PackId,
            command: String,
            argJson: String,
            caller: PackCaller,
            timeoutMs: Long?,
            cancellation: CancellationSignal,
        ): PackResult {
            legacyIdCalls += "blocking:$command"
            return PackResult.failure(
                "unexpected",
                PackDiagnostic(PackErrorCode.INTERNAL, "convenience overload without expectedRef used"),
                0L,
            )
        }
    }

    private class SuspendingRuntimeManager(
        info: PackInfo,
    ) : PackManager by FakePackManager(listOf(info)), PackRuntimeInvoker {

        val entered = CountDownLatch(1)

        @Volatile
        var capturedCancellation: CancellationSignal? = null

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            capturedCancellation = call.invocation.cancellation
            entered.countDown()
            awaitCancellation()
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult =
            error("blocking runtime not used by the suspend handler")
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

    private suspend fun newConnection(server: Server): ClientConnection {
        val session = server.createSession(NoopTransport())
        return server.clientConnection(session.sessionId)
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
