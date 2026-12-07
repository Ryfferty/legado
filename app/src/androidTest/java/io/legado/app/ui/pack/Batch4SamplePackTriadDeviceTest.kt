package io.legado.app.ui.pack

import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.help.pack.PackHost
import io.legado.app.model.AutoTask
import io.legado.app.service.AutoTaskScheduler
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.putPrefBoolean
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.util.Collections

/**
 * 批四·项 19 三个示范包的设备级验收。
 *
 * 导入走生产管线 `PackManager.prepareImport` + `commitImport`（与
 * `PackManageViewModel` / `PackOneClickImportUiTest` 相同的真实入口），不手写
 * `files/packs`；启用/停用/卸载走 `PackManager.setEnabled` / `uninstall`。
 * 包文件来自 `sample-packs/`（本模块 androidTest assets 直接挂载该目录），
 * 因此断言的就是随仓库交付的 zip，而不是测试里另写的副本。
 *
 * 三个包各自证明一项核心验收：
 * 1. 账号池：A→B→A 真实调用，mock 服务逐请求记录 Cookie，命名罐/默认罐三向
 *    互不污染，clear/卸载无残留；
 * 2. 设备档案：manifest 覆盖值被真实命令读到，未声明字段透传真机值；
 * 3. 定时包：JobScheduler 真实触发 `run-tick`，包 KV 与任务行 lastResult
 *    互相印证；设置停用后不再触发，重新启用只补一次（错过不补偿）。
 */
@RunWith(AndroidJUnit4::class)
class Batch4SamplePackTriadDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val accountPackId = PackId.require("demo-account-pool")
    private val devicePackId = PackId.require("demo-device-profile")
    private val taskPackId = PackId.require("demo-task-tick")
    private val taskRowId = "pack_task:demo-task-tick:tick"

    @Before
    fun setUp() {
        cleanPacks()
        cleanupTaskRow()
    }

    @After
    fun tearDown() {
        try {
            stopTaskScheduling()
            cleanPacks()
        } finally {
            cleanupTaskRow()
        }
    }

    // ---------------------------------------------------------------- 1. 账号池

    @Test(timeout = 180_000)
    fun accountPoolRotatesTwoNamedJarsAndLeavesNoResidue() {
        val server = MockAccountServer()
        try {
            server.start()
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"

            val info = importPack("demo-account-pool/demo-account-pool.zip", "demo-account-pool.zip")
            assertEquals("导入后包应处于启用状态", PackState.ENABLED, info.state)
            assertSelfTestPasses(accountPackId)

            // 宿主全局 Cookie 不是包的 Cookie 容器：任何阶段都不应出现该 URL 的会话。
            assertTrue(
                "扩展包不得把账号 Cookie 写入宿主全局 CookieManager",
                CookieManager.getInstance().getCookie(baseUrl).isNullOrEmpty(),
            )

            // 默认罐先建立一份独立会话，作为「命名罐不污染默认罐」的对照。
            val defaultLogin = invokeJson(
                accountPackId,
                "login-default",
                JSONObject().put("baseUrl", baseUrl).put("account", "default"),
            )
            assertEquals(200, defaultLogin.getInt("status"))
            assertEquals("default", defaultLogin.getString("jar"))

            val seenBeforeRotate = server.seen.size
            val rotated = invokeJson(
                accountPackId,
                "rotate",
                JSONObject().put("baseUrl", baseUrl).put("accounts", org.json.JSONArray().put("alice").put("bob")),
            )
            assertTrue(rotated.getBoolean("ok"))

            val steps = rotated.getJSONArray("steps")
            assertEquals("A→B→A 应产生 5 步（login A/B + me A/B/A）", 5, steps.length())
            assertEquals("acct-a", steps.getJSONObject(0).getString("jar"))
            assertEquals("acct-b", steps.getJSONObject(1).getString("jar"))
            assertEquals("acct-a", steps.getJSONObject(2).getString("jar"))
            assertEquals("acct-b", steps.getJSONObject(3).getString("jar"))
            assertEquals("acct-a", steps.getJSONObject(4).getString("jar"))

            // mock 服务逐请求现象：登录各自罐时没有 Cookie；/me 只带当前罐的 sid。
            val rotateSeen = server.seen.toList()
                .subList(seenBeforeRotate, seenBeforeRotate + 5)
            assertEquals("/login", rotateSeen[0].path)
            assertEquals("alice", rotateSeen[0].account)
            assertTrue("acct-a 登录不得携带其他账号 Cookie", rotateSeen[0].cookie.isEmpty())
            assertEquals("bob", rotateSeen[1].account)
            assertTrue("acct-b 登录不得携带 A 的 Cookie", rotateSeen[1].cookie.isEmpty())
            assertTrue(rotateSeen[2].cookie.contains("sid=alice-tok"))
            assertFalse(rotateSeen[2].cookie.contains("bob-tok"))
            assertTrue(rotateSeen[3].cookie.contains("sid=bob-tok"))
            assertFalse(rotateSeen[3].cookie.contains("alice-tok"))
            assertTrue(rotateSeen[4].cookie.contains("sid=alice-tok"))
            assertFalse(rotateSeen[4].cookie.contains("bob-tok"))

            // 包返回的响应体也来自服务端回显：A→B→A。
            assertTrue(steps.getJSONObject(2).getString("body").contains("who=alice-tok"))
            assertTrue(steps.getJSONObject(3).getString("body").contains("who=bob-tok"))
            assertTrue(steps.getJSONObject(4).getString("body").contains("who=alice-tok"))
            assertFalse(steps.getJSONObject(4).getString("body").contains("bob-tok"))

            // 磁盘落盘：三个文件互不含对方 sid。
            val cookiesDir = File(File(PackHost.packsRoot, accountPackId.value), "cookies")
            val defaultJar = File(cookiesDir, "cookies.json")
            val jarA = File(cookiesDir, "acct-a.json")
            val jarB = File(cookiesDir, "acct-b.json")
            assertTrue("默认罐应已落盘", defaultJar.isFile)
            assertTrue("acct-a 罐应已落盘", jarA.isFile)
            assertTrue("acct-b 罐应已落盘", jarB.isFile)
            assertTrue(defaultJar.readText().contains("default-tok"))
            assertFalse(defaultJar.readText().contains("alice-tok"))
            assertFalse(defaultJar.readText().contains("bob-tok"))
            assertTrue(jarA.readText().contains("alice-tok"))
            assertFalse("acct-a 罐不得包含 B 的 Cookie", jarA.readText().contains("bob-tok"))
            assertFalse("acct-a 罐不得包含默认罐 Cookie", jarA.readText().contains("default-tok"))
            assertTrue(jarB.readText().contains("bob-tok"))
            assertFalse("acct-b 罐不得包含 A 的 Cookie", jarB.readText().contains("alice-tok"))

            // 默认罐在轮换后仍保持自己的会话。
            val defaultMe = invokeJson(accountPackId, "me-default", JSONObject().put("baseUrl", baseUrl))
            assertTrue(defaultMe.getString("body").contains("who=default-tok"))
            assertFalse(defaultMe.getString("body").contains("alice-tok"))

            // clear 只清指名罐：内存＋磁盘同时清空，其他罐不动。
            val cleared = invokeJson(accountPackId, "clear", JSONObject().put("jar", "acct-a"))
            assertEquals("acct-a", cleared.getJSONArray("cleared").getString(0))
            assertTrue(
                "clear 后命名罐文件应写回空列表",
                jarA.readText().replace(" ", "").contains("\"cookies\":[]"),
            )
            val meAfterClear = invokeJson(
                accountPackId,
                "me",
                JSONObject().put("baseUrl", baseUrl).put("jar", "acct-a"),
            )
            assertTrue("clear 后 acct-a 不得再带 alice Cookie", meAfterClear.getString("body").contains("who=-"))
            assertFalse(meAfterClear.getString("body").contains("alice-tok"))
            val meBStill = invokeJson(
                accountPackId,
                "me",
                JSONObject().put("baseUrl", baseUrl).put("jar", "acct-b"),
            )
            assertTrue("clear acct-a 不得影响 acct-b", meBStill.getString("body").contains("who=bob-tok"))
            val defaultStill = invokeJson(accountPackId, "me-default", JSONObject().put("baseUrl", baseUrl))
            assertTrue("clear acct-a 不得影响默认罐", defaultStill.getString("body").contains("who=default-tok"))

            // 重新导入同一 zip：罐文件属于包目录，不随代码 revision 重装丢失。
            val reimported = importPack("demo-account-pool/demo-account-pool.zip", "demo-account-pool.zip")
            assertEquals(PackState.ENABLED, reimported.state)
            val meAfterReimport = invokeJson(
                accountPackId,
                "me",
                JSONObject().put("baseUrl", baseUrl).put("jar", "acct-b"),
            )
            assertTrue("重新导入后 acct-b 仍应持久", meAfterReimport.getString("body").contains("who=bob-tok"))

            // 停用后调用为显式红牌；重新启用后命名罐仍可读。
            assertFalse(runBlocking { PackHost.manager.setEnabled(accountPackId, false) }.isError)
            val disabled = invokeRaw(accountPackId, "me", JSONObject().put("baseUrl", baseUrl).put("jar", "acct-b"))
            assertEquals("PACK_DISABLED", disabled.code)
            assertFalse(runBlocking { PackHost.manager.setEnabled(accountPackId, true) }.isError)
            val meAfterEnable = invokeJson(
                accountPackId,
                "me",
                JSONObject().put("baseUrl", baseUrl).put("jar", "acct-b"),
            )
            assertTrue(meAfterEnable.getString("body").contains("who=bob-tok"))

            // 卸载：整包目录（代码、KV、全部罐）零残留。
            uninstallAndAssertClean(accountPackId)
            assertFalse("卸载后 cookies 目录不得存在", cookiesDir.exists())
            assertTrue(
                "卸载后宿主全局 Cookie 仍不得出现该 URL 会话",
                CookieManager.getInstance().getCookie(baseUrl).isNullOrEmpty(),
            )
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------- 2. 设备档案

    @Test(timeout = 120_000)
    fun deviceProfileReturnsOverridesAndPassesThroughUndeclaredValues() {
        val info = importPack("demo-device-profile/demo-device-profile.zip", "demo-device-profile.zip")
        assertEquals(PackState.ENABLED, info.state)
        assertSelfTestPasses(devicePackId)

        val probe = invokeJson(devicePackId, "probe")
        val overrides = probe.getJSONObject("overrides")
        val passthrough = probe.getJSONObject("passthrough")

        // 声明的字段 = manifest 覆盖值。
        assertEquals("io.example.device-profile", overrides.getString("packageName"))
        assertEquals("/data/local/tmp/demo-device-profile/files", overrides.getString("filesDir"))
        assertEquals("Profiled Model X", overrides.getString("ro.product.model"))
        assertEquals("33", overrides.getString("ro.build.version.sdk"))
        assertFalse(
            "覆盖后的 packageName 不应该是宿主真实包名",
            overrides.getString("packageName") == context.packageName,
        )

        // 未声明的字段 = 真实设备值（app 层从 Build/appCtx 注入）。
        assertEquals(Build.BRAND, passthrough.getString("ro.product.brand"))
        assertEquals(Build.MANUFACTURER, passthrough.getString("ro.product.manufacturer"))
        assertEquals(Build.VERSION.RELEASE, passthrough.getString("ro.build.version.release"))
        assertEquals(context.applicationInfo.dataDir, passthrough.getString("dataDir"))
        // filesDir 覆盖值只回流到本包视图，不改变宿主真实的 Context.filesDir。
        assertFalse(
            "覆盖值不得写回宿主 Context.filesDir",
            overrides.getString("filesDir") == context.filesDir.absolutePath,
        )

        val snapshot = invokeJson(devicePackId, "snapshot").getJSONObject("values")
        var snapshotKeys = 0
        val keyIterator = snapshot.keys()
        while (keyIterator.hasNext()) {
            keyIterator.next()
            snapshotKeys++
        }
        assertEquals("快照应包含 8 个闭合键", 8, snapshotKeys)
        assertEquals("io.example.device-profile", snapshot.getString("packageName"))
        assertEquals("Profiled Model X", snapshot.getString("ro.product.model"))
        assertEquals("33", snapshot.getString("ro.build.version.sdk"))
        assertEquals(Build.BRAND, snapshot.getString("ro.product.brand"))
        assertEquals(Build.MANUFACTURER, snapshot.getString("ro.product.manufacturer"))
        assertEquals(Build.VERSION.RELEASE, snapshot.getString("ro.build.version.release"))
        assertEquals(context.applicationInfo.dataDir, snapshot.getString("dataDir"))
        assertEquals(
            "/data/local/tmp/demo-device-profile/files",
            snapshot.getString("filesDir"),
        )

        uninstallAndAssertClean(devicePackId)
    }

    // ---------------------------------------------------------------- 3. 定时包

    @Test(timeout = 420_000)
    fun scheduledTaskFiresThroughJobSchedulerAndStopsWhenDisabled() {
        val originalSwitch = context.getPrefBoolean(PreferKey.autoTaskService)
        context.putPrefBoolean(PreferKey.autoTaskService, true)
        try {
            val info = importPack("demo-task-tick/demo-task-tick.zip", "demo-task-tick.zip")
            assertEquals(PackState.ENABLED, info.state)
            assertSelfTestPasses(taskPackId)

            // 生产入口：投影 tasks 并调度（生命周期监听器也会触发同一次 refresh）。
            AutoTaskScheduler.refresh(context)
            val row = awaitValue("任务行投影", 15_000) { AutoTask.get(taskRowId) }
            assertEquals("* * * * *", row.cron)
            assertTrue("新投影的包任务行应可调度", row.enable)
            assertNull("投影行不应带错误", row.lastError)

            // 关键：不手动调用 run-tick；等待 JobScheduler 真实触发并写包 KV。
            val firstTicks = awaitTicksAtLeast(1, 150_000)
            assertTrue("定时任务应至少真实触发一次，实际 ticks=$firstTicks", firstTicks >= 1)
            val statusAfterFirst = invokeJson(taskPackId, "status")
            val ticksNow = statusAfterFirst.getInt("ticks")
            assertTrue("包 KV ticks 应持续递增", ticksNow >= firstTicks)
            assertFalse(statusAfterFirst.isNull("lastTickAt"))
            // 行状态与包 KV 不是同一提交点：PackTaskRunner.run 在 execute()（包
            // worker 串行执行 run-tick、先写包 KV ticks/lastTickAt）返回之后，才
            // 调 AutoTask.updateRunState 落库 lastRunAt/lastResult（AutoTaskJobService
            // 的 IO 协程）。测试经 status 命令观察到包 KV tick 的时刻因此可以早于
            // 行更新提交——首 tick 越快窗口越宽（失败轮整个用例 3.5s 即红在此，
            // 而慢首 tick 的轮次同一断言通过）。先等被断言的行状态就绪再断言：
            // 断言内容不变（lastRunAt>0、无 lastError、lastResult 逐项校验原样
            // 保留）；等待超时仍按原失败语义报“任务行应记录 lastRunAt”。
            val rowAfterFirst = awaitValue("任务行应记录 lastRunAt", 30_000) {
                AutoTask.get(taskRowId)?.takeIf { it.lastRunAt > 0L }
            }
            assertNotNull("真实触发后任务行必须存在", rowAfterFirst)
            assertTrue("任务行应记录 lastRunAt", rowAfterFirst.lastRunAt > 0L)
            assertNull("真实执行不得留下 lastError", rowAfterFirst.lastError)
            val lastResult = JSONObject(rowAfterFirst.lastResult ?: error("lastResult 为空"))
            assertTrue(lastResult.getBoolean("ok"))
            assertEquals("scheduled", lastResult.getString("trigger"))
            assertTrue(
                "任务行 lastResult 的 tick 必须来自真实调度执行",
                lastResult.getInt("tick") in 1..ticksNow,
            )

            // 设置里停用该行（与 AutoTaskActivity 的行开关同一条生产路径）。
            val changed = AutoTask.updateEnabled(listOf(taskRowId), false, context)
            assertEquals(1, changed)
            SystemClock.sleep(5_000)
            val frozen = invokeJson(taskPackId, "status").getInt("ticks")
            SystemClock.sleep(70_000)
            val afterStop = invokeJson(taskPackId, "status").getInt("ticks")
            assertEquals("停用任务行后不得再有新的 tick", frozen, afterStop)

            // 重新启用：错过的周期不补偿，只在下一个周期执行一次。
            // 若在分钟边界前几秒重启用，宿主会先补跑一次错过的周期，下一分钟的
            // 合法周期又可能在 5 秒观察窗内到达，正常的周期执行会被误判成补偿
            // 性连跑。把重启用放在每分钟前段，让下一分钟边界至少离观察窗 30 秒；
            // 下面的 tick 断言本身不变。
            awaitCronWindow("重新启用等待分钟窗口", 70_000)
            assertEquals(1, AutoTask.updateEnabled(listOf(taskRowId), true, context))
            val afterResume = awaitTicksAtLeast(frozen + 1, 120_000)
            assertEquals("错过周期不得补跑：只应增加一次", frozen + 1, afterResume)
            SystemClock.sleep(5_000)
            assertEquals(
                "单次触发后不得出现补偿性连续执行",
                frozen + 1,
                invokeJson(taskPackId, "status").getInt("ticks"),
            )

            // 卸载：投影行删除，包目录（KV/日志）零残留。
            uninstallAndAssertClean(taskPackId)
            AutoTaskScheduler.refresh(context)
            assertNull("卸载后 pack_task 行必须删除", AutoTask.get(taskRowId))
        } finally {
            stopTaskScheduling()
            context.putPrefBoolean(PreferKey.autoTaskService, originalSwitch)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun importPack(assetPath: String, fileName: String): PackInfo {
        val bytes = instrumentation.context.assets.open(assetPath).use { it.readBytes() }
        return runBlocking {
            val preview = PackHost.manager.prepareImport(
                ByteArrayInputStream(bytes),
                PackImportHint(fileName = fileName),
            )
            PackHost.manager.commitImport(
                preview.token,
                PackGrant(permissionHash = preview.permissionHash),
            )
        }
    }

    private fun invokeRaw(
        packId: PackId,
        command: String,
        arg: JSONObject? = null,
    ): PackResult = runBlocking {
        PackHost.manager.invoke(
            packId,
            command,
            arg?.toString() ?: "",
            PackCaller.Host,
            timeoutMs = 20_000,
        )
    }

    private fun invokeJson(
        packId: PackId,
        command: String,
        arg: JSONObject? = null,
    ): JSONObject {
        val result = invokeRaw(packId, command, arg)
        if (result.isError) {
            throw AssertionError(
                "包命令 $command 失败: ${result.code} ${result.message} " +
                    result.error?.path.orEmpty(),
            )
        }
        return JSONObject(result.dataJson ?: "{}")
    }

    private fun assertSelfTestPasses(packId: PackId) {
        val report = runBlocking { PackHost.manager.selfTest(packId) }
        assertTrue(
            "自检未通过: " + report.cases.joinToString { "${it.name}=${it.status}:${it.message}" } +
                "; diagnostics=" + report.diagnostics.joinToString { "${it.code.wire}:${it.message}" },
            report.passed,
        )
    }

    private fun uninstallAndAssertClean(packId: PackId) {
        val report = runBlocking { PackHost.manager.uninstall(packId) }
        assertTrue(
            "卸载报告不干净: residual=${report.residualPaths} " +
                "resident=${report.loadedCodeStillResident} restart=${report.needsRestart} " +
                "failure=${report.failure}",
            report.clean,
        )
        assertFalse(
            "卸载后包目录仍存在: files/packs/${packId.value}",
            File(PackHost.packsRoot, packId.value).exists(),
        )
    }

    private fun awaitTicksAtLeast(target: Int, timeoutMs: Long): Int {
        val value = awaitValue("包 KV ticks 达到 $target", timeoutMs) {
            val ticks = invokeJson(taskPackId, "status").getInt("ticks")
            if (ticks >= target) ticks else null
        }
        return value
    }

    /**
     * 等到每分钟前段（第 2–25 秒）。重新启用包任务时若贴近分钟边界，宿主补跑
     * 一次错过的周期后，下一分钟的合法周期可能在 5 秒观察窗内到达，测试会把
     * 正常周期误判为补偿性连跑（expected:frozen+1，实际多 1）。把重启用放到
     * 分钟前段，使下一分钟边界至少离观察窗 30 秒，不改变任何 tick 断言。
     */
    private fun awaitCronWindow(description: String, maxWaitMs: Long) {
        val deadline = SystemClock.uptimeMillis() + maxWaitMs
        while (SystemClock.uptimeMillis() < deadline) {
            val secondOfMinute = ((System.currentTimeMillis() / 1_000L) % 60L).toInt()
            if (secondOfMinute in 2..25) return
            SystemClock.sleep(200)
        }
        throw AssertionError("等待超时: $description")
    }

    private fun <T : Any> awaitValue(description: String, timeoutMs: Long, block: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            block()?.let { return it }
            SystemClock.sleep(1_000)
        }
        block()?.let { return it }
        throw AssertionError("等待超时: $description")
    }

    private fun cleanPacks() {
        PackTestState.uninstall(accountPackId.value, devicePackId.value, taskPackId.value)
    }

    private fun cleanupTaskRow() {
        if (AutoTask.get(taskRowId) != null) {
            appDb.autoTaskRuleDao.deleteByIds(listOf(taskRowId))
        }
        runCatching { AutoTaskScheduler.refresh(context) }
    }

    private fun stopTaskScheduling() {
        runCatching { AutoTaskScheduler.cancelAll(context) }
    }

    /**
     * 受控 mock 服务：只监听 127.0.0.1，逐请求记录收到的 Cookie 头。
     * `/login?account=X` 写 `sid=X-tok`；`/me` 把服务端实际看到的 Cookie
     * 原样回显到响应体，包再把响应体带回测试。
     */
    private class MockAccountServer : NanoHTTPD("127.0.0.1", 0) {

        data class Seen(val path: String, val account: String?, val cookie: String)

        val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())

        override fun serve(session: IHTTPSession): Response {
            val path = session.uri ?: "/"
            val cookie = session.headers["cookie"].orEmpty()
            val account = session.parameters["account"]?.firstOrNull()
            seen += Seen(path, account, cookie)
            return when (path) {
                "/login" -> {
                    val name = account ?: "anonymous"
                    newFixedLengthResponse(Response.Status.OK, "text/plain", "login-ok:$name")
                        .apply { addHeader("Set-Cookie", "sid=$name-tok; Path=/; HttpOnly") }
                }

                "/me" -> {
                    val who = Regex("(?:^|;\\s*)sid=([^;]+)").find(cookie)?.groupValues?.get(1) ?: "-"
                    newFixedLengthResponse(Response.Status.OK, "text/plain", "who=$who;cookie=$cookie")
                }

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not-found")
            }
        }
    }
}