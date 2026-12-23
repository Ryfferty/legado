package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * 批九 W3-T T1（§六 T1 行）：包 HTTP 客户端对 HTTPS→HTTP 重定向降级的拒绝。
 *
 * * 重定向由 `PackHttpClientImpl` 手动逐跳跟随：收到 HTTPS 响应的 302/307 若指向
 *   `http`，在连接下一跳之前即以 `PERMISSION_DENIED` + `path = http.redirect` 拒绝；
 *   同主机与跨主机同样处理，请求头、Cookie、请求体一律不到达明文目标。
 * * Direct 与代理路径（HTTP 代理的 CONNECT 隧道、带 SocketFactory 的认证 SOCKS5 形态）
 *   走同一段重定向逻辑，两条路径都有用例。
 * * 初始明确 HTTP、明文→明文、明文→HTTPS 升级、HTTPS→HTTPS 重定向保持原行为。
 *
 * HTTPS 一跳是真实的回环 TLS 握手（自签证书现场生成，客户端只信任这一张证书，
 * 见 [LoopbackTlsFixtures.kt]）；明文目标是另一个回环监听器，用"零请求"证明没有
 * 明文下一跳。全部绑定回环地址与动态端口，不访问外站。
 */
class PackHttpClientRedirectDowngradeTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    // ---- Direct 路径：HTTPS → HTTP 降级拒绝 ----

    @Test(timeout = 30_000)
    fun sameHostHttps302ToHttpIsRefusedBeforeAnyPlaintextHop() {
        val plain = plainServer()
        val secure = tlsServer { request ->
            if (request.target == "/start") {
                redirect(302, "http://127.0.0.1:${plain.port}/plain")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall("req-same-host"),
                    )
                }
            }
            assertDowngradeRefusal(failure, "127.0.0.1")
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            assertEquals(listOf("/start"), secure.requests.map { it.target })
            assertEquals("no plaintext connection may hit the TLS port", 0, secure.plaintextAttempts.get())
        } finally {
            secure.close()
            plain.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-same-host",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "127.0.0.1",
            method = "GET",
            transport = "direct",
            proxyEndpoint = null,
        )
    }

    @Test(timeout = 30_000)
    fun crossHostHttps302ToHttpIsRefusedBeforeAnyPlaintextHop() {
        // 明文目标用另一个主机名（解析到回环），白名单同时放行两个主机：
        // 拒绝的唯一原因只能是降级，而不是白名单。
        val plain = plainServer("localhost")
        val secure = tlsServer { request ->
            if (request.target == "/start") {
                redirect(302, "http://localhost:${plain.port}/plain")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1", "localhost"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall("req-cross-host"),
                    )
                }
            }
            assertDowngradeRefusal(failure, "localhost")
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            assertEquals(listOf("/start"), secure.requests.map { it.target })
        } finally {
            secure.close()
            plain.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-cross-host",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "localhost",
            method = "GET",
            transport = "direct",
            proxyEndpoint = null,
        )
    }

    @Test(timeout = 30_000)
    fun https307ToHttpWithPostBodyAndCredentialsLeaksNothingToPlaintext() {
        val bodySecret = "BODY-SECRET-6f1c2e"
        val authorizationSecret = "Bearer AUTH-SECRET-91ab"
        val cookieSecret = "sid=COOKIE-SECRET-7d30"
        val apiKeySecret = "API-KEY-SECRET-52ef"
        val querySecret = "QUERY-SECRET-b841"
        val plain = plainServer()
        // 307 保留方法与请求体：修复前这一跳会把 POST 体连同请求头原文发往明文目标。
        val secure = tlsServer { request ->
            if (request.target == "/start?q=$querySecret") {
                redirect(307, "http://127.0.0.1:${plain.port}/plain?q=$querySecret")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest(
                            method = "POST",
                            url = secure.baseUrl + "/start?q=$querySecret",
                            headers = mapOf(
                                "Authorization" to listOf(authorizationSecret),
                                "Cookie" to listOf(cookieSecret),
                                "X-Api-Key" to listOf(apiKeySecret),
                            ),
                            body = bodySecret.toByteArray(StandardCharsets.UTF_8),
                            followRedirects = true,
                        ),
                        proxyTestCall("req-post-body"),
                    )
                }
            }
            assertDowngradeRefusal(failure, "127.0.0.1")
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            // 机密确实只走过了 TLS 那一跳。
            assertEquals(listOf("/start?q=$querySecret"), secure.requests.map { it.target })
            assertEquals(bodySecret, String(secure.bodies.single(), StandardCharsets.UTF_8))
            assertEquals(authorizationSecret, secure.requests.single().header("authorization"))
            assertEquals(cookieSecret, secure.requests.single().header("cookie"))
            assertEquals(apiKeySecret, secure.requests.single().header("x-api-key"))
        } finally {
            secure.close()
            plain.close()
        }
        // 诊断与事件文本不含任何机密，也不含降级目标的路径或查询。
        val exposed = buildString {
            append(recorder.allText())
            append('\n').append(failure.message)
            append('\n').append(failure.diagnostic.toString())
        }
        for (secret in listOf(bodySecret, authorizationSecret, cookieSecret, apiKeySecret, querySecret)) {
            assertFalse("leaked to diagnostics/events: $secret", exposed.contains(secret))
        }
        assertFalse("redirect target path must not be echoed", exposed.contains("/plain"))
        assertRefusalEvents(
            recorder,
            requestId = "req-post-body",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "127.0.0.1",
            method = "POST",
            transport = "direct",
            proxyEndpoint = null,
        )
    }

    // ---- HTTPS → HTTPS 重定向仍然通过 ----

    @Test(timeout = 30_000)
    fun httpsRedirectToHttpsIsStillFollowedOnTheSameHost() {
        val secure = tlsServer { request ->
            when (request.target) {
                "/start" -> redirect(302, "/final")
                "/final" -> WireResponse(200, emptyMap(), "done-over-tls")
                else -> WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                    proxyTestCall("req-https-same"),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("done-over-tls", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                    assertEquals(secure.baseUrl + "/final", response.finalUrl)
                } finally {
                    response.close()
                }
            }
            assertEquals(listOf("/start", "/final"), secure.requests.map { it.target })
            assertFollowed(recorder, "req-https-same", selectedHops = listOf(0, 1), status = 200)
        } finally {
            secure.close()
        }
    }

    @Test(timeout = 30_000)
    fun crossHostHttpsRedirectToHttpsIsStillFollowedWithSensitiveHeadersStripped() {
        // 第二跳主机名不同：仍然跟随，但凭证与 Cookie 在跨主机时照旧被剥离。
        val second = tlsServer("localhost") { request ->
            WireResponse(200, emptyMap(), request.headers.keys.filter { it.startsWith("x-") }.sorted().joinToString(","))
        }
        val first = tlsServer { redirect(302, "https://localhost:${second.port}/next") }
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1", "localhost"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest(
                        "GET",
                        first.baseUrl + "/start",
                        headers = mapOf(
                            "Authorization" to listOf("Bearer cross-host-secret"),
                            "Cookie" to listOf("sid=cross-host-secret"),
                            "X-Trace" to listOf("kept"),
                        ),
                        followRedirects = true,
                    ),
                    proxyTestCall("req-https-cross"),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("x-trace", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                    assertEquals("https://localhost:${second.port}/next", response.finalUrl)
                } finally {
                    response.close()
                }
            }
            assertEquals(listOf("/start"), first.requests.map { it.target })
            assertEquals(listOf("/next"), second.requests.map { it.target })
            assertFalse(recorder.allText().contains("cross-host-secret"))
            assertFollowed(recorder, "req-https-cross", selectedHops = listOf(0, 1), status = 200)
            assertEquals("localhost", recorder.events.last { it.event == "http.transport.selected" }.targetHost)
        } finally {
            second.close()
            first.close()
        }
    }

    // ---- 初始明确 HTTP 不受影响 ----

    @Test(timeout = 30_000)
    fun explicitHttpRequestAndPlainToPlainRedirectAreUnaffected() {
        val plain = plainServer { request ->
            when (request.target) {
                "/hello" -> WireResponse(200, emptyMap(), "plain-ok")
                "/start" -> redirect(302, "/final")
                "/final" -> WireResponse(200, emptyMap(), "plain-final")
                else -> WireResponse(200, emptyMap(), "unexpected-plain")
            }
        }
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                http.execute(
                    PackHttpRequest("GET", plain.baseUrl + "/hello"),
                    proxyTestCall("req-explicit-http"),
                ).use { response ->
                    assertEquals(200, response.statusCode)
                    assertEquals("plain-ok", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                }
                http.execute(
                    PackHttpRequest("GET", plain.baseUrl + "/start", followRedirects = true),
                    proxyTestCall("req-plain-plain"),
                ).use { response ->
                    assertEquals(200, response.statusCode)
                    assertEquals("plain-final", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                    assertTrue(response.finalUrl.endsWith("/final"))
                }
            }
            assertEquals(listOf("/hello", "/start", "/final"), plain.requests.map { it.target })
            assertEquals(0, recorder.events.count { it.event == "http.denied" || it.event == "http.failed" })
            assertEquals(2, recorder.events.count { it.event == "http.completed" })
            // /hello 一跳；/start → /final 两跳。
            assertEquals(3, recorder.events.count { it.event == "http.transport.selected" })
        } finally {
            plain.close()
        }
    }

    @Test(timeout = 30_000)
    fun explicitHttpRedirectedToHttpsIsFollowedAsAnUpgrade() {
        val secure = tlsServer { request ->
            if (request.target == "/secure") WireResponse(200, emptyMap(), "tls-after-upgrade")
            else WireResponse(200, emptyMap(), "unexpected-https")
        }
        val plain = plainServer { request ->
            if (request.target == "/start") redirect(302, "https://127.0.0.1:${secure.port}/secure")
            else WireResponse(200, emptyMap(), "unexpected-plain")
        }
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", plain.baseUrl + "/start", followRedirects = true),
                    proxyTestCall("req-upgrade"),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("tls-after-upgrade", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                    assertEquals(secure.baseUrl + "/secure", response.finalUrl)
                } finally {
                    response.close()
                }
            }
            assertEquals(listOf("/start"), plain.requests.map { it.target })
            assertEquals(listOf("/secure"), secure.requests.map { it.target })
            assertFollowed(recorder, "req-upgrade", selectedHops = listOf(0, 1), status = 200)
        } finally {
            plain.close()
            secure.close()
        }
    }

    @Test(timeout = 30_000)
    fun downgradeAfterAnUpgradeIsRefusedEvenThoughTheChainStartedAsExplicitHttp() {
        // 判定按"每一跳"进行：链路一旦经过 HTTPS，之后的明文跳一律拒绝，
        // 即使最初那一跳是包自己明确发出的 HTTP 请求。
        val plainPort = AtomicInteger(0)
        val secure = tlsServer { request ->
            if (request.target == "/mid") redirect(302, "http://127.0.0.1:${plainPort.get()}/end")
            else WireResponse(200, emptyMap(), "unexpected-https")
        }
        val plain = plainServer { request ->
            if (request.target == "/start") redirect(302, "https://127.0.0.1:${secure.port}/mid")
            else WireResponse(200, emptyMap(), "plaintext-reached")
        }
        plainPort.set(plain.port)
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", plain.baseUrl + "/start", followRedirects = true),
                        proxyTestCall("req-upgrade-then-downgrade"),
                    )
                }
            }
            assertDowngradeRefusal(failure, "127.0.0.1")
            assertEquals(listOf("/start"), plain.requests.map { it.target })
            assertEquals(listOf("/mid"), secure.requests.map { it.target })
        } finally {
            plain.close()
            secure.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-upgrade-then-downgrade",
            selectedHops = listOf(0, 1),
            deniedHop = 2,
            deniedHost = "127.0.0.1",
            method = "GET",
            transport = "direct",
            proxyEndpoint = null,
        )
    }

    @Test(timeout = 30_000)
    fun downgradeRedirectWithFollowingDisabledIsReturnedAsANormalResponse() {
        // 不自动跟随重定向时，302 本身是普通响应：没有"下一跳"，也就没有降级可言。
        val plain = plainServer()
        val location = "http://127.0.0.1:${plain.port}/plain"
        val secure = tlsServer { redirect(302, location) }
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = false),
                    proxyTestCall("req-no-follow"),
                )
                try {
                    assertEquals(302, response.statusCode)
                    assertEquals(secure.baseUrl + "/start", response.finalUrl)
                    val locationHeader = response.headers.entries
                        .firstOrNull { it.key.equals("Location", ignoreCase = true) }?.value
                    assertEquals(listOf(location), locationHeader)
                    assertEquals("", response.bodyStream().readBytes().toString(StandardCharsets.UTF_8))
                } finally {
                    response.close()
                }
            }
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            assertEquals(listOf("/start"), secure.requests.map { it.target })
            assertFollowed(recorder, "req-no-follow", selectedHops = listOf(0), status = 302)
        } finally {
            secure.close()
            plain.close()
        }
    }

    @Test(timeout = 30_000)
    fun downgradeCheckTakesPrecedenceOverTheAllowlist() {
        // 降级目标同时在白名单之外：报的仍是降级（http.redirect），不是白名单（network）。
        val secure = tlsServer { redirect(302, "http://unlisted.invalid/x") }
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall("req-precedence"),
                    )
                }
            }
            assertDowngradeRefusal(failure, "unlisted.invalid")
            assertEquals(listOf("/start"), secure.requests.map { it.target })
        } finally {
            secure.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-precedence",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "unlisted.invalid",
            method = "GET",
            transport = "direct",
            proxyEndpoint = null,
        )
    }

    // ---- 代理路径：同样拒绝 ----

    @Test(timeout = 30_000)
    fun proxyPathSameHostHttps302ToHttpIsRefusedWithOnlyTheConnectReachingTheProxy() {
        val plain = plainServer()
        val secure = tlsServer { request ->
            if (request.target == "/start") {
                redirect(302, "http://127.0.0.1:${plain.port}/plain")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        // 代理对明文 absolute-form 请求直接作答，从而能记录"是否有明文请求到达代理"。
        val proxy = MockHttpProxy(respond = { WireResponse(200, emptyMap(), "plaintext-reached-the-proxy") })
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall(
                            "req-proxy-same",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                        ),
                    )
                }
            }
            assertDowngradeRefusal(failure, "127.0.0.1")
            assertEquals(
                "only the CONNECT of the HTTPS hop may reach the proxy",
                listOf("CONNECT"),
                proxy.requests.map { it.method },
            )
            assertEquals(listOf("127.0.0.1:${secure.port}"), proxy.requests.map { it.target })
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            assertEquals(listOf("/start"), secure.requests.map { it.target })
        } finally {
            proxy.close()
            secure.close()
            plain.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-proxy-same",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "127.0.0.1",
            method = "GET",
            transport = "proxy",
            proxyEndpoint = "http://127.0.0.1:${proxy.port}",
        )
    }

    @Test(timeout = 30_000)
    fun proxyPathCrossHostHttps302ToHttpIsRefused() {
        val secure = tlsServer { request ->
            if (request.target == "/start") {
                redirect(302, "http://other.test:80/plain")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val proxy = MockHttpProxy(respond = { WireResponse(200, emptyMap(), "plaintext-reached-the-proxy") })
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1", "other.test"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall(
                            "req-proxy-cross",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                        ),
                    )
                }
            }
            assertDowngradeRefusal(failure, "other.test")
            assertEquals(
                "only the CONNECT of the HTTPS hop may reach the proxy",
                listOf("CONNECT"),
                proxy.requests.map { it.method },
            )
            assertEquals(listOf("/start"), secure.requests.map { it.target })
        } finally {
            proxy.close()
            secure.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-proxy-cross",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "other.test",
            method = "GET",
            transport = "proxy",
            proxyEndpoint = "http://127.0.0.1:${proxy.port}",
        )
    }

    @Test(timeout = 30_000)
    fun proxyPathHttpsRedirectToHttpsIsStillFollowed() {
        val secure = tlsServer { request ->
            when (request.target) {
                "/start" -> redirect(302, "/final")
                "/final" -> WireResponse(200, emptyMap(), "done-over-proxy-tls")
                else -> WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        val proxy = MockHttpProxy()
        val recorder = HttpEventRecorder()
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                    proxyTestCall(
                        "req-proxy-https",
                        PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                    ),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals(
                        "done-over-proxy-tls",
                        response.bodyStream().readBytes().toString(StandardCharsets.UTF_8),
                    )
                    assertEquals(secure.baseUrl + "/final", response.finalUrl)
                } finally {
                    response.close()
                }
            }
            assertEquals(listOf("/start", "/final"), secure.requests.map { it.target })
            assertTrue(
                "every proxy request is a CONNECT tunnel: ${proxy.requests.map { it.requestLine }}",
                proxy.requests.isNotEmpty() && proxy.requests.all {
                    it.method.equals("CONNECT", ignoreCase = true) && it.target == "127.0.0.1:${secure.port}"
                },
            )
            assertFollowed(
                recorder,
                "req-proxy-https",
                selectedHops = listOf(0, 1),
                status = 200,
                transport = "proxy",
            )
        } finally {
            proxy.close()
            secure.close()
        }
    }

    @Test(timeout = 30_000)
    fun authenticatedSocksStyleTransportPathAlsoRefusesTheDowngrade() {
        val plain = plainServer()
        val secure = tlsServer { request ->
            if (request.target == "/start") {
                redirect(302, "http://127.0.0.1:${plain.port}/plain")
            } else {
                WireResponse(200, emptyMap(), "unexpected-https")
            }
        }
        // 第二条代理装配分支：Proxy.NO_PROXY + 宿主 SocketFactory + 合成 DNS，
        // 主机名 a.test 经合成 DNS 落到回环 TLS mock。
        val transport = socksAuthStyleTransport("socks5-auth-style", InetAddress.getByName("127.0.0.1"))
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("a.test", "127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", "https://a.test:${secure.port}/start", followRedirects = true),
                        proxyTestCall("req-socks-style", PackRuntimeNetwork.Proxy(transport)),
                    )
                }
            }
            assertDowngradeRefusal(failure, "127.0.0.1")
            assertEquals("the plaintext target must never be reached", 0, plain.requests.size)
            assertEquals(listOf("/start"), secure.requests.map { it.target })
        } finally {
            secure.close()
            plain.close()
        }
        assertRefusalEvents(
            recorder,
            requestId = "req-socks-style",
            selectedHops = listOf(0),
            deniedHop = 1,
            deniedHost = "127.0.0.1",
            method = "GET",
            transport = "proxy",
            proxyEndpoint = "socks5://127.0.0.1:1080",
        )
    }

    // ---- 诊断精确性 ----

    @Test(timeout = 30_000)
    fun downgradeDiagnosticCarriesExactCodePathMessageAndDetails() {
        val plain = plainServer()
        val secure = tlsServer {
            redirect(302, "http://127.0.0.1:${plain.port}/plain?token=NOT-IN-DIAGNOSTIC")
        }
        val recorder = HttpEventRecorder()
        val failure: PackException
        try {
            failure = assertThrows(PackException::class.java) {
                client(allow("127.0.0.1"), recorder).use { http ->
                    http.execute(
                        PackHttpRequest("GET", secure.baseUrl + "/start", followRedirects = true),
                        proxyTestCall("req-exact"),
                    )
                }
            }
            assertEquals(0, plain.requests.size)
        } finally {
            secure.close()
            plain.close()
        }

        val diagnostic = failure.diagnostic
        assertEquals(PackErrorCode.PERMISSION_DENIED, diagnostic.code)
        assertEquals("PERMISSION_DENIED", diagnostic.code.wire)
        assertEquals(PackSeverity.RED_CARD, diagnostic.severity)
        assertTrue(diagnostic.isRedCard)
        assertEquals("http.redirect", diagnostic.path)
        assertEquals(DOWNGRADE_MESSAGE, diagnostic.message)
        assertEquals(mapOf("host" to "127.0.0.1"), diagnostic.details)
        assertNull(failure.cause)
        assertEquals("[PERMISSION_DENIED] $DOWNGRADE_MESSAGE", failure.message)
        // 诊断只说明"降级到哪个主机"，不回显降级目标的路径或查询。
        assertFalse(diagnostic.message.contains("NOT-IN-DIAGNOSTIC"))
        assertFalse(diagnostic.details.values.any { it.contains("NOT-IN-DIAGNOSTIC") })
        assertFalse(recorder.allText().contains("NOT-IN-DIAGNOSTIC"))
    }

    // ---- 夹具与断言 ----

    private fun allow(vararg hosts: String): NetworkPolicy = NetworkPolicy.Allowlist(
        hosts.map { DomainPattern.require(it) },
    )

    /** 回环地址上的明文目标；默认主机名 127.0.0.1。 */
    private fun plainServer(
        hostName: String = "127.0.0.1",
        handler: (WireRequest) -> WireResponse = { WireResponse(200, emptyMap(), "plaintext-reached") },
    ): MockPlainOriginServer = MockPlainOriginServer(hostName, InetAddress.getByName(hostName), handler)

    /** 回环地址上的 TLS 目标；主机名用于 URL 与证书主机名校验。 */
    private fun tlsServer(
        hostName: String = "127.0.0.1",
        handler: (WireRequest) -> WireResponse,
    ): MockTlsOriginServer = MockTlsOriginServer(
        LoopbackTls.identity,
        hostName,
        InetAddress.getByName(hostName),
        handler,
    )

    private fun redirect(status: Int, location: String): WireResponse =
        WireResponse(status, mapOf("Location" to location), "")

    private fun client(policy: NetworkPolicy, recorder: HttpEventRecorder): PackHttpClientImpl =
        tlsTestClient(File(temp.newFolder(), "cookies.json"), policy, recorder)

    private fun assertDowngradeRefusal(failure: PackException, plaintextHost: String) {
        assertEquals(PackErrorCode.PERMISSION_DENIED, failure.diagnostic.code)
        assertEquals(PackSeverity.RED_CARD, failure.diagnostic.severity)
        assertEquals("http.redirect", failure.diagnostic.path)
        assertEquals(DOWNGRADE_MESSAGE, failure.diagnostic.message)
        assertEquals(mapOf("host" to plaintextHost), failure.diagnostic.details)
        assertNull(failure.cause)
    }

    /** 拒绝一跳的事件形状：前面的跳各有一条 selected，被拒的跳一条 denied，其余为零。 */
    private fun assertRefusalEvents(
        recorder: HttpEventRecorder,
        requestId: String,
        selectedHops: List<Int>,
        deniedHop: Int,
        deniedHost: String,
        method: String,
        transport: String,
        proxyEndpoint: String?,
    ) {
        val denied = recorder.events.single { it.event == "http.denied" }
        assertEquals("PERMISSION_DENIED", denied.outcome)
        assertEquals(requestId, denied.requestId)
        assertEquals(deniedHop, denied.hop)
        assertEquals(deniedHost, denied.targetHost)
        assertEquals(method, denied.method)
        assertEquals(transport, denied.transport)
        assertEquals(proxyEndpoint, denied.proxyEndpoint)
        assertNull(denied.status)
        assertEquals(
            selectedHops,
            recorder.events.filter { it.event == "http.transport.selected" }.map { it.hop },
        )
        assertEquals(0, recorder.events.count { it.event == "http.completed" })
        assertEquals(0, recorder.events.count { it.event == "http.failed" })
        assertEquals(selectedHops.size + 1, recorder.events.size)
        assertTrue(recorder.events.all { it.requestId == requestId })
    }

    /** 跟随到底的事件形状：每跳一条 selected，最后恰好一条 completed，其余为零。 */
    private fun assertFollowed(
        recorder: HttpEventRecorder,
        requestId: String,
        selectedHops: List<Int>,
        status: Int,
        transport: String = "direct",
    ) {
        assertEquals(
            selectedHops,
            recorder.events.filter { it.event == "http.transport.selected" }.map { it.hop },
        )
        val completed = recorder.events.filter { it.event == "http.completed" }
        assertEquals(1, completed.size)
        assertEquals(status, completed.single().status)
        assertEquals(selectedHops.last(), completed.single().hop)
        assertEquals("ok", completed.single().outcome)
        assertEquals(0, recorder.events.count { it.event == "http.denied" || it.event == "http.failed" })
        assertEquals(selectedHops.size + 1, recorder.events.size)
        assertTrue(recorder.events.all { it.requestId == requestId && it.transport == transport })
    }

    private companion object {
        const val DOWNGRADE_MESSAGE = "HTTPS to HTTP redirect downgrade is not allowed"
    }
}
