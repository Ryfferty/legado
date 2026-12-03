package io.legado.app.ui.association

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 12①② 的源码契约测试：深链必须走受限下载器并汇入既有确认管线，
 * 文件打开/分享必须先做内容探测；普通书源/主题/配置的既有路由不被改写。
 * 运行期行为由 PackContentProbeTest（JVM）与 PackOneClickImportUiTest
 * （设备）覆盖，这里只钉住接线位置与 manifest 匹配面。
 */
class PackImportRoutingContractTest {

    @Test
    fun `pack deep link downloads through the restricted downloader and reuses the confirm pipeline`() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/association/OnLineImportActivity.kt"
        )
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/association/OnLineImportViewModel.kt"
        )
        val packActivity = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageActivity.kt"
        )

        assertTrue(activity.contains("\"/pack\" ->"))
        assertTrue(activity.contains("viewModel.importPack(url, it.getQueryParameter(\"sha256\"))"))
        assertTrue(activity.contains("viewModel.packImportLive.observe(this)"))
        assertTrue(activity.contains("startActivity<PackManageActivity>"))
        assertTrue(activity.contains("action = Intent.ACTION_VIEW"))
        assertTrue(activity.contains("packImportLive.observe(this)"))
        assertTrue(activity.contains("PackManageActivity.EXTRA_DELETE_DOWNLOADED_CACHE"))
        assertTrue(viewModel.contains("PackImportDownloader.fromAppCache()"))
        assertTrue(viewModel.contains("expectedSha256 = sha256"))
        // 下载成功时缓存副本所有权随结果转交；content/file 入口不携带待删文件。
        assertTrue(viewModel.contains("downloadedCacheFile = result.file"))
        assertTrue(viewModel.contains("\"content\", \"file\" -> PackImportSource("))
        assertTrue(viewModel.contains("downloadedCacheFile = null"))
        assertTrue(
            viewModel.indexOf("PackImportDownloader.fromAppCache()") <
                viewModel.indexOf("packImportLive.value = it")
        )
        assertTrue(packActivity.contains("viewModel.prepareImport("))
        // 来源与下载字节摘要随 Intent 转交，确认页不再只拿到本地副本。
        assertTrue(
            packActivity.contains("viewModel.prepareImport(data, deleteDownloadedCache, download)")
        )
        assertTrue(activity.contains("PackManageActivity.EXTRA_DOWNLOAD_SOURCE_URL"))
        assertTrue(activity.contains("PackManageActivity.EXTRA_DOWNLOAD_FINAL_URL"))
        assertTrue(activity.contains("PackManageActivity.EXTRA_DOWNLOAD_SHA256"))
        assertTrue(packActivity.contains("EXTRA_DOWNLOAD_SOURCE_URL"))
        assertTrue(packActivity.contains("EXTRA_DOWNLOAD_FINAL_URL"))
        assertTrue(packActivity.contains("EXTRA_DOWNLOAD_SHA256"))
        assertTrue(packActivity.contains("EXTRA_DELETE_DOWNLOADED_CACHE"))
        assertTrue(packActivity.contains("if (intent.action != Intent.ACTION_VIEW) return"))

        // 确认页在 prepare 结束（成功/失败/取消）后清理下载副本，且只删
        // 下载器在 cacheDir/pack_import 创建的文件，不按 URI 删用户文件。
        val packViewModel = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"
        )
        val prepareBlock = packViewModel
            .substringAfter("fun prepareImport(")
            .substringBefore("fun prepareDevImport")
        assertTrue(prepareBlock.contains("prepareImportBlocking(uri, fileNameHint(uri))"))
        assertTrue(prepareBlock.contains("deleteDownloadedCacheFile(uri)"))
        assertTrue(
            prepareBlock.indexOf("prepareImportBlocking(") <
                prepareBlock.indexOf("deleteDownloadedCacheFile(uri)")
        )
        assertTrue(packViewModel.contains("PackImportDownloader.isManagedCacheFile(file)"))
        // 四个下载入口统一: 先解析真实目标, 明文/私网/环回必须经用户显式
        // 选择「局域网开发用途」后才用 allowLanDevelopment=true 下载。
        assertTrue(activity.contains("viewModel.lanConfirmationLive.observe(this)"))
        assertTrue(activity.contains("viewModel.confirmLanDevelopmentDownload()"))
        assertTrue(activity.contains("viewModel.cancelLanDevelopmentDownload()"))
        assertTrue(viewModel.contains("PackImportDownloadPolicy.preflight(source)"))
        assertTrue(viewModel.contains("Preflight.RequiresLanDevelopment"))
        assertTrue(viewModel.contains("PackImportDownloader.fromAppCache(allowLanDevelopment = true)"))
        assertTrue(packActivity.contains("viewModel.lanConfirmationLive.observe(this)"))
        assertTrue(packActivity.contains("viewModel.confirmLanDevelopmentDownload()"))
        assertTrue(packViewModel.contains("PackImportDownloadPolicy.preflight(url)"))
        assertTrue(packViewModel.contains("PackImportDownloader.fromAppCache(allowLanDevelopment = true)"))
        // 既有 determineType 调用数不变，zip 不再被 /pack 误判成阅读配置。
        assertEquals(3, Regex("viewModel\\.determineType\\(url\\)").findAll(activity).count())
    }

    @Test
    fun `file association probes content before extension based routing`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/association/FileAssociationViewModel.kt"
        )
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/association/FileAssociationActivity.kt"
        )
        val appPattern = projectFile("src/main/java/io/legado/app/constant/AppPattern.kt")

        val probe = viewModel.indexOf("if (isPackContent(fileDoc))")
        assertTrue(probe >= 0)
        assertTrue(probe < viewModel.indexOf("fileDoc.name.matches(AppPattern.archiveFileRegex)"))
        assertTrue(probe < viewModel.indexOf("fileDoc.name.matches(jsFileRegex)"))
        assertTrue(viewModel.contains("PackContentProbe.probeFile(file)"))
        assertTrue(viewModel.contains("PackContentProbe.probeStream(it)"))
        assertTrue(viewModel.contains("PackContentProbe.Kind.AMBIGUOUS -> true"))
        assertTrue(viewModel.contains("ArchiveUtils.getArchiveFilesName(archiveView)"))
        assertTrue(viewModel.contains("packImportLive.postValue(fileDoc.uri)"))
        assertTrue(activity.contains("viewModel.packImportLive.observe(this)"))
        assertTrue(activity.contains("startActivity<PackManageActivity>"))
        // 普通 .js 书源仍按原扩展名分支处理；修复只在内容探测层。
        assertTrue(
            appPattern.contains(
                "val jsFileRegex = Regex(\".*\\\\.js\$\", RegexOption.IGNORE_CASE)"
            )
        )
    }

    @Test
    fun `manifest registers pack deep link and open with entries without touching existing filters`() {
        val manifest = projectFile("src/main/AndroidManifest.xml")
        val onlineImport = manifest
            .substringAfter("android:name=\".ui.association.OnLineImportActivity\"")
            .substringBefore("</activity>")
        val legacyFilter = onlineImport
            .substringAfter("<intent-filter>")
            .substringBefore("</intent-filter>")
        // 既有 filter 原样：只认 scheme，不加 host/path/priority。
        assertTrue(legacyFilter.contains("android:scheme=\"legado\""))
        assertTrue(legacyFilter.contains("android:scheme=\"yuedu\""))
        assertFalse(legacyFilter.contains("android:host"))
        assertFalse(legacyFilter.contains("android:pathPattern"))
        assertFalse(legacyFilter.contains("android:priority"))
        // fork 专用 scheme 单独登记，且只匹配 /import/pack。
        assertTrue(onlineImport.contains("android:scheme=\"legado-ryz\""))
        assertTrue(onlineImport.contains("android:host=\"import\""))
        assertTrue(onlineImport.contains("android:path=\"/pack\""))

        val viewFilter = manifest
            .substringAfter("<!-- Works when an app doesn't know the media type")
            .substringBefore("</intent-filter>")
        assertTrue(viewFilter.contains("android:pathAdvancedPattern=\".*\\\\.[pP][aA][cC][kK]\""))
        assertTrue(viewFilter.contains("android:pathPattern=\".*\\\\.pack\""))
        assertFalse(viewFilter.contains("android:priority"))
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}