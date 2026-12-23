package io.legado.app.model.analyzeRule

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist

/**
 * 段评富文本净化（v3.1 项20）。
 *
 * 双端同一张白名单表：本对象与 `modules/web/src/utils/reviewRichText.js` 的
 * 允许标签/属性/URL 协议保持一致；仅当内容协议声明 `format="html"` 时调用。
 * 输入为未净化 HTML 源串，输出为规范化 HTML（幂等），是唯一存储/序列化形态；
 * Android 渲染（ReviewRichTextSpan）与 Web 二道净化只接收本函数的输出。
 *
 * 净化规则（主线冻结契约 §11.2）：
 * - 允许标签 15 个：a b strong i em u s br p blockquote pre code ul ol li；
 * - 允许属性仅 a[href]，全局属性为空（style/class/id/lang/title 一律去除）；
 * - a[href] 仅 http/https（大小写不敏感，按实体解码后的值判定），
 *   不安全或相对 href＝去属性保文本；
 * - script/style/iframe/object/embed 连子树整体删除（内容视作代码不保留）；
 * - 其余白名单外标签＝去标签保留子文本；on* 属性无条件去除。
 *
 * 评论长内容三预算（批九 P6-04 / 方案 §2A-4，双端同源常量表）：
 * - 输入硬限：原始输入 16384 UTF-8 字节，解析前在 UTF-8 序列边界安全截断；
 * - 显示预算：净化后内容树文本 4096 Unicode code point（初始软截断 1024、
 *   展开显示至 4096，均按 code point 计、不拆 UTF-16 代理对）；
 * - 树限：净化后内容树 4096 节点（元素＋文本节点）／深度 32（内容树首元素深度 1，
 *   子节点深度＋1；wrapper 根（Jsoup body）不计节点不计深度）。
 * 统计对象是净化后内容树（clean() 返回文档的 body，序列化前）；超限降级为
 * 同一棵计数树的纯文本（HTML 转义）并标记 truncated，不执行富文本渲染。
 */
internal object ReviewRichText {

    /** 内容协议 `format` 字段唯一合法值（区分大小写）。 */
    const val FORMAT_HTML = "html"

    /** 输入硬限：原始输入最大 UTF-8 字节数（解析前按字节计，序列边界截断）。 */
    const val INPUT_MAX_UTF8_BYTES = 16384

    /** 显示预算：净化后输出最大 Unicode code point 数。 */
    const val DISPLAY_MAX_CODE_POINTS = 4096

    /** 显示预算：初始软截断 code point 数。 */
    const val DISPLAY_SOFT_TRUNCATE_CODE_POINTS = 1024

    /** 树限：净化后内容树最大节点数（元素＋文本节点，wrapper 不计）。 */
    const val TREE_MAX_NODES = 4096

    /** 树限：净化后内容树最大深度（内容树首元素深度 1；wrapper 不计深度）。 */
    const val TREE_MAX_DEPTH = 32

    /** 展开/收起/截断标记文案（与 Web 端 reviewRichText.js 同名常量同值）。 */
    const val LABEL_EXPAND = "展开"
    const val LABEL_COLLAPSE = "收起"
    const val ELLIPSIS = "…"
    const val TRUNCATED_MARKER = "（已截断）"

    /** 允许标签（闭合集合，与 Web 端 reviewRichText.js 同表）。 */
    internal val ALLOWED_TAGS = listOf(
        "a", "b", "strong", "i", "em", "u", "s", "br", "p",
        "blockquote", "pre", "code", "ul", "ol", "li",
    )

    /** 连子树整体删除的标签（内容视作代码，不保留）。 */
    internal val REMOVED_WITH_SUBTREE = listOf("script", "style", "iframe", "object", "embed")

    private val safelist = Safelist.none()
        .addTags(*ALLOWED_TAGS.toTypedArray())
        .addAttributes("a", "href")
        .addProtocols("a", "href", "http", "https")

    private val subtreeSelector = REMOVED_WITH_SUBTREE.joinToString(",")

    /** 输入硬限截断结果（字段名与 Web 端 limitInputUtf8Bytes 返回对象一致）。 */
    data class InputLimitResult(
        val text: String,
        val truncated: Boolean,
        val utf8Bytes: Int,
    )

    /** 净化＋三预算结果（字段名与 Web 端 sanitizeReviewRichTextWithBudget 返回对象一致）。 */
    data class SanitizeResult(
        val html: String,
        val truncated: Boolean,
        val inputTruncated: Boolean,
        val degraded: Boolean,
        val textTruncated: Boolean,
        val nodeCount: Int,
        val depth: Int,
        val textCodePoints: Int,
    )

    /** 净化后内容树的节点/深度计数结果。 */
    data class TreeMeasurement(
        val nodeCount: Int,
        val depth: Int,
        val withinLimits: Boolean,
    )

    /** 在净化后内容树上按文本 code point 截断的结果。 */
    data class TextTruncateResult(
        val totalCodePoints: Int,
        val keptCodePoints: Int,
        val truncated: Boolean,
    )

    /** 纯文本显示预算结果。 */
    data class DisplayTextResult(
        val text: String,
        val totalCodePoints: Int,
        val truncated: Boolean,
        val expandable: Boolean,
        val hardTruncated: Boolean,
        val expanded: Boolean,
    )

    /** 富文本显示预算结果（html 为截断后的合法 HTML）。 */
    data class DisplayHtmlResult(
        val html: String,
        val totalCodePoints: Int,
        val truncated: Boolean,
        val expandable: Boolean,
        val hardTruncated: Boolean,
        val expanded: Boolean,
    )

    /** 渲染计划：净化＋显示预算合并结果（ReviewRichTextSpan 与 Web 端 planRender 同口径）。 */
    data class RenderPlan(
        val html: String,
        val totalCodePoints: Int,
        val truncated: Boolean,
        val inputTruncated: Boolean,
        val degraded: Boolean,
        val textTruncated: Boolean,
        val softTruncated: Boolean,
        val hardTruncated: Boolean,
        val expandable: Boolean,
        val expanded: Boolean,
        val nodeCount: Int,
        val depth: Int,
    )

    private class TreeFrame(val node: Node, val depth: Int)

    /**
     * 幂等净化：产出规范化 HTML（输入硬限、净化后树限与显示预算均已生效）。
     * 评论片段按 body 片段上下文解析（不是完整文档）——否则顶层 template/title 等
     * 会被文档解析器移入 head，只序列化 body 就会丢文本，违反「仅五类删子树、
     * 其余白名单外标签 unwrap 保文」的契约。
     * 解析（实体解码）→ 删除危险子树 → Cleaner 白名单清洗 →
     * 稳定 pre 首换行 → cleaned body 上有界计数（超限降级纯文本）→
     * 显示 code point 预算截断 → 关闭格式化输出（prettyPrint=false，保证幂等）。
     */
    fun sanitize(html: String): String = sanitizeWithBudget(html).html

    /**
     * 三预算净化：输入硬限（16384 UTF-8 字节，解析前截断）→ 净化后内容树
     * 节点/深度计数（wrapper body 不计；超限从同一棵计数树取纯文本并转义）→
     * 显示预算（文本 4096 code point，超限截断）。超限一律不崩溃。
     */
    fun sanitizeWithBudget(html: String): SanitizeResult {
        val input = limitInputUtf8Bytes(html)
        val document = Jsoup.parseBodyFragment(input.text)
        document.body().select(subtreeSelector).remove()
        val cleaned = clean(document)
        val body = cleaned.body()
        stabilizePreLeadingNewline(body)
        // 统计阶段冻结：cleaned Document 的 body（:60 序列化前），wrapper body 不计。
        val measurement = measureTree(body)
        val treeText = collectTreeText(body)
        val totalTextCodePoints = countCodePoints(treeText)
        if (!measurement.withinLimits) {
            // 降级来源＝计数的同一棵净化树，不是未净化原文、也不是另一棵中间结果。
            val plain = truncateCodePoints(treeText, DISPLAY_MAX_CODE_POINTS)
            val kept = countCodePoints(plain)
            val textTruncated = totalTextCodePoints > DISPLAY_MAX_CODE_POINTS
            return SanitizeResult(
                html = escapeHtmlText(plain),
                truncated = true,
                inputTruncated = input.truncated,
                degraded = true,
                textTruncated = textTruncated,
                nodeCount = measurement.nodeCount,
                depth = measurement.depth,
                textCodePoints = kept,
            )
        }
        val textTruncated = totalTextCodePoints > DISPLAY_MAX_CODE_POINTS
        if (textTruncated) {
            truncateTreeText(body, DISPLAY_MAX_CODE_POINTS)
        }
        val kept = if (textTruncated) DISPLAY_MAX_CODE_POINTS else totalTextCodePoints
        return SanitizeResult(
            html = body.html(),
            truncated = input.truncated || textTruncated,
            inputTruncated = input.truncated,
            degraded = false,
            textTruncated = textTruncated,
            nodeCount = measurement.nodeCount,
            depth = measurement.depth,
            textCodePoints = kept,
        )
    }

    /**
     * 输入硬限：原始输入 UTF-8 字节数超过 [maxBytes] 时在 UTF-8 序列边界安全截断
     * （不切断多字节序列，也不拆 UTF-16 代理对）。与 Web 端 limitInputUtf8Bytes 同算法。
     */
    fun limitInputUtf8Bytes(input: String, maxBytes: Int = INPUT_MAX_UTF8_BYTES): InputLimitResult {
        val bytes = input.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes || maxBytes <= 0) {
            if (maxBytes <= 0 && bytes.isNotEmpty()) {
                return InputLimitResult("", true, 0)
            }
            return InputLimitResult(input, false, bytes.size)
        }
        var cut = maxBytes
        while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) {
            cut--
        }
        val text = String(bytes, 0, cut, Charsets.UTF_8)
        return InputLimitResult(text, true, cut)
    }

    /** Unicode code point 计数：UTF-16 代理对按 1 个 code point 计，不拆分。 */
    fun countCodePoints(text: CharSequence): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val step = if (Character.isHighSurrogate(c) &&
                i + 1 < text.length &&
                Character.isLowSurrogate(text[i + 1])
            ) 2 else 1
            i += step
            count++
        }
        return count
    }

    /** 按 Unicode code point 前缀截断：绝不拆开 UTF-16 代理对。 */
    fun truncateCodePoints(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        var count = 0
        var i = 0
        while (i < text.length && count < maxCodePoints) {
            val c = text[i]
            val step = if (Character.isHighSurrogate(c) &&
                i + 1 < text.length &&
                Character.isLowSurrogate(text[i + 1])
            ) 2 else 1
            i += step
            count++
        }
        return if (i >= text.length) text else text.substring(0, i)
    }

    /**
     * 有界遍历净化后内容树计节点/深度：
     * - wrapper 根（Jsoup body）不计节点、不计深度；
     * - 节点＝元素节点＋文本节点；
     * - 内容树首元素深度 1，子节点（元素或文本）深度＋1；
     * - 一旦超过树限立即停止（有界遍历），返回已观测到的超额计数。
     */
    fun measureTree(root: Element): TreeMeasurement {
        var nodeCount = 0
        var maxDepth = 0
        val stack = ArrayDeque<TreeFrame>()
        val rootChildren = root.childNodes()
        for (i in rootChildren.indices.reversed()) {
            stack.addLast(TreeFrame(rootChildren[i], 1))
        }
        while (stack.isNotEmpty()) {
            val frame = stack.removeLast()
            val node = frame.node
            val depth = frame.depth
            if (node is TextNode) {
                nodeCount++
                if (depth > maxDepth) maxDepth = depth
            } else if (node is Element) {
                nodeCount++
                if (depth > maxDepth) maxDepth = depth
                val children = node.childNodes()
                for (i in children.indices.reversed()) {
                    stack.addLast(TreeFrame(children[i], depth + 1))
                }
            } else {
                continue
            }
            if (nodeCount > TREE_MAX_NODES || maxDepth > TREE_MAX_DEPTH) {
                return TreeMeasurement(nodeCount, maxDepth, false)
            }
        }
        return TreeMeasurement(nodeCount, maxDepth, true)
    }

    /** 迭代按文档顺序拼接内容树文本节点数据（wrapper 不计，不递归以防深树栈溢出）。 */
    fun collectTreeText(root: Element): String {
        val builder = StringBuilder()
        val stack = ArrayDeque<Node>()
        val children = root.childNodes()
        for (i in children.indices.reversed()) {
            stack.addLast(children[i])
        }
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is TextNode -> builder.append(node.wholeText)
                is Element -> {
                    val kids = node.childNodes()
                    for (i in kids.indices.reversed()) {
                        stack.addLast(kids[i])
                    }
                }
                else -> Unit
            }
        }
        return builder.toString()
    }

    /**
     * 在净化后内容树上按文本 code point 截断：保留前 [maxCodePoints] 个 code point
     * （仅在文本节点边界或 code point 边界切分，不拆代理对），删除其后的全部节点，
     * 保持剩余树为合法 HTML 树。mutate [root] 的内容树。
     */
    fun truncateTreeText(root: Element, maxCodePoints: Int): TextTruncateResult {
        val flat = flattenContentNodes(root)
        var total = 0
        for (node in flat) {
            if (node is TextNode) total += countCodePoints(node.wholeText)
        }
        if (total <= maxCodePoints) {
            return TextTruncateResult(total, total, false)
        }
        val cap = maxCodePoints.coerceAtLeast(0)
        var remaining = cap
        var keepIndex = -1
        var cutPrefix: String? = null
        var removeFrom = flat.size
        for (i in flat.indices) {
            val node = flat[i]
            if (node !is TextNode) continue
            val data = node.wholeText
            val len = countCodePoints(data)
            if (remaining <= 0) {
                removeFrom = i
                break
            }
            if (len <= remaining) {
                remaining -= len
                keepIndex = i
                if (remaining == 0) {
                    removeFrom = i + 1
                    break
                }
            } else {
                cutPrefix = truncateCodePoints(data, remaining)
                keepIndex = i
                removeFrom = i
                remaining = 0
                break
            }
        }
        if (cutPrefix != null) {
            val cutNode = flat[keepIndex] as TextNode
            if (cutPrefix.isEmpty()) {
                removeFrom = keepIndex
            } else {
                cutNode.text(cutPrefix)
                removeFrom = keepIndex + 1
            }
        }
        for (i in flat.size - 1 downTo removeFrom) {
            val node = flat[i]
            if (node.parent() != null) node.remove()
        }
        return TextTruncateResult(total, cap, true)
    }

    /** 把净化后纯文本转义为可安全作为 HTML 文本渲染的串（& < > 转义，Unicode 原样）。 */
    fun escapeHtmlText(text: String): String {
        val builder = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '&' -> builder.append("&amp;")
                '<' -> builder.append("&lt;")
                '>' -> builder.append("&gt;")
                else -> builder.append(ch)
            }
        }
        return builder.toString()
    }

    /**
     * 显示层预算（纯文本）：超软限 1024 code point 收起展示、可展开至 4096，
     * 超 4096 截断并标记 hardTruncated。不修改/不解析任何富文本树。
     */
    fun displayText(text: String, expanded: Boolean = false): DisplayTextResult {
        val total = countCodePoints(text)
        val limit = if (expanded) DISPLAY_MAX_CODE_POINTS else DISPLAY_SOFT_TRUNCATE_CODE_POINTS
        val truncated = total > limit
        val expandable = total > DISPLAY_SOFT_TRUNCATE_CODE_POINTS
        val hardTruncated = total > DISPLAY_MAX_CODE_POINTS
        val shown = if (truncated) truncateCodePoints(text, limit) else text
        return DisplayTextResult(
            text = shown,
            totalCodePoints = total,
            truncated = truncated,
            expandable = expandable,
            hardTruncated = hardTruncated,
            expanded = expanded,
        )
    }

    /**
     * 显示层预算（富文本）：在已净化内容上按文本 code point 软截断 1024 / 上限 4096；
     * 截断在 DOM 文本节点边界进行并保留合法标签结构，不重新净化原始串。
     */
    fun displayHtml(sanitizedHtml: String, expanded: Boolean = false): DisplayHtmlResult {
        val document = Jsoup.parseBodyFragment(sanitizedHtml)
        document.outputSettings().prettyPrint(false)
        val body = document.body()
        val total = countCodePoints(collectTreeText(body))
        val limit = if (expanded) DISPLAY_MAX_CODE_POINTS else DISPLAY_SOFT_TRUNCATE_CODE_POINTS
        val truncated = total > limit
        val expandable = total > DISPLAY_SOFT_TRUNCATE_CODE_POINTS
        val hardTruncated = total > DISPLAY_MAX_CODE_POINTS
        val html = if (truncated) {
            truncateTreeText(body, limit)
            body.html()
        } else {
            sanitizedHtml
        }
        return DisplayHtmlResult(
            html = html,
            totalCodePoints = total,
            truncated = truncated,
            expandable = expandable,
            hardTruncated = hardTruncated,
            expanded = expanded,
        )
    }

    /**
     * 渲染计划：净化＋三预算一次算出显示用有界 HTML 与标记位。
     * 展开/收起只改 [expanded]，渲染计划输入始终是已解析已净化有界内容（不重解析无界树）。
     */
    fun planRender(html: String, expanded: Boolean = false): RenderPlan {
        val sanitized = sanitizeWithBudget(html)
        val display = displayHtml(sanitized.html, expanded)
        return RenderPlan(
            html = display.html,
            totalCodePoints = display.totalCodePoints,
            truncated = sanitized.truncated || display.truncated,
            inputTruncated = sanitized.inputTruncated,
            degraded = sanitized.degraded,
            textTruncated = sanitized.textTruncated,
            softTruncated = display.truncated,
            hardTruncated = display.hardTruncated || sanitized.textTruncated,
            expandable = display.expandable,
            expanded = expanded,
            nodeCount = sanitized.nodeCount,
            depth = sanitized.depth,
        )
    }

    private fun flattenContentNodes(root: Element): List<Node> {
        val list = ArrayList<Node>()
        val stack = ArrayDeque<Node>()
        val children = root.childNodes()
        for (i in children.indices.reversed()) {
            stack.addLast(children[i])
        }
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            list.add(node)
            if (node is Element) {
                val kids = node.childNodes()
                for (i in kids.indices.reversed()) {
                    stack.addLast(kids[i])
                }
            }
        }
        return list
    }

    /**
     * 内容协议 `format` 字段判定：仅精确字符串 "html"（区分大小写，不 trim）。
     * 缺失/null/类型错误/任何非精确值＝按无声明处理。
     */
    fun isHtmlFormat(format: Any?): Boolean {
        return format is String && format == FORMAT_HTML
    }

    private fun clean(document: Document): Document {
        val cleaned = Cleaner(safelist).clean(document)
        cleaned.outputSettings().prettyPrint(false)
        return cleaned
    }

    /**
     * HTML 解析器会丢弃 `<pre>` 起始标签后紧跟的**一个**换行（HTML 标准的 pre 首换行规则）。
     * 若规范串把 pre 内容的首个换行直接放在起始标签后，下一次净化就会再吃一层，
     * 出现 `<pre>\n\nx</pre>` → `<pre>\nx</pre>` → `<pre>x</pre>` 的非幂等链。
     *
     * 这里在 pre 首个文本节点以换行开始时补一个保护换行：再解析时被解析器吃掉后，
     * 内容仍与本次一致，同时保留作者写入的空白（前导空行属于 pre 内容，不是布局空白）。
     * 只在首个子节点是文本节点时处理；`<pre><code>...` 之类不会被解析器吞换行。
     */
    private fun stabilizePreLeadingNewline(body: Element) {
        for (pre in body.select("pre")) {
            if (pre.childNodeSize() == 0) continue
            val first = pre.childNode(0)
            if (first is TextNode) {
                val text = first.wholeText
                if (text.startsWith("\n")) {
                    first.text("\n" + text)
                }
            }
        }
    }
}
