package io.legado.app.help.update

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.FileProvider
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.ui.about.AppUpdateInstallActivity
import io.legado.app.ui.about.AppUpdateInstallDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 批六·项 23 C4 升/等/降安装边界设备验证。
 *
 * 使用真实 PackageManager 读取当前实装版本与真实 APK 文件（本应用已安装 APK）
 * 的 PackageInfo，不使用纯字符串/发布元数据代替实际版本；确认/取消分支通过真实
 * [AppUpdateInstallActivity] 的 AlertDialog 驱动，只把安装器转发替换为记录器，
 * 避免在普通测试里替换宿主版本或让系统安装器把 instrumentation 进程带离。
 */
@RunWith(AndroidJUnit4::class)
class ApkUpgradePolicyDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val packageManager = context.packageManager
    private val appPackage = context.packageName
    private val installCalls = AtomicInteger(0)
    private var lastInstallUri: Uri? = null
    private var originalLauncher: ((Context, Uri, String?) -> Unit)? = null

    @Before
    fun recordInstallDispatcher() {
        originalLauncher = AppUpdateInstallDispatcher.launcher
        installCalls.set(0)
        lastInstallUri = null
        AppUpdateInstallDispatcher.launcher = { _, uri, _ ->
            installCalls.incrementAndGet()
            lastInstallUri = uri
        }
    }

    @After
    fun restoreInstallDispatcher() {
        originalLauncher?.let { AppUpdateInstallDispatcher.launcher = it }
    }

    @Test(timeout = 60_000)
    fun installedVersionIsReadThroughRealPackageManager() {
        val installed = packageManager.readInstalledApkVersion(appPackage)
        assertNotNull("必须能读取当前实装版本", installed)
        val packageInfo = packageManager.getPackageInfo(appPackage, 0)
        assertEquals("io.legado.ryz", appPackage)
        assertEquals(appPackage, installed!!.packageName)
        assertEquals(packageInfo.longVersionCodeCompat(), installed.versionCode)
        assertTrue(installed.versionCode > 0L)
    }

    @Test(timeout = 120_000)
    fun downloadedApkVersionIsReadFromTheRealArchive() {
        val installed = packageManager.readInstalledApkVersion(appPackage)
        assertNotNull(installed)
        val archiveUri = installedApkUri()

        val archive = readDownloadedApkVersion(context, archiveUri)

        assertNotNull("必须能从真实 APK 文件读出版本", archive)
        assertEquals(installed!!.packageName, archive!!.packageName)
        assertEquals(installed.versionCode, archive.versionCode)
    }

    @Test(timeout = 120_000)
    fun downloadedApkVersionIsReadFromARealContentUri() {
        // 生产路径拿到的 DownloadManager URI 是 content://；这里用 FileProvider
        // content URI 驱动同一读取分支（先复制到 cache 再 getPackageArchiveInfo）。
        val testApk = File(instrumentation.context.applicationInfo.sourceDir)
        assertTrue("测试 APK 必须存在: ${testApk.absolutePath}", testApk.isFile)
        val cached = File(context.cacheDir, "update-content-${System.nanoTime()}.apk")
        testApk.copyTo(cached, overwrite = true)
        try {
            val uri = FileProvider.getUriForFile(context, AppConst.authority, cached)
            assertEquals("content", uri.scheme)

            val archive = readDownloadedApkVersion(context, uri)

            assertNotNull("必须能从 content URI 读出版本", archive)
            assertEquals(instrumentation.context.packageName, archive!!.packageName)
            val testPackageInfo = instrumentation.context.packageManager
                .getPackageInfo(instrumentation.context.packageName, 0)
            assertEquals(testPackageInfo.longVersionCodeCompat(), archive.versionCode)
            // 异包识别：测试 APK 不是目标应用包，策略层必须拒绝。
            assertNotEquals(appPackage, archive.packageName)
        } finally {
            cached.delete()
        }
    }

    @Test(timeout = 60_000)
    fun unreadableArchiveIsRejectedWithoutInstallIntent() {
        val fakeApk = File(context.cacheDir, "invalid-update-${System.nanoTime()}.apk")
        fakeApk.writeText("not an apk")
        try {
            val archive = readDownloadedApkVersion(context, Uri.fromFile(fakeApk))
            assertNull(archive)
            val installed = packageManager.readInstalledApkVersion(appPackage)!!
            assertEquals(
                ApkInstallAction.REJECT_UNREADABLE_APK,
                decideApkInstallAction(archive, appPackage, installed.versionCode)
            )
        } finally {
            fakeApk.delete()
        }
    }

    @Test(timeout = 60_000)
    fun foreignPackageIsRejectedWithoutInstallIntent() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!

        assertEquals(
            ApkInstallAction.REJECT_FOREIGN_PACKAGE,
            decideApkInstallAction(
                candidate = ApkVersionInfo("com.example.not.legado", installed.versionCode + 1),
                currentPackageName = appPackage,
                currentVersionCode = installed.versionCode
            )
        )
    }

    @Test(timeout = 60_000)
    fun policyClassifiesAgainstTheRealInstalledVersionCode() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!

        assertEquals(
            ApkInstallAction.INSTALL,
            decideApkInstallAction(
                ApkVersionInfo(appPackage, installed.versionCode + 1),
                appPackage,
                installed.versionCode
            )
        )
        assertEquals(
            ApkInstallAction.CONFIRM_SAME_VERSION,
            decideApkInstallAction(
                ApkVersionInfo(appPackage, installed.versionCode),
                appPackage,
                installed.versionCode
            )
        )
        assertEquals(
            ApkInstallAction.CONFIRM_DOWNGRADE,
            decideApkInstallAction(
                ApkVersionInfo(appPackage, installed.versionCode - 1),
                appPackage,
                installed.versionCode
            )
        )
    }

    @Test(timeout = 90_000)
    fun sameVersionCancelSendsNoInstallIntent() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!

        ActivityScenario.launch<AppUpdateInstallActivity>(
            AppUpdateInstallActivity.sameVersionIntent(
                context,
                installedApkUri(),
                "app-app-release.apk",
                installed.versionCode,
                installed.versionCode
            )
        ).use {
            onView(withText(R.string.cancel)).perform(click())
        }

        assertEquals(0, installCalls.get())
        assertNull(lastInstallUri)
    }

    @Test(timeout = 90_000)
    fun sameVersionConfirmForwardsToTheInstaller() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!
        val apkUri = installedApkUri()

        ActivityScenario.launch<AppUpdateInstallActivity>(
            AppUpdateInstallActivity.sameVersionIntent(
                context,
                apkUri,
                "app-app-release.apk",
                installed.versionCode,
                installed.versionCode
            )
        ).use {
            onView(withText(R.string.app_update_install)).perform(click())
        }

        assertEquals(1, installCalls.get())
        assertEquals(apkUri, lastInstallUri)
    }

    @Test(timeout = 90_000)
    fun downgradeCancelSendsNoInstallIntent() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!

        ActivityScenario.launch<AppUpdateInstallActivity>(
            AppUpdateInstallActivity.downgradeIntent(
                context,
                installedApkUri(),
                "app-app-release.apk",
                installed.versionCode - 1,
                installed.versionCode
            )
        ).use {
            onView(withText(R.string.cancel)).perform(click())
        }

        assertEquals(0, installCalls.get())
        assertNull(lastInstallUri)
    }

    @Test(timeout = 90_000)
    fun downgradeConfirmStillForwardsToTheSystemInstaller() {
        val installed = packageManager.readInstalledApkVersion(appPackage)!!
        val apkUri = installedApkUri()

        ActivityScenario.launch<AppUpdateInstallActivity>(
            AppUpdateInstallActivity.downgradeIntent(
                context,
                apkUri,
                "app-app-release.apk",
                installed.versionCode - 1,
                installed.versionCode
            )
        ).use {
            onView(withText(R.string.app_update_install)).perform(click())
        }

        assertEquals(1, installCalls.get())
        assertEquals(apkUri, lastInstallUri)
    }

    private fun installedApkUri(): Uri {
        val sourceApk = File(context.applicationInfo.sourceDir)
        assertTrue("已安装 APK 必须存在: ${sourceApk.absolutePath}", sourceApk.isFile)
        return Uri.fromFile(sourceApk)
    }
}