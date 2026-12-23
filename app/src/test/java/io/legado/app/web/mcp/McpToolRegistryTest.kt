package io.legado.app.web.mcp

import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackId
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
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
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import java.nio.file.Files

class McpToolRegistryTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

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

    private fun newStore(): McpBuiltinPermissionStore =
        McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))

    /**
     * Loads the frozen descriptor baseline from the test classpath
     * (`app/src/test/resources/`) so the test also works from a clean checkout
     * where `.zcode/` is git-ignored (W1-H N5).
     */
    private fun testResource(path: String): String {
        val stream = requireNotNull(javaClass.getResourceAsStream("/$path")) {
            "Missing test resource: $path"
        }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    // ---------- Old 26 descriptor snapshot ----------

    @Test
    fun old26DescriptorsMatchFrozenBaseline() = runBlocking {
        val baseline = Json.parseToJsonElement(
            testResource("mcp/old26-tools-descriptors.json")
        ).jsonArray.map { it.jsonObject }
        assertEquals(26, baseline.size)

        val registered = LinkedHashMap<String, Tool>()
        val sourceServer = newServer()
        McpToolServer.registerTools(sourceServer, builtinPermissions = newStore())
        assertEquals(13, sourceServer.tools.size)
        sourceServer.tools.forEach { (name, registeredTool) ->
            registered[name] = registeredTool.tool
        }
        val readServer = newServer()
        McpReadTools().register(readServer)
        assertEquals(4, readServer.tools.size)
        readServer.tools.forEach { (name, registeredTool) ->
            registered[name] = registeredTool.tool
        }
        val packServer = newServer()
        McpPackTools(
            managerProvider = { FakePackManager() },
            permissions = PackToolPermissionStore(
                Files.createTempDirectory("mcp-old26").resolve("grants.json").toFile()
            ),
        ).register(packServer)
        assertEquals(9, packServer.tools.size)
        packServer.tools.forEach { (name, registeredTool) ->
            registered[name] = registeredTool.tool
        }

        assertEquals(
            baseline.map { it.getValue("name").jsonPrimitive.content }.toSet(),
            registered.keys,
        )
        assertFalse(registered.keys.any { it in HostMcpToolNames.WAVE_NINE })
        baseline.forEach { expected ->
            val name = expected.getValue("name").jsonPrimitive.content
            val actual = descriptorJson(registered.getValue(name))
            assertEquals("descriptor mismatch for $name", expected, actual)
        }
        sourceServer.close()
        readServer.close()
        packServer.close()
    }

    @Test
    fun old26PoliciesClassifyLegacyAndFourO7Tools() {
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            authSnapshotProvider = {
                io.legado.app.help.config.McpAuthSnapshot(true, "secret", 1L)
            },
            builtinPermissionsProvider = { newStore() },
        )
        McpToolServer.registerTools(registry)
        McpReadTools().register(registry)
        McpPackTools({ FakePackManager() }, PackToolPermissionStore(
            Files.createTempDirectory("mcp-policy").resolve("grants.json").toFile()
        )).register(registry)

        val descriptors = registry.descriptors()
        assertEquals(26, descriptors.size)
        val o7 = setOf("save_source", "delete_sources", "set_cookie", "clear_cookies")
        descriptors.forEach { descriptor ->
            val expected = if (descriptor.name in o7) {
                McpLayerPolicy.LEGACY_O7
            } else {
                McpLayerPolicy.LEGACY
            }
            assertEquals(descriptor.name, expected, descriptor.policy)
            assertEquals(McpToolOwner.HOST, descriptor.owner)
            assertNull(descriptor.packRef)
        }
    }

    // ---------- Registry ownership / conflicts / retries ----------

    @Test
    fun hostOwnedNamesCannotBeReplacedOrRemovedByPacks() {
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            reservedNames = HostMcpToolNames.RESERVED,
            builtinPermissionsProvider = { newStore() },
        )
        registry.registerHost(hostDescriptor("save_source"))
        val packRef = PackFixtures.ref()

        val lowerConflict = registry.installPackTool(packDescriptor("save_source", packRef))
        assertTrue(lowerConflict is McpPackInstallResult.Rejected)
        val upperConflict = registry.installPackTool(packDescriptor("SAVE_SOURCE", packRef))
        assertTrue(upperConflict is McpPackInstallResult.Rejected)
        assertEquals(McpToolOwner.HOST, registry.ownerOf("save_source"))
        assertTrue(host.handlers.containsKey("save_source"))
        assertEquals(0, host.removeCalls)
        assertFalse(registry.removePackTool("save_source", packRef.id))
        assertTrue(host.handlers.containsKey("save_source"))
        assertEquals(0, host.removeCalls)
    }

    @Test
    fun packConflictsAreOwnedPerPackAndCaseInsensitive() {
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            reservedNames = HostMcpToolNames.RESERVED,
            builtinPermissionsProvider = { newStore() },
        )
        val packA = PackFixtures.ref()
        val manifestB = PackFixtures.manifest(toolName = "other_tool", command = "other_command")
        val packB = PackFixtures.ref(manifestB, epoch = 2L).copy(id = PackId.require("other.pack"))
        assertTrue(registry.installPackTool(packDescriptor("demo_add", packA)) is McpPackInstallResult.Installed)
        assertEquals(McpToolOwner.PACK, registry.ownerOf("demo_add"))

        val caseConflict = registry.installPackTool(packDescriptor("Demo_Add", packB))
        assertTrue(caseConflict is McpPackInstallResult.Rejected)
        val otherPack = registry.installPackTool(packDescriptor("demo_add", packB))
        assertTrue(otherPack is McpPackInstallResult.Rejected)
        assertFalse(registry.removePackTool("demo_add", packB.id))
        assertNotNull(registry.descriptorFor("demo_add"))
        assertTrue(host.tools.containsKey("demo_add"))

        val replaced = registry.installPackTool(
            packDescriptor("demo_add", packA, description = "updated")
        )
        assertTrue(replaced is McpPackInstallResult.Installed)
        assertEquals("updated", registry.descriptorFor("demo_add")!!.description)
        assertEquals("updated", host.tools.getValue("demo_add").description)
        assertTrue(registry.removePackTool("demo_add", packA.id))
        assertNull(registry.descriptorFor("demo_add"))
        assertFalse(host.tools.containsKey("demo_add"))
    }

    @Test
    fun staleSameNameRetryIsOwnerCheckedAndFailedReplaceDoesNotRestoreOldTool() {
        val host = RecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            reservedNames = emptySet(),
            builtinPermissionsProvider = { newStore() },
        )
        // A stale server entry with no registry owner is removed and retried once.
        host.tools["demo_add"] = Tool(
            name = "demo_add",
            inputSchema = ToolSchema(),
            description = "stale",
        )
        host.failuresRemaining = 1
        val first = registry.installPackTool(packDescriptor("demo_add", PackFixtures.ref()))
        assertTrue(first is McpPackInstallResult.Installed)
        assertEquals(1, host.removeCalls)
        assertTrue(host.tools.containsKey("demo_add"))

        // Host ownership is checked before retry and never removed.
        registry.registerHost(hostDescriptor("host_tool"))
        host.removeCalls = 0
        host.failuresRemaining = 0
        val hostConflict = registry.installPackTool(
            packDescriptor("host_tool", PackFixtures.ref())
        )
        assertTrue(hostConflict is McpPackInstallResult.Rejected)
        assertEquals(0, host.removeCalls)
        assertTrue(host.handlers.containsKey("host_tool"))

        // Replacement failure leaves the old tool removed (no restore).
        val packRef = PackFixtures.ref()
        host.failuresRemaining = 0
        assertTrue(
            registry.installPackTool(packDescriptor("demo_add", packRef, description = "v1"))
                is McpPackInstallResult.Installed
        )
        host.failuresRemaining = 2
        val failed = registry.installPackTool(
            packDescriptor("demo_add", packRef, description = "v2")
        )
        assertTrue(failed is McpPackInstallResult.Failed)
        assertNull(registry.descriptorFor("demo_add"))
        assertFalse(host.tools.containsKey("demo_add"))
        assertNull(host.tools["demo_add"])
    }

    @Test
    fun dynamicPackToolsStayLegacyAndDoNotRemoveHostTools() = runBlocking {
        val server = newServer()
        val registry = McpToolRegistry(
            host = SdkServerToolHost(server),
            reservedNames = HostMcpToolNames.RESERVED,
            builtinPermissionsProvider = { newStore() },
        )
        registry.registerHost(hostDescriptor("save_source"))
        val manager = FakePackManager(listOf(PackFixtures.info()))
        val permissions = PackToolPermissionStore(
            Files.createTempDirectory("mcp-bridge-legacy").resolve("grants.json").toFile()
        )
        val bridge = PackMcpBridge(server, { manager }, permissions, registry = registry)
        val packRegistry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED)
        bridge.attach(packRegistry)
        val registration = PackRegistration(PackFixtures.ref(), PackFixtures.manifest())
        packRegistry.replaceAll(listOf(registration))
        try {
            assertTrue(server.tools.containsKey("demo_add"))
            assertTrue(server.tools.containsKey("save_source"))
            val session = server.createSession(NoopTransport())
            val connection = server.clientConnection(session.sessionId)
            val handler = server.tools.getValue("demo_add").handler
            val result = handler(
                connection,
                CallToolRequest(
                    CallToolRequestParams(
                        name = "demo_add",
                        arguments = buildJsonObject { put("value", "hello") },
                    )
                ),
            )
            assertEquals(
                "OK",
                result.structuredContent!!.getValue("code").jsonPrimitive.content,
            )
            assertEquals("demo_add", (manager.lastInvocation!!.entry as io.legado.pack.api.PackEntryPoint.McpTool).name)

            packRegistry.replaceAll(emptyList())
            assertFalse(server.tools.containsKey("demo_add"))
            assertTrue("host tool must survive pack removal", server.tools.containsKey("save_source"))
            assertTrue(registry.descriptors().any { it.name == "save_source" })
        } finally {
            bridge.close()
            server.close()
        }
    }

    // ---------- Helpers ----------

    private fun descriptorJson(tool: Tool): JsonObject = buildJsonObject {
        put("name", tool.name)
        put("inputSchema", buildJsonObject {
            tool.inputSchema.properties?.let { properties ->
                put("properties", properties)
            }
            tool.inputSchema.required?.let { required ->
                put("required", kotlinx.serialization.json.buildJsonArray {
                    required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            }
            put("type", tool.inputSchema.type)
        })
        put("description", tool.description)
        put("annotations", buildJsonObject {
            val annotations = tool.annotations
            if (annotations != null) {
                annotations.title?.let { put("title", it) }
                annotations.readOnlyHint?.let { put("readOnlyHint", it) }
                annotations.destructiveHint?.let { put("destructiveHint", it) }
                annotations.idempotentHint?.let { put("idempotentHint", it) }
                annotations.openWorldHint?.let { put("openWorldHint", it) }
            }
        })
    }

    private fun hostDescriptor(name: String): McpToolDescriptor = McpToolDescriptor(
        name = name,
        description = "host $name",
        inputSchema = ToolSchema(),
        toolAnnotations = ToolAnnotations(readOnlyHint = true, openWorldHint = false),
        owner = McpToolOwner.HOST,
        policy = McpLayerPolicy.LEGACY,
        handler = { request ->
            PackMcpJson.success(buildJsonObject { put("name", request.name) })
        },
    )

    private fun packDescriptor(
        name: String,
        ref: io.legado.pack.api.PackRef,
        description: String = "pack $name",
    ): McpToolDescriptor = McpToolDescriptor(
        name = name,
        description = description,
        inputSchema = ToolSchema(),
        toolAnnotations = ToolAnnotations(),
        owner = McpToolOwner.PACK,
        policy = McpLayerPolicy.LEGACY,
        packRef = ref,
        title = name,
        handler = { PackMcpJson.success(buildJsonObject { put("pack", ref.id.value) }) },
    )

    private class RecordingToolHost : McpToolHost {
        val tools = LinkedHashMap<String, Tool>()
        val handlers = LinkedHashMap<String, suspend ClientConnection.(CallToolRequest) -> CallToolResult>()
        var failuresRemaining: Int = 0
        var removeCalls: Int = 0

        override fun addTool(
            tool: Tool,
            handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
        ) {
            if (failuresRemaining > 0) {
                failuresRemaining -= 1
                throw IllegalStateException("add failed: ${tool.name}")
            }
            tools[tool.name] = tool
            handlers[tool.name] = handler
        }

        override fun removeTool(name: String): Boolean {
            removeCalls++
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
