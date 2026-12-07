package io.legado.app.ui.book.read

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import android.view.View
import io.legado.app.model.analyzeRule.ReviewRichText
import io.legado.app.utils.dpToPx
import io.legado.app.utils.openUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * 段评富文本渲染（v3.1 项20）：把已净化 HTML（[ReviewRichText.sanitize] 的输出，
 * 只含 15 个白名单标签）转换为 Spannable。
 *
 * 只接收净化后的串；未净化 HTML 不得进入本类。语义对齐 Web 端 ReviewRichText.vue：
 * 文字、段落/换行、强调、列表与链接一致，不强求像素一致。
 * 作者名/replyToName 与回复前缀永远是纯文本（前缀仅保留既有颜色 Span）。
 */
internal object ReviewRichTextSpan {

    private val BLOCK_TAGS = hashSetOf("p", "blockquote", "pre", "ul", "ol", "li")
    private val PARAGRAPH_GAP_TAGS = hashSetOf("p", "blockquote", "pre", "ul", "ol")
    private val WHITESPACE_RUN = Regex("\\s+")

    /** 块级引用与列表的缩进（dp，列表按层级累加）。 */
    private const val LIST_INDENT_DP = 20

    /** 主评内容：净化 HTML → Spannable。 */
    fun buildContent(html: String): CharSequence {
        val builder = SpannableStringBuilder()
        appendHtml(builder, html)
        return builder
    }

    /** 回复内容：纯文本前缀（保留既有颜色 Span）＋净化 HTML。 */
    fun buildReplyContent(html: String, replyToName: String, prefixColor: Int): CharSequence {
        val builder = SpannableStringBuilder()
        if (replyToName.isNotEmpty()) {
            val prefix = "回复 $replyToName："
            builder.append(prefix)
            builder.setSpan(
                ForegroundColorSpan(prefixColor),
                0,
                prefix.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        appendHtml(builder, html)
        return builder
    }

    /**
     * 把净化 HTML 追加到 [builder] 尾部（span 偏移随追加位置自适应）。
     * 块级语义与 Web 浏览器一致：块前换行、空白折叠、pre 原样。
     */
    fun appendHtml(builder: SpannableStringBuilder, html: String) {
        val body = Jsoup.parse(html).body()
        val context = RenderContext(builder)
        renderNodes(body.childNodes(), context)
        // pre 内容（含尾随空格/换行）是正文；只裁掉块之间补出的布局空白。
        trimTrailingWhitespace(builder, context.protectedUntil)
    }

    private class RenderContext(
        val builder: SpannableStringBuilder,
        var verbatim: Boolean = false,
        var pendingGap: Boolean = false,
        var listDepth: Int = 0,
        /** 最近的列表容器栈：li 的标记/编号由**最近**容器决定，ul/ol 各自建上下文。 */
        val listStack: ArrayDeque<ListContext> = ArrayDeque(),
        /** 该偏移之前的空白来自 pre 正文，任何布局裁剪都不得越过。 */
        var protectedUntil: Int = 0,
    )

    private class ListContext(val ordered: Boolean, var counter: Int = 0)

    private fun renderNodes(nodes: List<Node>, context: RenderContext) {
        for (node in nodes) {
            when (node) {
                is TextNode -> appendText(context, node)
                is Element -> renderElement(node, context)
                else -> Unit
            }
        }
    }

    private fun renderElement(element: Element, context: RenderContext) {
        val tag = element.tagName()
        if (tag == "br") {
            context.builder.append('\n')
            return
        }
        val isBlock = tag in BLOCK_TAGS
        if (isBlock) openBlock(context, tag)
        val start = context.builder.length
        when (tag) {
            "pre" -> {
                val previous = context.verbatim
                context.verbatim = true
                renderNodes(element.childNodes(), context)
                context.verbatim = previous
            }

            "ul" -> {
                context.listDepth++
                context.listStack.addLast(ListContext(ordered = false))
                renderNodes(element.childNodes(), context)
                context.listStack.removeLast()
                context.listDepth--
            }

            "ol" -> {
                context.listDepth++
                context.listStack.addLast(ListContext(ordered = true))
                renderNodes(element.childNodes(), context)
                context.listStack.removeLast()
                context.listDepth--
            }

            "li" -> renderListItem(element, context)

            else -> renderNodes(element.childNodes(), context)
        }
        applySpans(element, context, start)
        if (isBlock) closeBlock(context, tag)
    }

    private fun renderListItem(element: Element, context: RenderContext) {
        val builder = context.builder
        val list = context.listStack.lastOrNull()
        if (list != null && list.ordered) {
            list.counter++
            builder.append("${list.counter}. ")
        } else {
            builder.append("• ")
        }
        renderNodes(element.childNodes(), context)
    }

    private fun applySpans(element: Element, context: RenderContext, start: Int) {
        val builder = context.builder
        val end = builder.length
        if (end <= start) return
        val span = when (element.tagName()) {
            "b", "strong" -> StyleSpan(Typeface.BOLD)
            "i", "em" -> StyleSpan(Typeface.ITALIC)
            "u" -> UnderlineSpan()
            "s" -> StrikethroughSpan()
            "code", "pre" -> TypefaceSpan("monospace")
            "blockquote" -> LeadingMarginSpan.Standard(quoteIndentPx())
            "a" -> createLinkSpan(element)
            "li" -> LeadingMarginSpan.Standard(0, listIndentPx(context.listDepth))
            else -> null
        } ?: return
        builder.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun createLinkSpan(element: Element): ReviewLinkSpan? {
        val href = element.attr("href")
        // 防御性校验：sanitize 已保证仅 http/https；不安全值不产生可点击链接
        if (!href.startsWith("http://", ignoreCase = true) &&
            !href.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        return ReviewLinkSpan(href)
    }

    /** a[href] 可点击：URLSpan 走既有链接打开流程（Context.openUrl → 浏览器 Intent）。 */
    private class ReviewLinkSpan(private val url: String) : URLSpan(url) {

        override fun onClick(widget: View) {
            widget.context.openUrl(url)
        }
    }

    private fun openBlock(context: RenderContext, tag: String) {
        val builder = context.builder
        trimTrailingWhitespace(builder, context.protectedUntil)
        if (builder.isNotEmpty()) {
            if (builder.last() != '\n') builder.append('\n')
            if (context.pendingGap && tag in PARAGRAPH_GAP_TAGS) builder.append('\n')
        }
        context.pendingGap = false
    }

    private fun closeBlock(context: RenderContext, tag: String) {
        val builder = context.builder
        if (tag == "pre") {
            // pre 尾部空白/换行属于内容：保护到当前长度，不能按布局空白裁掉。
            context.protectedUntil = builder.length
            if (builder.isNotEmpty() && builder.last() != '\n') builder.append('\n')
            context.pendingGap = true
            return
        }
        trimTrailingWhitespace(builder, context.protectedUntil)
        builder.append('\n')
        context.pendingGap = tag in PARAGRAPH_GAP_TAGS
    }

    private fun appendText(context: RenderContext, node: TextNode) {
        val builder = context.builder
        if (context.verbatim) {
            // pre 内保留原始空白（getWholeText 不折叠换行）。
            // 首个换行已由 HTML 解析器按 pre 语义消费；规范串里的保护换行也由解析器
            // 吃掉，因此在渲染阶段再做手删会把作者写的空行（内容）删掉。
            val value = node.getWholeText()
            if (value.isNotEmpty()) builder.append(value)
            return
        }
        // 普通文本：实体已解码、空白折叠为单空格（与浏览器语义一致）
        val collapsed = WHITESPACE_RUN.replace(node.text(), " ")
        if (collapsed.isEmpty()) return
        var value = collapsed
        if (builder.isEmpty() || builder.last() == '\n') {
            value = value.trimStart()
        }
        if (value.isNotEmpty()) builder.append(value)
    }

    private fun trimTrailingWhitespace(builder: SpannableStringBuilder, floor: Int = 0) {
        while (builder.length > floor && builder.last().isWhitespace()) {
            builder.delete(builder.length - 1, builder.length)
        }
    }

    private fun quoteIndentPx(): Int = LIST_INDENT_DP.dpToPx()

    private fun listIndentPx(depth: Int): Int = LIST_INDENT_DP * depth.coerceAtLeast(1)
}
