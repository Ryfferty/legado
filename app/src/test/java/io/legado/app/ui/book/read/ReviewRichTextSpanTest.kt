package io.legado.app.ui.book.read

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 批九 W3-P（P6-04）span 渲染测试：
 * - [ReviewRichTextSpan.planContent] 是纯 JVM 可测的渲染计划（不触碰 Android 类型），
 *   覆盖正常富文本、1024/4096 显示预算、树限降级与净化收窄夹具；
 * - 递归渲染（appendHtml 会再解析一次已净化串）的深度/节点守卫与显示标记接线
 *   以源码断言锁定（SpannableStringBuilder/ClickableSpan 需设备运行时）。
 */
class ReviewRichTextSpanTest {

    @Test
    fun planContentRendersBoundedSanitizedHtmlForNormalRichContent() {
        val plan = ReviewRichTextSpan.planContent("<b>加粗</b><i>斜体</i>", expanded = false)
        assertEquals("<b>加粗</b><i>斜体</i>", plan.html)
        assertFalse(plan.degraded)
        assertFalse(plan.truncated)
        assertFalse(plan.hardTruncated)
        assertFalse(plan.expandable)
        assertEquals(4, plan.totalCodePoints)
        assertEquals(4, plan.nodeCount)
        assertEquals(2, plan.depth)
    }

    @Test
    fun planContentSoftTruncatesAt1024AndExpandsTo4096() {
        val html = "<b>" + "a".repeat(5000) + "</b>"
        val collapsed = ReviewRichTextSpan.planContent(html, expanded = false)
        assertEquals("<b>" + "a".repeat(1024) + "</b>", collapsed.html)
        assertEquals(4096, collapsed.totalCodePoints)
        assertTrue(collapsed.softTruncated)
        assertTrue(collapsed.expandable)
        assertFalse(collapsed.expanded)
        assertTrue(collapsed.truncated)
        assertTrue(collapsed.hardTruncated)

        val expanded = ReviewRichTextSpan.planContent(html, expanded = true)
        assertEquals("<b>" + "a".repeat(4096) + "</b>", expanded.html)
        assertEquals(4096, expanded.totalCodePoints)
        assertFalse(expanded.softTruncated)
        assertTrue(expanded.expandable)
        assertTrue(expanded.expanded)
        assertTrue(expanded.truncated)
        assertTrue(expanded.hardTruncated)
    }

    @Test
    fun planContentDegradesDeepAndWideOverLimitToPlainText() {
        val depth33 = "<blockquote>".repeat(32) + "<br>" + "</blockquote>".repeat(32)
        val deep = ReviewRichTextSpan.planContent(depth33, expanded = false)
        assertTrue(deep.degraded)
        assertTrue(deep.truncated)
        assertEquals("", deep.html)
        assertFalse(deep.html.contains('<'))
        assertFalse(deep.expandable)
        assertEquals(33, deep.depth)
        assertEquals(33, deep.nodeCount)

        val wideOver = "<br>x".repeat(2049)
        val wideCollapsed = ReviewRichTextSpan.planContent(wideOver, expanded = false)
        assertTrue(wideCollapsed.degraded)
        assertTrue(wideCollapsed.truncated)
        assertEquals("x".repeat(1024), wideCollapsed.html)
        assertEquals(2049, wideCollapsed.totalCodePoints)
        assertTrue(wideCollapsed.expandable)
        assertTrue(wideCollapsed.softTruncated)
        assertFalse(wideCollapsed.html.contains('<'))

        val wideExpanded = ReviewRichTextSpan.planContent(wideOver, expanded = true)
        assertTrue(wideExpanded.degraded)
        assertEquals("x".repeat(2049), wideExpanded.html)
        assertFalse(wideExpanded.softTruncated)
        assertTrue(wideExpanded.expandable)
        assertFalse(wideExpanded.html.contains('<'))
    }

    @Test
    fun planContentShrinkFixtureRendersRichWithoutTruncation() {
        val shrink = "<section>".repeat(33) + "<b>x</b>" + "</section>".repeat(33)
        for (expanded in listOf(false, true)) {
            val plan = ReviewRichTextSpan.planContent(shrink, expanded = expanded)
            assertEquals("<b>x</b>", plan.html)
            assertFalse(plan.degraded)
            assertFalse(plan.truncated)
            assertFalse(plan.hardTruncated)
            assertFalse(plan.expandable)
            assertEquals(1, plan.totalCodePoints)
            assertEquals(2, plan.nodeCount)
            assertEquals(2, plan.depth)
        }
    }

    @Test
    fun planContentExpandCollapseRoundTripIsStableAndBounded() {
        val raw = "<b>" + "a".repeat(20000) + "</b>"
        val collapsed = ReviewRichTextSpan.planContent(raw, expanded = false)
        val expanded = ReviewRichTextSpan.planContent(raw, expanded = true)
        val collapsedAgain = ReviewRichTextSpan.planContent(raw, expanded = false)

        assertEquals(collapsed, collapsedAgain)
        assertEquals("<b>" + "a".repeat(1024) + "</b>", collapsed.html)
        assertEquals("<b>" + "a".repeat(4096) + "</b>", expanded.html)
        assertEquals(4096, collapsed.totalCodePoints)
        assertEquals(4096, expanded.totalCodePoints)
        assertTrue(collapsed.inputTruncated)
        assertTrue(expanded.inputTruncated)
        assertTrue(collapsed.hardTruncated)
        assertTrue(expanded.hardTruncated)

        // 展开/收起复用已净化有界内容（同一硬限产物），不重解析无界原始串
        val bounded = "<b>" + "a".repeat(4096) + "</b>"
        assertEquals(bounded, ReviewRichTextSpan.planContent(bounded, expanded = true).html)
        assertEquals(
            "<b>" + "a".repeat(1024) + "</b>",
            ReviewRichTextSpan.planContent(bounded, expanded = false).html,
        )
    }

    @Test
    fun spanSourceAppliesDepthNodeGuardAndDisplayMarkers() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/read/ReviewRichTextSpan.kt"
        ).readText().replace("\r\n", "\n")
        // planContent delegates to ReviewRichText.planRender; degraded bypasses rich spans
        assertTrue(source.contains("ReviewRichText.planRender(html, expanded)"))
        assertTrue(source.contains("if (plan.degraded)"))
        // second guard on recursive rendering (appendHtml re-parses sanitized HTML)
        assertTrue(source.contains("ReviewRichText.TREE_MAX_NODES"))
        assertTrue(source.contains("ReviewRichText.TREE_MAX_DEPTH"))
        assertTrue(source.contains("consumeBudget("))
        assertTrue(source.contains("budget.exceeded"))
        assertTrue(source.contains("renderNodes(body.childNodes(), context, 1, budget)"))
        assertTrue(source.contains("builder.delete(start, builder.length)"))
        // display markers and clickable expand/collapse span
        assertTrue(source.contains("ReviewRichText.ELLIPSIS"))
        assertTrue(source.contains("ReviewRichText.LABEL_EXPAND"))
        assertTrue(source.contains("ReviewRichText.LABEL_COLLAPSE"))
        assertTrue(source.contains("ReviewRichText.TRUNCATED_MARKER"))
        assertTrue(source.contains("ClickableSpan"))
        assertTrue(source.contains("ReviewExpandSpan"))
        assertTrue(source.contains("appendDisplayMarkers("))
        // renderer still has the existing escape hatch for pre/trailing whitespace
        assertTrue(source.contains("trimTrailingWhitespace(builder, context.protectedUntil)"))
    }

    @Test
    fun spanPlanContentCoversEntityAndUnicodeDisplayBoundary() {
        val emojiHtml = "<b>" + "a".repeat(1023) + "😀😀</b>"
        val collapsed = ReviewRichTextSpan.planContent(emojiHtml, expanded = false)
        assertEquals("<b>" + "a".repeat(1023) + "😀</b>", collapsed.html)
        assertEquals(1025, collapsed.totalCodePoints)
        assertTrue(collapsed.softTruncated)
        assertTrue(collapsed.expandable)
        assertFalse(collapsed.hardTruncated)
        assertTrue(collapsed.truncated)
        assertFalse(collapsed.html.last().isHighSurrogate())

        val expanded = ReviewRichTextSpan.planContent(emojiHtml, expanded = true)
        assertEquals(emojiHtml, expanded.html)
        assertFalse(expanded.truncated)
        assertFalse(expanded.softTruncated)
        assertTrue(expanded.expandable)

        // decoded entity counts as one code point; truncation keeps entity/tags intact
        val entityHtml = "<b>" + "a".repeat(1023) + "&amp;b</b>"
        val entityCollapsed = ReviewRichTextSpan.planContent(entityHtml, expanded = false)
        assertEquals("<b>" + "a".repeat(1023) + "&amp;</b>", entityCollapsed.html)
        assertEquals(1025, entityCollapsed.totalCodePoints)
        assertTrue(entityCollapsed.softTruncated)
        assertEquals(entityHtml, ReviewRichTextSpan.planContent(entityHtml, expanded = true).html)
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
