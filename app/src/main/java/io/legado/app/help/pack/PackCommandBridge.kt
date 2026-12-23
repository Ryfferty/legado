package io.legado.app.help.pack

import io.legado.app.web.mcp.McpCommandGrantView
import io.legado.app.web.mcp.McpLayer
import io.legado.app.web.mcp.McpLayerPolicy
import io.legado.app.web.mcp.McpPackCommandGrantAuthorizer
import io.legado.app.web.mcp.PackMcpJson
import io.legado.app.web.mcp.McpToolDescriptor
import io.legado.app.web.mcp.McpToolOwner
import io.legado.app.web.mcp.McpToolRegistry
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackTimeoutException
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Production host authorization for MCP commands (`pack_call`).
 *
 * Lock-free and memory-only by construction: the manager calls this inside
 * its admission `stateLock` (and again on the worker before execution), so it
 * reads only the immutable snapshots published by [PackCommandGrantStore] and
 * [PackToolPermissionStore]. It never takes either store's IO lock, never
 * reads disk and never calls host configuration.
 *
 * Rules:
 *  * the command grant record must be present, bound to the current
 *    installation identity (id/revision/epoch/permissionHash/mapping digest)
 *    and not revoked; **and**
 *  * every write-tool alias mapped to this command must currently hold the
 *    host dynamic write grant from the published tool-permission snapshot.
 *
 * Read-only aliases are verified by the manager against the import grant.
 */
internal class HostPackCommandAuthority(
    private val commandGrants: PackCommandGrantStore,
    private val toolPermissions: PackToolPermissionStore,
) : PackMcpCommandAuthority {

    override fun isCommandGranted(
        ref: PackRef,
        manifest: PackManifest,
        command: String,
        clientId: String?,
    ): Boolean {
        if (!commandGrants.isCommandGrantedSnapshot(ref, manifest, command)) return false
        for (tool in manifest.mcpTools) {
            if (tool.command != command || !tool.isWrite) continue
            if (!toolPermissions.isWriteToolEnabledSnapshot(ref, manifest, tool.name)) {
                return false
            }
        }
        return true
    }
}

/**
 * Real backend for `McpPermissionTools`'s `pack_command` scope
 * (`get_mcp_permissions` view and `set_mcp_tool_enabled` persistence).
 * Uses only the already-resolved manager (never constructs one) and the
 * host-owned command grant store derived from the resolved packs root.
 */
internal class HostPackCommandGrantAuthorizer(
    private val managerProvider: () -> PackManager? = {
        runCatching { PackHost.diagnosticsReader() as? PackManager }.getOrNull()
    },
    private val storeProvider: () -> PackCommandGrantStore = { PackHost.commandGrants },
) : McpPackCommandGrantAuthorizer {

    override fun view(ref: PackRef, command: String): McpCommandGrantView {
        val manager = runCatching { managerProvider() }.getOrNull()
            ?: return McpCommandGrantView(false, "PACK_MANAGER_UNAVAILABLE")
        val info = runCatching { manager.info(ref.id) }.getOrNull()
        if (info == null || info.ref != ref) {
            return McpCommandGrantView(false, "PACK_REF_STALE")
        }
        val store = runCatching { storeProvider() }.getOrNull()
            ?: return McpCommandGrantView(false, "COMMAND_GRANT_STORE_UNAVAILABLE")
        val view = runCatching { store.view(ref, info.manifest, command) }.getOrNull()
            ?: return McpCommandGrantView(false, "COMMAND_GRANT_STORE_UNAVAILABLE")
        return McpCommandGrantView(enabled = view.enabled, reason = view.reason)
    }

    override fun setEnabled(packId: PackId, command: String, enabled: Boolean): Boolean {
        val manager = runCatching { managerProvider() }.getOrNull() ?: return false
        val info = runCatching { manager.info(packId) }.getOrNull() ?: return false
        if (info.manifest.commands.none { it.name == command }) return false
        val store = runCatching { storeProvider() }.getOrNull() ?: return false
        val updated = runCatching {
            store.setCommandEnabled(info.ref, info.manifest, command, enabled)
        }.getOrDefault(false)
        if (updated && !enabled) {
            // Store lock is already released; cooperatively cancel in-flight
            // MCP calls for this command via the resolved host manager.
            runCatching {
                (manager as? HostPackManager)?.cancelActiveMcpCommand(info.ref.id, command)
            }
        }
        return updated
    }
}

/**
 * `pack_call` MCP bridge (G2 generic pack command entry).
 *
 * Chain (frozen): `pack_call -> PackCommandBridge ->
 * PackInvocation(expectedRef = current info.ref, entry = McpCommand,
 * caller = Mcp(sessionId)) -> PackRuntimeInvocation(..., Direct) ->
 * HostPackManager.invokeRuntime -> DefaultPackManager.invokeRuntime -> admit
 * -> existing InvocationPlan / PackWorker / runPlan / deliver`.
 *
 * The bridge only validates the strict MCP input (before touching the
 * manager), snapshots the current `info.ref`, wires coroutine cancellation
 * and projects the result. It never constructs a Host caller + DirectCommand
 * pair, never falls back to the convenience overload without `expectedRef`,
 * never creates a thread pool/deadline/queue/epoch ledger, and always passes
 * `PackRuntimeNetwork.Direct` (no source proxy or most-recent Source network
 * context is consulted). Pre-admission failures use the new schema failure
 * envelope and never fabricate a manager `requestId`.
 */
internal class PackCommandBridge(
    private val managerProvider: () -> PackManager = { PackHost.manager },
    private val prepareAuthorization: () -> Unit = { PackHost.prepareCommandAuthorization() },
) {

    fun descriptor(): McpToolDescriptor = McpToolDescriptor(
        name = TOOL_NAME,
        description = "调用扩展包清单中声明的任意命令（通用包命令入口）。命令默认按写类处理并需宿主显式授权，" +
            "映射到写工具别名的命令还须全部写别名当前授权成立；" +
            "argJson 省略或空白转为空串，非空必须为严格 JSON（≤1048576 字符且≤1MiB UTF-8、深度≤64）；" +
            "timeoutMs 默认 10000，正整数，按执行策略封顶 30000；" +
            "不接受 sourceKey/url/proxy/network/caller/component/path/isWrite/readOnly 等字段。",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "扩展包 id（PackId 格式）")
                })
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "清单 commands 中声明的命令名")
                })
                put("argJson", buildJsonObject {
                    put("type", "string")
                    put("description", "可选：严格 JSON 参数串；省略或空白视为空串")
                })
                put("timeoutMs", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", MAX_TIMEOUT_MS)
                    put("description", "可选：调用超时毫秒；默认 10000，封顶 30000")
                })
            },
            required = listOf("id", "command"),
        ),
        toolAnnotations = ToolAnnotations(
            readOnlyHint = false,
            destructiveHint = true,
            idempotentHint = false,
            openWorldHint = true,
        ),
        owner = McpToolOwner.HOST,
        policy = McpLayerPolicy.EXECUTION,
        handler = { request -> runHandler(this, request) },
    )

    /** Convenience for the W3-A composition root; does not register on its own. */
    fun register(registry: McpToolRegistry) {
        registry.registerHost(descriptor())
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun runHandler(
        connection: ClientConnection,
        request: CallToolRequest,
    ): CallToolResult {
        val clientId = connection.sessionId
        val cancellation = CancellationSignal()
        val job = currentCoroutineContext()[Job]
        // onCancelling=true cancels the cooperative signal as soon as the
        // request coroutine starts cancelling, not only after the blocking
        // worker call returns; a disposed handler is then safe on normal exit.
        val handle = job?.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { cause ->
            if (cause is CancellationException) {
                cancellation.cancel("MCP request cancelled")
            }
        }
        return try {
            invokeCommand(request.arguments, clientId, cancellation)
        } finally {
            handle?.dispose()
        }
    }

    /**
     * Entry point exercised by the handler and JVM tests. Strict argument
     * validation happens first; manager-level errors keep the original
     * `PackResult` projection (`PackMcpJson.result`), pre-admission failures
     * use `McpLayer.failure` with `{schemaVersion:1,reason,guidance}`.
     */
    internal suspend fun invokeCommand(
        arguments: JsonObject?,
        clientId: String?,
        cancellation: CancellationSignal = CancellationSignal(),
    ): CallToolResult {
        val args = when (val parsed = parseArguments(arguments)) {
            is ParseResult.Invalid -> return invalid(parsed.message)
            is ParseResult.Ok -> parsed.args
        }
        val manager = try {
            managerProvider()
        } catch (error: Exception) {
            return internalFailure(error)
        }
        val info = try {
            manager.info(args.packId)
        } catch (error: Exception) {
            return internalFailure(error)
        } ?: return preAdmissionFailure(
            PackErrorCode.PACK_NOT_FOUND,
            "扩展包 ${args.packId.value} 未安装",
            guidance = null,
        )
        // Snapshot the current installation ref. Any upgrade/epoch change
        // between this snapshot and admission rejects the stale expectedRef
        // inside the manager instead of redirecting to a newer revision.
        val expectedRef = info.ref
        // Publish grant snapshots outside the manager admission lock (IO
        // under the stores' own locks). Load failures leave the snapshots
        // fail-closed so admission denies rather than falls back.
        runCatching { prepareAuthorization() }
        val invocation = PackInvocation(
            expectedRef = expectedRef,
            entry = PackEntryPoint.McpCommand(args.command),
            argJson = args.argJson,
            caller = PackCaller.Mcp(clientId),
            timeoutMs = args.timeoutMs,
            cancellation = cancellation,
        )
        return try {
            PackMcpJson.result(invokeThroughRuntime(manager, invocation))
        } catch (timeout: PackTimeoutException) {
            McpLayer.failure(
                code = PackErrorCode.TIMEOUT.wire,
                message = timeout.diagnostic.message,
                reason = PackErrorCode.TIMEOUT.wire,
                guidance = null,
            )
        } catch (cancelled: PackCancelledException) {
            McpLayer.failure(
                code = PackErrorCode.CANCELLED.wire,
                message = cancelled.diagnostic.message,
                reason = PackErrorCode.CANCELLED.wire,
                guidance = null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: PackException) {
            McpLayer.failure(
                code = failure.diagnostic.code.wire,
                message = failure.diagnostic.message,
                reason = failure.diagnostic.code.wire,
                guidance = null,
            )
        } catch (failure: Exception) {
            internalFailure(failure)
        }
    }

    private suspend fun invokeThroughRuntime(
        manager: PackManager,
        invocation: PackInvocation,
    ): PackResult {
        val runtime = manager as? PackRuntimeInvoker
        if (runtime != null) {
            return runtime.invokeRuntime(
                PackRuntimeInvocation(invocation, PackRuntimeNetwork.Direct),
            )
        }
        // Test doubles without the runtime interface may only use the
        // entry-aware invocation overload for Direct; the convenience
        // overloads without expectedRef are never used.
        return manager.invoke(invocation)
    }

    private fun internalFailure(error: Exception): CallToolResult = McpLayer.failure(
        code = PackErrorCode.INTERNAL.wire,
        message = error.localizedMessage?.takeIf { it.isNotBlank() } ?: "扩展包命令调用失败",
        reason = "INTERNAL",
        guidance = null,
    )

    private fun invalid(message: String): CallToolResult = McpLayer.failure(
        code = PackErrorCode.INVALID_REQUEST.wire,
        message = message,
        reason = "INVALID_REQUEST",
        guidance = null,
    )

    private fun preAdmissionFailure(
        code: PackErrorCode,
        message: String,
        guidance: String?,
    ): CallToolResult = McpLayer.failure(
        code = code.wire,
        message = message,
        reason = code.wire,
        guidance = guidance,
    )

    private sealed interface ParseResult {
        data class Ok(val args: ParsedArgs) : ParseResult
        data class Invalid(val message: String) : ParseResult
    }

    private data class ParsedArgs(
        val packId: PackId,
        val command: String,
        val argJson: String,
        val timeoutMs: Long,
    )

    private sealed interface ArgJsonResult {
        data class Ok(val value: String) : ArgJsonResult
        data class Invalid(val message: String) : ArgJsonResult
    }

    private sealed interface TimeoutResult {
        data class Ok(val value: Long) : TimeoutResult
        data class Invalid(val message: String) : TimeoutResult
    }

    private fun parseArguments(arguments: JsonObject?): ParseResult {
        if (arguments == null) return ParseResult.Invalid("缺少参数对象")
        val unknown = arguments.keys - ALLOWED_KEYS
        if (unknown.isNotEmpty()) {
            return ParseResult.Invalid("不允许的参数: ${unknown.sorted().joinToString(",")}")
        }
        val rawId = arguments.stringValue("id")
            ?: return ParseResult.Invalid("参数 id 必须为字符串")
        val packId = PackId.parse(rawId)
            ?: return ParseResult.Invalid("扩展包 id 格式无效")
        val rawCommand = arguments.stringValue("command")
            ?: return ParseResult.Invalid("参数 command 必须为字符串")
        if (!CommandSpec.isValidName(rawCommand)) {
            return ParseResult.Invalid("command 格式无效")
        }
        val argJson = when (val parsed = parseArgJson(arguments["argJson"])) {
            is ArgJsonResult.Invalid -> return ParseResult.Invalid(parsed.message)
            is ArgJsonResult.Ok -> parsed.value
        }
        val timeoutMs = when (val parsed = parseTimeoutMs(arguments["timeoutMs"])) {
            is TimeoutResult.Invalid -> return ParseResult.Invalid(parsed.message)
            is TimeoutResult.Ok -> parsed.value
        }
        return ParseResult.Ok(
            ParsedArgs(
                packId = packId,
                command = rawCommand,
                argJson = argJson,
                timeoutMs = timeoutMs,
            ),
        )
    }

    private fun JsonObject.stringValue(key: String): String? {
        val element = this[key] ?: return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        val content = primitive.content
        return content.takeIf { it.isNotEmpty() }
    }

    private fun parseArgJson(element: JsonElement?): ArgJsonResult {
        if (element == null) return ArgJsonResult.Ok("")
        if (element !is JsonPrimitive || !element.isString) {
            return ArgJsonResult.Invalid("参数 argJson 必须为字符串")
        }
        val raw = element.content
        if (raw.isBlank()) return ArgJsonResult.Ok("")
        if (raw.length > MAX_ARG_JSON_CHARS) {
            return ArgJsonResult.Invalid("argJson 超过 $MAX_ARG_JSON_CHARS 字符上限")
        }
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_ARG_JSON_BYTES) {
            return ArgJsonResult.Invalid("argJson 超过 1 MiB UTF-8 上限")
        }
        if (exceedsJsonDepth(raw, MAX_ARG_JSON_DEPTH)) {
            return ArgJsonResult.Invalid("argJson 嵌套深度超过 $MAX_ARG_JSON_DEPTH")
        }
        val parsed = try {
            Json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return ArgJsonResult.Invalid("argJson 必须是严格 JSON")
        }
        if (hasUnquotedLiteral(parsed)) {
            return ArgJsonResult.Invalid("argJson 必须是严格 JSON（禁止裸标识符）")
        }
        return ArgJsonResult.Ok(raw)
    }

    private fun parseTimeoutMs(element: JsonElement?): TimeoutResult {
        if (element == null) return TimeoutResult.Ok(DEFAULT_TIMEOUT_MS)
        val primitive = element as? JsonPrimitive
            ?: return TimeoutResult.Invalid("timeoutMs 必须为正整数")
        if (primitive.isString) return TimeoutResult.Invalid("timeoutMs 必须为正整数")
        val value = primitive.longOrNull
            ?: return TimeoutResult.Invalid("timeoutMs 必须为正整数")
        if (value <= 0L) return TimeoutResult.Invalid("timeoutMs 必须为正整数")
        return TimeoutResult.Ok(value.coerceAtMost(MAX_TIMEOUT_MS))
    }

    private fun hasUnquotedLiteral(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.values.any(::hasUnquotedLiteral)
        is JsonArray -> element.any(::hasUnquotedLiteral)
        is JsonPrimitive -> !element.isString && !STRICT_JSON_UNQUOTED.matches(element.content)
    }

    /**
     * Counts `{`/`[` container nesting outside JSON strings (root container
     * = depth 1, primitives = depth 0). Rejecting before parsing prevents
     * overly deep input from reaching the recursive JSON parser.
     */
    private fun exceedsJsonDepth(text: String, maxDepth: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > maxDepth) return true
                    }
                    '}', ']' -> if (depth > 0) depth--
                }
            }
        }
        return false
    }

    companion object {
        const val TOOL_NAME = "pack_call"
        /** Derived from the original [PackExecutionPolicy] defaults (10 s / 30 s cap). */
        val DEFAULT_TIMEOUT_MS: Long = PackExecutionPolicy().defaultTimeoutMs
        val MAX_TIMEOUT_MS: Long = PackExecutionPolicy().hardTimeoutMs
        const val MAX_ARG_JSON_CHARS = 1_048_576
        const val MAX_ARG_JSON_BYTES = 1_048_576
        const val MAX_ARG_JSON_DEPTH = 64
        val ALLOWED_KEYS: Set<String> = setOf("id", "command", "argJson", "timeoutMs")
    }
}
