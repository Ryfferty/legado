package io.legado.app.ui.pack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 界面侧挂载的源码契约: 三条挂载路径(阅读菜单动态区/发现页栏位/设置页
 * 扩展页面入口)与页面两模板的接线点必须存在; 未声明挂载时这些路径不渲染
 * 任何内容(由 PackUiMounts 快照驱动, 见 PackUiMountsParseTest 与设备测试)。
 * 首访一律经 PackUiMounts.awaitSnapshot 的无包快速路径, 宿主界面不直接
 * 触碰 PackHost.manager(无包时不构造 manager 的行为见
 * PackUiMountsNoPackFastPathTest)。
 */
class PackUiMountsContractTest {

    @Test
    fun settingsExposeThePackPagesEntryAndRouteItToTheList() {
        val preference = read("src/main/res/xml/pref_config_other.xml")
        assertTrue(preference.contains("android:key=\"packPages\""))
        assertTrue(preference.contains("@string/pack_pages_entry_title"))
        assertTrue(preference.contains("@string/pack_pages_entry_summary"))

        val fragment = read("src/main/java/io/legado/app/ui/config/OtherConfigFragment.kt")
        assertTrue(fragment.contains("KEY_PACK_PAGES"))
        assertTrue(fragment.contains("startActivity<PackPagesActivity>"))
    }

    @Test
    fun readerOverflowAppendsTheDynamicPackSectionFromTheSnapshot() {
        val source = read("src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt")
        assertTrue(source.contains("PackUiMounts.readerButtons()"))
        assertTrue(source.contains("ACTION_READER_PACK_PREFIX"))
        assertTrue(source.contains("invokeReaderPackButton"))
        assertTrue(source.contains("PackUiMounts.invokeHostCommand"))
        // 首访同步走 awaitSnapshot 的无包快速路径, 不直接触碰 manager
        assertTrue(source.contains("PackUiMounts.awaitSnapshot()"))
        assertFalse(source.contains("PackHost.manager.list()"))
        // 内置项配置路径不因动态区改动: normalized 仍只认静态 ALL_KEYS
        val config = read("src/main/java/io/legado/app/help/ReaderMenuConfig.kt")
        assertTrue(config.contains("val ALL_KEYS = listOf("))
    }

    @Test
    fun exploreFragmentMountsBarsFromTheSnapshotOnVersionChange() {
        val layout = read("src/main/res/layout/fragment_explore.xml")
        assertTrue(layout.contains("@+id/ll_pack_bars"))
        assertTrue(layout.contains("android:visibility=\"gone\""))

        val fragment = read("src/main/java/io/legado/app/ui/main/explore/ExploreFragment.kt")
        assertTrue(fragment.contains("upPackBarsIfStale"))
        assertTrue(fragment.contains("PackUiMounts.awaitSnapshot()"))
        assertTrue(fragment.contains("PackPagesActivity.open("))
        assertTrue(fragment.contains("parsePackUiBarEntries"))
        // 首刷经 awaitSnapshot 的无包快速路径, 不直接触碰 manager
        assertFalse(fragment.contains("PackHost.manager.list()"))
    }

    @Test
    fun pageTemplatesRouteByManifestDeclaration() {
        val pages = read("src/main/java/io/legado/app/ui/pack/PackPagesActivity.kt")
        assertTrue(pages.contains("PackUiMounts.findMount"))
        assertTrue(pages.contains("startActivity<PackFormPageActivity>"))
        assertTrue(pages.contains("startActivity<PackWebPageActivity>"))

        val form = read("src/main/java/io/legado/app/ui/pack/PackFormPageActivity.kt")
        assertTrue(form.contains("""{"action":"schema"}"""))
        assertTrue(form.contains("parsePackUiFormSchema"))
        assertTrue(form.contains("\"action\""))
        assertTrue(form.contains("\"submit\""))

        val web = read("src/main/java/io/legado/app/ui/pack/PackWebPageActivity.kt")
        assertTrue(web.contains("shouldInterceptRequest"))
        assertTrue(web.contains("allowUniversalAccessFromFileURLs = false"))
        assertTrue(web.contains("MIXED_CONTENT_NEVER_ALLOW"))
        assertTrue(web.contains("revisionRoot"))
    }

    /**
     * WebView 模板的分档网络隔离接线(设置态源码断言; 行为断言见
     * PackPageNetworkIsolationTest 与设备级 PackWebPageNetworkIsolationDeviceTest):
     * * 未声明 network: blockNetworkLoads 网络层全禁(WS 不经拦截回调, 只能
     *   由该开关的 WillInterceptWebSocket 路径拒绝);
     * * 声明 network: 必须放行网络层, WS 由宿主 CSP connect-src 白名单约束,
     *   响应头覆盖 `<head>` 前的早期脚本, HTML 再加 meta 兜底。
     */
    @Test
    fun webPageTemplateBlocksOrWhitelistsNetworkAtTheRightLayers() {
        val web = read("src/main/java/io/legado/app/ui/pack/PackWebPageActivity.kt")
        // 第一层按声明分档: 只有 None 才在网络层全禁; host 有 INTERNET 权限时
        // 该设置默认 false, 必须显式赋值
        assertTrue(web.contains("blockNetworkLoads = networkPolicy is NetworkPolicy.None"))
        assertTrue(web.contains("PackUiMounts.networkPolicy(entry)"))
        assertTrue(web.contains("PackPageNetworkIsolation.cspFor(networkPolicy)"))
        // 第二层: 主文档由宿主自 serve, 响应头 + HTML meta 同时下发 CSP
        assertTrue(web.contains("PackPageNetworkIsolation.CSP_HEADER_NAME"))
        assertTrue(web.contains("PackPageNetworkIsolation.injectCspMeta(bytes, csp)"))
        assertTrue(web.contains("request.isForMainFrame"))
        assertTrue(web.contains("pageNetworkDeclared"))
        // 非 HTML 主文档不得按可执行 MIME 加载(否则绕过 connect-src)
        assertTrue(web.contains("\"text/plain\""))

        val isolation = read("src/main/java/io/legado/app/ui/pack/PackPageNetworkIsolation.kt")
        assertTrue(isolation.contains("""CSP_CONNECT_SRC_NONE = "connect-src 'none'""""))
        assertTrue(isolation.contains("CSP_HEADER_NAME = \"Content-Security-Policy\""))
        assertTrue(isolation.contains("fun cspFor(policy: NetworkPolicy)"))
        assertTrue(isolation.contains("\"ws\""))
        assertTrue(isolation.contains("\"wss\""))
        assertTrue(isolation.contains("frame-src 'none'"))
        assertTrue(isolation.contains("object-src 'none'"))
    }

    @Test
    fun packUiStringsExistInBothLocales() {
        val names = listOf(
            "pack_pages_title", "pack_pages_entry_title", "pack_pages_entry_summary",
            "pack_pages_empty", "pack_page_kind_form", "pack_page_kind_web",
            "pack_page_submit", "pack_page_field_required",
            "pack_page_form_without_command", "pack_page_web_without_path",
            "pack_page_web_navigation_blocked", "pack_ui_mount_missing",
            "pack_ui_bar_entry_invalid",
        )
        names.forEach { name ->
            assertTrue(
                "values/strings_pack.xml missing $name",
                read("src/main/res/values/strings_pack.xml").contains("name=\"$name\""),
            )
            assertTrue(
                "values-zh/strings_pack.xml missing $name",
                read("src/main/res/values-zh/strings_pack.xml").contains("name=\"$name\""),
            )
        }
    }

    private fun read(path: String): String {
        return sequenceOf(File(path), File("app/$path"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?.replace("\r\n", "\n")
            .orEmpty()
    }
}
