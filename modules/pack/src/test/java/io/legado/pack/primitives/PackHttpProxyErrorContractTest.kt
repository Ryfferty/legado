package io.legado.pack.primitives

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackTimeoutException
import io.legado.pack.diagnostics.PackDiagnosticsStore
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

/**
 * §5.1 第 7 行：错误归类、407 单次重试、requestId 与凭证零出现。
 *
 * * HTTP 407 恰补一次凭证；持续 407 → PROXY_AUTH_FAILED；
 * * 源站 401／CONNECT 后的 TLS 失败保持正常响应／IO_FAILED，不误归类；
 * * 取消优先于代理连接失败，deadline 过期优先于代理连接失败；
 * * 成功／拒绝／流失败事件都携正确 requestId 与恰一个终结事件；
 * * 哨兵用户名/口令/Basic 在所有事件、诊断、异常与环形 store 中零出现。
 */
class PackHttpProxyErrorContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun httpProxy407RetriesExactlyOnceWithHostCredentials() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "origin-ok") }
        val proxy = MockHttpProxy(
            respond = { request ->
                if (request.header("proxy-authorization") == null) {
                    WireResponse(
                        status = 407,
                        headers = mapOf("Proxy-Authenticate" to "Basic realm=\"unit\""),
                        body = "",
                    )
                } else {
                    null // forward the authenticated request to the origin
                }
            },
        )
        val recorder = HttpEventRecorder()
        val authCalls = CopyOnWriteArrayList<Triple<Int, Boolean, Int>>()
        val basic = Credentials.basic("batch8-user", "batch8-pass")
        val transport = httpProxyTransport(
            proxy,
            keyName = "auth-retry",
            authorization = { code, hasAuthorization, challenges ->
                authCalls += Triple(code, hasAuthorization, challenges)
                if (code == 407 && !hasAuthorization && challenges == 1) basic else null
            },
        )
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val response = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/auth"),
                        proxyTestCall("req-407", PackRuntimeNetwork.Proxy(transport)),
                    )
                    try {
                        assertEquals(200, response.statusCode)
                        assertEquals("origin-ok", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        response.close()
                    }
                }

            assertEquals("407 must be retried exactly once", 2, proxy.requests.size)
            assertNull(
                "first attempt carries no Proxy-Authorization",
                proxy.requests[0].header("Proxy-Authorization"),
            )
            assertEquals(
                "second attempt carries exactly the host-built Basic value",
                basic,
                proxy.requests[1].header("Proxy-Authorization"),
            )
            assertEquals(
                listOf(Triple(407, false, 1)),
                authCalls,
            )
            assertEquals("the authenticated forwarded request reached the origin", 1, origin.requests.size)
            assertNull(
                "credentials must never reach the origin",
                origin.requests.single().header("Proxy-Authorization"),
            )
            assertEquals(1, recorder.events.count { it.event == "http.completed" })
            assertEquals(0, recorder.events.count { it.event == "http.failed" })
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun persistentProxy407IsProxyAuthFailedAfterSingleRetry() {
        val proxy = MockHttpProxy(
            respond = {
                WireResponse(
                    status = 407,
                    headers = mapOf("Proxy-Authenticate" to "Basic realm=\"unit\""),
                    body = "",
                )
            },
        )
        val recorder = HttpEventRecorder()
        val transport = httpProxyTransport(
            proxy,
            keyName = "auth-persistent",
            authorization = { code, hasAuthorization, challenges ->
                if (code == 407 && !hasAuthorization && challenges == 1) {
                    Credentials.basic("batch8-user", "batch8-pass")
                } else {
                    null
                }
            },
        )
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "http://127.0.0.1:${proxy.port}/always-407"),
                            proxyTestCall("req-407-final", PackRuntimeNetwork.Proxy(transport)),
                        )
                    }
                    assertEquals(PackErrorCode.PROXY_AUTH_FAILED, failure.diagnostic.code)
                    assertEquals("http.proxy.auth", failure.diagnostic.path)
                }
            assertEquals("no run-away retry loop", 2, proxy.requests.size)
            val failed = recorder.events.single { it.event == "http.failed" }
            assertEquals("PROXY_AUTH_FAILED", failed.outcome)
            assertEquals("req-407-final", failed.requestId)
            assertEquals(0, recorder.events.count { it.event == "http.completed" })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun origin401RemainsANormalResponseInProxyAndDirectModes() {
        val origin = MockOriginServer { WireResponse(401, emptyMap(), "origin-401") }
        val proxy = MockHttpProxy() // forwarding proxy
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val proxied = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/401"),
                        proxyTestCall("req-401-proxy", PackRuntimeNetwork.Proxy(httpProxyTransport(proxy))),
                    )
                    try {
                        assertEquals("origin 401 is a normal response through a proxy", 401, proxied.statusCode)
                        assertEquals("origin-401", proxied.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        proxied.close()
                    }
                    val direct = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/401"),
                        proxyTestCall("req-401-direct"),
                    )
                    try {
                        assertEquals("origin 401 is a normal response in Direct mode", 401, direct.statusCode)
                    } finally {
                        direct.close()
                    }
                }
            assertEquals(2, origin.requests.size)
            assertTrue(
                recorder.events.filter { it.event == "http.completed" }.all { it.status == 401 },
            )
            assertEquals(0, recorder.events.count { it.event == "http.failed" })
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun originTlsFailureBehindConnectIsIoFailedNotProxyConnectFailed() {
        val proxy = MockHttpProxy(connectMode = MockHttpProxy.ConnectMode.ACCEPT_AND_CLOSE)
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "unused") }
        val recorder = HttpEventRecorder()
        // Credentialed HTTP transport: OkHttp 5.4 preemptively offers the host
        // credential on CONNECT; the proxy does not challenge, then closes after
        // 200. The TLS failure has no proxy-stage evidence and stays IO_FAILED.
        val transport = httpProxyTransport(
            proxy,
            keyName = "tls-credentialed",
            authorization = { code, _, _ ->
                if (code == 407) Credentials.basic("batch8-user", "batch8-pass") else null
            },
        )
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "https://127.0.0.1:${origin.port}/tls"),
                            proxyTestCall("req-tls", PackRuntimeNetwork.Proxy(transport)),
                        )
                    }
                    assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
                }
            assertEquals(1, proxy.requests.size)
            assertTrue(proxy.requests.single().method.equals("CONNECT", ignoreCase = true))
            assertEquals(0, origin.requests.size)
            val failed = recorder.events.single { it.event == "http.failed" }
            assertEquals("IO_FAILED", failed.outcome)
            assertEquals("req-tls", failed.requestId)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    /**
     * Defect probe (reported, fix belongs to the implementation owner): OkHttp
     * 5.4 calls the proxy authenticator **preemptively** with a synthetic
     * `407 Preemptive Authenticate` response before CONNECT. The current
     * per-execute authenticator treats a null `httpAuthorization` result as
     * "auth rejected", so a credential-less HTTP proxy transport turns every
     * later transport failure (TLS after CONNECT, proxy EOF, origin IO) into
     * PROXY_AUTH_FAILED. A preemptive null is not a rejection; TLS failure must
     * stay IO_FAILED.
     */
    @Test
    fun credentiallessHttpProxyTlsFailureIsNotClassifiedAsAuthFailure() {
        val proxy = MockHttpProxy(connectMode = MockHttpProxy.ConnectMode.ACCEPT_AND_CLOSE)
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "unused") }
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "https://127.0.0.1:${origin.port}/tls"),
                            proxyTestCall(
                                "req-tls-no-cred",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(proxy, keyName = "tls-credentialless")),
                            ),
                        )
                    }
                    assertEquals(
                        "preemptive null must not mark the request as auth-rejected",
                        PackErrorCode.IO_FAILED,
                        failure.diagnostic.code,
                    )
                }
            assertEquals(1, proxy.requests.size)
            assertEquals(0, origin.requests.size)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun cancellationWinsOverProxyConnectFailure() {
        val signal = CancellationSignal()
        val transport = failingSocksTransport {
            signal.cancel("batch8-cancel")
        }
        val recorder = HttpEventRecorder()
        proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("proxy-fail.invalid"), recorder)
            .use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", "http://proxy-fail.invalid:1/x"),
                        proxyTestCall("req-cancel", PackRuntimeNetwork.Proxy(transport), cancellation = signal),
                    )
                }
                assertEquals(PackErrorCode.CANCELLED, failure.diagnostic.code)
            }
        val failed = recorder.events.single { it.event == "http.failed" }
        assertEquals("CANCELLED", failed.outcome)
        assertEquals("req-cancel", failed.requestId)
    }

    @Test
    fun expiredDeadlineWinsOverProxyConnectFailure() {
        val transport = failingSocksTransport {
            Thread.sleep(150)
        }
        val recorder = HttpEventRecorder()
        proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("proxy-fail.invalid"), recorder)
            .use { http ->
                val failure = assertThrows(PackTimeoutException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", "http://proxy-fail.invalid:1/x"),
                        proxyTestCall(
                            "req-timeout",
                            PackRuntimeNetwork.Proxy(transport),
                            deadlineNanos = System.nanoTime() + 20_000_000L,
                        ),
                    )
                }
                assertEquals(PackErrorCode.TIMEOUT, failure.diagnostic.code)
            }
        val failed = recorder.events.single { it.event == "http.failed" }
        assertEquals("TIMEOUT", failed.outcome)
        assertEquals("req-timeout", failed.requestId)
    }

    @Test
    fun successDeniedAndStreamFailureEventsCarryTheCallRequestId() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "ok") }
        val successProxy = MockHttpProxy(
            respond = { WireResponse(200, emptyMap(), "proxy-success") },
        )
        val chunkedProxy = MockHttpProxy(
            respond = { WireResponse(200, emptyMap(), ByteArray(64) { 0x41 }, chunked = true) },
        )
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    // success through proxy
                    val success = http.execute(
                        PackHttpRequest("GET", "http://127.0.0.1:${successProxy.port}/ok"),
                        proxyTestCall("req-success", PackRuntimeNetwork.Proxy(httpProxyTransport(successProxy))),
                    )
                    success.use { it.bodyStream().readBytes() }

                    // denied before any connection (target host outside allowlist)
                    val deniedFailure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "http://blocked.invalid/x"),
                            proxyTestCall(
                                "req-denied",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(successProxy)),
                            ),
                        )
                    }
                    assertEquals(PackErrorCode.PERMISSION_DENIED, deniedFailure.diagnostic.code)

                    // streaming limit failure
                    val streamFailure = assertThrows(PackException::class.java) {
                        val response = http.execute(
                            PackHttpRequest(
                                "GET",
                                "http://127.0.0.1:${chunkedProxy.port}/big",
                                maxResponseBytes = 10,
                            ),
                            proxyTestCall(
                                "req-stream",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(chunkedProxy)),
                            ),
                        )
                        response.use { it.bodyStream().readBytes() }
                    }
                    assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, streamFailure.diagnostic.code)
                }

            val successCompleted = recorder.events.single {
                it.event == "http.completed" && it.requestId == "req-success"
            }
            assertEquals(200, successCompleted.status)
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("req-denied", denied.requestId)
            val streamFailed = recorder.events.filter {
                it.event == "http.failed" && it.requestId == "req-stream"
            }
            assertEquals("stream failure emits exactly one terminal event", 1, streamFailed.size)
            assertEquals("IMPORT_LIMIT_EXCEEDED", streamFailed.single().outcome)
            assertEquals(
                "no terminal event may be missing a requestId",
                0,
                recorder.events.count { it.event in setOf("http.completed", "http.failed", "http.denied") && it.requestId.isBlank() },
            )
            assertEquals("only the success case touched this proxy", 1, successProxy.requests.size)
        } finally {
            successProxy.close()
            chunkedProxy.close()
            origin.close()
        }
    }

    @Test
    fun sentinelCredentialsNeverAppearInEventsDiagnosticsOrMessages() {
        val username = "BATCH8-SENTINEL-USER-7f3a"
        val password = "BATCH8-SENTINEL-PASS-9c2b"
        val basic = Credentials.basic(username, password)
        val store = PackDiagnosticsStore()
        val events = CopyOnWriteArrayList<io.legado.pack.diagnostics.PackHttpEvent>()
        val diagnostics = CopyOnWriteArrayList<Pair<String?, io.legado.pack.api.PackDiagnostic>>()
        val proxy = MockHttpProxy(
            respond = {
                WireResponse(
                    status = 407,
                    headers = mapOf("Proxy-Authenticate" to "Basic realm=\"unit\""),
                    body = "",
                )
            },
        )
        val transport = httpProxyTransport(
            proxy,
            keyName = "sentinel",
            authorization = { code, hasAuthorization, challenges ->
                if (code == 407 && !hasAuthorization && challenges == 1) basic else null
            },
        )
        val failure: PackException
        try {
            val http = PackHttpClientImpl(
                policy = allow("127.0.0.1"),
                openNetworkApproved = true,
                cookieFile = File(temp.newFolder(), "cookies.json"),
                limits = PackResourceLimits(maxHttpResponseBytes = 1024),
                guard = PackEpochGuard { true },
                tracker = PackMetricsTracker(),
                onDiagnostic = { requestId, diagnostic ->
                    diagnostics += requestId to diagnostic
                    store.recordDiagnostic(io.legado.pack.TestPacks.ref("proxy-matrix", 'a'), requestId, diagnostic)
                },
                onHttpEvent = { requestId, event ->
                    events += event
                    store.record(
                        packRef = io.legado.pack.TestPacks.ref("proxy-matrix", 'a'),
                        requestId = requestId,
                        code = null,
                        message = event.event,
                        details = buildMap {
                            put("transport", event.transport)
                            event.proxyEndpoint?.let { put("proxyEndpoint", it) }
                            put("targetHost", event.targetHost)
                            put("outcome", event.outcome)
                        },
                    )
                },
            )
            try {
                failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", "http://127.0.0.1:${proxy.port}/sentinel"),
                        proxyTestCall("req-sentinel", PackRuntimeNetwork.Proxy(transport)),
                    )
                }
            } finally {
                http.close()
            }
        } finally {
            proxy.close()
        }
        assertEquals(PackErrorCode.PROXY_AUTH_FAILED, failure.diagnostic.code)

        val scanned = buildString {
            append(transport.toString()).append('\n')
            append(transport.cacheKey.toString()).append('\n')
            append(transport.endpoint.toString()).append('\n')
            append(failure.message).append('\n')
            var cause: Throwable? = failure.cause
            var depth = 0
            while (cause != null && depth < 8) {
                append(cause.message).append('\n')
                cause = cause.cause
                depth++
            }
            diagnostics.forEach { (requestId, diagnostic) ->
                append(requestId).append('\n')
                append(diagnostic.message).append('\n')
                append(diagnostic.details.toString()).append('\n')
            }
            events.forEach { append(it.toString()).append('\n') }
            store.snapshot(null, 200).forEach { event ->
                append(event.message).append('\n')
                append(event.details.toString()).append('\n')
                append(event.path).append('\n')
            }
        }
        listOf(username, password, basic, "Proxy-Authorization: $basic").forEach { sentinel ->
            assertFalse(
                "sentinel must not appear in any output: $sentinel",
                scanned.contains(sentinel),
            )
        }
        assertNotNull("the terminal failure event must exist", events.lastOrNull())
        assertEquals("the proxy address is still logged without credentials", "http://127.0.0.1:${proxy.port}", events.first { it.event == "http.transport.selected" }.proxyEndpoint)
    }

    // --- helpers ------------------------------------------------------------

    private fun allow(vararg hosts: String): NetworkPolicy = NetworkPolicy.Allowlist(
        hosts.map { DomainPattern.require(it) },
    )

    /**
     * Authenticated-SOCKS5-shaped transport whose DNS step fails after running
     * [beforeFailure]; used to prove cancellation/deadline classification wins.
     */
    private fun failingSocksTransport(beforeFailure: () -> Unit): TestTransport {
        return TestTransport(
            keyName = "failing-socks",
            endpoint = PackProxyEndpoint("socks5", "127.0.0.1", 1080),
            proxy = Proxy.NO_PROXY,
            socketFactory = StubSocketFactory(),
            dnsLookup = {
                beforeFailure()
                throw IOException("synthetic proxy negotiation failure")
            },
        )
    }
}