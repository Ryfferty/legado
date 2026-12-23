package io.legado.app.web.mcp

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isLocal
import io.legado.app.model.ReadBook
import io.legado.app.model.ReadManga
import io.legado.app.model.localBook.LocalBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Callable

internal data class McpProgressTriple(
    val chapterIndex: Int,
    val chapterPosition: Int,
    val updatedAtEpochMs: Long,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("chapterIndex", chapterIndex)
        put("chapterPosition", chapterPosition)
        put("updatedAtEpochMs", updatedAtEpochMs)
    }
}

internal data class McpReadingProgressRequest(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterPosition: Int,
    val expected: McpProgressTriple,
)

internal sealed interface McpReadingProgressOutcome {
    data class Success(
        val bookUrl: String,
        val old: McpProgressTriple,
        val current: McpProgressTriple,
        val changed: Boolean,
    ) : McpReadingProgressOutcome {
        fun toJson(): JsonObject = buildJsonObject {
            put("schemaVersion", 1)
            put("bookUrl", bookUrl)
            put("old", old.toJson())
            put("current", current.toJson())
            put("changed", changed)
        }
    }

    data class Failure(
        val failure: McpFailure,
    ) : McpReadingProgressOutcome
}

internal interface McpReadingProgressBackend {
    fun isActiveReadingSession(bookUrl: String): Boolean

    fun <T> runInTransaction(block: () -> T): T

    fun findBook(bookUrl: String): Book?

    fun findChapter(bookUrl: String, chapterIndex: Int): BookChapter?

    fun readChapterContent(book: Book, chapter: BookChapter): String?

    fun updateBookProgress(
        book: Book,
        chapterIndex: Int,
        chapterPosition: Int,
        updatedAtEpochMs: Long,
    )
}

/**
 * Pure predicate for the active reading session: a text or manga Reader holds
 * this bookUrl (callback registered) — then `set_reading_progress` rejects the
 * whole operation instead of writing DB while the reader owns in-memory state.
 */
internal fun isActiveReadingSession(
    bookUrl: String,
    readCallbackPresent: Boolean,
    readBookUrl: String?,
    mangaCallbackPresent: Boolean,
    mangaBookUrl: String?,
): Boolean = (readCallbackPresent && readBookUrl == bookUrl) ||
    (mangaCallbackPresent && mangaBookUrl == bookUrl)

private fun productionActiveReadingSession(bookUrl: String): Boolean =
    isActiveReadingSession(
        bookUrl = bookUrl,
        readCallbackPresent = ReadBook.callBack != null,
        readBookUrl = ReadBook.book?.bookUrl,
        mangaCallbackPresent = ReadManga.mCallback != null,
        mangaBookUrl = ReadManga.book?.bookUrl,
    )

private const val LOCAL_CONTENT_FAILURE_PREFIX = "获取本地书籍内容失败"

/**
 * Content read used only to validate `chapterPosition`: it never downloads,
 * repairs or materializes remote chapters. Persisted chapter cache is read
 * through the strict read-only [BookHelp.readCachedContent]; local books may
 * additionally read their local file (still offline and read-only).
 */
internal fun readProgressChapterContent(book: Book, chapter: BookChapter): String? {
    val cached = runCatching { BookHelp.readCachedContent(book, chapter) }.getOrNull()
    if (!cached.isNullOrEmpty()) return cached
    if (!book.isLocal) return null
    val local = runCatching { LocalBook.getContent(book, chapter) }.getOrNull()
    if (local.isNullOrEmpty() || local.startsWith(LOCAL_CONTENT_FAILURE_PREFIX)) return null
    return local
}

internal class AndroidMcpReadingProgressBackend(
    private val activeSessionProvider: (String) -> Boolean = ::productionActiveReadingSession,
    private val contentReader: (Book, BookChapter) -> String? = ::readProgressChapterContent,
) : McpReadingProgressBackend {

    override fun isActiveReadingSession(bookUrl: String): Boolean =
        activeSessionProvider(bookUrl)

    override fun <T> runInTransaction(block: () -> T): T =
        appDb.runInTransaction(Callable { block() })

    override fun findBook(bookUrl: String): Book? =
        appDb.bookDao.getBook(bookUrl)

    override fun findChapter(bookUrl: String, chapterIndex: Int): BookChapter? =
        appDb.bookChapterDao.getChapter(bookUrl, chapterIndex)

    override fun readChapterContent(book: Book, chapter: BookChapter): String? =
        contentReader(book, chapter)

    override fun updateBookProgress(
        book: Book,
        chapterIndex: Int,
        chapterPosition: Int,
        updatedAtEpochMs: Long,
    ) {
        // Only the three progress fields change; every other column keeps its
        // in-transaction snapshot value. No WebDAV upload is triggered here.
        appDb.bookDao.update(
            book.copy(
                durChapterIndex = chapterIndex,
                durChapterPos = chapterPosition,
                durChapterTime = updatedAtEpochMs,
            ),
        )
    }
}

/**
 * Local-only reading progress CAS store behind `set_reading_progress`.
 *
 * - Active reader session for the book -> PRECONDITION_FAILED with zero DB
 *   writes.
 * - Existing book, chapter in the directory and cached chapter content are
 *   required; a missing chapter/content is NOT_FOUND and never triggers a
 *   download.
 * - CAS compares the persisted triple (durChapterIndex / durChapterPos /
 *   durChapterTime) with `expected` inside one DB transaction, then writes the
 *   target and returns the persisted triple. Same-target no-op writes the same
 *   values, does not advance the timestamp and reports `changed:false`.
 * - Never triggers the legacy WebDAV-uploading save path and never touches the
 *   active reader's in-memory state.
 */
internal class McpReadingProgressStore(
    private val backend: McpReadingProgressBackend = AndroidMcpReadingProgressBackend(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private class ProgressAbort(val failure: McpFailure) : RuntimeException(failure.message)

    suspend fun write(request: McpReadingProgressRequest): McpReadingProgressOutcome = try {
        withContext(ioDispatcher) { writeInternal(request) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        fail(
            code = McpControlCodes.IO_FAILED,
            message = boundedMessage(error.localizedMessage, "写入阅读进度失败"),
            reason = "PROGRESS_WRITE_FAILED",
        )
    }

    private fun writeInternal(request: McpReadingProgressRequest): McpReadingProgressOutcome {
        val active = try {
            backend.isActiveReadingSession(request.bookUrl)
        } catch (error: Exception) {
            return fail(
                code = McpControlCodes.IO_FAILED,
                message = boundedMessage(error.localizedMessage, "读取阅读会话状态失败"),
                reason = "SESSION_CHECK_FAILED",
            )
        }
        if (active) {
            return fail(
                code = McpControlCodes.PRECONDITION_FAILED,
                message = "该书存在活动阅读会话，无法写入阅读进度",
                reason = "ACTIVE_READING_SESSION",
                guidance = "等待用户退出该书阅读界面后重试",
            )
        }

        val book = try {
            backend.findBook(request.bookUrl)
        } catch (error: Exception) {
            return fail(
                code = McpControlCodes.IO_FAILED,
                message = boundedMessage(error.localizedMessage, "读取书籍失败"),
                reason = "BOOK_READ_FAILED",
            )
        }
        if (book == null) {
            return fail(
                code = McpControlCodes.NOT_FOUND,
                message = "未找到书籍：${request.bookUrl}",
                reason = "BOOK_NOT_FOUND",
            )
        }

        val chapter = try {
            backend.findChapter(request.bookUrl, request.chapterIndex)
        } catch (error: Exception) {
            return fail(
                code = McpControlCodes.IO_FAILED,
                message = boundedMessage(error.localizedMessage, "读取目录失败"),
                reason = "CHAPTER_READ_FAILED",
            )
        }
        if (chapter == null) {
            return fail(
                code = McpControlCodes.NOT_FOUND,
                message = "目录中不存在章节 index=${request.chapterIndex}",
                reason = "CHAPTER_NOT_FOUND",
            )
        }

        val content = try {
            backend.readChapterContent(book, chapter)
        } catch (error: Exception) {
            return fail(
                code = McpControlCodes.IO_FAILED,
                message = boundedMessage(error.localizedMessage, "读取章节缓存失败"),
                reason = "CONTENT_READ_FAILED",
            )
        }
        if (content == null) {
            return fail(
                code = McpControlCodes.NOT_FOUND,
                message = "章节正文未缓存，无法校验章节位置；本工具不下载正文",
                reason = "CONTENT_NOT_CACHED",
                guidance = "请先在应用内加载或缓存该章节后重试",
            )
        }

        if (request.chapterPosition > content.length) {
            return fail(
                code = McpControlCodes.INVALID_REQUEST,
                message = "chapterPosition 超出本章正文长度 ${content.length}",
                reason = "POSITION_OUT_OF_RANGE",
            )
        }

        return try {
            backend.runInTransaction { writeInTransaction(request) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (abort: ProgressAbort) {
            McpReadingProgressOutcome.Failure(abort.failure)
        } catch (error: Exception) {
            fail(
                code = McpControlCodes.IO_FAILED,
                message = boundedMessage(error.localizedMessage, "写入阅读进度失败"),
                reason = "PROGRESS_WRITE_FAILED",
            )
        }
    }

    private fun writeInTransaction(
        request: McpReadingProgressRequest,
    ): McpReadingProgressOutcome {
        val book = backend.findBook(request.bookUrl)
            ?: throw ProgressAbort(
                McpFailure(
                    code = McpControlCodes.NOT_FOUND,
                    message = "未找到书籍：${request.bookUrl}",
                    reason = "BOOK_NOT_FOUND",
                ),
            )
        val old = McpProgressTriple(
            chapterIndex = book.durChapterIndex,
            chapterPosition = book.durChapterPos,
            updatedAtEpochMs = book.durChapterTime,
        )
        if (old != request.expected) {
            return fail(
                code = McpControlCodes.PRECONDITION_FAILED,
                message = "expected 与当前阅读进度不一致",
                reason = "EXPECTED_PROGRESS_MISMATCH",
                guidance = "请先调用 get_reading_progress 获取最新进度后重试",
            )
        }
        val sameTarget = request.chapterIndex == old.chapterIndex &&
            request.chapterPosition == old.chapterPosition
        if (sameTarget) {
            // CAS matched and the target equals the persisted triple: writing
            // the same values is a legal no-op that reports changed=false.
            return McpReadingProgressOutcome.Success(
                bookUrl = request.bookUrl,
                old = old,
                current = old,
                changed = false,
            )
        }
        val now = clock()
        backend.updateBookProgress(
            book = book,
            chapterIndex = request.chapterIndex,
            chapterPosition = request.chapterPosition,
            updatedAtEpochMs = now,
        )
        val updated = backend.findBook(request.bookUrl)
            ?: throw ProgressAbort(
                McpFailure(
                    code = McpControlCodes.IO_FAILED,
                    message = "写入后无法读取阅读进度",
                    reason = "PROGRESS_WRITE_NOT_PERSISTED",
                ),
            )
        val current = McpProgressTriple(
            chapterIndex = updated.durChapterIndex,
            chapterPosition = updated.durChapterPos,
            updatedAtEpochMs = updated.durChapterTime,
        )
        if (current.chapterIndex != request.chapterIndex ||
            current.chapterPosition != request.chapterPosition ||
            current.updatedAtEpochMs != now
        ) {
            // Throwing inside the transaction rolls the DB write back.
            throw ProgressAbort(
                McpFailure(
                    code = McpControlCodes.IO_FAILED,
                    message = "写入后校验阅读进度失败，已回滚",
                    reason = "PROGRESS_WRITE_NOT_PERSISTED",
                ),
            )
        }
        return McpReadingProgressOutcome.Success(
            bookUrl = request.bookUrl,
            old = old,
            current = current,
            changed = true,
        )
    }

    private fun fail(
        code: String,
        message: String,
        reason: String,
        guidance: String? = null,
    ): McpReadingProgressOutcome.Failure = McpReadingProgressOutcome.Failure(
        McpFailure(
            code = code,
            message = message,
            reason = reason,
            guidance = guidance,
        ),
    )

    private fun boundedMessage(message: String?, fallback: String): String {
        val raw = message?.takeIf { it.isNotBlank() } ?: fallback
        val safe = McpDiagnosticRedaction.redactAndTruncate(raw, 512).first
        return safe.ifBlank { fallback }
    }
}
