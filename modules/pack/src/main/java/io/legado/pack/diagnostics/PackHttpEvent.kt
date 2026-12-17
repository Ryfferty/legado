package io.legado.pack.diagnostics

/**
 * 一次 HTTP 原语调用的有界传输事件（纯值；凭证/raw proxy/完整 URL 不进任何
 * 字段）。事件名：http.transport.selected | http.completed | http.failed |
 * http.denied。
 *
 * [requestId] 是事件第一列；[transport] 为 "direct" 或 "proxy"；
 * [proxyEndpoint] 只暴露规范 scheme://host:port（代理服务器地址，不是探测到
 * 的公网出口 IP），Direct 时为 null。
 */
class PackHttpEvent internal constructor(
    val event: String,
    val requestId: String,
    val httpSequence: Long,
    val hop: Int,
    val transport: String,
    val proxyEndpoint: String?,
    val targetHost: String,
    val method: String,
    val outcome: String,
    val status: Int?,
    val elapsedMs: Long?,
) {
    override fun toString(): String = buildString {
        append("PackHttpEvent(event=").append(event)
        append(", requestId=").append(requestId)
        append(", httpSequence=").append(httpSequence)
        append(", hop=").append(hop)
        append(", transport=").append(transport)
        proxyEndpoint?.let { append(", proxyEndpoint=").append(it) }
        append(", targetHost=").append(targetHost)
        append(", method=").append(method)
        append(", outcome=").append(outcome)
        status?.let { append(", status=").append(it) }
        elapsedMs?.let { append(", elapsedMs=").append(it) }
        append(')')
    }
}