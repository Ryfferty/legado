package io.legado.app.web.mcp

import io.legado.app.help.LifecycleHelp
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splitties.init.appCtx

internal enum class McpReadAloudAction(val wire: String) {
    PLAY("play"),
    PAUSE("pause"),
    RESUME("resume"),
    STOP("stop"),
    NEXT_PARAGRAPH("next_paragraph"),
    PREV_PARAGRAPH("prev_paragraph"),
    NEXT_CHAPTER("next_chapter"),
    PREV_CHAPTER("prev_chapter");

    companion object {
        fun parse(raw: String): McpReadAloudAction? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal data class McpReadAloudSnapshot(
    val running: Boolean,
    val paused: Boolean,
    val bookUrl: String?,
    val chapterIndex: Int?,
    val chapterPosition: Int?,
    val engineKind: String,
    val limitations: List<String>,
)

/**
 * State object used for `control_read_aloud.before/after`. Its fields mirror
 * `get_read_aloud_state` (without the outer `schemaVersion`): capturedAtEpochMs,
 * running, paused, bookUrl, chapterIndex, chapterPosition, engineKind,
 * limitations.
 */
internal data class McpReadAloudStateView(
    val capturedAtEpochMs: Long,
    val snapshot: McpReadAloudSnapshot,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("capturedAtEpochMs", capturedAtEpochMs)
        put("running", snapshot.running)
        put("paused", snapshot.paused)
        put("bookUrl", snapshot.bookUrl?.let { JsonPrimitive(it) } ?: JsonNull)
        put(
            "chapterIndex",
            snapshot.chapterIndex?.let { JsonPrimitive(it) } ?: JsonNull,
        )
        put(
            "chapterPosition",
            snapshot.chapterPosition?.let { JsonPrimitive(it) } ?: JsonNull,
        )
        put("engineKind", snapshot.engineKind)
        putJsonArray("limitations") {
            snapshot.limitations.forEach { add(JsonPrimitive(it)) }
        }
    }
}

/** Pure seam over the existing ReadAloud.kt entry points (lines 112/194/202/210/218/226/234/242). */
internal interface McpReadAloudDispatcher {
    fun play()
    fun pause()
    fun resume()
    fun stop()
    fun prevParagraph()
    fun nextParagraph()
    fun prevChapter()
    fun nextChapter()
}

internal object AndroidMcpReadAloudDispatcher : McpReadAloudDispatcher {
    override fun play() {
        ReadAloud.play(appCtx)
    }

    override fun pause() {
        ReadAloud.pause(appCtx)
    }

    override fun resume() {
        ReadAloud.resume(appCtx)
    }

    override fun stop() {
        ReadAloud.stop(appCtx)
    }

    override fun prevParagraph() {
        ReadAloud.prevParagraph(appCtx)
    }

    override fun nextParagraph() {
        ReadAloud.nextParagraph(appCtx)
    }

    override fun prevChapter() {
        ReadAloud.prevChapter(appCtx)
    }

    override fun nextChapter() {
        ReadAloud.nextChapter(appCtx)
    }
}

/**
 * Pure precondition predicate for `play`: an active text-reader session (a
 * registered reader callback) holding this book, and the reader has a
 * completed (cached body loaded) chapter for the same book.
 */
internal fun isPlayableReadAloudSession(
    hasReaderSession: Boolean,
    bookUrl: String?,
    chapterBookUrl: String?,
    chapterCompleted: Boolean,
): Boolean = hasReaderSession &&
    !bookUrl.isNullOrBlank() &&
    chapterBookUrl == bookUrl &&
    chapterCompleted

internal fun hasPlayableReadAloudSession(): Boolean {
    val book = ReadBook.book ?: return false
    val chapter = ReadBook.curTextChapter ?: return false
    return isPlayableReadAloudSession(
        hasReaderSession = ReadBook.callBack != null,
        bookUrl = book.bookUrl,
        chapterBookUrl = chapter.chapter.bookUrl,
        chapterCompleted = chapter.isCompleted,
    )
}

internal sealed interface McpReadAloudOutcome {
    data class Result(
        val status: String,
        val before: McpReadAloudStateView,
        val after: McpReadAloudStateView,
    ) : McpReadAloudOutcome

    data class Failure(
        val failure: McpFailure,
    ) : McpReadAloudOutcome
}

/**
 * Adapter for `control_read_aloud`.
 *
 * Every action maps to exactly one existing ReadAloud entry point. `play` only
 * works when a reader session has the book open with cached/completed body
 * content; it never opens a book, starts network work or switches the TTS
 * engine. Non-running pause/resume/stop/paragraph/chapter actions return
 * `unchanged` without dispatching. Because the original ReadAloud methods may
 * swallow launch exceptions, success is decided by observing the service state
 * afterwards: `applied` only when the expected state is observed, `accepted`
 * when the request was dispatched but the state did not confirm within the
 * bounded observation window.
 */
internal class McpReadAloudAdapter(
    private val dispatcher: McpReadAloudDispatcher = AndroidMcpReadAloudDispatcher,
    private val stateProvider: () -> McpReadAloudSnapshot = {
        val state = AndroidMcpDiagnosticsDefaults.readAloud()
        McpReadAloudSnapshot(
            running = state.running,
            paused = state.paused,
            bookUrl = state.bookUrl,
            chapterIndex = state.chapterIndex,
            chapterPosition = state.chapterPosition,
            engineKind = state.engineKind,
            limitations = state.limitations,
        )
    },
    private val playableContextProvider: () -> Boolean = ::hasPlayableReadAloudSession,
    private val foregroundProvider: () -> Boolean = { LifecycleHelp.snapshot().foreground },
    private val mainDispatcher: CoroutineDispatcher? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val observeTimeoutMs: Long = 2_000L,
    private val pollIntervalMs: Long = 25L,
) {

    suspend fun control(action: McpReadAloudAction): McpReadAloudOutcome {
        val before = readState()
        return when (action) {
            McpReadAloudAction.PLAY -> handlePlay(before)

            McpReadAloudAction.PAUSE -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.pause() },
                expected = { it.running && it.paused },
            )

            McpReadAloudAction.RESUME -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.resume() },
                expected = { it.running && !it.paused },
            )

            McpReadAloudAction.STOP -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.stop() },
                expected = { !it.running },
            )

            McpReadAloudAction.NEXT_PARAGRAPH -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.nextParagraph() },
                expected = { positionChanged(before.snapshot, it) },
            )

            McpReadAloudAction.PREV_PARAGRAPH -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.prevParagraph() },
                expected = { positionChanged(before.snapshot, it) },
            )

            McpReadAloudAction.NEXT_CHAPTER -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.nextChapter() },
                expected = { chapterChanged(before.snapshot, it) },
            )

            McpReadAloudAction.PREV_CHAPTER -> handleSimple(
                before = before,
                dispatchAction = { dispatcher.prevChapter() },
                expected = { chapterChanged(before.snapshot, it) },
            )
        }
    }

    private suspend fun handlePlay(before: McpReadAloudStateView): McpReadAloudOutcome {
        val playable = runCatching { playableContextProvider() }.getOrDefault(false)
        if (!playable) {
            return McpReadAloudOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.PRECONDITION_FAILED,
                    message = "当前没有已打开且正文已缓存的阅读会话，无法开始朗读",
                    reason = "NO_READABLE_CONTEXT",
                    guidance = "请先在阅读界面打开正文已缓存的书籍后再重试；本工具不会隐式开书、联网或切换引擎",
                ),
            )
        }
        if (!before.snapshot.running && !appForeground()) {
            return McpReadAloudOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.SERVICE_UNAVAILABLE,
                    message = "应用处于后台，无法启动朗读服务",
                    reason = "APP_IN_BACKGROUND",
                    guidance = "请将应用置于前台后重试",
                ),
            )
        }
        val dispatchError = dispatchOnMain { dispatcher.play() }
        if (dispatchError != null) return dispatchFailure(dispatchError)
        val after = observe { it.running && !it.paused }
        val applied = after.snapshot.running && !after.snapshot.paused
        return McpReadAloudOutcome.Result(
            status = if (applied) "applied" else "accepted",
            before = before,
            after = after,
        )
    }

    private suspend fun handleSimple(
        before: McpReadAloudStateView,
        dispatchAction: () -> Unit,
        expected: (McpReadAloudSnapshot) -> Boolean,
    ): McpReadAloudOutcome {
        if (!before.snapshot.running) {
            return McpReadAloudOutcome.Result("unchanged", before, before)
        }
        val dispatchError = dispatchOnMain(dispatchAction)
        if (dispatchError != null) return dispatchFailure(dispatchError)
        val after = observe(expected)
        val applied = expected(after.snapshot)
        return McpReadAloudOutcome.Result(
            status = if (applied) "applied" else "accepted",
            before = before,
            after = after,
        )
    }

    private fun dispatchFailure(error: Exception): McpReadAloudOutcome.Failure {
        val message = McpDiagnosticRedaction.redactAndTruncate(
            error.localizedMessage ?: "朗读控制请求失败",
            512,
        ).first.ifBlank { "朗读控制请求失败" }
        return McpReadAloudOutcome.Failure(
            McpFailure(
                code = McpControlCodes.SERVICE_UNAVAILABLE,
                message = message,
                reason = "READ_ALOUD_DISPATCH_FAILED",
                guidance = "请将应用置于前台后重试",
            ),
        )
    }

    private fun appForeground(): Boolean =
        runCatching { foregroundProvider() }.getOrDefault(false)

    private suspend fun dispatchOnMain(action: () -> Unit): Exception? = try {
        val dispatcher = mainDispatcher ?: Dispatchers.Main.immediate
        withContext(dispatcher) { action() }
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error
    }

    private fun readState(): McpReadAloudStateView {
        val capturedAt = wallClock()
        val normalized = normalize(stateProvider())
        return McpReadAloudStateView(capturedAt, normalized)
    }

    private suspend fun observe(
        expected: (McpReadAloudSnapshot) -> Boolean,
    ): McpReadAloudStateView {
        var current = readState()
        if (expected(current.snapshot)) return current
        val deadline = wallClock() + observeTimeoutMs
        while (wallClock() < deadline) {
            delay(pollIntervalMs)
            current = readState()
            if (expected(current.snapshot)) return current
        }
        return current
    }

    private fun normalize(snapshot: McpReadAloudSnapshot): McpReadAloudSnapshot {
        val safeBookUrl = snapshot.bookUrl
            ?.let { McpDiagnosticRedaction.sanitizeUrlKeepPath(it) }
            ?.takeIf { it.isNotEmpty() }
        val engineKind = snapshot.engineKind.takeIf { it in ENGINE_KINDS } ?: "unknown"
        val limitations = snapshot.limitations.take(MAX_LIMITATIONS).map { line ->
            McpDiagnosticRedaction.redactAndTruncate(line, 512).first
        }
        return snapshot.copy(
            bookUrl = safeBookUrl,
            engineKind = engineKind,
            limitations = limitations,
        )
    }

    private fun positionChanged(
        before: McpReadAloudSnapshot,
        after: McpReadAloudSnapshot,
    ): Boolean = before.chapterIndex != after.chapterIndex ||
        before.chapterPosition != after.chapterPosition

    private fun chapterChanged(
        before: McpReadAloudSnapshot,
        after: McpReadAloudSnapshot,
    ): Boolean = before.chapterIndex != after.chapterIndex

    private companion object {
        const val MAX_LIMITATIONS = 8
        val ENGINE_KINDS = setOf("system", "http", "pack", "unknown")
    }
}
