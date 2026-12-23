package io.legado.app.web.mcp

import io.legado.app.help.pack.PackDevFolderStager
import io.legado.app.help.pack.PackFixtures
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackHttpMethod
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.api.RouteSpec
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.ToolSpec
import io.legado.pack.api.UninstallReport
import io.legado.pack.api.VersionRange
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class PrepareRecord(
    val input: ByteArray,
    val hint: PackImportHint,
    val preview: ImportPreview,
)

internal data class CommitRecord(
    val token: String,
    val grant: PackGrant,
    val preview: ImportPreview?,
)

/**
 * Recording test double for the import facets of [PackManager]. It never
 * executes package code; prepare/commit/discard are scripted by the test.
 */
internal class RecordingImportManager(
    initialInfos: List<PackInfo> = emptyList(),
) : PackManager {

    val infos = LinkedHashMap<PackId, PackInfo>().apply {
        initialInfos.forEach { put(it.ref.id, it) }
    }
    val prepareCalls = CopyOnWriteArrayList<PrepareRecord>()
    val commitCalls = CopyOnWriteArrayList<CommitRecord>()
    val discardCalls = CopyOnWriteArrayList<String>()
    val uninstallCalls = CopyOnWriteArrayList<PackId>()

    var manifestProvider: (Int, ByteArray, PackImportHint) -> PackManifest = { _, _, _ ->
        error("manifestProvider not configured")
    }
    var contentShaProvider: (ByteArray) -> String = { "c".repeat(64) }
    var commitFailure: Exception? = null
    var discardFailure: Exception? = null
    var commitEntered: CountDownLatch? = null
    var commitRelease: CountDownLatch? = null
    var commitInfoFactory: ((PrepareRecord, PackGrant) -> PackInfo)? = null

    private val lock = Any()
    private val previewsByToken = LinkedHashMap<String, PrepareRecord>()
    private val tokenCounter = AtomicInteger(0)

    override suspend fun prepareImport(input: InputStream, hint: PackImportHint): ImportPreview {
        val bytes = input.readBytes()
        val callIndex = prepareCalls.size
        val manifest = manifestProvider(callIndex, bytes, hint)
        val token = "tok-${tokenCounter.incrementAndGet()}"
        val preview = ImportPreview(token, manifest, RevisionId.require(contentShaProvider(bytes)))
        val record = PrepareRecord(bytes, hint, preview)
        prepareCalls += record
        synchronized(lock) { previewsByToken[token] = record }
        return preview
    }

    override suspend fun commitImport(previewToken: String, grant: PackGrant): PackInfo {
        val record = synchronized(lock) { previewsByToken[previewToken] }
        commitCalls += CommitRecord(previewToken, grant, record?.preview)
        commitEntered?.countDown()
        commitRelease?.await(5, TimeUnit.SECONDS)
        commitFailure?.let { throw it }
        val prepared = record ?: throw PackException(
            PackDiagnostic(PackErrorCode.INVALID_REQUEST, "unknown import preview")
        )
        val info = commitInfoFactory?.invoke(prepared, grant)
            ?: importInfo(prepared.preview.manifest, prepared.preview.contentSha256.value)
        infos[info.ref.id] = info
        synchronized(lock) { previewsByToken.remove(previewToken) }
        return info
    }

    override suspend fun discardImport(previewToken: String) {
        discardCalls += previewToken
        discardFailure?.let { throw it }
        synchronized(lock) { previewsByToken.remove(previewToken) }
    }

    override suspend fun validateImport(
        input: InputStream,
        hint: PackImportHint,
    ): PackValidationReport = throw UnsupportedOperationException("not used")

    override suspend fun setEnabled(id: PackId, enabled: Boolean): PackResult =
        PackResult.ok("set-enabled", null, 0L)

    override suspend fun uninstall(id: PackId): UninstallReport {
        uninstallCalls += id
        val existed = infos.remove(id) != null
        return UninstallReport(
            packId = id,
            registrationRevoked = existed,
            residualPaths = emptyList(),
            loadedCodeStillResident = false,
            needsRestart = false,
        )
    }

    override suspend fun invoke(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult = throw UnsupportedOperationException("not used")

    override fun invokeBlocking(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult = throw UnsupportedOperationException("not used")

    override suspend fun invoke(invocation: PackInvocation): PackResult =
        throw UnsupportedOperationException("not used")

    override fun invokeBlocking(invocation: PackInvocation): PackResult =
        throw UnsupportedOperationException("not used")

    override suspend fun selfTest(id: PackId): SelfTestReport =
        throw UnsupportedOperationException("not used")

    override fun selfTestReport(id: PackId, runId: String?): SelfTestReport? = null

    override fun info(id: PackId): PackInfo? = infos[id]

    override fun list(): List<PackInfo> = infos.values.toList()
}

internal class ImportTestEnvironment(
    override val packsRoot: File,
) : PackHostEnvironment {

    val runtimeProviderCalls = AtomicInteger(0)

    override val platform = PackPlatform(
        sdkInt = 34,
        supportedAbis = setOf(NativeAbi.ARM64_V8A, NativeAbi.ARMEABI_V7A),
        pageSizeBytes = 4096,
    )
    override val frameworkPackLibVersion = PackLibVersion(1, 0, 0)
    override val defaultNativeLoadMode: NativeLoadMode = NativeLoadMode.FILE

    override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? {
        runtimeProviderCalls.incrementAndGet()
        return null
    }
}

internal fun importInfo(
    manifest: PackManifest,
    revision: String,
    epoch: Long = 1L,
    state: PackState = PackState.ENABLED,
): PackInfo = PackInfo(
    ref = PackRef(manifest.id, RevisionId.require(revision), epoch),
    manifest = manifest,
    state = state,
    installedAtEpochMs = 1L,
)

internal fun importTestManifest(
    id: String = "demo.import",
    version: String = "1.0.0",
    versionCode: Long = 1L,
    components: List<ComponentSpec> = listOf(ComponentSpec.Js("main", RelativePath.require("main.js"))),
    commands: List<CommandSpec> = listOf(
        CommandSpec("echo", "main", sourceExported = true),
        CommandSpec("route_echo", "main"),
    ),
    capabilities: Set<PackCapability> = setOf(
        PackCapability.SOURCE_COMMANDS,
        PackCapability.MCP_TOOLS,
        PackCapability.API_ROUTES,
    ),
    network: NetworkPolicy = NetworkPolicy.None,
    mcpTools: List<ToolSpec> = listOf(
        ToolSpec("demo_read", "echo", description = "demo read", inputSchema = PackFixtures.schema(), isWrite = false),
        ToolSpec("demo_write", "echo", description = "demo write", inputSchema = PackFixtures.schema(), isWrite = true),
    ),
    apiRoutes: List<RouteSpec> = listOf(RouteSpec("echo", PackHttpMethod.GET, "route_echo")),
): PackManifest = PackManifest(
    schemaVersion = 1,
    id = PackId.require(id),
    name = "Import Demo",
    version = version,
    versionCode = versionCode,
    packLib = VersionRange.ANY,
    components = components,
    commands = commands,
    description = "mcp import test",
    capabilities = capabilities,
    network = network,
    mcpTools = mcpTools,
    apiRoutes = apiRoutes,
)

internal fun importDexManifest(id: String = "demo.dex"): PackManifest = PackManifest(
    schemaVersion = 1,
    id = PackId.require(id),
    name = "Dex Demo",
    version = "1.0.0",
    versionCode = 1L,
    packLib = VersionRange.ANY,
    components = listOf(
        ComponentSpec.Dex("main", RelativePath.require("classes.dex"), "com.example.Main")
    ),
    commands = listOf(CommandSpec("hello", "main")),
)

internal fun importNativeManifest(id: String = "demo.native"): PackManifest = PackManifest(
    schemaVersion = 1,
    id = PackId.require(id),
    name = "Native Demo",
    version = "1.0.0",
    versionCode = 1L,
    packLib = VersionRange.ANY,
    components = listOf(
        ComponentSpec.Native("main", RelativePath.require("libmain.so"), NativeAbi.ARM64_V8A)
    ),
    commands = listOf(CommandSpec("hello", "main")),
)

internal fun importOpenNetworkManifest(id: String = "demo.open"): PackManifest = PackManifest(
    schemaVersion = 1,
    id = PackId.require(id),
    name = "Open Network Demo",
    version = "1.0.0",
    versionCode = 1L,
    packLib = VersionRange.ANY,
    components = listOf(ComponentSpec.Js("main", RelativePath.require("main.js"))),
    commands = listOf(CommandSpec("hello", "main", sourceExported = true)),
    capabilities = setOf(PackCapability.SOURCE_COMMANDS, PackCapability.HTTP),
    network = NetworkPolicy.Open("test"),
)

internal fun importSimpleManifest(id: String = "demo.simple"): PackManifest = PackManifest(
    schemaVersion = 1,
    id = PackId.require(id),
    name = "Simple Demo",
    version = "1.0.0",
    versionCode = 1L,
    packLib = VersionRange.ANY,
    components = listOf(ComponentSpec.Js("main", RelativePath.require("main.js"))),
    commands = listOf(CommandSpec("hello", "main", sourceExported = true)),
    capabilities = setOf(PackCapability.SOURCE_COMMANDS),
)

// ---------------------------------------------------------------------------
// Pack archive fixtures for real DefaultPackManager tests
// ---------------------------------------------------------------------------

internal fun packManifestJson(
    id: String,
    version: String = "1.0.0",
    versionCode: Long = 1L,
    componentJson: String = """{"id": "main", "type": "js", "entry": "main.js"}""",
    extraCommandsJson: String = "",
    extraFieldsJson: String = "",
    capabilitiesJson: String = """["SOURCE_COMMANDS"]""",
    networkJson: String? = null,
): String {
    val network = if (networkJson != null) """, "network": $networkJson""" else ""
    return """
        {
            "schemaVersion": 1,
            "id": "$id",
            "name": "Import Demo",
            "version": "$version",
            "versionCode": $versionCode,
            "packLib": ">=1.0.0 <2.0.0",
            "description": "mcp import test",
            "capabilities": $capabilitiesJson,
            "components": [$componentJson],
            "commands": [{"name": "hello", "component": "main", "source": true}$extraCommandsJson]$extraFieldsJson$network
        }
    """.trimIndent()
}

internal fun stagePackZip(
    workDir: File,
    manifestJson: String,
    body: String = "// js\n",
    extraFiles: Map<String, ByteArray> = emptyMap(),
    label: String = "pack",
): ByteArray {
    val root = File(workDir, "src-$label-${System.nanoTime()}").apply { mkdirs() }
    File(root, "pack.json").writeText(manifestJson)
    File(root, "main.js").writeText(body)
    extraFiles.forEach { (path, bytes) ->
        val target = File(root, path)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
    }
    val archive = File(workDir, "archive-$label-${System.nanoTime()}.zip")
    PackDevFolderStager.stageDirectory(root, archive)
    return archive.readBytes()
}

// ---------------------------------------------------------------------------
// Argument builders and small JSON helpers
// ---------------------------------------------------------------------------

internal fun base64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

internal fun sha256HexOf(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(digest.size * 2) {
        digest.forEach { byte ->
            val value = byte.toInt() and 0xff
            append("0123456789abcdef"[value ushr 4])
            append("0123456789abcdef"[value and 0x0f])
        }
    }
}

internal fun prepareBytesArguments(
    bytes: ByteArray,
    fileName: String = "demo.pack.zip",
    confirmed: Boolean? = null,
): JsonObject = buildJsonObject {
    put(
        "source",
        buildJsonObject {
            put("kind", "bytes")
            put("fileName", fileName)
            put("base64", base64Encode(bytes))
        },
    )
    confirmed?.let { put("allowLanDevelopmentConfirmed", it) }
}

internal fun prepareUrlArguments(
    url: String,
    sha256: String? = null,
    allowLanDevelopment: Boolean? = null,
    confirmed: Boolean? = null,
): JsonObject = buildJsonObject {
    put(
        "source",
        buildJsonObject {
            put("kind", "url")
            put("url", url)
            sha256?.let { put("sha256", it) }
            allowLanDevelopment?.let { put("allowLanDevelopment", it) }
        },
    )
    confirmed?.let { put("allowLanDevelopmentConfirmed", it) }
}

internal fun commitArguments(
    previewId: String,
    contentSha256: String,
    permissionHash: String,
    confirmTrust: Boolean = false,
    confirmUpgrade: Boolean = false,
    networkOpenApproved: Boolean = false,
    toolPermissions: Map<String, Boolean> = emptyMap(),
    routePermissions: Map<String, Boolean> = emptyMap(),
): JsonObject = buildJsonObject {
    put("previewId", previewId)
    put("contentSha256", contentSha256)
    put("permissionHash", permissionHash)
    put("confirmTrust", confirmTrust)
    put("confirmUpgrade", confirmUpgrade)
    put("networkOpenApproved", networkOpenApproved)
    put("toolPermissions", buildJsonObject { toolPermissions.forEach { (k, v) -> put(k, v) } })
    put("routePermissions", buildJsonObject { routePermissions.forEach { (k, v) -> put(k, v) } })
}

internal fun discardArguments(previewId: String): JsonObject = buildJsonObject {
    put("previewId", previewId)
}

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

internal fun JsonObject.bool(key: String): Boolean = getValue(key).jsonPrimitive.boolean

internal fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.long

internal fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

internal fun JsonObject.arr(key: String): JsonArray = getValue(key).jsonArray

internal fun JsonObject.isNull(key: String): Boolean = getValue(key) is JsonNull

internal fun JsonObject.stringList(key: String): List<String> =
    getValue(key).jsonArray.map { it.jsonPrimitive.content }

internal fun JsonObject.booleanMap(key: String): Map<String, Boolean> =
    getValue(key).jsonObject.mapValues { (_, v) -> v.jsonPrimitive.boolean }

internal fun importCode(result: CallToolResult): String =
    result.structuredContent!!.getValue("code").jsonPrimitive.content

internal fun importData(result: CallToolResult): JsonObject =
    result.structuredContent!!.getValue("data").jsonObject

internal fun CallToolResult.errorReason(): String = importData(this).str("reason")

internal fun CallToolResult.errorGuidance(): String? =
    (importData(this)["guidance"] as? JsonPrimitive)?.content

// ---------------------------------------------------------------------------
// Minimal MCP server/connection helpers for registry gate tests
// ---------------------------------------------------------------------------

internal class ImportRecordingToolHost : McpToolHost {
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

internal class ImportNoopTransport : Transport {
    override suspend fun start() = Unit

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

    override suspend fun close() = Unit

    override fun onClose(block: () -> Unit) = Unit

    override fun onError(block: (Throwable) -> Unit) = Unit

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
}

internal fun newImportTestServer(): Server = Server(
    serverInfo = Implementation(name = "import-test", version = "1"),
    options = ServerOptions(
        capabilities = ServerCapabilities(
            tools = ServerCapabilities.Tools(listChanged = true),
            resources = ServerCapabilities.Resources(),
            logging = ServerCapabilities.Logging,
        ),
    ),
)

internal suspend fun newImportTestConnection(server: Server): ClientConnection {
    val session = server.createSession(ImportNoopTransport())
    return server.clientConnection(session.sessionId)
}

internal suspend fun invokeHostTool(
    host: ImportRecordingToolHost,
    connection: ClientConnection,
    name: String,
    arguments: JsonObject?,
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

// ---------------------------------------------------------------------------
// Loopback HTTP server for real restricted-downloader URL tests
// ---------------------------------------------------------------------------

internal class ImportTestHttpServer(
    private val body: ByteArray,
) : AutoCloseable {

    val requestCount = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "mcp-import-test-http").apply { isDaemon = true }
    }

    init {
        Thread({ acceptLoop() }, "mcp-import-test-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    val port: Int get() = server.localPort
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private fun acceptLoop() {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                continue
            }
            executor.execute { serve(client) }
        }
    }

    private fun serve(client: Socket) {
        requestCount.incrementAndGet()
        client.use { socket ->
            try {
                val input = BufferedInputStream(socket.getInputStream())
                readLine(input)
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                val output = socket.getOutputStream()
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/zip\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.ISO_8859_1))
                output.write(body)
                output.flush()
            } catch (_: Throwable) {
                // Client aborted or malformed test request; the test asserts on requestCount.
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val value = input.read()
            if (value == -1) return if (line.isEmpty()) null else line.toString()
            if (value == '\n'.code) {
                if (line.isNotEmpty() && line.last() == '\r') {
                    line.setLength(line.length - 1)
                }
                return line.toString()
            }
            line.append(value.toChar())
        }
    }

    override fun close() {
        runCatching { server.close() }
        executor.shutdownNow()
    }
}
