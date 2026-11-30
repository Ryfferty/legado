package io.legado.app.web.mcp

import io.legado.app.data.entities.BookSource
import io.legado.app.model.Debug
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Raised when the session-scoped debug slot cannot be acquired because the
 * app's own debug run (source/RSS editor, debug WebSocket) is active. It
 * stays an [IllegalStateException] for existing callers, while the MCP
 * handler maps it to `BUSY` instead of a generic internal failure. The auto
 * task runner never holds a debug run, so it cannot raise this either way.
 */
internal class McpDebugBusyException(message: String) : IllegalStateException(message)

class McpDebugCollector(
    private val onLine: ((String) -> Unit)? = null,
) : Debug.Callback {

    private val lines = StringBuilder()
    private val finished = CompletableDeferred<Unit>()
    private var truncated = false

    override fun printLog(state: Int, msg: String) {
        if (state in notPrintStates) return
        val accepted = synchronized(lines) {
            appendBounded(msg)
        }
        accepted?.let { onLine?.invoke(it) }
        if (state == -1 || state == 1000) {
            finished.complete(Unit)
        }
    }

    fun snapshot(): String = synchronized(lines) { lines.toString() }

    private fun appendBounded(message: String): String? {
        if (truncated) return null
        val start = lines.length
        val line = "$message\n"
        val remaining = MAX_LOG_CHARS - lines.length
        if (line.length <= remaining) {
            lines.append(line)
            return message.ifEmpty { null }
        }
        val contentSize = (remaining - TRUNCATED_MARKER.length).coerceAtLeast(0)
        if (contentSize > 0) {
            lines.append(line, 0, contentSize.coerceAtMost(line.length))
        }
        val markerSize = (MAX_LOG_CHARS - lines.length).coerceAtLeast(0)
        if (markerSize > 0) {
            lines.append(TRUNCATED_MARKER, 0, markerSize.coerceAtMost(TRUNCATED_MARKER.length))
        }
        truncated = true
        return lines.substring(start).trimEnd('\n').ifEmpty { null }
    }

    suspend fun awaitFinished(timeoutMs: Long): Boolean {
        return withTimeoutOrNull(timeoutMs) { finished.await() } != null
    }

    suspend fun collect(
        scope: CoroutineScope,
        source: BookSource,
        key: String,
        timeoutMs: Long,
    ): Pair<String, Boolean> {
        // Session-scoped admission: another MCP session's debug run does not
        // reject this collector; only the app's legacy debug slot does.
        if (!Debug.tryAcquireSessionCallback(this)) {
            throw McpDebugBusyException("调试通道占用中,稍后重试")
        }
        try {
            Debug.startDebug(scope, source, key, owner = this)
            val done = awaitFinished(timeoutMs)
            return snapshot() to !done
        } catch (error: CancellationException) {
            throw error
        } finally {
            Debug.cancelDebug(this)
        }
    }

    private companion object {
        const val MAX_LOG_CHARS = McpFormat.TRUNCATE_LIMIT
        const val TRUNCATED_MARKER = "\n…[调试日志已截断]\n"
        val notPrintStates = setOf(10, 20, 30, 40)
    }
}