package io.legado.app.web.mcp

import io.legado.pack.api.PackId
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal class McpToolArgException(val failure: McpFailure) : Exception(failure.message)

internal fun mcpInvalid(
    message: String,
    reason: String = "invalid-argument",
): Nothing = throw McpToolArgException(
    McpFailure(
        code = McpDiagnosticCodes.INVALID_REQUEST,
        message = message,
        reason = reason,
    ),
)

internal fun mcpFailureData(reason: String, guidance: String?): JsonObject = buildJsonObject {
    val safeReason = McpDiagnosticRedaction.redactAndTruncate(reason, 128).first
        .ifBlank { "error" }
    put("schemaVersion", 1)
    put("reason", safeReason)
    put("guidance", guidance?.let { JsonPrimitive(it) } ?: JsonNull)
}

internal fun mcpFailureResult(failure: McpFailure): CallToolResult {
    val message = failure.message.ifBlank { failure.code }
    return PackMcpJson.error(
        code = failure.code,
        message = message,
        data = mcpFailureData(failure.reason, failure.guidance),
    )
}

internal fun mcpSuccessResult(data: JsonObject): CallToolResult = PackMcpJson.success(data)

internal fun mcpResultToCallResult(result: McpResult<JsonObject>): CallToolResult = when (result) {
    is McpResult.Ok -> mcpSuccessResult(result.value)
    is McpResult.Failure -> mcpFailureResult(result.failure)
}

internal fun mcpCheckAllowed(args: JsonObject?, vararg allowed: String) {
    if (args == null) return
    val allowedSet = allowed.toSet()
    val unknown = args.keys.firstOrNull { it !in allowedSet }
    if (unknown != null) {
        mcpInvalid("未知参数：$unknown", "unknown-argument")
    }
}

internal fun JsonObject?.mcpOptString(key: String, maxBytes: Int): String? {
    val obj = this ?: return null
    val element = obj[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: mcpInvalid("参数 $key 必须为字符串")
    if (!primitive.isString) {
        mcpInvalid("参数 $key 必须为字符串")
    }
    val value = primitive.content
    if (value.isEmpty()) {
        mcpInvalid("参数 $key 不能为空")
    }
    if (McpDiagnosticRedaction.utf8Size(value) > maxBytes) {
        mcpInvalid("参数 $key 超过长度上限 $maxBytes 字节", "argument-too-long")
    }
    return value
}

internal fun JsonObject?.mcpReqString(key: String, maxBytes: Int): String =
    mcpOptString(key, maxBytes) ?: mcpInvalid("缺少参数：$key", "missing-argument")

internal fun JsonObject?.mcpOptInt(
    key: String,
    min: Int,
    max: Int,
    default: Int,
): Int {
    val obj = this ?: return default
    val element = obj[key] ?: return default
    if (element is JsonNull) return default
    val primitive = element as? JsonPrimitive
        ?: mcpInvalid("参数 $key 必须为整数")
    if (primitive.isString) {
        mcpInvalid("参数 $key 必须为整数")
    }
    val value = primitive.intOrNull ?: mcpInvalid("参数 $key 必须为整数")
    if (value < min || value > max) {
        mcpInvalid("参数 $key 超出范围 $min..$max", "argument-out-of-range")
    }
    return value
}

internal fun JsonObject?.mcpOptStringArray(key: String, maxItems: Int): List<String>? {
    val obj = this ?: return null
    val element = obj[key] ?: return null
    if (element is JsonNull) return null
    val array = element as? JsonArray
        ?: mcpInvalid("参数 $key 必须为字符串数组")
    val values = array.map { item ->
        val primitive = item as? JsonPrimitive
            ?: mcpInvalid("参数 $key 的元素必须为字符串")
        if (!primitive.isString) {
            mcpInvalid("参数 $key 的元素必须为字符串")
        }
        val value = primitive.content
        if (value.isEmpty() || McpDiagnosticRedaction.utf8Size(value) > 64) {
            mcpInvalid("参数 $key 的元素非法")
        }
        value
    }
    if (values.isEmpty() || values.size > maxItems) {
        mcpInvalid("参数 $key 必须为 1..$maxItems 项", "invalid-array-size")
    }
    if (values.toSet().size != values.size) {
        mcpInvalid("参数 $key 不能包含重复项", "duplicate-item")
    }
    return values
}

internal fun parseEventTopics(raw: List<String>?): List<String>? {
    if (raw == null) return null
    raw.firstOrNull { it !in MCP_EVENT_TOPIC_SET }?.let { unknown ->
        mcpInvalid("未知主题：$unknown", "invalid-topic")
    }
    return raw
}

internal fun validatePackIdArg(raw: String?): String? {
    if (raw == null) return null
    if (PackId.parse(raw) == null) {
        mcpInvalid("参数 id 非法：不是合法的扩展包 id", "invalid-pack-id")
    }
    return raw
}

/**
 * Read-only introspection tools over [McpDiagnosticsSource]. W3-A registers
 * these methods with the unified registry; this class never registers itself
 * into the shared MCP server.
 */
internal class McpDiagnosticsTools(
    private val source: McpDiagnosticsSource = McpDiagnosticsSource(),
) {

    suspend fun getAppState(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.appState()) }
    }

    suspend fun getDatabaseStats(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "limit", "offset")
        val limit = args.mcpOptInt("limit", 1, 200, 50)
        val offset = args.mcpOptInt("offset", 0, 100_000, 0)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.databaseStats(limit, offset)) }
    }

    suspend fun getStorageStats(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.storageStats()) }
    }

    suspend fun getAppSettings(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "limit", "offset")
        val limit = args.mcpOptInt("limit", 1, 200, 50)
        val offset = args.mcpOptInt("offset", 0, 100_000, 0)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.appSettings(limit, offset)) }
    }

    suspend fun getUpdateState(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.updateState()) }
    }

    suspend fun getAppLogs(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "limit")
        val limit = args.mcpOptInt("limit", 1, 100, 50)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.appLogs(limit)) }
    }

    suspend fun getCrashLogs(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "id", "limit")
        val id = args.mcpOptString("id", 128)
        if (id != null && !isValidCrashId(id)) {
            mcpInvalid("参数 id 非法：只接受宿主不透明句柄，不接受路径或 URI", "invalid-crash-id")
        }
        val limit = args.mcpOptInt("limit", 1, 20, 20)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.crashLogs(id, limit)) }
    }

    suspend fun getPackEvents(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "id", "kind", "limit")
        val id = validatePackIdArg(args.mcpOptString("id", 128))
        val kind = args.mcpOptString("kind", 64) ?: "all"
        if (kind != "all" && kind != "diagnostic" && kind != "network") {
            mcpInvalid("参数 kind 必须为 diagnostic|network|all", "invalid-kind")
        }
        val limit = args.mcpOptInt("limit", 1, 200, 50)
        withContext(Dispatchers.IO) {
            mcpResultToCallResult(source.packEvents(id, kind, limit))
        }
    }

    suspend fun getReadAloudState(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args)
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.readAloudState()) }
    }

    suspend fun getMcpPermissions(args: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(args, "id")
        val id = validatePackIdArg(args.mcpOptString("id", 128))
        withContext(Dispatchers.IO) { mcpResultToCallResult(source.mcpPermissions(id)) }
    }

    internal suspend fun runTool(block: suspend () -> CallToolResult): CallToolResult = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (invalid: McpToolArgException) {
        mcpFailureResult(invalid.failure)
    } catch (error: Exception) {
        mcpFailureResult(
            McpFailure(
                code = McpDiagnosticCodes.INTERNAL,
                message = error.localizedMessage ?: "读取本地诊断数据失败",
                reason = "internal-error",
            ),
        )
    }
}
