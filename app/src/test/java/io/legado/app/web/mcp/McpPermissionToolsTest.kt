package io.legado.app.web.mcp

import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackFixtures
import io.legado.pack.api.PackId
import io.legado.pack.api.PackRef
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
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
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

class McpPermissionToolsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun newStore(): McpBuiltinPermissionStore =
        McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))

    private fun tools(
        state: McpAuthState,
        store: McpBuiltinPermissionStore,
        manager: FakePackManager?,
        grants: McpPackCommandGrantAuthorizer? = null,
    ): McpPermissionTools = McpPermissionTools(
        authSnapshotProvider = { state.snapshot() },
        builtinPermissions = store,
        managerProvider = { manager },
        packCommandGrants = grants,
    )

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun errorReason(result: CallToolResult): String =
        dataOf(result).getValue("reason").jsonPrimitive.content

    @Test
    fun getMcpPermissionsReportsAuthBuiltinAndPackCommands() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 7L))
        val store = newStore()
        assertTrue(store.setEnabled("save_source", true))
        val manager = FakePackManager(listOf(PackFixtures.info(PackFixtures.manifest())))

        val result = tools(state, store, manager).permissionsResult(buildJsonObject { })
        assertEquals("OK", codeOf(result))
        assertFalse(result.isError == true)
        val data = dataOf(result)
        assertEquals(setOf(
            "schemaVersion",
            "tokenRequired",
            "tokenConfigured",
            "newControlAvailable",
            "legacyWrites",
            "packCommands",
            "guidance",
        ), data.keys)
        assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertTrue(data.getValue("tokenRequired").jsonPrimitive.boolean)
        assertTrue(data.getValue("tokenConfigured").jsonPrimitive.boolean)
        assertTrue(data.getValue("newControlAvailable").jsonPrimitive.boolean)
        assertTrue(data.getValue("guidance").jsonPrimitive.content.isNotBlank())

        val legacy = data.getValue("legacyWrites").jsonArray.associate {
            val obj = it.jsonObject
            obj.getValue("tool").jsonPrimitive.content to
                obj.getValue("enabled").jsonPrimitive.boolean
        }
        assertEquals(
            linkedMapOf(
                "save_source" to true,
                "delete_sources" to false,
                "set_cookie" to false,
                "clear_cookies" to false,
            ),
            legacy,
        )

        val commands = data.getValue("packCommands").jsonArray.associateBy {
            it.jsonObject.getValue("command").jsonPrimitive.content
        }
        assertEquals(setOf("add", "route_echo", "selftest", "source_echo"), commands.keys)
        val add = commands.getValue("add").jsonObject
        assertEquals("unknown", add.getValue("effect").jsonPrimitive.content)
        assertFalse(add.getValue("enabled").jsonPrimitive.boolean)
        assertEquals(
            listOf("demo_add"),
            add.getValue("requiredToolGrants").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            "PACK_COMMAND_GRANTS_UNAVAILABLE",
            add.getValue("reason").jsonPrimitive.content,
        )
        val pack = add.getValue("pack").jsonObject
        assertEquals("demo.pack", pack.getValue("id").jsonPrimitive.content)
        assertEquals("a".repeat(64), pack.getValue("revision").jsonPrimitive.content)
        assertTrue(pack.getValue("epoch").jsonPrimitive.isString)
        assertEquals("1", pack.getValue("epoch").jsonPrimitive.content)

        // Read-only alias still maps to effect=unknown; a write alias maps to write.
        val writeManager = FakePackManager(
            listOf(PackFixtures.info(PackFixtures.manifest(toolName = "demo_write", isWrite = true)))
        )
        val writeResult = tools(state, store, writeManager)
            .permissionsResult(buildJsonObject { })
        val writeAdd = writeResult.structuredContent!!.getValue("data").jsonObject
            .getValue("packCommands").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("command").jsonPrimitive.content == "add" }
        assertEquals("write", writeAdd.getValue("effect").jsonPrimitive.content)
        assertEquals(
            listOf("demo_write"),
            writeAdd.getValue("requiredToolGrants").jsonArray.map { it.jsonPrimitive.content },
        )

        // Protection off => newControlAvailable false, tokenConfigured still reflects token.
        val offState = McpAuthState(McpAuthSnapshot(required = false, token = null, generation = 1L))
        val offData = dataOf(tools(offState, store, manager).permissionsResult(null))
        assertFalse(offData.getValue("tokenRequired").jsonPrimitive.boolean)
        assertFalse(offData.getValue("tokenConfigured").jsonPrimitive.boolean)
        assertFalse(offData.getValue("newControlAvailable").jsonPrimitive.boolean)
    }

    @Test
    fun getMcpPermissionsIdFilterAndUnknownPack() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val manager = FakePackManager(listOf(PackFixtures.info(PackFixtures.manifest())))
        val permissionTools = tools(state, store, manager)

        val filtered = permissionTools.permissionsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals("OK", codeOf(filtered))
        assertEquals(
            4,
            dataOf(filtered).getValue("packCommands").jsonArray.size,
        )

        val missing = permissionTools.permissionsResult(buildJsonObject { put("id", "missing.pack") })
        assertEquals("PACK_NOT_FOUND", codeOf(missing))
        assertEquals("PACK_NOT_FOUND", errorReason(missing))
        assertTrue(dataOf(missing).getValue("guidance") is JsonNull)

        val badType = permissionTools.permissionsResult(buildJsonObject { put("id", 12) })
        assertEquals("INVALID_REQUEST", codeOf(badType))
        val unknownKey = permissionTools.permissionsResult(buildJsonObject { put("extra", true) })
        assertEquals("INVALID_REQUEST", codeOf(unknownKey))
        val blank = permissionTools.permissionsResult(buildJsonObject { put("id", "  ") })
        assertEquals("INVALID_REQUEST", codeOf(blank))
    }

    @Test
    fun getMcpPermissionsUnavailableWhenManagerUnresolved() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val result = tools(state, store, null).permissionsResult(buildJsonObject { })
        assertEquals("DIAGNOSTICS_UNAVAILABLE", codeOf(result))
        assertTrue(result.isError == true)
        assertEquals("PACK_MANAGER_UNAVAILABLE", errorReason(result))
        assertEquals(1, dataOf(result).getValue("schemaVersion").jsonPrimitive.content.toInt())
    }

    @Test
    fun setMcpToolEnabledBuiltinStrictValidation() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val permissionTools = tools(state, store, FakePackManager())
        val invalidCases = listOf(
            buildJsonObject { put("enabled", true) },
            buildJsonObject { put("scope", "other"); put("enabled", true) },
            buildJsonObject { put("scope", "builtin"); put("tool", "save_source") },
            buildJsonObject { put("scope", "builtin"); put("tool", "save_source"); put("enabled", "true") },
            buildJsonObject { put("scope", "builtin"); put("tool", "save_source"); put("enabled", 1) },
            buildJsonObject { put("scope", "builtin"); put("tool", "eval_js"); put("enabled", true) },
            buildJsonObject {
                put("scope", "builtin"); put("tool", "save_source"); put("enabled", true)
                put("id", "demo.pack")
            },
            buildJsonObject {
                put("scope", "builtin"); put("tool", "save_source"); put("enabled", true)
                put("command", "add")
            },
            buildJsonObject {
                put("scope", "builtin"); put("tool", "save_source"); put("enabled", true)
                put("token", "secret")
            },
            buildJsonObject {
                put("scope", "pack_command"); put("tool", "save_source")
                put("id", "demo.pack"); put("command", "add"); put("enabled", true)
            },
        )
        invalidCases.forEach { args ->
            val result = permissionTools.setToolEnabledResult(args)
            assertEquals(args.toString(), "INVALID_REQUEST", codeOf(result))
            assertTrue(result.isError == true)
        }
        assertTrue(store.snapshot().values.none { it })
    }

    @Test
    fun setMcpToolEnabledBuiltinPersistsAndReportsStorageFailures() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val permissionTools = tools(state, store, FakePackManager())

        val enabled = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "builtin")
                put("tool", "save_source")
                put("enabled", true)
            }
        )
        assertEquals("OK", codeOf(enabled))
        assertTrue(store.isEnabled("save_source"))
        val data = dataOf(enabled)
        assertEquals("builtin", data.getValue("scope").jsonPrimitive.content)
        assertEquals("save_source", data.getValue("tool").jsonPrimitive.content)
        assertTrue(data.getValue("pack") is JsonNull)
        assertTrue(data.getValue("command") is JsonNull)
        assertTrue(data.getValue("enabled").jsonPrimitive.boolean)
        assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())

        val disabled = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "builtin")
                put("tool", "save_source")
                put("enabled", false)
            }
        )
        assertEquals("OK", codeOf(disabled))
        assertFalse(store.isEnabled("save_source"))

        val failingStore = McpBuiltinPermissionStore(
            File(temp.newFolder(), "failing.json")
        ) { _, _ -> false }
        val failingTools = tools(state, failingStore, FakePackManager())
        val failed = failingTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "builtin")
                put("tool", "set_cookie")
                put("enabled", true)
            }
        )
        assertEquals("IO_FAILED", codeOf(failed))
        assertEquals("PERMISSION_STORE_WRITE_FAILED", errorReason(failed))
        assertFalse(failingStore.isEnabled("set_cookie"))

        val corruptFile = File(temp.newFolder(), "corrupt.json")
        corruptFile.writeText("not-json", Charsets.UTF_8)
        val corruptTools = tools(
            state,
            McpBuiltinPermissionStore(corruptFile),
            FakePackManager(),
        )
        val unavailable = corruptTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "builtin")
                put("tool", "clear_cookies")
                put("enabled", true)
            }
        )
        assertEquals("IO_FAILED", codeOf(unavailable))
        assertEquals(McpLayer.PERMISSION_STORE_UNAVAILABLE, errorReason(unavailable))
    }

    @Test
    fun setMcpToolEnabledPackCommandStrictValidationAndBackend() {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val store = newStore()
        val manager = FakePackManager(listOf(PackFixtures.info(PackFixtures.manifest())))
        val backend = FakeCommandGrants()
        val permissionTools = tools(state, store, manager, backend)

        val invalidCases = listOf(
            buildJsonObject { put("scope", "pack_command"); put("command", "add"); put("enabled", true) },
            buildJsonObject { put("scope", "pack_command"); put("id", "demo.pack"); put("enabled", true) },
            buildJsonObject {
                put("scope", "pack_command"); put("id", "Bad Id"); put("command", "add")
                put("enabled", true)
            },
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "Bad Command")
                put("enabled", true)
            },
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "add")
                put("enabled", "yes")
            },
        )
        invalidCases.forEach { args ->
            assertEquals(args.toString(), "INVALID_REQUEST", codeOf(permissionTools.setToolEnabledResult(args)))
        }
        assertTrue(backend.calls.isEmpty())

        val missingPack = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command"); put("id", "missing.pack"); put("command", "add")
                put("enabled", true)
            }
        )
        assertEquals("PACK_NOT_FOUND", codeOf(missingPack))

        val missingCommand = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "nope")
                put("enabled", true)
            }
        )
        assertEquals("COMMAND_NOT_FOUND", codeOf(missingCommand))

        val ok = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "add")
                put("enabled", true)
            }
        )
        assertEquals("OK", codeOf(ok))
        assertEquals(1, backend.calls.size)
        assertEquals(PackId.require("demo.pack"), backend.calls.single().first)
        assertEquals("add", backend.calls.single().second)
        assertTrue(backend.calls.single().third)
        val data = dataOf(ok)
        assertEquals("pack_command", data.getValue("scope").jsonPrimitive.content)
        assertTrue(data.getValue("tool") is JsonNull)
        assertEquals("demo.pack", data.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content)
        assertTrue(data.getValue("pack").jsonObject.getValue("epoch").jsonPrimitive.isString)
        assertEquals("add", data.getValue("command").jsonPrimitive.content)
        assertTrue(data.getValue("enabled").jsonPrimitive.boolean)

        backend.result = false
        val failed = permissionTools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "add")
                put("enabled", false)
            }
        )
        assertEquals("IO_FAILED", codeOf(failed))
        assertEquals("COMMAND_GRANT_WRITE_FAILED", errorReason(failed))

        val noBackend = tools(state, store, manager, null).setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command"); put("id", "demo.pack"); put("command", "add")
                put("enabled", true)
            }
        )
        assertEquals("SERVICE_UNAVAILABLE", codeOf(noBackend))
        assertEquals("PACK_COMMAND_GRANTS_UNAVAILABLE", errorReason(noBackend))
    }

    @Test
    fun setMcpToolEnabledIsControlGatedAndCannotEnableTokenProtection() = runBlocking {
        val state = McpAuthState(McpAuthSnapshot(required = false, token = "secret", generation = 1L))
        val store = newStore()
        val manager = FakePackManager(listOf(PackFixtures.info(PackFixtures.manifest())))
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            authSnapshotProvider = { state.snapshot() },
            builtinPermissionsProvider = { store },
        )
        tools(state, store, manager).register(registry)
        assertTrue(host.handlers.containsKey("get_mcp_permissions"))
        assertTrue(host.handlers.containsKey("set_mcp_tool_enabled"))

        val server = newServer()
        val connection = newConnection(server)
        try {
            val read = invoke(
                host,
                connection,
                "get_mcp_permissions",
                arguments = buildJsonObject { },
                meta = null,
            )
            assertEquals("OK", codeOf(read))

            val enableArgs = buildJsonObject {
                put("scope", "builtin")
                put("tool", "save_source")
                put("enabled", true)
            }
            val locked = invoke(
                host,
                connection,
                "set_mcp_tool_enabled",
                arguments = enableArgs,
                meta = null,
            )
            assertEquals(McpLayer.CONTROL_LAYER_LOCKED, codeOf(locked))
            assertEquals(McpLayer.TOKEN_PROTECTION_REQUIRED, errorReason(locked))
            assertEquals(
                McpLayer.CONTROL_GUIDANCE,
                dataOf(locked).getValue("guidance").jsonPrimitive.content,
            )
            assertFalse(store.isEnabled("save_source"))

            val forged = invoke(
                host,
                connection,
                "set_mcp_tool_enabled",
                arguments = enableArgs,
                meta = markerMeta(generation = 1L),
            )
            assertEquals("protection-off request cannot be unlocked by a marker", McpLayer.CONTROL_LAYER_LOCKED, codeOf(forged))
            assertFalse(store.isEnabled("save_source"))

            state.publish(required = true, token = "secret") // generation 2
            val missingMarker = invoke(host, connection, "set_mcp_tool_enabled", enableArgs, null)
            assertEquals(McpLayer.CONTROL_LAYER_LOCKED, codeOf(missingMarker))

            val staleMarker = invoke(
                host,
                connection,
                "set_mcp_tool_enabled",
                enableArgs,
                markerMeta(generation = 1L),
            )
            assertEquals(McpLayer.CONTROL_LAYER_LOCKED, codeOf(staleMarker))

            val allowed = invoke(
                host,
                connection,
                "set_mcp_tool_enabled",
                enableArgs,
                markerMeta(generation = 2L),
            )
            assertEquals("OK", codeOf(allowed))
            assertTrue(store.isEnabled("save_source"))

            val tokenChanging = invoke(
                host,
                connection,
                "set_mcp_tool_enabled",
                buildJsonObject {
                    put("scope", "builtin")
                    put("tool", "save_source")
                    put("enabled", false)
                    put("tokenProtection", false)
                },
                markerMeta(generation = 2L),
            )
            assertEquals("INVALID_REQUEST", codeOf(tokenChanging))
            assertTrue("token protection cannot be changed through this tool", store.isEnabled("save_source"))
        } finally {
            server.close()
        }
    }

    @Test
    fun hostToolNamesReserveAllWaveNineTools() {
        val expected = setOf(
            "get_app_state",
            "get_database_stats",
            "get_storage_stats",
            "get_app_settings",
            "get_update_state",
            "get_app_logs",
            "get_crash_logs",
            "get_pack_events",
            "get_read_aloud_state",
            "get_mcp_permissions",
            "subscribe_app_events",
            "unsubscribe_app_events",
            "get_app_events",
            "pack_import_prepare",
            "pack_import_commit",
            "pack_import_discard",
            "check_app_update",
            "navigate_app",
            "set_app_setting",
            "control_app_service",
            "control_read_aloud",
            "set_reading_progress",
            "set_mcp_tool_enabled",
            "pack_call",
        )
        assertEquals(24, expected.size)
        assertEquals(expected, HostMcpToolNames.WAVE_NINE)
        assertEquals(13, HostMcpToolNames.READ_DIAGNOSTIC.size)
        assertEquals(10, HostMcpToolNames.CONTROL.size)
        assertEquals(1, HostMcpToolNames.EXECUTION.size)
        assertTrue(HostMcpToolNames.RESERVED.containsAll(expected))
        expected.forEach { name ->
            assertTrue("$name reserved", HostMcpToolNames.isReserved(name))
            assertTrue("$name reserved upper", HostMcpToolNames.isReserved(name.uppercase()))
        }
        assertEquals(17, HostMcpToolNames.BUILTIN.size)
        assertEquals(9, HostMcpToolNames.PACK_MANAGEMENT.size)
    }

    @Test
    fun uiSwitchesAreWiredToBuiltinStore() {
        val preferences = projectFile("app/src/main/res/xml/pref_config_other.xml")
        val strings = projectFile("app/src/main/res/values/strings.xml")
        val stringsZh = projectFile("app/src/main/res/values-zh/strings.xml")
        val keys = listOf(
            "mcp_builtin_save_source",
            "mcp_builtin_delete_sources",
            "mcp_builtin_set_cookie",
            "mcp_builtin_clear_cookies",
        )
        keys.forEach { key ->
            val start = preferences.indexOf("android:key=\"$key\"")
            assertTrue("$key must be in pref_config_other.xml", start >= 0)
            val block = preferences.substring(maxOf(0, start - 260), start)
            assertTrue("$key must use McpBuiltinToolSwitchPreference", block.contains("McpBuiltinToolSwitchPreference"))
            assertTrue("$key off by default", block.contains("android:defaultValue=\"false\""))
        }
        listOf(
            "mcp_builtin_save_source_title",
            "mcp_builtin_save_source_summary",
            "mcp_builtin_delete_sources_title",
            "mcp_builtin_delete_sources_summary",
            "mcp_builtin_set_cookie_title",
            "mcp_builtin_set_cookie_summary",
            "mcp_builtin_clear_cookies_title",
            "mcp_builtin_clear_cookies_summary",
        ).forEach { name ->
            assertTrue("$name missing in strings.xml", strings.contains("name=\"$name\""))
            assertTrue("$name missing in zh strings.xml", stringsZh.contains("name=\"$name\""))
        }
    }

    private suspend fun invoke(
        host: RecordingToolHost,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
        meta: JsonObject?,
    ): CallToolResult = host.handlers.getValue(name)(
        connection,
        CallToolRequest(
            CallToolRequestParams(
                name = name,
                arguments = arguments,
                meta = meta?.let { RequestMeta(it) },
            )
        ),
    )

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            buildJsonObject {
                put("authenticated", true)
                put("tokenGeneration", generation)
            },
        )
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

    private fun projectFile(path: String): String {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate.readText()
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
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

    private class FakeCommandGrants : McpPackCommandGrantAuthorizer {
        val calls = mutableListOf<Triple<PackId, String, Boolean>>()
        var result: Boolean = true

        override fun view(ref: PackRef, command: String): McpCommandGrantView =
            McpCommandGrantView(enabled = result, reason = null)

        override fun setEnabled(pack: PackId, command: String, enabled: Boolean): Boolean {
            calls += Triple(pack, command, enabled)
            return result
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
