package io.legado.app.web.mcp

import io.legado.pack.api.PackRef
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject

/**
 * One MCP tool registration record shared by host tools and dynamically
 * registered pack tools (M-01). The descriptor carries the wire-visible
 * fields, the authorization layer policy and the original handler. The
 * registry wraps [handler] with [McpLayerGate.evaluate] when installing.
 *
 * [packRef] is set only for dynamic pack tools; [title] and [meta] are the
 * extra Tool fields used by dynamic pack tools and stay null for host tools
 * so the legacy 26 tools keep their exact descriptors.
 */
internal class McpToolDescriptor(
    val name: String,
    val description: String,
    val inputSchema: ToolSchema,
    val toolAnnotations: ToolAnnotations?,
    val owner: McpToolOwner,
    val policy: McpLayerPolicy,
    val packRef: PackRef? = null,
    val title: String? = null,
    val meta: JsonObject? = null,
    val handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
) {
    fun toTool(): Tool = Tool(
        name = name,
        inputSchema = inputSchema,
        description = description,
        title = title,
        annotations = toolAnnotations,
        meta = meta,
    )
}
