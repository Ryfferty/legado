package io.legado.app.ui.book.read

import android.content.Intent
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelp
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * v3.1 项20：真实 ReviewDetailDialog 渲染验收（设备）。
 *
 * 走真实链路：appDb 注入 JS 测试书源（getReviewSummary/getReviewDetail/getReviewReplies
 * 返回受控 fixture）→ ReadBookActivity 真实启动 → onReviewClick(-1)（章评入口）→
 * ReviewDetailDialog 经 JsSourceReview/ReviewRuleParser 解析净化 → 真实 RecyclerView
 * TextView 断言：具体 Span 类型与文字、安全 URL 边界、旧文本字面显示、
 * 回复前缀颜色 Span 保留、TYPE_MORE 与纯文本行不继承 movement 状态（行复用）。
 */
@RunWith(AndroidJUnit4::class)
class ReviewRichTextUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val id = UUID.randomUUID().toString()

    private val source = BookSource(
        bookSourceUrl = "https://review-richtext.invalid/$id",
        bookSourceName = "Review rich text fixture",
        enabled = true,
        mainJs = """
            var config = {
                bookSourceUrl: "https://review-richtext.invalid/$id",
                bookSourceName: "Review rich text fixture"
            };
            function search(key, page) { return []; }
            function getChapters() { return [{ title: "章节", url: "chapter" }]; }
            function getContent() { return "第一段正文。第二段正文。"; }
            function getReviewSummary(chapter, book) {
                return [{ paraIndex: -1, count: 8, paraData: "title-key" }];
            }
            function getReviewReplies(chapter, book, paraIndex, paraData, reviewId, page) {
                return { items: [{ id: "reply-paged", name: "分页", content: "分页回复纯文本" }] };
            }
            function getReviewDetail(chapter, book, paraIndex, paraData, page) {
                if (page > 1) { return { items: [] }; }
                var items = [
                    {
                        id: "rich-main",
                        name: "甲",
                        content: {
                            text: "<b>加粗</b><i>斜体</i><u>下划</u><s>删除</s><br>另<a href='https://example.com/ok'>链接</a>",
                            format: "html",
                            likeCount: 1
                        }
                    },
                    {
                        id: "attack-main",
                        name: "乙",
                        content: {
                            text: "<script>alert(1)</script><a href='javascript:alert(1)' onclick='e()'>坏链</a>安全正文",
                            format: "html"
                        }
                    },
                    { id: "plain-main", name: "丙", content: "普通 <b>字面</b> &lt;y&gt;" },
                    {
                        id: "reply-rich",
                        name: "丁",
                        content: { text: "<b>主评富文本</b>", format: "html", likeCount: 2, replyCount: 3 },
                        replies: [
                            {
                                id: "reply-html",
                                name: "戊",
                                content: { text: "<i>回复富文本</i>", format: "html", replyToName: "丁" }
                            },
                            {
                                id: "reply-plain",
                                name: "己",
                                content: { text: "普通回复", replyToName: "丁" }
                            }
                        ]
                    },
                    {
                        id: "pre-main",
                        name: "庚",
                        content: {
                            text: "<pre>\n\n尾空格  </pre>",
                            format: "html"
                        }
                    },
                    {
                        id: "list-main",
                        name: "辛",
                        content: {
                            text: "<ol><li>A<ul><li>B</li></ul></li><li>C</li></ol>",
                            format: "html"
                        }
                    }
                ];
                for (var i = 0; i < 30; i++) {
                    items.push({ id: "fill-" + i, name: "填充" + i, content: "填充" + i + " <b>字面</b> &lt;y&gt;" });
                }
                return { items: items, nextPageUrl: null };
            }
        """.trimIndent(),
    )

    private val book = Book(
        bookUrl = "https://review-richtext.invalid/book/$id",
        origin = source.bookSourceUrl,
        name = "RichText $id",
        author = "Fixture",
        type = BookType.text,
        totalChapterNum = 1,
        canUpdate = false,
    ).apply {
        setPageAnim(PageAnim.noAnim)
        setUseReplaceRule(false)
    }

    private val chapters = listOf(
        BookChapter(
            bookUrl = book.bookUrl,
            url = "chapter://$id/0",
            baseUrl = book.bookUrl,
            index = 0,
            title = "章",
        )
    )

    private lateinit var scenario: ActivityScenario<ReadBookActivity>

    @Before
    fun setUp() {
        appDb.bookSourceDao.insert(source)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        scenario = ActivityScenario.launch(
            Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl)
                .putExtra("inBookshelf", true)
        )
        await("reader book and source are active") {
            ReadBook.book?.bookUrl == book.bookUrl &&
                ReadBook.bookSource?.getKey() == source.getKey()
        }
    }

    @After
    fun tearDown() {
        if (::scenario.isInitialized && scenario.state != Lifecycle.State.DESTROYED) {
            scenario.close()
        }
        chapters.forEach { BookHelp.delContent(book, it) }
        CacheBook.cacheBookMap.remove(book.bookUrl)?.stop()
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookDao.delete(book)
        appDb.bookSourceDao.delete(source)
    }

    @Test
    fun richRowsRenderSanitizedSpansAndSafeLinksOnly() {
        openReviewDialog()

        main { activity ->
            // 主评富文本：强调/链接 Span 与文字逐一核对
            val tv = rowTextView(activity, 0)
            val text = tv.text
            assertTrue("row 0 must be spannable: ${text.javaClass}", text is Spanned)
            text as Spanned
            assertEquals("加粗斜体下划删除\n另链接", text.toString())
            spanText(text, StyleSpan::class.java) { it.style == Typeface.BOLD }.let {
                assertEquals("加粗", it)
            }
            spanText(text, StyleSpan::class.java) { it.style == Typeface.ITALIC }.let {
                assertEquals("斜体", it)
            }
            spanText(text, android.text.style.UnderlineSpan::class.java) { true }.let {
                assertEquals("下划", it)
            }
            spanText(text, android.text.style.StrikethroughSpan::class.java) { true }.let {
                assertEquals("删除", it)
            }
            val links = text.getSpans(0, text.length, URLSpan::class.java)
            assertEquals(1, links.size)
            val link = links.single()
            assertEquals("https://example.com/ok", link.url)
            assertEquals("链接", text.subSequence(text.getSpanStart(link), text.getSpanEnd(link)).toString())
            // 走既有链接打开流程的自定义 URLSpan（onClick → Context.openUrl）
            assertEquals("ReviewLinkSpan", link.javaClass.simpleName)
            assertTrue(tv.movementMethod is LinkMovementMethod)
        }

        main { activity ->
            // 攻击样本：script 子树删除、javascript: 链接降级为纯文本、无危险 URLSpan
            val tv = rowTextView(activity, 1)
            val text = tv.text
            assertTrue(text is Spanned)
            text as Spanned
            val value = text.toString()
            assertTrue(value.contains("坏链"))
            assertTrue(value.contains("安全正文"))
            assertFalse("script content must be dropped: $value", value.contains("alert"))
            assertEquals(0, text.getSpans(0, text.length, URLSpan::class.java).size)
            assertEquals(0, text.getSpans(0, text.length, StyleSpan::class.java).size)
        }

        main { activity ->
            // 富文本主评（含回复组的主行）
            val tv = rowTextView(activity, 3)
            val text = tv.text as Spanned
            assertEquals("主评富文本", text.toString())
            assertEquals(1, text.getSpans(0, text.length, StyleSpan::class.java).size)
        }
    }

    @Test
    fun preRowsKeepLeadingBlankLineAndTrailingSpaces() {
        openReviewDialog()

        main { activity ->
            val tv = rowTextView(activity, 7)
            val text = tv.text
            assertTrue("pre row must be spannable: ${text.javaClass}", text is Spanned)
            text as Spanned
            // 前导空行与尾随空格都是 pre 内容，渲染不得按布局空白裁剪
            assertEquals("\n尾空格  ", text.toString())
            assertEquals("\n尾空格  ", spanText(text, TypefaceSpan::class.java) { true })
        }
    }

    @Test
    fun nestedListsKeepNearestListContext() {
        openReviewDialog()

        main { activity ->
            val tv = rowTextView(activity, 8)
            val text = tv.text
            assertTrue("list row must be spannable: ${text.javaClass}", text is Spanned)
            // 内层 ul 必须是 bullet，且不能污染外层 ol 的编号（C 仍为 2）
            assertEquals("1. A\n• B\n2. C", text.toString())
        }
    }

    @Test
    fun legacyPlainRowsAndReplyPrefixStayLiteral() {
        openReviewDialog()

        main { activity ->
            // 旧数据：无 format 声明 → 字面文本、无 Span、无 movement
            val tv = rowTextView(activity, 2)
            assertEquals("普通 <b>字面</b> &lt;y&gt;", tv.text.toString())
            assertFalse("plain row must not be spannable", tv.text is Spanned)
            assertNull(tv.movementMethod)
        }

        main { activity ->
            // 富文本回复：前缀永远纯文本并保留颜色 Span，随后接富文本 Span
            val tv = rowTextView(activity, 4)
            val text = tv.text
            assertTrue(text is Spanned)
            text as Spanned
            assertEquals("回复 丁：回复富文本", text.toString())
            val prefixSpan = text.getSpans(0, text.length, ForegroundColorSpan::class.java).single()
            assertEquals("回复 丁：", text.subSequence(0, text.getSpanEnd(prefixSpan)).toString())
            assertEquals(1, text.getSpans(0, text.length, StyleSpan::class.java).size)
            assertEquals(0, text.getSpans(0, text.length, URLSpan::class.java).size)
            assertTrue(tv.movementMethod is LinkMovementMethod)
        }

        main { activity ->
            // 旧纯文本回复：既有行为原样（前缀颜色 Span ＋ 纯文本内容）
            val tv = rowTextView(activity, 5)
            val text = tv.text
            assertTrue(
                "row5 text=$text class=${text.javaClass} movement=${tv.movementMethod}",
                text is Spanned
            )
            text as Spanned
            assertEquals("回复 丁：普通回复", text.toString())
            assertEquals(1, text.getSpans(0, text.length, ForegroundColorSpan::class.java).size)
            assertEquals(0, text.getSpans(0, text.length, URLSpan::class.java).size)
            assertNull(tv.movementMethod)
        }

        main { activity ->
            // TYPE_MORE 加载行：纯文本提示，不继承上一条富文本的 movement 状态
            val tv = rowTextView(activity, 6)
            val value = tv.text.toString()
            assertTrue("unexpected more row text: $value", value.contains("1"))
            assertFalse(tv.text is Spanned)
            assertNull(tv.movementMethod)
        }
    }

    @Test
    fun rowReuseDoesNotLeakSpanOrMovementState() {
        openReviewDialog()

        // 滚到底部：富文本行滚出后被回收复用于纯文本填充行
        scrollTo(36)
        main { activity ->
            val recycler = dialogRecycler(activity)
            val manager = recycler.layoutManager as LinearLayoutManager
            val first = manager.findFirstVisibleItemPosition()
            val last = manager.findLastVisibleItemPosition()
            assertTrue("expected filler rows visible, got $first..$last", first >= 7)
            for (position in first..last) {
                val tv = rowTextView(activity, position)
                val value = tv.text.toString()
                assertTrue("filler literal expected at $position: $value", value.contains("<b>字面</b> &lt;y&gt;"))
                assertFalse("row $position must not be spannable", tv.text is Spanned)
                assertNull("row $position must clear movement", tv.movementMethod)
            }
        }

        // 滚回顶部：富文本行重新绑定后 Span 与 movement 恢复，纯文本行保持干净
        scrollTo(0)
        main { activity ->
            val rich = rowTextView(activity, 0)
            val text = rich.text as Spanned
            assertEquals("加粗斜体下划删除\n另链接", text.toString())
            assertEquals(1, text.getSpans(0, text.length, URLSpan::class.java).size)
            assertTrue(rich.movementMethod is LinkMovementMethod)
            val plain = rowTextView(activity, 2)
            assertEquals("普通 <b>字面</b> &lt;y&gt;", plain.text.toString())
            assertNull(plain.movementMethod)
        }
    }

    private fun openReviewDialog() {
        main { it.onReviewClick(-1, 8, 0) }
        await("review dialog rows fully rendered") { activity ->
            val dialog = activity.supportFragmentManager.fragments
                .filterIsInstance<ReviewDetailDialog>()
                .singleOrNull()
            val recycler = dialog?.view?.findViewById<RecyclerView>(R.id.recycler_view)
            recycler != null && recycler.adapter?.itemCount == EXPECTED_ROW_COUNT &&
                recycler.findViewHolderForAdapterPosition(0) != null
        }
    }

    private fun scrollTo(position: Int) {
        main { dialogRecycler(it).layoutManager!!.scrollToPosition(position) }
        await("row $position laid out") { activity ->
            dialogRecycler(activity).findViewHolderForAdapterPosition(position) != null
        }
        instrumentation.waitForIdleSync()
    }

    private fun dialogRecycler(activity: ReadBookActivity): RecyclerView {
        val dialog = activity.supportFragmentManager.fragments
            .filterIsInstance<ReviewDetailDialog>()
            .singleOrNull() ?: error("ReviewDetailDialog not shown")
        return dialog.requireView().findViewById(R.id.recycler_view)
    }

    private fun rowTextView(activity: ReadBookActivity, position: Int): TextView {
        val holder = dialogRecycler(activity).findViewHolderForAdapterPosition(position)
            ?: error("no view holder at $position")
        return holder.itemView.findViewById(R.id.tv_content)
    }

    private fun <T : Any> spanText(
        text: Spanned,
        spanType: Class<T>,
        filter: (T) -> Boolean,
    ): String {
        val span = text.getSpans(0, text.length, spanType).first(filter)
        return text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString()
    }

    private fun await(description: String, condition: (ReadBookActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30000
        do {
            if (main(condition)) return
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out: $description; book=${ReadBook.book?.bookUrl}; diag=${diagnostics()}")
    }

    private fun diagnostics(): String {
        val activityState = scenario.state
        return main { activity ->
            val fragments = activity.supportFragmentManager.fragments.joinToString {
                "${it.javaClass.simpleName}(view=${it.view != null})"
            }
            val dialog = activity.supportFragmentManager.fragments
                .filterIsInstance<ReviewDetailDialog>()
                .singleOrNull()
            val recycler = dialog?.view?.findViewById<RecyclerView>(R.id.recycler_view)
            val adapterCount = recycler?.adapter?.itemCount
            val tvMsg = dialog?.view?.findViewById<TextView>(R.id.tv_msg)
            "state=$activityState fragments=[$fragments] adapterCount=$adapterCount " +
                "tvMsg=${tvMsg?.text} tvMsgVisible=${tvMsg?.visibility}"
        }
    }

    private fun <T> main(block: (ReadBookActivity) -> T): T {
        var value: T? = null
        scenario.onActivity { value = block(it) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private companion object {
        // 6 条主评（其中 1 条含 2 条回复＋1 个 TYPE_MORE 行）＋30 条填充
        const val EXPECTED_ROW_COUNT = 39
    }
}
