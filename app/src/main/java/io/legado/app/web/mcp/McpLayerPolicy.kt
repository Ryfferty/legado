package io.legado.app.web.mcp

import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import io.legado.app.help.config.McpAuthSnapshot
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Authorization layer classification for host-owned and pack-provided MCP tools.
 *
 * - [LEGACY]: the original 26 tools (except the four O7 data-write tools) and
 *   every dynamically registered pack tool. Only the original global token
 *   semantics apply; no new control lock.
 * - [LEGACY_O7]: the four built-in data-write tools (`save_source`,
 *   `delete_sources`, `set_cookie`, `clear_cookies`). They keep LEGACY token
 *   semantics and additionally require the host built-in permission switch.
 * - [READ_DIAGNOSTIC]: new read-only introspection/observation tools. No
 *   per-tool authorization and no control lock, but still behind the original
 *   global token and Host/Origin checks.
 * - [CONTROL] / [EXECUTION]: new control/execution tools. Require the
 *   per-request authenticated marker produced by the HTTP authentication path
 *   and validated against the current auth snapshot generation. A missing
 *   marker, disabled protection, empty token or generation mismatch all answer
 *   `CONTROL_LAYER_LOCKED`.
 */
enum class McpLayerPolicy {
    LEGACY,
    LEGACY_O7,
    READ_DIAGNOSTIC,
    CONTROL,
    EXECUTION,
}

enum class McpToolOwner {
    HOST,
    PACK,
}

object McpLayer {
    const val CONTROL_LAYER_LOCKED = "CONTROL_LAYER_LOCKED"
    const val TOOL_DISABLED = "TOOL_DISABLED"
    const val TOKEN_PROTECTION_REQUIRED = "TOKEN_PROTECTION_REQUIRED"
    const val BUILTIN_TOOL_DISABLED = "BUILTIN_TOOL_DISABLED"
    const val PERMISSION_STORE_UNAVAILABLE = "PERMISSION_STORE_UNAVAILABLE"

    /** Exact guidance required by §3.1 for `CONTROL_LAYER_LOCKED`. */
    const val CONTROL_GUIDANCE =
        "请在「设置 → 其他设置 → Web 与 MCP 访问令牌」配置非空令牌并开启访问令牌保护，再携 X-Legado-Token 重试"
    const val TOOL_DISABLED_GUIDANCE =
        "请先在「设置 → 其他设置」开启该 MCP 内置写工具，或通过受保护的管理入口 set_mcp_tool_enabled 启用"
    const val PERMISSION_STORE_GUIDANCE =
        "内置权限存储不可读，已按关闭处理；请检查应用私有目录后重试"

    /**
     * Internal per-request marker key injected into JSON-RPC `params._meta`.
     * Clients may never supply it: the receive transform strips any client
     * value before injecting the host marker (or leaving it absent).
     */
    const val REQUEST_AUTH_META_KEY = "io.legado.mcp/requestAuth"
    const val AUTHENTICATED_FIELD = "authenticated"
    const val TOKEN_GENERATION_FIELD = "tokenGeneration"

    val REQUEST_AUTH_ATTRIBUTE = AttributeKey<McpRequestAuthMarker>("McpRequestAuthMarker")

    /**
     * Uniform failure envelope for new tools (§3.1): data is always
     * `{schemaVersion:1, reason, guidance}` and the outer message is a
     * non-empty string.
     */
    fun failure(
        code: String,
        message: String,
        reason: String,
        guidance: String? = null,
    ): CallToolResult = PackMcpJson.error(
        code = code,
        message = message.ifBlank { "请求失败" },
        data = buildJsonObject {
            put("schemaVersion", 1)
            put("reason", reason)
            put("guidance", guidance?.let { JsonPrimitive(it) } ?: JsonNull)
        },
    )
}

/**
 * Value of the host-injected `_meta` marker. It only carries the generation of
 * the snapshot that participated in the token comparison, never the raw token.
 */
data class McpRequestAuthMarker(val tokenGeneration: Long) {
    fun toJson(): JsonObject = buildJsonObject {
        put(McpLayer.AUTHENTICATED_FIELD, true)
        put(McpLayer.TOKEN_GENERATION_FIELD, tokenGeneration)
    }

    companion object {
        fun parse(meta: JsonObject?): McpRequestAuthMarker? {
            val marker = meta?.get(McpLayer.REQUEST_AUTH_META_KEY) as? JsonObject ?: return null
            val authenticated = marker[McpLayer.AUTHENTICATED_FIELD] as? JsonPrimitive ?: return null
            if (authenticated.isString || authenticated.booleanOrNull != true) return null
            val generation = marker[McpLayer.TOKEN_GENERATION_FIELD] as? JsonPrimitive ?: return null
            if (generation.isString) return null
            val value = generation.longOrNull ?: return null
            if (value < 0L) return null
            return McpRequestAuthMarker(value)
        }
    }
}

/**
 * Pure authorization predicates shared by the HTTP authentication path and the
 * tool registry. Kept free of Android/AppConfig access so JVM tests can drive
 * deterministic interleavings with [McpAuthSnapshot] and [McpAuthState].
 */
object McpLayerGate {

    fun isRequestAuthenticated(
        meta: JsonObject?,
        snapshot: McpAuthSnapshot,
    ): Boolean {
        if (!snapshot.required) return false
        if (snapshot.token.isNullOrBlank()) return false
        val marker = McpRequestAuthMarker.parse(meta) ?: return false
        if (snapshot.generation < 0L) return false
        return marker.tokenGeneration == snapshot.generation
    }

    fun controlLayerLocked(): CallToolResult = PackMcpJson.error(
        code = McpLayer.CONTROL_LAYER_LOCKED,
        message = "MCP 控制/执行层已锁定：需要开启访问令牌保护并携有效令牌",
        data = buildJsonObject {
            put("schemaVersion", 1)
            put("reason", McpLayer.TOKEN_PROTECTION_REQUIRED)
            put("guidance", McpLayer.CONTROL_GUIDANCE)
        },
    )

    fun builtinToolDisabled(reason: String = McpLayer.BUILTIN_TOOL_DISABLED): CallToolResult =
        PackMcpJson.error(
            code = McpLayer.TOOL_DISABLED,
            message = if (reason == McpLayer.PERMISSION_STORE_UNAVAILABLE) {
                "MCP 内置权限存储不可读，已按关闭处理"
            } else {
                "该 MCP 内置写工具默认关闭"
            },
            data = buildJsonObject {
                put("schemaVersion", 1)
                put("reason", reason)
                put(
                    "guidance",
                    if (reason == McpLayer.PERMISSION_STORE_UNAVAILABLE) {
                        McpLayer.PERMISSION_STORE_GUIDANCE
                    } else {
                        McpLayer.TOOL_DISABLED_GUIDANCE
                    },
                )
            },
        )

    /**
     * Central gate evaluated by [McpToolRegistry] before every tool handler.
     * Returns `null` when the call may proceed, otherwise the error envelope.
     */
    fun evaluate(
        policy: McpLayerPolicy,
        toolName: String,
        meta: JsonObject?,
        authSnapshotProvider: () -> McpAuthSnapshot,
        builtinStoreProvider: () -> McpBuiltinPermissionStore,
    ): CallToolResult? = when (policy) {
        McpLayerPolicy.LEGACY, McpLayerPolicy.READ_DIAGNOSTIC -> null

        McpLayerPolicy.LEGACY_O7 -> {
            val state = runCatching {
                builtinStoreProvider().state(toolName)
            }.getOrNull() ?: McpBuiltinToolState.UNAVAILABLE
            when (state) {
                McpBuiltinToolState.ENABLED -> null
                McpBuiltinToolState.DISABLED -> builtinToolDisabled()
                McpBuiltinToolState.UNAVAILABLE ->
                    builtinToolDisabled(McpLayer.PERMISSION_STORE_UNAVAILABLE)
            }
        }

        McpLayerPolicy.CONTROL, McpLayerPolicy.EXECUTION -> {
            val snapshot = runCatching { authSnapshotProvider() }.getOrNull()
            if (snapshot != null && isRequestAuthenticated(meta, snapshot)) {
                null
            } else {
                controlLayerLocked()
            }
        }
    }
}

/**
 * Per-call JSON-RPC body transform used by the Ktor receive path (D-01).
 *
 * For every JSON-RPC request object (single or batch item):
 * 1. any client-supplied `params._meta[io.legado.mcp/requestAuth]` is removed
 *    unconditionally, whether or not the host has an authenticated marker;
 * 2. when the host authenticated this HTTP request (required=true and token
 *    comparison succeeded) and the method is `tools/call`, the host marker
 *    `{authenticated:true, tokenGeneration:N}` is injected;
 * 3. requests without a body or without tools/call get no marker injected.
 */
object McpRequestBodyAuth {

    /** Matches the SDK's default max request body size (4 MiB). */
    private const val DEFAULT_MAX_BODY_BYTES = 4_194_304L

    /**
     * Replacement body for any request whose bytes cannot be decoded and parsed
     * with the exact same decoder/parser configuration as the SDK transport.
     * The original bytes are never forwarded unchanged: the SDK parses this
     * sentinel with its own lenient [McpJson] and answers its existing 400
     * Parse error (-32700) response, so no unparsed client bytes can reach the
     * tool layer.
     */
    const val INVALID_BODY_SENTINEL = "{"

    private val INVALID_BODY_SENTINEL_BYTES: ByteArray =
        INVALID_BODY_SENTINEL.encodeToByteArray()

    suspend fun transform(
        body: ByteReadChannel,
        marker: McpRequestAuthMarker?,
        maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    ): ByteReadChannel {
        if (maxBodyBytes <= 0L) return body
        val bytes = body.readRemaining(maxBodyBytes + 1L).readByteArray()
        if (bytes.size.toLong() > maxBodyBytes) {
            // Oversized: hand the SDK a channel of max+1 bytes so its own
            // limit check still answers 413, without buffering the full body.
            return ByteReadChannel(bytes)
        }
        val transformed = transformBytes(bytes, marker) ?: bytes
        return ByteReadChannel(transformed)
    }

    /**
     * Returns:
     * - the rewritten UTF-8 JSON bytes when anything had to be stripped or
     *   injected;
     * - [INVALID_BODY_SENTINEL] bytes when the body cannot be decoded/parsed
     *   with the SDK's own UTF-8 decoder and lenient [McpJson] configuration
     *   (the SDK then rejects it with its existing 400 Parse error);
     * - `null` only when the body decoded and parsed cleanly and needs no
     *   rewrite (the bytes the SDK will parse are therefore exactly the bytes
     *   the host just inspected with the same decoder/parser).
     */
    fun transformBytes(bytes: ByteArray, marker: McpRequestAuthMarker?): ByteArray? {
        if (bytes.isEmpty()) return INVALID_BODY_SENTINEL_BYTES
        val text = decodeUtf8LikeSdk(bytes)
        val element = try {
            McpJson.parseToJsonElement(text)
        } catch (_: Exception) {
            return INVALID_BODY_SENTINEL_BYTES
        }
        val transformed = stripAndInject(element, marker) ?: return null
        return transformed.toString().encodeToByteArray()
    }

    /**
     * Decodes bytes exactly like the SDK transport (`Buffer.readString()`).
     * Using the SDK UTF-8 decoder avoids any divergence on malformed input
     * between what the host inspects and what the SDK later parses.
     */
    private fun decodeUtf8LikeSdk(bytes: ByteArray): String {
        val buffer = Buffer()
        buffer.write(bytes, 0, bytes.size)
        return buffer.readString()
    }

    fun stripAndInject(element: JsonElement, marker: McpRequestAuthMarker?): JsonElement? {
        return when (element) {
            is JsonObject -> transformMessage(element, marker)
            is JsonArray -> {
                var changed = false
                val items = element.map { item ->
                    val updated = if (item is JsonObject) transformMessage(item, marker) else null
                    if (updated != null) {
                        changed = true
                        updated
                    } else {
                        item
                    }
                }
                if (changed) JsonArray(items) else null
            }
            else -> null
        }
    }

    private fun transformMessage(
        message: JsonObject,
        marker: McpRequestAuthMarker?,
    ): JsonObject? {
        val params = message["params"] as? JsonObject ?: return null
        val method = (message["method"] as? JsonPrimitive)?.contentOrNull
        val existingMeta = params["_meta"] as? JsonObject
        val hadInternalKey = existingMeta?.containsKey(McpLayer.REQUEST_AUTH_META_KEY) == true
        val inject = marker != null && method == "tools/call"
        if (!hadInternalKey && !inject) return null

        var newMeta: JsonObject? = existingMeta
        if (hadInternalKey) {
            newMeta = JsonObject(existingMeta!! - McpLayer.REQUEST_AUTH_META_KEY)
        }
        if (inject) {
            val base = newMeta ?: JsonObject(emptyMap())
            newMeta = buildJsonObject {
                base.forEach { (key, value) -> put(key, value) }
                put(McpLayer.REQUEST_AUTH_META_KEY, marker!!.toJson())
            }
        }

        val newParams = buildJsonObject {
            params.forEach { (key, value) ->
                if (key != "_meta") put(key, value)
            }
            if (newMeta != null && newMeta.isNotEmpty()) {
                put("_meta", newMeta)
            }
        }
        return buildJsonObject {
            message.forEach { (key, value) ->
                if (key != "params") put(key, value)
            }
            put("params", newParams)
        }
    }
}
