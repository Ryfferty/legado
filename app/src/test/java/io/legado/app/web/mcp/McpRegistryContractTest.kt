package io.legado.app.web.mcp

import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.legado.app.help.LifecycleSnapshot
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
import io.legado.app.help.pack.FakePackHostEnvironment
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackCommandBridge
import io.legado.app.help.pack.PackCommandGrantStore
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.app.help.update.UpdateCheckOutcome
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackRef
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
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * W3-A integration contract tests: full host assembly (26 legacy + 24 wave-nine
 * static tools + dynamic pack bridge) on one shared [McpToolRegistry], plus
 * wiring checks for diagnostics providers, event broker/session lifecycle,
 * import preview sharing, real command-grant backend, D-01 request auth gate
 * and D-02 / nativeLoadMode placeholder boundaries.
 */
class McpRegistryContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val opened = CopyOnWriteArrayList<TestAssembly>()

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.lifecycle.closeAll() } }
        opened.clear()
        PackHost.resetForTest()
    }

    // ------------------------------------------------------------------
    // Test assembly (mirrors McpToolServer.create() composition)
    // ------------------------------------------------------------------

    private class CountingEventSender : McpEventSender {
        val notices = CopyOnWriteArrayList<LoggingMessageNotification>()
        override suspend fun send(
            sessionId: String,
            notification: LoggingMessageNotification,
        ): Boolean {
            notices += notification
            return true
        }
    }

    private class RecordingGrantAuthorizer : McpPackCommandGrantAuthorizer {
        val states = HashMap<String, Boolean>()
        override fun view(ref: PackRef, command: String): McpCommandGrantView =
            McpCommandGrantView(states["${ref.id.value}:$command"] == true, null)

        override fun setEnabled(pack: PackId, command: String, enabled: Boolean): Boolean {
            states["${pack.value}:$command"] = enabled
            return true
        }
    }

    private class FakeSettingsBackend : McpAppSettingsBackend {
        val values = HashMap<McpAppSettingKey, McpSettingValue>()
        var pending: List<McpPendingRestartPack> = emptyList()
        var pendingCalls = 0

        override fun read(key: McpAppSettingKey): McpSettingValue = values[key] ?: when (key.kind) {
            McpAppSettingKind.BOOLEAN -> McpSettingValue.Bool(false)
            McpAppSettingKind.INTEGER -> McpSettingValue.IntValue(0)
            McpAppSettingKind.STRING_ENUM -> McpSettingValue.Text("auto")
        }

        override fun write(key: McpAppSettingKey, value: McpSettingValue) {
            values[key] = value
        }

        override fun pendingRestartPacks(policy: NativeLoadPolicy): List<McpPendingRestartPack> {
            pendingCalls++
            return pending
        }
    }

    private class TestAssembly(
        val server: Server,
        val authState: McpAuthState,
        val builtin: McpBuiltinPermissionStore,
        val manager: FakePackManager,
        val toolPermissions: PackToolPermissionStore,
        val packRegistry: PackRegistry,
        val sender: CountingEventSender,
        val broker: McpEventBroker,
        val importStore: McpImportPreviewStore,
        val importTools: McpPackImportTools,
        val importManager: RecordingImportManager,
        val lifecycle: McpRuntimeLifecycle,
        val diagnosticsSource: McpDiagnosticsSource,
        val registry: McpToolRegistry,
        val bridge: PackMcpBridge,
        val settingsBackend: FakeSettingsBackend,
        val prepareAuthorizationCalls: AtomicInteger,
        val now: AtomicLong,
    ) {
        fun close() {
            runCatching { lifecycle.closeAll() }
            runCatching { bridge.close() }
            runCatching { runBlocking { server.close() } }
        }
    }

    private fun newAssembly(
        required: Boolean = true,
        token: String? = "secret",
        generation: Long = 7L,
        manager: FakePackManager = FakePackManager(listOf(PackFixtures.info())),
        authState: McpAuthState = McpAuthState(
            McpAuthSnapshot(required = required, token = token, generation = generation),
        ),
        diagnosticsSourceFactory: (TestAssemblyDefaults) -> McpDiagnosticsSource = { defaults ->
            McpWaveNineWiring.createProductionDiagnosticsSource(
                legacyWriteEnabledProvider = { tool -> defaults.builtin.isEnabled(tool) },
                authProvider = {
                    val snapshot = defaults.authState.snapshot()
                    McpAuthState(snapshot.required, snapshot.tokenConfigured)
                },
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
                        topActivity = "io.legado.app.ui.main.MainActivity",
                        activities = emptyList(),
                        services = emptyList(),
                        activitiesTruncated = false,
                        servicesTruncated = false,
                    )
                },
                taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
                wallClock = { 1_700_000_000_000L },
                processEpoch = "epoch-w3a-contract",
            )
        },
    ): TestAssembly {
        val root = temp.newFolder()
        val server = newServer()
        val builtin = McpBuiltinPermissionStore(File(root, "builtin.json"))
        val toolPermissions = PackToolPermissionStore(File(root, "tool-permissions.json"))
        val packRegistry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED)
        val sender = CountingEventSender()
        val broker = McpEventBroker(
            sender = sender,
            sessionPresent = { server.sessions.containsKey(it) },
            expireScheduler = false,
        )
        val now = AtomicLong(1_000_000L)
        val importStore = McpImportPreviewStore(clock = { now.get() })
        val importManager = RecordingImportManager()
        val importCacheDir = File(root, "import-cache")
        val importTools = McpPackImportTools(
            managerProvider = { importManager },
            store = importStore,
            cacheDirProvider = { importCacheDir },
            sessionPresent = { server.sessions.containsKey(it) },
        )
        val lifecycle = McpRuntimeLifecycle(
            server = server,
            broker = broker,
            importTools = importTools,
        )
        val defaults = TestAssemblyDefaults(authState, builtin)
        val diagnosticsSource = diagnosticsSourceFactory(defaults)
        val registry = McpToolRegistry(
            host = SessionTrackingToolHost(SdkServerToolHost(server), lifecycle),
            authSnapshotProvider = { authState.snapshot() },
            builtinPermissionsProvider = { builtin },
        )
        McpToolServer.registerTools(registry)
        McpReadTools().register(registry)
        McpPermissionTools(
            authSnapshotProvider = { authState.snapshot() },
            builtinPermissions = builtin,
            managerProvider = { manager },
            packCommandGrants = RecordingGrantAuthorizer(),
        ).register(registry)
        val bridge = PackMcpBridge(
            server = server,
            managerProvider = { manager },
            permissions = toolPermissions,
            registry = registry,
        )
        McpPackTools(
            managerProvider = { manager },
            permissions = toolPermissions,
            bridge = bridge,
            metricsReaderProvider = { null },
        ).register(registry)
        McpWaveNineWiring.registerDiagnosticAndEventTools(
            registry,
            McpDiagnosticsTools(diagnosticsSource),
            McpEventTools(broker, diagnosticsSource),
        )
        val settingsBackend = FakeSettingsBackend()
        McpControlTools(
            updateFacade = McpUpdateFacade(
                checkNow = { _, checkedAt -> UpdateCheckOutcome.Latest(checkedAt) },
                currentInfo = { McpUpdateCurrentInfo("3.13.0", 12345L) },
                clock = { 1_700_000_000_000L },
            ),
            settingsBackend = settingsBackend,
            ioDispatcher = Dispatchers.Unconfined,
            actionIdProvider = { "act-test" },
        ).register(registry)
        importTools.register(registry)
        val prepareCalls = AtomicInteger(0)
        PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { prepareCalls.incrementAndGet() },
        ).register(registry)
        bridge.attach(packRegistry)
        server.onClose { lifecycle.closeAll() }
        val assembly = TestAssembly(
            server = server,
            authState = authState,
            builtin = builtin,
            manager = manager,
            toolPermissions = toolPermissions,
            packRegistry = packRegistry,
            sender = sender,
            broker = broker,
            importStore = importStore,
            importTools = importTools,
            importManager = importManager,
            lifecycle = lifecycle,
            diagnosticsSource = diagnosticsSource,
            registry = registry,
            bridge = bridge,
            settingsBackend = settingsBackend,
            prepareAuthorizationCalls = prepareCalls,
            now = now,
        )
        opened += assembly
        return assembly
    }

    private class TestAssemblyDefaults(
        val authState: McpAuthState,
        val builtin: McpBuiltinPermissionStore,
    )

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

    private class CloseableTransport : Transport {
        private var closeBlock: (() -> Unit)? = null

        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() {
            closeBlock?.invoke()
        }

        override fun onClose(block: () -> Unit) {
            closeBlock = block
        }

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
    }

    private suspend fun newConnection(
        server: Server,
        transport: Transport = CloseableTransport(),
    ): ClientConnection {
        val session = server.createSession(transport)
        return server.clientConnection(session.sessionId)
    }

    private suspend fun callTool(
        server: Server,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject = buildJsonObject { },
        meta: JsonObject? = null,
    ): CallToolResult {
        val handler = server.tools.getValue(name).handler
        return handler(
            connection,
            CallToolRequest(
                CallToolRequestParams(
                    name = name,
                    arguments = arguments,
                    meta = meta?.let { RequestMeta(it) },
                ),
            ),
        )
    }

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            buildJsonObject {
                put("authenticated", true)
                put("tokenGeneration", generation)
            },
        )
    }

    private fun CallToolResult.code(): String =
        structuredContent!!.getValue("code").jsonPrimitive.content

    private fun CallToolResult.data(): JsonObject =
        structuredContent!!.getValue("data").jsonObject

    private fun CallToolResult.messageText(): String =
        structuredContent!!.getValue("message").jsonPrimitive.content

    private fun descriptorJson(descriptor: McpToolDescriptor): JsonObject {
        val tool = descriptor.toTool()
        return buildJsonObject {
            put("name", tool.name)
            put(
                "inputSchema",
                buildJsonObject {
                    tool.inputSchema.properties?.let { put("properties", it) }
                    tool.inputSchema.required?.let { required ->
                        put(
                            "required",
                            buildJsonArray { required.forEach { add(JsonPrimitive(it)) } },
                        )
                    }
                    put("type", tool.inputSchema.type)
                },
            )
            put("description", tool.description)
            put(
                "annotations",
                buildJsonObject {
                    val annotations = tool.annotations
                    if (annotations != null) {
                        annotations.title?.let { put("title", it) }
                        annotations.readOnlyHint?.let { put("readOnlyHint", it) }
                        annotations.destructiveHint?.let { put("destructiveHint", it) }
                        annotations.idempotentHint?.let { put("idempotentHint", it) }
                        annotations.openWorldHint?.let { put("openWorldHint", it) }
                    }
                },
            )
        }
    }

    private fun testResource(path: String): String {
        val stream = requireNotNull(javaClass.getResourceAsStream("/$path")) {
            "Missing test resource: $path"
        }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun projectFile(path: String): String {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(8) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate.readText(Charsets.UTF_8)
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }

    // ------------------------------------------------------------------
    // 1. 50 static tools + dynamic pack bridge
    // ------------------------------------------------------------------

    @Test
    fun fullStaticAssemblyExposesFiftyToolsPlusDynamicPackTool() = runBlocking {
        val assembly = newAssembly()
        try {
            val staticNames = assembly.registry.descriptors()
                .filter { it.owner == McpToolOwner.HOST }
                .map { it.name }
            val expectedStatic = LinkedHashSet<String>().apply {
                addAll(HostMcpToolNames.BUILTIN)
                addAll(HostMcpToolNames.PACK_MANAGEMENT)
                addAll(HostMcpToolNames.WAVE_NINE)
            }
            assertEquals(50, expectedStatic.size)
            assertEquals(26, HostMcpToolNames.BUILTIN.size + HostMcpToolNames.PACK_MANAGEMENT.size)
            assertEquals(24, HostMcpToolNames.WAVE_NINE.size)
            assertEquals(50, staticNames.size)
            assertEquals(expectedStatic, staticNames.toSet())
            assertEquals(50, assembly.server.tools.keys.size)

            assembly.packRegistry.replaceAll(
                listOf(PackRegistration(PackFixtures.ref(), PackFixtures.manifest())),
            )
            assertTrue(assembly.server.tools.containsKey("demo_add"))
            assertEquals(51, assembly.server.tools.keys.size)
            assertEquals(McpToolOwner.PACK, assembly.registry.ownerOf("demo_add"))
            assertEquals(
                McpLayerPolicy.LEGACY,
                assembly.registry.descriptorFor("demo_add")!!.policy,
            )
            assertEquals(51, assembly.registry.descriptors().size)
            assertTrue(
                assembly.registry.descriptors()
                    .filter { it.owner == McpToolOwner.HOST }
                    .all { it.name in expectedStatic },
            )
            // Every wave-nine name is host-owned and case-insensitively reserved.
            HostMcpToolNames.WAVE_NINE.forEach { name ->
                assertEquals(name, McpToolOwner.HOST, assembly.registry.ownerOf(name))
                assertTrue(name, HostMcpToolNames.isReserved(name))
                assertTrue(name, HostMcpToolNames.isReserved(name.uppercase()))
                assertTrue(name, assembly.registry.isReservedName(name.uppercase()))
            }
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 2. 24 new descriptors: policy, annotations, strict schemas
    // ------------------------------------------------------------------

    @Test
    fun waveNineDescriptorsMatchNamesPoliciesAnnotationsAndStrictSchemas() = runBlocking {
        val assembly = newAssembly()
        try {
            val readNames = setOf(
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
            )
            val controlNames = setOf(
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
            )
            val executionNames = setOf("pack_call")
            assertEquals(24, readNames.size + controlNames.size + executionNames.size)
            assertEquals(
                HostMcpToolNames.WAVE_NINE,
                readNames + controlNames + executionNames,
            )
            assertEquals(HostMcpToolNames.READ_DIAGNOSTIC, readNames)
            assertEquals(HostMcpToolNames.CONTROL, controlNames)
            assertEquals(HostMcpToolNames.EXECUTION, executionNames)

            HostMcpToolNames.WAVE_NINE.forEach { name ->
                val descriptor = assembly.registry.descriptorFor(name)
                assertNotNull("missing wave-nine descriptor $name", descriptor)
                descriptor!!
                assertEquals(name, McpToolOwner.HOST, descriptor.owner)
                assertNull(name, descriptor.packRef)
                assertTrue(name, descriptor.description.isNotBlank())
                val annotations = descriptor.toolAnnotations
                assertNotNull("$name annotations", annotations)
                when (name) {
                    in readNames -> {
                        assertEquals(name, McpLayerPolicy.READ_DIAGNOSTIC, descriptor.policy)
                        assertEquals(name, true, annotations!!.readOnlyHint)
                        assertEquals(name, false, annotations.openWorldHint)
                    }

                    in controlNames -> {
                        assertEquals(name, McpLayerPolicy.CONTROL, descriptor.policy)
                        assertEquals(name, false, annotations!!.readOnlyHint)
                    }

                    in executionNames -> {
                        assertEquals(name, McpLayerPolicy.EXECUTION, descriptor.policy)
                        assertEquals(name, false, annotations!!.readOnlyHint)
                        assertEquals(name, true, annotations.openWorldHint)
                    }
                }
            }

            val expectedSchemas: Map<String, Pair<Set<String>, Set<String>>> = mapOf(
                "get_app_state" to (emptySet<String>() to emptySet()),
                "get_database_stats" to (setOf("limit", "offset") to emptySet()),
                "get_storage_stats" to (emptySet<String>() to emptySet()),
                "get_app_settings" to (setOf("limit", "offset") to emptySet()),
                "get_update_state" to (emptySet<String>() to emptySet()),
                "get_app_logs" to (setOf("limit") to emptySet()),
                "get_crash_logs" to (setOf("id", "limit") to emptySet()),
                "get_pack_events" to (setOf("id", "kind", "limit") to emptySet()),
                "get_read_aloud_state" to (emptySet<String>() to emptySet()),
                "get_mcp_permissions" to (setOf("id") to emptySet()),
                "subscribe_app_events" to
                    (setOf("topics", "packId", "after", "ttlSec") to setOf("topics")),
                "unsubscribe_app_events" to
                    (setOf("subscriptionId") to setOf("subscriptionId")),
                "get_app_events" to
                    (setOf("after", "topics", "packId", "limit") to emptySet()),
                "pack_call" to
                    (setOf("id", "command", "argJson", "timeoutMs") to setOf("id", "command")),
                "check_app_update" to (emptySet<String>() to emptySet()),
                "navigate_app" to
                    (setOf("destination", "bookUrl") to setOf("destination")),
                "set_app_setting" to
                    (setOf("key", "value", "expectedValue") to
                        setOf("key", "value", "expectedValue")),
                "control_app_service" to
                    (setOf("service", "action") to setOf("service", "action")),
                "control_read_aloud" to (setOf("action") to setOf("action")),
                "set_reading_progress" to
                    (setOf("bookUrl", "chapterIndex", "chapterPosition", "expected") to
                        setOf("bookUrl", "chapterIndex", "chapterPosition", "expected")),
                "set_mcp_tool_enabled" to
                    (setOf("scope", "tool", "id", "command", "enabled") to
                        setOf("scope", "enabled")),
                "pack_import_prepare" to
                    (setOf("source", "allowLanDevelopmentConfirmed") to setOf("source")),
                "pack_import_commit" to
                    (setOf(
                        "previewId",
                        "contentSha256",
                        "permissionHash",
                        "confirmTrust",
                        "confirmUpgrade",
                        "networkOpenApproved",
                        "toolPermissions",
                        "routePermissions",
                    ) to setOf(
                        "previewId",
                        "contentSha256",
                        "permissionHash",
                        "confirmTrust",
                        "confirmUpgrade",
                        "networkOpenApproved",
                        "toolPermissions",
                        "routePermissions",
                    )),
                "pack_import_discard" to
                    (setOf("previewId") to setOf("previewId")),
            )
            assertEquals(HostMcpToolNames.WAVE_NINE, expectedSchemas.keys)

            expectedSchemas.forEach { (name, expected) ->
                val descriptor = assembly.registry.descriptorFor(name)!!
                val schema = descriptor.inputSchema
                val properties = schema.properties
                assertNotNull("$name properties", properties)
                assertEquals(name, expected.first, properties!!.keys)
                assertEquals(name, expected.second, schema.required.orEmpty().toSet())
                properties.forEach { (propName, property) ->
                    val objectValue = property as JsonObject
                    assertTrue(
                        "$name.$propName must declare a JSON schema shape",
                        objectValue.containsKey("type") ||
                            objectValue.containsKey("anyOf") ||
                            objectValue.containsKey("enum"),
                    )
                }
            }
            val settingProps = assembly.registry.descriptorFor("set_app_setting")!!
                .inputSchema.properties!!
            listOf("value", "expectedValue").forEach { key ->
                val anyOf = settingProps.getValue(key).jsonObject.getValue("anyOf").jsonArray
                assertEquals(
                    listOf("boolean", "integer", "string"),
                    anyOf.map { it.jsonObject.getValue("type").jsonPrimitive.content },
                )
            }

            // Strict bounds/enums for the W1-B read-only descriptors.
            val dbProps = assembly.registry.descriptorFor("get_database_stats")!!
                .inputSchema.properties!!
            assertEquals("integer", dbProps.getValue("limit").jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals(1, dbProps.getValue("limit").jsonObject.getValue("minimum").jsonPrimitive.int)
            assertEquals(200, dbProps.getValue("limit").jsonObject.getValue("maximum").jsonPrimitive.int)
            assertEquals(0, dbProps.getValue("offset").jsonObject.getValue("minimum").jsonPrimitive.int)
            assertEquals(100_000, dbProps.getValue("offset").jsonObject.getValue("maximum").jsonPrimitive.int)

            val logsProps = assembly.registry.descriptorFor("get_app_logs")!!
                .inputSchema.properties!!
            assertEquals(100, logsProps.getValue("limit").jsonObject.getValue("maximum").jsonPrimitive.int)

            val crashProps = assembly.registry.descriptorFor("get_crash_logs")!!
                .inputSchema.properties!!
            assertEquals(128, crashProps.getValue("id").jsonObject.getValue("maxLength").jsonPrimitive.int)
            assertEquals(20, crashProps.getValue("limit").jsonObject.getValue("maximum").jsonPrimitive.int)

            val packEventProps = assembly.registry.descriptorFor("get_pack_events")!!
                .inputSchema.properties!!
            assertEquals(
                listOf("diagnostic", "network", "all"),
                packEventProps.getValue("kind").jsonObject.getValue("enum").jsonArray
                    .map { it.jsonPrimitive.content },
            )

            val subscribeProps = assembly.registry.descriptorFor("subscribe_app_events")!!
                .inputSchema.properties!!
            val topics = subscribeProps.getValue("topics").jsonObject
            assertEquals("array", topics.getValue("type").jsonPrimitive.content)
            assertEquals(1, topics.getValue("minItems").jsonPrimitive.int)
            assertEquals(4, topics.getValue("maxItems").jsonPrimitive.int)
            assertTrue(topics.getValue("uniqueItems").jsonPrimitive.boolean)
            assertEquals(
                listOf("app_log", "http", "crash", "pack"),
                topics.getValue("items").jsonObject.getValue("enum").jsonArray
                    .map { it.jsonPrimitive.content },
            )
            val ttl = subscribeProps.getValue("ttlSec").jsonObject
            assertEquals(5, ttl.getValue("minimum").jsonPrimitive.int)
            assertEquals(300, ttl.getValue("maximum").jsonPrimitive.int)

            val unsubscribeProps = assembly.registry.descriptorFor("unsubscribe_app_events")!!
                .inputSchema.properties!!
            assertEquals(
                64,
                unsubscribeProps.getValue("subscriptionId").jsonObject.getValue("maxLength")
                    .jsonPrimitive.int,
            )

            // Nested strict objects kept by W2-B / W2-C tool layers.
            val expectedProgress = assembly.registry.descriptorFor("set_reading_progress")!!
                .inputSchema.properties!!.getValue("expected").jsonObject
            assertEquals(false, expectedProgress.getValue("additionalProperties").jsonPrimitive.boolean)
            assertEquals(
                setOf("chapterIndex", "chapterPosition", "updatedAtEpochMs"),
                expectedProgress.getValue("properties").jsonObject.keys,
            )
            val commitProps = assembly.registry.descriptorFor("pack_import_commit")!!
                .inputSchema.properties!!
            assertEquals(
                "boolean",
                commitProps.getValue("toolPermissions").jsonObject
                    .getValue("additionalProperties").jsonObject
                    .getValue("type").jsonPrimitive.content,
            )
            val prepareProps = assembly.registry.descriptorFor("pack_import_prepare")!!
                .inputSchema.properties!!
            assertEquals(
                false,
                prepareProps.getValue("source").jsonObject
                    .getValue("additionalProperties").jsonPrimitive.boolean,
            )
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 3. Legacy 26 descriptors stay byte-identical to the frozen baseline
    // ------------------------------------------------------------------

    @Test
    fun old26DescriptorsInAssemblyMatchFrozenBaseline() {
        val baseline = Json.parseToJsonElement(
            testResource("mcp/old26-tools-descriptors.json"),
        ).jsonArray.map { it.jsonObject }
        assertEquals(26, baseline.size)
        val assembly = newAssembly()
        try {
            val oldNames = HostMcpToolNames.BUILTIN + HostMcpToolNames.PACK_MANAGEMENT
            assertEquals(26, oldNames.size)
            assertEquals(
                oldNames,
                baseline.map { it.getValue("name").jsonPrimitive.content }.toSet(),
            )
            val o7 = setOf("save_source", "delete_sources", "set_cookie", "clear_cookies")
            baseline.forEach { expected ->
                val name = expected.getValue("name").jsonPrimitive.content
                val descriptor = assembly.registry.descriptorFor(name)
                assertNotNull("missing legacy descriptor $name", descriptor)
                descriptor!!
                assertEquals("descriptor mismatch for $name", expected, descriptorJson(descriptor))
                assertEquals(name, McpToolOwner.HOST, descriptor.owner)
                assertNull(name, descriptor.packRef)
                assertEquals(
                    name,
                    if (name in o7) McpLayerPolicy.LEGACY_O7 else McpLayerPolicy.LEGACY,
                    descriptor.policy,
                )
            }
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 4. Dynamic packs cannot override the new host tools
    // ------------------------------------------------------------------

    @Test
    fun dynamicPackCannotOverrideNewHostToolsOrReservedNames() = runBlocking {
        val assembly = newAssembly()
        try {
            val packRef = PackFixtures.ref()
            listOf(
                "get_app_state",
                "GET_APP_STATE",
                "subscribe_app_events",
                "get_app_events",
                "pack_call",
                "set_mcp_tool_enabled",
                "pack_import_prepare",
            ).forEach { name ->
                val result = assembly.registry.installPackTool(
                    McpToolDescriptor(
                        name = name,
                        description = "pack override attempt",
                        inputSchema = ToolSchema(),
                        toolAnnotations = null,
                        owner = McpToolOwner.PACK,
                        policy = McpLayerPolicy.LEGACY,
                        packRef = packRef,
                        handler = { PackMcpJson.success(JsonObject(emptyMap())) },
                    ),
                )
                assertTrue("$name must be rejected", result is McpPackInstallResult.Rejected)
            }
            assertFalse(assembly.registry.removePackTool("get_app_state", packRef.id))
            assertFalse(assembly.registry.removePackTool("pack_call", packRef.id))
            assertEquals(McpToolOwner.HOST, assembly.registry.ownerOf("get_app_state"))
            assertEquals(McpToolOwner.HOST, assembly.registry.ownerOf("pack_call"))
            assertTrue(assembly.server.tools.containsKey("get_app_state"))
            assertTrue(assembly.server.tools.containsKey("pack_call"))

            // Legitimate dynamic tools still register LEGACY through the same registry.
            assembly.packRegistry.replaceAll(
                listOf(PackRegistration(packRef, PackFixtures.manifest())),
            )
            assertEquals(McpToolOwner.PACK, assembly.registry.ownerOf("demo_add"))
            assertEquals(McpLayerPolicy.LEGACY, assembly.registry.descriptorFor("demo_add")!!.policy)
            assembly.packRegistry.replaceAll(emptyList())
            assertNull(assembly.registry.ownerOf("demo_add"))
            assertEquals(50, assembly.registry.descriptors().size)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 5. pack_call: EXECUTION gate + real MCP command chain
    // ------------------------------------------------------------------

    @Test
    fun packCallExecutesThroughExecutionGateAndMcpCommandChain() = runBlocking {
        val assembly = newAssembly()
        try {
            val descriptor = assembly.registry.descriptorFor("pack_call")!!
            assertEquals(McpLayerPolicy.EXECUTION, descriptor.policy)
            assertEquals(McpToolOwner.HOST, descriptor.owner)
            assertEquals(false, descriptor.toolAnnotations?.readOnlyHint)
            assertEquals(true, descriptor.toolAnnotations?.openWorldHint)

            val connection = newConnection(assembly.server)
            val args = buildJsonObject {
                put("id", "demo.pack")
                put("command", "add")
            }

            val locked = callTool(assembly.server, connection, "pack_call", args, null)
            assertEquals("CONTROL_LAYER_LOCKED", locked.code())
            assertTrue(locked.isError == true)
            assertNull(assembly.manager.lastInvocation)
            assertEquals(0, assembly.prepareAuthorizationCalls.get())

            val stale = callTool(assembly.server, connection, "pack_call", args, markerMeta(6L))
            assertEquals("CONTROL_LAYER_LOCKED", stale.code())
            assertNull(assembly.manager.lastInvocation)

            val ok = callTool(assembly.server, connection, "pack_call", args, markerMeta(7L))
            assertFalse(ok.isError == true)
            assertEquals("OK", ok.code())
            assertEquals(1, assembly.prepareAuthorizationCalls.get())
            val invocation = assembly.manager.lastInvocation!!
            assertEquals(PackFixtures.ref(), invocation.expectedRef)
            val entry = invocation.entry as PackEntryPoint.McpCommand
            assertEquals("add", entry.name)
            assertEquals(PackCaller.Mcp(connection.sessionId), invocation.caller)
            assertEquals("", invocation.argJson)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 6. D-01 request auth gate covers every new C/E tool
    // ------------------------------------------------------------------

    @Test
    fun requestAuthGateGuardsAllNewControlAndExecutionTools() = runBlocking {
        val assembly = newAssembly(required = true, token = "secret", generation = 7L)
        try {
            val connection = newConnection(assembly.server)
            val guarded: Map<String, JsonObject> = mapOf(
                "set_mcp_tool_enabled" to buildJsonObject { },
                "pack_import_prepare" to buildJsonObject { },
                "pack_import_commit" to buildJsonObject { },
                "pack_import_discard" to buildJsonObject { },
                "check_app_update" to buildJsonObject { put("unexpected", 1) },
                "navigate_app" to buildJsonObject { },
                "set_app_setting" to buildJsonObject { },
                "control_app_service" to buildJsonObject { },
                "control_read_aloud" to buildJsonObject { },
                "set_reading_progress" to buildJsonObject { },
                "pack_call" to buildJsonObject { },
            )
            assertEquals(HostMcpToolNames.CONTROL + HostMcpToolNames.EXECUTION, guarded.keys)

            guarded.forEach { (name, args) ->
                listOf(null, markerMeta(6L)).forEach { meta ->
                    val locked = callTool(assembly.server, connection, name, args, meta)
                    assertEquals(name, true, locked.isError == true)
                    assertEquals(name, "CONTROL_LAYER_LOCKED", locked.code())
                    val data = locked.data()
                    assertEquals(name, 1, data.getValue("schemaVersion").jsonPrimitive.int)
                    assertEquals(
                        name,
                        McpLayer.TOKEN_PROTECTION_REQUIRED,
                        data.getValue("reason").jsonPrimitive.content,
                    )
                    assertEquals(
                        name,
                        McpLayer.CONTROL_GUIDANCE,
                        data.getValue("guidance").jsonPrimitive.content,
                    )
                    assertTrue(name, locked.messageText().isNotBlank())
                }
                val passed = callTool(assembly.server, connection, name, args, markerMeta(7L))
                assertTrue(
                    "$name must pass the auth gate and reach strict validation, got ${passed.code()}",
                    passed.code() != "CONTROL_LAYER_LOCKED",
                )
                assertEquals(name, "INVALID_REQUEST", passed.code())
            }

            // READ_DIAGNOSTIC tools stay reachable without the control marker.
            val permissions = callTool(
                assembly.server,
                connection,
                "get_mcp_permissions",
                buildJsonObject { },
                null,
            )
            assertEquals("OK", permissions.code())
            val appState = callTool(
                assembly.server,
                connection,
                "get_app_state",
                buildJsonObject { },
                null,
            )
            assertEquals("OK", appState.code())
            val events = callTool(
                assembly.server,
                connection,
                "get_app_events",
                buildJsonObject { },
                null,
            )
            assertEquals("OK", events.code())
            assertTrue(events.data().getValue("events") is JsonArray)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 7. McpPermissionTools keeps the real host command-grant backend
    // ------------------------------------------------------------------

    @Test
    fun mcpPermissionToolsUsesRealHostCommandGrantBackend() = runBlocking {
        val root = temp.newFolder("permission-backend")
        val packsRoot = File(root, "packs")
        val hostDir = File(packsRoot, ".host")
        val commandFile = File(hostDir, "command-grants.json")
        val toolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(commandFile)
        val info = PackFixtures.info(PackFixtures.manifest(toolName = "demo_write", isWrite = true))
        val manager = io.legado.app.help.pack.HostPackManager(
            FakePackManager(listOf(info)),
            toolStore,
            commandStore,
        )
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = manager,
            registry = PackRegistry(),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 3L))
        val builtin = McpBuiltinPermissionStore(File(root, "builtin.json"))
        val server = newServer()
        try {
            val registry = McpToolRegistry(
                host = SdkServerToolHost(server),
                authSnapshotProvider = { state.snapshot() },
                builtinPermissionsProvider = { builtin },
            )
            // Production defaults: managerProvider and packCommandGrants are
            // the real PackHost-backed HostPackCommandGrantAuthorizer.
            McpPermissionTools(
                authSnapshotProvider = { state.snapshot() },
                builtinPermissions = builtin,
            ).register(registry)
            val connection = newConnection(server)

            val before = callTool(server, connection, "get_mcp_permissions", buildJsonObject { })
            assertEquals("OK", before.code())
            val commandsBefore = before.data().getValue("packCommands").jsonArray
                .associateBy { it.jsonObject.getValue("command").jsonPrimitive.content }
            assertTrue("add" in commandsBefore)
            val add = commandsBefore.getValue("add").jsonObject
            assertEquals("write", add.getValue("effect").jsonPrimitive.content)
            assertEquals(
                listOf("demo_write"),
                add.getValue("requiredToolGrants").jsonArray.map { it.jsonPrimitive.content },
            )
            assertFalse(add.getValue("enabled").jsonPrimitive.boolean)
            assertFalse(commandFile.exists())

            val enableArgs = buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "add")
                put("enabled", true)
            }
            val lockedEnable = callTool(server, connection, "set_mcp_tool_enabled", enableArgs, null)
            assertEquals("CONTROL_LAYER_LOCKED", lockedEnable.code())

            val enabled = callTool(
                server,
                connection,
                "set_mcp_tool_enabled",
                enableArgs,
                markerMeta(3L),
            )
            assertEquals("OK", enabled.code())
            assertTrue(commandFile.isFile)
            val reloaded = PackCommandGrantStore(commandFile)
            reloaded.ensureLoaded()
            assertTrue(reloaded.isCommandGrantedSnapshot(info.ref, info.manifest, "add"))

            val after = callTool(server, connection, "get_mcp_permissions", buildJsonObject { })
            val addAfter = after.data().getValue("packCommands").jsonArray
                .map { it.jsonObject }
                .first { it.getValue("command").jsonPrimitive.content == "add" }
            assertTrue(addAfter.getValue("enabled").jsonPrimitive.boolean)

            val disableArgs = buildJsonObject {
                put("scope", "pack_command")
                put("id", "demo.pack")
                put("command", "add")
                put("enabled", false)
            }
            val disabled = callTool(
                server,
                connection,
                "set_mcp_tool_enabled",
                disableArgs,
                markerMeta(3L),
            )
            assertEquals("OK", disabled.code())
            val reloadedAgain = PackCommandGrantStore(commandFile)
            reloadedAgain.ensureLoaded()
            assertFalse(reloadedAgain.isCommandGrantedSnapshot(info.ref, info.manifest, "add"))
        } finally {
            runCatching { server.close() }
            PackHost.resetForTest()
        }
    }

    // ------------------------------------------------------------------
    // 8. No duplicate get_mcp_permissions; W1-B adapter stays unregistered
    // ------------------------------------------------------------------

    @Test
    fun diagnosticAndEventRegistrationContainsNoDuplicateOrUnwiredMcpPermissions() {
        val source = McpWaveNineWiring.createProductionDiagnosticsSource(
            legacyWriteEnabledProvider = { false },
            authProvider = { McpAuthState(true, false) },
            packEventReaderProvider = { null },
            appInfoProvider = { McpAppInfo("id", "v", 1L, 36) },
            lifecycleProvider = { LifecycleSnapshot(false, null, emptyList(), emptyList(), false, false) },
            taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
        )
        val diagnostics = McpDiagnosticsTools(source)
        val descriptors = McpWaveNineWiring.diagnosticDescriptors(diagnostics)
        assertEquals(
            listOf(
                "get_app_state",
                "get_database_stats",
                "get_storage_stats",
                "get_app_settings",
                "get_update_state",
                "get_app_logs",
                "get_crash_logs",
                "get_pack_events",
                "get_read_aloud_state",
            ),
            descriptors.map { it.name },
        )
        assertFalse(descriptors.any { it.name == "get_mcp_permissions" })
        assertEquals(McpWaveNineWiring.DIAGNOSTIC_TOOL_NAMES, descriptors.map { it.name })

        val assembly = newAssembly()
        try {
            val permissionsDescriptors = assembly.registry.descriptors()
                .filter { it.name == "get_mcp_permissions" }
            assertEquals(1, permissionsDescriptors.size)
            assertEquals(McpLayerPolicy.READ_DIAGNOSTIC, permissionsDescriptors[0].policy)
            assertEquals(
                setOf("id"),
                permissionsDescriptors[0].inputSchema.properties!!.keys,
            )
            val w1bNames = McpWaveNineWiring.DIAGNOSTIC_TOOL_NAMES +
                McpWaveNineWiring.EVENT_TOOL_NAMES
            assertEquals(12, w1bNames.size)
            val registeredNames = assembly.registry.descriptors().map { it.name }.toSet()
            assertEquals(12, w1bNames.count { it in registeredNames })
            assertTrue(
                w1bNames.all {
                    assembly.registry.descriptorFor(it)?.policy == McpLayerPolicy.READ_DIAGNOSTIC
                },
            )
            // Registering the same host name twice is rejected, not tolerated.
            val duplicateThrown = runCatching {
                McpPermissionTools(
                    authSnapshotProvider = { McpAuthSnapshot(true, "secret", 1L) },
                    builtinPermissions = assembly.builtin,
                    managerProvider = { assembly.manager },
                ).register(assembly.registry)
            }.isFailure
            assertTrue("duplicate host registration must fail", duplicateThrown)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 9. Event tools share the broker and session lifecycle releases them
    // ------------------------------------------------------------------

    @Test
    fun eventToolsUseSharedBrokerAndSessionLifecycleReleasesOnClose() = runBlocking {
        val assembly = newAssembly()
        try {
            val transport = CloseableTransport()
            val connection = newConnection(assembly.server, transport)
            val sessionId = connection.sessionId

            val subscribed = callTool(
                assembly.server,
                connection,
                "subscribe_app_events",
                buildJsonObject {
                    put(
                        "topics",
                        buildJsonArray { add(JsonPrimitive("app_log")) },
                    )
                    put("ttlSec", 60)
                },
            )
            assertEquals("OK", subscribed.code())
            val subscriptionId = subscribed.data().getValue("subscriptionId").jsonPrimitive.content
            assertTrue(subscriptionId.isNotBlank())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertTrue(sessionId in assembly.lifecycle.trackedSessionIds())

            // Session closes at the SDK level; the next tool call reconciles it.
            val session = assembly.server.sessions.getValue(sessionId)
            session.close()
            assertFalse(assembly.server.sessions.containsKey(sessionId))

            val other = newConnection(assembly.server)
            val permissions = callTool(
                assembly.server,
                other,
                "get_mcp_permissions",
                buildJsonObject { },
            )
            assertEquals("OK", permissions.code())
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertEquals(listOf(other.sessionId), assembly.lifecycle.trackedSessionIds())

            // Unsubscribe is session-scoped and releases the subscription again.
            val second = callTool(
                assembly.server,
                other,
                "subscribe_app_events",
                buildJsonObject { put("topics", buildJsonArray { add(JsonPrimitive("http")) }) },
            )
            assertEquals("OK", second.code())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            val unsubscribed = callTool(
                assembly.server,
                other,
                "unsubscribe_app_events",
                buildJsonObject {
                    put(
                        "subscriptionId",
                        second.data().getValue("subscriptionId").jsonPrimitive.content,
                    )
                },
            )
            assertEquals("OK", unsubscribed.code())
            assertTrue(unsubscribed.data().getValue("removed").jsonPrimitive.boolean)
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertTrue(assembly.sender.notices.isEmpty())

            // Explicit closeAll and server close also release all subscriptions.
            callTool(
                assembly.server,
                other,
                "subscribe_app_events",
                buildJsonObject { put("topics", buildJsonArray { add(JsonPrimitive("app_log")) }) },
            )
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            runBlocking { assembly.lifecycle.closeAllAndRelease() }
            assertEquals(0, assembly.broker.activeSubscriptionCount())

            callTool(
                assembly.server,
                other,
                "subscribe_app_events",
                buildJsonObject { put("topics", buildJsonArray { add(JsonPrimitive("app_log")) }) },
            )
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assembly.server.close()
            assertEquals(0, assembly.broker.activeSubscriptionCount())
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 10. One import tools instance / preview store shared by three tools
    // ------------------------------------------------------------------

    @Test
    fun importToolsShareOnePreviewStoreAndReleaseOnSessionEnd() = runBlocking {
        val assembly = newAssembly()
        try {
            val connection = newConnection(assembly.server)
            val sessionId = connection.sessionId
            assembly.importManager.manifestProvider = { _, _, _ -> importSimpleManifest("demo.simple") }
            assembly.importManager.contentShaProvider = { "c".repeat(64) }

            val prepared = callTool(
                assembly.server,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(1, 2, 3), fileName = "demo.pack.zip"),
                markerMeta(7L),
            )
            assertEquals("OK", prepared.code())
            val previewId = prepared.data().getValue("previewId").jsonPrimitive.content
            assertEquals(1, assembly.importStore.sessionActiveCount(sessionId))
            assertEquals(1, assembly.importStore.activeCount())

            val discarded = callTool(
                assembly.server,
                connection,
                "pack_import_discard",
                discardArguments(previewId),
                markerMeta(7L),
            )
            assertEquals("OK", discarded.code())
            assertTrue(discarded.data().getValue("discarded").jsonPrimitive.boolean)
            assertEquals(0, assembly.importStore.sessionActiveCount(sessionId))
            assertTrue(assembly.importManager.discardCalls.isNotEmpty())

            val discardedAgain = callTool(
                assembly.server,
                connection,
                "pack_import_discard",
                discardArguments(previewId),
                markerMeta(7L),
            )
            assertEquals("OK", discardedAgain.code())
            assertFalse(discardedAgain.data().getValue("discarded").jsonPrimitive.boolean)

            // A pending preview is released when the session ends.
            val preparedAgain = callTool(
                assembly.server,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(4, 5, 6), fileName = "demo.pack.zip"),
                markerMeta(7L),
            )
            assertEquals("OK", preparedAgain.code())
            assertEquals(1, assembly.importStore.sessionActiveCount(sessionId))
            val discardsBefore = assembly.importManager.discardCalls.size
            runBlocking { assembly.lifecycle.closeSessionAndRelease(sessionId) }
            assertEquals(0, assembly.importStore.sessionActiveCount(sessionId))
            assertEquals(discardsBefore + 1, assembly.importManager.discardCalls.size)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 11. Unresolved manager: null counts + limitation, never constructed
    // ------------------------------------------------------------------

    @Test
    fun readOnlyPackToolsDoNotResolveManagerAndReportNullCounts() = runBlocking {
        val root = temp.newFolder("no-manager")
        val packsRoot = File(root, "packs")
        val toolStore = PackToolPermissionStore(File(root, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(File(root, "command-grants.json"))
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = null,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        assertNull(PackHost.diagnosticsReader())
        assertNull(PackHost.eventReader())
        val auth = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 5L))
        val builtin = McpBuiltinPermissionStore(File(root, "builtin.json"))
        val server = newServer()
        try {
            val registry = McpToolRegistry(
                host = SdkServerToolHost(server),
                authSnapshotProvider = { auth.snapshot() },
                builtinPermissionsProvider = { builtin },
            )
            val source = McpWaveNineWiring.createProductionDiagnosticsSource(
                legacyWriteEnabledProvider = { tool -> builtin.isEnabled(tool) },
                authProvider = { McpAuthState(true, false) },
                appInfoProvider = { McpAppInfo("io.legado.ryz", "3.13.0", 12345L, 36) },
                lifecycleProvider = {
                    LifecycleSnapshot(true, "MainActivity", emptyList(), emptyList(), false, false)
                },
                taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
                wallClock = { 1_700_000_000_000L },
                processEpoch = "epoch-no-manager",
            )
            McpWaveNineWiring.registerDiagnosticAndEventTools(
                registry,
                McpDiagnosticsTools(source),
                McpEventTools(
                    McpEventBroker(
                        sender = CountingEventSender(),
                        sessionPresent = { false },
                        expireScheduler = false,
                    ),
                    source,
                ),
            )
            McpPermissionTools(
                authSnapshotProvider = { auth.snapshot() },
                builtinPermissions = builtin,
            ).register(registry)
            val connection = newConnection(server)

            val packEvents = callTool(server, connection, "get_pack_events", buildJsonObject { })
            assertEquals("DIAGNOSTICS_UNAVAILABLE", packEvents.code())
            assertNull(PackHost.diagnosticsReader())
            assertNull(PackHost.eventReader())
            assertFalse(PackHost.mayHaveInstalledPacks())

            val appState = callTool(server, connection, "get_app_state", buildJsonObject { })
            assertEquals("OK", appState.code())
            val packs = appState.data().getValue("packs").jsonObject
            assertTrue(packs.getValue("installedCount") is JsonNull)
            assertTrue(packs.getValue("enabledCount") is JsonNull)
            assertTrue(packs.getValue("loadedCount") is JsonNull)
            val limitations = appState.data().getValue("limitations").jsonArray
                .map { it.jsonPrimitive.content }
            assertTrue(limitations.any { it.contains("包管理器未解析") })
            assertNull(PackHost.diagnosticsReader())

            val permissions = callTool(server, connection, "get_mcp_permissions", buildJsonObject { })
            assertEquals("DIAGNOSTICS_UNAVAILABLE", permissions.code())
            assertNull(PackHost.diagnosticsReader())
            assertNull(PackHost.eventReader())
        } finally {
            runCatching { server.close() }
            PackHost.resetForTest()
        }
    }

    // ------------------------------------------------------------------
    // 12. Pack event feed adapts the resolved reader and validates ids
    // ------------------------------------------------------------------

    private class EventFeedPackManager(
        private val delegate: FakePackManager,
        private val events: List<DiagnosticEvent>,
        private val knownPackIds: Set<String>,
    ) : PackManager by delegate, PackEventReader {
        override fun readEvents(id: PackId?, limit: Int): List<DiagnosticEvent> {
            if (limit <= 0) return emptyList()
            val matching = if (id == null) events else events.filter { it.packRef?.id == id }
            return matching.takeLast(limit)
        }

        override fun hasPack(id: PackId): Boolean = id.value in knownPackIds
    }

    @Test
    fun packEventsAdapterReadsResolvedEventReaderAndValidatesPackId() = runBlocking {
        val root = temp.newFolder("event-reader")
        val packsRoot = File(root, "packs")
        val toolStore = PackToolPermissionStore(File(root, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(File(root, "command-grants.json"))
        val info: PackInfo = PackFixtures.info()
        val event = DiagnosticEvent(
            timestampEpochMs = 1_700_000_000_123L,
            level = PackLogLevel.INFO,
            message = "pack call finished",
            packRef = info.ref,
            requestId = "req-1",
            path = "mcpTools.demo_add",
        )
        val readerManager = EventFeedPackManager(
            FakePackManager(listOf(info)),
            listOf(event),
            setOf(info.ref.id.value),
        )
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = readerManager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = toolStore,
            commandGrants = commandStore,
        )
        val reader = PackHost.eventReader()
        assertNotNull(reader)
        val feed = McpWaveNineWiring.adaptPackEventFeed(reader!!)
        assertTrue(feed.exists("demo.pack"))
        assertFalse(feed.exists("bad id!"))
        assertFalse(feed.exists("missing.pack"))
        assertEquals(1, feed.snapshot("demo.pack", 10).size)
        assertEquals(1, feed.snapshot(null, 10).size)
        assertTrue(feed.snapshot("bad id!", 10).isEmpty())
        assertTrue(feed.snapshot("demo.pack", 0).isEmpty())

        val server = newServer()
        try {
            val registry = McpToolRegistry(
                host = SdkServerToolHost(server),
                builtinPermissionsProvider = {
                    McpBuiltinPermissionStore(File(root, "builtin-unused.json"))
                },
            )
            val source = McpWaveNineWiring.createProductionDiagnosticsSource(
                legacyWriteEnabledProvider = { false },
                authProvider = { McpAuthState(true, false) },
                appInfoProvider = { McpAppInfo("io.legado.ryz", "3.13.0", 12345L, 36) },
                lifecycleProvider = {
                    LifecycleSnapshot(true, "MainActivity", emptyList(), emptyList(), false, false)
                },
                taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
                wallClock = { 1_700_000_000_000L },
                processEpoch = "epoch-events",
            )
            McpWaveNineWiring.registerDiagnosticAndEventTools(
                registry,
                McpDiagnosticsTools(source),
                McpEventTools(
                    McpEventBroker(
                        sender = CountingEventSender(),
                        sessionPresent = { false },
                        expireScheduler = false,
                    ),
                    source,
                ),
            )
            val connection = newConnection(server)
            val listed = callTool(
                server,
                connection,
                "get_pack_events",
                buildJsonObject {
                    put("id", "demo.pack")
                    put("limit", 10)
                },
            )
            assertEquals("OK", listed.code())
            val events = listed.data().getValue("events").jsonArray
            assertEquals(1, events.size)
            val item = events[0].jsonObject
            assertEquals("demo.pack", item.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content)
            assertEquals("pack call finished", item.getValue("message").jsonPrimitive.content)

            val missing = callTool(
                server,
                connection,
                "get_pack_events",
                buildJsonObject { put("id", "missing.pack") },
            )
            assertEquals("PACK_NOT_FOUND", missing.code())
        } finally {
            runCatching { server.close() }
            PackHost.resetForTest()
        }
    }

    // ------------------------------------------------------------------
    // 13. D-02 boundary + nativeLoadMode placeholder behavior
    // ------------------------------------------------------------------

    @Test
    fun setAppSettingPreservesD02BoundaryAndNativeLoadModePlaceholder() = runBlocking {
        val assembly = newAssembly()
        try {
            val connection = newConnection(assembly.server)
            val pendingRef = PackFixtures.ref()
            assembly.settingsBackend.pending = listOf(
                McpPendingRestartPack(pendingRef, "process_restart"),
            )

            suspend fun set(key: String, value: String, expected: String) = callTool(
                assembly.server,
                connection,
                "set_app_setting",
                buildJsonObject {
                    put("key", key)
                    put("value", Json.parseToJsonElement(value))
                    put("expectedValue", Json.parseToJsonElement(expected))
                },
                markerMeta(7L),
            )

            listOf(
                Triple("token", "\"x\"", "\"x\""),
                Triple("jsSourceApiTokenRequired", "true", "false"),
                Triple("recordHttpLog", "\"true\"", "false"),
                Triple("mcpIdleTimeoutMinutes", "1441", "0"),
                Triple("nativeLoadMode", "\"AUTO\"", "\"auto\""),
                Triple("nativeLoadMode", "\"force_memfd_typo\"", "\"auto\""),
            ).forEach { (key, value, expected) ->
                val rejected = set(key, value, expected)
                assertEquals("$key/$value must be rejected", "INVALID_REQUEST", rejected.code())
                assertTrue(rejected.isError == true)
            }
            assertEquals(0, assembly.settingsBackend.pendingCalls)
            assertFalse(assembly.settingsBackend.values.containsKey(McpAppSettingKey.NATIVE_LOAD_MODE))

            val native = callTool(
                assembly.server,
                connection,
                "set_app_setting",
                buildJsonObject {
                    put("key", "nativeLoadMode")
                    put("value", "force_file")
                    put("expectedValue", "auto")
                },
                markerMeta(7L),
            )
            assertEquals("OK", native.code())
            val nativeData = native.data()
            assertEquals("auto", nativeData.getValue("oldValue").jsonPrimitive.content)
            assertEquals("force_file", nativeData.getValue("newValue").jsonPrimitive.content)
            assertTrue(nativeData.getValue("changed").jsonPrimitive.boolean)
            val pending = nativeData.getValue("pendingRestartPacks").jsonArray
            assertEquals(1, pending.size)
            val entry = pending[0].jsonObject
            assertEquals("process_restart", entry.getValue("state").jsonPrimitive.content)
            assertEquals(
                "demo.pack",
                entry.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content,
            )
            assertFalse(
                "D-03 placeholder must not fabricate reloadable entries",
                pending.any { it.jsonObject.getValue("state").jsonPrimitive.content == "reloadable" },
            )
            assertEquals(1, assembly.settingsBackend.pendingCalls)

            val booleanSet = callTool(
                assembly.server,
                connection,
                "set_app_setting",
                buildJsonObject {
                    put("key", "recordHttpLog")
                    put("value", true)
                    put("expectedValue", false)
                },
                markerMeta(7L),
            )
            assertEquals("OK", booleanSet.code())
            assertFalse(booleanSet.data().containsKey("pendingRestartPacks"))
            assertEquals(1, assembly.settingsBackend.pendingCalls)

            val mismatch = callTool(
                assembly.server,
                connection,
                "set_app_setting",
                buildJsonObject {
                    put("key", "recordHttpLog")
                    put("value", true)
                    put("expectedValue", false)
                },
                markerMeta(7L),
            )
            assertEquals("PRECONDITION_FAILED", mismatch.code())
            assertEquals(
                McpSettingValue.Bool(true),
                assembly.settingsBackend.values[McpAppSettingKey.RECORD_HTTP_LOG],
            )
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 14. Service lifecycle hooks (static contract + behavioral release)
    // ------------------------------------------------------------------

    @Test
    fun serviceLifecycleHooksCloseBrokerAndReleaseImportSessions() = runBlocking {
        val service = projectFile("app/src/main/java/io/legado/app/service/McpService.kt")
        val create = service.indexOf("McpToolServer.create()")
        val configure = service.indexOf("configureMcp(")
        val activity = service.indexOf("trackMcpActivity()")
        val termination = service.indexOf("trackMcpSessionTermination {")
        assertTrue(create >= 0)
        assertTrue(configure >= 0)
        assertTrue(activity > configure)
        assertTrue(termination > activity)
        assertTrue(service.contains("McpToolServer.onSessionTerminated(sessionId)"))
        val stopEngine = service.indexOf("private fun stopEngine()")
        val stopEngineEnd = service.indexOf("private fun startIdleWatchdog()", stopEngine)
        assertTrue(stopEngine >= 0 && stopEngineEnd > stopEngine)
        assertTrue(
            service.substring(stopEngine, stopEngineEnd).contains("McpToolServer.onServiceStopped()"),
        )

        val tools = projectFile("app/src/main/java/io/legado/app/web/mcp/McpToolServer.kt")
        assertTrue(tools.contains("McpEventBroker("))
        assertTrue(tools.contains("McpServerEventSender(server)"))
        assertTrue(tools.contains("sessionPresent = { server.sessions.containsKey(it) }"))
        assertTrue(tools.contains("McpWaveNineWiring.registerDiagnosticAndEventTools("))
        assertTrue(tools.contains("McpControlTools().register(registry)"))
        assertTrue(tools.contains("importTools.register(registry)"))
        assertTrue(tools.contains("PackCommandBridge().register(registry)"))
        assertTrue(tools.contains("server.onClose { lifecycle.closeAll() }"))
        assertTrue(tools.contains("McpPermissionTools("))
        assertTrue(tools.contains("PackMcpBridge("))
        assertTrue(tools.contains("McpPackTools("))
        assertTrue(tools.contains("bridge.attach(PackHost.registry)"))
        assertTrue(tools.contains("PackHost.toolPermissions"))
        assertTrue(tools.contains("ServerCapabilities.Tools(listChanged = true)"))
        val attach = tools.indexOf("bridge.attach(PackHost.registry)")
        val admit = tools.indexOf("runCatching { PackHost.manager.list() }", attach)
        assertTrue("metadata admission stays the last startup step", admit > attach)
        assertEquals(1, Regex("""McpEventBroker\(""").findAll(tools).count())
        assertEquals(1, Regex("""McpPackImportTools\(""").findAll(tools).count())

        // Behavioral: closeAllAndRelease closes subscriptions and previews.
        val assembly = newAssembly()
        try {
            val connection = newConnection(assembly.server)
            callTool(
                assembly.server,
                connection,
                "subscribe_app_events",
                buildJsonObject { put("topics", buildJsonArray { add(JsonPrimitive("app_log")) }) },
            )
            assembly.importManager.manifestProvider = { _, _, _ ->
                importSimpleManifest("demo.simple")
            }
            assembly.importManager.contentShaProvider = { "c".repeat(64) }
            val prepared = callTool(
                assembly.server,
                connection,
                "pack_import_prepare",
                prepareBytesArguments(byteArrayOf(1), fileName = "demo.pack.zip"),
                markerMeta(7L),
            )
            assertEquals("OK", prepared.code())
            assertEquals(1, assembly.broker.activeSubscriptionCount())
            assertEquals(1, assembly.importStore.activeCount())
            val discardsBefore = assembly.importManager.discardCalls.size
            runBlocking { assembly.lifecycle.closeAllAndRelease() }
            assertEquals(0, assembly.broker.activeSubscriptionCount())
            assertEquals(0, assembly.importStore.activeCount())
            assertEquals(discardsBefore + 1, assembly.importManager.discardCalls.size)
        } finally {
            assembly.close()
        }
    }

    // ------------------------------------------------------------------
    // 15. DELETE /mcp termination observer for closeSession wiring
    // ------------------------------------------------------------------

    @Test
    fun trackMcpSessionTerminationReleasesOnlySuccessfulDeleteOnMcpPath() = testApplication {
        val closed = CopyOnWriteArrayList<String>()
        application {
            routing {
                delete(McpAccess.PATH) {
                    if (call.request.headers["X-Reject"] != null) {
                        call.respondText("no", status = HttpStatusCode.Unauthorized)
                    } else {
                        call.respondText("ok", status = HttpStatusCode.OK)
                    }
                }
                post("/other") { call.respondText("ok", status = HttpStatusCode.OK) }
            }
            trackMcpSessionTermination { sessionId -> closed.add(sessionId) }
        }

        val ok = client.request(McpAccess.PATH) {
            method = HttpMethod.Delete
            header(HttpHeaders.Host, "localhost")
            header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, "sess-1")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals(listOf("sess-1"), closed.toList())

        val rejected = client.request(McpAccess.PATH) {
            method = HttpMethod.Delete
            header(HttpHeaders.Host, "localhost")
            header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, "sess-2")
            header("X-Reject", "1")
        }
        assertEquals(HttpStatusCode.Unauthorized, rejected.status)
        assertEquals(listOf("sess-1"), closed.toList())

        val otherPath = client.request("/other") {
            method = HttpMethod.Post
            header(HttpHeaders.Host, "localhost")
            header(McpWaveNineWiring.MCP_SESSION_ID_HEADER, "sess-3")
        }
        assertEquals(HttpStatusCode.OK, otherPath.status)
        assertEquals(listOf("sess-1"), closed.toList())

        val noHeader = client.request(McpAccess.PATH) {
            method = HttpMethod.Delete
            header(HttpHeaders.Host, "localhost")
        }
        assertEquals(HttpStatusCode.OK, noHeader.status)
        assertEquals(listOf("sess-1"), closed.toList())
    }
}
