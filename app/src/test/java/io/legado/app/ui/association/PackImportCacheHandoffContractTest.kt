package io.legado.app.ui.association

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 12③ 深链下载缓存副本的页面生命周期接线契约:
 *
 * * 下载返回的第一刻登记所有权, 不能只依赖取消后不会再交付的 onSuccess;
 * * 接收页接手(startActivity 成功)后才释放所有权;
 * * Intent 交付失败、下载期间页面销毁都立即回收副本;
 * * `cacheDir/pack_import` 的真实零残留由 PackImportCacheOwnerTest 断言。
 */
class PackImportCacheHandoffContractTest {

    @Test
    fun `download copy is adopted before delivery and reclaimed when the page dies`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/association/OnLineImportViewModel.kt"
        )
        // 深链入口必须先预检: 明文/私网/环回目标在下载前要求用户确认。
        val importBlock = viewModel
            .substringAfter("fun importPack(url: String, sha256: String? = null)")
            .substringBefore("fun confirmLanDevelopmentDownload")
        assertTrue("importPack 未接线", importBlock.isNotBlank())
        assertTrue(importBlock.contains("PackImportDownloadPolicy.preflight(source)"))
        assertTrue(importBlock.contains("Preflight.RequiresLanDevelopment"))
        assertTrue(importBlock.contains("lanConfirmationLive.value = pending"))

        // 下载体在确认后的统一入口; 所有权登记必须先于构造转交结果。
        val downloadBlock = viewModel
            .substringAfter("private fun downloadPack(")
            .substringBefore("fun onPackImportHandedOff")
        assertTrue("downloadPack 未接线", downloadBlock.isNotBlank())
        assertTrue(downloadBlock.contains("cacheOwner.adopt(result.file)"))
        assertTrue(
            "必须先登记所有权, 再构造转交结果",
            downloadBlock.indexOf("cacheOwner.adopt(result.file)") <
                downloadBlock.indexOf("PackImportSource("),
        )
        assertTrue(
            "下载完成时页面已销毁必须立即回收",
            downloadBlock.contains("if (cleared)"),
        )
        assertTrue(downloadBlock.contains("discardOwnedDownload("))
        assertTrue(downloadBlock.contains("CancellationException"))
        // 确认后的下载才允许局域网开发模式; 默认构造不带该标志。
        assertTrue(downloadBlock.contains("PackImportDownloader.fromAppCache(allowLanDevelopment = true)"))
        assertTrue(downloadBlock.contains("PackImportDownloader.fromAppCache()"))

        assertTrue(viewModel.contains("fun onPackImportHandedOff(source: PackImportSource)"))
        assertTrue(viewModel.contains("cacheOwner.handOff(it)"))
        assertTrue(viewModel.contains("fun onPackImportHandoffFailed(source: PackImportSource)"))
        assertTrue(viewModel.contains("cacheOwner.discardOwned(file)"))
        assertTrue(viewModel.contains("override fun onCleared()"))
        assertTrue(viewModel.contains("cleared = true"))
        assertTrue(viewModel.contains("cacheOwner.discardOwned()"))
    }

    @Test
    fun `receiver activity releases ownership only after the intent was launched`() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/association/OnLineImportActivity.kt"
        )
        val observeBlock = activity
            .substringAfter("viewModel.packImportLive.observe(this)")
            .substringBefore("viewModel.errorLive.observe(this)")
        assertTrue(observeBlock.isNotBlank())
        val launchIndex = observeBlock.indexOf("startActivity<PackManageActivity>")
        val handoffIndex = observeBlock.indexOf("viewModel.onPackImportHandedOff(source)")
        assertTrue(launchIndex >= 0)
        assertTrue("交付成功后才释放缓存副本所有权", handoffIndex > launchIndex)
        assertTrue(
            "Intent 交付失败必须回收副本",
            observeBlock.contains("viewModel.onPackImportHandoffFailed(source)"),
        )
        assertFalse(
            "不能在 startActivity 之前释放所有权",
            observeBlock.indexOf("viewModel.onPackImportHandedOff(source)") < launchIndex,
        )
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}