package io.legado.app.web.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpReadAloudControlTest {

    private class FakeReadAloudDispatcher(
        private val onCall: (String) -> Unit = {},
    ) : McpReadAloudDispatcher {
        val calls = mutableListOf<String>()
        var failure: Exception? = null

        private fun record(name: String) {
            calls += name
            failure?.let { throw it }
            onCall(name)
        }

        override fun play() = record("play")
        override fun pause() = record("pause")
        override fun resume() = record("resume")
        override fun stop() = record("stop")
        override fun prevParagraph() = record("prevParagraph")
        override fun nextParagraph() = record("nextParagraph")
        override fun prevChapter() = record("prevChapter")
        override fun nextChapter() = record("nextChapter")
    }

    private fun snapshot(
        running: Boolean = false,
        paused: Boolean = true,
        bookUrl: String? = "https://example.test/book/1",
        chapterIndex: Int? = 0,
        chapterPosition: Int? = 0,
        engineKind: String = "system",
        limitations: List<String> = emptyList(),
    ): McpReadAloudSnapshot = McpReadAloudSnapshot(
        running = running,
        paused = paused,
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        chapterPosition = chapterPosition,
        engineKind = engineKind,
        limitations = limitations,
    )

    private class ReadAloudHarness(
        initial: McpReadAloudSnapshot,
        playable: Boolean = true,
        foreground: Boolean = true,
    ) {
        var state = initial
        var playable = playable
        var foreground = foreground
        var onDispatch: (String) -> Unit = {}
        val dispatcher = FakeReadAloudDispatcher { name -> onDispatch(name) }
        val adapter = McpReadAloudAdapter(
            dispatcher = dispatcher,
            stateProvider = { state },
            playableContextProvider = { playable },
            foregroundProvider = { foreground },
            mainDispatcher = Dispatchers.Unconfined,
            observeTimeoutMs = 25L,
            pollIntervalMs = 5L,
        )
        val tools = McpControlTools(
            readAloudAdapter = adapter,
            actionIdProvider = { "fixed" },
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private suspend fun McpControlTools.controlReadAloud(action: String) =
        controlReadAloudResult(buildJsonObject { put("action", action) })

    private fun JsonObject.primitive(key: String) = getValue(key).jsonPrimitive

    @Test
    fun playRequiresOpenedCachedReadingContext() = runBlocking {
        val harness = ReadAloudHarness(snapshot(), playable = false, foreground = true)
        val outcome = harness.adapter.control(McpReadAloudAction.PLAY)
        assertTrue(outcome is McpReadAloudOutcome.Failure)
        val failure = (outcome as McpReadAloudOutcome.Failure).failure
        assertEquals(McpControlCodes.PRECONDITION_FAILED, failure.code)
        assertEquals("NO_READABLE_CONTEXT", failure.reason)
        assertNotNull(failure.guidance)
        assertTrue(failure.guidance!!.contains("开书"))
        assertTrue(harness.dispatcher.calls.isEmpty())

        val toolResult = harness.tools.controlReadAloud("play")
        assertEquals(McpControlCodes.PRECONDITION_FAILED, toolResult.codeName())
        assertTrue(toolResult.isError == true)
        val data = toolResult.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("NO_READABLE_CONTEXT", data.primitive("reason").content)
        assertTrue(harness.dispatcher.calls.isEmpty())
    }

    @Test
    fun playableSessionPredicateRequiresReaderBookAndCompletedChapter() {
        assertTrue(
            isPlayableReadAloudSession(
                hasReaderSession = true,
                bookUrl = "book://1",
                chapterBookUrl = "book://1",
                chapterCompleted = true,
            ),
        )
        assertFalse(
            isPlayableReadAloudSession(
                hasReaderSession = false,
                bookUrl = "book://1",
                chapterBookUrl = "book://1",
                chapterCompleted = true,
            ),
        )
        assertFalse(
            isPlayableReadAloudSession(
                hasReaderSession = true,
                bookUrl = null,
                chapterBookUrl = null,
                chapterCompleted = true,
            ),
        )
        assertFalse(
            isPlayableReadAloudSession(
                hasReaderSession = true,
                bookUrl = "   ",
                chapterBookUrl = "   ",
                chapterCompleted = true,
            ),
        )
        assertFalse(
            isPlayableReadAloudSession(
                hasReaderSession = true,
                bookUrl = "book://1",
                chapterBookUrl = "book://2",
                chapterCompleted = true,
            ),
        )
        assertFalse(
            isPlayableReadAloudSession(
                hasReaderSession = true,
                bookUrl = "book://1",
                chapterBookUrl = "book://1",
                chapterCompleted = false,
            ),
        )
    }

    @Test
    fun playDispatchesOnceAndAppliesWhenServiceStarts() = runBlocking {
        val harness = ReadAloudHarness(snapshot(running = false, paused = true))
        harness.onDispatch = { name ->
            if (name == "play") {
                harness.state = harness.state.copy(running = true, paused = false)
            }
        }
        val outcome = harness.adapter.control(McpReadAloudAction.PLAY)
        assertTrue(outcome is McpReadAloudOutcome.Result)
        val result = outcome as McpReadAloudOutcome.Result
        assertEquals("applied", result.status)
        assertFalse(result.before.snapshot.running)
        assertTrue(result.after.snapshot.running)
        assertFalse(result.after.snapshot.paused)
        assertEquals(listOf("play"), harness.dispatcher.calls)

        val toolHarness = ReadAloudHarness(snapshot(running = false, paused = true))
        toolHarness.onDispatch = { name ->
            if (name == "play") {
                toolHarness.state = toolHarness.state.copy(running = true, paused = false)
            }
        }
        val toolResult = toolHarness.tools.controlReadAloud("play")
        assertEquals("OK", toolResult.codeName())
        assertFalse(toolResult.isError == true)
        val data = toolResult.dataJson()
        assertEquals(
            setOf("schemaVersion", "actionId", "action", "status", "before", "after"),
            data.keys,
        )
        assertEquals(1, data.primitive("schemaVersion").content.toInt())
        assertEquals("ra-fixed", data.primitive("actionId").content)
        assertEquals("play", data.primitive("action").content)
        assertEquals("applied", data.primitive("status").content)
        val before = data.getValue("before").jsonObject
        val after = data.getValue("after").jsonObject
        assertFalse(before.primitive("running").content.toBoolean())
        assertTrue(after.primitive("running").content.toBoolean())
        assertFalse(after.primitive("paused").content.toBoolean())
        assertEquals(listOf("play"), toolHarness.dispatcher.calls)
    }

    @Test
    fun playNotObservedReportsAcceptedAndBackgroundReturnsServiceUnavailable() = runBlocking {
        val acceptedHarness = ReadAloudHarness(
            snapshot(running = false, paused = true),
            playable = true,
            foreground = true,
        )
        val outcome = acceptedHarness.adapter.control(McpReadAloudAction.PLAY)
        assertTrue(outcome is McpReadAloudOutcome.Result)
        val result = outcome as McpReadAloudOutcome.Result
        assertEquals("accepted", result.status)
        assertFalse(result.after.snapshot.running)
        assertEquals(listOf("play"), acceptedHarness.dispatcher.calls)

        val backgroundHarness = ReadAloudHarness(
            snapshot(running = false, paused = true),
            playable = true,
            foreground = false,
        )
        val background = backgroundHarness.adapter.control(McpReadAloudAction.PLAY)
        assertTrue(background is McpReadAloudOutcome.Failure)
        val failure = (background as McpReadAloudOutcome.Failure).failure
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, failure.code)
        assertEquals("APP_IN_BACKGROUND", failure.reason)
        assertTrue(failure.guidance!!.contains("前台"))
        assertTrue(backgroundHarness.dispatcher.calls.isEmpty())
    }

    @Test
    fun pauseResumeStopWhenNotRunningReturnUnchangedWithoutDispatch() = runBlocking {
        listOf(
            McpReadAloudAction.PAUSE,
            McpReadAloudAction.RESUME,
            McpReadAloudAction.STOP,
        ).forEach { action ->
            val harness = ReadAloudHarness(snapshot(running = false, paused = true))
            val outcome = harness.adapter.control(action)
            assertTrue(action.wire, outcome is McpReadAloudOutcome.Result)
            val result = outcome as McpReadAloudOutcome.Result
            assertEquals(action.wire, "unchanged", result.status)
            assertEquals(action.wire, result.before, result.after)
            assertTrue(action.wire, harness.dispatcher.calls.isEmpty())
        }

        val harness = ReadAloudHarness(snapshot(running = false, paused = true))
        val toolResult = harness.tools.controlReadAloud("pause")
        assertEquals("OK", toolResult.codeName())
        val data = toolResult.dataJson()
        assertEquals("pause", data.primitive("action").content)
        assertEquals("unchanged", data.primitive("status").content)
        assertEquals(data.getValue("before"), data.getValue("after"))
        assertTrue(harness.dispatcher.calls.isEmpty())
    }

    @Test
    fun pauseResumeStopDispatchAndApplyWhenServiceUpdates() = runBlocking {
        val pauseHarness = ReadAloudHarness(snapshot(running = true, paused = false))
        pauseHarness.onDispatch = { name ->
            if (name == "pause") pauseHarness.state = pauseHarness.state.copy(paused = true)
        }
        val pause = pauseHarness.adapter.control(McpReadAloudAction.PAUSE) as McpReadAloudOutcome.Result
        assertEquals("applied", pause.status)
        assertFalse(pause.before.snapshot.paused)
        assertTrue(pause.after.snapshot.paused)
        assertEquals(listOf("pause"), pauseHarness.dispatcher.calls)

        val resumeHarness = ReadAloudHarness(snapshot(running = true, paused = true))
        resumeHarness.onDispatch = { name ->
            if (name == "resume") resumeHarness.state = resumeHarness.state.copy(paused = false)
        }
        val resume = resumeHarness.adapter.control(McpReadAloudAction.RESUME) as McpReadAloudOutcome.Result
        assertEquals("applied", resume.status)
        assertTrue(resume.before.snapshot.paused)
        assertFalse(resume.after.snapshot.paused)
        assertEquals(listOf("resume"), resumeHarness.dispatcher.calls)

        val stopHarness = ReadAloudHarness(snapshot(running = true, paused = false))
        stopHarness.onDispatch = { name ->
            if (name == "stop") {
                stopHarness.state = stopHarness.state.copy(running = false, paused = true)
            }
        }
        val stop = stopHarness.adapter.control(McpReadAloudAction.STOP) as McpReadAloudOutcome.Result
        assertEquals("applied", stop.status)
        assertTrue(stop.before.snapshot.running)
        assertFalse(stop.after.snapshot.running)
        assertEquals(listOf("stop"), stopHarness.dispatcher.calls)

        // Service state unchanged -> accepted, never reported as applied.
        val unobservedHarness = ReadAloudHarness(snapshot(running = true, paused = false))
        val unobserved = unobservedHarness.adapter.control(McpReadAloudAction.PAUSE) as McpReadAloudOutcome.Result
        assertEquals("accepted", unobserved.status)
        assertFalse(unobserved.after.snapshot.paused)
        assertEquals(listOf("pause"), unobservedHarness.dispatcher.calls)
    }

    @Test
    fun paragraphAndChapterNavigationDispatchOnceAndApplyOnStateChange() = runBlocking {
        val harness = ReadAloudHarness(
            snapshot(running = true, paused = false, chapterIndex = 1, chapterPosition = 100),
        )
        harness.onDispatch = { name ->
            harness.state = when (name) {
                "nextParagraph" -> harness.state.copy(chapterPosition = 110)
                "prevParagraph" -> harness.state.copy(chapterPosition = 100)
                "nextChapter" -> harness.state.copy(chapterIndex = 2, chapterPosition = 0)
                "prevChapter" -> harness.state.copy(chapterIndex = 1, chapterPosition = 0)
                else -> harness.state
            }
        }
        val nextParagraph = harness.adapter.control(McpReadAloudAction.NEXT_PARAGRAPH) as McpReadAloudOutcome.Result
        assertEquals("applied", nextParagraph.status)
        assertEquals(110, nextParagraph.after.snapshot.chapterPosition)

        val prevParagraph = harness.adapter.control(McpReadAloudAction.PREV_PARAGRAPH) as McpReadAloudOutcome.Result
        assertEquals("applied", prevParagraph.status)
        assertEquals(100, prevParagraph.after.snapshot.chapterPosition)

        val nextChapter = harness.adapter.control(McpReadAloudAction.NEXT_CHAPTER) as McpReadAloudOutcome.Result
        assertEquals("applied", nextChapter.status)
        assertEquals(2, nextChapter.after.snapshot.chapterIndex)

        val prevChapter = harness.adapter.control(McpReadAloudAction.PREV_CHAPTER) as McpReadAloudOutcome.Result
        assertEquals("applied", prevChapter.status)
        assertEquals(1, prevChapter.after.snapshot.chapterIndex)
        assertEquals(
            listOf("nextParagraph", "prevParagraph", "nextChapter", "prevChapter"),
            harness.dispatcher.calls,
        )

        val unobservedHarness = ReadAloudHarness(
            snapshot(running = true, paused = false, chapterIndex = 1, chapterPosition = 100),
        )
        val unobserved = unobservedHarness.adapter.control(McpReadAloudAction.NEXT_PARAGRAPH) as McpReadAloudOutcome.Result
        assertEquals("accepted", unobserved.status)
        assertEquals(100, unobserved.after.snapshot.chapterPosition)
        assertEquals(listOf("nextParagraph"), unobservedHarness.dispatcher.calls)
    }

    @Test
    fun navigationActionsWhenNotRunningReturnUnchangedWithoutDispatch() = runBlocking {
        listOf(
            McpReadAloudAction.NEXT_PARAGRAPH,
            McpReadAloudAction.PREV_PARAGRAPH,
            McpReadAloudAction.NEXT_CHAPTER,
            McpReadAloudAction.PREV_CHAPTER,
        ).forEach { action ->
            val harness = ReadAloudHarness(snapshot(running = false, paused = true))
            val outcome = harness.adapter.control(action) as McpReadAloudOutcome.Result
            assertEquals(action.wire, "unchanged", outcome.status)
            assertEquals(action.wire, outcome.before, outcome.after)
            assertTrue(action.wire, harness.dispatcher.calls.isEmpty())
        }
    }

    @Test
    fun stateObjectShapeMatchesReadAloudStateAndSanitizesBookUrl() = runBlocking {
        val harness = ReadAloudHarness(
            snapshot(
                running = true,
                paused = false,
                bookUrl = "https://user:pass@example.test/books/1?token=secret#frag",
                chapterIndex = 2,
                chapterPosition = 55,
                engineKind = "bogus",
                limitations = listOf("x".repeat(600)),
            ),
        )
        harness.onDispatch = { name ->
            if (name == "pause") harness.state = harness.state.copy(paused = true)
        }
        val toolResult = harness.tools.controlReadAloud("pause")
        assertEquals("OK", toolResult.codeName())
        val data = toolResult.dataJson()
        assertEquals("applied", data.primitive("status").content)
        val before = data.getValue("before").jsonObject
        assertEquals(
            setOf(
                "capturedAtEpochMs",
                "running",
                "paused",
                "bookUrl",
                "chapterIndex",
                "chapterPosition",
                "engineKind",
                "limitations",
            ),
            before.keys,
        )
        assertTrue(before.primitive("capturedAtEpochMs").content.toLong() > 0L)
        assertTrue(before.primitive("running").content.toBoolean())
        assertFalse(before.primitive("paused").content.toBoolean())
        val bookUrl = before.primitive("bookUrl").content
        assertEquals("https://example.test/books/1", bookUrl)
        assertFalse(bookUrl.contains("secret"))
        assertFalse(bookUrl.contains("user"))
        assertFalse(bookUrl.contains("pass"))
        assertEquals(2, before.primitive("chapterIndex").content.toInt())
        assertEquals(55, before.primitive("chapterPosition").content.toInt())
        assertEquals("unknown", before.primitive("engineKind").content)
        val limitations = before.getValue("limitations").jsonArray
        assertEquals(1, limitations.size)
        val limitation = limitations.single().jsonPrimitive.content
        assertTrue(limitation.length <= 512)
        assertTrue(limitation.toByteArray(Charsets.UTF_8).size <= 512)
        val after = data.getValue("after").jsonObject
        assertTrue(after.primitive("paused").content.toBoolean())
    }

    @Test
    fun dispatchFailureIsReportedAsServiceUnavailable() = runBlocking {
        val harness = ReadAloudHarness(
            snapshot(running = false, paused = true),
            playable = true,
            foreground = true,
        )
        harness.dispatcher.failure = IllegalStateException("foreground service start blocked")
        val outcome = harness.adapter.control(McpReadAloudAction.PLAY)
        assertTrue(outcome is McpReadAloudOutcome.Failure)
        val failure = (outcome as McpReadAloudOutcome.Failure).failure
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, failure.code)
        assertEquals("READ_ALOUD_DISPATCH_FAILED", failure.reason)
        assertTrue(failure.guidance!!.contains("前台"))
        assertEquals(listOf("play"), harness.dispatcher.calls)
    }
}
