package io.legado.app.help.pack

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfig
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.removePref
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.UninstallReport
import io.legado.pack.manager.DefaultPackManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
import splitties.init.appCtx

/**
 * §5.1 第 2 行设备入口：真实宿主适配器（BaseSource.getHeaderMap 的已求值
 * proxy）→ PackSourceBridge → 真实 DefaultPackManager/HostPackManager →
 * 真实 JS runtime → 真实 pack HTTP 原语。
 *
 * 全部 mock 服务仅监听设备 loopback 动态端口，固定响应、有限线程、finally
 * 关闭；不访问外站、不设置任何系统/模拟器 http_proxy。凭证使用哨兵值并
 * 在结构化诊断（含代理出口字段）中扫描零出现。
 *
 * 批八 W5.5-C：本类同时覆盖 §5.4 情景 5 的 pack:// 真代理设备路径——
 * 真实 AnalyzeUrl 构造期头求值出 proxy → 真实 pack:// 路由登记 →
 * PackUrlRouter.dispatch 携带 proxy/dnsIp 快照 → 真实 manager/JS HTTP →
 * 本地 mock 代理（absolute-form）→ 本地 mock 目标，并恢复路由开关。
 *
 * 本类只写并随 assemble 编译；connected 归第二段。
 */
@RunWith(AndroidJUnit4::class)
class PackProxyIntegrationDeviceTest {

    private val packId = PackId.require("uitest.proxy")
    private val sentinelUser = "BATCH8-DEV-USER-31ac"
    private val sentinelPass = "BATCH8-DEV-PASS-77bd"

    private var savedRouteSwitch = false
    private var savedRouteSwitchPresent = false

    private lateinit var origin: DeviceOriginServer
    private lateinit var proxyA: DeviceHttpProxy
    private lateinit var proxyB: DeviceHttpProxy

    @Before
    fun setUp() {
        val preferences = appCtx.defaultSharedPreferences
        savedRouteSwitchPresent = preferences.contains(PreferKey.packUrlRouteEnabled)
        savedRouteSwitch = AppConfig.packUrlRouteEnabled
        uninstallPack()
        origin = DeviceOriginServer()
        proxyA = DeviceHttpProxy()
        proxyB = DeviceHttpProxy()
        importPack()
    }

    @After
    fun tearDown() {
        try {
            uninstallPack()
        } finally {
            try {
                restoreRouteSwitch()
            } finally {
                runCatching { proxyB.close() }
                runCatching { proxyA.close() }
                runCatching { origin.close() }
            }
        }
    }

    @Test(timeout = 120_000)
    fun sourceProxySwitchAndDirectUseTheExpectedTransportWithNoCredentialLeak() {
        val sourceA = BookSource(
            bookSourceUrl = "https://device.example/book-a",
            bookSourceName = "Device A",
        )
        sourceA.header =
            """{"X-Probe":"a","proxy":"http://$sentinelUser:$sentinelPass@127.0.0.1:${proxyA.port}"}"""
        val first = invokeFromSource(sourceA, "req-device-a")
        assertEquals(200, first.getInt("statusCode"))
        assertEquals("device-body", decodeBody(first))
        assertEquals("source A must use proxy A", 1, proxyA.requests.size)
        assertEquals(0, proxyB.requests.size)
        assertEquals(1, origin.requests.size)
        assertEquals(
            "HTTP proxy must receive absolute-form",
            origin.baseUrl + "/device?requestId=req-device-a",
            proxyA.requests.single().target,
        )

        val directSource = BookSource(
            bookSourceUrl = "https://device.example/book-direct",
            bookSourceName = "Device Direct",
        )
        val direct = invokeFromSource(directSource, "req-device-direct")
        assertEquals(200, direct.getInt("statusCode"))
        assertEquals("device-body", decodeBody(direct))
        assertEquals("Direct must not touch proxy A", 1, proxyA.requests.size)
        assertEquals("Direct must not touch proxy B", 0, proxyB.requests.size)
        assertEquals(2, origin.requests.size)

        val sourceB = BookSource(
            bookSourceUrl = "https://device.example/book-b",
            bookSourceName = "Device B",
        )
        sourceB.header = """{"proxy":"http://127.0.0.1:${proxyB.port}"}"""
        val second = invokeFromSource(sourceB, "req-device-b")
        assertEquals(200, second.getInt("statusCode"))
        assertEquals("source B uses proxy B", 1, proxyB.requests.size)
        assertEquals("source B must not reuse proxy A", 1, proxyA.requests.size)
        assertEquals(3, origin.requests.size)

        val diagnostics = structuredDiagnostics()
        assertTrue("HTTP transport events must reach the structured ring", diagnostics.isNotEmpty())
        val proxyEvents = diagnostics.filter { event ->
            event.details["transport"] == "proxy"
        }
        assertTrue("at least one proxy transport event must be present", proxyEvents.isNotEmpty())
        assertTrue(
            "proxy endpoint must be recorded for proxy hops",
            proxyEvents.any { it.details["proxyEndpoint"] == "http://127.0.0.1:${proxyA.port}" },
        )
        val allText = buildString {
            diagnostics.forEach { event ->
                append(event.message).append('\n')
                append(event.path).append('\n')
                append(event.details.toString()).append('\n')
            }
        }
        listOf(sentinelUser, sentinelPass).forEach { sentinel ->
            assertFalse(
                "credentials must not appear in structured diagnostics: $sentinel",
                allText.contains(sentinel),
            )
        }
        // The origin must never see the hop-by-hop credential header.
        origin.requests.forEach { request ->
            assertFalse(request.headers.containsKey("proxy-authorization"))
        }
    }

    /**
     * W5.5-C：pack:// 真代理设备用例。断言面覆盖 W6 P2-03 关闭条件：
     * 来源准入、参数、pack ref、代理请求目标、出口事件、逐跳权限、
     * 凭证零泄漏与 Direct 对照。
     */
    @Test(timeout = 180_000)
    fun packUrlRouteUsesTheSourceProxyWithDirectControlAndPerHopDenial() {
        val savedEnabled = AppConfig.packUrlRouteEnabled
        assertFalse("pack:// 路由开关测试前必须为默认关闭", savedEnabled)
        appCtx.putPrefBoolean(PreferKey.packUrlRouteEnabled, true)
        assertTrue(
            "真实 AppConfig 开关必须驱动 pack:// 路由",
            AppConfig.packUrlRouteEnabled,
        )

        try {
            val installedRef = requireNotNull(PackHost.manager.info(packId)).ref
            val proxySource = BookSource(
                bookSourceUrl = "https://device.example/pack-proxy",
                bookSourceName = "Device Pack Proxy",
            )
            proxySource.header =
                """{"proxy":"http://$sentinelUser:$sentinelPass@127.0.0.1:${proxyA.port}"}"""

            val suffix = System.nanoTime().toString(36)

            // 来源准入：同一条 pack:// 路由没有书源时必须被入口拒绝，
            // 不触碰包管理器、代理和目标。
            val sourceLess = AnalyzeUrl(
                "pack://${packId.value}/fetch_echo",
                baseUrl = proxySource.bookSourceUrl,
            )
            val sourceLessError = runCatching {
                kotlinx.coroutines.runBlocking {
                    sourceLess.getStrResponseAwait(useWebView = false)
                }
            }.exceptionOrNull()
            assertNotNull("pack:// 路由必须要求书源身份", sourceLessError)
            assertTrue(
                "无书源 pack:// 必须命中来源准入: ${sourceLessError!!.message}",
                sourceLessError.message.orEmpty().contains("书源或订阅源"),
            )
            assertEquals(0, proxyA.requests.size)
            assertEquals(0, origin.requests.size)
            assertTrue(
                "pack:// 路由登记不得提前执行包代码",
                structuredDiagnostics().none { it.message.startsWith("http.") },
            )

            // 代理正例：书源 header 的 proxy 在构造期求值，经 pack:// 分派。
            val proxyNonce = "pack-url-proxy-$suffix"
            val proxyTarget = "${origin.baseUrl}/device?requestId=$proxyNonce"
            val proxyArg = """{"url":"$proxyTarget","nonce":"$proxyNonce"}"""
            val proxyUrl =
                "pack://${packId.value}/fetch_echo?arg=${encodeRouteArg(proxyArg)}"
            val proxyAnalyze = AnalyzeUrl(
                proxyUrl,
                baseUrl = proxySource.bookSourceUrl,
                source = proxySource,
            )
            assertEquals(
                "AnalyzeUrl 必须登记 pack:// 路由原文",
                proxyUrl,
                proxyAnalyze.url,
            )
            assertFalse(
                "proxy 必须被提升为调用级网络快照，不得留在请求头",
                proxyAnalyze.headerMap.keys.any { it.equals("proxy", ignoreCase = true) },
            )

            val proxyResponse = kotlinx.coroutines.runBlocking {
                proxyAnalyze.getStrResponseAwait(useWebView = false)
            }
            val proxyBodyText = requireNotNull(proxyResponse.body)
            val proxyBody = JSONObject(proxyBodyText)
            assertEquals(200, proxyBody.getInt("statusCode"))
            assertEquals("device-body", decodeBody(proxyBody))
            val echoed = proxyBody.getJSONObject("argEcho")
            assertEquals(
                "pack:// 命令参数必须原样到达包命令",
                proxyNonce,
                echoed.getString("nonce"),
            )
            assertEquals(proxyTarget, echoed.getString("url"))

            assertEquals("代理正例必须且只能走 proxy A", 1, proxyA.requests.size)
            assertEquals("代理正例不得触碰 proxy B", 0, proxyB.requests.size)
            val proxyRequest = proxyA.requests.single()
            assertEquals("GET", proxyRequest.method)
            assertEquals(
                "HTTP 代理必须收到 absolute-form 的 host:port 目标",
                proxyTarget,
                proxyRequest.target,
            )
            assertEquals(1, origin.requests.size)
            assertEquals(
                "目标端必须收到解码后的查询串",
                "/device?requestId=$proxyNonce",
                origin.requests.single().target,
            )
            assertEquals("GET", origin.requests.single().method)
            assertFalse(
                "无 407 挑战时代理不得收到逐跳凭证",
                proxyRequest.headers.containsKey("proxy-authorization"),
            )
            origin.requests.forEach { request ->
                assertFalse(
                    "目标端不得看到 proxy-authorization",
                    request.headers.containsKey("proxy-authorization"),
                )
            }

            // Direct 对照：同一条 pack:// 入口，源无 proxy，不得走代理。
            val directSource = BookSource(
                bookSourceUrl = "https://device.example/pack-direct",
                bookSourceName = "Device Pack Direct",
            )
            val directNonce = "pack-url-direct-$suffix"
            val directTarget = "${origin.baseUrl}/device?requestId=$directNonce"
            val directArg = """{"url":"$directTarget","nonce":"$directNonce"}"""
            val directUrl =
                "pack://${packId.value}/fetch_echo?arg=${encodeRouteArg(directArg)}"
            val directAnalyze = AnalyzeUrl(
                directUrl,
                baseUrl = directSource.bookSourceUrl,
                source = directSource,
            )
            val directResponse = kotlinx.coroutines.runBlocking {
                directAnalyze.getStrResponseAwait(useWebView = false)
            }
            val directBody = JSONObject(requireNotNull(directResponse.body))
            assertEquals(200, directBody.getInt("statusCode"))
            assertEquals(
                directNonce,
                directBody.getJSONObject("argEcho").getString("nonce"),
            )
            assertEquals("Direct 对照不得触碰 proxy A", 1, proxyA.requests.size)
            assertEquals("Direct 对照不得触碰 proxy B", 0, proxyB.requests.size)
            assertEquals(2, origin.requests.size)

            // 逐跳权限：配置了代理不代表目标白名单被绕过；拒绝必须发生在
            // 建立任何代理连接之前。
            val blockedNonce = "pack-url-blocked-$suffix"
            val blockedArg =
                """{"url":"http://blocked.invalid/pack-denied?requestId=$blockedNonce","nonce":"$blockedNonce"}"""
            val blockedUrl =
                "pack://${packId.value}/fetch_echo?arg=${encodeRouteArg(blockedArg)}"
            val blockedAnalyze = AnalyzeUrl(
                blockedUrl,
                baseUrl = proxySource.bookSourceUrl,
                source = proxySource,
            )
            val blockedError = runCatching {
                kotlinx.coroutines.runBlocking {
                    blockedAnalyze.getStrResponseAwait(useWebView = false)
                }
            }.exceptionOrNull()
            assertNotNull("白名单外的目标必须红牌失败", blockedError)
            assertTrue(
                "白名单拒绝必须暴露 PERMISSION_DENIED: ${blockedError!!.message}",
                blockedError.message.orEmpty().contains("PERMISSION_DENIED"),
            )
            assertEquals(
                "被拒绝的 hop 不得建立代理连接",
                1,
                proxyA.requests.size,
            )
            assertEquals("被拒绝的 hop 不得到达目标", 2, origin.requests.size)

            // 出口事件：HTTP 事件带 pack ref 身份、requestId、transport 和
            // 规范化 proxyEndpoint（无凭证）。
            val diagnostics = structuredDiagnostics()
            val proxySelected = diagnostics.single { event ->
                event.message == "http.transport.selected" &&
                    event.details["transport"] == "proxy" &&
                    event.details["targetHost"] == "127.0.0.1" &&
                    event.details["method"] == "GET" &&
                    event.requestId != null
            }
            assertNotNull(proxySelected.requestId)
            assertEquals(
                "出口事件必须绑定当前安装的 pack ref",
                installedRef,
                proxySelected.packRef,
            )
            assertEquals(
                "代理出口事件必须暴露规范化代理端点",
                "http://127.0.0.1:${proxyA.port}",
                proxySelected.details["proxyEndpoint"],
            )
            assertFalse(
                "代理端点不得携带 userinfo",
                proxySelected.details["proxyEndpoint"]!!.contains('@'),
            )
            val proxyCompleted = diagnostics.single { event ->
                event.message == "http.completed" &&
                    event.requestId == proxySelected.requestId
            }
            assertEquals(installedRef, proxyCompleted.packRef)
            assertEquals("proxy", proxyCompleted.details["transport"])
            assertEquals(
                "http://127.0.0.1:${proxyA.port}",
                proxyCompleted.details["proxyEndpoint"],
            )
            assertEquals("200", proxyCompleted.details["status"])
            assertEquals("GET", proxyCompleted.details["method"])

            val directSelected = diagnostics.single { event ->
                event.message == "http.transport.selected" &&
                    event.details["transport"] == "direct" &&
                    event.details["targetHost"] == "127.0.0.1" &&
                    event.details["method"] == "GET" &&
                    event.requestId != proxySelected.requestId
            }
            assertEquals(installedRef, directSelected.packRef)
            assertFalse(
                "Direct 出口事件不得携带 proxyEndpoint",
                directSelected.details.containsKey("proxyEndpoint"),
            )

            val denied = diagnostics.single { event ->
                event.message == "http.denied" &&
                    event.details["targetHost"] == "blocked.invalid"
            }
            assertEquals(installedRef, denied.packRef)
            assertEquals("proxy", denied.details["transport"])
            assertEquals(
                "拒绝事件仍须指认已配置代理端点",
                "http://127.0.0.1:${proxyA.port}",
                denied.details["proxyEndpoint"],
            )
            assertEquals("GET", denied.details["method"])
            assertTrue(
                "拒绝事件 outcome 必须是权限错误码: ${denied.details["outcome"]}",
                denied.details["outcome"].orEmpty().contains("PERMISSION_DENIED"),
            )
            assertNotNull("拒绝事件必须携带 requestId", denied.requestId)

            // 凭证哨兵零泄漏：结构化事件、包响应与目标端请求头都不得出现。
            val diagnosticsText = buildString {
                diagnostics.forEach { event ->
                    append(event.message).append('\n')
                    append(event.path).append('\n')
                    append(event.details.toString()).append('\n')
                }
            }
            listOf(sentinelUser, sentinelPass).forEach { sentinel ->
                assertFalse(
                    "凭证不得出现在结构化诊断: $sentinel",
                    diagnosticsText.contains(sentinel),
                )
                assertFalse(
                    "凭证不得出现在包响应: $sentinel",
                    proxyBodyText.contains(sentinel),
                )
            }
        } finally {
            restoreRouteSwitch()
        }
        assertEquals(
            "测试结束前必须把 pack:// 开关恢复到进入时的值",
            savedEnabled,
            AppConfig.packUrlRouteEnabled,
        )

        // 清理证据：只卸载本次 fixture；卸载报告干净、目录消失、注册撤销。
        val report = requireNotNull(uninstallPack())
        assertTrue(
            "卸载报告不干净: residual=${report.residualPaths} " +
                "resident=${report.loadedCodeStillResident} restart=${report.needsRestart} " +
                "failure=${report.failure}",
            report.clean,
        )
        assertNull("fixture 包必须已注销", PackHost.manager.info(packId))
        assertFalse(
            "fixture 包目录必须已删除: files/packs/${packId.value}",
            java.io.File(PackHost.packsRoot, packId.value).exists(),
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun encodeRouteArg(argJson: String): String =
        URLEncoder.encode(argJson, "UTF-8")

    private fun restoreRouteSwitch() {
        if (savedRouteSwitchPresent) {
            appCtx.putPrefBoolean(PreferKey.packUrlRouteEnabled, savedRouteSwitch)
        } else {
            appCtx.removePref(PreferKey.packUrlRouteEnabled)
        }
    }

    private fun invokeFromSource(source: BookSource, requestId: String): JSONObject {
        val arg = """{"url":"${origin.baseUrl}/device?requestId=$requestId"}"""
        var outcome: Result<String?>? = null
        val worker = Thread {
            outcome = runCatching {
                PackSourceBridge.engineCallBlocking(packId.value, "fetch", arg, source)
            }
        }
        worker.isDaemon = true
        worker.start()
        worker.join(60_000)
        assertFalse("source call must finish", worker.isAlive)
        val result = outcome ?: throw AssertionError("source call produced no result")
        val value = result.getOrElse { throw AssertionError("source call failed: $it", it) }
        return JSONObject(value ?: "{}")
    }

    private fun decodeBody(json: JSONObject): String {
        val encoded = json.optString("bodyBase64", "")
        if (encoded.isEmpty()) return ""
        return String(Base64.decode(encoded, Base64.DEFAULT), StandardCharsets.UTF_8)
    }

    private fun importPack() {
        val zip = buildPackZip()
        kotlinx.coroutines.runBlocking {
            val preview = PackHost.manager.prepareImport(
                ByteArrayInputStream(zip),
                PackImportHint(fileName = "uitest-proxy.zip"),
            )
            PackHost.manager.commitImport(
                preview.token,
                PackGrant(permissionHash = preview.permissionHash),
            )
        }
    }

    private fun uninstallPack(): UninstallReport? =
        runCatching {
            kotlinx.coroutines.runBlocking { PackHost.manager.uninstall(packId) }
        }.getOrNull()

    private fun buildPackZip(): ByteArray {
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "${packId.value}",
              "name": "Proxy Device Probe",
              "version": "1.0.0",
              "versionCode": 1,
              "packLib": ">=1.0.0 <2.0.0",
              "capabilities": ["SOURCE_COMMANDS", "HTTP"],
              "components": [{"id": "main", "type": "js", "entry": "main.js"}],
              "commands": [
                {"name": "fetch", "component": "main", "source": true},
                {"name": "fetch_echo", "component": "main", "source": true}
              ],
              "network": {"mode": "patterns", "patterns": ["127.0.0.1"]}
            }
        """.trimIndent()
        val mainJs = """
            globalThis.__packExports = {
                fetch: function (arg) {
                    var response = __packApi.http({
                        method: 'GET',
                        url: arg.url
                    });
                    return {
                        statusCode: response.statusCode,
                        bodyBase64: response.bodyBase64,
                        finalUrl: response.finalUrl
                    };
                },
                fetch_echo: function (arg) {
                    var response = __packApi.http({
                        method: 'GET',
                        url: arg.url
                    });
                    return {
                        statusCode: response.statusCode,
                        bodyBase64: response.bodyBase64,
                        finalUrl: response.finalUrl,
                        argEcho: arg
                    };
                }
            };
        """.trimIndent()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifest.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(mainJs.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /**
     * HostPackManager wraps the production DefaultPackManager; the structured
     * diagnostic ring is a manager-local read-only snapshot. The delegate is
     * private, so reach it through the test-only reflection precedent; the
     * snapshot call itself stays compile-checked against the real manager.
     */
    private fun structuredDiagnostics(): List<DiagnosticEvent> {
        val host = PackHost.manager
        val delegateField = host.javaClass.getDeclaredField("delegate")
        delegateField.isAccessible = true
        val delegate = delegateField.get(host) as DefaultPackManager
        return delegate.diagnosticEvents(packId, 200)
    }

    // ------------------------------------------------------------------ mock servers

    private class DeviceOriginServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val baseUrl: String = "http://127.0.0.1:$port"
        val requests: MutableList<DeviceRequest> = CopyOnWriteArrayList()
        private val thread = Thread({ loop() }, "device-origin").apply {
            isDaemon = true
            start()
        }

        private fun loop() {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    return
                }
                try {
                    val request = readDeviceRequest(socket.getInputStream()) ?: continue
                    requests += request
                    val body = "device-body".toByteArray(StandardCharsets.UTF_8)
                    val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n" +
                        "Connection: close\r\nX-Device: yes\r\n\r\n"
                    socket.getOutputStream().write(head.toByteArray(StandardCharsets.ISO_8859_1))
                    socket.getOutputStream().write(body)
                    socket.getOutputStream().flush()
                } catch (_: Exception) {
                    // Fixed loopback server.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }
    }

    private class DeviceHttpProxy : AutoCloseable {
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val requests: MutableList<DeviceRequest> = CopyOnWriteArrayList()
        private val thread = Thread({ loop() }, "device-http-proxy").apply {
            isDaemon = true
            start()
        }

        private fun loop() {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    return
                }
                try {
                    val request = readDeviceRequest(socket.getInputStream()) ?: continue
                    requests += request
                    val uri = java.net.URI(request.target)
                    val port = if (uri.port > 0) uri.port else 80
                    val path = (uri.rawPath.takeIf { it.isNotEmpty() } ?: "/") +
                        (uri.rawQuery?.let { "?$it" } ?: "")
                    Socket(uri.host, port).use { target ->
                        val head = buildString {
                            append(request.method).append(' ').append(path).append(" HTTP/1.1\r\n")
                            request.headers.forEach { (name, value) ->
                                if (name != "proxy-authorization" && name != "proxy-connection") {
                                    append(name).append(": ").append(value).append("\r\n")
                                }
                            }
                            append("\r\n")
                        }
                        target.getOutputStream().write(head.toByteArray(StandardCharsets.ISO_8859_1))
                        target.getOutputStream().flush()
                        target.getInputStream().copyTo(socket.getOutputStream())
                        socket.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    // Fixed loopback proxy.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }
    }
}

private data class DeviceRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
)

private fun readDeviceRequest(input: InputStream): DeviceRequest? {
    val head = readDeviceHead(input) ?: return null
    val lines = String(head, StandardCharsets.ISO_8859_1)
        .split("\r\n")
        .filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null
    val parts = lines.first().split(' ')
    if (parts.size < 2) return null
    val headers = LinkedHashMap<String, String>()
    lines.drop(1).forEach { line ->
        val separator = line.indexOf(':')
        if (separator > 0) {
            headers[line.substring(0, separator).trim().lowercase()] =
                line.substring(separator + 1).trim()
        }
    }
    return DeviceRequest(parts[0], parts[1], headers)
}

private fun readDeviceHead(input: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    var matched = 0
    while (true) {
        val byte = input.read()
        if (byte < 0) return if (out.size() == 0) null else out.toByteArray()
        out.write(byte)
        val c = byte.toChar()
        matched = when {
            matched == 0 && c == '\r' -> 1
            matched == 1 && c == '\n' -> 2
            matched == 2 && c == '\r' -> 3
            matched == 3 && c == '\n' -> return out.toByteArray()
            c == '\r' -> 1
            else -> 0
        }
    }
}