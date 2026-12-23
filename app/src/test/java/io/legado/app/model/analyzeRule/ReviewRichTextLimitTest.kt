package io.legado.app.model.analyzeRule

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 批九 W3-P（P6-04）评论长内容三预算契约（方案 §2A-4）：
 * 输入硬限 16384 UTF-8 字节、净化后树限 4096 节点/深度 32、显示预算 4096/软截断 1024
 * code point；统计对象为 clean() 返回的 cleaned body（序列化前），wrapper body 不计；
 * 超限降级为同一棵计数树的纯文本（HTML 转义）并带 truncated 标记。
 */
class ReviewRichTextLimitTest {

    // ---------- 双端常量同值对表 ----------

    @Test
    fun budgetConstantsMatchFrozenContractAndWebSource() {
        assertEquals(16384, ReviewRichText.INPUT_MAX_UTF8_BYTES)
        assertEquals(4096, ReviewRichText.DISPLAY_MAX_CODE_POINTS)
        assertEquals(1024, ReviewRichText.DISPLAY_SOFT_TRUNCATE_CODE_POINTS)
        assertEquals(4096, ReviewRichText.TREE_MAX_NODES)
        assertEquals(32, ReviewRichText.TREE_MAX_DEPTH)
        assertEquals("展开", ReviewRichText.LABEL_EXPAND)
        assertEquals("收起", ReviewRichText.LABEL_COLLAPSE)
        assertEquals("…", ReviewRichText.ELLIPSIS)
        assertEquals("（已截断）", ReviewRichText.TRUNCATED_MARKER)

        val web = projectFile("modules/web/src/utils/reviewRichText.js").readText()
            .replace("\r\n", "\n")
        fun webNumber(name: String): Int {
            val prefix = "export const $name = "
            val line = web.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith(prefix) }
                ?: error("missing Web constant $name")
            return line.removePrefix(prefix).trim().toInt()
        }
        assertEquals(ReviewRichText.INPUT_MAX_UTF8_BYTES, webNumber("INPUT_MAX_UTF8_BYTES"))
        assertEquals(ReviewRichText.DISPLAY_MAX_CODE_POINTS, webNumber("DISPLAY_MAX_CODE_POINTS"))
        assertEquals(
            ReviewRichText.DISPLAY_SOFT_TRUNCATE_CODE_POINTS,
            webNumber("DISPLAY_SOFT_TRUNCATE_CODE_POINTS"),
        )
        assertEquals(ReviewRichText.TREE_MAX_NODES, webNumber("TREE_MAX_NODES"))
        assertEquals(ReviewRichText.TREE_MAX_DEPTH, webNumber("TREE_MAX_DEPTH"))
        assertTrue(web.contains("export const LABEL_EXPAND = '展开'"))
        assertTrue(web.contains("export const LABEL_COLLAPSE = '收起'"))
        assertTrue(web.contains("export const ELLIPSIS = '…'"))
        assertTrue(web.contains("export const TRUNCATED_MARKER = '（已截断）'"))
    }

    // ---------- 输入硬限（16384 UTF-8 字节） ----------

    @Test
    fun inputLimitAllowsExactly16384BytesAndTruncatesBeyond() {
        val exact = "a".repeat(16384)
        val exactResult = ReviewRichText.limitInputUtf8Bytes(exact)
        assertFalse(exactResult.truncated)
        assertEquals(exact, exactResult.text)
        assertEquals(16384, exactResult.utf8Bytes)

        val over = "a".repeat(16385)
        val overResult = ReviewRichText.limitInputUtf8Bytes(over)
        assertTrue(overResult.truncated)
        assertEquals("a".repeat(16384), overResult.text)
        assertEquals(16384, overResult.utf8Bytes)

        val result = ReviewRichText.sanitizeWithBudget(over)
        assertTrue(result.inputTruncated)
        assertTrue(result.textTruncated)
        assertTrue(result.truncated)
        assertFalse(result.degraded)
        assertEquals(4096, result.textCodePoints)
        assertEquals("a".repeat(4096), result.html)
        assertEquals(1, result.nodeCount)
        assertEquals(1, result.depth)
    }

    @Test
    fun inputLimitTruncatesOnUtf8SequenceBoundary() {
        // 3-byte CJK on the boundary
        assertEquals(
            ReviewRichText.InputLimitResult("a".repeat(16381) + "中", false, 16384),
            ReviewRichText.limitInputUtf8Bytes("a".repeat(16381) + "中"),
        )
        assertEquals(
            ReviewRichText.InputLimitResult("a".repeat(16382), true, 16382),
            ReviewRichText.limitInputUtf8Bytes("a".repeat(16382) + "中"),
        )
        // 2-byte char on the boundary
        assertEquals(
            ReviewRichText.InputLimitResult("a".repeat(16383), true, 16383),
            ReviewRichText.limitInputUtf8Bytes("a".repeat(16383) + "é"),
        )
        // 4-byte supplementary-plane emoji on the boundary (never splits surrogate pair)
        assertEquals(
            ReviewRichText.InputLimitResult("a".repeat(16380) + "😀", false, 16384),
            ReviewRichText.limitInputUtf8Bytes("a".repeat(16380) + "😀"),
        )
        for (prefixLen in listOf(16381, 16382)) {
            val result = ReviewRichText.limitInputUtf8Bytes("a".repeat(prefixLen) + "😀")
            assertTrue("prefixLen=$prefixLen", result.truncated)
            assertEquals("a".repeat(prefixLen), result.text)
            assertEquals(prefixLen, result.utf8Bytes)
            assertFalse(result.text.contains('\uFFFD'))
            val last = result.text.last()
            assertFalse(last.isHighSurrogate())
        }
        // sanitize pipeline applies the input gate before Jsoup parse
        val result = ReviewRichText.sanitizeWithBudget("a".repeat(16382) + "中b")
        assertTrue(result.inputTruncated)
        assertEquals("a".repeat(4096), result.html)
    }

    // ---------- 显示预算（code point，不拆代理对） ----------

    @Test
    fun displayCodePointBudgetCountsSurrogatePairsWithoutSplitting() {
        assertEquals(1, ReviewRichText.countCodePoints("😀"))
        assertEquals(3, ReviewRichText.countCodePoints("a😀中"))
        assertEquals("a😀", ReviewRichText.truncateCodePoints("a😀中", 2))

        val softExact = ReviewRichText.displayText("😀".repeat(1024), expanded = false)
        assertFalse(softExact.truncated)
        assertFalse(softExact.expandable)
        assertEquals(1024, softExact.totalCodePoints)
        assertEquals("😀".repeat(1024), softExact.text)

        val softOver = ReviewRichText.displayText("😀".repeat(1025), expanded = false)
        assertTrue(softOver.truncated)
        assertTrue(softOver.expandable)
        assertFalse(softOver.hardTruncated)
        assertEquals(1024, ReviewRichText.countCodePoints(softOver.text))
        assertEquals("😀".repeat(1024), softOver.text)

        val softOverExpanded = ReviewRichText.displayText("😀".repeat(1025), expanded = true)
        assertFalse(softOverExpanded.truncated)
        assertTrue(softOverExpanded.expandable)
        assertEquals("😀".repeat(1025), softOverExpanded.text)

        // mixed pair straddling the soft boundary keeps the complete pair
        val mixed = ReviewRichText.displayText("a".repeat(1023) + "😀😀", expanded = false)
        assertEquals("a".repeat(1023) + "😀", mixed.text)
        assertEquals(1024, ReviewRichText.countCodePoints(mixed.text))

        // hard boundary 4096/4097 with supplementary-plane emoji
        val hardExact = ReviewRichText.displayText("a".repeat(4095) + "😀", expanded = true)
        assertFalse(hardExact.truncated)
        assertFalse(hardExact.hardTruncated)
        assertEquals(4096, hardExact.totalCodePoints)

        val hardOver = ReviewRichText.displayText("a".repeat(4095) + "😀😀", expanded = true)
        assertTrue(hardOver.truncated)
        assertTrue(hardOver.hardTruncated)
        assertEquals("a".repeat(4095) + "😀", hardOver.text)
        assertEquals(4096, ReviewRichText.countCodePoints(hardOver.text))

        // 4096 emoji = 16384 UTF-8 bytes fits input hard limit; 4097 does not
        assertFalse(ReviewRichText.limitInputUtf8Bytes("😀".repeat(4096)).truncated)
        val emojiOver = ReviewRichText.limitInputUtf8Bytes("😀".repeat(4097))
        assertTrue(emojiOver.truncated)
        assertEquals("😀".repeat(4096), emojiOver.text)
        assertEquals(16384, emojiOver.utf8Bytes)
    }

    @Test
    fun sanitizeCapsDisplayTextAt4096CodePointsWithEntityAndUnicodeBoundaries() {
        val capped = ReviewRichText.sanitizeWithBudget("a".repeat(5000))
        assertEquals("a".repeat(4096), capped.html)
        assertTrue(capped.textTruncated)
        assertTrue(capped.truncated)
        assertFalse(capped.degraded)
        assertEquals(4096, capped.textCodePoints)
        assertEquals(1, capped.nodeCount)
        assertEquals(1, capped.depth)

        // decoded entity counts as ONE code point; boundary does not split entity
        val entityExact = ReviewRichText.sanitizeWithBudget("a".repeat(4095) + "&amp;")
        assertFalse(entityExact.textTruncated)
        assertEquals(4096, entityExact.textCodePoints)
        assertEquals("a".repeat(4095) + "&amp;", entityExact.html)

        val entityOver = ReviewRichText.sanitizeWithBudget("a".repeat(4095) + "&amp;b")
        assertTrue(entityOver.textTruncated)
        assertEquals(4096, entityOver.textCodePoints)
        assertEquals("a".repeat(4095) + "&amp;", entityOver.html)

        val emojiOver = ReviewRichText.sanitizeWithBudget("a".repeat(4095) + "😀😀")
        assertTrue(emojiOver.textTruncated)
        assertEquals("a".repeat(4095) + "😀", emojiOver.html)
        assertEquals(4096, ReviewRichText.countCodePoints(emojiOver.html))
        assertFalse(emojiOver.html.last().isHighSurrogate())
    }

    // ---------- 树限（净化后内容树：4096 节点／深度 32） ----------

    @Test
    fun treeDepthBoundary32LegalAnd33Degrades() {
        // whitelist-tag-only fixture: 31 blockquotes + br = depth 32 (legal)
        val depth32 = "<blockquote>".repeat(31) + "<br>" + "</blockquote>".repeat(31)
        val legal = ReviewRichText.sanitizeWithBudget(depth32)
        assertFalse(legal.degraded)
        assertFalse(legal.truncated)
        assertFalse(legal.inputTruncated)
        assertFalse(legal.textTruncated)
        assertEquals(32, legal.depth)
        assertEquals(32, legal.nodeCount)
        assertEquals(depth32, legal.html)

        // 32 blockquotes + br = depth 33 (over limit -> degrade to plain text)
        val depth33 = "<blockquote>".repeat(32) + "<br>" + "</blockquote>".repeat(32)
        val over = ReviewRichText.sanitizeWithBudget(depth33)
        assertTrue(over.degraded)
        assertTrue(over.truncated)
        assertEquals(33, over.depth)
        assertEquals(33, over.nodeCount)
        assertEquals("", over.html)
        assertFalse(over.html.contains('<'))

        // text node is one level below its parent element: 31 nested b + text = depth 32
        val textDepth32 = "<b>".repeat(31) + "core" + "</b>".repeat(31)
        val textLegal = ReviewRichText.sanitizeWithBudget(textDepth32)
        assertFalse(textLegal.degraded)
        assertFalse(textLegal.truncated)
        assertEquals(32, textLegal.depth)
        assertEquals(32, textLegal.nodeCount)
        assertEquals(textDepth32, textLegal.html)

        // 32 nested b + text = depth 33 -> degrade to cleaned-tree plain text
        val textDepth33 = "<b>".repeat(32) + "core" + "</b>".repeat(32)
        val textOver = ReviewRichText.sanitizeWithBudget(textDepth33)
        assertTrue(textOver.degraded)
        assertTrue(textOver.truncated)
        assertEquals(33, textOver.depth)
        assertEquals("core", textOver.html)
        assertFalse(textOver.html.contains('<'))
    }

    @Test
    fun treeNodeBoundary4096LegalAndOverLimitDegrades() {
        // wide shallow whitelist fixture: 2048 * (<br> + text) = 4096 nodes, depth 1
        val nodes4096 = "<br>x".repeat(2048)
        val legal = ReviewRichText.sanitizeWithBudget(nodes4096)
        assertFalse(legal.degraded)
        assertFalse(legal.truncated)
        assertEquals(4096, legal.nodeCount)
        assertEquals(1, legal.depth)
        assertEquals(2048, legal.textCodePoints)
        assertEquals(nodes4096, legal.html)

        // 2049 * (<br> + text) = 4098 nodes > 4096 -> bounded traversal stops at 4097
        val nodes4098 = "<br>x".repeat(2049)
        val over = ReviewRichText.sanitizeWithBudget(nodes4098)
        assertTrue(over.degraded)
        assertTrue(over.truncated)
        assertEquals(4097, over.nodeCount)
        assertEquals(1, over.depth)
        assertEquals("x".repeat(2049), over.html)
        assertEquals(2049, over.textCodePoints)
        assertFalse(over.html.contains("<br"))
    }

    @Test
    fun shrinkFixtureUnwrappedBySanitizerStaysRichWithoutTruncation() {
        // 33 layers of non-whitelisted section (not one of the five subtree-removed tags)
        // wrapping allowed content: raw tree depth > 32, cleaned tree is <b>x</b> (depth 2).
        val shrink = "<section>".repeat(33) + "<b>x</b>" + "</section>".repeat(33)
        assertTrue(shrink.toByteArray(Charsets.UTF_8).size < ReviewRichText.INPUT_MAX_UTF8_BYTES)

        val result = ReviewRichText.sanitizeWithBudget(shrink)
        assertEquals("<b>x</b>", result.html)
        assertFalse(result.degraded)
        assertFalse(result.truncated)
        assertFalse(result.inputTruncated)
        assertFalse(result.textTruncated)
        assertEquals(2, result.depth)
        assertEquals(2, result.nodeCount)
        assertEquals(1, result.textCodePoints)

        for (expanded in listOf(false, true)) {
            val plan = ReviewRichText.planRender(shrink, expanded)
            assertEquals("<b>x</b>", plan.html)
            assertFalse(plan.degraded)
            assertFalse(plan.truncated)
            assertFalse(plan.hardTruncated)
            assertFalse(plan.expandable)
            assertEquals(1, plan.totalCodePoints)
            assertEquals(2, plan.depth)
            assertEquals(2, plan.nodeCount)
        }
    }

    @Test
    fun degradedOutputIsEscapedPlainTextWithoutDangerousMarkup() {
        val deepDangerous = "<b>".repeat(33) +
            "&lt;script&gt;alert(1)&lt;/script&gt;" +
            "<a href=\"javascript:alert(2)\" onclick=\"e()\">x</a>" +
            "</b>".repeat(33)
        val result = ReviewRichText.sanitizeWithBudget(deepDangerous)
        assertTrue(result.degraded)
        assertTrue(result.truncated)
        assertEquals("&lt;script&gt;alert(1)&lt;/script&gt;x", result.html)
        assertFalse(result.html.contains('<'))
        assertFalse(result.html.contains("onclick"))
        assertFalse(result.html.contains("javascript:"))

        // degraded output re-parsed is a single inert text node, no rich elements
        val again = ReviewRichText.sanitizeWithBudget(result.html)
        assertFalse(again.degraded)
        assertFalse(again.truncated)
        assertEquals(result.html, again.html)
        assertEquals(1, again.nodeCount)
        assertEquals(1, again.depth)
        val parsed = Jsoup.parseBodyFragment(result.html).body()
        assertEquals(0, parsed.children().size)
        assertEquals("<script>alert(1)</script>x", parsed.text())

        // wide shallow over limit: dangerous tags already dropped by whitelist
        val wideDangerous = "<br>x".repeat(2049) +
            "<script>alert(9)</script><img src=x onerror=alert(8)>"
        val wideResult = ReviewRichText.sanitizeWithBudget(wideDangerous)
        assertTrue(wideResult.degraded)
        assertTrue(wideResult.truncated)
        assertEquals("x".repeat(2049), wideResult.html)
        assertFalse(wideResult.html.contains("alert"))
        assertFalse(wideResult.html.contains("script"))
        assertFalse(wideResult.html.contains('<'))
    }

    @Test
    fun deepInputDoesNotStackOverflowAndDegradesSafely() {
        val deepB = "<b>".repeat(1500) + "safe" + "</b>".repeat(1500)
        assertTrue(deepB.toByteArray(Charsets.UTF_8).size < ReviewRichText.INPUT_MAX_UTF8_BYTES)
        val deepResult = ReviewRichText.sanitizeWithBudget(deepB)
        assertTrue(deepResult.degraded)
        assertTrue(deepResult.truncated)
        assertTrue(deepResult.depth > ReviewRichText.TREE_MAX_DEPTH)
        assertEquals("safe", deepResult.html)

        // deep non-whitelisted wrappers unwrap to a tiny legal tree without crashing
        val deepSections = "<section>".repeat(700) + "ok" + "</section>".repeat(700)
        assertTrue(
            deepSections.toByteArray(Charsets.UTF_8).size < ReviewRichText.INPUT_MAX_UTF8_BYTES
        )
        val unwrapped = ReviewRichText.sanitizeWithBudget(deepSections)
        assertFalse(unwrapped.degraded)
        assertFalse(unwrapped.truncated)
        assertEquals("ok", unwrapped.html)
        assertEquals(1, unwrapped.nodeCount)
        assertEquals(1, unwrapped.depth)
    }

    // ---------- 超长纯文本／展开收起往返 ----------

    @Test
    fun plainTextDisplayBudgetAndExpandCollapseRoundTrip() {
        val long = "a".repeat(5000)
        val collapsed = ReviewRichText.displayText(long, expanded = false)
        assertEquals("a".repeat(1024), collapsed.text)
        assertTrue(collapsed.truncated)
        assertTrue(collapsed.expandable)
        assertTrue(collapsed.hardTruncated)

        val expanded = ReviewRichText.displayText(long, expanded = true)
        assertEquals("a".repeat(4096), expanded.text)
        assertTrue(expanded.truncated)
        assertTrue(expanded.expandable)
        assertTrue(expanded.hardTruncated)

        // collapse round trip returns the exact same bounded view
        assertEquals(collapsed, ReviewRichText.displayText(long, expanded = false))

        // 1024 exact not truncated; 1025 soft-truncated but not hard
        val exactSoft = ReviewRichText.displayText("a".repeat(1024), expanded = false)
        assertFalse(exactSoft.truncated)
        assertFalse(exactSoft.expandable)
        assertEquals("a".repeat(1024), exactSoft.text)
        val overSoft = ReviewRichText.displayText("a".repeat(1025), expanded = false)
        assertTrue(overSoft.truncated)
        assertTrue(overSoft.expandable)
        assertFalse(overSoft.hardTruncated)
        assertEquals("a".repeat(1024), overSoft.text)
        assertEquals("a".repeat(1025), ReviewRichText.displayText("a".repeat(1025), expanded = true).text)

        // long pure text degraded from tree overflow also passes display code point cap
        val deepLongText = "<b>".repeat(33) + "x".repeat(5000) + "</b>".repeat(33)
        assertTrue(
            deepLongText.toByteArray(Charsets.UTF_8).size < ReviewRichText.INPUT_MAX_UTF8_BYTES
        )
        val degraded = ReviewRichText.sanitizeWithBudget(deepLongText)
        assertTrue(degraded.degraded)
        assertTrue(degraded.textTruncated)
        assertEquals("x".repeat(4096), degraded.html)
        assertEquals(4096, degraded.textCodePoints)
    }

    @Test
    fun richExpandCollapseRoundTripNeverReparsesUnboundedTree() {
        val raw = "<b>" + "a".repeat(20000) + "</b>"
        val collapsed = ReviewRichText.planRender(raw, expanded = false)
        val expanded = ReviewRichText.planRender(raw, expanded = true)
        val collapsedAgain = ReviewRichText.planRender(raw, expanded = false)

        assertEquals(collapsed, collapsedAgain)
        for (plan in listOf(collapsed, expanded)) {
            assertTrue(plan.inputTruncated)
            assertTrue(plan.textTruncated)
            assertTrue(plan.truncated)
            assertTrue(plan.hardTruncated)
            assertTrue(plan.expandable)
            assertEquals(4096, plan.totalCodePoints)
            assertFalse(plan.degraded)
        }
        assertEquals("<b>" + "a".repeat(1024) + "</b>", collapsed.html)
        assertEquals("<b>" + "a".repeat(4096) + "</b>", expanded.html)

        // expand/collapse reuse the already sanitized bounded output; displayHtml never re-sanitizes
        val sanitized = ReviewRichText.sanitizeWithBudget(raw)
        assertEquals(collapsed.html, ReviewRichText.displayHtml(sanitized.html, expanded = false).html)
        assertEquals(expanded.html, ReviewRichText.displayHtml(sanitized.html, expanded = true).html)
        assertEquals(4096, ReviewRichText.displayHtml(sanitized.html, expanded = false).totalCodePoints)
    }

    private fun projectFile(path: String): File {
        return listOf(File(path), File("../$path"), File("../../$path"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $path")
    }
}
