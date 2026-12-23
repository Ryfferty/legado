package io.legado.app.ui.book.read

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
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
 *
 * 批九 P6-04 三预算落点（方案 §2A-4）：
 * - 渲染前统一走 [ReviewRichText.planRender]：输入硬限/净化后树限/显示预算生效，
 *   树超限已降级为净化后纯文本，不再执行富文本渲染；
 * - 递归渲染对深度/节点上限再设第二道守卫（appendHtml 对已净化串会再解析一次），
 *   守卫触发时回滚并降级纯文本，不栈溢出、不崩溃；
 * - 显示层 1024 code point 软截断＋展开至 4096；展开/收起只切换已净化有界内容，
 *   不重新解析无界树，超 4096 截断并带 truncated 标记。
 */
internal object ReviewRichTextSpan {

    private val BLOCK_TAGS = hashSetOf("p", "blockquote", "pre", "ul", "ol", "li")
    private val PARAGRAPH_GAP_TAGS = hashSetOf("p", "blockquote", "pre", "ul", "ol")
    private val WHITESPACE_RUN = Regex("\\s+")

    /** 块级引用与列表的缩进（dp，列表按层级累加）。 */
    private const val LIST_INDENT_DP = 20

    /** 主评内容：净化 HTML → Spannable（默认初始软截断状态，可展开至显示上限）。 */
    fun buildContent(
        html: String,
        expanded: Boolean = false,
        onToggleExpand: (() -> Unit)? = null,
        markerColor: Int = Color.GRAY,
    ): CharSequence {
        val builder = SpannableStringBuilder()
        appendRichContent(builder, html, expanded, markerColor, onToggleExpand)
        return builder
    }

    /** 回复内容：纯文本前缀（保留既有颜色 Span）＋净化 HTML。 */
    fun buildReplyContent(
        html: String,
        replyToName: String,
        prefixColor: Int,
        expanded: Boolean = false,
        onToggleExpand: (() -> Unit)? = null,
        markerColor: Int = prefixColor,
    ): CharSequence {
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
        appendRichContent(builder, html, expanded, markerColor, onToggleExpand)
        return builder
    }

    /**
     * 把净化 HTML 追加到 [builder] 尾部（span 偏移随追加位置自适应）。
     * 块级语义与 Web 浏览器一致：块前换行、空白折叠、pre 原样。
     * 内部同样受输入/树/显示预算约束（显示上限 4096，超限纯文本降级）。
     */
    fun appendHtml(builder: SpannableStringBuilder, html: String) {
        val plan = planContent(html, expanded = true)
        val body = Jsoup.parse(plan.html).body()
        val start = builder.length
        if (plan.degraded) {
            builder.append(ReviewRichText.collectTreeText(body))
            return
        }
        if (!renderBoundedBody(builder, body)) {
            builder.delete(start, builder.length)
            val fallback = ReviewRichText.truncateCodePoints(
                ReviewRichText.collectTreeText(body),
                ReviewRichText.DISPLAY_MAX_CODE_POINTS
            )
            builder.append(fallback)
        }
    }

    /** 渲染计划（纯 JVM 可测，不触碰 Android 类型）：三预算＋显示截断后的有界 HTML。 */
    fun planContent(html: String, expanded: Boolean = false): ReviewRichText.RenderPlan =
        ReviewRichText.planRender(html, expanded)

    /**
     * 显示层标记：软截断显示 "…展开"（initial），展开后显示 "收起"；
     * 超 4096 或输入/树限截断时附 "（已截断）" 标记。
     * 返回是否附加了可点击 Span（调用方据此设置 LinkMovementMethod）。
     */
    fun appendDisplayMarkers(
        builder: SpannableStringBuilder,
        display: ReviewRichText.DisplayTextResult,
        markerColor: Int,
        onToggleExpand: (() -> Unit)? = null,
    ): Boolean = appendDisplayMarkers(
        builder = builder,
        truncated = display.truncated,
        expandable = display.expandable,
        expanded = display.expanded,
        hardTruncated = display.hardTruncated,
        markerColor = markerColor,
        onToggleExpand = onToggleExpand,
    )

    fun appendDisplayMarkers(
        builder: SpannableStringBuilder,
        plan: ReviewRichText.RenderPlan,
        markerColor: Int,
        onToggleExpand: (() -> Unit)? = null,
    ): Boolean = appendDisplayMarkers(
        builder = builder,
        truncated = plan.truncated,
        expandable = plan.expandable,
        expanded = plan.expanded,
        hardTruncated = plan.hardTruncated,
        markerColor = markerColor,
        onToggleExpand = onToggleExpand,
    )

    fun appendDisplayMarkers(
        builder: SpannableStringBuilder,
        truncated: Boolean,
        expandable: Boolean,
        expanded: Boolean,
        hardTruncated: Boolean,
        markerColor: Int,
        onToggleExpand: (() -> Unit)? = null,
    ): Boolean {
        if (expandable) {
            if (!expanded) {
                builder.append(ReviewRichText.ELLIPSIS)
                return appendExpandAction(builder, ReviewRichText.LABEL_EXPAND, markerColor, onToggleExpand)
            }
            if (hardTruncated) {
                builder.append(ReviewRichText.TRUNCATED_MARKER)
            }
            return appendExpandAction(builder, ReviewRichText.LABEL_COLLAPSE, markerColor, onToggleExpand)
        }
        if (truncated || hardTruncated) {
            builder.append(ReviewRichText.TRUNCATED_MARKER)
        }
        return false
    }

    private fun appendExpandAction(
        builder: SpannableStringBuilder,
        label: String,
        markerColor: Int,
        onToggleExpand: (() -> Unit)?,
    ): Boolean {
        val start = builder.length
        builder.append(label)
        val callback = onToggleExpand ?: return false
        builder.setSpan(
            ReviewExpandSpan(markerColor, callback),
            start,
            builder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return true
    }

    private fun appendRichContent(
        builder: SpannableStringBuilder,
        html: String,
        expanded: Boolean,
        markerColor: Int,
        onToggleExpand: (() -> Unit)?,
    ) {
        val plan = planContent(html, expanded)
        val body = Jsoup.parse(plan.html).body()
        val start = builder.length
        if (plan.degraded) {
            // 树超限已降级为净化后纯文本：不执行任何富文本 Span 渲染。
            builder.append(ReviewRichText.collectTreeText(body))
        } else if (!renderBoundedBody(builder, body)) {
            builder.delete(start, builder.length)
            val fallback = ReviewRichText.truncateCodePoints(
                ReviewRichText.collectTreeText(body),
                if (expanded) ReviewRichText.DISPLAY_MAX_CODE_POINTS
                else ReviewRichText.DISPLAY_SOFT_TRUNCATE_CODE_POINTS
            )
            builder.append(fallback)
        }
        appendDisplayMarkers(builder, plan, markerColor, onToggleExpand)
    }

    /**
     * 递归渲染第二道守卫：深度/节点超限时立即停止并回滚（返回 false），
     * 防止对未净化或异常树递归过深导致栈溢出。
     */
    private fun renderBoundedBody(builder: SpannableStringBuilder, body: Element): Boolean {
        val start = builder.length
        val context = RenderContext(builder)
        val budget = RenderBudget()
        renderNodes(body.childNodes(), context, 1, budget)
        if (budget.exceeded) {
            builder.delete(start, builder.length)
            return false
        }
        // pre 内容（含尾随空格/换行）是正文；只裁掉块之间补出的布局空白。
        trimTrailingWhitespace(builder, context.protectedUntil)
        return true
    }

    private class RenderBudget {
        var nodeCount: Int = 0
        var maxDepth: Int = 0
        var exceeded: Boolean = false
    }

    private fun consumeBudget(depth: Int, budget: RenderBudget): Boolean {
        if (budget.exceeded) return false
        budget.nodeCount++
        if (depth > budget.maxDepth) budget.maxDepth = depth
        if (budget.nodeCount > ReviewRichText.TREE_MAX_NODES ||
            depth > ReviewRichText.TREE_MAX_DEPTH
        ) {
            budget.exceeded = true
            return false
        }
        return true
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

    private fun renderNodes(
        nodes: List<Node>,
        context: RenderContext,
        depth: Int,
        budget: RenderBudget,
    ) {
        for (node in nodes) {
            if (budget.exceeded) return
            when (node) {
                is TextNode -> {
                    if (!consumeBudget(depth, budget)) return
                    appendText(context, node)
                }
                is Element -> {
                    if (!consumeBudget(depth, budget)) return
                    renderElement(node, context, depth, budget)
                }
                else -> Unit
            }
        }
    }

    private fun renderElement(
        element: Element,
        context: RenderContext,
        depth: Int,
        budget: RenderBudget,
    ) {
        if (budget.exceeded) return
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
                renderNodes(element.childNodes(), context, depth + 1, budget)
                context.verbatim = previous
            }

            "ul" -> {
                context.listDepth++
                context.listStack.addLast(ListContext(ordered = false))
                renderNodes(element.childNodes(), context, depth + 1, budget)
                context.listStack.removeLast()
                context.listDepth--
            }

            "ol" -> {
                context.listDepth++
                context.listStack.addLast(ListContext(ordered = true))
                renderNodes(element.childNodes(), context, depth + 1, budget)
                context.listStack.removeLast()
                context.listDepth--
            }

            "li" -> renderListItem(element, context, depth, budget)

            else -> renderNodes(element.childNodes(), context, depth + 1, budget)
        }
        if (budget.exceeded) return
        applySpans(element, context, start)
        if (isBlock) closeBlock(context, tag)
    }

    private fun renderListItem(
        element: Element,
        context: RenderContext,
        depth: Int,
        budget: RenderBudget,
    ) {
        val builder = context.builder
        val list = context.listStack.lastOrNull()
        if (list != null && list.ordered) {
            list.counter++
            builder.append("${list.counter}. ")
        } else {
            builder.append("• ")
        }
        renderNodes(element.childNodes(), context, depth + 1, budget)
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

    /** 展开/收起可点击文案 Span（不着色为链接蓝、不写下划线）。 */
    private class ReviewExpandSpan(
        private val labelColor: Int,
        private val onExpandClick: () -> Unit,
    ) : ClickableSpan() {

        override fun onClick(widget: View) {
            onExpandClick()
        }

        override fun updateDrawState(ds: TextPaint) {
            ds.color = labelColor
            ds.isUnderlineText = false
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
