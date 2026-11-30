package io.legado.app.web.mcp

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.help.CacheManager
import io.legado.app.model.Debug
import io.legado.app.testing.AndroidDebugLogRule
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * O5 smoke tests: the debug channel lock is keyed by the MCP client session
 * instead of the former process-wide mutex. Same-session calls stay mutually
 * exclusive, different sessions acquire independently, and acquisition never
 * waits so there is no deadlock/starvation path. The session-scoped `Debug`
 * engine is covered too: two real `eval_js` handler calls overlap and keep
 * their debug logs isolated per book source, and two real `debug_source`
 * handler calls on one source URL complete exactly on their own terminal
 * state (a fast call must not finish or cancel a slower overlapping one).
 */
class McpSessionChannelsTest {

    @get:Rule
    val androidDebugLog = AndroidDebugLogRule()

    @Test
    fun `same session keeps its channel mutually exclusive`() {
        val channels = McpSessionChannels()
        val first = channels.tryAcquire("session-a")
        assertNotNull(first)
        assertNull(channels.tryAcquire("session-a"))
        first!!.close()
        val second = channels.tryAcquire("session-a")
        assertNotNull(second)
        second!!.close()
    }

    @Test
    fun `different sessions hold their channels at the same time`() {
        val channels = McpSessionChannels()
        val leases = (1..8).map { channels.tryAcquire("session-$it") }
        assertEquals(8, leases.count { it != null })
        // A held channel does not affect the others, and all can re-acquire
        // once their own lease is released.
        leases.forEach { it?.close() }
        val again = (1..8).map { channels.tryAcquire("session-$it") }
        assertEquals(8, again.count { it != null })
        again.forEach { it?.close() }
    }

    @Test
    fun `closing a lease twice never releases a later holder`() {
        val channels = McpSessionChannels()
        val stale = channels.tryAcquire("session-a")!!
        stale.close()
        stale.close()
        val current = channels.tryAcquire("session-a")
        assertNotNull(current)
        stale.close()
        assertNull(channels.tryAcquire("session-a"))
        current!!.close()
    }

    @Test
    fun `racing same-session calls admit exactly one holder`() {
        val channels = McpSessionChannels()
        val threads = 16
        val sessionId = "race-session"
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val attempted = CountDownLatch(threads)
        val releaseHolder = CountDownLatch(1)
        val winners = AtomicInteger()
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                pool.execute {
                    ready.countDown()
                    try {
                        start.await()
                        val lease = channels.tryAcquire(sessionId)
                        attempted.countDown()
                        if (lease != null) {
                            winners.incrementAndGet()
                            try {
                                releaseHolder.await(10, TimeUnit.SECONDS)
                            } finally {
                                lease.close()
                            }
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(attempted.await(10, TimeUnit.SECONDS))
            // Every thread has attempted; the single winner still holds.
            assertEquals(1, winners.get())
            assertNull(channels.tryAcquire(sessionId))
            releaseHolder.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            releaseHolder.countDown()
            pool.shutdownNow()
        }
        val after = channels.tryAcquire(sessionId)
        assertNotNull(after)
        after!!.close()
    }

    @Test
    fun `same session handler call is busy while its channel is held`() = runBlocking {
        assertDebugEngineFree()
        val server = newServer()
        McpToolServer.registerTools(server)
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        val lease = McpToolServer.debugChannels.tryAcquire(session.sessionId)
        assertNotNull(lease)
        try {
            val result = callEvalJs(server, connection)
            assertEquals("BUSY", envelopeCode(result))
            assertTrue(result.isError == true)
        } finally {
            lease!!.close()
            server.close()
        }
    }

    @Test
    fun `another session is not blocked by a held channel lease`() = runBlocking {
        assertDebugEngineFree()
        val server = newServer()
        McpToolServer.registerTools(server)
        val sessionA = server.createSession(NoopTransport())
        val sessionB = server.createSession(NoopTransport())
        val connectionB = server.clientConnection(sessionB.sessionId)
        val lease = McpToolServer.debugChannels.tryAcquire(sessionA.sessionId)
        assertNotNull(lease)
        try {
            val result = callEvalJs(server, connectionB)
            // The session-scoped channel and the session-scoped Debug engine
            // both admit B, so the call really executes instead of being
            // answered BUSY (channel layer) or INTERNAL (global engine).
            assertEquals("OK", envelopeCode(result))
            assertTrue(envelopeMessage(result).contains("2"))
            val reacquired = McpToolServer.debugChannels.tryAcquire(sessionB.sessionId)
            assertNotNull(reacquired)
            reacquired!!.close()
        } finally {
            lease!!.close()
            server.close()
        }
    }

    @Test
    fun `two sessions execute eval_js concurrently with isolated logs`() = runBlocking {
        assertDebugEngineFree()
        val sourceA = "https://example.test/source-a"
        val sourceB = "https://example.test/source-b"
        val server = newServer()
        McpToolServer.registerTools(
            server,
            loadBookSource = { url ->
                when (url) {
                    sourceA -> BookSource(bookSourceUrl = sourceA, bookSourceName = "A")
                    sourceB -> BookSource(bookSourceUrl = sourceB, bookSourceName = "B")
                    else -> null
                }
            },
        )
        val sessionA = server.createSession(NoopTransport())
        val sessionB = server.createSession(NoopTransport())
        val connectionA = server.clientConnection(sessionA.sessionId)
        val connectionB = server.clientConnection(sessionB.sessionId)
        val aDone = AtomicBoolean(false)
        try {
            // A keeps its debug run busy long enough for B to overlap it.
            val aCall = async(Dispatchers.Default) {
                try {
                    callEvalJs(
                        server,
                        connectionA,
                        js = "var t = new Date().getTime(); while (new Date().getTime() - t < 5000) {}; 'a-result'",
                        url = sourceA,
                    )
                } finally {
                    aDone.set(true)
                }
            }
            val started = withTimeoutOrNull(5_000) {
                while (!Debug.isDebugging(sourceA)) delay(10)
                true
            }
            assertTrue("session A did not start its debug run", started == true)
            Debug.log(sourceA, "a-only")

            // B starts and finishes while A is still evaluating. A global
            // debug engine would answer BUSY here.
            val bCall = async(Dispatchers.Default) {
                callEvalJs(
                    server,
                    connectionB,
                    js = "var t = new Date().getTime(); while (new Date().getTime() - t < 1500) {}; 'b-result'",
                    url = sourceB,
                )
            }
            val bStarted = withTimeoutOrNull(5_000) {
                while (!Debug.isDebugging(sourceB)) delay(10)
                true
            }
            assertTrue("session B did not start its debug run", bStarted == true)
            Debug.log(sourceB, "b-only")
            val bResult = bCall.await()
            assertEquals("OK", envelopeCode(bResult))
            assertFalse("session A must still be running when B returns", aDone.get())
            assertTrue(Debug.isDebugging(sourceA))

            val aResult = aCall.await()
            assertEquals("OK", envelopeCode(aResult))
            val aMessage = envelopeMessage(aResult)
            val bMessage = envelopeMessage(bResult)
            assertTrue(aMessage.contains("a-result"))
            assertTrue(aMessage.contains("a-only"))
            assertFalse("A must not receive B's log", aMessage.contains("b-only"))
            assertTrue(bMessage.contains("b-result"))
            assertTrue(bMessage.contains("b-only"))
            assertFalse("B must not receive A's log", bMessage.contains("a-only"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `debug engine keeps one run per session and routes logs by source`() {
        assertDebugEngineFree()
        val sessionA = RecordingCallback()
        val sessionB = RecordingCallback()
        val legacy = RecordingCallback()
        assertTrue(Debug.startSessionDebug(sessionA, "https://example.test/run-a"))
        assertTrue(Debug.startSessionDebug(sessionB, "https://example.test/run-b"))
        try {
            assertTrue(Debug.isDebugging("https://example.test/run-a"))
            assertTrue(Debug.isDebugging("https://example.test/run-b"))
            // A legacy app debugger is still excluded while MCP runs are held.
            assertFalse(Debug.tryAcquireCallback(legacy))

            Debug.log("https://example.test/run-a", "a-only")
            Debug.log("https://example.test/run-b", "b-only")
            assertEquals(listOf("a-only"), sessionA.lines)
            assertEquals(listOf("b-only"), sessionB.lines)
            assertTrue(legacy.lines.isEmpty())
        } finally {
            Debug.cancelDebug(sessionA)
            Debug.cancelDebug(sessionB)
        }
        // The legacy slot works again, and it keeps MCP sessions out.
        assertTrue(Debug.tryAcquireCallback(legacy))
        try {
            assertFalse(Debug.startSessionDebug(sessionA, "https://example.test/run-a"))
        } finally {
            Debug.cancelDebug(legacy)
        }
    }

    @Test
    fun `one session finishing does not complete or cancel another session on the same source`() = runBlocking {
        assertDebugEngineFree()
        val url = "https://example.test/shared-source"
        val collectorA = McpDebugCollector()
        val collectorB = McpDebugCollector()
        val sessionA = Debug.startSessionDebugRun(collectorA, url)
        val sessionB = Debug.startSessionDebugRun(collectorB, url)
        assertNotNull(sessionA)
        assertNotNull(sessionB)
        try {
            // Plain log lines on the shared source still reach both sessions.
            Debug.log(url, "shared-progress")
            // The no-source variant (java.log outside a source context) also
            // reaches each same-source session exactly once, never once per
            // run, even while two runs share the source.
            Debug.log("global-progress")
            assertEquals(1, collectorA.snapshot().split("global-progress").size - 1)
            assertEquals(1, collectorB.snapshot().split("global-progress").size - 1)
            // Session A's run completes: the terminal state is directed to
            // A's own run only, never to B's overlapping run on the same
            // source.
            Debug.log(url, "︽正文页解析完成", state = 1000, originSessionId = sessionA!!)
            assertTrue(collectorA.awaitFinished(1_000))
            // B was neither completed by A's terminal state ...
            assertFalse("B must not be completed by A's completion", collectorB.awaitFinished(200))
            // ... nor cancelled: its run is still registered and debugging.
            assertTrue(Debug.isDebugging(url))
            // A's tool call ends and releases its own run, exactly like
            // McpDebugCollector.collect()'s finally.
            Debug.cancelDebug(collectorA)
            assertTrue("B's run must survive A's completion and release", Debug.isDebugging(url))
            // Shared lines keep flowing to the surviving session only.
            Debug.log(url, "b-progress")
            // B keeps running until its own completion event.
            Debug.log(url, "︽正文页解析完成", state = 1000, originSessionId = sessionB!!)
            assertTrue(collectorB.awaitFinished(1_000))

            val snapshotA = collectorA.snapshot()
            val snapshotB = collectorB.snapshot()
            assertTrue(snapshotA.contains("shared-progress"))
            assertTrue(snapshotA.contains("正文页解析完成"))
            assertFalse("A must not receive lines after its release", snapshotA.contains("b-progress"))
            assertTrue(snapshotB.contains("shared-progress"))
            assertTrue(snapshotB.contains("b-progress"))
            // B saw exactly one completion line: its own, never A's.
            assertEquals(1, snapshotB.split("正文页解析完成").size - 1)
        } finally {
            Debug.cancelDebug(collectorA)
            Debug.cancelDebug(collectorB)
        }
    }

    @Test
    fun `unowned terminal states never reach mcp session runs but still reach the legacy debugger`() {
        assertDebugEngineFree()
        val url = "https://example.test/unowned-terminal-source"
        val sessionRun = RecordingCallback()
        val legacy = RecordingCallback()
        assertTrue(Debug.startSessionDebug(sessionRun, url))
        try {
            // Plain auto-task lines (state = 1) stay sourceUrl-shared.
            Debug.log(url, "auto-progress")
            // The auto task runner emits its outcome without registering any
            // debug run: the success path (AutoTaskRunner.kt:69) logs
            // state = 1000 on the real source URL, the failure path (:85)
            // logs state = -1 on the "auto_task:<id>" synthetic key.
            Debug.log(url, "Task completed", state = 1000)
            assertEquals(listOf("auto-progress"), sessionRun.lines)
            // The MCP session run was neither completed nor cancelled.
            assertTrue(Debug.isDebugging(url))
        } finally {
            Debug.cancelDebug(sessionRun)
        }
        // The app's own debugger watching the same source still receives the
        // unowned terminal, exactly like the former single-callback engine
        // delivered it (legacy and MCP runs never coexist).
        assertTrue(Debug.startSimpleDebug(legacy, url))
        try {
            Debug.log(url, "Task completed", state = 1000)
            assertTrue(legacy.lines.contains("Task completed"))
        } finally {
            Debug.cancelDebug(legacy)
        }
    }

    @Test
    fun `overlapping real eval_js calls on the same source do not complete or cancel each other`() = runBlocking {
        assertDebugEngineFree()
        val url = "https://example.test/shared-eval-source"
        val server = newServer()
        McpToolServer.registerTools(
            server,
            loadBookSource = { sourceUrl ->
                if (sourceUrl == url) {
                    BookSource(bookSourceUrl = url, bookSourceName = "shared")
                } else {
                    null
                }
            },
        )
        val sessionA = server.createSession(NoopTransport())
        val sessionB = server.createSession(NoopTransport())
        val connectionA = server.clientConnection(sessionA.sessionId)
        val connectionB = server.clientConnection(sessionB.sessionId)
        val aDone = AtomicBoolean(false)
        try {
            // Two real invocations on the very same source URL: A is the slow
            // one and keeps its debug run busy, B starts later and finishes
            // first. A process-wide debug engine would answer B with BUSY.
            val aCall = async(Dispatchers.Default) {
                try {
                    callEvalJs(
                        server,
                        connectionA,
                        js = "var t = new Date().getTime();" +
                            " while (new Date().getTime() - t < 4000) {}; 'a-result'",
                        url = url,
                    )
                } finally {
                    aDone.set(true)
                }
            }
            val aStarted = withTimeoutOrNull(5_000) {
                while (!Debug.isDebugging(url)) delay(10)
                true
            }
            assertTrue("session A did not start its debug run", aStarted == true)

            val bCall = async(Dispatchers.Default) {
                callEvalJs(
                    server,
                    connectionB,
                    js = "'b-result'",
                    url = url,
                )
            }
            val bResult = bCall.await()
            assertEquals("OK", envelopeCode(bResult))
            assertTrue(envelopeMessage(bResult).contains("b-result"))
            // B finishing released only B's own run: A is still executing.
            assertFalse("A must still be running when B returns", aDone.get())
            assertTrue("A's run must survive B's completion and release", Debug.isDebugging(url))

            // An emitter outside any debug session (the auto task runner
            // emits exactly this unowned completion on a real source URL)
            // must not reach A's still-running MCP session run either.
            Debug.log(url, "Task completed", state = 1000)
            assertTrue("unowned terminal must not cancel A's run", Debug.isDebugging(url))

            // A keeps running to its own completion and returns its full
            // result, with no foreign completion line in its log.
            val aResult = aCall.await()
            assertEquals("OK", envelopeCode(aResult))
            val aMessage = envelopeMessage(aResult)
            assertTrue("A must return its own result", aMessage.contains("a-result"))
            assertFalse(
                "A must not receive the unowned completion line",
                aMessage.contains("Task completed"),
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `real debug flow failure completes only its own session run`() = runBlocking {
        assertDebugEngineFree()
        val url = "https://example.test/rss-shared-source"
        val collectorB = McpDebugCollector()
        val scopeA = CollectorDebugScope(McpDebugCollector())
        assertTrue(Debug.startSessionDebug(collectorB, url))
        assertTrue(Debug.tryAcquireSessionCallback(scopeA))
        try {
            // A's real debug flow (an RSS source without a search URL) fails
            // synchronously and emits its terminal state through the same
            // directed path the book-source debug flow uses.
            Debug.startDebug(
                scopeA,
                RssSource(sourceUrl = url, sourceName = "shared rss"),
                "key-a",
            )
            assertTrue(scopeA.collector.awaitFinished(1_000))
            // B, still executing on the same source, is neither completed ...
            assertFalse("B must not be completed by A's failure", collectorB.awaitFinished(200))
            // ... nor cancelled: releasing A's run leaves B's run in place.
            Debug.cancelDebug(scopeA)
            assertTrue(Debug.isDebugging(url))
        } finally {
            Debug.cancelDebug(scopeA)
            Debug.cancelDebug(collectorB)
        }
    }

    /**
     * Two real `debug_source` handler calls on the same source URL. Their
     * terminal states are produced by the debug engine itself (not injected
     * through `Debug.log`): the fast call's search-rule URL JavaScript throws
     * immediately, while the slow call is still inside the same URL rule
     * (marked in the cache before its busy loop). A terminal state broadcast
     * to every same-source run instead of delivered to its own run would
     * finish [McpDebugCollector] of the slow call and cancel its run, so the
     * fast call's own message, the slow call's own progress and the absence
     * of the fast call's marker in the slow log prove the directed delivery.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `overlapping debug_source calls on the same source keep their own terminal states`() = runBlocking {
        assertDebugEngineFree()
        // WebBook debug flows hop their completion callbacks through
        // Dispatchers.Main. JVM unit tests have no Android main looper, so
        // run Main on this runBlocking event loop: every callback (and the
        // Log.d it makes) then stays on the JUnit thread the
        // AndroidDebugLogRule mocked. The debug flows themselves stay the
        // production WebBook/Debug code paths.
        val mainLoop = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
        Dispatchers.setMain(mainLoop)
        val url = "https://debug.example/shared-source"
        val slowFlowStartedKey = "mcp-session-channels-slow-flow-started"
        // Debug.log of the login-header path is pre-seeded in the in-memory
        // cache: the JVM unit test cannot resolve the public suffix list, so
        // AnalyzeUrl takes the login-header branch and would otherwise reach
        // the Room database before the URL JavaScript.
        val loginHeaderKey = "loginHeader_$url"
        CacheManager.putMemory(loginHeaderKey, "{}")
        val sharedSource = BookSource(
            bookSourceUrl = url,
            bookSourceName = "shared",
            // Keep the header rule self-contained: without an explicit
            // User-Agent the header read would touch AppConfig (Android-only)
            // before the URL JavaScript runs.
            header = """{"User-Agent":"legado-test"}""",
            // Same search URL for both keys. 'fast-key' makes the URL rule
            // throw its own terminal message at once; 'slow-key' marks the
            // cache from inside the real debug flow and then stays busy long
            // enough for the fast call to finish. '@result' is the prefixed
            // URL itself.
            searchUrl = "https://fast.example/" +
                "<js>if (key === 'fast-key') { throw 'fast-branch-terminal'; }" +
                "cache.putMemory('$slowFlowStartedKey', '1');" +
                "var t = new Date().getTime();" +
                " while (new Date().getTime() - t < 4000) {}; '@result'</js>",
        )
        val server = newServer()
        McpToolServer.registerTools(
            server,
            loadBookSource = { sourceUrl ->
                if (sourceUrl == url) sharedSource else null
            },
        )
        val sessionSlow = server.createSession(NoopTransport())
        val sessionFast = server.createSession(NoopTransport())
        val connectionSlow = server.clientConnection(sessionSlow.sessionId)
        val connectionFast = server.clientConnection(sessionFast.sessionId)
        val slowDone = AtomicBoolean(false)
        val slowCall = async {
            try {
                callDebugSource(server, connectionSlow, url, key = "slow-key")
            } finally {
                slowDone.set(true)
            }
        }
        try {
            val slowRunning = withTimeoutOrNull(10_000) {
                while (CacheManager.getFromMemory(slowFlowStartedKey) == null) delay(10)
                true
            }
            assertTrue("slow debug flow did not reach its URL JS", slowRunning == true)

            // Same source URL, different session and key: this real search
            // flow terminates at once through its own JavaScript error.
            val fastResult = callDebugSource(server, connectionFast, url, key = "fast-key")
            assertEquals("OK", envelopeCode(fastResult))
            val fastMessage = envelopeMessage(fastResult)
            assertTrue(
                "fast call must report its own progress",
                fastMessage.contains("⇒开始搜索关键字:fast-key"),
            )
            assertTrue(
                "fast call must report its own terminal message",
                fastMessage.contains("fast-branch-terminal"),
            )
            assertFalse("slow call must still be running when the fast one returns", slowDone.get())
            assertTrue(
                "slow run must survive the fast call's terminal and release",
                Debug.isDebugging(url),
            )

            // The slow call keeps running to its own terminal (after the URL
            // JS it reaches the Android-only storage path and fails there)
            // and returns its complete log.
            val slowResult = withTimeoutOrNull(20_000) { slowCall.await() }
            assertNotNull("slow debug call did not finish", slowResult)
            val finishedSlow = requireNotNull(slowResult)
            assertEquals("OK", envelopeCode(finishedSlow))
            val slowMessage = envelopeMessage(finishedSlow)
            assertTrue(
                "slow call must report its own progress",
                slowMessage.contains("⇒开始搜索关键字:slow-key"),
            )
            assertFalse(
                "slow call must not receive the fast call's terminal",
                slowMessage.contains("fast-branch-terminal"),
            )
            assertFalse("no debug run may stay registered", Debug.isDebugging(url))
        } finally {
            slowCall.cancel()
            runCatching { slowCall.join() }
            try {
                server.close()
            } finally {
                CacheManager.deleteMemory(slowFlowStartedKey)
                CacheManager.deleteMemory(loginHeaderKey)
                Dispatchers.resetMain()
            }
        }
    }

    /**
     * Scope+callback adapter so a real RSS debug flow can own the run of a
     * [McpDebugCollector], mirroring how MCP debug calls pass the collector
     * as the run owner.
     */
    private class CollectorDebugScope(
        val collector: McpDebugCollector,
    ) : CoroutineScope, Debug.Callback {
        override val coroutineContext: CoroutineContext = Dispatchers.Default

        override fun printLog(state: Int, msg: String) {
            collector.printLog(state, msg)
        }
    }

    private class RecordingCallback : Debug.Callback {
        val lines = mutableListOf<String>()

        override fun printLog(state: Int, msg: String) {
            // Debug.log prefixes the run-relative timestamp; keep the payload.
            lines.add(msg.substringAfter("] ", msg))
        }
    }

    private fun assertDebugEngineFree() {
        assertNull(Debug.callback)
        assertFalse(Debug.isChecking)
    }

    private suspend fun callEvalJs(
        server: Server,
        connection: ClientConnection,
        js: String = "1 + 1",
        url: String? = null,
    ): CallToolResult {
        val handler = server.tools.getValue("eval_js").handler
        return handler(
            connection,
            CallToolRequest(
                CallToolRequestParams(
                    name = "eval_js",
                    arguments = buildJsonObject {
                        put("js", js)
                        put("timeoutSec", 10)
                        if (url != null) put("url", url)
                    },
                ),
            ),
        )
    }

    private suspend fun callDebugSource(
        server: Server,
        connection: ClientConnection,
        url: String,
        key: String,
        timeoutSec: Int = 15,
    ): CallToolResult {
        val handler = server.tools.getValue("debug_source").handler
        return handler(
            connection,
            CallToolRequest(
                CallToolRequestParams(
                    name = "debug_source",
                    arguments = buildJsonObject {
                        put("url", url)
                        put("key", key)
                        put("timeoutSec", timeoutSec)
                    },
                ),
            ),
        )
    }

    private fun envelopeCode(result: CallToolResult): String =
        requireNotNull(result.structuredContent) { "structuredContent missing" }
            .getValue("code")
            .jsonPrimitive
            .content

    private fun envelopeMessage(result: CallToolResult): String =
        requireNotNull(result.structuredContent) { "structuredContent missing" }
            .getValue("message")
            .jsonPrimitive
            .content

    private fun newServer(): Server = Server(
        serverInfo = Implementation(name = "test", version = "1"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = true),
                resources = ServerCapabilities.Resources(),
                logging = ServerCapabilities.Logging,
            ),
        ),
    )

    private class NoopTransport : Transport {
        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() = Unit

        override fun onClose(block: () -> Unit) = Unit

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
    }
}