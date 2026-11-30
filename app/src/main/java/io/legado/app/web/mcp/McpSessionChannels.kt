package io.legado.app.web.mcp

/**
 * Per-session debug-channel gate for the MCP tools.
 *
 * `debug_source`, `eval_js` and `check_source` share one channel per MCP client
 * session: inside a session they stay mutually exclusive exactly like the
 * former process-wide mutex, while a session holding its channel no longer
 * turns calls from other sessions away at this layer.
 *
 * Acquisition never waits ([tryAcquire]); a busy session answers `BUSY`
 * immediately, so there is no waiter queue that could deadlock or starve.
 * Entries exist only while a lease is open, so long-lived processes do not
 * accumulate one lock per client session. The application-wide
 * [io.legado.app.model.Debug] engine is session-aware as well: it keeps the
 * app's own debuggers on one legacy slot and runs one engine session per MCP
 * client session, so actual debug work from different sessions proceeds in
 * parallel (log routing follows the book source URL).
 */
internal class McpSessionChannels {

    private val monitor = Any()

    /** Sessions whose channel is currently held; removed as soon as it is released. */
    private val heldSessions = HashSet<String>()

    fun tryAcquire(sessionId: String): Lease? = synchronized(monitor) {
        if (!heldSessions.add(sessionId)) {
            null
        } else {
            Lease(sessionId)
        }
    }

    inner class Lease internal constructor(
        private val sessionId: String,
    ) : AutoCloseable {

        private var closed = false

        override fun close() {
            synchronized(monitor) {
                if (!closed) {
                    closed = true
                    heldSessions.remove(sessionId)
                }
            }
        }
    }
}