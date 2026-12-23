package io.legado.app.ui.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateDialogDownloadContractTest {

    @Test
    fun `beta update uses the system download flow`() {
        val source = File(
            "src/main/java/io/legado/app/ui/about/UpdateDialog.kt"
        ).readText()
        val clickHandler = source.substringAfter(
            "binding.btnBetaUpdate.setOnClickListener"
        ).substringBefore("binding.toolBar.inflateMenu")

        assertTrue(clickHandler.contains("startDownload(arguments?.getString(\"url\"))"))
        assertFalse(clickHandler.contains("openUrl"))
        assertFalse(source.contains("isBetaUpdate"))
    }

    @Test
    fun `beta update exposes browser fallback in toolbar`() {
        val source = File("src/main/java/io/legado/app/ui/about/UpdateDialog.kt").readText()
        assertTrue(source.contains("binding.toolBar.inflateMenu(R.menu.app_update)"))
        assertTrue(source.contains("binding.toolBar.menu.findItem(R.id.menu_open_in_browser).isVisible = true"))
        assertTrue(source.contains("arguments?.getString(\"url\").orEmpty()"))
        assertFalse(source.contains("isBetaUpdate"))
    }

    @Test
    fun `stable update check compares the installed version code`() {
        val source = File(
            "src/main/java/io/legado/app/help/update/AppUpdateGitHub.kt"
        ).readText()
        val stableCheck = source.substringAfter("override fun check(")
            .substringBefore("internal fun AppReleaseInfo.toUpdateInfo")

        assertTrue(
            stableCheck.contains("currentVersionCode = AppConst.appInfo.versionCode")
        )
        assertTrue(
            stableCheck.contains("AppUpdateChecker.checkNow(")
        )
        assertFalse(source.contains("fun checkBeta("))
        assertFalse(source.contains("getBetaRelease"))
        assertFalse(source.contains("tags/beta"))
        assertEquals(
            1,
            Regex("currentVersionCode = AppConst\\.appInfo\\.versionCode")
                .findAll(source)
                .count()
        )
    }

    @Test
    fun `update dialog forwards the release version code to the download service`() {
        val dialog = File("src/main/java/io/legado/app/ui/about/UpdateDialog.kt").readText()
        assertTrue(dialog.contains("putLong(\"versionCode\", updateInfo.versionCode)"))
        assertTrue(
            dialog.contains("versionCode = arguments?.getLong(\"versionCode\") ?: 0L")
        )
        val download = File("src/main/java/io/legado/app/model/Download.kt").readText()
        assertTrue(download.contains("putExtra(\"versionCode\", versionCode)"))
    }

    @Test
    fun `app update download path reads the actual apk and installed versions`() {
        val source = File(
            "src/main/java/io/legado/app/service/DownloadService.kt"
        ).readText()

        assertTrue(source.contains("packageManager.readInstalledApkVersion(packageName)"))
        assertTrue(source.contains("readDownloadedApkVersion(this@DownloadService, uri)"))
        assertTrue(source.contains("Dispatchers.IO"))
        assertTrue(source.contains("decideApkInstallAction("))
        assertTrue(source.contains("AppUpdateInstallActivity.sameVersionIntent("))
        assertTrue(source.contains("AppUpdateInstallActivity.downgradeIntent("))
        assertTrue(source.contains("openFileUri(uri, IntentType.from(fileName))"))
        // LocalConfig.versionCode 只记录已打开版本，不得作为实装版本来源。
        assertFalse(source.contains("LocalConfig"))
    }

    @Test
    fun `install confirmation only forwards the confirm branch to the installer`() {
        val source = File(
            "src/main/java/io/legado/app/ui/about/AppUpdateInstallActivity.kt"
        ).readText()
        val cancelBranch = source
            .substringAfter("negativeButton(R.string.cancel)")
            .substringBefore("onCancelled")
        val confirmBranch = source
            .substringAfter("positiveButton(R.string.app_update_install)")
            .substringBefore("negativeButton(R.string.cancel)")

        assertFalse(cancelBranch.contains("AppUpdateInstallDispatcher.launch"))
        assertFalse(cancelBranch.contains("openFileUri"))
        assertTrue(confirmBranch.contains("AppUpdateInstallDispatcher.launch"))
    }
}
