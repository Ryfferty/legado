package io.legado.app.web.mcp

import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.readCachedContentFile
import io.legado.app.help.pack.HostMcpToolNames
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
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class McpReadToolsTest {

    @Test
    fun `read tools are registered with read-only annotations and reserved names`() = runBlocking {
        val server = newServer()
        McpReadTools(FakeReadSource()).register(server)

        val names = setOf(
            "get_bookshelf",
            "get_reading_progress",
            "search_books",
            "get_book_content",
        )
        assertEquals(names, server.tools.keys)
        names.forEach { name ->
            val tool = server.tools.getValue(name).tool
            assertEquals("$name readOnlyHint", true, tool.annotations?.readOnlyHint)
            assertEquals("$name openWorldHint", false, tool.annotations?.openWorldHint)
            assertTrue("$name must be reserved", HostMcpToolNames.isReserved(name.uppercase()))
            assertTrue("$name must be builtin", HostMcpToolNames.BUILTIN.contains(name))
        }

        server.close()
    }

    @Test
    fun `bookshelf returns shelf books only with search and paging`() = runBlocking {
        val source = FakeReadSource(
            shelf = listOf(
                newBook("a", "剑来", "烽火戏诸侯", order = 1),
                newBook("b", "诡秘之主", "爱潜水的乌贼", order = 2),
                newBook("c", "剑来外传", "其他作者", order = 3),
                newBook("hidden", "剑来临时书", "临时作者", order = 4, notShelf = true),
            )
        )
        val tools = McpReadTools(source)

        val all = tools.shelfResult(null, null, null)
        val allData = all.structuredContent!!["data"]!!.jsonObject
        assertEquals("OK", all.structuredContent!!["code"]!!.jsonPrimitive.content)
        assertEquals(3, allData["total"]!!.jsonPrimitive.int)
        assertEquals(3, allData["books"]!!.jsonArray.size)
        assertTrue(
            allData["books"]!!.jsonArray.none {
                it.jsonObject["bookUrl"]!!.jsonPrimitive.content == "hidden"
            }
        )

        val searched = tools.shelfResult("剑来", null, null)
        assertEquals(
            2,
            searched.structuredContent!!["data"]!!.jsonObject["total"]!!.jsonPrimitive.int,
        )

        val paged = tools.shelfResult(null, 1, 1)
        val pageData = paged.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, pageData["limit"]!!.jsonPrimitive.int)
        assertEquals(1, pageData["offset"]!!.jsonPrimitive.int)
        val page = pageData["books"]!!.jsonArray
        assertEquals(1, page.size)
        assertEquals("b", page[0].jsonObject["bookUrl"]!!.jsonPrimitive.content)
    }

    @Test
    fun `reading progress uses persisted fields and reports missing books`() = runBlocking {
        val book = newBook("a", "剑来", "烽火戏诸侯").apply {
            durChapterIndex = 9
            durChapterTitle = "第十章"
            durChapterPos = 1234
            totalChapterNum = 100
            durChapterTime = 1_700_000_000_000
        }
        val source = FakeReadSource(
            shelf = listOf(book),
            lastRead = book,
            chapterCounts = mapOf("a" to 120),
            readTimes = mapOf("a" to 3_600_000L),
            recordEnabled = true,
        )
        val tools = McpReadTools(source)

        val latest = tools.progressResult(null)
        val data = latest.structuredContent!!["data"]!!.jsonObject
        assertEquals("a", data["bookUrl"]!!.jsonPrimitive.content)
        assertEquals(9, data["durChapterIndex"]!!.jsonPrimitive.int)
        assertEquals(10, data["chapterNumber"]!!.jsonPrimitive.int)
        assertEquals(120, data["cachedChapterCount"]!!.jsonPrimitive.int)
        assertEquals(8L, data["progressPercent"]!!.jsonPrimitive.long)
        assertEquals(3_600_000L, data["readTimeMs"]!!.jsonPrimitive.long)
        assertEquals(true, data["readRecordEnabled"]!!.jsonPrimitive.boolean)

        val byUrl = tools.progressResult("a")
        assertEquals(
            "a",
            byUrl.structuredContent!!["data"]!!.jsonObject["bookUrl"]!!.jsonPrimitive.content,
        )

        val missing = tools.progressResult("missing")
        assertTrue(missing.isError == true)
        assertEquals("NOT_FOUND", missing.structuredContent!!["code"]!!.jsonPrimitive.content)

        val empty = McpReadTools(FakeReadSource()).progressResult(null)
        assertTrue(empty.isError == true)
        assertEquals("NOT_FOUND", empty.structuredContent!!["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `search checks shelf names authors and cached chapter titles`() = runBlocking {
        val shelfBook = newBook("a", "剑来", "烽火戏诸侯")
        val chapters = listOf(
            BookChapter(bookUrl = "a", index = 0, title = "第一章 惊蛰"),
            BookChapter(bookUrl = "a", index = 1, title = "第二章 仙人"),
        )
        val tools = McpReadTools(
            FakeReadSource(
                shelf = listOf(shelfBook),
                chapters = mapOf("a" to chapters),
            )
        )

        val byAuthor = tools.searchResult("烽火", null, null)
        val authorData = byAuthor.structuredContent!!["data"]!!.jsonObject
        assertEquals("shelf", authorData["mode"]!!.jsonPrimitive.content)
        assertEquals(1, authorData["total"]!!.jsonPrimitive.int)

        val blank = tools.searchResult("  ", null, null)
        assertTrue(blank.isError == true)
        assertEquals("INVALID_REQUEST", blank.structuredContent!!["code"]!!.jsonPrimitive.content)

        val byTitle = tools.searchResult("仙人", "a", null)
        val titleData = byTitle.structuredContent!!["data"]!!.jsonObject
        assertEquals("chapters", titleData["mode"]!!.jsonPrimitive.content)
        assertEquals(1, titleData["total"]!!.jsonPrimitive.int)
        assertEquals(
            1,
            titleData["chapters"]!!.jsonArray[0].jsonObject["index"]!!.jsonPrimitive.int,
        )

        val unknown = tools.searchResult("仙人", "missing", null)
        assertTrue(unknown.isError == true)
        assertEquals("NOT_FOUND", unknown.structuredContent!!["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `book content is served from cache only`() = runBlocking {
        val shelfBook = newBook("a", "剑来", "烽火戏诸侯")
        val chapter = BookChapter(bookUrl = "a", index = 1, title = "第二章 仙人")
        val source = FakeReadSource(
            shelf = listOf(shelfBook),
            chapters = mapOf("a" to listOf(chapter)),
            contents = mapOf(("a" to 1) to "正文内容"),
        )
        val tools = McpReadTools(source)

        val hit = tools.contentResult("a", 1, null)
        val data = hit.structuredContent!!["data"]!!.jsonObject
        assertEquals("正文内容", data["content"]!!.jsonPrimitive.content)
        assertEquals(1, data["chapterIndex"]!!.jsonPrimitive.int)
        assertEquals(false, data["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(1, source.contentReads)

        val byTitle = tools.contentResult("a", null, "第二章 仙人")
        assertEquals(
            "正文内容",
            byTitle.structuredContent!!["data"]!!.jsonObject["content"]!!.jsonPrimitive.content,
        )

        val missing = tools.contentResult("a", 2, null)
        assertTrue(missing.isError == true)
        assertEquals("NOT_FOUND", missing.structuredContent!!["code"]!!.jsonPrimitive.content)
        // The fake counts every cache read; no online fetch path exists in this tool.
        assertEquals(2, source.contentReads)

        val badParams = tools.contentResult("a", null, null)
        assertTrue(badParams.isError == true)
        assertEquals(
            "INVALID_REQUEST",
            badParams.structuredContent!!["code"]!!.jsonPrimitive.content,
        )

        val unknownBook = tools.contentResult("missing", 0, null)
        assertTrue(unknownBook.isError == true)
        assertEquals("NOT_FOUND", unknownBook.structuredContent!!["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `production read source serves cache hits and misses without any fallback`() {
        val book = newBook("a", "剑来", "烽火戏诸侯")
        val chapter = BookChapter(bookUrl = "a", index = 1, title = "第二章 仙人")

        var reads = 0
        val missing = AndroidMcpReadSource { _, _ ->
            reads++
            null
        }
        assertNull(missing.cachedContent(book, chapter))
        assertEquals(1, reads)

        val hit = AndroidMcpReadSource { _, _ -> "缓存正文" }
        assertEquals("缓存正文", hit.cachedContent(book, chapter))
    }

    @Test
    fun `strict cache reader treats missing and empty files as cache misses`() {
        val root = kotlin.io.path.createTempDirectory("mcp-read-cache").toFile()
        try {
            assertNull(readCachedContentFile(File(root, "missing.nb")))
            assertNull(readCachedContentFile(File(root, "empty.nb").apply { writeText("") }))
            assertEquals(
                "正文内容",
                readCachedContentFile(File(root, "hit.nb").apply { writeText("正文内容") }),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `production content path is strict cache only`() {
        val readTools = projectFile("app/src/main/java/io/legado/app/web/mcp/McpReadTools.kt")
        val adapter = readTools.substringAfter("internal class AndroidMcpReadSource")
        assertTrue(adapter.contains("BookHelp.readCachedContent(book, chapter)"))
        assertFalse(adapter.contains("BookHelp.getContent("))

        val bookHelp = projectFile("app/src/main/java/io/legado/app/help/book/BookHelp.kt")
        val reader = bookHelp.substringAfter("internal fun readCachedContent(")
            .substringBefore("internal fun readCachedContentFile(")
        assertTrue(reader.contains("contentSaveFence.exclusive"))
        assertTrue(reader.contains("readCachedContentFile(file)"))
        assertFalse(reader.contains("LocalBook.getContent"))
        assertFalse(reader.contains("repairCachedContent"))
        assertFalse(reader.contains("writeText("))
    }

    @Test
    fun `registered handlers wrap malformed argument types in the shared envelope`() = runBlocking {
        val server = newServer()
        McpReadTools(FakeReadSource()).register(server)
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        try {
            val valid = callHandler(
                server,
                connection,
                "get_bookshelf",
                buildJsonObject { put("limit", 1) },
            )
            assertEnvelope(valid, code = "OK", isError = false)

            val malformed = listOf(
                "get_bookshelf" to buildJsonObject { putJsonObject("limit") { } },
                "get_reading_progress" to buildJsonObject { putJsonObject("url") { } },
                "search_books" to buildJsonObject {
                    put("key", "剑来")
                    putJsonObject("limit") { }
                },
                "get_book_content" to buildJsonObject {
                    put("url", "a")
                    putJsonObject("index") { }
                },
            )
            malformed.forEach { (name, arguments) ->
                val result = callHandler(server, connection, name, arguments)
                assertEnvelope(result, code = "INVALID_REQUEST", isError = true)
            }
        } finally {
            server.close()
        }
    }

    private suspend fun callHandler(
        server: Server,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
    ): CallToolResult = server.tools.getValue(name).handler(
        connection,
        CallToolRequest(
            CallToolRequestParams(name = name, arguments = arguments),
        ),
    )

    private fun assertEnvelope(result: CallToolResult, code: String, isError: Boolean) {
        val structured = requireNotNull(result.structuredContent) { "structuredContent missing" }
        assertEquals(setOf("code", "data", "message", "isError"), structured.keys)
        assertEquals(code, structured.getValue("code").jsonPrimitive.content)
        assertEquals(isError, structured.getValue("isError").jsonPrimitive.boolean)
        assertEquals(isError, result.isError == true)
        assertTrue(structured.getValue("message").jsonPrimitive.content.isNotBlank())
        val text = result.content.single() as TextContent
        assertEquals(structured.toString(), text.text)
    }

    private fun newBook(
        bookUrl: String,
        name: String,
        author: String,
        order: Int = 0,
        notShelf: Boolean = false,
    ): Book = Book(
        bookUrl = bookUrl,
        name = name,
        author = author,
        order = order,
        type = if (notShelf) BookType.text or BookType.notShelf else BookType.text,
    )

    private class FakeReadSource(
        val shelf: List<Book> = emptyList(),
        val lastRead: Book? = null,
        val chapterCounts: Map<String, Int> = emptyMap(),
        val readTimes: Map<String, Long> = emptyMap(),
        val recordEnabled: Boolean = true,
        val chapters: Map<String, List<BookChapter>> = emptyMap(),
        val contents: Map<Pair<String, Int>, String> = emptyMap(),
    ) : McpReadSource {

        var contentReads = 0

        override fun shelfBooks(): List<Book> = shelf

        override fun lastReadBook(): Book? = lastRead

        override fun findBook(bookUrl: String): Book? =
            shelf.firstOrNull { it.bookUrl == bookUrl }
                ?: lastRead?.takeIf { it.bookUrl == bookUrl }

        override fun chapterCount(bookUrl: String): Int = chapterCounts[bookUrl] ?: 0

        override fun readTimeMs(book: Book): Long? = readTimes[book.bookUrl]

        override fun readRecordEnabled(): Boolean = recordEnabled

        override fun searchShelfBooks(key: String): List<Book> =
            shelf.filter {
                it.name.contains(key, ignoreCase = true) ||
                    it.author.contains(key, ignoreCase = true)
            }

        override fun searchChapters(bookUrl: String, key: String): List<BookChapter> =
            chapters[bookUrl].orEmpty().filter { it.title.contains(key, ignoreCase = true) }

        override fun findChapter(
            bookUrl: String,
            index: Int?,
            title: String?,
        ): BookChapter? {
            val list = chapters[bookUrl].orEmpty()
            return if (index != null) {
                list.firstOrNull { it.index == index }
            } else {
                list.firstOrNull { it.title == title }
            }
        }

        override fun cachedContent(book: Book, chapter: BookChapter): String? {
            contentReads++
            return contents[book.bookUrl to chapter.index]
        }
    }

    private fun projectFile(path: String): String {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate.readText()
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }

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
