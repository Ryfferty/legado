package io.legado.app.web.mcp

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpReadingProgressStoreTest {

    private class FakeProgressBackend : McpReadingProgressBackend {
        val books = LinkedHashMap<String, Book>()
        val chapters = HashMap<Pair<String, Int>, BookChapter>()
        val contents = HashMap<Pair<String, Int>, String>()
        var activeBookUrl: String? = null
        var transactionCount = 0
        var inTransaction = false
        val updates = mutableListOf<Triple<Int, Int, Long>>()
        var skipPersist = false
        var updateFailure: Exception? = null
        var findBookCalls = 0
        var contentReads = 0

        override fun isActiveReadingSession(bookUrl: String): Boolean =
            activeBookUrl == bookUrl

        override fun <T> runInTransaction(block: () -> T): T {
            transactionCount++
            check(!inTransaction) { "nested transaction" }
            inTransaction = true
            try {
                return block()
            } finally {
                inTransaction = false
            }
        }

        override fun findBook(bookUrl: String): Book? {
            findBookCalls++
            return books[bookUrl]
        }

        override fun findChapter(bookUrl: String, chapterIndex: Int): BookChapter? =
            chapters[bookUrl to chapterIndex]

        override fun readChapterContent(book: Book, chapter: BookChapter): String? {
            contentReads++
            return contents[book.bookUrl to chapter.index]
        }

        override fun updateBookProgress(
            book: Book,
            chapterIndex: Int,
            chapterPosition: Int,
            updatedAtEpochMs: Long,
        ) {
            check(inTransaction) { "progress update outside transaction" }
            updateFailure?.let { throw it }
            updates += Triple(chapterIndex, chapterPosition, updatedAtEpochMs)
            if (!skipPersist) {
                books[book.bookUrl] = book.copy(
                    durChapterIndex = chapterIndex,
                    durChapterPos = chapterPosition,
                    durChapterTime = updatedAtEpochMs,
                )
            }
        }
    }

    private fun book(
        url: String = BOOK_URL,
        chapterIndex: Int = 0,
        chapterPosition: Int = 0,
        updatedAt: Long = 1000L,
    ): Book = Book(
        bookUrl = url,
        originName = "demo.txt",
        name = "Demo",
        author = "Author",
        group = 7L,
        customTag = "tag",
        durChapterTitle = "第一章",
        durChapterIndex = chapterIndex,
        durChapterPos = chapterPosition,
        durChapterTime = updatedAt,
        totalChapterNum = 3,
        syncTime = 42L,
    )

    private fun chapter(bookUrl: String = BOOK_URL, index: Int = 0): BookChapter =
        BookChapter(
            url = "https://example.test/chapter/$index",
            title = "Chapter $index",
            bookUrl = bookUrl,
            index = index,
        )

    private fun request(
        chapterIndex: Int,
        chapterPosition: Int,
        expectedIndex: Int,
        expectedPosition: Int,
        expectedUpdatedAt: Long,
        bookUrl: String = BOOK_URL,
    ): McpReadingProgressRequest = McpReadingProgressRequest(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        chapterPosition = chapterPosition,
        expected = McpProgressTriple(
            chapterIndex = expectedIndex,
            chapterPosition = expectedPosition,
            updatedAtEpochMs = expectedUpdatedAt,
        ),
    )

    private fun store(
        backend: FakeProgressBackend,
        clock: () -> Long = { 5000L },
    ): McpReadingProgressStore = McpReadingProgressStore(
        backend = backend,
        clock = clock,
        ioDispatcher = Dispatchers.Unconfined,
    )

    private fun tools(store: McpReadingProgressStore): McpControlTools =
        McpControlTools(
            readingProgressStore = store,
            ioDispatcher = Dispatchers.Unconfined,
        )

    private fun defaultExpected(): JsonObject = buildJsonObject {
        put("chapterIndex", 0)
        put("chapterPosition", 0)
        put("updatedAtEpochMs", 1000L)
    }

    private fun args(
        bookUrl: JsonElement = JsonPrimitive(BOOK_URL),
        chapterIndex: JsonElement? = JsonPrimitive(0),
        chapterPosition: JsonElement? = JsonPrimitive(5),
        expected: JsonElement? = defaultExpected(),
        extra: Pair<String, JsonElement>? = null,
    ): JsonObject = buildJsonObject {
        put("bookUrl", bookUrl)
        if (chapterIndex != null) put("chapterIndex", chapterIndex)
        if (chapterPosition != null) put("chapterPosition", chapterPosition)
        if (expected != null) put("expected", expected)
        if (extra != null) put(extra.first, extra.second)
    }

    private fun JsonObject.primitive(key: String) = getValue(key).jsonPrimitive

    @Test
    fun writeUpdatesProgressAndTimestampInSingleTransaction() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book(
            chapterIndex = 0,
            chapterPosition = 0,
            updatedAt = 1000L,
        )
        backend.chapters[BOOK_URL to 2] = chapter(index = 2)
        backend.contents[BOOK_URL to 2] = "a".repeat(100)
        val original = backend.books.getValue(BOOK_URL)

        val outcome = store(backend).write(
            request(
                chapterIndex = 2,
                chapterPosition = 50,
                expectedIndex = 0,
                expectedPosition = 0,
                expectedUpdatedAt = 1000L,
            ),
        )
        assertTrue(outcome is McpReadingProgressOutcome.Success)
        val success = outcome as McpReadingProgressOutcome.Success
        assertEquals(McpProgressTriple(0, 0, 1000L), success.old)
        assertEquals(McpProgressTriple(2, 50, 5000L), success.current)
        assertTrue(success.changed)
        assertEquals(1, backend.transactionCount)
        assertEquals(listOf(Triple(2, 50, 5000L)), backend.updates.toList())

        val updated = backend.books.getValue(BOOK_URL)
        assertEquals(2, updated.durChapterIndex)
        assertEquals(50, updated.durChapterPos)
        assertEquals(5000L, updated.durChapterTime)
        // Other columns stay untouched in the single transaction snapshot.
        assertEquals(original.name, updated.name)
        assertEquals(original.author, updated.author)
        assertEquals(original.originName, updated.originName)
        assertEquals(original.group, updated.group)
        assertEquals(original.customTag, updated.customTag)
        assertEquals(original.durChapterTitle, updated.durChapterTitle)
        assertEquals(original.totalChapterNum, updated.totalChapterNum)
        assertEquals(original.syncTime, updated.syncTime)

        val data = success.toJson()
        assertEquals(
            setOf("schemaVersion", "bookUrl", "old", "current", "changed"),
            data.keys,
        )
        assertEquals(1, data.primitive("schemaVersion").content.toInt())
        assertEquals(BOOK_URL, data.primitive("bookUrl").content)
        for (field in listOf("old", "current")) {
            val obj = data.getValue(field).jsonObject
            assertEquals(
                setOf("chapterIndex", "chapterPosition", "updatedAtEpochMs"),
                obj.keys,
            )
        }
        assertEquals(0, data.getValue("old").jsonObject.primitive("chapterIndex").content.toInt())
        assertEquals(2, data.getValue("current").jsonObject.primitive("chapterIndex").content.toInt())
        assertEquals(50, data.getValue("current").jsonObject.primitive("chapterPosition").content.toInt())
        assertEquals(5000L, data.getValue("current").jsonObject.primitive("updatedAtEpochMs").long)
        assertTrue(data.primitive("changed").boolean)
    }

    @Test
    fun sameTargetRepeatIsNoOpSuccessWithoutAdvancingTimestamp() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book(chapterIndex = 1, chapterPosition = 20, updatedAt = 3000L)
        backend.chapters[BOOK_URL to 1] = chapter(index = 1)
        backend.contents[BOOK_URL to 1] = "b".repeat(100)
        val progressStore = store(backend) { 9000L }

        val first = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 20,
                expectedIndex = 1,
                expectedPosition = 20,
                expectedUpdatedAt = 3000L,
            ),
        )
        assertTrue(first is McpReadingProgressOutcome.Success)
        val firstSuccess = first as McpReadingProgressOutcome.Success
        assertFalse(firstSuccess.changed)
        assertEquals(McpProgressTriple(1, 20, 3000L), firstSuccess.old)
        assertEquals(McpProgressTriple(1, 20, 3000L), firstSuccess.current)
        assertTrue(backend.updates.isEmpty())
        assertEquals(1, backend.transactionCount)
        assertEquals(3000L, backend.books.getValue(BOOK_URL).durChapterTime)

        // Repeating the identical no-op is still a legal success.
        val repeat = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 20,
                expectedIndex = 1,
                expectedPosition = 20,
                expectedUpdatedAt = 3000L,
            ),
        ) as McpReadingProgressOutcome.Success
        assertFalse(repeat.changed)
        assertTrue(backend.updates.isEmpty())

        // A real change advances the timestamp in the same clock call.
        val changed = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 21,
                expectedIndex = 1,
                expectedPosition = 20,
                expectedUpdatedAt = 3000L,
            ),
        ) as McpReadingProgressOutcome.Success
        assertTrue(changed.changed)
        assertEquals(McpProgressTriple(1, 20, 3000L), changed.old)
        assertEquals(McpProgressTriple(1, 21, 9000L), changed.current)
        assertEquals(listOf(Triple(1, 21, 9000L)), backend.updates.toList())
    }

    @Test
    fun oldExpectedReplayAfterChangeFailsPreconditionWithoutWrite() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book(chapterIndex = 0, chapterPosition = 0, updatedAt = 1000L)
        backend.chapters[BOOK_URL to 1] = chapter(index = 1)
        backend.chapters[BOOK_URL to 2] = chapter(index = 2)
        backend.contents[BOOK_URL to 1] = "c".repeat(100)
        backend.contents[BOOK_URL to 2] = "c".repeat(100)
        var now = 5000L
        val progressStore = store(backend) { now }

        val first = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 10,
                expectedIndex = 0,
                expectedPosition = 0,
                expectedUpdatedAt = 1000L,
            ),
        ) as McpReadingProgressOutcome.Success
        assertTrue(first.changed)
        assertEquals(5000L, first.current.updatedAtEpochMs)
        assertEquals(1, backend.updates.size)

        // Replaying the old expected triple after the timestamp/value moved on fails.
        val replay = progressStore.write(
            request(
                chapterIndex = 2,
                chapterPosition = 20,
                expectedIndex = 0,
                expectedPosition = 0,
                expectedUpdatedAt = 1000L,
            ),
        )
        assertTrue(replay is McpReadingProgressOutcome.Failure)
        val replayFailure = (replay as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.PRECONDITION_FAILED, replayFailure.code)
        assertEquals("EXPECTED_PROGRESS_MISMATCH", replayFailure.reason)
        assertNotNull(replayFailure.guidance)
        assertEquals(1, backend.updates.size)
        assertEquals(book(chapterIndex = 1, chapterPosition = 10, updatedAt = 5000L).durChapterIndex, backend.books.getValue(BOOK_URL).durChapterIndex)

        // Same index/position but stale timestamp also fails CAS.
        val staleTimestamp = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 11,
                expectedIndex = 1,
                expectedPosition = 10,
                expectedUpdatedAt = 4999L,
            ),
        ) as McpReadingProgressOutcome.Failure
        assertEquals(McpControlCodes.PRECONDITION_FAILED, staleTimestamp.failure.code)
        assertEquals(1, backend.updates.size)

        // Same timestamp but wrong position fails CAS.
        val wrongPosition = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 11,
                expectedIndex = 1,
                expectedPosition = 9,
                expectedUpdatedAt = 5000L,
            ),
        ) as McpReadingProgressOutcome.Failure
        assertEquals(McpControlCodes.PRECONDITION_FAILED, wrongPosition.failure.code)
        assertEquals(1, backend.updates.size)

        now = 6000L
        val next = progressStore.write(
            request(
                chapterIndex = 1,
                chapterPosition = 11,
                expectedIndex = 1,
                expectedPosition = 10,
                expectedUpdatedAt = 5000L,
            ),
        ) as McpReadingProgressOutcome.Success
        assertTrue(next.changed)
        assertEquals(McpProgressTriple(1, 11, 6000L), next.current)
        assertEquals(2, backend.updates.size)
    }

    @Test
    fun activeReadingSessionRejectsWholeOperationWithZeroWrites() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book()
        backend.chapters[BOOK_URL to 0] = chapter()
        backend.contents[BOOK_URL to 0] = "d".repeat(50)
        backend.activeBookUrl = BOOK_URL

        val outcome = store(backend).write(
            request(0, 5, 0, 0, 1000L),
        )
        assertTrue(outcome is McpReadingProgressOutcome.Failure)
        val failure = (outcome as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.PRECONDITION_FAILED, failure.code)
        assertEquals("ACTIVE_READING_SESSION", failure.reason)
        assertEquals("等待用户退出该书阅读界面后重试", failure.guidance)
        assertEquals(0, backend.transactionCount)
        assertTrue(backend.updates.isEmpty())
        assertEquals(0, backend.findBookCalls)
        assertEquals(0, backend.contentReads)

        // An active session on another book does not block this book.
        backend.activeBookUrl = "https://example.test/other/book"
        val allowed = store(backend).write(
            request(0, 5, 0, 0, 1000L),
        )
        assertTrue(allowed is McpReadingProgressOutcome.Success)
        assertEquals(1, backend.updates.size)
    }

    @Test
    fun missingBookChapterOrContentReturnsNotFoundWithoutDownload() = runBlocking {
        val backend = FakeProgressBackend()
        val progressStore = store(backend)

        val noBook = progressStore.write(request(0, 5, 0, 0, 1000L))
        assertTrue(noBook is McpReadingProgressOutcome.Failure)
        assertEquals(McpControlCodes.NOT_FOUND, (noBook as McpReadingProgressOutcome.Failure).failure.code)
        assertEquals("BOOK_NOT_FOUND", noBook.failure.reason)
        assertEquals(0, backend.transactionCount)
        assertTrue(backend.updates.isEmpty())

        backend.books[BOOK_URL] = book()
        val noChapter = progressStore.write(request(0, 5, 0, 0, 1000L))
        assertTrue(noChapter is McpReadingProgressOutcome.Failure)
        val chapterFailure = (noChapter as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.NOT_FOUND, chapterFailure.code)
        assertEquals("CHAPTER_NOT_FOUND", chapterFailure.reason)
        assertEquals(0, backend.transactionCount)

        backend.chapters[BOOK_URL to 0] = chapter()
        val noContent = progressStore.write(request(0, 5, 0, 0, 1000L))
        assertTrue(noContent is McpReadingProgressOutcome.Failure)
        val contentFailure = (noContent as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.NOT_FOUND, contentFailure.code)
        assertEquals("CONTENT_NOT_CACHED", contentFailure.reason)
        assertNotNull(contentFailure.guidance)
        assertTrue(backend.updates.isEmpty())
        assertEquals(0, backend.transactionCount)
        assertEquals(1, backend.contentReads)
        assertEquals(1000L, backend.books.getValue(BOOK_URL).durChapterTime)
    }

    @Test
    fun positionOutsideCachedContentIsRejected() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book(chapterIndex = 0, chapterPosition = 0, updatedAt = 1000L)
        backend.chapters[BOOK_URL to 0] = chapter()
        backend.contents[BOOK_URL to 0] = "0123456789"
        val progressStore = store(backend)

        val tooFar = progressStore.write(request(0, 11, 0, 0, 1000L))
        assertTrue(tooFar is McpReadingProgressOutcome.Failure)
        val failure = (tooFar as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.INVALID_REQUEST, failure.code)
        assertEquals("POSITION_OUT_OF_RANGE", failure.reason)
        assertEquals(0, backend.transactionCount)
        assertTrue(backend.updates.isEmpty())

        // Position == content length is the inclusive end-of-chapter boundary.
        val atEnd = progressStore.write(request(0, 10, 0, 0, 1000L))
        assertTrue(atEnd is McpReadingProgressOutcome.Success)
        assertEquals(McpProgressTriple(0, 10, 5000L), (atEnd as McpReadingProgressOutcome.Success).current)

        val backToZero = progressStore.write(request(0, 0, 0, 10, 5000L))
        assertTrue(backToZero is McpReadingProgressOutcome.Success)
        assertEquals(McpProgressTriple(0, 0, 5000L), (backToZero as McpReadingProgressOutcome.Success).current)
        assertEquals(2, backend.updates.size)
    }

    @Test
    fun invalidArgumentsAreRejectedByToolBeforeStore() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book()
        backend.chapters[BOOK_URL to 0] = chapter()
        backend.contents[BOOK_URL to 0] = "e".repeat(100)
        val controlTools = tools(store(backend))

        val invalidCases = listOf(
            args(extra = null).let { buildJsonObject { put("bookUrl", BOOK_URL) } } to "missing-argument",
            args(bookUrl = JsonPrimitive("")) to "invalid-argument",
            args(bookUrl = JsonPrimitive(5)) to "invalid-argument",
            args(bookUrl = JsonPrimitive("x".repeat(MCP_MAX_BOOK_URL_BYTES + 1))) to "argument-too-long",
            args(chapterIndex = null) to "missing-argument",
            args(chapterIndex = JsonPrimitive(-1)) to "value-out-of-range",
            args(chapterIndex = JsonPrimitive(2_147_483_648L)) to "value-out-of-range",
            args(chapterIndex = JsonPrimitive("1")) to "invalid-value-type",
            args(chapterIndex = JsonPrimitive(1.5)) to "invalid-value-type",
            args(chapterIndex = JsonPrimitive(true)) to "invalid-value-type",
            args(chapterPosition = null) to "missing-argument",
            args(chapterPosition = JsonPrimitive(-1)) to "value-out-of-range",
            args(chapterPosition = JsonPrimitive("2")) to "invalid-value-type",
            args(expected = null) to "missing-argument",
            args(expected = JsonNull) to "invalid-value-type",
            args(expected = JsonPrimitive(5)) to "invalid-value-type",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                },
            ) to "missing-argument",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    put("updatedAtEpochMs", 1000L)
                    put("extra", 1)
                },
            ) to "unknown-argument",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    put("updatedAtEpochMs", -1)
                },
            ) to "value-out-of-range",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    put("updatedAtEpochMs", "1000")
                },
            ) to "invalid-value-type",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    put("updatedAtEpochMs", 1.5)
                },
            ) to "invalid-value-type",
            args(
                expected = buildJsonObject {
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    put("updatedAtEpochMs", MCP_MAX_SAFE_INTEGER + 1)
                },
            ) to "value-out-of-range",
            args(extra = "extra" to JsonPrimitive("x")) to "unknown-argument",
        )
        invalidCases.forEach { (arguments, expectedReason) ->
            val result = controlTools.setReadingProgressResult(arguments)
            assertEquals(arguments.toString(), McpControlCodes.INVALID_REQUEST, result.codeName())
            assertTrue(result.isError == true)
            val data = result.dataJson()
            assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
            assertEquals(
                arguments.toString(),
                expectedReason,
                data.primitive("reason").content,
            )
        }
        assertEquals(0, backend.transactionCount)
        assertTrue(backend.updates.isEmpty())
        assertEquals(0, backend.findBookCalls)
        assertEquals(0, backend.contentReads)

        // Valid arguments with a stale expected triple surface the CAS failure envelope.
        val stale = controlTools.setReadingProgressResult(
            args(expected = buildJsonObject {
                put("chapterIndex", 0)
                put("chapterPosition", 0)
                put("updatedAtEpochMs", 999L)
            }),
        )
        assertEquals(McpControlCodes.PRECONDITION_FAILED, stale.codeName())
        val staleData = stale.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), staleData.keys)
        assertEquals("EXPECTED_PROGRESS_MISMATCH", staleData.primitive("reason").content)
        assertTrue(backend.updates.isEmpty())
    }

    @Test
    fun writeIsLocalCasWithoutWebDavOrBookController() {
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpReadingProgressStore.kt")
            .readText()
        assertFalse(source.contains("BookController"))
        assertFalse(source.contains("saveBook"))
        assertFalse(source.contains("AppWebDav"))
        assertFalse(source.contains("uploadBookProgress"))
        assertFalse(source.contains("WebDav"))
        assertTrue(source.contains("appDb.runInTransaction"))
        assertTrue(source.contains("BookHelp.readCachedContent"))
        assertTrue(source.contains("ACTIVE_READING_SESSION"))
        assertTrue(source.contains("EXPECTED_PROGRESS_MISMATCH"))
        assertTrue(source.contains("durChapterIndex"))
        assertTrue(source.contains("durChapterPos"))
        assertTrue(source.contains("durChapterTime"))

        val controlSource = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
            .readText()
        assertFalse(controlSource.contains("BookController"))
        assertFalse(controlSource.contains("saveBook"))
    }

    @Test
    fun verificationFailureAfterUpdateReportsIoFailed() = runBlocking {
        val backend = FakeProgressBackend()
        backend.books[BOOK_URL] = book(chapterIndex = 0, chapterPosition = 0, updatedAt = 1000L)
        backend.chapters[BOOK_URL to 1] = chapter(index = 1)
        backend.contents[BOOK_URL to 1] = "f".repeat(100)
        backend.skipPersist = true

        val notPersisted = store(backend).write(request(1, 10, 0, 0, 1000L))
        assertTrue(notPersisted is McpReadingProgressOutcome.Failure)
        val failure = (notPersisted as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.IO_FAILED, failure.code)
        assertEquals("PROGRESS_WRITE_NOT_PERSISTED", failure.reason)
        assertEquals(1, backend.updates.size)
        assertEquals(1, backend.transactionCount)
        assertEquals(1000L, backend.books.getValue(BOOK_URL).durChapterTime)

        val failingBackend = FakeProgressBackend()
        failingBackend.books[BOOK_URL] = book(chapterIndex = 0, chapterPosition = 0, updatedAt = 1000L)
        failingBackend.chapters[BOOK_URL to 1] = chapter(index = 1)
        failingBackend.contents[BOOK_URL to 1] = "f".repeat(100)
        failingBackend.updateFailure = IllegalStateException("db locked")
        val failed = store(failingBackend).write(request(1, 10, 0, 0, 1000L))
        assertTrue(failed is McpReadingProgressOutcome.Failure)
        val failedFailure = (failed as McpReadingProgressOutcome.Failure).failure
        assertEquals(McpControlCodes.IO_FAILED, failedFailure.code)
        assertEquals("PROGRESS_WRITE_FAILED", failedFailure.reason)
        assertTrue(failingBackend.updates.isEmpty())
        assertEquals(1, failingBackend.transactionCount)
    }

    @Test
    fun activeSessionPredicateMatchesTextAndMangaReaders() {
        assertTrue(
            isActiveReadingSession(
                bookUrl = "book://1",
                readCallbackPresent = true,
                readBookUrl = "book://1",
                mangaCallbackPresent = false,
                mangaBookUrl = null,
            ),
        )
        assertTrue(
            isActiveReadingSession(
                bookUrl = "book://1",
                readCallbackPresent = false,
                readBookUrl = null,
                mangaCallbackPresent = true,
                mangaBookUrl = "book://1",
            ),
        )
        assertFalse(
            isActiveReadingSession(
                bookUrl = "book://1",
                readCallbackPresent = true,
                readBookUrl = "book://other",
                mangaCallbackPresent = true,
                mangaBookUrl = "book://other2",
            ),
        )
        assertFalse(
            isActiveReadingSession(
                bookUrl = "book://1",
                readCallbackPresent = false,
                readBookUrl = "book://1",
                mangaCallbackPresent = false,
                mangaBookUrl = "book://1",
            ),
        )
        assertFalse(
            isActiveReadingSession(
                bookUrl = "book://1",
                readCallbackPresent = true,
                readBookUrl = "book://other",
                mangaCallbackPresent = false,
                mangaBookUrl = null,
            ),
        )
    }

    private fun projectFile(path: String): java.io.File {
        var root = java.io.File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = java.io.File(root, path)
            if (candidate.exists()) return candidate
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }

    private companion object {
        const val BOOK_URL = "file:///storage/emulated/0/books/demo.txt"
    }
}
