package io.legado.app.web.mcp

import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackMcpSchema
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.app.utils.printOnDebug
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackTimeoutException
import io.legado.pack.api.ToolSpec
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistrationSink
import io.legado.pack.registry.PackRegistrationSnapshot
import io.legado.pack.registry.PackRegistry
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * SDK-backed [McpToolHost] used by the unified tool registry. Kept in this
 * file so the bridge and registry share the exact same add/remove entry.
 */
internal class SdkServerToolHost(
    private val server: Server,
) : McpToolHost {

    override fun addTool(
        tool: Tool,
        handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
    ) {
        server.addTool(tool, handler)
    }

    override fun removeTool(name: String): Boolean = server.removeTool(name)
}

/**
 * Projects the registry's pack tool declarations onto one live MCP [Server].
 *
 * The server is shared by every MCP session. With `tools.listChanged = true`
 * the SDK's own registry/notification service pushes
 * `notifications/tools/list_changed` to all currently connected sessions when
 * a tool is added or removed; no client refresh is required. Every handler
 * captures the [PackRegistration] it was registered for and the manager
 * re-checks that exact `PackRef`/epoch atomically before enqueueing, so a stale
 * closure cannot dispatch to a newer revision.
 *
 * Registration goes through [McpToolRegistry] so name ownership is checked in
 * one place: pack tools can never remove or overwrite host tools, and pack
 * tools stay LEGACY (isWrite grant check + entry-aware invocation unchanged).
 */
internal class PackMcpBridge(
    private val server: Server,
    private val managerProvider: () -> PackManager,
    private val permissions: PackToolPermissionStore,
    private val reservedNames: Set<String> = HostMcpToolNames.RESERVED,
    registry: McpToolRegistry? = null,
) : PackRegistrationSink, AutoCloseable {

    private data class DesiredTool(
        val registration: PackRegistration,
        val spec: ToolSpec,
        val schema: ToolSchema,
    )

    private data class InstalledTool(
        val registration: PackRegistration,
        val spec: ToolSpec,
        val schema: ToolSchema,
    )

    private val lock = Any()
    private val registry: McpToolRegistry = registry ?: McpToolRegistry(
        host = SdkServerToolHost(server),
        reservedNames = reservedNames,
    )
    private val reservedLower: Set<String> =
        reservedNames.map { it.lowercase(Locale.ROOT) }.toHashSet()
    private val installed = LinkedHashMap<String, InstalledTool>()
    private val warnings = LinkedHashMap<String, List<PackDiagnostic>>()
    private val knownPackIds = LinkedHashSet<PackId>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var registrationHandle: AutoCloseable? = null
    private var closed = false

    fun attach(registry: PackRegistry) {
        val handle = registry.attach(this)
        synchronized(lock) {
            registrationHandle?.close()
            registrationHandle = handle
            if (closed) {
                registrationHandle = null
                handle.close()
            }
        }
    }

    override fun onSnapshot(snapshot: PackRegistrationSnapshot) {
        synchronized(lock) {
            if (closed) return
            val desired = LinkedHashMap<String, DesiredTool>()
            val nextWarnings = LinkedHashMap<String, MutableList<PackDiagnostic>>()

            snapshot.registrations.values
                .sortedBy { it.ref.id.value }
                .forEach { registration ->
                    registration.manifest.mcpTools.forEach { spec ->
                        val packKey = registration.ref.id.value
                        when {
                            HostMcpToolNames.isReserved(spec.name) ||
                            spec.name.lowercase(Locale.ROOT) in reservedLower ||
                            registry.isHostOwned(spec.name) -> {
                                nextWarnings.add(
                                    packKey,
                                    PackDiagnostic(
                                        code = PackErrorCode.TOOL_CONFLICT,
                                        message = "tool '${spec.name}' is reserved by the host",
                                        path = "pack.$packKey.mcpTools.${spec.name}",
                                    ),
                                )
                            }

                            desired.keys.any { it.equals(spec.name, ignoreCase = true) } -> {
                                nextWarnings.add(
                                    packKey,
                                    PackDiagnostic(
                                        code = PackErrorCode.TOOL_CONFLICT,
                                        message = "tool '${spec.name}' is already provided by another pack",
                                        path = "pack.$packKey.mcpTools.${spec.name}",
                                    ),
                                )
                            }

                            else -> {
                                val schema = PackMcpSchema.toToolSchema(spec.inputSchema)
                                if (schema == null) {
                                    nextWarnings.add(
                                        packKey,
                                        PackDiagnostic(
                                            code = PackErrorCode.UNSUPPORTED,
                                            message = "tool '${spec.name}' input schema uses " +
                                                "top-level keywords the MCP SDK cannot represent: " +
                                                PackMcpSchema.unsupportedKeywords(spec.inputSchema)
                                                    .joinToString(", "),
                                            path = "pack.$packKey.mcpTools.${spec.name}.inputSchema",
                                            details = mapOf(
                                                "tool" to spec.name,
                                                "keywords" to PackMcpSchema
                                                    .unsupportedKeywords(spec.inputSchema)
                                                    .joinToString(","),
                                            ),
                                        ),
                                    )
                                } else {
                                    desired[spec.name] = DesiredTool(registration, spec, schema)
                                }
                            }
                        }
                    }
                }

            val toRemove = installed.filter { (name, current) ->
                val next = desired[name]
                next == null ||
                    next.registration.ref != current.registration.ref ||
                    next.spec != current.spec ||
                    next.schema != current.schema
            }
            toRemove.keys.toList().forEach { name ->
                removeInstalledLocked(name)
            }

            desired.forEach { (name, desiredTool) ->
                if (name !in installed) {
                    installLocked(name, desiredTool, nextWarnings)
                }
            }

            warnings.clear()
            nextWarnings.forEach { (packKey, diagnostics) ->
                warnings[packKey] = diagnostics.distinct()
            }

            val currentPackIds = snapshot.registrations.keys
            val disappeared = knownPackIds.filter { it !in currentPackIds }
            knownPackIds.clear()
            knownPackIds.addAll(currentPackIds)
            if (disappeared.isNotEmpty()) {
                // Disable/uninstall revokes host write grants as well as MCP
                // registrations. File IO runs on a worker after the registry
                // sink has returned.
                cleanupScope.launch {
                    disappeared.forEach { id ->
                        runCatching { permissions.removePack(id) }
                            .onFailure { it.printOnDebug() }
                    }
                }
            }
        }
    }

    fun warningsFor(id: PackId): List<PackDiagnostic> = synchronized(lock) {
        warnings[id.value].orEmpty()
    }

    fun warningsSnapshot(): Map<String, List<PackDiagnostic>> = synchronized(lock) {
        warnings.mapValues { it.value.toList() }
    }

    /**
     * Immediate revocation used by management operations. Epoch checks in the
     * manager remain the final authority; removing the MCP entry also makes
     * the tool disappear from `tools/list` right away.
     */
    fun revoke(id: PackId) {
        synchronized(lock) {
            installed.entries
                .filter { it.value.registration.ref.id == id }
                .map { it.key }
                .toList()
                .forEach(::removeInstalledLocked)
            warnings.remove(id.value)
        }
    }

    internal suspend fun invoke(
        registration: PackRegistration,
        spec: ToolSpec,
        argsJson: String,
        clientId: String?,
        cancellation: CancellationSignal = CancellationSignal(),
    ): CallToolResult {
        if (
            spec.isWrite &&
            !permissions.isWriteToolEnabled(registration.ref, registration.manifest, spec.name)
        ) {
            return PackMcpJson.error(
                code = PackErrorCode.PERMISSION_DENIED.wire,
                message = "写入工具 ${spec.name} 默认关闭，需先在管理页或显式授权中启用",
            )
        }
        return try {
            val result = managerProvider().invoke(
                PackInvocation(
                    expectedRef = registration.ref,
                    entry = PackEntryPoint.McpTool(spec.name),
                    argJson = argsJson,
                    caller = PackCaller.Mcp(clientId),
                    cancellation = cancellation,
                )
            )
            PackMcpJson.result(result)
        } catch (timeout: PackTimeoutException) {
            PackMcpJson.diagnostic(timeout.diagnostic)
        } catch (cancelled: PackCancelledException) {
            PackMcpJson.diagnostic(cancelled.diagnostic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: PackException) {
            PackMcpJson.diagnostic(failure.diagnostic)
        } catch (failure: Exception) {
            PackMcpJson.error(
                code = PackErrorCode.INTERNAL.wire,
                message = failure.localizedMessage ?: "扩展包工具调用失败",
            )
        }
    }

    override fun close() {
        val handle = synchronized(lock) {
            if (closed) return
            closed = true
            installed.keys.toList().forEach(::removeInstalledLocked)
            warnings.clear()
            knownPackIds.clear()
            cleanupScope.cancel()
            val current = registrationHandle
            registrationHandle = null
            current
        }
        handle?.close()
    }

    private suspend fun ClientConnection.handleTool(
        registration: PackRegistration,
        spec: ToolSpec,
        request: CallToolRequest,
    ): CallToolResult {
        val cancellation = CancellationSignal()
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancellation.cancel("MCP request cancelled")
            }
        }
        val progressToken = request.meta?.progressToken
        return try {
            // The pack runtime has no per-line progress events, so only call-level
            // progress is reported: start 1/2, finish 2/2. Without a progress
            // token the call emits no additional notifications, as before.
            if (progressToken != null) {
                McpToolServer.sendPackToolProgress(
                    connection = this,
                    line = "开始调用扩展包工具 ${spec.name}",
                    progress = 1,
                    progressToken = progressToken,
                    total = 2,
                )
            }
            val result = invoke(
                registration = registration,
                spec = spec,
                argsJson = request.arguments?.toString() ?: "{}",
                clientId = sessionId,
                cancellation = cancellation,
            )
            if (progressToken != null) {
                McpToolServer.sendPackToolProgress(
                    connection = this,
                    line = "扩展包工具 ${spec.name} 调用结束",
                    progress = 2,
                    progressToken = progressToken,
                    total = 2,
                )
            }
            result
        } finally {
            handle?.dispose()
        }
    }

    private fun installLocked(
        name: String,
        desired: DesiredTool,
        nextWarnings: MutableMap<String, MutableList<PackDiagnostic>>,
    ) {
        val packKey = desired.registration.ref.id.value
        val descriptor = descriptorFor(desired)
        when (val outcome = registry.installPackTool(descriptor)) {
            McpPackInstallResult.Installed -> {
                installed[name] = InstalledTool(
                    registration = desired.registration,
                    spec = desired.spec,
                    schema = desired.schema,
                )
            }

            is McpPackInstallResult.Rejected -> nextWarnings.add(
                packKey,
                PackDiagnostic(
                    code = PackErrorCode.TOOL_CONFLICT,
                    message = outcome.message,
                    path = "pack.$packKey.mcpTools.$name",
                ),
            )

            is McpPackInstallResult.Failed -> nextWarnings.add(
                packKey,
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "failed to register MCP tool '$name': ${outcome.message}",
                    path = "pack.$packKey.mcpTools.$name",
                ),
            )
        }
    }

    private fun descriptorFor(desired: DesiredTool): McpToolDescriptor {
        val registration = desired.registration
        val spec = desired.spec
        val name = spec.name
        return McpToolDescriptor(
            name = name,
            description = describe(desired),
            inputSchema = desired.schema,
            toolAnnotations = ToolAnnotations(
                readOnlyHint = !spec.isWrite,
                destructiveHint = spec.isWrite,
                idempotentHint = !spec.isWrite,
                openWorldHint = true,
            ),
            owner = McpToolOwner.PACK,
            policy = McpLayerPolicy.LEGACY,
            packRef = registration.ref,
            title = name,
            meta = buildJsonObject {
                put("io.legado.pack/id", registration.ref.id.value)
                put("io.legado.pack/revision", registration.ref.revision.value)
                put("io.legado.pack/epoch", registration.ref.epoch)
                put("io.legado.pack/tool", name)
                put("io.legado.pack/declaredWrite", spec.isWrite)
            },
            handler = { request ->
                handleTool(desired.registration, desired.spec, request)
            },
        )
    }

    private fun removeInstalledLocked(name: String) {
        val current = installed.remove(name) ?: return
        registry.removePackTool(name, current.registration.ref.id)
    }

    private fun describe(desired: DesiredTool): String {
        val description = desired.spec.description
            .ifBlank { "扩展包 ${desired.registration.manifest.name} 提供的工具" }
        val suffix = "（扩展包 ${desired.registration.ref.id.value}）"
        return (description + suffix).take(1024)
    }

    private fun MutableMap<String, MutableList<PackDiagnostic>>.add(
        packKey: String,
        diagnostic: PackDiagnostic,
    ) {
        getOrPut(packKey) { mutableListOf<PackDiagnostic>() } += diagnostic
    }
}
