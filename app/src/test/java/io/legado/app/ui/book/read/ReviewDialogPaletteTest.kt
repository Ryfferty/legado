package io.legado.app.ui.book.read

import android.graphics.Color
import com.google.android.material.color.utilities.ColorUtils.lstarFromArgb
import com.google.android.material.color.utilities.Contrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 段评弹窗配色（移植自上游 b89f29ac7 / #1482）。
 *
 * 前五个用例随上游移植；最后一个用例是 fork 的富文本接线断言：弹窗内文字与富文本
 * Span（回复前缀、展开/收起标记、链接）的颜色都取自 [ReviewDialogPalette]，
 * 而不再是写死的主题颜色资源。
 */
@Suppress("RestrictedApi")
class ReviewDialogPaletteTest {
    private val day = 0xFFF6F3EA.toInt()
    private val night = 0xFF172032.toInt()
    private val accent = 0xFF333399.toInt()

    @Test
    fun `day and night keep independent theme surfaces and readable controls`() {
        val light = ReviewDialogPalette.resolve(day, night, accent, eInk = false)
        val dark = ReviewDialogPalette.resolve(night, day, accent, eInk = false)
        assertEquals(day, light.background)
        assertEquals(night, light.toolbarBackground)
        assertEquals(accent, light.accent)
        assertEquals(night, dark.background)
        assertEquals(day, dark.toolbarBackground)
        assertNotEquals(accent, dark.accent)
        assertTrue(dark.dimAmount > light.dimAmount)
        checkContrast(light)
        checkContrast(dark)
    }

    @Test
    fun `a dark page overrides a light theme and retains readable page text`() {
        val text = 0xFFB2D7B6.toInt()
        val palette = ReviewDialogPalette.resolve(day, day, accent, false, night to text)
        assertEquals(night, palette.background)
        assertEquals(text, palette.contentText)
        assertNotEquals(day, palette.toolbarBackground)
        assertNotEquals(night, palette.toolbarBackground)
        assertEquals(0.32f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    @Test
    fun `a light page overrides a dark theme and supplies opaque colors`() {
        val palette = ReviewDialogPalette.resolve(night, night, accent, false,
            0x44C0EDC6 to 0x2018231A)
        assertEquals(0xFFC0EDC6.toInt(), palette.background)
        assertEquals(0xFF18231A.toInt(), palette.contentText)
        assertEquals(0.16f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    @Test
    fun `low contrast page and accent colors are corrected even around mid grey`() {
        for (background in listOf(Color.BLACK, 0xFF737373.toInt(), 0xFF777777.toInt(), Color.WHITE)) {
            val palette = ReviewDialogPalette.resolve(
                day, day, background, false, background to background
            )
            checkContrast(palette)
        }
    }

    @Test
    fun `e-ink takes priority over the theme and page without dimming`() {
        val palette = ReviewDialogPalette.resolve(night, night, accent, true, night to day)
        assertEquals(Color.WHITE, palette.background)
        assertEquals(Color.WHITE, palette.toolbarBackground)
        assertEquals(Color.BLACK, palette.contentText)
        assertEquals(Color.BLACK, palette.accent)
        assertEquals(0f, palette.dimAmount, 0f)
        checkContrast(palette)
    }

    /**
     * fork 的段评富文本（P6-04）：弹窗里所有文字颜色都来自调色板——
     * 回复前缀 ForegroundColorSpan 与展开/收起标记沿用变量名 secondaryColor，
     * 但取值改为 palette.secondaryText；链接颜色取 palette.accent；
     * 正文与昵称取 palette.contentText。弹窗内不再直接读取主题颜色资源。
     */
    @Test
    fun `dialog text and rich text span colors come from the palette`() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/read/ReviewDetailDialog.kt"
        ).readText().normalizeLines()

        assertTrue(source.contains("private lateinit var palette: ReviewDialogPalette"))
        assertTrue(source.contains("palette = ReviewDialogPalette.current(requireContext())"))
        assertFalse("弹窗文字不应再写死主题颜色资源", source.contains("getCompatColor("))

        val convertBlock = source
            .substringAfter("val replyIndent = mainAvatarSize")
            .substringBefore("override fun registerListener")
        assertTrue(convertBlock.contains("val secondaryColor = palette.secondaryText"))
        assertTrue(convertBlock.contains("binding.tvName.setTextColor(palette.contentText)"))
        assertTrue(convertBlock.contains("binding.tvContent.setTextColor(palette.contentText)"))
        assertTrue(
            convertBlock.contains(
                "binding.tvContent.setLinkTextColor(ColorStateList.valueOf(palette.accent))"
            )
        )

        // 富文本路径（回复前缀 Span、净化 HTML 渲染、显示标记）只换颜色来源，
        // contentFormat 判定与展开/收起状态接线保持原样。
        val richTextBlock = convertBlock
            .substringAfter("val richContent = item.contentFormat == ReviewRichText.FORMAT_HTML")
            .substringBefore("val hasText")
        assertTrue(
            richTextBlock.contains("val contentExpanded = expandedContentKeys.contains(contentExpandKey(item))")
        )
        assertTrue(richTextBlock.contains("ForegroundColorSpan(secondaryColor)"))
        assertEquals(1, Regex("ForegroundColorSpan\\(").findAll(richTextBlock).count())
        val buildContent = richTextBlock.substringAfter("ReviewRichTextSpan.buildContent(")
            .substringBefore(")")
        assertTrue(buildContent.contains("secondaryColor"))
        val buildReply = richTextBlock.substringAfter("ReviewRichTextSpan.buildReplyContent(")
            .substringBefore(")")
        assertTrue(buildReply.contains("replyToName"))
        assertTrue(buildReply.contains("secondaryColor"))
        assertTrue(buildReply.contains("contentExpanded"))
        assertTrue(buildReply.contains("onToggleContentExpand"))
    }

    private fun checkContrast(palette: ReviewDialogPalette) = with(palette) {
        fun checkPair(text: Int, surface: Int) {
            assertEquals(255, text ushr 24)
            assertTrue(Contrast.ratioOfTones(lstarFromArgb(text), lstarFromArgb(surface)) >= 4.5)
        }
        checkPair(contentText, background)
        checkPair(secondaryText, background)
        checkPair(accent, background)
        checkPair(toolbarText, toolbarBackground)
        checkPair(badgeText, badgeBackground)
    }

    private fun String.normalizeLines(): String = replace("\r\n", "\n")

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
