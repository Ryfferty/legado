package io.legado.app.help.pack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 图标显示前尺寸校验闭环（批一复核问题8）：
 * 像素上限判定为纯函数；渲染入口（管理列表）必须在解码位图前完成
 * 边界解码与尺寸校验, 超限/缺失/不可解码都以红牌拒绝, 不静默降级。
 */
class PackUiIconDimensionTest {

    @Test
    fun `dimensions within the limit pass and oversized ones are rejected`() {
        assertTrue(PackUiMounts.iconDimensionWithinLimit(1, 1))
        assertTrue(PackUiMounts.iconDimensionWithinLimit(64, 64))
        assertTrue(PackUiMounts.iconDimensionWithinLimit(PackUiMounts.MAX_ICON_DIMENSION_PX, 1))
        assertTrue(PackUiMounts.iconDimensionWithinLimit(1, PackUiMounts.MAX_ICON_DIMENSION_PX))
        assertTrue(
            PackUiMounts.iconDimensionWithinLimit(
                PackUiMounts.MAX_ICON_DIMENSION_PX,
                PackUiMounts.MAX_ICON_DIMENSION_PX,
            )
        )

        // 任一边超限都拒绝: 不静默缩放
        assertFalse(PackUiMounts.iconDimensionWithinLimit(PackUiMounts.MAX_ICON_DIMENSION_PX + 1, 1))
        assertFalse(PackUiMounts.iconDimensionWithinLimit(1, PackUiMounts.MAX_ICON_DIMENSION_PX + 1))
        // 解码失败(0/负值)同样拒绝
        assertFalse(PackUiMounts.iconDimensionWithinLimit(0, 64))
        assertFalse(PackUiMounts.iconDimensionWithinLimit(64, 0))
        assertFalse(PackUiMounts.iconDimensionWithinLimit(-1, 64))
    }

    @Test
    fun `resolveIcon validates bounds before decoding the bitmap`() {
        val source = File("src/main/java/io/legado/app/help/pack/PackUiMounts.kt")
            .readText()
        val resolveBlock = source.substringAfter("fun resolveIcon(info: PackInfo): PackUiIconOutcome {")
            .substringBefore("fun encodeMountRef(")
        // 顺序契约: 先边界解码(inJustDecodeBounds)校验尺寸, 再解码位图
        val boundsIndex = resolveBlock.indexOf("inJustDecodeBounds = true")
        val verdictIndex = resolveBlock.indexOf("iconDimensionWithinLimit(")
        val decodeIndex = resolveBlock.indexOf("BitmapFactory.decodeFile(file.absolutePath)")
        assertTrue("必须先边界解码", boundsIndex >= 0)
        assertTrue("尺寸判定必须先于位图解码", verdictIndex in (boundsIndex + 1) until decodeIndex)
        assertTrue(resolveBlock.contains("PackUiIconOutcome.Rejected("))
        assertTrue(resolveBlock.contains("[IMPORT_LIMIT_EXCEEDED]"))
    }

    @Test
    fun `manageList renders validated icons with visible rejections`() {
        val adapter = File("src/main/java/io/legado/app/ui/pack/PackManageAdapter.kt").readText()
        assertTrue(adapter.contains("PackManageRow"))
        val convertBlock = adapter.substringAfter("override fun convert(")
            .substringBefore("override fun registerListener(")
        assertTrue(convertBlock.contains("PackUiIconOutcome.Ready ->"))
        assertTrue(convertBlock.contains("ivPackIcon.setImageBitmap"))
        assertTrue(convertBlock.contains("PackUiIconOutcome.Rejected ->"))
        assertTrue(convertBlock.contains("R.string.pack_icon_invalid"))
        assertTrue(convertBlock.contains("PackUiIconOutcome.None ->"))

        // 图标解析在 IO 线程由行加载器完成并做刷新代次校验, 主线程只绑定
        val activity = File("src/main/java/io/legado/app/ui/pack/PackManageActivity.kt").readText()
        val observeBlock = activity.substringAfter("viewModel.packsLiveData.observe(this) { packs ->")
            .substringBefore("viewModel.importBusyLiveData.observe(")
        assertTrue(observeBlock.contains("rowsLoadJob?.cancel()"))
        assertTrue(observeBlock.contains("rowsLoader.load(packs)"))
        val loader = File("src/main/java/io/legado/app/ui/pack/PackManageRowsLoader.kt").readText()
        assertTrue(loader.contains("withContext(Dispatchers.IO)"))
        assertTrue(loader.contains("PackUiMounts::resolveIcon"))
        assertTrue(loader.contains("generation.get() == token"))
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
