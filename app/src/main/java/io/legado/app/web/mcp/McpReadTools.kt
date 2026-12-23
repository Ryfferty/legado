package io.legado.app.web.mcp

import io.legado.app.constant.AppConst
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfig
import io.legado.pack.api.PackErrorCode
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Host-owned read-only MCP tools for the bookshelf, persisted reading progress,
 * local search and the chapter cache.
 *
 * Every read goes to the local Room database or the on-disk cache. These tools
 * never fetch a book source, never save progress and never mutate shelf state;
 * they are protected by the same `X-Legado-Token` check as every other MCP
 * request. Responses use the structured pack envelope so the read tools keep
 * one wire shape.
 *
 * [source] is the seam used by JVM tests; production uses [AndroidMcpReadSource]
 * and only touches Android storage inside the overridden methods.
 */
internal class McpReadTools(
    private val source: McpReadSource = AndroidMcpReadSource(),
) {

    private val readAnnotations = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )

    fun register(registry: McpToolRegistry) {
        registry.registerHostAll(
            listOf(
                McpToolDescriptor(
                    name = "get_bookshelf",
                    description = "只读列出本地书架上的书籍（不含临时书），可按书名或作者子串过滤并分页。" +
                        "不联网、不打开书籍、不修改书架或阅读进度。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("search", stringProp("书名或作者子串，大小写不敏感"))
                            putJsonObject("limit") {
                                put("type", "integer")
                                put("description", "返回条数，默认 50，范围 1..200")
                            }
                            putJsonObject("offset") {
                                put("type", "integer")
                                put("description", "跳过条数，默认 0")
                            }
                        },
                        required = emptyList(),
                    ),
                    toolAnnotations = readAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.LEGACY,
                ) { request ->
                    readToolCall {
                        shelfResult(
                            request.arguments.str("search"),
                            request.arguments.int("limit"),
                            request.arguments.int("offset"),
                        )
                    }
                },
                McpToolDescriptor(
                    name = "get_reading_progress",
                    description = "只读返回书籍已持久化的阅读进度和本机累计阅读时长。" +
                        "省略 url 时取书架中最近阅读的书；不打开书籍、不写回进度。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("url", stringProp("可选的书本 bookUrl"))
                        },
                        required = emptyList(),
                    ),
                    toolAnnotations = readAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.LEGACY,
                ) { request ->
                    readToolCall {
                        progressResult(request.arguments.str("url"))
                    }
                },
                McpToolDescriptor(
                    name = "search_books",
                    description = "只读检索本地数据：省略 url 时在书架中按书名或作者匹配；" +
                        "传入 url 时在该书已缓存的章节目录中按标题匹配。不访问在线书源、不写搜索缓存。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("key", stringProp("关键词；书架模式匹配书名/作者，章节模式匹配章节标题"))
                            put("url", stringProp("可选的书本 bookUrl；提供时检索章节目录"))
                            putJsonObject("limit") {
                                put("type", "integer")
                                put("description", "返回条数，默认 50，范围 1..200")
                            }
                        },
                        required = listOf("key"),
                    ),
                    toolAnnotations = readAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.LEGACY,
                ) { request ->
                    readToolCall {
                        searchResult(
                            request.arguments.str("key"),
                            request.arguments.str("url"),
                            request.arguments.int("limit"),
                        )
                    }
                },
                McpToolDescriptor(
                    name = "get_book_content",
                    description = "只读返回已持久化的章节缓存正文；缓存未命中时明确报错，不联网抓取。" +
                        "只读取缓存文件本身，不修复 EPUB 缓存、不物化本地书章节、不触发远端恢复下载；" +
                        "不修改书架、进度或书源。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("url", stringProp("书本 bookUrl"))
                            putJsonObject("index") {
                                put("type", "integer")
                                put("description", "章节序号；与 title 至少提供一个，同时提供时以 index 为准")
                            }
                            put("title", stringProp("章节标题，需与目录中的标题完全一致"))
                        },
                        required = listOf("url"),
                    ),
                    toolAnnotations = readAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.LEGACY,
                ) { request ->
                    readToolCall {
                        contentResult(
                            request.arguments.str("url"),
                            request.arguments.int("index"),
                            request.arguments.str("title"),
                        )
                    }
                },
            )
        )
    }

    fun register(server: Server) {
        register(McpToolRegistry(SdkServerToolHost(server)))
    }

    internal suspend fun shelfResult(
        rawSearch: String?,
        limit: Int?,
        offset: Int?,
    ): CallToolResult = readToolCall {
        val search = rawSearch?.trim()?.takeIf { it.isNotEmpty() }
        val pageLimit = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val pageOffset = (offset ?: 0).coerceAtLeast(0)
        val books = withContext(Dispatchers.IO) { source.shelfBooks() }
        val matched = books.asSequence()
            .filterNot { it.isNotShelf }
            .filter { search == null || it.matches(search) }
            .toList()
        val page = matched.drop(pageOffset).take(pageLimit)
        PackMcpJson.success(
            buildJsonObject {
                put("total", matched.size)
                put("limit", pageLimit)
                put("offset", pageOffset)
                putJsonArray("books") {
                    page.forEach { add(bookJson(it)) }
                }
            }
        )
    }

    internal suspend fun progressResult(rawUrl: String?): CallToolResult = readToolCall {
        val bookUrl = rawUrl?.trim()?.takeIf { it.isNotEmpty() }
        val book = withContext(Dispatchers.IO) {
            if (bookUrl == null) source.lastReadBook() else source.findBook(bookUrl)
        } ?: return@readToolCall PackMcpJson.error(
            code = NOT_FOUND,
            message = if (bookUrl == null) "书架中没有阅读记录" else "未找到书籍：$bookUrl",
        )
        val chapterCount = withContext(Dispatchers.IO) { source.chapterCount(book.bookUrl) }
        val readTimeMs = withContext(Dispatchers.IO) { source.readTimeMs(book) }
        val readRecordEnabled = withContext(Dispatchers.IO) { source.readRecordEnabled() }
        val totalChapters = maxOf(book.totalChapterNum, chapterCount)
        val progressPercent = if (totalChapters > 0) {
            ((book.durChapterIndex + 1).toLong() * 100L / totalChapters.toLong())
                .coerceIn(0L, 100L)
        } else {
            0L
        }
        PackMcpJson.success(
            buildJsonObject {
                put("bookUrl", book.bookUrl)
                put("name", book.name)
                put("author", book.author)
                put("onShelf", !book.isNotShelf)
                put("durChapterIndex", book.durChapterIndex)
                put("chapterNumber", book.durChapterIndex + 1)
                put("durChapterTitle", book.durChapterTitle)
                put("durChapterPos", book.durChapterPos)
                put("durChapterTime", book.durChapterTime)
                put("totalChapterNum", book.totalChapterNum)
                put("cachedChapterCount", chapterCount)
                put("progressPercent", progressPercent)
                put("readTimeMs", readTimeMs)
                put("readRecordEnabled", readRecordEnabled)
            }
        )
    }

    internal suspend fun searchResult(
        rawKey: String?,
        rawUrl: String?,
        limit: Int?,
    ): CallToolResult = readToolCall {
        val key = rawKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@readToolCall PackMcpJson.error(
                code = PackErrorCode.INVALID_REQUEST.wire,
                message = "参数 key 不能为空",
            )
        val pageLimit = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val bookUrl = rawUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (bookUrl == null) {
            val matched = withContext(Dispatchers.IO) {
                source.searchShelfBooks(key)
                    .filterNot { it.isNotShelf }
                    .distinctBy { it.bookUrl }
            }
            val page = matched.take(pageLimit)
            return@readToolCall PackMcpJson.success(
                buildJsonObject {
                    put("mode", "shelf")
                    put("key", key)
                    put("total", matched.size)
                    put("limit", pageLimit)
                    putJsonArray("books") {
                        page.forEach { add(bookJson(it)) }
                    }
                }
            )
        }
        val book = withContext(Dispatchers.IO) { source.findBook(bookUrl) }
            ?: return@readToolCall PackMcpJson.error(
                code = NOT_FOUND,
                message = "未找到书籍：$bookUrl",
            )
        val matched = withContext(Dispatchers.IO) { source.searchChapters(bookUrl, key) }
        val page = matched.take(pageLimit)
        PackMcpJson.success(
            buildJsonObject {
                put("mode", "chapters")
                put("bookUrl", book.bookUrl)
                put("name", book.name)
                put("author", book.author)
                put("key", key)
                put("total", matched.size)
                put("limit", pageLimit)
                putJsonArray("chapters") {
                    page.forEach { chapter ->
                        add(
                            buildJsonObject {
                                put("index", chapter.index)
                                put("title", chapter.title)
                                put("isVolume", chapter.isVolume)
                                put("tag", chapter.tag)
                            }
                        )
                    }
                }
            }
        )
    }

    internal suspend fun contentResult(
        rawUrl: String?,
        index: Int?,
        rawTitle: String?,
    ): CallToolResult = readToolCall {
        val bookUrl = rawUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@readToolCall PackMcpJson.error(
                code = PackErrorCode.INVALID_REQUEST.wire,
                message = "参数 url 不能为空",
            )
        val title = rawTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (index == null && title == null) {
            return@readToolCall PackMcpJson.error(
                code = PackErrorCode.INVALID_REQUEST.wire,
                message = "参数 index 或 title 至少提供一个",
            )
        }
        val book = withContext(Dispatchers.IO) { source.findBook(bookUrl) }
            ?: return@readToolCall PackMcpJson.error(
                code = NOT_FOUND,
                message = "未找到书籍：$bookUrl",
            )
        val chapter = withContext(Dispatchers.IO) {
            source.findChapter(bookUrl, index, title)
        } ?: return@readToolCall PackMcpJson.error(
            code = NOT_FOUND,
            message = if (index != null) {
                "未找到章节：index=$index"
            } else {
                "未找到章节：title=$title"
            },
        )
        val content = withContext(Dispatchers.IO) {
            source.cachedContent(book, chapter)
        } ?: return@readToolCall PackMcpJson.error(
            code = NOT_FOUND,
            message = "章节正文未缓存：${chapter.title}。" +
                "本工具只读取已持久化的缓存文件，不联网抓取、不修复或物化缓存",
        )
        PackMcpJson.success(
            buildJsonObject {
                put("bookUrl", book.bookUrl)
                put("name", book.name)
                put("author", book.author)
                put("chapterIndex", chapter.index)
                put("chapterTitle", chapter.title)
                put("contentLength", content.length)
                put("truncated", content.length > CONTENT_LIMIT)
                put("content", McpFormat.truncate(content, CONTENT_LIMIT))
            }
        )
    }

    private fun bookJson(book: Book): JsonObject = buildJsonObject {
        put("bookUrl", book.bookUrl)
        put("name", book.name)
        put("author", book.author)
        put("origin", book.origin)
        put("originName", book.originName)
        put("group", book.group)
        put("type", book.type)
        put("order", book.order)
        put("latestChapterTitle", book.latestChapterTitle)
        put("latestChapterTime", book.latestChapterTime)
        put("durChapterTitle", book.durChapterTitle)
        put("durChapterIndex", book.durChapterIndex)
        put("durChapterPos", book.durChapterPos)
        put("durChapterTime", book.durChapterTime)
        put("totalChapterNum", book.totalChapterNum)
        put("coverUrl", book.getDisplayCover())
    }

    private fun Book.matches(key: String): Boolean =
        name.contains(key, ignoreCase = true) ||
            author.contains(key, ignoreCase = true)

    /**
     * Unified tool boundary. Registered handlers unpack arguments inside it, so
     * a wrong JSON type becomes an `INVALID_REQUEST` envelope instead of an
     * exception escaping the tool; local read failures become `INTERNAL`.
     */
    private suspend fun readToolCall(block: suspend () -> CallToolResult): CallToolResult =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (invalid: InvalidToolArgument) {
            PackMcpJson.error(
                code = PackErrorCode.INVALID_REQUEST.wire,
                message = invalid.message ?: "参数非法",
            )
        } catch (failure: Exception) {
            PackMcpJson.error(
                code = PackErrorCode.INTERNAL.wire,
                message = failure.localizedMessage ?: "读取本地数据失败",
            )
        }

    private class InvalidToolArgument(message: String) : Exception(message)

    private fun stringProp(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun JsonObject?.str(key: String): String? =
        primitive(key, "字符串")?.contentOrNull

    private fun JsonObject?.int(key: String): Int? {
        val value = primitive(key, "整数") ?: return null
        return value.intOrNull
            ?: throw InvalidToolArgument("参数 $key 必须为整数")
    }

    private fun JsonObject?.primitive(key: String, expected: String): JsonPrimitive? {
        val element = this?.get(key) ?: return null
        if (element is JsonNull) return null
        return element as? JsonPrimitive
            ?: throw InvalidToolArgument("参数 $key 必须为$expected")
    }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val CONTENT_LIMIT = 200_000
        const val NOT_FOUND = "NOT_FOUND"
    }
}

/**
 * Local read seam. Implementations must stay synchronous and read-only; the
 * tool layer moves them to [Dispatchers.IO] and maps them to the wire envelope.
 */
internal interface McpReadSource {

    fun shelfBooks(): List<Book>

    fun lastReadBook(): Book?

    fun findBook(bookUrl: String): Book?

    fun chapterCount(bookUrl: String): Int

    /** Accumulated reading time for the current device, in milliseconds. */
    fun readTimeMs(book: Book): Long?

    fun readRecordEnabled(): Boolean

    fun searchShelfBooks(key: String): List<Book>

    fun searchChapters(bookUrl: String, key: String): List<BookChapter>

    fun findChapter(bookUrl: String, index: Int?, title: String?): BookChapter?

    /**
     * Cached chapter text only; null means the cache is not available.
     * Implementations must not repair, materialize or download.
     */
    fun cachedContent(book: Book, chapter: BookChapter): String?
}

/**
 * Production read source backed by the app database and the persisted chapter cache.
 *
 * [readCachedContent] defaults to [BookHelp.readCachedContent], which only reads
 * the cache file already on disk: it never repairs EPUB caches, materializes a
 * local book chapter or starts a remote (WebDAV) recovery download. JVM tests
 * inject their own reader to cover the cache-miss branch without initializing
 * Android storage.
 *
 * The DAO members only run inside the overridden methods, so constructing this
 * source never initializes Android storage.
 */
internal class AndroidMcpReadSource(
    private val readCachedContent: (Book, BookChapter) -> String? = { book, chapter ->
        BookHelp.readCachedContent(book, chapter)
    },
) : McpReadSource {

    override fun shelfBooks(): List<Book> = appDb.bookDao.allShelfByOrder

    override fun lastReadBook(): Book? = appDb.bookDao.lastReadBookOnShelf

    override fun findBook(bookUrl: String): Book? = appDb.bookDao.getBook(bookUrl)

    override fun chapterCount(bookUrl: String): Int =
        appDb.bookChapterDao.getChapterCount(bookUrl)

    override fun readTimeMs(book: Book): Long? =
        appDb.readRecordDao.getRecord(AppConst.androidId, book.name, book.author)?.readTime

    override fun readRecordEnabled(): Boolean = AppConfig.enableReadRecord

    override fun searchShelfBooks(key: String): List<Book> =
        appDb.bookDao.allShelfByOrder.filter { book ->
            book.name.contains(key, ignoreCase = true) ||
                book.author.contains(key, ignoreCase = true)
        }

    override fun searchChapters(bookUrl: String, key: String): List<BookChapter> =
        appDb.bookChapterDao.search(bookUrl, key)

    override fun findChapter(bookUrl: String, index: Int?, title: String?): BookChapter? =
        if (index != null) {
            appDb.bookChapterDao.getChapter(bookUrl, index)
        } else {
            appDb.bookChapterDao.getChapter(bookUrl, requireNotNull(title))
        }

    override fun cachedContent(book: Book, chapter: BookChapter): String? =
        readCachedContent(book, chapter)
}
