package io.legado.app.web.mcp

import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.update.UpdateCheckCode
import io.legado.app.help.update.UpdateCheckOutcome
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import java.io.File

class McpControlToolsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private class RecordingToolHost : McpToolHost {
        val tools = LinkedHashMap<String, Tool>()
        val handlers =
            LinkedHashMap<String, suspend ClientConnection.(CallToolRequest) -> CallToolResult>()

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

    private fun registry(
        host: RecordingToolHost,
        authSnapshotProvider: () -> McpAuthSnapshot,
    ): McpToolRegistry = McpToolRegistry(
        host = host,
        authSnapshotProvider = authSnapshotProvider,
        builtinPermissionsProvider = {
            McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))
        },
    )

    private fun latestFacade(onCheck: () -> Unit = {}) = McpUpdateFacade(
        checkNow = { _, checkedAt ->
            onCheck()
            UpdateCheckOutcome.Latest(checkedAt)
        },
        currentInfo = { McpUpdateCurrentInfo("3.26071312", 38193L) },
        clock = { 1_700_000_000_000L },
    )

    private suspend fun invoke(
        host: RecordingToolHost,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject = buildJsonObject { },
        meta: JsonObject? = null,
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

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            buildJsonObject {
                put("authenticated", true)
                put("tokenGeneration", generation)
            },
        )
    }

    private fun JsonObject.primitive(key: String) = getValue(key).jsonPrimitive

    @Test
    fun registersSixControlToolsWithControlPolicyAndStrictSchemas() {
        val host = RecordingToolHost()
        val auth = McpAuthSnapshot(required = true, token = "secret", generation = 3L)
        val toolRegistry = registry(host) { auth }
        McpControlTools(
            updateFacade = latestFacade(),
            ioDispatcher = Dispatchers.Unconfined,
        ).register(toolRegistry)

        val expectedNames = setOf(
            "check_app_update",
            "navigate_app",
            "set_app_setting",
            "control_app_service",
            "control_read_aloud",
            "set_reading_progress",
        )
        assertEquals(expectedNames, host.tools.keys)
        expectedNames.forEach { name ->
            val tool = host.tools.getValue(name)
            assertEquals(name, false, tool.annotations?.readOnlyHint)
            assertEquals(name, false, tool.annotations?.openWorldHint)
            val descriptor = toolRegistry.descriptorFor(name)!!
            assertEquals(name, McpToolPolicyView.HOST, describeOwner(descriptor))
            assertEquals(name, McpLayerPolicy.CONTROL, descriptor.policy)
        }

        // check_app_update: strict empty object.
        val updateSchema = host.tools.getValue("check_app_update").inputSchema
        assertTrue(updateSchema.properties!!.isEmpty())
        assertTrue(updateSchema.required.orEmpty().isEmpty())

        // navigate_app: fixed destinations only; bookUrl bounded.
        val navigate = host.tools.getValue("navigate_app").inputSchema
        assertEquals(listOf("destination"), navigate.required)
        assertEquals(setOf("destination", "bookUrl"), navigate.properties!!.keys)
        val destination = navigate.properties!!.getValue("destination").jsonObject
        assertEquals("string", destination.primitive("type").content)
        assertEquals(
            listOf("main", "settings", "about", "pack_manage", "source_manage", "reader"),
            destination.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
        val bookUrl = navigate.properties!!.getValue("bookUrl").jsonObject
        assertEquals("string", bookUrl.primitive("type").content)
        assertEquals(16384, bookUrl.primitive("maxLength").int)

        // set_app_setting: six keys, strict value/expectedValue union.
        val setting = host.tools.getValue("set_app_setting").inputSchema
        assertEquals(listOf("key", "value", "expectedValue"), setting.required)
        assertEquals(setOf("key", "value", "expectedValue"), setting.properties!!.keys)
        assertEquals(
            listOf(
                "recordHttpLog",
                "recordLog",
                "packUrlRouteEnabled",
                "autoUpdateVariant",
                "mcpIdleTimeoutMinutes",
                "nativeLoadMode",
            ),
            setting.properties!!.getValue("key").jsonObject.getValue("enum").jsonArray
                .map { it.jsonPrimitive.content },
        )
        listOf("value", "expectedValue").forEach { field ->
            val anyOf = setting.properties!!.getValue(field).jsonObject
                .getValue("anyOf").jsonArray.map { it.jsonObject }
            assertEquals(field, 3, anyOf.size)
            assertEquals(field, "boolean", anyOf[0].primitive("type").content)
            assertEquals(field, "integer", anyOf[1].primitive("type").content)
            assertEquals(field, 0, anyOf[1].primitive("minimum").int)
            assertEquals(field, 1440, anyOf[1].primitive("maximum").int)
            assertEquals(field, "string", anyOf[2].primitive("type").content)
            assertEquals(
                field,
                listOf("auto", "force_file", "force_memfd"),
                anyOf[2].getValue("enum").jsonArray.map { it.jsonPrimitive.content },
            )
        }

        // control_app_service: fixed web/mcp and start/stop/restart.
        val service = host.tools.getValue("control_app_service").inputSchema
        assertEquals(listOf("service", "action"), service.required)
        assertEquals(
            listOf("web", "mcp"),
            service.properties!!.getValue("service").jsonObject.getValue("enum").jsonArray
                .map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("start", "stop", "restart"),
            service.properties!!.getValue("action").jsonObject.getValue("enum").jsonArray
                .map { it.jsonPrimitive.content },
        )

        // control_read_aloud: eight fixed actions.
        val readAloud = host.tools.getValue("control_read_aloud").inputSchema
        assertEquals(listOf("action"), readAloud.required)
        assertEquals(
            listOf(
                "play",
                "pause",
                "resume",
                "stop",
                "next_paragraph",
                "prev_paragraph",
                "next_chapter",
                "prev_chapter",
            ),
            readAloud.properties!!.getValue("action").jsonObject.getValue("enum").jsonArray
                .map { it.jsonPrimitive.content },
        )

        // set_reading_progress: strict nested expected object (additionalProperties=false).
        val progress = host.tools.getValue("set_reading_progress").inputSchema
        assertEquals(
            listOf("bookUrl", "chapterIndex", "chapterPosition", "expected"),
            progress.required,
        )
        assertEquals(
            setOf("bookUrl", "chapterIndex", "chapterPosition", "expected"),
            progress.properties!!.keys,
        )
        val chapterIndex = progress.properties!!.getValue("chapterIndex").jsonObject
        assertEquals("integer", chapterIndex.primitive("type").content)
        assertEquals(0, chapterIndex.primitive("minimum").int)
        assertEquals(Int.MAX_VALUE, chapterIndex.primitive("maximum").int)
        val chapterPosition = progress.properties!!.getValue("chapterPosition").jsonObject
        assertEquals(0, chapterPosition.primitive("minimum").int)
        assertEquals(Int.MAX_VALUE, chapterPosition.primitive("maximum").int)
        val expected = progress.properties!!.getValue("expected").jsonObject
        assertEquals("object", expected.primitive("type").content)
        assertFalse(expected.primitive("additionalProperties").boolean)
        assertEquals(
            setOf("chapterIndex", "chapterPosition", "updatedAtEpochMs"),
            expected.getValue("properties").jsonObject.keys,
        )
        assertEquals(
            listOf("chapterIndex", "chapterPosition", "updatedAtEpochMs"),
            expected.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        val updatedAt = expected.getValue("properties").jsonObject
            .getValue("updatedAtEpochMs").jsonObject
        assertEquals("integer", updatedAt.primitive("type").content)
        assertEquals(0, updatedAt.primitive("minimum").int)

        // No arbitrary class/Intent/SQL surface appears in any input schema.
        host.tools.values.forEach { tool ->
            val schemaText = tool.inputSchema.toString()
            listOf("className", "extras", "intent", "sql", "uri").forEach { forbidden ->
                assertFalse("${tool.name} schema contains $forbidden", schemaText.contains(forbidden))
            }
        }
    }

    @Test
    fun controlToolsRequireRequestAuthMarkerThroughRegistryGate() = runBlocking {
        val host = RecordingToolHost()
        var authSnapshot = McpAuthSnapshot(required = true, token = "secret", generation = 5L)
        val toolRegistry = registry(host) { authSnapshot }
        var checks = 0
        McpControlTools(
            updateFacade = latestFacade { checks++ },
            ioDispatcher = Dispatchers.Unconfined,
        ).register(toolRegistry)
        val connection = mock(ClientConnection::class.java)

        val lockedNoMeta = invoke(host, connection, "check_app_update")
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, lockedNoMeta.codeName())
        assertTrue(lockedNoMeta.isError == true)
        val lockedData = lockedNoMeta.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), lockedData.keys)
        assertEquals(McpLayer.TOKEN_PROTECTION_REQUIRED, lockedData.primitive("reason").content)
        assertEquals(McpLayer.CONTROL_GUIDANCE, lockedData.primitive("guidance").content)
        assertEquals(0, checks)

        val wrongGeneration = invoke(
            host,
            connection,
            "check_app_update",
            meta = markerMeta(4L),
        )
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, wrongGeneration.codeName())
        assertEquals(0, checks)

        val allowed = invoke(
            host,
            connection,
            "check_app_update",
            meta = markerMeta(5L),
        )
        assertEquals("OK", allowed.codeName())
        assertFalse(allowed.isError == true)
        assertEquals("latest", allowed.dataJson().primitive("status").content)
        assertEquals(1, checks)

        // Token rotation advances the generation: the old marker is rejected.
        authSnapshot = McpAuthSnapshot(required = true, token = "rotated", generation = 6L)
        val rotated = invoke(
            host,
            connection,
            "check_app_update",
            meta = markerMeta(5L),
        )
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, rotated.codeName())
        assertEquals(1, checks)

        // Protection off: a matching marker still cannot unlock CONTROL tools.
        authSnapshot = McpAuthSnapshot(required = false, token = "rotated", generation = 6L)
        val protectionOff = invoke(
            host,
            connection,
            "check_app_update",
            meta = markerMeta(6L),
        )
        assertEquals(McpLayer.CONTROL_LAYER_LOCKED, protectionOff.codeName())
        assertEquals(1, checks)
    }

    @Test
    fun controlToolFailureEnvelopeUsesUniformShape() = runBlocking {
        val failingFacade = McpUpdateFacade(
            checkNow = { _, _ ->
                UpdateCheckOutcome.Failed(1L, UpdateCheckCode.NETWORK_ERROR, "offline")
            },
            currentInfo = { McpUpdateCurrentInfo("3.26071312", 38193L) },
            clock = { 1_700_000_000_000L },
        )
        val tools = McpControlTools(
            updateFacade = failingFacade,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val results = listOf(
            tools.checkAppUpdateResult(buildJsonObject { put("x", 1) }),
            tools.checkAppUpdateResult(buildJsonObject { }),
            tools.navigateAppResult(buildJsonObject { }),
            tools.setAppSettingResult(buildJsonObject { }),
            tools.controlAppServiceResult(buildJsonObject { }),
            tools.controlReadAloudResult(buildJsonObject { }),
            tools.setReadingProgressResult(buildJsonObject { }),
        )
        val expectedCodes = listOf(
            McpControlCodes.INVALID_REQUEST,
            McpControlCodes.SERVICE_UNAVAILABLE,
            McpControlCodes.INVALID_REQUEST,
            McpControlCodes.INVALID_REQUEST,
            McpControlCodes.INVALID_REQUEST,
            McpControlCodes.INVALID_REQUEST,
            McpControlCodes.INVALID_REQUEST,
        )
        results.forEachIndexed { index, result ->
            assertTrue("case $index isError", result.isError == true)
            assertEquals("case $index code", expectedCodes[index], result.codeName())
            val payload = result.structuredContent!!
            val message = payload.getValue("message").jsonPrimitive.content
            assertTrue("case $index message", message.isNotBlank())
            assertNotEquals("OK", result.codeName())
            val data = result.dataJson()
            assertEquals(
                "case $index data keys",
                setOf("schemaVersion", "reason", "guidance"),
                data.keys,
            )
            assertEquals(1, data.primitive("schemaVersion").content.toInt())
            val reason = data.primitive("reason").content
            assertTrue("case $index reason", reason.isNotBlank() && reason.length <= 128)
            val guidance = data.getValue("guidance")
            assertTrue(
                "case $index guidance",
                guidance is JsonNull || guidance is JsonPrimitive,
            )
        }
        assertEquals(JsonNull, results[1].dataJson().getValue("guidance"))
        assertEquals("NETWORK_ERROR", results[1].dataJson().primitive("reason").content)
    }

    @Test
    fun toolNamesAndPoliciesMatchWaveNineControlSetMinusOtherOwners() {
        val host = RecordingToolHost()
        val auth = McpAuthSnapshot(required = true, token = "secret", generation = 3L)
        val toolRegistry = registry(host) { auth }
        McpControlTools(
            updateFacade = latestFacade(),
            ioDispatcher = Dispatchers.Unconfined,
        ).register(toolRegistry)

        val ownedByOthers = setOf(
            "pack_import_prepare",
            "pack_import_commit",
            "pack_import_discard",
            "set_mcp_tool_enabled",
        )
        val expected = HostMcpToolNames.CONTROL - ownedByOthers
        assertEquals(6, expected.size)
        assertEquals(expected, host.tools.keys)
        expected.forEach { name ->
            assertTrue(name, name in HostMcpToolNames.RESERVED)
            assertTrue(name, HostMcpToolNames.isReserved(name))
            assertEquals(name, McpLayerPolicy.CONTROL, toolRegistry.descriptorFor(name)!!.policy)
            assertEquals(name, false, host.tools.getValue(name).annotations?.readOnlyHint)
        }
        val notRegistered = ownedByOthers + setOf(
            "get_mcp_permissions",
            "pack_call",
            "get_update_state",
            "get_read_aloud_state",
        )
        notRegistered.forEach { name ->
            assertFalse(name, host.tools.containsKey(name))
        }
    }

    private enum class McpToolPolicyView {
        HOST,
        PACK,
    }

    private fun describeOwner(descriptor: McpToolDescriptor): McpToolPolicyView =
        if (descriptor.owner == McpToolOwner.HOST) {
            McpToolPolicyView.HOST
        } else {
            McpToolPolicyView.PACK
        }
}
