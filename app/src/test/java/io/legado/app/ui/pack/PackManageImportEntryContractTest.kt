package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 12③ 入口接线的源码契约：管理页菜单提供本地/网络/粘贴/扫码四个入口，
 * 三个文本入口汇入 ViewModel 的同一导入流（受限下载器 -> prepareImport ->
 * 既有确认对话框），并复用书源导入的扫码组件与 ACache 弹窗模式。
 *
 * 分流算法本身由 PackImportInputTest 做真实断言；这里只钉住接线位置，
 * 防止后续改动把某入口接回全局 HTTP 客户端或绕过确认管线。
 */
class PackManageImportEntryContractTest {

    @Test
    fun `menu exposes local network paste and qr entries`() {
        val menu = projectFile("src/main/res/menu/pack_manage.xml")
        listOf(
            "menu_pack_import_local",
            "menu_pack_import_online",
            "menu_pack_import_paste",
            "menu_pack_import_qr",
        ).forEach { id ->
            assertTrue("pack_manage.xml missing $id", menu.contains("@+id/$id"))
        }
        assertTrue(menu.contains("@string/pack_import_online"))
        assertTrue(menu.contains("@string/pack_import_paste"))
        assertTrue(menu.contains("@string/pack_import_qr"))
    }

    @Test
    fun `activity routes the three text entries into the shared import flow`() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageActivity.kt"
        )
        // 扫码复用书源导入的 QrCodeResult 组件，结果交给同一 ViewModel 入口。
        assertTrue(activity.contains("registerForActivityResult(QrCodeResult())"))
        assertTrue(activity.contains("text?.let { viewModel.importFromText(it) }"))
        assertTrue(activity.contains("R.id.menu_pack_import_online -> showImportUrlDialog()"))
        assertTrue(activity.contains("R.id.menu_pack_import_paste -> importFromClipboard()"))
        assertTrue(activity.contains("R.id.menu_pack_import_qr -> qrResult.launch()"))
        // 粘贴入口读剪贴板，空白时不发请求。
        assertTrue(activity.contains("val text = getClipText()"))
        assertTrue(activity.contains("viewModel.importFromText(text)"))
        assertTrue(activity.contains("R.string.pack_import_clipboard_empty"))
        // URL 弹窗沿用书源在线导入的 ACache 历史，但使用独立的 key。
        assertTrue(activity.contains("DialogEditTextBinding.inflate(layoutInflater)"))
        assertTrue(activity.contains("private val importRecordKey = \"packImportRecordKey\""))
        assertTrue(activity.contains("editView.setFilterValues(cacheUrls)"))
    }

    @Test
    fun `view model downloads through the restricted downloader and reuses prepare import`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"
        )
        val importBlock = viewModel.substringAfter("fun importFromText(text: String)")
            .substringBefore("private fun startImport")
        assertTrue("importFromText 未接线", importBlock.isNotBlank())
        assertTrue(importBlock.contains("PackImportInput.parse(text)"))
        // 下载前必须先解析真实目标; 明文/私网/环回目标经用户确认后才会
        // 以 allowLanDevelopment=true 构造下载器。
        assertTrue(importBlock.contains("PackImportDownloadPolicy.preflight(url)"))
        assertTrue(importBlock.contains("confirmLanDevelopmentDownload()"))
        assertTrue(importBlock.contains("PackImportDownloader.fromAppCache()"))
        assertTrue(importBlock.contains("PackImportDownloader.fromAppCache(allowLanDevelopment = true)"))
        assertTrue(importBlock.contains("expectedSha256 = sha256"))
        // 下载来源与原始字节摘要必须随预览进入确认状态，不能在入口丢弃。
        val downloadBlock = importBlock.substringAfter("private fun startDownload(")
        assertTrue("startDownload 未接线", downloadBlock.isNotBlank())
        assertTrue(downloadBlock.contains("Uri.fromFile(downloaded.file)"))
        assertTrue(downloadBlock.contains("download = PackDownloadInfo.from(downloaded)"))
        // 先下载, 再把本地副本交给既有 prepareImport; 无论预览成败都删除缓存副本。
        val downloadIndex = downloadBlock.indexOf("downloader.download(")
        val prepareIndex = downloadBlock.indexOf("prepareImportBlocking(")
        assertTrue(downloadIndex >= 0 && downloadIndex < prepareIndex)
        assertTrue(downloadBlock.indexOf("} finally {") > prepareIndex)
        assertTrue(downloadBlock.contains("deleteDownloadCopy(downloaded.file)"))
        // content/file 入口不经过下载器，直接走既有本地导入管线。
        val localBlock = importBlock.substringAfter("is PackImportInput.LocalUri ->")
        assertTrue(localBlock.contains("prepareImportBlocking(uri, fileNameHint(uri))"))
        // 预览与进度仍发布到管理页既有 LiveData, 确认对话框不需要新逻辑。
        val startBlock = viewModel.substringAfter("private fun startImport")
            .substringBefore("private suspend fun prepareImportBlocking")
        assertTrue(startBlock.contains("importBusyLiveData.postValue(true)"))
        assertTrue(startBlock.contains("PackGrantPolicy.defaultSelection(preview.permissions)"))
        assertTrue(startBlock.contains("download = prepared.download"))
        assertTrue(startBlock.contains("importUiStateLiveData.postValue(state)"))
    }

    @Test
    fun `new entry strings exist in both locales`() {
        val names = listOf(
            "pack_import_online",
            "pack_import_paste",
            "pack_import_qr",
            "pack_import_url_hint",
            "pack_import_url_required",
            "pack_import_clipboard_empty",
            "pack_import_link_missing_src",
        )
        val english = projectFile("src/main/res/values/strings_pack.xml")
        val chinese = projectFile("src/main/res/values-zh/strings_pack.xml")
        names.forEach { name ->
            assertTrue("values/strings_pack.xml missing $name", english.contains("name=\"$name\""))
            assertTrue(
                "values-zh/strings_pack.xml missing $name",
                chinese.contains("name=\"$name\""),
            )
        }
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}