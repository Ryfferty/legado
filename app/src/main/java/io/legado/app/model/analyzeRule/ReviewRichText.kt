package io.legado.app.model.analyzeRule

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
 */
internal object ReviewRichText {

    /** 内容协议 `format` 字段唯一合法值（区分大小写）。 */
    const val FORMAT_HTML = "html"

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

    /**
     * 幂等净化：产出规范化 HTML。
     * 评论片段按 body 片段上下文解析（不是完整文档）——否则顶层 template/title 等
     * 会被文档解析器移入 head，只序列化 body 就会丢文本，违反「仅五类删子树、
     * 其余白名单外标签 unwrap 保文」的契约。
     * 解析（实体解码）→ 删除危险子树 → Cleaner 白名单清洗 →
     * 稳定 pre 首换行 → 关闭格式化输出（prettyPrint=false，保证幂等）。
     */
    fun sanitize(html: String): String {
        val document = Jsoup.parseBodyFragment(html)
        document.body().select(subtreeSelector).remove()
        val cleaned = clean(document)
        stabilizePreLeadingNewline(cleaned.body())
        return cleaned.body().html()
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
