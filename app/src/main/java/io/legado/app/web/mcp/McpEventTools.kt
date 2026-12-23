package io.legado.app.web.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Observation-layer R tools: subscribe_app_events / unsubscribe_app_events /
 * get_app_events. Like [McpDiagnosticsTools] this class exposes handlers only
 * and never registers itself into the shared MCP server (W3-A wires them).
 *
 * Session isolation is keyed by the MCP ClientConnection session id passed
 * in by the registered handler. SSE notifications reuse the existing
 * transport via `notifications/message`, logger=`legado.app_events`, with
 * data `{schemaVersion, subscriptionId, event|null, gap|null}`.
 */
internal class McpEventTools(
    private val broker: McpEventBroker,
    private val source: McpDiagnosticsSource,
) {

    suspend fun subscribeAppEvents(
        sessionId: String,
        args: JsonObject? = null,
    ): CallToolResult = runEventTool {
        mcpCheckAllowed(args, "topics", "packId", "after", "ttlSec")
        val rawTopics = args.mcpOptStringArray("topics", 4)
            ?: mcpInvalid("缺少参数：topics", "missing-argument")
        val topics = parseEventTopics(rawTopics)
            ?: mcpInvalid("缺少参数：topics", "missing-argument")
        val packId = validatePackIdArg(args.mcpOptString("packId", 128))
        if (packId != null && "pack" !in topics) {
            mcpInvalid("packId 仅在 topics 包含 pack 时合法", "pack-id-without-pack-topic")
        }
        if (packId != null) {
            val exists = withContext(Dispatchers.IO) { source.packExists(packId) }
            if (exists == false) {
                return@runEventTool mcpFailureResult(
                    McpFailure(
                        code = McpDiagnosticCodes.PACK_NOT_FOUND,
                        message = "未找到扩展包：$packId",
                        reason = "pack-not-found",
                    ),
                )
            }
        }
        val after = args.mcpOptString("after", 128)
        val ttlSec = args.mcpOptInt("ttlSec", 5, 300, 60)
        when (val outcome = broker.subscribe(sessionId, topics, packId, after, ttlSec)) {
            is McpResult.Failure -> mcpFailureResult(outcome.failure)
            is McpResult.Ok -> {
                val info = outcome.value
                val data = buildJsonObject {
                    put("schemaVersion", 1)
                    put("subscriptionId", info.subscriptionId)
                    put("processEpoch", info.processEpoch)
                    put("cursor", info.cursor)
                    put("expiresAtEpochMs", info.expiresAtEpochMs)
                    putJsonArray("topics") {
                        info.topics.forEach { add(JsonPrimitive(it)) }
                    }
                    put("coverage", source.coverage())
                }
                if ("crash" in topics && broker.claimCrashReplay()) {
                    var delivered = false
                    try {
                        val replayItems = withContext(Dispatchers.IO) {
                            source.crashReplayItems(20)
                        }
                        delivered = broker.publishCrashReplays(replayItems, info.subscriptionId)
                    } finally {
                        if (!delivered) broker.releaseCrashReplayClaim()
                    }
                }
                mcpSuccessResult(data)
            }
        }
    }

    suspend fun unsubscribeAppEvents(
        sessionId: String,
        args: JsonObject? = null,
    ): CallToolResult = runEventTool {
        mcpCheckAllowed(args, "subscriptionId")
        val subscriptionId = args.mcpReqString("subscriptionId", 64)
        when (val outcome = broker.unsubscribe(sessionId, subscriptionId)) {
            is McpResult.Failure -> mcpFailureResult(outcome.failure)
            is McpResult.Ok -> mcpSuccessResult(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("subscriptionId", subscriptionId)
                    put("removed", outcome.value)
                },
            )
        }
    }

    suspend fun getAppEvents(args: JsonObject? = null): CallToolResult = runEventTool {
        mcpCheckAllowed(args, "after", "topics", "packId", "limit")
        val after = args.mcpOptString("after", 128)
        val rawTopics = args.mcpOptStringArray("topics", 4)
        val topics = if (rawTopics == null) null else parseEventTopics(rawTopics)
        val packId = validatePackIdArg(args.mcpOptString("packId", 128))
        if (packId != null && topics != null && "pack" !in topics) {
            mcpInvalid("packId 仅在 topics 包含 pack 时合法", "pack-id-without-pack-topic")
        }
        val limit = args.mcpOptInt("limit", 1, 200, 50)
        when (val outcome = broker.getAppEvents(after, topics, packId, limit)) {
            is McpResult.Failure -> mcpFailureResult(outcome.failure)
            is McpResult.Ok -> {
                val page = outcome.value
                mcpSuccessResult(
                    buildJsonObject {
                        put("schemaVersion", 1)
                        put("processEpoch", broker.currentProcessEpoch())
                        putJsonArray("events") {
                            page.events.forEach { add(it) }
                        }
                        put("nextCursor", page.nextCursor)
                        put("hasMore", page.hasMore)
                        put("coverage", source.coverage())
                    },
                )
            }
        }
    }

    private suspend fun runEventTool(block: suspend () -> CallToolResult): CallToolResult =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (invalid: McpToolArgException) {
            mcpFailureResult(invalid.failure)
        } catch (error: Exception) {
            mcpFailureResult(
                McpFailure(
                    code = McpDiagnosticCodes.INTERNAL,
                    message = error.localizedMessage ?: "事件订阅处理失败",
                    reason = "internal-error",
                ),
            )
        }
}
