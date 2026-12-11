package io.legado.app.model.webBook

import androidx.test.ext.junit.runners.AndroidJUnit4
import fi.iki.elonen.NanoHTTPD
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.http.CookieStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.Collections

/**
 * 方案 §4.4:266 的完整链设备验收：不声明扩展依赖的本地规则源与 JS 源分别从
 * 搜索返回的 bookUrl 继续走详情→目录→正文（目录与正文分页），并由本地 mock
 * 服务逐请求断言默认 CookieJar 与书源请求头确实随链路上每一跳发出、响应按
 * 默认规则解析。只监听 127.0.0.1，不依赖外网真实站点。
 */
@RunWith(AndroidJUnit4::class)
class SourceChainEndToEndDeviceTest {

    private lateinit var server: ChainServer

    @Before
    fun setUp() {
        server = ChainServer()
        server.start()
        CookieStore.removeCookie(server.baseUrl)
    }

    @After
    fun tearDown() {
        runCatching { CookieStore.removeCookie(server.baseUrl) }
        runCatching { server.stop() }
    }

    @Test
    fun ruleSourceSearchDetailTocContentPaginationKeepsHeadersAndCookies() = runBlocking {
        val base = server.baseUrl
        val source = BookSource(
            bookSourceUrl = base,
            bookSourceName = "规则完整链",
            enabledCookieJar = true,
            header = """{"X-Chain":"rule-source"}""",
            searchUrl = "/rule/search?key={{key}}",
            ruleSearch = SearchRule(
                bookList = "article",
                name = "h2@text",
                author = "p@text",
                bookUrl = "a@href",
            ),
            ruleBookInfo = BookInfoRule(
                name = "h1@text",
                author = "p@text",
                tocUrl = "class.toc@href",
            ),
            ruleToc = TocRule(
                chapterList = "li",
                chapterName = "a@text",
                chapterUrl = "a@href",
                nextTocUrl = "class.next@href",
            ),
            ruleContent = ContentRule(
                content = "class.content@text",
                nextContentUrl = "class.next@href",
            ),
        )
        assertTrue(source.requiredPacks.isNullOrEmpty())

        // 1) 搜索：bookUrl 由搜索响应解析得到，后续各步都从它出发。
        val search = WebBook.searchBookAwait(source, "fixture").single()
        assertEquals("规则书", search.name)
        assertEquals("规则作者", search.author)
        assertEquals("$base/rule/book/1", search.bookUrl)
        val book = search.toBook()
        assertEquals(search.bookUrl, book.bookUrl)

        // 2) 详情：请求地址就是搜索得到的 bookUrl，目录地址来自详情响应。
        WebBook.getBookInfoAwait(source, book)
        assertEquals("规则书", book.name)
        assertEquals("$base/rule/toc/1", book.tocUrl)

        // 3) 目录：含目录分页（第二页的第三章）。
        val chapters = WebBook.getChapterListAwait(source, book).getOrThrow()
        assertEquals(listOf("第一章", "第二章", "第三章"), chapters.map { it.title })
        assertEquals("$base/rule/chapter/1", chapters.first().getAbsoluteURL())

        // 4) 正文：含正文分页（第一页 + 第二页合并）。
        val content = WebBook.getContentAwait(
            source,
            book,
            chapters.first(),
            chapters.getOrNull(1)?.getAbsoluteURL(),
            needSave = false,
        )
        assertTrue(content.contains("规则第一页"))
        assertTrue(content.contains("规则第二页"))

        val requests = server.snapshot()
        val detailPath = URI(search.bookUrl).path
        assertEquals("/rule/book/1", detailPath)
        val searchIndex = requests.indexOfFirst { it.path == "/rule/search" }
        val detailIndex = requests.indexOfFirst { it.path == detailPath }
        val tocIndex = requests.indexOfFirst { it.path == "/rule/toc/1" }
        val contentIndex = requests.indexOfFirst { it.path == "/rule/chapter/1" }
        assertTrue("搜索请求缺失", searchIndex >= 0)
        assertTrue("详情未复用搜索得到的 bookUrl", detailIndex > searchIndex)
        assertTrue("详情后未请求目录", tocIndex > detailIndex)
        assertTrue("目录后未请求正文", contentIndex > tocIndex)
        assertTrue("目录分页未请求第二页", requests.any { it.path == "/rule/toc/2" })
        assertEquals(
            "正文分页应恰好请求一次第二页",
            1,
            requests.count { it.path == "/rule/chapter/1/page2" },
        )
        assertChainHeaders(requests, "rule-source", searchPath = "/rule/search")
    }

    @Test
    fun jsSourceSearchDetailTocContentPaginationKeepsHeadersAndCookies() = runBlocking {
        val base = server.baseUrl
        val source = BookSource(
            bookSourceUrl = base,
            bookSourceName = "JS完整链",
            enabledCookieJar = true,
            header = """{"X-Chain":"js-source"}""",
            mainJs = """
                function search(key, page) {
                    return java.ajax(baseUrl + '/js/search?key=' + encodeURIComponent(key));
                }
                function getBookInfo(book) {
                    return java.ajax(book.bookUrl);
                }
                function getChapters(book) {
                    var all = [];
                    var url = book.tocUrl;
                    for (var i = 0; i < 4 && url; i++) {
                        var page = JSON.parse(java.ajax(url));
                        all = all.concat(page.chapters || []);
                        url = page.next || '';
                    }
                    return all;
                }
                function getContent(chapter, book, nextChapterUrl) {
                    var text = '';
                    var url = chapter.url;
                    for (var i = 0; i < 4 && url; i++) {
                        var page = JSON.parse(java.ajax(url));
                        text += page.content || '';
                        url = page.next || '';
                    }
                    return text;
                }
            """.trimIndent(),
        )
        assertTrue(source.requiredPacks.isNullOrEmpty())

        // 1) 搜索：bookUrl 来自搜索响应 JSON。
        val search = WebBook.searchBookAwait(source, "fixture").single()
        assertEquals("JS书", search.name)
        assertEquals("JS作者", search.author)
        assertEquals("$base/js/book/1", search.bookUrl)
        val book = search.toBook()
        assertEquals(search.bookUrl, book.bookUrl)

        // 2) 详情：JS 源对搜索得到的 bookUrl 发起详情请求。
        WebBook.getBookInfoAwait(source, book)
        assertEquals("JS书", book.name)
        assertEquals("$base/js/toc/1", book.tocUrl)

        // 3) 目录：JS 源自行翻页合并两页目录。
        val chapters = WebBook.getChapterListAwait(source, book).getOrThrow()
        assertEquals(listOf("JS第一章", "JS第二章"), chapters.map { it.title })
        assertEquals("$base/js/chapter/1", chapters.first().getAbsoluteURL())

        // 4) 正文：JS 源自行翻页合并两页正文。
        val content = WebBook.getContentAwait(
            source,
            book,
            chapters.first(),
            null,
            needSave = false,
        )
        assertTrue(content.contains("JS第一页"))
        assertTrue(content.contains("JS第二页"))

        val requests = server.snapshot()
        val detailPath = URI(search.bookUrl).path
        assertEquals("/js/book/1", detailPath)
        val searchIndex = requests.indexOfFirst { it.path == "/js/search" }
        val detailIndex = requests.indexOfFirst { it.path == detailPath }
        val tocIndex = requests.indexOfFirst { it.path == "/js/toc/1" }
        val contentIndex = requests.indexOfFirst { it.path == "/js/chapter/1" }
        assertTrue("搜索请求缺失", searchIndex >= 0)
        assertTrue("详情未复用搜索得到的 bookUrl", detailIndex > searchIndex)
        assertTrue("详情后未请求目录", tocIndex > detailIndex)
        assertTrue("目录后未请求正文", contentIndex > tocIndex)
        assertTrue("JS 目录分页未请求第二页", requests.any { it.path == "/js/toc/2" })
        assertEquals(
            "JS 正文分页应恰好请求一次第二页",
            1,
            requests.count { it.path == "/js/chapter/1/page2" },
        )
        assertChainHeaders(requests, "js-source", searchPath = "/js/search")
    }

    /**
     * 头规则与默认 CookieJar：搜索响应 Set-Cookie 的 cookie 必须随后续每一跳
     * 自动带回，书源 header 规则必须对每一跳生效。
     */
    private fun assertChainHeaders(requests: List<ChainServer.Seen>, chain: String, searchPath: String) {
        assertTrue("没有任何请求", requests.isNotEmpty())
        requests.forEach { request ->
            assertEquals(
                "请求 ${request.path}?${request.query} 缺少书源头规则 X-Chain",
                chain,
                request.header("x-chain"),
            )
            if (request.path != searchPath) {
                assertTrue(
                    "请求 ${request.path}?${request.query} 未携带默认 CookieJar cookie: ${request.headers}",
                    request.header("cookie").orEmpty().contains("chain=$chain"),
                )
            }
        }
    }

    private class ChainServer : NanoHTTPD("127.0.0.1", 0) {

        data class Seen(
            val path: String,
            val query: String,
            val headers: Map<String, String>,
        ) {
            fun header(name: String): String? =
                headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        private val requests: MutableList<Seen> = Collections.synchronizedList(mutableListOf())

        val baseUrl: String
            get() = "http://127.0.0.1:$listeningPort"

        fun snapshot(): List<Seen> = synchronized(requests) { requests.toList() }

        override fun serve(session: IHTTPSession): Response {
            val path = session.uri ?: "/"
            val query = session.queryParameterString.orEmpty()
            requests += Seen(path, query, session.headers.toMap())
            return when {
                path == "/rule/search" -> html(
                    """
                    <html><body>
                    <article><h2>规则书</h2><p>规则作者</p><a href="/rule/book/1">详情</a></article>
                    </body></html>
                    """.trimIndent()
                ).apply { addHeader("Set-Cookie", "chain=rule-source; Max-Age=3600; Path=/") }

                path == "/rule/book/1" -> html(
                    """
                    <html><body><h1>规则书</h1><p>规则作者</p>
                    <a class="toc" href="/rule/toc/1">目录</a></body></html>
                    """.trimIndent()
                )

                path == "/rule/toc/1" -> html(
                    """
                    <html><body><ul>
                    <li><a href="/rule/chapter/1">第一章</a></li>
                    <li><a href="/rule/chapter/2">第二章</a></li>
                    </ul><a class="next" href="/rule/toc/2">下一页</a></body></html>
                    """.trimIndent()
                )

                path == "/rule/toc/2" -> html(
                    """<html><body><ul><li><a href="/rule/chapter/3">第三章</a></li></ul></body></html>"""
                )

                path == "/rule/chapter/1" -> html(
                    """
                    <html><body><div class="content">规则第一页</div>
                    <a class="next" href="/rule/chapter/1/page2">下一页</a></body></html>
                    """.trimIndent()
                )

                path == "/rule/chapter/1/page2" -> html(
                    """<html><body><div class="content">规则第二页</div></body></html>"""
                )

                path == "/js/search" -> json(
                    """[{"name":"JS书","author":"JS作者","bookUrl":"$baseUrl/js/book/1"}]"""
                ).apply { addHeader("Set-Cookie", "chain=js-source; Max-Age=3600; Path=/") }

                path == "/js/book/1" -> json(
                    """{"name":"JS书","author":"JS作者","tocUrl":"$baseUrl/js/toc/1"}"""
                )

                path == "/js/toc/1" -> json(
                    """{"chapters":[{"title":"JS第一章","url":"$baseUrl/js/chapter/1"}],"next":"$baseUrl/js/toc/2"}"""
                )

                path == "/js/toc/2" -> json(
                    """{"chapters":[{"title":"JS第二章","url":"$baseUrl/js/chapter/2"}],"next":""}"""
                )

                path == "/js/chapter/1" -> json(
                    """{"content":"JS第一页","next":"$baseUrl/js/chapter/1/page2"}"""
                )

                path == "/js/chapter/1/page2" -> json(
                    """{"content":"JS第二页","next":""}"""
                )

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not-found")
            }
        }

        private fun html(body: String): Response =
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", body)

        private fun json(body: String): Response =
            newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
    }
}
