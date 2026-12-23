package io.legado.app.web.mcp

import android.content.Context
import android.util.AttributeSet
import androidx.preference.SwitchPreferenceCompat
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.pack.HostPackCommandGrantAuthorizer
import io.legado.app.help.pack.PackHost
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackRef
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Read-only view of one pack command grant consumed by `get_mcp_permissions`.
 * Implemented by the pack command grant store (W2-A) and passed in by the
 * composition root.
 */
internal data class McpCommandGrantView(
    val enabled: Boolean,
    val reason: String? = null,
)

internal interface McpPackCommandGrantAuthorizer {
    fun view(ref: PackRef, command: String): McpCommandGrantView

    /** Persists one command grant; returns false on any storage failure. */
    fun setEnabled(pack: PackId, command: String, enabled: Boolean): Boolean
}

/**
 * Host MCP permission tools:
 * - `get_mcp_permissions` (READ_DIAGNOSTIC, read-only)
 * - `set_mcp_tool_enabled` (CONTROL, strong-token management entry)
 *
 * `set_mcp_tool_enabled` is gated by the CONTROL policy in the registry, so it
 * cannot unlock itself by toggling its own scope and cannot enable token
 * protection (unknown keys such as token fields are rejected). With global
 * protection disabled, UI-enabled legacy write tools still work as LEGACY
 * while this CONTROL tool answers CONTROL_LAYER_LOCKED.
 */
internal class McpPermissionTools(
    private val authSnapshotProvider: () -> McpAuthSnapshot = { AppConfig.mcpAuthSnapshot() },
    private val builtinPermissions: McpBuiltinPermissionStore? = null,
    private val managerProvider: () -> PackManager? = {
        runCatching { PackHost.diagnosticsReader() as? PackManager }.getOrNull()
    },
    private val packCommandGrants: McpPackCommandGrantAuthorizer? =
        HostPackCommandGrantAuthorizer(),
) {

    private val readAnnotations = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )
    private val controlAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = true,
        openWorldHint = false,
    )

    fun register(registry: McpToolRegistry) {
        registry.registerHostAll(
            listOf(
                McpToolDescriptor(
                    name = "get_mcp_permissions",
                    description = "只读列出当前令牌保护状态、四个内置数据写工具开关、扩展包声明命令及授权状态；" +
                        "不修改任何状态、不执行包代码、不初始化未解析的包管理器。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("id", buildJsonObject {
                                put("type", "string")
                                put("description", "可选：只列出该扩展包的命令权限")
                            })
                        },
                        required = emptyList(),
                    ),
                    toolAnnotations = readAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.READ_DIAGNOSTIC,
                ) { request ->
                    permissionsResult(request.arguments)
                },
                McpToolDescriptor(
                    name = "set_mcp_tool_enabled",
                    description = "强令牌管理入口：启用或关闭四个内置数据写工具或扩展包命令授权。" +
                        "builtin 仅接受 save_source/delete_sources/set_cookie/clear_cookies；" +
                        "pack_command 必须提供 id 与 command；不能开启访问令牌保护。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("scope", buildJsonObject {
                                put("type", "string")
                                putJsonArray("enum") {
                                    add(JsonPrimitive("builtin"))
                                    add(JsonPrimitive("pack_command"))
                                }
                                put("description", "builtin 或 pack_command")
                            })
                            put("tool", buildJsonObject {
                                put("type", "string")
                                put("description", "scope=builtin 时为四个内置写工具名之一")
                            })
                            put("id", buildJsonObject {
                                put("type", "string")
                                put("description", "scope=pack_command 时的扩展包 id")
                            })
                            put("command", buildJsonObject {
                                put("type", "string")
                                put("description", "scope=pack_command 时的声明命令名")
                            })
                            put("enabled", buildJsonObject {
                                put("type", "boolean")
                                put("description", "true 启用，false 撤销")
                            })
                        },
                        required = listOf("scope", "enabled"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    setToolEnabledResult(request.arguments)
                },
            )
        )
    }

    fun register(server: Server) {
        val permissionsStore = builtinPermissions
        register(
            McpToolRegistry(
                host = SdkServerToolHost(server),
                authSnapshotProvider = authSnapshotProvider,
                builtinPermissionsProvider = {
                    permissionsStore ?: McpBuiltinPermissionStore.default()
                },
            )
        )
    }

    private fun permissionStore(): McpBuiltinPermissionStore =
        builtinPermissions ?: McpBuiltinPermissionStore.default()

    private fun runTool(block: () -> CallToolResult): CallToolResult =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            McpLayer.failure(
                code = PackErrorCode.INTERNAL.wire,
                message = failure.localizedMessage ?: "权限查询或修改失败",
                reason = "INTERNAL",
                guidance = null,
            )
        }

    internal fun permissionsResult(arguments: JsonObject?): CallToolResult = runTool {
        val args = arguments ?: JsonObject(emptyMap())
        rejectUnknownKeys(args, setOf("id"))?.let { return@runTool it }
        val idFilter = parseOptionalId(args)?.let { either ->
            when (either) {
                is ParsedId.Error -> return@runTool invalid(either.message)
                is ParsedId.Value -> either.value
            }
        }

        val snapshot = authSnapshotProvider()
        val permissionsStore = runCatching { permissionStore() }.getOrNull()
        val storeReadable = runCatching { permissionsStore?.isReadable() == true }.getOrDefault(false)
        val builtinState = runCatching { permissionsStore?.snapshot() }.getOrNull()
        val legacyWrites = McpBuiltinPermissionStore.BUILTIN_TOOLS.map { tool ->
            buildJsonObject {
                put("tool", tool)
                put("enabled", builtinState?.get(tool) == true && storeReadable)
            }
        }

        val manager = managerProvider()
            ?: return@runTool McpLayer.failure(
                code = "DIAGNOSTICS_UNAVAILABLE",
                message = "扩展包管理器未在本进程解析，无法列出扩展包命令权限",
                reason = "PACK_MANAGER_UNAVAILABLE",
                guidance = "打开扩展包管理页完成初始化后重试",
            )
        val infos: List<PackInfo> = if (idFilter != null) {
            val info = manager.info(idFilter)
                ?: return@runTool McpLayer.failure(
                    code = PackErrorCode.PACK_NOT_FOUND.wire,
                    message = "扩展包 ${idFilter.value} 未安装",
                    reason = "PACK_NOT_FOUND",
                    guidance = null,
                )
            listOf(info)
        } else {
            manager.list()
        }

        val packCommands = buildList {
            infos.sortedBy { it.ref.id.value }.forEach { info ->
                info.manifest.commands.sortedBy { it.name }.forEach { command ->
                    val mapped = info.manifest.mcpTools.filter { it.command == command.name }
                    val effect = if (mapped.any { it.isWrite }) "write" else "unknown"
                    val view = if (packCommandGrants != null) {
                        runCatching {
                            packCommandGrants.view(info.ref, command.name)
                        }.getOrNull() ?: McpCommandGrantView(
                            enabled = false,
                            reason = "COMMAND_GRANT_STORE_UNAVAILABLE",
                        )
                    } else {
                        McpCommandGrantView(
                            enabled = false,
                            reason = "PACK_COMMAND_GRANTS_UNAVAILABLE",
                        )
                    }
                    add(
                        buildJsonObject {
                            put("pack", packRefJson(info.ref))
                            put("command", command.name)
                            put("effect", effect)
                            put("enabled", view.enabled)
                            putJsonArray("requiredToolGrants") {
                                mapped.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) }
                            }
                            put("reason", view.reason?.let { JsonPrimitive(it) } ?: JsonNull)
                        }
                    )
                }
            }
        }

        val guidance = buildString {
            append("内置数据写工具默认关闭，可在「设置 → 其他设置」开启，或经开启令牌保护后调用 set_mcp_tool_enabled。")
            if (!storeReadable) {
                append(" 内置权限存储不可读，已按全部关闭处理。")
            }
            if (snapshot.newControlAvailable) {
                append(" 当前控制/执行层可用：请求需携有效 X-Legado-Token。")
            } else {
                append(" 当前控制/执行层锁定：需配置非空访问令牌并开启访问令牌保护。")
            }
        }

        PackMcpJson.success(
            buildJsonObject {
                put("schemaVersion", 1)
                put("tokenRequired", snapshot.required)
                put("tokenConfigured", snapshot.tokenConfigured)
                put("newControlAvailable", snapshot.newControlAvailable)
                putJsonArray("legacyWrites") {
                    legacyWrites.forEach { add(it) }
                }
                putJsonArray("packCommands") {
                    packCommands.forEach { add(it) }
                }
                put("guidance", guidance)
            }
        )
    }

    internal fun setToolEnabledResult(arguments: JsonObject?): CallToolResult = runTool {
        val args = arguments ?: JsonObject(emptyMap())
        rejectUnknownKeys(args, setOf("scope", "tool", "id", "command", "enabled"))
            ?.let { return@runTool it }
        val scope = args.requireString("scope")
            ?: return@runTool invalid("参数 scope 必须为 builtin 或 pack_command")
        val enabled = args.requireBoolean("enabled")
            ?: return@runTool invalid("参数 enabled 必须为布尔值")
        when (scope) {
            "builtin" -> builtinSetToolEnabled(args, enabled)
            "pack_command" -> packCommandSetEnabled(args, enabled)
            else -> invalid("参数 scope 必须为 builtin 或 pack_command")
        }
    }

    private fun builtinSetToolEnabled(
        args: JsonObject,
        enabled: Boolean,
    ): CallToolResult {
        if (args.containsKey("id") || args.containsKey("command")) {
            return invalid("scope=builtin 时不允许提供 id 或 command")
        }
        val tool = args.requireString("tool")
            ?: return invalid("scope=builtin 时参数 tool 必须为内置写工具名")
        if (tool !in McpBuiltinPermissionStore.BUILTIN_TOOLS) {
            return invalid(
                "tool 仅允许 ${McpBuiltinPermissionStore.BUILTIN_TOOLS.joinToString("/")}"
            )
        }
        val permissionsStore = runCatching { permissionStore() }.getOrNull()
            ?: return permissionStoreFailure("内置权限存储不可用，已按关闭处理")
        val updated = runCatching { permissionsStore.setEnabled(tool, enabled) }.getOrDefault(false)
        if (!updated) {
            val readable = runCatching { permissionsStore.isReadable() }.getOrDefault(false)
            return permissionStoreFailure(
                if (readable) {
                    "内置权限开关持久化失败，状态保持关闭"
                } else {
                    "内置权限存储不可读，已按关闭处理"
                },
                if (readable) "PERMISSION_STORE_WRITE_FAILED" else McpLayer.PERMISSION_STORE_UNAVAILABLE,
            )
        }
        return PackMcpJson.success(
            buildJsonObject {
                put("schemaVersion", 1)
                put("scope", "builtin")
                put("tool", tool)
                put("pack", JsonNull)
                put("command", JsonNull)
                put("enabled", enabled)
            }
        )
    }

    private fun packCommandSetEnabled(
        args: JsonObject,
        enabled: Boolean,
    ): CallToolResult {
        if (args.containsKey("tool")) {
            return invalid("scope=pack_command 时不允许提供 tool")
        }
        val rawId = args.requireString("id")
            ?: return invalid("scope=pack_command 时参数 id 必须为字符串")
        if (rawId.toByteArray(Charsets.UTF_8).size > 128) {
            return invalid("参数 id 过长")
        }
        val packId = PackId.parse(rawId)
            ?: return invalid("扩展包 id 格式无效")
        val command = args.requireString("command")
            ?: return invalid("scope=pack_command 时参数 command 必须为声明命令名")
        if (!CommandSpec.isValidName(command)) {
            return invalid("command 格式无效")
        }
        val manager = managerProvider()
            ?: return McpLayer.failure(
                code = "SERVICE_UNAVAILABLE",
                message = "扩展包管理器未解析",
                reason = "PACK_MANAGER_UNAVAILABLE",
                guidance = null,
            )
        val info = manager.info(packId)
            ?: return McpLayer.failure(
                code = PackErrorCode.PACK_NOT_FOUND.wire,
                message = "扩展包 ${packId.value} 未安装",
                reason = "PACK_NOT_FOUND",
                guidance = null,
            )
        if (info.manifest.commands.none { it.name == command }) {
            return McpLayer.failure(
                code = PackErrorCode.COMMAND_NOT_FOUND.wire,
                message = "扩展包 ${packId.value} 未声明命令 $command",
                reason = "COMMAND_NOT_FOUND",
                guidance = null,
            )
        }
        val grants = packCommandGrants
            ?: return McpLayer.failure(
                code = "SERVICE_UNAVAILABLE",
                message = "扩展包命令授权存储尚未接入",
                reason = "PACK_COMMAND_GRANTS_UNAVAILABLE",
                guidance = "本版本仅支持管理内置四个数据写工具开关",
            )
        val updated = runCatching { grants.setEnabled(packId, command, enabled) }
            .getOrDefault(false)
        if (!updated) {
            return McpLayer.failure(
                code = PackErrorCode.IO_FAILED.wire,
                message = "扩展包命令授权持久化失败，状态未改变",
                reason = "COMMAND_GRANT_WRITE_FAILED",
                guidance = null,
            )
        }
        return PackMcpJson.success(
            buildJsonObject {
                put("schemaVersion", 1)
                put("scope", "pack_command")
                put("tool", JsonNull)
                put("pack", packRefJson(info.ref))
                put("command", command)
                put("enabled", enabled)
            }
        )
    }

    private fun permissionStoreFailure(
        message: String,
        reason: String = "PERMISSION_STORE_WRITE_FAILED",
    ): CallToolResult = McpLayer.failure(
        code = PackErrorCode.IO_FAILED.wire,
        message = message,
        reason = reason,
        guidance = McpLayer.PERMISSION_STORE_GUIDANCE,
    )

    private fun invalid(message: String): CallToolResult =
        McpLayer.failure(
            code = PackErrorCode.INVALID_REQUEST.wire,
            message = message,
            reason = "INVALID_REQUEST",
            guidance = null,
        )

    private fun rejectUnknownKeys(
        args: JsonObject,
        allowed: Set<String>,
    ): CallToolResult? {
        val unknown = args.keys - allowed
        if (unknown.isEmpty()) return null
        return invalid("未知参数: ${unknown.sorted().joinToString(",")}")
    }

    private sealed interface ParsedId {
        data class Value(val value: PackId) : ParsedId
        data class Error(val message: String) : ParsedId
    }

    private fun parseOptionalId(args: JsonObject): ParsedId? {
        val element = args["id"] ?: return null
        if (element is JsonNull) return ParsedId.Error("参数 id 不能为空")
        val primitive = element as? JsonPrimitive ?: return ParsedId.Error("参数 id 必须为字符串")
        if (!primitive.isString) return ParsedId.Error("参数 id 必须为字符串")
        val raw = primitive.content
        if (raw.isBlank() || raw.toByteArray(Charsets.UTF_8).size > 128) {
            return ParsedId.Error("参数 id 格式无效")
        }
        val id = PackId.parse(raw) ?: return ParsedId.Error("扩展包 id 格式无效")
        return ParsedId.Value(id)
    }

    private fun JsonObject.requireString(key: String): String? {
        val element = this[key] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.contentOrNull?.takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.requireBoolean(key: String): Boolean? {
        val element = this[key] ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.booleanOrNull
    }

    private fun packRefJson(ref: PackRef): JsonObject = buildJsonObject {
        put("id", ref.id.value)
        put("revision", ref.revision.value)
        put("epoch", ref.epoch.toString())
    }
}

/**
 * UI switch for the four O7 built-in data-write tools. Reads/writes the
 * dedicated [McpBuiltinPermissionStore] JSON store directly; persistence
 * failure keeps the switch in its previous state (fail closed).
 */
class McpBuiltinToolSwitchPreference(context: Context, attrs: AttributeSet) :
    SwitchPreferenceCompat(context, attrs) {

    init {
        isPersistent = false
    }

    override fun onSetInitialValue(defaultValue: Any?) {
        isChecked = runCatching {
            val tool = toolForKey(key) ?: return@runCatching false
            McpBuiltinPermissionStore.default().isEnabled(tool)
        }.getOrDefault(false)
    }

    override fun callChangeListener(newValue: Any?): Boolean {
        val enabled = newValue as? Boolean ?: return false
        val tool = toolForKey(key) ?: return false
        return runCatching {
            McpBuiltinPermissionStore.default().setEnabled(tool, enabled)
        }.getOrDefault(false)
    }

    private fun toolForKey(key: String?): String? = when (key) {
        "mcp_builtin_save_source" -> "save_source"
        "mcp_builtin_delete_sources" -> "delete_sources"
        "mcp_builtin_set_cookie" -> "set_cookie"
        "mcp_builtin_clear_cookies" -> "clear_cookies"
        else -> null
    }
}
