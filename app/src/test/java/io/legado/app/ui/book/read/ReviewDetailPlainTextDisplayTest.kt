package io.legado.app.ui.book.read

import io.legado.app.model.analyzeRule.ReviewRichText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 批九 W3-P（P6-04）纯文本调用方测试：
 * ReviewDetailDialog 的纯文本路径（不经 ReviewRichTextSpan）在调用方接线软截断/展开，
 * 短内容保持旧纯文本直赋（String、无 Span、无 movement），长内容走显示预算并带展开/收起。
 */
class ReviewDetailPlainTextDisplayTest {

    @Test
    fun plainTextDisplayMatchesBudgetForShortAndBoundaryContent() {
        val legacy = "普通 <b>字面</b> &lt;y&gt;"
        val short = ReviewRichText.displayText(legacy, expanded = false)
        assertEquals(legacy, short.text)
        assertFalse(short.truncated)
        assertFalse(short.expandable)
        assertFalse(short.hardTruncated)

        val exactSoft = ReviewRichText.displayText("a".repeat(1024), expanded = false)
        assertFalse(exactSoft.truncated)
        assertFalse(exactSoft.expandable)
        assertEquals(1024, exactSoft.totalCodePoints)

        val overSoft = ReviewRichText.displayText("a".repeat(1025), expanded = false)
        assertTrue(overSoft.truncated)
        assertTrue(overSoft.expandable)
        assertFalse(overSoft.hardTruncated)
        assertEquals("a".repeat(1024), overSoft.text)
        assertEquals("a".repeat(1025), ReviewRichText.displayText("a".repeat(1025), true).text)

        val long = ReviewRichText.displayText("x".repeat(5000), expanded = false)
        assertEquals("x".repeat(1024), long.text)
        assertTrue(long.truncated)
        assertTrue(long.expandable)
        assertTrue(long.hardTruncated)
        val expanded = ReviewRichText.displayText("x".repeat(5000), expanded = true)
        assertEquals("x".repeat(4096), expanded.text)
        assertTrue(expanded.hardTruncated)
        assertEquals(long, ReviewRichText.displayText("x".repeat(5000), expanded = false))
    }

    @Test
    fun plainTextDirectAssignmentKeepsLegacyStringWhenWithinSoftLimit() {
        val source = dialogSource()
        val mainBlock = source
            .substringAfter("val rawContent = item.content.orEmpty()")
            .substringBefore("if (richContent || plainContentInteractive)")

        assertTrue(mainBlock.contains("val display = ReviewRichText.displayText(rawContent, contentExpanded)"))
        assertTrue(mainBlock.contains("plainContentInteractive = display.expandable"))
        val guardIndex = mainBlock.indexOf("if (!display.truncated && !display.expandable) {")
        assertTrue(guardIndex >= 0)
        val legacyBranch = mainBlock.substring(guardIndex).substringBefore("} else {")
        // 旧纯文本短内容保持 String 直赋（不 Spanned、无 movement），兼容既有设备断言
        assertTrue(legacyBranch.contains("rawContent"))

        val replyBlock = source
            .substringAfter("val content = item.content.orEmpty().trim()")
            .substringBefore("val hasText")
        assertTrue(replyBlock.contains("ReviewRichText.displayText(content, contentExpanded)"))
        assertTrue(replyBlock.contains("if (!display.truncated && !display.expandable)"))
        assertTrue(replyBlock.contains("ReviewRichTextSpan.appendDisplayMarkers("))
    }

    @Test
    fun plainTextCallerWiresExpandCollapseStateAndClickableMarkers() {
        val source = dialogSource()
        assertTrue(source.contains("private val expandedContentKeys = HashSet<String>()"))
        assertTrue(source.contains("private fun contentExpandKey(item: ReviewUiItem): String"))
        assertTrue(source.contains("private fun toggleContentExpand(item: ReviewUiItem)"))
        assertTrue(source.contains("adapter.updateItem(index, PAYLOAD_CONTENT_EXPAND)"))
        assertTrue(source.contains("const val PAYLOAD_CONTENT_EXPAND = \"review_content_expand\""))

        val loadBlock = source
            .substringAfter("private fun loadDetailPage(")
            .substringBefore("private fun buildDetailItemKey(")
        assertTrue(loadBlock.contains("expandedContentKeys.clear()"))

        val convertBlock = source
            .substringAfter("val richContent = item.contentFormat == ReviewRichText.FORMAT_HTML")
            .substringBefore("val hasText")
        assertTrue(convertBlock.contains("val contentExpanded = expandedContentKeys.contains(contentExpandKey(item))"))
        assertTrue(convertBlock.contains("val onToggleContentExpand: () -> Unit = { toggleContentExpand(item) }"))
        assertTrue(convertBlock.contains("contentExpanded,"))
        assertTrue(convertBlock.contains("onToggleContentExpand"))
        assertTrue(convertBlock.contains("ReviewRichTextSpan.buildContent("))
        assertTrue(convertBlock.contains("ReviewRichTextSpan.buildReplyContent("))
        assertTrue(convertBlock.contains("plainContentInteractive = display.expandable"))
        assertTrue(
            convertBlock.contains(
                "if (richContent || plainContentInteractive) {\n" +
                    "                binding.tvContent.movementMethod = LinkMovementMethod.getInstance()"
            )
        )
        // 3 处调用显示标记：纯文本回复空/无目标、纯文本回复带前缀、主评纯文本
        val markerCalls = Regex("ReviewRichTextSpan\\.appendDisplayMarkers\\(")
            .findAll(convertBlock)
            .count()
        assertEquals(3, markerCalls)
    }

    @Test
    fun plainTextMarkersUseSharedLabelsAndNeverSplitSurrogatePairs() {
        assertEquals("展开", ReviewRichText.LABEL_EXPAND)
        assertEquals("收起", ReviewRichText.LABEL_COLLAPSE)
        assertEquals("…", ReviewRichText.ELLIPSIS)
        assertEquals("（已截断）", ReviewRichText.TRUNCATED_MARKER)

        val spanSource = projectFile(
            "src/main/java/io/legado/app/ui/book/read/ReviewRichTextSpan.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(spanSource.contains("builder.append(ReviewRichText.ELLIPSIS)"))
        assertTrue(spanSource.contains("ReviewRichText.LABEL_EXPAND"))
        assertTrue(spanSource.contains("ReviewRichText.LABEL_COLLAPSE"))
        assertTrue(spanSource.contains("ReviewRichText.TRUNCATED_MARKER"))

        // supplementary-plane boundary never leaves a lone high surrogate
        val collapsed = ReviewRichText.displayText("a".repeat(1023) + "😀😀", expanded = false)
        assertEquals("a".repeat(1023) + "😀", collapsed.text)
        assertEquals(1024, ReviewRichText.countCodePoints(collapsed.text))
        assertFalse(collapsed.text.last().isHighSurrogate())
        val expanded = ReviewRichText.displayText("a".repeat(4095) + "😀😀", expanded = true)
        assertEquals("a".repeat(4095) + "😀", expanded.text)
        assertTrue(expanded.hardTruncated)
        assertFalse(expanded.text.last().isHighSurrogate())
    }

    @Test
    fun replyPlainContentAlsoUsesDisplayBudgetInCaller() {
        val source = dialogSource()
        val replyBlock = source
            .substringAfter("val content = item.content.orEmpty().trim()")
            .substringBefore("val hasText")
        assertTrue(replyBlock.contains("val replyToName = item.replyToName.orEmpty().trim()"))
        assertTrue(replyBlock.contains("val prefix = \"回复 \$replyToName：\""))
        val elseBlock = replyBlock.substringAfter("else -> SpannableStringBuilder().apply {")
        val prefixIndex = elseBlock.indexOf("val prefix = \"回复 \$replyToName：\"")
        val displayIndex = elseBlock.indexOf(
            "val display = ReviewRichText.displayText(content, contentExpanded)"
        )
        assertTrue(prefixIndex >= 0)
        assertTrue(displayIndex > prefixIndex)
        assertTrue(elseBlock.contains("append(display.text)"))
        assertTrue(elseBlock.contains("ReviewRichTextSpan.appendDisplayMarkers("))
        // 回复前缀颜色 Span 保留，截断只作用在正文
        assertTrue(elseBlock.contains("ForegroundColorSpan(secondaryColor)"))
        assertTrue(elseBlock.contains("Spanned.SPAN_EXCLUSIVE_EXCLUSIVE"))
    }

    private fun dialogSource(): String = projectFile(
        "src/main/java/io/legado/app/ui/book/read/ReviewDetailDialog.kt"
    ).readText().replace("\r\n", "\n")

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
