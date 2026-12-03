package io.legado.app.ui.pack

import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import fi.iki.elonen.NanoHTTPD
import io.legado.app.R
import io.legado.app.help.pack.PackHost
import io.legado.app.ui.association.FileAssociationActivity
import io.legado.app.ui.association.OnLineImportActivity
import io.legado.pack.api.PackId
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 项 12① 的设备链路验收：真实 Intent 打开 `legado://import/pack` 深链，
 * 命中 `127.0.0.1` 明文目标时先出现「局域网开发用途」确认；确认前不得
 * 发出任何请求，确认后才经受限下载器下载，进入既有
 * `PackImportConfirmDialog`，用户确认后真实安装并运行自检。
 *
 * 不使用桩：服务端是进程内 NanoHTTPD，下载器是生产实现，导入/启停/自检
 * 都走 [PackHost.manager]。包正文用最小 JS 包，自检用例只调用一个返回
 * 固定 JSON 的命令。
 *
 * 本地明文 HTTP 只用于测试：生产策略要求任何明文/私网/环回目标都经
 * 用户显式选择局域网开发用途，深链不能借宿主隐式访问。
 */
@RunWith(AndroidJUnit4::class)
class PackOneClickImportUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val suffix = UUID.randomUUID().toString()
    private val packIdValue = "e2etest-$suffix"
    private val sharePackIdValue = "e2eshare-$suffix"
    private val packId = PackId.require(packIdValue)
    private val sharePackId = PackId.require(sharePackIdValue)
    private val directory = File(context.cacheDir, "pack-oneclick-$suffix")
    private var server: NanoHTTPD? = null

    @Before
    fun setUp() {
        cleanTestPack()
        directory.mkdirs()
    }

    @After
    fun tearDown() {
        try {
            server?.stop()
            server = null
            closePackManageActivities()
        } finally {
            cleanTestPack()
            directory.deleteRecursively()
        }
    }

    @Test(timeout = 180_000)
    fun deepLinkDownloadsShowsConfirmationAndInstallsUntilSelfTestPasses() {
        val archive = File(directory, "$packIdValue.zip")
        writeZip(archive)
        val payload = archive.readBytes()
        val sha256 = sha256Hex(payload)
        val requests = AtomicInteger()
        val localServer = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests.incrementAndGet()
                return newFixedLengthResponse(
                    Response.Status.OK,
                    "application/zip",
                    ByteArrayInputStream(payload),
                    payload.size.toLong(),
                )
            }
        }.apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        server = localServer

        val deepLink = Uri.Builder()
            .scheme("legado")
            .authority("import")
            .appendPath("pack")
            .appendQueryParameter(
                "src",
                "http://127.0.0.1:${localServer.listeningPort}/$packIdValue.zip",
            )
            .appendQueryParameter("sha256", sha256)
            .build()
        val implicitIntent = Intent(Intent.ACTION_VIEW, deepLink).setPackage(context.packageName)
        assertTrue(
            "扩展包深链未被 AndroidManifest 登记",
            context.packageManager.queryIntentActivities(implicitIntent, 0)
                .any { it.activityInfo.name == OnLineImportActivity::class.java.name },
        )
        val forkIntent = Intent(
            Intent.ACTION_VIEW,
            deepLink.buildUpon().scheme("legado-ryz").build(),
        ).setPackage(context.packageName)
        assertTrue(
            "fork 专用 scheme 的 /import/pack 未被登记",
            context.packageManager.queryIntentActivities(forkIntent, 0)
                .any { it.activityInfo.name == OnLineImportActivity::class.java.name },
        )
        val launchIntent = Intent(implicitIntent)
            .setComponent(ComponentName(context, OnLineImportActivity::class.java))
        ActivityScenario.launch<OnLineImportActivity>(launchIntent).use {
            // 深链不能借宿主隐式访问 127.0.0.1: 必须先出现局域网开发用途
            // 确认, 且确认前服务端一个请求都不能收到。
            awaitLanDevelopmentConfirmation()
            assertEquals("局域网用途确认前深链不得访问目标服务", 0, requests.get())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            awaitPackImportDialog()
            assertTrue("确认局域网用途后应发起真实下载", requests.get() > 0)
            // 下载/校验只产生预览；确认前不得注册任何包。
            assertNull(PackHost.manager.info(packId))
            onView(withId(R.id.tv_summary)).inRoot(isDialog())
                .check(matches(withText(containsString("E2E One-click Pack"))))
            screenshot("pack-oneclick-confirm")
            onView(withId(R.id.tv_ok)).inRoot(isDialog()).perform(click())
            await { PackHost.manager.info(packId) != null }
        }

        val enabled = runBlocking { PackHost.manager.setEnabled(packId, true) }
        assertFalse("扩展包启用失败: ${enabled.error}", enabled.isError)
        val report = runBlocking { PackHost.manager.selfTest(packId) }
        assertTrue(
            "自检未通过: " + report.failedCases.joinToString { "${it.name}=${it.status}:${it.message}" } +
                "; diagnostics=" + report.diagnostics.joinToString { "${it.code.wire}:${it.message}" },
            report.passed,
        )
        screenshot("pack-oneclick-installed")
    }

    @Test(timeout = 120_000)
    fun sharedUserScriptPackOpensPackConfirmationInsteadOfBookSourceImport() {
        val packFile = File(directory, "$sharePackIdValue.pack.js").apply {
            writeText(sharedUserScriptPack())
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileProvider",
            packFile,
        )
        val share = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .setPackage(context.packageName)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        share.clipData = ClipData.newRawUri(packFile.name, uri)
        share.component = ComponentName(context, FileAssociationActivity::class.java)

        ActivityScenario.launch<FileAssociationActivity>(share).use {
            awaitPackImportDialog()
            assertNull(PackHost.manager.info(sharePackId))
            onView(withId(R.id.tv_summary)).inRoot(isDialog())
                .check(matches(withText(containsString("E2E Shared Pack"))))
            screenshot("pack-share-confirm")
            // 取当前确认框的预览 token: 取消必须由 ViewModel 立即丢弃它并
            // 回收 `.staging/<token>`, 不能只清 UI 状态等 1 小时 TTL 淘汰;
            // tearDown 的按 id 卸载只作为兜底, 不再承担这一步清理。
            var previewToken: String? = null
            instrumentation.runOnMainSync {
                val activity = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PackManageActivity>()
                    .lastOrNull()
                previewToken = activity?.let {
                    ViewModelProvider(it)[PackManageViewModel::class.java]
                        .importUiStateLiveData.value?.preview?.token
                }
            }
            assertNotNull("确认框应带有待确认预览 token", previewToken)
            val staging = File(
                File(File(PackHost.packsRoot, sharePackIdValue), ".staging"),
                previewToken!!,
            )
            assertTrue("取消前预览应已暂存", staging.isDirectory)
            onView(withId(R.id.tv_cancel)).inRoot(isDialog()).perform(click())
            await { !staging.exists() }
        }
        assertNull(PackHost.manager.info(sharePackId))
    }

    /** 等待下载前的「局域网开发用途」确认框；确认前不得有下载请求。 */
    private fun awaitLanDevelopmentConfirmation() {
        await(timeoutMs = 30_000) {
            runCatching {
                onView(withText(R.string.pack_import_lan_title)).inRoot(isDialog())
                    .check(matches(isDisplayed()))
            }.isSuccess
        }
    }

    private fun awaitPackImportDialog() {
        await(timeoutMs = 60_000) {
            var activity: PackManageActivity? = null
            instrumentation.runOnMainSync {
                activity = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<PackManageActivity>()
                    .lastOrNull()
            }
            val fragment = activity?.supportFragmentManager
                ?.findFragmentByTag(PACK_IMPORT_DIALOG_TAG) as? PackImportConfirmDialog
            fragment?.dialog?.isShowing == true && fragment?.view != null
        }
    }

    private fun closePackManageActivities() {
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<PackManageActivity>()
                .forEach { it.finish() }
        }
        instrumentation.waitForIdleSync()
    }

    private fun cleanTestPack() {
        PackTestState.uninstall(packIdValue, sharePackIdValue)
    }

    private fun writeZip(file: File) {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifest().toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(MAIN_JS.toByteArray())
            zip.closeEntry()
        }
    }

    private fun sharedUserScriptPack(): String = """
        // ==Pack==
        // @id $sharePackIdValue
        // @name E2E Shared Pack
        // @version 1.0.0
        // @versionCode 1
        // @packLib >=1.0.0 <2.0.0
        // @capability SOURCE_COMMANDS
        // @command hello source
        // ==/Pack==

        globalThis.__packExports = {
            hello: function (arg) { return { ok: true }; }
        };
    """.trimIndent() + "\n"

    private fun manifest(): String = """
        {
            "schemaVersion": 1,
            "id": "$packIdValue",
            "name": "E2E One-click Pack",
            "version": "1.0.0",
            "versionCode": 1,
            "packLib": ">=1.0.0 <2.0.0",
            "capabilities": ["SELF_TEST"],
            "components": [{"id":"main","type":"js","entry":"main.js"}],
            "commands": [{"name":"hello","component":"main"}],
            "selfTests": [{"name":"hello-default","command":"hello","timeoutMs":5000}]
        }
    """.trimIndent()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }

    private fun await(timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("扩展包一键导入未达到预期状态", condition())
        instrumentation.waitForIdleSync()
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.waitForIdle(100, 5000)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.getExternalFilesDir(null), "ui-regression/$name.png").apply {
            parentFile?.mkdirs()
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        bitmap.recycle()
    }

    companion object {
        private const val PACK_IMPORT_DIALOG_TAG = "packImportConfirm"

        private val MAIN_JS = """
            globalThis.__packExports = {
                hello: function (arg) {
                    return { ok: true, message: "hello from one-click pack" };
                }
            };
        """.trimIndent()
    }
}