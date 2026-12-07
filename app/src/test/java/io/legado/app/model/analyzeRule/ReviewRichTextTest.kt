package io.legado.app.model.analyzeRule

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ReviewRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/**
 * v3.1 项20：段评富文本净化与内容协议 format 声明。
 * 覆盖主线冻结契约 §11.1/§11.2：15 标签白名单、攻击矩阵、幂等、
 * format 三类输入（声明/缺失/非法值）与旧数据默认纯文本。
 */
class ReviewRichTextTest {

    private val baseUrl = "https://example.com/chapter/1"

    // ---------- 白名单：15 个标签逐个保留 ----------

    @Test
    fun `keeps every whitelisted tag`() {
        val fixtures = mapOf(
            "<a href=\"https://example.com/x\">link</a>" to "<a href=\"https://example.com/x\">link</a>",
            "<b>bold</b>" to "<b>bold</b>",
            "<strong>strong</strong>" to "<strong>strong</strong>",
            "<i>italic</i>" to "<i>italic</i>",
            "<em>em</em>" to "<em>em</em>",
            "<u>underline</u>" to "<u>underline</u>",
            "<s>strike</s>" to "<s>strike</s>",
            "a<br>b" to "a<br>b",
            "<p>para</p>" to "<p>para</p>",
            "<blockquote>quote</blockquote>" to "<blockquote>quote</blockquote>",
            "<pre>pre</pre>" to "<pre>pre</pre>",
            "<code>code</code>" to "<code>code</code>",
            "<ul><li>one</li><li>two</li></ul>" to "<ul><li>one</li><li>two</li></ul>",
            "<ol><li>one</li></ol>" to "<ol><li>one</li></ol>",
            "<b><i>nested</i></b>" to "<b><i>nested</i></b>",
        )
        fixtures.forEach { (input, expected) ->
            assertEquals("input=$input", expected, ReviewRichText.sanitize(input))
        }
    }

    @Test
    fun `whitelist is closed to exactly fifteen tags with anchor href only`() {
        assertEquals(
            listOf(
                "a", "b", "strong", "i", "em", "u", "s", "br", "p",
                "blockquote", "pre", "code", "ul", "ol", "li",
            ),
            ReviewRichText.ALLOWED_TAGS,
        )
        // 其余标签不在白名单：去标签保留子文本
        assertEquals("keep", ReviewRichText.sanitize("<div>keep</div>"))
        assertEquals("s", ReviewRichText.sanitize("<span>s</span>"))
        assertEquals("title", ReviewRichText.sanitize("<h1>title</h1>"))
        assertEquals("cell", ReviewRichText.sanitize("<table><tr><td>cell</td></tr></table>"))
        // 全局属性一律去除
        assertEquals(
            "text",
            ReviewRichText.sanitize("<span style=\"color:red\" class=\"c\" id=\"i\" lang=\"zh\" title=\"t\">text</span>"),
        )
    }

    // ---------- 攻击矩阵 ----------

    @Test
    fun `removes dangerous elements with their whole subtree`() {
        assertEquals("after", ReviewRichText.sanitize("<script>alert(1)</script>after"))
        assertEquals("t", ReviewRichText.sanitize("<style>.a{color:red}</style>t"))
        assertEquals("ok", ReviewRichText.sanitize("<iframe src=\"https://evil.example\"></iframe>ok"))
        assertEquals(
            "ok",
            ReviewRichText.sanitize("<object data=\"https://evil.example\"><param name=\"x\" value=\"y\">inner</object>ok"),
        )
        assertEquals("ok", ReviewRichText.sanitize("<embed src=\"https://evil.example\">ok"))
        assertEquals("kept", ReviewRichText.sanitize("<div><script>alert(1)</script>kept</div>"))
        assertEquals(
            "clean",
            ReviewRichText.sanitize("<div><iframe srcdoc=\"<script>x</script>\">bad</iframe>clean</div>"),
        )
    }

    @Test
    fun `drops event attributes unconditionally`() {
        assertEquals(
            "<a href=\"https://example.com/ok\">L</a>",
            ReviewRichText.sanitize("<a href=\"https://example.com/ok\" onclick=\"evil()\" onerror=\"x\">L</a>"),
        )
        assertEquals(
            "<p>text</p>",
            ReviewRichText.sanitize("<p onmouseover=\"evil()\" onload=\"evil()\">text</p>"),
        )
    }

    @Test
    fun `media tags are not whitelisted and never load`() {
        assertEquals("text", ReviewRichText.sanitize("<img src=\"https://example.com/i.png\" onerror=\"x()\">text"))
        assertEquals("text", ReviewRichText.sanitize("<audio src=\"https://example.com/a.mp3\">text"))
        assertEquals("text", ReviewRichText.sanitize("<video src=\"https://example.com/v.mp4\">text"))
        assertEquals(
            "text",
            ReviewRichText.sanitize("<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">text"),
        )
    }

    @Test
    fun `unsafe and relative hrefs lose the attribute but keep the text`() {
        assertEquals("<a>J</a>", ReviewRichText.sanitize("<a href=\"javascript:alert(1)\">J</a>"))
        assertEquals("<a>J</a>", ReviewRichText.sanitize("<a href=\"JaVaScRiPt:alert(1)\">J</a>"))
        assertEquals("<a>J</a>", ReviewRichText.sanitize("<a href=\"&#106;avascript:alert(1)\">J</a>"))
        assertEquals("<a>J</a>", ReviewRichText.sanitize("<a href=\"&#x6a;avascript:alert(1)\">J</a>"))
        assertEquals("<a>J</a>", ReviewRichText.sanitize("<a href=\"java\tscript:alert(1)\">J</a>"))
        assertEquals("<a>D</a>", ReviewRichText.sanitize("<a href=\"data:text/html;base64,PHNjcmlwdD4=\">D</a>"))
        assertEquals("<a>V</a>", ReviewRichText.sanitize("<a href=\"vbscript:x\">V</a>"))
        assertEquals("<a>R</a>", ReviewRichText.sanitize("<a href=\"/relative\">R</a>"))
        assertEquals("<a>A</a>", ReviewRichText.sanitize("<a href=\"#anchor\">A</a>"))
    }

    @Test
    fun `http and https hrefs survive with case insensitive scheme`() {
        // 协议判定大小写不敏感；jsoup 规范化输出把 scheme 转小写，其余保留原值
        assertEquals(
            "<a href=\"https://EXAMPLE.COM/u\">U</a>",
            ReviewRichText.sanitize("<a href=\"HTTPS://EXAMPLE.COM/u\">U</a>"),
        )
        assertEquals(
            "<a href=\"http://example.com/?x=1&amp;y=2\">A</a>",
            ReviewRichText.sanitize("<a href=\"http://example.com/?x=1&y=2\">A</a>"),
        )
    }

    @Test
    fun `text entities stay escaped in the normalized output`() {
        assertEquals("<p>a &lt; b &amp; c</p>", ReviewRichText.sanitize("<p>a &lt; b &amp; c</p>"))
        // 规范化形态：文本节点按实体转义输出，字面 < 与 &lt; 输入归一到同一形态
        assertEquals("a &lt; b", ReviewRichText.sanitize("a &lt; b"))
        assertEquals("a &lt; b", ReviewRichText.sanitize("a < b"))
    }

    @Test
    fun `pre keeps leading blank lines and trailing whitespace with a stable canonical form`() {
        // 前导空行属于 pre 内容：规范串保留，连续净化不得再吃一层换行
        val leadingBlankLine = "<pre>\n\nx</pre>"
        assertEquals(leadingBlankLine, ReviewRichText.sanitize(leadingBlankLine))
        assertEquals(leadingBlankLine, ReviewRichText.sanitize(ReviewRichText.sanitize(leadingBlankLine)))
        val manyLeadingNewlines = "<pre>\n\n\nx</pre>"
        assertEquals(manyLeadingNewlines, ReviewRichText.sanitize(manyLeadingNewlines))
        assertEquals(
            manyLeadingNewlines,
            ReviewRichText.sanitize(ReviewRichText.sanitize(manyLeadingNewlines)),
        )
        // 尾随空格/换行属于 pre 内容，规范形态原样保留
        assertEquals("<pre>a  \n</pre>", ReviewRichText.sanitize("<pre>a  \n</pre>"))
        assertEquals("<pre>a  </pre>", ReviewRichText.sanitize("<pre>a  </pre>"))
        // 无前导换行与 <pre><code> 形式保持稳定
        assertEquals("<pre>line1\nline2</pre>", ReviewRichText.sanitize("<pre>line1\nline2</pre>"))
        assertEquals(
            "<pre><code>a\nb</code></pre>",
            ReviewRichText.sanitize("<pre><code>a\nb</code></pre>"),
        )
    }

    @Test
    fun `sanitize is idempotent for pre whitespace fixtures`() {
        listOf(
            "<pre>\n\nx</pre>",
            "<pre>\n\n\nx</pre>",
            "<pre>\n</pre>",
            "<pre>a  \n</pre>",
            "<pre>a  </pre>",
            "<pre>\n<b>x</b></pre>",
            "<div><pre>\n\nx</pre></div>",
            "<pre><code>a\nb</code></pre>",
        ).forEach { input ->
            val once = ReviewRichText.sanitize(input)
            assertEquals("idempotent for input=$input", once, ReviewRichText.sanitize(once))
        }
    }

    @Test
    fun `top level non whitelisted containers unwrap and keep their text`() {
        // 评论片段按 body 片段解析：顶层 template/title 不得因进入 head 而丢文本
        assertEquals(
            "keep<b>bold</b>",
            ReviewRichText.sanitize("<template>keep<b>bold</b></template>"),
        )
        assertEquals("keep<b>x</b>", ReviewRichText.sanitize("<title>keep</title><b>x</b>"))
        assertEquals(
            "keep<b>x</b>",
            ReviewRichText.sanitize("<head><title>keep</title></head><b>x</b>"),
        )
        assertEquals(
            "beforekeep<b>bold</b>after",
            ReviewRichText.sanitize("<div>before<template>keep<b>bold</b></template>after</div>"),
        )
        // 五类删子树标签仍然连文本删除（含嵌在 template 内的情况）
        assertEquals("after", ReviewRichText.sanitize("<script>keep</script>after"))
        assertEquals(
            "after",
            ReviewRichText.sanitize("<template><script>keep</script></template>after"),
        )
        assertFalse("template" in ReviewRichText.REMOVED_WITH_SUBTREE)
        assertFalse("title" in ReviewRichText.REMOVED_WITH_SUBTREE)
    }

    @Test
    fun `sanitize is idempotent for every fixture`() {
        val fixtures = listOf(
            "<b>bold</b>",
            "<a href=\"https://example.com/x\">link</a>",
            "<a href=\"https://example.com/?x=1&y=2\">A</a>",
            "<ul><li>one</li><li>two</li></ul>",
            "<p>a &lt; b</p>",
            "<blockquote><p>quote</p></blockquote>",
            "<pre>line1\nline2</pre>",
            "<div><script>alert(1)</script>kept</div>",
            "<a href=\"javascript:alert(1)\">J</a>",
            "<img src=\"https://example.com/i.png\" onerror=\"x()\">text",
            "  <b> spaced </b>  ",
            "<p>a</p>\n<p>b</p>",
        )
        fixtures.forEach { input ->
            val once = ReviewRichText.sanitize(input)
            assertEquals("idempotent for input=$input", once, ReviewRichText.sanitize(once))
        }
    }

    // ---------- format 字段判定（区分大小写，不 trim） ----------

    @Test
    fun `format accepts only the exact html string`() {
        assertTrue(ReviewRichText.isHtmlFormat("html"))
        assertFalse(ReviewRichText.isHtmlFormat("HTML"))
        assertFalse(ReviewRichText.isHtmlFormat("Html"))
        assertFalse(ReviewRichText.isHtmlFormat("html "))
        assertFalse(ReviewRichText.isHtmlFormat(" html"))
        assertFalse(ReviewRichText.isHtmlFormat("markdown"))
        assertFalse(ReviewRichText.isHtmlFormat(""))
        assertFalse(ReviewRichText.isHtmlFormat(null))
        assertFalse(ReviewRichText.isHtmlFormat(1.0))
        assertFalse(ReviewRichText.isHtmlFormat(Any()))
    }

    // ---------- 内容协议：format 三类输入 ----------

    @Test
    fun `declared html content is sanitized and marked`() {
        val protocol = parse("""{"text":"<b>好看</b>","format":"html"}""")
        assertEquals("<b>好看</b>", protocol!!.text)
        assertEquals(ReviewRichText.FORMAT_HTML, protocol.contentFormat)
    }

    @Test
    fun `declared html content drops dangerous markup before storage`() {
        val protocol = parse(
            """{"text":"<script>alert(1)</script><a href='javascript:x' onclick='e()'>点我</a>正文","format":"html"}"""
        )
        assertEquals("<a>点我</a>正文", protocol!!.text)
        assertEquals(ReviewRichText.FORMAT_HTML, protocol.contentFormat)
    }

    @Test
    fun `missing format keeps legacy plain text byte for byte`() {
        val protocol = parse("""{"text":"<b>x</b> &lt;y&gt;"}""")
        assertEquals("<b>x</b> &lt;y&gt;", protocol!!.text)
        assertNull(protocol.contentFormat)
    }

    @Test
    fun `illegal format values are treated as undeclared`() {
        listOf(
            """{"text":"<b>x</b>","format":"HTML"}""",
            """{"text":"<b>x</b>","format":"markdown"}""",
            """{"text":"<b>x</b>","format":"html "}""",
            """{"text":"<b>x</b>","format":1}""",
            """{"text":"<b>x</b>","format":null}""",
            """{"text":"<b>x</b>","format":{"value":"html"}}""",
            """{"text":"<b>x</b>","format":true}""",
        ).forEach { raw ->
            val protocol = parse(raw)
            assertEquals("raw=$raw", "<b>x</b>", protocol!!.text)
            assertNull("raw=$raw", protocol.contentFormat)
        }
    }

    @Test
    fun `non json and unknown json inputs keep the legacy fallback`() {
        assertNull(parse("a < b && b > c"))
        assertNull(parse("""{"other":"kept"}"""))
        assertNull(parse("""{"text":}"""))
        assertNull(parse(""))
        // format 单独出现不构成协议识别
        assertNull(parse("""{"format":"html"}"""))
        // text 为空白时不识别（与旧 {"text":""} 行为一致）
        assertNull(parse("""{"text":"","format":"html"}"""))
    }

    @Test
    fun `html declaration with other protocol fields still carries them`() {
        val protocol = parse(
            """{"text":"<i>y</i>","format":"html","replyToName":"Alice","time":"now","likeCount":3}"""
        )
        assertEquals("<i>y</i>", protocol!!.text)
        assertEquals(ReviewRichText.FORMAT_HTML, protocol.contentFormat)
        assertEquals("Alice", protocol.replyToName)
        assertEquals("now", protocol.time)
        assertEquals(3, protocol.likeCount)
    }

    // ---------- 规则解析链贯通（主评＋内嵌回复） ----------

    private val source = BookSource(
        bookSourceUrl = "https://example.com",
        bookSourceName = "Review source",
    )
    private val book = Book(bookUrl = "https://example.com/book", origin = source.bookSourceUrl)
    private val chapter = BookChapter(url = baseUrl, bookUrl = book.bookUrl)

    @Test
    fun `rule detail items carry content format for main comments and replies`() {
        val result = ReviewRuleParser.parseDetailPage(
            body = """
                {
                  "items": [
                    {
                      "id": "m1",
                      "name": "Alice",
                      "content": "{\"text\":\"<b>主评</b><script>bad()</script>\",\"format\":\"html\"}",
                      "replies": [
                        {
                          "id": "r1",
                          "name": "Bob",
                          "content": "{\"text\":\"<i>回复</i>\",\"format\":\"html\",\"replyToName\":\"Alice\"}"
                        },
                        {
                          "id": "r2",
                          "name": "Carol",
                          "content": "普通回复 <b>字面</b>"
                        }
                      ]
                    },
                    {
                      "id": "m2",
                      "name": "Dave",
                      "content": "{\"text\":\"<b>旧格式</b>\"}"
                    }
                  ]
                }
            """.trimIndent(),
            rule = ReviewRule(
                detailListRule = "$.items",
                detailIdRule = "$.id",
                detailNameRule = "$.name",
                detailContentRule = "$.content",
                replyListRule = "$.replies",
                replyIdRule = "$.id",
                replyNameRule = "$.name",
                replyContentRule = "$.content",
            ),
            nextPageRule = null,
            baseUrl = baseUrl,
            source = source,
            book = book,
            chapter = chapter,
            context = EmptyCoroutineContext,
            paraIndex = "1",
            paraData = "",
            page = "1",
        )

        val main = result.items[0]
        assertEquals("<b>主评</b>", main.content)
        assertEquals(ReviewRichText.FORMAT_HTML, main.contentFormat)
        val htmlReply = main.replies[0]
        assertEquals("<i>回复</i>", htmlReply.content)
        assertEquals(ReviewRichText.FORMAT_HTML, htmlReply.contentFormat)
        assertEquals("Alice", htmlReply.replyToName)
        val plainReply = main.replies[1]
        assertEquals("普通回复 <b>字面</b>", plainReply.content)
        assertNull(plainReply.contentFormat)
        val legacyMain = result.items[1]
        assertEquals("<b>旧格式</b>", legacyMain.content)
        assertNull(legacyMain.contentFormat)
    }

    private fun parse(raw: String): ReviewRuleParser.ContentProtocol? {
        return ReviewRuleParser.parseContentProtocol(raw, baseUrl)
    }
}
