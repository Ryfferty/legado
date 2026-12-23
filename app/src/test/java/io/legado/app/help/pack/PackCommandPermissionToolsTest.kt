package io.legado.app.help.pack

import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
import io.legado.app.web.mcp.McpBuiltinPermissionStore
import io.legado.app.web.mcp.McpPermissionTools
import io.legado.pack.api.PackManager
import io.legado.pack.registry.PackRegistry
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * W2-A + W1-A wiring: `McpPermissionTools`'s default `pack_command` authorizer
 * is the real host backend (command grant store + resolved manager view), so
 * `get_mcp_permissions` discovers every declared command and
 * `set_mcp_tool_enabled(scope=pack_command)` persists real grants.
 */
class PackCommandPermissionToolsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    @Test
    fun defaultPermissionBackendListsAllDeclaredCommandsAndPersistsGrants() {
        val root = temp.newFolder("permissions-wiring")
        val packsRoot = File(root, "packs")
        val hostDir = File(packsRoot, ".host")
        val commandFile = File(hostDir, "command-grants.json")
        val toolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(commandFile)
        val info = PackFixtures.info(PackFixtures.manifest(toolName = "demo_write", isWrite = true))
        val manager = HostPackManager(FakePackManager(listOf(info)), toolStore, commandStore)
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = manager,
            registry = PackRegistry(),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 3L))
        val builtin = McpBuiltinPermissionStore(File(root, "builtin.json"))
        // No explicit packCommandGrants / managerProvider: both default to the
        // real production seams inside McpPermissionTools.
        val tools = McpPermissionTools(
            authSnapshotProvider = { state.snapshot() },
            builtinPermissions = builtin,
        )
        assertEquals(
            PackHost.diagnosticsReader() as? PackManager,
            manager,
        )

        val initial = tools.permissionsResult(buildJsonObject { })
        assertEquals("OK", codeOf(initial))
        val initialCommands = dataOf(initial).getValue("packCommands").jsonArray
            .associateBy { it.jsonObject.getValue("command").jsonPrimitive.content }
        assertEquals(setOf("add", "route_echo", "source_echo", "selftest"), initialCommands.keys)
        val add = initialCommands.getValue("add").jsonObject
        assertEquals("write", add.getValue("effect").jsonPrimitive.content)
        assertFalse(add.getValue("enabled").jsonPrimitive.content.toBoolean())
        assertEquals(
            listOf("demo_write"),
            add.getValue("requiredToolGrants").jsonArray.map { it.jsonPrimitive.content },
        )
        val packObj = add.getValue("pack").jsonObject
        assertEquals("demo.pack", packObj.getValue("id").jsonPrimitive.content)
        assertEquals("1", packObj.getValue("epoch").jsonPrimitive.content)
        assertTrue(packObj.getValue("epoch").jsonPrimitive.isString)
        assertEquals("unknown", initialCommands.getValue("selftest").jsonObject.getValue("effect").jsonPrimitive.content)
        assertTrue(initialCommands.getValue("selftest").jsonObject.getValue("reason") is JsonNull)
        assertFalse(commandFile.exists())

        val enabled = tools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "add")
                put("enabled", true)
            },
        )
        assertEquals("OK", codeOf(enabled))
        val enabledData = dataOf(enabled)
        assertEquals("pack_command", enabledData.getValue("scope").jsonPrimitive.content)
        assertTrue(enabledData.getValue("tool") is JsonNull)
        assertEquals("demo.pack", enabledData.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("add", enabledData.getValue("command").jsonPrimitive.content)
        assertTrue(enabledData.getValue("enabled").jsonPrimitive.content.toBoolean())
        assertTrue(commandFile.isFile)
        val restarted = PackCommandGrantStore(commandFile)
        restarted.ensureLoaded()
        assertTrue(restarted.isCommandGrantedSnapshot(info.ref, info.manifest, "add"))

        val afterEnable = tools.permissionsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals("OK", codeOf(afterEnable))
        val enabledAdd = dataOf(afterEnable).getValue("packCommands").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("command").jsonPrimitive.content == "add" }
        assertTrue(enabledAdd.getValue("enabled").jsonPrimitive.content.toBoolean())
        assertTrue(enabledAdd.getValue("reason") is JsonNull)

        val disabled = tools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "add")
                put("enabled", false)
            },
        )
        assertEquals("OK", codeOf(disabled))
        val afterDisable = tools.permissionsResult(buildJsonObject { })
        val disabledAdd = dataOf(afterDisable).getValue("packCommands").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("command").jsonPrimitive.content == "add" }
        assertFalse(disabledAdd.getValue("enabled").jsonPrimitive.content.toBoolean())
        val restartedAgain = PackCommandGrantStore(commandFile)
        restartedAgain.ensureLoaded()
        assertFalse(restartedAgain.isCommandGrantedSnapshot(info.ref, info.manifest, "add"))

        val missingPack = tools.permissionsResult(buildJsonObject { put("id", "missing.pack") })
        assertEquals("PACK_NOT_FOUND", codeOf(missingPack))
        val missingSet = tools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command")
                put("id", "missing.pack")
                put("command", "add")
                put("enabled", true)
            },
        )
        assertEquals("PACK_NOT_FOUND", codeOf(missingSet))
        val missingCommand = tools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "nope")
                put("enabled", true)
            },
        )
        assertEquals("COMMAND_NOT_FOUND", codeOf(missingCommand))
    }

    @Test
    fun defaultPermissionBackendReportsCorruptStoreReasonAndWriteFailure() {
        val root = temp.newFolder("permissions-corrupt")
        val packsRoot = File(root, "packs")
        val hostDir = File(packsRoot, ".host")
        hostDir.mkdirs()
        val commandFile = File(hostDir, "command-grants.json")
        commandFile.writeText("not-json", Charsets.UTF_8)
        val toolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(commandFile)
        val info = PackFixtures.info(PackFixtures.manifest(toolName = "demo_write", isWrite = true))
        val manager = HostPackManager(FakePackManager(listOf(info)), toolStore, commandStore)
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = manager,
            registry = PackRegistry(),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val tools = McpPermissionTools(
            authSnapshotProvider = { state.snapshot() },
            builtinPermissions = McpBuiltinPermissionStore(File(root, "builtin.json")),
        )

        val permissions = tools.permissionsResult(buildJsonObject { })
        assertEquals("OK", codeOf(permissions))
        val add = dataOf(permissions).getValue("packCommands").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("command").jsonPrimitive.content == "add" }
        assertFalse(add.getValue("enabled").jsonPrimitive.content.toBoolean())
        assertEquals(
            "COMMAND_GRANT_STORE_UNAVAILABLE",
            add.getValue("reason").jsonPrimitive.content,
        )

        val writeFailure = tools.setToolEnabledResult(
            buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "add")
                put("enabled", true)
            },
        )
        assertEquals("IO_FAILED", codeOf(writeFailure))
        assertEquals("COMMAND_GRANT_WRITE_FAILED", dataOf(writeFailure).getValue("reason").jsonPrimitive.content)
        assertEquals("not-json", commandFile.readText(Charsets.UTF_8))
    }

    @Test
    fun permissionToolsDefaultWiringDoesNotConstructManagerWhenUnresolved() {
        val root = temp.newFolder("permissions-unresolved")
        val absentPacksRoot = File(root, "packs-absent")
        val toolStore = PackToolPermissionStore(File(root, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(File(root, "command-grants.json"))
        PackHost.installForTest(
            environment = FakePackHostEnvironment(absentPacksRoot),
            manager = null,
            registry = PackRegistry(),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 1L))
        val tools = McpPermissionTools(
            authSnapshotProvider = { state.snapshot() },
            builtinPermissions = McpBuiltinPermissionStore(File(root, "builtin.json")),
        )
        val result = tools.permissionsResult(buildJsonObject { })
        assertEquals("DIAGNOSTICS_UNAVAILABLE", codeOf(result))
        assertEquals("PACK_MANAGER_UNAVAILABLE", dataOf(result).getValue("reason").jsonPrimitive.content)
        assertFalse("permission query must not construct the manager", absentPacksRoot.exists())
    }

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject
}
