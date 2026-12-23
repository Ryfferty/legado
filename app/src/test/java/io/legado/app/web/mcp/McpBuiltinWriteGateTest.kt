package io.legado.app.web.mcp

import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackErrorCode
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class McpBuiltinWriteGateTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun store(): McpBuiltinPermissionStore =
        McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))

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

    private suspend fun call(
        server: Server,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
    ): CallToolResult = server.tools.getValue(name).handler(
        connection,
        CallToolRequest(CallToolRequestParams(name = name, arguments = arguments)),
    )

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun enableAll(store: McpBuiltinPermissionStore) {
        McpBuiltinPermissionStore.BUILTIN_TOOLS.forEach { tool ->
            assertTrue("enable $tool", store.setEnabled(tool, true))
        }
    }

    @Test
    fun disabledByDefaultBlocksAllFourWriteToolsBeforeHandler() = runBlocking {
        val server = newServer()
        var saves = 0
        McpToolServer.registerTools(
            server,
            saveDeclarativeSource = { source ->
                saves++
                source
            },
            builtinPermissions = store(),
        )
        val connection = newConnection(server)
        try {
            val cases = listOf(
                "save_source" to buildJsonObject {
                    put("source", """{"bookSourceName":"n","bookSourceUrl":"https://example.test"}""")
                    put("format", "json")
                },
                "delete_sources" to buildJsonObject { },
                "set_cookie" to buildJsonObject { },
                "clear_cookies" to buildJsonObject { },
            )
            cases.forEach { (name, args) ->
                val result = call(server, connection, name, args)
                assertEquals(name, McpLayer.TOOL_DISABLED, codeOf(result))
                assertTrue(name, result.isError == true)
                val data = dataOf(result)
                assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
                assertEquals(
                    McpLayer.BUILTIN_TOOL_DISABLED,
                    data.getValue("reason").jsonPrimitive.content,
                )
                assertTrue(data.getValue("guidance").jsonPrimitive.content.isNotBlank())
                assertEquals(0, saves)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun enabledSaveSourceWritesThroughSeamAndRevokeAndRestartBlockAgain() = runBlocking {
        val file = File(temp.newFolder(), "builtin.json")
        val store = McpBuiltinPermissionStore(file)
        enableAll(store)
        val server = newServer()
        var saves = 0
        McpToolServer.registerTools(
            server,
            saveDeclarativeSource = { source ->
                saves++
                source
            },
            builtinPermissions = store,
        )
        val connection = newConnection(server)
        val args = buildJsonObject {
            put("source", """{"bookSourceName":"n","bookSourceUrl":"https://example.test"}""")
            put("format", "json")
        }
        try {
            val ok = call(server, connection, "save_source", args)
            assertEquals("OK", codeOf(ok))
            assertEquals(1, saves)

            assertTrue(store.setEnabled("save_source", false))
            val revoked = call(server, connection, "save_source", args)
            assertEquals(McpLayer.TOOL_DISABLED, codeOf(revoked))
            assertEquals(1, saves)

            // Restart: a fresh server + fresh store instance still sees revoked.
            val restartedServer = newServer()
            McpToolServer.registerTools(
                restartedServer,
                saveDeclarativeSource = { source ->
                    saves++
                    source
                },
                builtinPermissions = McpBuiltinPermissionStore(file),
            )
            val restartedConnection = newConnection(restartedServer)
            try {
                val stillRevoked = call(restartedServer, restartedConnection, "save_source", args)
                assertEquals(McpLayer.TOOL_DISABLED, codeOf(stillRevoked))
                assertEquals(1, saves)

                assertTrue(McpBuiltinPermissionStore(file).setEnabled("save_source", true))
                val reenabled = call(restartedServer, restartedConnection, "save_source", args)
                assertEquals("OK", codeOf(reenabled))
                assertEquals(2, saves)
            } finally {
                restartedServer.close()
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun enabledOtherWriteToolsPassGateIntoOriginalValidation() = runBlocking {
        val store = store()
        enableAll(store)
        val server = newServer()
        McpToolServer.registerTools(server, builtinPermissions = store)
        val connection = newConnection(server)
        try {
            val invalidCases = listOf(
                "delete_sources" to buildJsonObject { },
                "set_cookie" to buildJsonObject { put("url", "https://example.test") },
                "clear_cookies" to buildJsonObject { },
            )
            invalidCases.forEach { (name, args) ->
                val result = call(server, connection, name, args)
                assertEquals(name, PackErrorCode.INVALID_REQUEST.wire, codeOf(result))
            }
            invalidCases.forEach { (name, args) ->
                assertTrue(store.setEnabled(name, false))
                val result = call(server, connection, name, args)
                assertEquals(name, McpLayer.TOOL_DISABLED, codeOf(result))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun corruptPermissionStoreFailsClosedWithStoreUnavailableReason() = runBlocking {
        val file = File(temp.newFolder(), "builtin.json")
        file.writeText("{broken", Charsets.UTF_8)
        val server = newServer()
        McpToolServer.registerTools(
            server,
            builtinPermissions = McpBuiltinPermissionStore(file),
        )
        val connection = newConnection(server)
        try {
            val result = call(
                server,
                connection,
                "save_source",
                buildJsonObject { put("source", "x") },
            )
            assertEquals(McpLayer.TOOL_DISABLED, codeOf(result))
            val data = dataOf(result)
            assertEquals(
                McpLayer.PERMISSION_STORE_UNAVAILABLE,
                data.getValue("reason").jsonPrimitive.content,
            )
            assertTrue(data.getValue("guidance").jsonPrimitive.content.isNotBlank())
        } finally {
            server.close()
        }
    }

    @Test
    fun legacyDebugCheckEvalAndSelftestAreNotDefaultDisabled() = runBlocking {
        val server = newServer()
        McpToolServer.registerTools(server, builtinPermissions = store())
        val connection = newConnection(server)
        try {
            assertEquals(
                PackErrorCode.INVALID_REQUEST.wire,
                codeOf(call(server, connection, "debug_source", buildJsonObject { })),
            )
            assertEquals(
                PackErrorCode.INVALID_REQUEST.wire,
                codeOf(call(server, connection, "check_source", buildJsonObject { })),
            )
            assertEquals(
                PackErrorCode.INVALID_REQUEST.wire,
                codeOf(call(server, connection, "eval_js", buildJsonObject { })),
            )
            assertEquals(
                PackErrorCode.INVALID_REQUEST.wire,
                codeOf(call(server, connection, "get_cookies", buildJsonObject { })),
            )
        } finally {
            server.close()
        }

        val packServer = newServer()
        val manager = FakePackManager(listOf(PackFixtures.info()))
        manager.putReport(PackFixtures.report())
        val permissions = PackToolPermissionStore(
            Files.createTempDirectory("mcp-o7-legacy").resolve("grants.json").toFile()
        )
        McpPackTools({ manager }, permissions).register(packServer)
        val packConnection = newConnection(packServer)
        try {
            val result = call(
                packServer,
                packConnection,
                "pack_selftest",
                buildJsonObject { put("id", "demo.pack") },
            )
            assertEquals("OK", codeOf(result))
            assertFalse(result.isError == true)
        } finally {
            packServer.close()
        }
    }

    @Test
    fun uiEnabledLegacyWriteToolsStayCallableWhenTokenProtectionIsOff() = runBlocking {
        val store = store()
        enableAll(store)
        val server = newServer()
        val registry = McpToolRegistry(
            host = SdkServerToolHost(server),
            authSnapshotProvider = { McpAuthSnapshot(required = false, token = null, generation = 1L) },
            builtinPermissionsProvider = { store },
        )
        var saves = 0
        McpToolServer.registerTools(
            registry = registry,
            saveDeclarativeSource = { source ->
                saves++
                source
            },
        )
        val connection = newConnection(server)
        try {
            val ok = call(
                server,
                connection,
                "save_source",
                buildJsonObject {
                    put("source", """{"bookSourceName":"n","bookSourceUrl":"https://example.test"}""")
                    put("format", "json")
                },
            )
            assertEquals("OK", codeOf(ok))
            assertEquals(1, saves)
            assertEquals(
                PackErrorCode.INVALID_REQUEST.wire,
                codeOf(call(server, connection, "debug_source", buildJsonObject { })),
            )
        } finally {
            server.close()
        }
    }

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
