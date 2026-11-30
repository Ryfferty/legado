package io.legado.app.ui.pack

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.R
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackUiMounts
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 扩展包 WebView 页网络隔离的设备级行为断言(P1: WebSocket 绕过网络隔离的
 * 回归 PoC), 覆盖 `network` 声明的两个方向:
 *
 * * **未声明 network**(`none`): 真实 activity 的 WebView `blockNetworkLoads`
 *   为 true——host 持有 INTERNET 权限时该设置默认 false, 只有模板显式开启才
 *   会阻断; wss/fetch 均被拒, wss 触发 `connect-src@wss://` 违规(WS 受
 *   connect-src 管辖), 包内相对路径子资源仍正常加载。
 * * **声明白名单**(`patterns`): `blockNetworkLoads` 必须为 false(否则白名单
 *   WS 永远建不了连), WS 改由宿主 CSP `connect-src` 约束。探测页的脚本
 *   刻意放在 `<head>` 之前(HTML 解析会隐式建 head 并立即执行), 此时宿主
 *   注入的 meta 尚未出现——白名单外 wss 仍必须触发 connect-src 违规, 证明
 *   生效的是覆盖文档首字节的 **CSP 响应头**, 而不是只能约束其后内容的 meta;
 *   白名单内 wss(127.0.0.1:65533, 无监听, TCP 立即拒绝)不得触发任何 connect-src
 *   违规, 证明白名单确实放行; 两种 WS 都不应进入 OPEN。
 *
 * 违规指令读事件的 `violatedDirective` 字段: Blink
 * `core/events/security_policy_violation_event.idl` 只定义
 * `violatedDirective`/`effectiveDirective`, **不存在 `directive` 属性**;
 * `core/frame/csp/content_security_policy.cc` 的 AllowConnectToSource
 * 走 CSPDirectiveName::ConnectSrc, 事件 init 以 GetDirectiveName 填
 * `violatedDirective`="connect-src"。首版探测脚本误读 `e.directive`
 * (真机上恒为 undefined), 2026-11-29 门禁实跑失败, 之后改为契约字段。
 *
 * 断言在真实 `PackWebPageActivity` + 真实导入的 mock 包上执行, 不依赖
 * 外部网络: 白名单外 WS 在渲染器内被 CSP 拒绝, 不发起连接; 白名单内
 * WS 只连本机 127.0.0.1:65533(无监听, 不做 DNS/TLS 外呼)。
 */
@RunWith(AndroidJUnit4::class)
class PackWebPageNetworkIsolationDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val directory = File(context.cacheDir, "pack-web-net-iso-${UUID.randomUUID()}")
    private val nonePackId = PackId.require("uitest.wsiso")
    private val allowPackId = PackId.require("uitest.wsallow")

    @Before
    fun setUp() {
        directory.mkdirs()
        // 清掉上次失败遗留的测试包, 避免同 id 注册冲突
        uninstallTestPacks()
    }

    @After
    fun tearDown() {
        try {
            uninstallTestPacks()
        } finally {
            directory.deleteRecursively()
        }
    }

    /**
     * 卸载本类两个 mock 包。直接按 id 调 uninstall 而不先过滤 `list()`:
     * 若上一次运行在 prepareImport 之后、commitImport 之前中断, 磁盘上会留下
     * 没有注册记录的 `packs/<id>/.staging/...` 骨架, `list()` 看不到它,
     * 但 uninstall 的 orphan 分支会把目录删掉(见 PackTestState)。
     */
    private fun uninstallTestPacks() {
        PackTestState.uninstall(nonePackId.value, allowPackId.value)
    }

    /** 只声明 UI、不声明 network: 默认禁网必须连 wss 一起挡住。 */
    private val nonePackManifestJson = """
        {
          "schemaVersion": 1,
          "id": "uitest.wsiso",
          "name": "WS Isolation Probe Pack",
          "version": "1.0.0",
          "versionCode": 1,
          "packLib": ">=1.0.0 <2.0.0",
          "capabilities": ["UI"],
          "components": [{"id": "main", "type": "js", "entry": "main.js"}],
          "commands": [{"name": "noop", "component": "main"}],
          "ui": {
            "pages": [{"id": "wsprobe", "title": "WS Probe Page", "path": "page/probe.html"}]
          }
        }
    """.trimIndent()

    /**
     * 声明白名单 network: WS 只能在声明域(127.0.0.1, 本机用于确定性拒绝)上建连。
     * 选 127.0.0.1 而不是域名: 白名单内的探测不会做 DNS 外呼, 端口 65533 无监听
     * 会立即 TCP 拒绝, 测试不依赖外部网络也不受 DNS 超时影响。
     */
    private val allowlistPackManifestJson = """
        {
          "schemaVersion": 1,
          "id": "uitest.wsallow",
          "name": "WS Allowlist Probe Pack",
          "version": "1.0.0",
          "versionCode": 1,
          "packLib": ">=1.0.0 <2.0.0",
          "capabilities": ["UI"],
          "network": {"mode": "patterns", "patterns": ["127.0.0.1"]},
          "components": [{"id": "main", "type": "js", "entry": "main.js"}],
          "commands": [{"name": "noop", "component": "main"}],
          "ui": {
            "pages": [{"id": "wsallow", "title": "WS Allowlist Page", "path": "page/probe.html"}]
          }
        }
    """.trimIndent()

    private val packMainJs = """
        globalThis.__packExports = {
            noop: function (arg) { return {}; }
        };
    """.trimIndent() + "\n"

    /**
     * 未声明 network 的探测页: 先挂 `securitypolicyviolation` 监听, 再尝试
     * wss 连接与 https fetch; 相对路径外链 script 验证包内子资源服务不受禁网影响。
     */
    private val noneProbeHtml = """
        <!DOCTYPE html>
        <html><head><meta charset="utf-8"><title>ws-probe</title></head>
        <body><script>
        window.__probe = { violations: [], ws: 'init', fetch: 'init', rel: 'init' };
        document.addEventListener('securitypolicyviolation', function (e) {
            // violatedDirective 是事件 IDL 的契约字段(无 directive 属性):
            // WS 被拒时 Blink 填 "connect-src", 见类注释的契约论证
            window.__probe.violations.push(e.violatedDirective + '@' + e.blockedURI);
        });
        try {
            var ws = new WebSocket('wss://pack-ws-probe.invalid/');
            window.__probe.ws = 'connecting';
            ws.onopen = function () { window.__probe.ws = 'OPEN'; };
            ws.onerror = function () { if (window.__probe.ws !== 'OPEN') window.__probe.ws = 'error'; };
            ws.onclose = function () { if (window.__probe.ws !== 'OPEN') window.__probe.ws = 'closed'; };
        } catch (err) {
            window.__probe.ws = 'threw';
        }
        fetch('https://pack-ws-probe.invalid/probe').then(
            function () { window.__probe.fetch = 'resolved'; },
            function () { window.__probe.fetch = 'rejected'; }
        );
        </script>
        <script src="rel.js"></script></body></html>
    """.trimIndent() + "\n"

    /**
     * 白名单探测页: **脚本位于 `<head>` 之前**, HTML 解析会隐式创建 head 并
     * 立即执行, 此时宿主注入的 meta CSP 还未被解析——只有 CSP 响应头能拦住
     * 这两次 WS。白名单内(127.0.0.1)不得出现 connect-src 违规, 白名单外
     * (.invalid)必须出现; 两者都不应进入 OPEN。
     */
    private val allowlistProbeHtml = """
        <!DOCTYPE html>
        <html><script>
        window.__probe = { violations: [], allowed: 'init', blocked: 'init', rel: 'init' };
        document.addEventListener('securitypolicyviolation', function (e) {
            window.__probe.violations.push(e.violatedDirective + '@' + e.blockedURI);
        });
        function __track(name, url) {
            try {
                var ws = new WebSocket(url);
                window.__probe[name] = 'connecting';
                ws.onopen = function () { window.__probe[name] = 'OPEN'; };
                ws.onerror = function () { if (window.__probe[name] !== 'OPEN') window.__probe[name] = 'error'; };
                ws.onclose = function () { if (window.__probe[name] !== 'OPEN') window.__probe[name] = 'closed'; };
            } catch (err) {
                window.__probe[name] = 'threw';
            }
        }
        __track('allowed', 'wss://127.0.0.1:65533/');
        __track('blocked', 'wss://pack-ws-probe.invalid/');
        </script><head><meta charset="utf-8"><title>ws-allow-probe</title></head>
        <body><script src="rel.js"></script></body></html>
    """.trimIndent() + "\n"

    private val probeRelJs = "window.__probe.rel = 'LOADED';\n"

    @Test(timeout = 180_000)
    fun webPageWithoutNetworkDeclarationRefusesWebSocket() {
        importPack(nonePackManifestJson, noneProbeHtml, "uitest-wsiso.zip")
        ActivityScenario.launch<PackWebPageActivity>(
            Intent(context, PackWebPageActivity::class.java)
                .putExtra(PackPagesActivity.EXTRA_MOUNT_REF, mountRefExtra(nonePackId, "wsprobe"))
        ).use {
            val webView = awaitWebView()

            // 页面已开始解析(设置与 client 在 loadUrl 之前完成), 再断言设置态:
            // 避免 activity 已 RESUMED 但创建协程尚未应用的竞态
            await("页面探测脚本就绪") { noneProbeState(webView) != null }
            // 设置态断言: 网络层阻断真实生效(host 有 INTERNET 权限时默认 false)
            assertTrue(
                "WebView 网络层阻断未开启(blockNetworkLoads 应为 true)",
                settingsBlockNetworkLoads(webView),
            )

            // 行为断言: 探测脚本完成 wss/fetch 尝试
            await("WebSocket 被拒绝(error/close/threw), 不是 OPEN/connecting") {
                val state = noneProbeState(webView)
                state != null && state.ws in REFUSED_WS_STATES
            }
            val state = requireNotNull(noneProbeState(webView))

            // 宿主 CSP 已注入真实文档(Blink 在 WS 建连前校验 connect-src)
            assertEquals("META_OK", evalJs(webView, NONE_META_PROBE_SCRIPT))
            // wss 尝试触发 connect-src 违规事件: WS 确受 connect-src 管辖
            assertTrue(
                "wss 连接未触发 connect-src 违规(违规列表: ${state.violations})",
                state.violations.any { it.startsWith("connect-src@wss://") },
            )
            // WS 从未建立, fetch 同样被拒绝
            assertTrue("WebSocket 不应进入 OPEN 状态", state.ws != "OPEN")
            assertEquals("fetch 应被拒绝", "rejected", state.fetch)
            // 包内相对路径子资源仍正常加载(禁网不破坏包内文件服务)
            await("包内子资源加载完成") {
                noneProbeState(webView)?.rel == "LOADED"
            }
        }
    }

    @Test(timeout = 180_000)
    fun webPageWithAllowlistOnlyOpensDeclaredHostsToWebSocket() {
        importPack(allowlistPackManifestJson, allowlistProbeHtml, "uitest-wsallow.zip")
        ActivityScenario.launch<PackWebPageActivity>(
            Intent(context, PackWebPageActivity::class.java)
                .putExtra(
                    PackPagesActivity.EXTRA_MOUNT_REF,
                    mountRefExtra(allowPackId, "wsallow"),
                )
        ).use {
            val webView = awaitWebView()

            // 页面已开始解析后再断言设置态(同上, 规避 activity RESUMED 早于协程)
            await("白名单页面探测脚本就绪") { allowlistProbeState(webView) != null }
            // 白名单页面必须放行网络层, 否则白名单 WS 无法建连
            assertFalse(
                "声明 network 的页面不应在网络层全禁(blockNetworkLoads 应为 false)",
                settingsBlockNetworkLoads(webView),
            )

            await("白名单外 WebSocket 被拒绝(error/close/threw)") {
                val state = allowlistProbeState(webView)
                state != null && state.blocked in REFUSED_WS_STATES
            }
            // 等违规事件队列排空(两个 WS 的违规按产生顺序派发)
            instrumentation.waitForIdleSync()
            SystemClock.sleep(300)
            val state = requireNotNull(allowlistProbeState(webView))

            // 宿主 CSP 已按声明域下发(meta 是第二层; 响应头由下一步行为断言证明)
            assertEquals("META_WSS_OK", evalJs(webView, ALLOWLIST_META_PROBE_SCRIPT))
            // 白名单外 wss 触发 connect-src 违规
            assertTrue(
                "白名单外 wss 未触发 connect-src 违规(违规列表: ${state.violations})",
                state.violations.any {
                    it.startsWith("connect-src@wss://pack-ws-probe.invalid")
                },
            )
            // 白名单内 wss 不得被 CSP 拒绝: 它只会在 127.0.0.1:65533 上 TCP 被拒
            assertTrue(
                "白名单内 wss 不应触发 connect-src 违规(违规列表: ${state.violations})",
                state.violations.none { it.contains("127.0.0.1") },
            )
            assertTrue("白名单内 WebSocket 不应进入 OPEN", state.allowed != "OPEN")
            assertTrue("白名单外 WebSocket 不应进入 OPEN", state.blocked != "OPEN")
            // 包内相对路径子资源仍正常加载
            await("包内子资源加载完成") {
                allowlistProbeState(webView)?.rel == "LOADED"
            }
        }
    }

    private data class NoneProbeState(
        val ws: String,
        val fetch: String,
        val rel: String,
        val violations: List<String>,
    )

    private data class AllowlistProbeState(
        val allowed: String,
        val blocked: String,
        val rel: String,
        val violations: List<String>,
    )

    private fun noneProbeState(webView: WebView): NoneProbeState? {
        val raw = evalJs(webView, NONE_PROBE_RESULT_SCRIPT)
        if (raw == "null" || raw == "PENDING") return null
        val parts = raw.split("|", limit = 4)
        if (parts.size != 4) return null
        return NoneProbeState(
            ws = parts[0],
            fetch = parts[1],
            rel = parts[2],
            violations = parts[3].split(",").filter { it.isNotBlank() },
        )
    }

    private fun allowlistProbeState(webView: WebView): AllowlistProbeState? {
        val raw = evalJs(webView, ALLOWLIST_PROBE_RESULT_SCRIPT)
        if (raw == "null" || raw == "PENDING") return null
        val parts = raw.split("|", limit = 4)
        if (parts.size != 4) return null
        return AllowlistProbeState(
            allowed = parts[0],
            blocked = parts[1],
            rel = parts[2],
            violations = parts[3].split(",").filter { it.isNotBlank() },
        )
    }

    private fun importPack(manifestJson: String, pageHtml: String, fileName: String) {
        val file = File(directory, fileName)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifestJson.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(packMainJs.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("page/probe.html"))
            zip.write(pageHtml.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("page/rel.js"))
            zip.write(probeRelJs.toByteArray())
            zip.closeEntry()
        }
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

    /** 与产品入口一致: 以当前注册快照的 PackRef 编码打开页面。 */
    private fun mountRefExtra(packId: PackId, uiId: String): String = PackUiMounts.encodeMountRef(
        PackUiMounts.findMount(packId.value, uiId)
            ?: error("挂载点 ${packId.value}/$uiId 不在当前注册快照")
    )

    private fun awaitWebView(): WebView {
        var found: WebView? = null
        await("WebView 页打开") {
            found = (currentActivity() as? PackWebPageActivity)
                ?.findViewById<WebView>(R.id.web_view)
            found != null
        }
        return requireNotNull(found)
    }

    private fun settingsBlockNetworkLoads(webView: WebView): Boolean {
        var blocked = false
        instrumentation.runOnMainSync { blocked = webView.settings.blockNetworkLoads }
        return blocked
    }

    private fun evalJs(webView: WebView, script: String): String {
        var value: String? = null
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) { result ->
                value = result
                latch.countDown()
            }
        }
        assertTrue("evaluateJavascript 未回调", latch.await(10, TimeUnit.SECONDS))
        // evaluateJavascript 以 JSON 字符串字面量回传: 去掉包裹引号
        return value?.removeSurrounding("\"") ?: "null"
    }

    private fun currentActivity(): Activity? {
        var resumed: Activity? = null
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .forEach { if (resumed == null) resumed = it }
        }
        return resumed
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20000
        while (!condition() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        assertTrue("扩展包 WebView 页隔离未达到预期状态: $description", condition())
        instrumentation.waitForIdleSync()
    }

    private companion object {

        /** WS 被拒绝的全部可观察终态(error/close 事件或同步抛错)。 */
        private val REFUSED_WS_STATES = setOf("error", "closed", "threw")

        /** 未声明 network 的探测状态: ws|fetch|子资源|违规明细(逗号分隔)。 */
        private const val NONE_PROBE_RESULT_SCRIPT = """
            (function(){
                var p = window.__probe;
                if (!p) return 'PENDING';
                return p.ws + '|' + p.fetch + '|' + p.rel + '|' + p.violations.join(',');
            })()
        """

        /** 白名单探测状态: allowed|blocked|子资源|违规明细(逗号分隔)。 */
        private const val ALLOWLIST_PROBE_RESULT_SCRIPT = """
            (function(){
                var p = window.__probe;
                if (!p) return 'PENDING';
                return p.allowed + '|' + p.blocked + '|' + p.rel + '|' + p.violations.join(',');
            })()
        """

        /** 未声明 network 时宿主注入的 CSP meta 是否存在于真实文档。 */
        private const val NONE_META_PROBE_SCRIPT = """
            (function(){
                var ms = document.getElementsByTagName('meta');
                for (var i = 0; i < ms.length; i++) {
                    var he = ms[i].getAttribute('http-equiv') || '';
                    if (he.toLowerCase() === 'content-security-policy') {
                        var c = ms[i].getAttribute('content') || '';
                        return c.indexOf('connect-src') >= 0 && c.indexOf('none') >= 0
                            ? 'META_OK' : 'META_OTHER';
                    }
                }
                return 'META_ABSENT';
            })()
        """

        /** 白名单页面 meta 必须携带声明域(ws/wss)而不是 connect-src 'none'。 */
        private const val ALLOWLIST_META_PROBE_SCRIPT = """
            (function(){
                var ms = document.getElementsByTagName('meta');
                for (var i = 0; i < ms.length; i++) {
                    var he = ms[i].getAttribute('http-equiv') || '';
                    if (he.toLowerCase() === 'content-security-policy') {
                        var c = ms[i].getAttribute('content') || '';
                        var allowed = c.indexOf('wss://127.0.0.1:*') >= 0;
                        var none = c.indexOf("connect-src 'none'") >= 0;
                        return allowed && !none ? 'META_WSS_OK' : 'META_BAD:' + c;
                    }
                }
                return 'META_ABSENT';
            })()
        """
    }
}