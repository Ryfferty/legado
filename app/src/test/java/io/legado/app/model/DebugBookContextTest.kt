package io.legado.app.model

import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookSource
import io.legado.app.model.jsSource.JsSourceBook
import io.legado.app.model.jsSource.JsSourceEngine
import io.legado.app.model.jsSource.JsSourceMarshaller
import io.legado.app.model.webBook.WebBook
import io.legado.app.testing.AndroidDebugLogRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * 上游 bd6d6f431（#1475）：JS 书源直接调试「++目录地址」「--正文地址」时，
 * [Debug.directBookDebug] 补齐书籍/章节信息；含双冒号的地址不再误入发现页。
 *
 * 前四个用例随上游移植。其后是 fork 的多会话（debugRuns）模型下的补充断言：
 * 直接调试上下文按会话独立、经会话专属 run 发起直接调试时日志只进自己的 run。
 */
class DebugBookContextTest {

    @get:Rule
    val androidDebugLog = AndroidDebugLogRule()

    private val source = BookSource(
        bookSourceUrl = "https://source.example",
        bookSourceName = "调试书源",
        bookSourceType = BookSourceType.audio,
        customOrder = 7,
        mainJs = """
            function getChapters(book) {
                return [{title: String(book.bookUrl), url: "../read/1"}];
            }
            function getContent(chapter, book) {
                return [book.originName, book.bookUrl, chapter.bookUrl,
                        chapter.baseUrl, chapter.url].join("|");
            }
        """.trimIndent(),
    )

    @Test
    fun directTocSuppliesBookIdentityAndResolvesRelativeChapters() {
        val url = "https://book.example/toc/index?id=a::b"
        val direct = requireNotNull(Debug.directBookDebug(source, "++$url"))
        assertNull(direct.chapter)
        val book = direct.book
        assertEquals(source.bookSourceUrl, book.origin)
        assertEquals(source.customOrder, book.originOrder)
        assertEquals(BookType.audio, book.type)
        val json = JsSourceEngine(source).callFunction("getChapters", listOf("book" to book))
        val chapter = JsSourceMarshaller.parseChapters(json, book, source).single()
        assertEquals(url, chapter.title)
        assertEquals(url, chapter.bookUrl)
        assertEquals(url, chapter.baseUrl)
        assertEquals("https://book.example/read/1", chapter.url)
    }

    @Test
    fun directContentPreservesDoubleColonAndPassesContextToScript() = runBlocking {
        val url = "https://[::1]/chapter/1"
        val direct = requireNotNull(Debug.directBookDebug(source, "--$url"))
        val chapter = requireNotNull(direct.chapter)
        assertEquals(url, direct.book.tocUrl)
        assertEquals("调试", chapter.title)
        val content = JsSourceBook.getContentAwait(source, direct.book, chapter, needSave = false)
        assertEquals("调试书源|$url|$url|$url|$url", content)
    }

    @Test
    fun ruleSourceKeepsItsOriginalUrlBases() {
        val rules = BookSource(bookSourceUrl = "https://source.example")
        val toc = requireNotNull(Debug.directBookDebug(rules, "++toc"))
        assertEquals("toc", toc.book.tocUrl)
        assertEquals("", toc.book.bookUrl)
        val content = requireNotNull(Debug.directBookDebug(rules, "--read/1"))
        assertEquals("", content.book.tocUrl)
        assertEquals("read/1", content.chapter?.url)
        assertEquals("", content.chapter?.baseUrl)
        assertEquals("", content.chapter?.bookUrl)
    }

    @Test
    fun normalSearchDetailAndExploreAreNotDirectDebugRequests() {
        assertNull(Debug.directBookDebug(source, "书名"))
        assertNull(Debug.directBookDebug(source, "https://[::1]/book"))
        assertNull(Debug.directBookDebug(source, "分类::https://book.example/list"))
    }

    /**
     * [Debug.contentDebug] 实际调用的是 [WebBook.getContent]（内部走 getContentAwait），
     * 这里在 JVM 上直接走同一 JS 分支，确认 fork 的 WebBook 在不落盘
     * （needSave=false）的情况下把直接调试的书籍/章节上下文原样交给脚本。
     */
    @Test
    fun webBookContentAwaitPassesDirectContextToJsSource() = runBlocking {
        val url = "https://[::1]/chapter/2"
        val direct = requireNotNull(Debug.directBookDebug(source, "--$url"))
        val chapter = requireNotNull(direct.chapter)

        val content = WebBook.getContentAwait(
            bookSource = source,
            book = direct.book,
            bookChapter = chapter,
            nextChapterUrl = null,
            needSave = false,
        )

        assertEquals("调试书源|$url|$url|$url|$url", content)
    }

    /** 每次直接调试都是新的上下文对象，会话之间不共享可变的 Book/BookChapter。 */
    @Test
    fun directDebugContextIsNotSharedBetweenSessions() {
        val first = requireNotNull(Debug.directBookDebug(source, "++https://book.example/toc"))
        val second = requireNotNull(Debug.directBookDebug(source, "++https://book.example/toc"))

        assertNotSame(first, second)
        assertNotSame(first.book, second.book)
        assertEquals(first.book.bookUrl, second.book.bookUrl)
        first.book.name = "被会话 A 改写"
        first.book.tocUrl = "https://book.example/other"
        assertEquals("调试", second.book.name)
        assertEquals("https://book.example/toc", second.book.tocUrl)

        val firstContent = requireNotNull(Debug.directBookDebug(source, "--https://book.example/1"))
        val secondContent = requireNotNull(Debug.directBookDebug(source, "--https://book.example/1"))
        assertNotSame(firstContent.chapter, secondContent.chapter)
        firstContent.chapter?.title = "被会话 A 改写"
        assertEquals("调试", secondContent.chapter?.title)
    }

    /**
     * fork 的 debugRuns 多会话模型下，由会话专属 run（MCP 调试会话式 owner）
     * 发起直接调试：进入直接调试分支（含双冒号的 -- 地址不再当成发现页），
     * 日志只进入发起它的 run；释放其中一个 run 不影响另一个。
     *
     * WebBook 抓取协程通过 Dispatchers.Main 回调，这里把 Main 换成永不执行的
     * 测试调度器，只验证同步发生的分支选择与日志路由，不触发网络/JS 执行。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sessionScopedDirectDebugLogsToItsOwnRun() {
        Dispatchers.setMain(StandardTestDispatcher())
        try {
            val ownerA = RecordingCallback()
            val ownerB = RecordingCallback()
            assertTrue(Debug.tryAcquireSessionCallback(ownerA))
            assertTrue(Debug.tryAcquireSessionCallback(ownerB))
            val sourceB = BookSource(
                bookSourceUrl = "https://other.example",
                bookSourceName = "另一书源",
                mainJs = "function getChapters() { return []; }",
            )
            val scope = CoroutineScope(Job())
            try {
                val contentUrl = "https://[::1]/chapter/1"
                val tocUrl = "https://book.example/toc"
                Debug.startDebug(scope, source, "--$contentUrl", owner = ownerA)
                Debug.startDebug(scope, sourceB, "++$tocUrl", owner = ownerB)

                // A：直接调试正文分支，而不是发现页分支。
                assertEquals(
                    listOf("⇒开始访问正文页:$contentUrl", "︾开始解析正文页"),
                    ownerA.lines,
                )
                assertFalse(ownerA.lines.any { it.contains("发现页") })
                // B：直接调试目录分支。
                assertEquals(
                    listOf("⇒开始访问目录页:$tocUrl", "︾开始解析目录页"),
                    ownerB.lines,
                )
                // 两个会话的 run 同时存在，各自的源地址都在调试中。
                assertTrue(Debug.isDebugging(source.bookSourceUrl))
                assertTrue(Debug.isDebugging(sourceB.bookSourceUrl))

                // 释放 A 的 run 不影响 B。
                assertTrue(Debug.cancelDebug(ownerA))
                assertFalse(Debug.isDebugging(source.bookSourceUrl))
                assertTrue(Debug.isDebugging(sourceB.bookSourceUrl))
                assertTrue(Debug.cancelDebug(ownerB))
                assertFalse(Debug.isDebugging(sourceB.bookSourceUrl))
                assertNull(Debug.callback)
            } finally {
                Debug.cancelDebug(ownerA)
                Debug.cancelDebug(ownerB)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** 直接调试分支的优先级与 JS 源的章节写回保护不得在后续移植中丢失。 */
    @Test
    fun directDebugBranchPrecedesOtherRoutesAndJsChaptersDeferUpdates() {
        val debug = readProjectFile("app/src/main/java/io/legado/app/model/Debug.kt")
            .replace("\r\n", "\n")
        val bookSourceStartDebug = "fun startDebug(\n" +
            "        scope: CoroutineScope,\n" +
            "        bookSource: BookSource,"
        val startDebugIndex = debug.indexOf(bookSourceStartDebug)
        assertTrue("未找到书源版 startDebug", startDebugIndex >= 0)
        val startDebug = debug.substring(startDebugIndex)
        val directBranch = startDebug.indexOf("direct != null ->")
        val absUrlBranch = startDebug.indexOf("key.isAbsUrl() ->")
        val exploreBranch = startDebug.indexOf("key.contains(\"::\") ->")
        assertTrue(directBranch >= 0)
        assertTrue(absUrlBranch > directBranch)
        assertTrue(exploreBranch > directBranch)
        // 旧的 ++/-- 独立分支已并入 directBookDebug。
        assertFalse(startDebug.contains("key.startsWith(\"++\") ->"))
        assertFalse(startDebug.contains("key.startsWith(\"--\") ->"))

        val contentDebugIndex = debug.indexOf("private fun contentDebug(")
        assertTrue("未找到 contentDebug", contentDebugIndex >= 0)
        val contentDebug = debug.substring(contentDebugIndex)
            .substringBefore("WebBook.getContent(")
        assertTrue(
            "JS 源调试章节必须延迟写回，避免临时章节元数据覆盖书架记录",
            contentDebug.contains("if (bookSource.isJsSource()) bookChapter.deferUpdates = true"),
        )
    }

    private class RecordingCallback : Debug.Callback {
        val lines = mutableListOf<String>()

        override fun printLog(state: Int, msg: String) {
            // Debug.log 会加上相对时间前缀，这里只保留日志正文。
            lines.add(msg.substringAfter("] "))
        }
    }

    private fun readProjectFile(path: String): String {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val repositoryRoot = generateSequence(userDirectory) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(repositoryRoot) { "Repository root not found from $userDirectory" }
        val file = File(repositoryRoot, path)
        require(file.isFile) { "Project file not found: $file" }
        return file.readText()
    }
}
