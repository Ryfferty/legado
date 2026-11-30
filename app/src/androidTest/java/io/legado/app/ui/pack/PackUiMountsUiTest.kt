package io.legado.app.ui.pack

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.BookType
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackUiMounts
import io.legado.app.model.ReadBook
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.ReadMenu
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.main.MainActivity
import io.legado.app.ui.main.explore.ExploreFragment
import io.legado.app.utils.defaultSharedPreferences
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackEntryPoint
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 声明式 UI 挂载的界面侧验收(以 mock 包为准, 不依赖任何真实平台):
 * * 扩展页面列表: 装上即现(声明了 ui.pages), 卸载即撤(注册快照驱动);
 * * 表单页模板: schema 自描述渲染 + 提交调包命令(结果经包 KV 回读验证);
 * * 发现页栏位: 声明式挂载 + 条目点击打开扩展页面, 卸载后栏位收起;
 * * 阅读菜单动态区: 包按钮装上即现, 点击经 PackRef 准入执行命令, 卸载即撤。
 *
 * 未安装任何扩展包时各挂载面不出现动态 UI(兼容铁律)。
 */
@RunWith(AndroidJUnit4::class)
class PackUiMountsUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = context.defaultSharedPreferences
    private val id = UUID.randomUUID().toString()
    private val directory = File(context.cacheDir, "pack-ui-mounts-$id")
    private val packId = PackId.require("uitest.ui")
    private val slowPackId = PackId.require("uitest.slow")
    private val savedPrefs = mapOf(
        PreferKey.showDiscovery to preferences.all[PreferKey.showDiscovery],
        PreferKey.defaultHomePage to preferences.all[PreferKey.defaultHomePage],
        PreferKey.clickActionMC to preferences.all[PreferKey.clickActionMC],
    )
    private val savedLocal = mapOf(
        "readHelpVersion" to LocalConfig.all["readHelpVersion"],
        "readMenuHelpVersion" to LocalConfig.all["readMenuHelpVersion"],
        "privacyPolicyOk" to LocalConfig.all["privacyPolicyOk"],
        "password" to LocalConfig.all["password"],
        // LocalConfig.versionCode 的 getter 对缺失的 appVersionCode 返回 0
        // (LocalConfig.kt:74-75), setter 却总会写入该键(LocalConfig.kt:76-78):
        // 只保存读出的值, 原本没有该键的设备会在 teardown 被写回 appVersionCode=0。
        // 因此保存原始的 all[key](缺失即 null), 按原存在性还原。
        "appVersionCode" to LocalConfig.all["appVersionCode"],
    )

    private val bookSource = BookSource(
        bookSourceUrl = "https://packui.invalid/$id",
        bookSourceName = "Pack UI fixture",
        lastUpdateTime = 12345L,
    )
    private val book = Book(
        bookUrl = "https://packui.invalid/book/$id",
        tocUrl = "https://packui.invalid/book/$id/toc",
        origin = bookSource.bookSourceUrl,
        name = "Pack UI $id",
        author = "Fixture",
        type = BookType.text,
        totalChapterNum = 1,
        canUpdate = false,
    ).apply { setPageAnim(PageAnim.noAnim); setUseReplaceRule(false) }
    private val chapter = BookChapter(
        bookUrl = book.bookUrl,
        url = "${book.bookUrl}/0",
        index = 0,
        title = "Chapter 1",
        baseUrl = book.bookUrl,
    )

    @Before
    fun setUp() {
        // 测试顺序无关: 上一次运行/上一个用例失败可能留下界面、已装包或失败导入的
        // 暂存骨架, 先全部清干净(界面 / uitest.ui / uitest.slow)。
        finishLingeringTestActivities()
        PackTestState.uninstall(packId.value, slowPackId.value)
        directory.mkdirs()
        preferences.edit()
            .putBoolean(PreferKey.showDiscovery, true)
            .putString(PreferKey.defaultHomePage, "explore")
            .putInt(PreferKey.clickActionMC, 0)
            .commit()
        LocalConfig.edit()
            .putInt("readHelpVersion", 1)
            .putInt("readMenuHelpVersion", 1)
            .commit()
        // MainActivity 首启链(隐私协议 → 版本帮助 → 本地密码)各弹一个抢焦点的
        // 对话框。Espresso 的 RootViewPicker 在多根时优先返回 dialog 根
        // (espresso-core RootViewPicker.getRootFromMultipleRoots), onView 便只在
        // 对话框窗口里找视图, 主窗口里已挂载的栏位因此报 NoMatchingViewException
        // (2026-11-29 门禁实况: 密码对话框抢焦点导致栏位断言失败)。把三项首启
        // 状态按"已处理"归一属测试夹具, 与上面的 readHelpVersion 同性质, 不改产品行为。
        LocalConfig.privacyPolicyOk = true
        LocalConfig.versionCode = AppConst.appInfo.versionCode
        LocalConfig.password = ""
        appDb.bookSourceDao.insert(bookSource)
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(chapter)
        BookHelp.saveText(book, chapter, "Pack UI mount test content.")
    }

    @After
    fun tearDown() {
        try {
            // 兜底清理界面: 失败路径若在 withMainScenario 的 finally 之前被
            // 进程内异常/超时打断, 主界面或条目点击打开的扩展页面仍可能存活。
            // 先结束它们, 让 onPause/onStop 在数据与偏好恢复之前落定。
            finishLingeringTestActivities()
            // 阅读记录经 globalExecutor(单线程)异步落库; 先排空该队列再删记录,
            // 否则迟到的 insert 会越过 teardown 把阅读历史留给后续无关测试。
            ReadBook.executor.submit {}.get(30, TimeUnit.SECONDS)
            // 阅读页按 enableReadRecord 默认值(true)写阅读记录, 正文落在下载缓存:
            // 本用例真的读过这段正文, 一并撤销, 避免把阅读历史/章节文件留给
            // 后续无关测试。先删书籍缓存目录再删数据库行(目录名依赖 book)。
            BookHelp.clearCache(book)
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
            appDb.bookSourceDao.delete(bookSource.bookSourceUrl)
            appDb.readRecordDao.deleteByBook(book.name, book.author)
        } finally {
            try {
                // 逐键按原值/原缺失还原: 不存在的键要 remove, 不能写入与真实默认值
                // 不同的兜底值(如 AppConfig.clickActionMC 默认 0, 旧夹具兜底写 1),
                // 否则干净的设备会被测试改出一条本不存在的偏好。
                val editor = preferences.edit()
                when (val savedShowDiscovery = savedPrefs[PreferKey.showDiscovery]) {
                    is Boolean -> editor.putBoolean(PreferKey.showDiscovery, savedShowDiscovery)
                    else -> editor.remove(PreferKey.showDiscovery)
                }
                when (val savedHomePage = savedPrefs[PreferKey.defaultHomePage]) {
                    is String -> editor.putString(PreferKey.defaultHomePage, savedHomePage)
                    else -> editor.remove(PreferKey.defaultHomePage)
                }
                when (val savedClickAction = savedPrefs[PreferKey.clickActionMC]) {
                    is Int -> editor.putInt(PreferKey.clickActionMC, savedClickAction)
                    else -> editor.remove(PreferKey.clickActionMC)
                }
                editor.commit()
                LocalConfig.edit().apply {
                    when (val savedReadHelp = savedLocal["readHelpVersion"]) {
                        is Int -> putInt("readHelpVersion", savedReadHelp)
                        else -> remove("readHelpVersion")
                    }
                    when (val savedMenuHelp = savedLocal["readMenuHelpVersion"]) {
                        is Int -> putInt("readMenuHelpVersion", savedMenuHelp)
                        else -> remove("readMenuHelpVersion")
                    }
                    when (val savedPrivacy = savedLocal["privacyPolicyOk"]) {
                        is Boolean -> putBoolean("privacyPolicyOk", savedPrivacy)
                        else -> remove("privacyPolicyOk")
                    }
                    when (val savedPassword = savedLocal["password"]) {
                        is String -> putString("password", savedPassword)
                        else -> remove("password")
                    }
                    // versionCode 必须按"键原本是否存在"还原, 不能按 getter 的兜底值:
                    // LocalConfig.versionCode 对缺失键返回 0, 但 setter 无条件写键
                    // (LocalConfig.kt:74-78); 若按值恢复, 原本没有 appVersionCode 的
                    // 设备会被留下一条本不存在的 appVersionCode=0。
                    when (val savedVersion = savedLocal["appVersionCode"]) {
                        is Long -> putLong("appVersionCode", savedVersion)
                        is Int -> putInt("appVersionCode", savedVersion)
                        else -> remove("appVersionCode")
                    }
                }.commit()
            } finally {
                // 无论上面的数据/偏好恢复是否失败, 都必须撤销本用例注册的 mock 包
                // 与失败导入的暂存骨架: 残留的 files/packs/<id> 会让后续无关测试
                // 继续走进包管理器路径(2026-11-30 基线判别的污染链)。
                // uninstall 同时撤下 UI 挂载(注册快照原子更新)。
                PackTestState.uninstall(packId.value, slowPackId.value)
                directory.deleteRecursively()
            }
        }
    }

    private val packManifestJson = """
        {
          "schemaVersion": 1,
          "id": "uitest.ui",
          "name": "UI Mount Pack",
          "version": "1.0.0",
          "versionCode": 1,
          "packLib": ">=1.0.0 <2.0.0",
          "capabilities": ["UI", "KV"],
          "components": [{"id": "main", "type": "js", "entry": "main.js"}],
          "commands": [
            {"name": "menu_button", "component": "main"},
            {"name": "explore_bar", "component": "main"},
            {"name": "form_page", "component": "main"}
          ],
          "ui": {
            "buttons": [{"id": "menu", "title": "UI Test Button", "command": "menu_button"}],
            "bars": [{"id": "bar", "title": "UI Test Bar", "command": "explore_bar"}],
            "pages": [{"id": "form", "title": "UI Test Form", "command": "form_page"}]
          }
        }
    """.trimIndent()

    private val packMainJs = """
        globalThis.__packExports = {
            menu_button: function (arg) {
                __packApi.kvPut("menuClicked", "yes");
                return { message: "menu button ok" };
            },
            explore_bar: function (arg) {
                return { entries: [{ title: "UI Test Entry", page: "form" }] };
            },
            form_page: function (arg) {
                if (arg && arg.action === "submit") {
                    __packApi.kvPut("lastSubmit", String(arg.values.keyword));
                    return { message: "ok" };
                }
                var last = __packApi.kvGet("lastSubmit");
                return {
                    fields: [{
                        name: "keyword",
                        label: "Keyword",
                        type: "text",
                        value: last == null ? "abc" : last,
                        required: true
                    }],
                    submitLabel: "menu " + __packApi.kvGet("menuClicked")
                };
            }
        };
    """.trimIndent() + "\n"

    private fun writePackFile(): File {
        return writePackZip("uitest-ui-$id.zip", packManifestJson, packMainJs)
    }

    private fun writePackZip(fileName: String, manifestJson: String, mainJs: String): File {
        val file = File(directory, fileName)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifestJson.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(mainJs.toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun importPack() {
        importPackFile(writePackFile())
    }

    private fun importPackFile(file: File) {
        runBlocking {
            val preview = PackHost.manager.prepareImport(
                file.inputStream(),
                PackImportHint(fileName = file.name),
            )
            PackHost.manager.commitImport(
                preview.token,
                PackGrant(permissionHash = preview.permissionHash),
            )
        }
    }

    private fun uninstallPack() {
        runBlocking { PackHost.manager.uninstall(packId) }
    }

    /**
     * 第二个 mock 包: 只声明一个发现页栏, `set_slow` 打开后 slow_bar 在
     * 命令线程上忙等 6 秒(低于宿主 10 秒默认超时), 用于验证卸载其他包时
     * 旧栏撤销不等待该栏取数。
     */
    private val slowPackManifestJson = """
        {
          "schemaVersion": 1,
          "id": "uitest.slow",
          "name": "Slow Bar Pack",
          "version": "1.0.0",
          "versionCode": 1,
          "packLib": ">=1.0.0 <2.0.0",
          "capabilities": ["UI", "KV"],
          "components": [{"id": "main", "type": "js", "entry": "main.js"}],
          "commands": [
            {"name": "slow_bar", "component": "main"},
            {"name": "set_slow", "component": "main"}
          ],
          "ui": {
            "bars": [{"id": "slowbar", "title": "Slow Test Bar", "command": "slow_bar"}]
          }
        }
    """.trimIndent()

    private val slowPackMainJs = """
        globalThis.__packExports = {
            set_slow: function (arg) {
                __packApi.kvPut("slow", arg && arg.slow === true ? "yes" : "no");
                return { message: "ok" };
            },
            slow_bar: function (arg) {
                if (__packApi.kvGet("slow") === "yes") {
                    var end = Date.now() + 6000;
                    while (Date.now() < end) {}
                    return { entries: [{ title: "Slow Entry V2", page: "form" }] };
                }
                return { entries: [{ title: "Slow Entry V1", page: "form" }] };
            }
        };
    """.trimIndent() + "\n"

    private fun importSlowPack() {
        importPackFile(
            writePackZip("uitest-slow-$id.zip", slowPackManifestJson, slowPackMainJs)
        )
    }

    private fun uninstallSlowPack() {
        runBlocking { PackHost.manager.uninstall(slowPackId) }
    }

    /** 以宿主身份调用慢栏包的命令(带当前快照 PackRef 准入)。 */
    private fun invokeSlowPackCommand(command: String, argJson: String = "{}"): Boolean {
        val result = runBlocking {
            val entry = PackHost.uiRegistry.snapshot().byPack(slowPackId).firstOrNull()
                ?: return@runBlocking null
            PackHost.manager.invokeBlocking(
                PackInvocation(
                    expectedRef = entry.ref,
                    entry = PackEntryPoint.DirectCommand(command),
                    argJson = argJson,
                    caller = PackCaller.Host,
                )
            )
        } ?: return false
        return !result.isError
    }

    /** 发现页栏容器内的可见文本判定(轮询用, 不经过 Espresso 的一次性断言)。 */
    private fun exploreBarTextVisible(scenario: ActivityScenario<MainActivity>, text: String): Boolean {
        var visible = false
        scenario.onActivity { activity ->
            val root = discoverFragment(activity)?.requireView()
                ?.findViewById<View>(R.id.ll_pack_bars)
            visible = root != null && containsVisibleText(root, text)
        }
        return visible
    }

    private fun containsVisibleText(view: View, text: String): Boolean {
        if (view is TextView && view.isShown && view.text.toString() == text) return true
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                if (containsVisibleText(view.getChildAt(index), text)) return true
            }
        }
        return false
    }

    /** 从当前快照取渲染时的挂载编码(与产品入口一致, 携带 PackRef)。 */
    private fun mountRefExtra(packIdValue: String, uiId: String): String =
        PackUiMounts.encodeMountRef(
            PackUiMounts.findMount(packIdValue, uiId)
                ?: error("挂载点 $packIdValue/$uiId 不在当前注册快照")
        )


    @Test(timeout = 180_000)
    fun pagesListShowsDeclaredPagesOnlyWhileInstalled() {
        // 未装任何扩展包: 扩展页面列表为空态
        ActivityScenario.launch<PackPagesActivity>(
            Intent(context, PackPagesActivity::class.java)
        ).use { scenario ->
            awaitPackListLoaded(scenario) { it == 0 }
            onView(withId(R.id.ll_empty)).check(matches(isDisplayed()))
            onView(withText("UI Test Form")).check(doesNotExist())
        }
        importPack()
        // 装上即现: 声明了 ui.pages 的包出现在列表中
        ActivityScenario.launch<PackPagesActivity>(
            Intent(context, PackPagesActivity::class.java)
        ).use { scenario ->
            awaitPackListLoaded(scenario) { it > 0 }
            onView(withText("UI Test Form")).check(matches(isDisplayed()))
            screenshot("pack-pages-list-mounted")
            // 卸载即撤: 保持同一前台列表, 注册快照监听把它刷回空态,
            // 不重新打开页面; 异步刷新由代次/快照版本校验防止旧行写回
            uninstallPack()
            awaitPackListLoaded(scenario) { it == 0 }
            await("卸载后前台列表旧行撤下") {
                !packPageTextVisible(scenario, "UI Test Form")
            }
            onView(withId(R.id.ll_empty)).check(matches(isDisplayed()))
        }
    }

    @Test(timeout = 180_000)
    fun formPageRendersSchemaAndSubmitsThroughPackCommand() {
        importPack()
        // 列表点击进入表单页: manifest 声明字段 → 框架渲染 schema
        ActivityScenario.launch<PackPagesActivity>(
            Intent(context, PackPagesActivity::class.java)
        ).use { scenario ->
            awaitPackListLoaded(scenario) { it > 0 }
            onView(withText("UI Test Form")).perform(click())
            await("表单页打开") { currentActivity() is PackFormPageActivity }
            await("表单 schema 渲染完成") { activityFieldText() == "abc" }
            onView(withId(R.id.et_field)).check(matches(withText("abc")))
            screenshot("pack-form-page-schema")
            // 关闭扩展页面, 避免残留实例影响后续断言
            pressBack()
            await("回到扩展页面列表") { currentActivity() is PackPagesActivity }
        }
        // 提交调包命令: 值写入包 KV, 重新打开页面时作为初始值回显
        ActivityScenario.launch<PackFormPageActivity>(
            Intent(context, PackFormPageActivity::class.java)
                .putExtra(PackPagesActivity.EXTRA_MOUNT_REF, mountRefExtra("uitest.ui", "form"))
        ).use {
            await("表单 schema 渲染完成") { activityFieldText() == "abc" }
            onView(withId(R.id.et_field)).perform(replaceText("hello"))
            onView(withId(R.id.tv_submit)).perform(click())
            await("提交调用完成(按钮恢复可用)") { submitEnabled() }
        }
        ActivityScenario.launch<PackFormPageActivity>(
            Intent(context, PackFormPageActivity::class.java)
                .putExtra(PackPagesActivity.EXTRA_MOUNT_REF, mountRefExtra("uitest.ui", "form"))
        ).use {
            await("包命令记录的提交值作为初始值回显") { activityFieldText() == "hello" }
            onView(withId(R.id.et_field)).check(matches(withText("hello")))
            screenshot("pack-form-page-submitted")
        }
    }

    @Test(timeout = 180_000)
    fun formPageWithdrawsImmediatelyWhileShownOnBackgroundUninstall() {
        importPack()
        // 前台保持打开的表单页: 卸载不经 onResume, 注册快照监听必须即时撤销
        ActivityScenario.launch<PackFormPageActivity>(
            Intent(context, PackFormPageActivity::class.java)
                .putExtra(PackPagesActivity.EXTRA_MOUNT_REF, mountRefExtra("uitest.ui", "form"))
        ).use {
            await("表单 schema 渲染完成") { activityFieldText() == "abc" }
            uninstallPack()
            await("后台卸载后前台表单页即时结束") {
                currentActivity() !is PackFormPageActivity
            }
        }
    }

    @Test(timeout = 240_000)
    fun exploreBarMountsOnAccessAndWithdrawsOnUninstall() {
        // 无包时发现页不渲染任何动态栏(兼容铁律)
        withMainScenario { scenario ->
            awaitDiscover(scenario)
            scenario.onActivity { activity ->
                val fragment = discoverFragment(activity)
                assertNotNull(fragment)
                assertFalse(
                    "无包时栏位容器应保持收起",
                    fragment!!.requireView().findViewById<View>(R.id.ll_pack_bars).isVisible
                )
            }
        }
        importPack()
        // 装上即现: 栏位挂载, 条目数据来自包命令
        withMainScenario { scenario ->
            awaitDiscover(scenario)
            await("发现页栏位出现") { discoverBarVisible(scenario) }
            onView(withText("UI Test Bar")).check(matches(isDisplayed()))
            onView(withText("UI Test Entry")).check(matches(isDisplayed()))
            screenshot("pack-explore-bar-mounted")
            // 条目点击打开同包声明的扩展页面
            onView(withText("UI Test Entry")).perform(click())
            await("扩展页面打开") { currentActivity() is PackFormPageActivity }
            await("表单 schema 渲染完成") { activityFieldText() == "abc" }
            // 关闭扩展页面回到发现页, 避免残留实例影响后续断言
            pressBack()
            await("回到发现页") { currentActivity() is MainActivity }
        }
        // 卸载即撤: 重新进入发现页, 栏位随注册快照收起
        uninstallPack()
        withMainScenario { scenario ->
            awaitDiscover(scenario)
            await("卸载后栏位收起") {
                var hidden = false
                scenario.onActivity { activity ->
                    hidden = discoverFragment(activity)?.requireView()
                        ?.findViewById<View>(R.id.ll_pack_bars)?.isVisible == false
                }
                hidden
            }
            onView(withText("UI Test Entry")).check(doesNotExist())
        }
    }

    @Test(timeout = 240_000)
    fun exploreBarWithdrawsImmediatelyWhileAnotherBarCommandIsSlow() {
        importPack()
        importSlowPack()
        // 包 KV 可能在重装后保留: 先显式关闭慢模式, 保证首轮两栏都快速渲染
        assertTrue("慢栏开关应可关闭", invokeSlowPackCommand("set_slow", """{"slow":false}"""))
        val scenario = ActivityScenario.launch<MainActivity>(MainActivity::class.java)
        try {
            awaitDiscover(scenario)
            await("两栏都渲染完成") {
                exploreBarTextVisible(scenario, "UI Test Entry") &&
                    exploreBarTextVisible(scenario, "Slow Entry V1")
            }
            // 让仍有效的慢栏在下一次刷新中阻塞 6 秒(低于宿主 10 秒默认超时)
            assertTrue("慢栏开关应可打开", invokeSlowPackCommand("set_slow", """{"slow":true}"""))
            uninstallPack()
            // 卸载 A: 保持前台, A 栏立即撤下, 同时 B 仍显示刷新前的 V1;
            // 若撤销与取数耦合, A 会等到 B 的 6 秒命令返回后才消失
            await("A 栏在慢栏命令返回前撤下") {
                !exploreBarTextVisible(scenario, "UI Test Entry") &&
                    exploreBarTextVisible(scenario, "Slow Entry V1")
            }
            screenshot("pack-explore-bar-withdraw-before-slow-bar")
            // B 的慢命令返回后才更新为 V2, 期间 A 不会因旧列表回填而重新出现
            await("慢栏刷新完成") { exploreBarTextVisible(scenario, "Slow Entry V2") }
            assertFalse("已卸载的栏不得被旧刷新写回", exploreBarTextVisible(scenario, "UI Test Entry"))
        } finally {
            scenario.close()
            uninstallSlowPack()
        }
    }

    @Test(timeout = 240_000)
    fun readerOverflowShowsPackButtonAndClickInvokesTheCommand() {
        importPack()
        ActivityScenario.launch<ReadBookActivity>(
            Intent(context, ReadBookActivity::class.java)
                .putExtra("bookUrl", book.bookUrl)
                .putExtra("inBookshelf", true)
        ).use { scenario ->
            awaitReader(scenario)
            openOverflow(scenario)
            // 装上即现: 动态扩展区出现包按钮, 内置项(全部功能入口)不受影响
            onView(withText("UI Test Button")).inRoot(isPlatformPopup())
                .check(matches(isDisplayed()))
            onView(withText(context.getString(R.string.reader_menu_all_features)))
                .inRoot(isPlatformPopup())
                .check(matches(isDisplayed()))
            screenshot("pack-reader-button-mounted")
            // 点击经 PackRef 直调包命令
            onView(withText("UI Test Button")).inRoot(isPlatformPopup()).perform(click())
            await("包命令执行完成") { packKvRecordsMenuClick() }
            // 卸载即撤: 再次弹出不再包含包按钮
            uninstallPack()
            openOverflow(scenario)
            onView(withText("UI Test Button")).inRoot(isPlatformPopup())
                .check(doesNotExist())
        }
    }

    /**
     * 阅读按钮命令执行的落点: 以宿主身份调 form_page schema,
     * 其 submitLabel 读取包 KV 里的 menuClicked 标记。
     */
    private fun packKvRecordsMenuClick(): Boolean {
        val result = runBlocking {
            val entry = PackHost.uiRegistry.snapshot().find(packId, "form")
                ?: return@runBlocking null
            PackHost.manager.invokeBlocking(
                PackInvocation(
                    expectedRef = entry.ref,
                    entry = PackEntryPoint.DirectCommand("form_page"),
                    argJson = """{"action":"schema"}""",
                    caller = PackCaller.Host,
                )
            )
        } ?: return false
        return result.dataJson?.contains("menu yes") == true
    }

    /** 扩展页面列表里的可见文本判定(轮询用, 不经过 Espresso 的一次性断言)。 */
    private fun packPageTextVisible(
        scenario: ActivityScenario<PackPagesActivity>,
        text: String,
    ): Boolean {
        var visible = false
        scenario.onActivity { activity ->
            val root = activity.findViewById<View>(R.id.recycler_view)
            visible = root != null && containsVisibleText(root, text)
        }
        return visible
    }

    private fun awaitPackListLoaded(
        scenario: ActivityScenario<PackPagesActivity>,
        countCheck: (Int) -> Boolean,
    ) {
        await("扩展页面列表加载完成") {
            var ok = false
            scenario.onActivity { activity ->
                val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter
                ok = countCheck(adapter?.itemCount ?: 0)
            }
            ok
        }
    }

    private fun awaitDiscover(scenario: ActivityScenario<MainActivity>) {
        await("发现页就绪") {
            var ready = false
            scenario.onActivity { activity ->
                ready = discoverFragment(activity) != null
            }
            ready
        }
    }

    private fun discoverFragment(activity: MainActivity): ExploreFragment? {
        return activity.supportFragmentManager.fragments
            .filterIsInstance<ExploreFragment>()
            .firstOrNull { it.isResumed }
    }

    private fun discoverBarVisible(scenario: ActivityScenario<MainActivity>): Boolean {
        var visible = false
        scenario.onActivity { activity ->
            visible = discoverFragment(activity)?.requireView()
                ?.findViewById<View>(R.id.ll_pack_bars)?.isVisible == true
        }
        return visible
    }

    /**
     * 启动 MainActivity 场景, 并在任意失败路径上结束本用例打开的界面。
     *
     * 原实现只在正常路径调用 close(): 任一 await / Espresso 断言 / 截图抛错都会
     * 跳过关闭, 把活动窗口与挂载监听留给后续测试。条目点击还会由产品代码另起
     * [PackFormPageActivity](没有 ActivityScenario 句柄, 主场景 close() 不会结束
     * 它), 所以 finally 必须先结束子页面, 再关闭主场景。
     */
    private fun withMainScenario(block: (ActivityScenario<MainActivity>) -> Unit) {
        val scenario = ActivityScenario.launch<MainActivity>(MainActivity::class.java)
        try {
            block(scenario)
        } finally {
            try {
                finishPackFormPages()
            } finally {
                scenario.close()
            }
        }
    }

    /** 结束产品代码自建、没有 scenario 句柄的扩展表单页实例。 */
    private fun finishPackFormPages() {
        finishActivities { it is PackFormPageActivity }
    }

    /**
     * 本类可能打开的界面兜底结束(供 @Before/@After 使用): 失败路径上
     * use/close 未执行或子页面仍在前台时, 主界面、扩展页面列表/表单页与
     * 阅读页都可能存活, 必须在用例之间清掉, 避免窗口与监听跨用例延续。
     */
    private fun finishLingeringTestActivities() {
        finishActivities {
            it is MainActivity || it is PackPagesActivity || it is PackFormPageActivity ||
                it is ReadBookActivity
        }
    }

    /**
     * 在主线程结束所有满足条件的活动实例。getActivitiesInStage 只允许主线程
     * 调用, 且按"精确阶段"返回快照, 因此遍历全部 Stage 才能覆盖前台的
     * RESUMED 与开始销毁前的 PAUSED/STOPPED 等阶段。
     */
    private fun finishActivities(predicate: (Activity) -> Boolean) {
        val targets = activitiesMatching(predicate).filter { !it.isFinishing && !it.isDestroyed }
        if (targets.isNotEmpty()) {
            instrumentation.runOnMainSync {
                targets.filter { !it.isFinishing && !it.isDestroyed }
                    .forEach { it.finish() }
            }
        }
        instrumentation.waitForIdleSync()
        // finish() 只是把销毁排入主线程队列; 以生命周期 monitor 的阶段为准,
        // 有界等待目标真正销毁, 不让"已调用 finish"的窗口残留到下一个用例。
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline &&
            activitiesMatching(predicate).any { !it.isDestroyed }
        ) {
            SystemClock.sleep(50)
        }
    }

    private fun activitiesMatching(predicate: (Activity) -> Boolean): List<Activity> {
        var matches = emptyList<Activity>()
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            matches = Stage.values()
                .flatMap { monitor.getActivitiesInStage(it) }
                .distinct()
                .filter(predicate)
        }
        return matches
    }

    private fun currentActivity(): Activity? {
        var resumed: Activity? = null
        // getActivitiesInStage 只允许主线程调用(monitor 内部 checkMainThread),
        // 轮询条件跑在测试线程上, 因此统一转主线程取值。
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .forEach { if (resumed == null) resumed = it }
        }
        return resumed
    }

    private fun activityFieldText(): String? {
        val activity = currentActivity() as? PackFormPageActivity ?: return null
        return activity.findViewById<EditText>(R.id.et_field)?.text?.toString()
    }

    private fun submitEnabled(): Boolean {
        val activity = currentActivity() as? PackFormPageActivity ?: return false
        return activity.findViewById<View>(R.id.tv_submit)?.isEnabled == true
    }

    private fun awaitReader(scenario: ActivityScenario<ReadBookActivity>) {
        await("阅读页就绪") {
            var ok = false
            scenario.onActivity { activity ->
                ok = ReadBook.book?.bookUrl == book.bookUrl && activity.isInitFinish &&
                    !activity.findViewById<ReadView>(R.id.read_view)
                        .curPage.textPage.isMsgPage
            }
            ok
        }
    }

    private fun openOverflow(scenario: ActivityScenario<ReadBookActivity>) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(200)
        var menuVisible = false
        scenario.onActivity { activity ->
            menuVisible = activity.findViewById<ReadMenu>(R.id.read_menu).isVisible
        }
        if (!menuVisible) {
            onView(withId(R.id.read_view)).perform(click())
        }
        await("阅读菜单可见") {
            var visible = false
            scenario.onActivity { activity ->
                visible = activity.findViewById<ReadMenu>(R.id.read_menu).isVisible
            }
            visible
        }
        onView(
            allOf(
                withContentDescription(
                    context.getString(
                        androidx.appcompat.R.string.abc_action_menu_overflow_description
                    )
                ),
                isDisplayed()
            )
        ).perform(click())
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue("扩展包 UI 挂载未达到预期状态: $description", condition())
        instrumentation.waitForIdleSync()
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        instrumentation.uiAutomation.waitForIdle(100, 5000)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.getExternalFilesDir(null), "ui-regression/$name.png").apply {
            parentFile!!.mkdirs()
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        bitmap.recycle()
    }
}
