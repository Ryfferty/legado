package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.TlsPolicy
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 批九 W3-N（F3-03 网络预设档位，§2A-2 冻结语义）：
 *
 * * 三档规格：`modern`＝`[MODERN_TLS, CLEARTEXT]`（与未声明同 OkHttp 默认逐项一致）、
 *   `compatible`＝`[COMPATIBLE_TLS, MODERN_TLS, CLEARTEXT]`、
 *   `restricted`＝`[RESTRICTED_TLS]`（连接层拒绝明文 HTTP）；未声明＝不设档位。
 * * 三条装配路径：Direct builder（`client()`）、代理 base builder
 *   （`newProxyBaseBuilder`）与命名罐派生（`.newBuilder()`）：通过 t1 的
 *   `baseClientCustomizer` 测试缝读取装配后的 `connectionSpecs`，并用
 *   `EventListener.Factory` 读取真正执行请求的客户端实例（含派生客户端）的规格。
 * * 回归：白名单拒绝／open 同意门／代理认证（含认证 SOCKS5 式与 CONNECT 预置认证）／
 *   客户端缓存复用／批八错误投影在档位下保持不变；restricted 仍可完成强 TLS 握手。
 *
 * 全部 mock 仅绑定回环地址与动态端口，有限线程，`finally` 关闭；不访问外站。
 */
class PackHttpPresetSpecTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val defaultSpecs: List<ConnectionSpec> =
        listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
    private val compatibleSpecs: List<ConnectionSpec> =
        listOf(ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
    private val restrictedSpecs: List<ConnectionSpec> =
        listOf(ConnectionSpec.RESTRICTED_TLS)
    private val presets: List<TlsPolicy?> =
        listOf(null, TlsPolicy.MODERN, TlsPolicy.COMPATIBLE, TlsPolicy.RESTRICTED)
    private val cleartextPresets: List<TlsPolicy?> =
        listOf(null, TlsPolicy.MODERN, TlsPolicy.COMPATIBLE)

    private fun expectedSpecs(preset: TlsPolicy?): List<ConnectionSpec> = when (preset) {
        null, TlsPolicy.MODERN -> defaultSpecs
        TlsPolicy.COMPATIBLE -> compatibleSpecs
        TlsPolicy.RESTRICTED -> restrictedSpecs
    }

    private class SpecCapture {
        /** `connectionSpecs` of the fresh client built from the base builder handed to the seam. */
        val builtBaseSpecs: MutableList<List<ConnectionSpec>> = CopyOnWriteArrayList()

        /** Default jar seen on the base builder (proves derived clients replaced the jar). */
        val builtBaseCookieJars: MutableList<CookieJar> = CopyOnWriteArrayList()

        /** `connectionSpecs` of the actual client instance executing each request. */
        val executingClientSpecs: MutableList<List<ConnectionSpec>> = CopyOnWriteArrayList()

        /** `cookieJar` of the actual client instance executing each request. */
        val executingCookieJars: MutableList<CookieJar> = CopyOnWriteArrayList()
    }

    private fun presetClient(
        cookieFile: File,
        policy: NetworkPolicy,
        recorder: HttpEventRecorder,
        tlsPolicy: TlsPolicy?,
        capture: SpecCapture = SpecCapture(),
        openApproved: Boolean = true,
        trust: ((OkHttpClient.Builder) -> OkHttpClient.Builder)? = null,
    ): PackHttpClientImpl = PackHttpClientImpl(
        policy = policy,
        openNetworkApproved = openApproved,
        cookieFile = cookieFile,
        limits = PackResourceLimits(maxHttpResponseBytes = 64 * 1024),
        guard = PackEpochGuard { true },
        tracker = PackMetricsTracker(),
        onDiagnostic = { requestId, diagnostic -> recorder.diagnostics += requestId to diagnostic },
        onHttpEvent = { _, event -> recorder.events += event },
        tlsPolicy = tlsPolicy,
        baseClientCustomizer = { builder ->
            val probe = builder.build()
            capture.builtBaseSpecs += probe.connectionSpecs
            capture.builtBaseCookieJars += probe.cookieJar
            builder.eventListenerFactory(object : EventListener.Factory {
                override fun create(call: Call): EventListener {
                    // RealCall exposes getClient() publicly (OkHttp 5.4); reflection
                    // keeps this test independent of Kotlin internal visibility.
                    val client = call.javaClass.getMethod("getClient").invoke(call) as OkHttpClient
                    capture.executingClientSpecs += client.connectionSpecs
                    capture.executingCookieJars += client.cookieJar
                    return EventListener.NONE
                }
            })
            trust?.invoke(builder) ?: builder
        },
    )

    private fun allow(vararg hosts: String): NetworkPolicy =
        NetworkPolicy.Allowlist(hosts.map { DomainPattern.require(it) })

    private fun tlsOrigin(handler: (WireRequest) -> WireResponse): MockTlsOriginServer =
        MockTlsOriginServer(
            LoopbackTls.identity,
            "127.0.0.1",
            InetAddress.getByName("127.0.0.1"),
            handler,
        )

    // ---- 三路径逐档规格断言 ----

    @Test(timeout = 30_000)
    fun directBuilderAssemblesExactSpecsForUndeclaredAndAllThreePresets() {
        for (preset in presets) {
            val origin = MockOriginServer { WireResponse(200, emptyMap(), "ok") }
            val recorder = HttpEventRecorder()
            val capture = SpecCapture()
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                    capture,
                ).use { http ->
                    if (preset == TlsPolicy.RESTRICTED) {
                        val failure = assertThrows(PackException::class.java) {
                            http.execute(
                                PackHttpRequest("GET", origin.baseUrl + "/spec"),
                                proxyTestCall("req-spec-direct"),
                            )
                        }
                        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
                        assertEquals(0, origin.requests.size)
                    } else {
                        val response = http.execute(
                            PackHttpRequest("GET", origin.baseUrl + "/spec"),
                            proxyTestCall("req-spec-direct"),
                        )
                        try {
                            assertEquals(200, response.statusCode)
                            assertEquals("ok", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                        } finally {
                            response.close()
                        }
                        assertEquals(1, origin.requests.size)
                    }
                }
                val expected = expectedSpecs(preset)
                assertEquals("direct builder specs for $preset", expected, capture.builtBaseSpecs.single())
                assertEquals("assembled direct client specs for $preset", expected, capture.executingClientSpecs.single())
                if (preset == TlsPolicy.MODERN) {
                    assertSame(ConnectionSpec.MODERN_TLS, capture.builtBaseSpecs.single()[0])
                    assertSame(ConnectionSpec.CLEARTEXT, capture.builtBaseSpecs.single()[1])
                }
            } finally {
                origin.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun proxyBaseBuilderAssemblesExactSpecsForUndeclaredAndAllThreePresets() {
        for (preset in presets) {
            val origin = MockOriginServer { WireResponse(200, emptyMap(), "ok") }
            val proxy = MockHttpProxy()
            val recorder = HttpEventRecorder()
            val capture = SpecCapture()
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                    capture,
                ).use { http ->
                    val transport = httpProxyTransport(proxy, keyName = "preset-$preset")
                    if (preset == TlsPolicy.RESTRICTED) {
                        val failure = assertThrows(PackException::class.java) {
                            http.execute(
                                PackHttpRequest("GET", origin.baseUrl + "/proxy-spec"),
                                proxyTestCall("req-spec-proxy", PackRuntimeNetwork.Proxy(transport)),
                            )
                        }
                        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
                        assertEquals("restricted must not reach the plaintext proxy", 0, proxy.requests.size)
                        assertEquals(0, origin.requests.size)
                    } else {
                        val response = http.execute(
                            PackHttpRequest("GET", origin.baseUrl + "/proxy-spec"),
                            proxyTestCall("req-spec-proxy", PackRuntimeNetwork.Proxy(transport)),
                        )
                        try {
                            assertEquals(200, response.statusCode)
                            assertEquals("ok", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                        } finally {
                            response.close()
                        }
                        assertEquals(1, proxy.requests.size)
                        assertEquals(1, origin.requests.size)
                    }
                }
                val expected = expectedSpecs(preset)
                assertEquals("proxy base builder specs for $preset", expected, capture.builtBaseSpecs.single())
                assertEquals(
                    "assembled proxy base client specs for $preset",
                    expected,
                    capture.executingClientSpecs.single(),
                )
            } finally {
                proxy.close()
                origin.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun namedJarDerivedClientsInheritPresetSpecsOnDirectAndProxyPaths() {
        for (preset in presets) {
            val origin = MockOriginServer { WireResponse(200, emptyMap(), "ok") }
            val proxy = MockHttpProxy()
            val recorder = HttpEventRecorder()
            val capture = SpecCapture()
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                    capture,
                ).use { http ->
                    // Direct path, named cookie jar -> client().newBuilder().cookieJar(jar).
                    if (preset == TlsPolicy.RESTRICTED) {
                        val failure = assertThrows(PackException::class.java) {
                            http.execute(
                                PackHttpRequest("GET", origin.baseUrl + "/jar-direct", cookieJar = "alt"),
                                proxyTestCall("req-jar-direct"),
                            )
                        }
                        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
                    } else {
                        val response = http.execute(
                            PackHttpRequest("GET", origin.baseUrl + "/jar-direct", cookieJar = "alt"),
                            proxyTestCall("req-jar-direct"),
                        )
                        try {
                            assertEquals(200, response.statusCode)
                            response.bodyStream().readBytes()
                        } finally {
                            response.close()
                        }
                    }
                    // Proxy path, named cookie jar -> entry.base.newBuilder().cookieJar(jar).
                    val transport = httpProxyTransport(proxy, keyName = "jar-$preset")
                    if (preset == TlsPolicy.RESTRICTED) {
                        val failure = assertThrows(PackException::class.java) {
                            http.execute(
                                PackHttpRequest("GET", origin.baseUrl + "/jar-proxy", cookieJar = "alt"),
                                proxyTestCall("req-jar-proxy", PackRuntimeNetwork.Proxy(transport)),
                            )
                        }
                        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
                    } else {
                        val response = http.execute(
                            PackHttpRequest("GET", origin.baseUrl + "/jar-proxy", cookieJar = "alt"),
                            proxyTestCall("req-jar-proxy", PackRuntimeNetwork.Proxy(transport)),
                        )
                        try {
                            assertEquals(200, response.statusCode)
                            response.bodyStream().readBytes()
                        } finally {
                            response.close()
                        }
                    }
                }
                val expected = expectedSpecs(preset)
                // Direct base + proxy base builders.
                assertEquals("base builders for $preset", listOf(expected, expected), capture.builtBaseSpecs)
                // Direct named-jar derived client + proxy named-jar derived client.
                assertEquals(
                    "derived clients executing requests for $preset",
                    listOf(expected, expected),
                    capture.executingClientSpecs,
                )
                assertEquals(2, capture.executingCookieJars.size)
                assertSame(
                    "both derived clients share the named jar instance for $preset",
                    capture.executingCookieJars[0],
                    capture.executingCookieJars[1],
                )
                assertTrue(
                    "derived clients must not keep the base default jar for $preset",
                    capture.executingCookieJars.all { jar -> capture.builtBaseCookieJars.none { it === jar } },
                )
                if (preset == TlsPolicy.RESTRICTED) {
                    assertEquals("restricted named-jar clients never reach the origin", 0, origin.requests.size)
                    assertEquals("restricted named-jar clients never reach the plaintext proxy", 0, proxy.requests.size)
                } else {
                    assertEquals(2, origin.requests.size)
                    assertEquals(1, proxy.requests.size)
                }
            } finally {
                proxy.close()
                origin.close()
            }
        }
    }

    // ---- modern 与未声明一致、初始 HTTP 保留 ----

    @Test(timeout = 30_000)
    fun undeclaredAndModernMatchOkHttpDefaultsAndKeepInitialPlaintextHttp() {
        // OkHttp 5.4 DEFAULT_CONNECTION_SPECS is [MODERN_TLS, CLEARTEXT] (W0 bytecode check).
        val okHttpDefault = OkHttpClient.Builder().build().connectionSpecs
        assertEquals(defaultSpecs, okHttpDefault)
        assertSame(ConnectionSpec.MODERN_TLS, okHttpDefault[0])
        assertSame(ConnectionSpec.CLEARTEXT, okHttpDefault[1])

        for (preset in listOf<TlsPolicy?>(null, TlsPolicy.MODERN)) {
            val origin = MockOriginServer { WireResponse(200, emptyMap(), "plain") }
            val recorder = HttpEventRecorder()
            val capture = SpecCapture()
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                    capture,
                ).use { http ->
                    val response = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/initial-http"),
                        proxyTestCall("req-initial-plain"),
                    )
                    try {
                        assertEquals("initial explicit HTTP must stay allowed for $preset", 200, response.statusCode)
                        assertEquals("plain", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        response.close()
                    }
                }
                assertEquals(okHttpDefault, capture.builtBaseSpecs.single())
                assertEquals(okHttpDefault, capture.executingClientSpecs.single())
                assertSame(ConnectionSpec.MODERN_TLS, capture.builtBaseSpecs.single()[0])
                assertSame(ConnectionSpec.CLEARTEXT, capture.builtBaseSpecs.single()[1])
                assertEquals(1, origin.requests.size)
                assertEquals("GET", origin.requests.single().method)
                assertTrue(recorder.events.any { it.event == "http.completed" && it.status == 200 })
                assertEquals(0, recorder.events.count { it.event == "http.failed" || it.event == "http.denied" })
            } finally {
                origin.close()
            }
        }
    }

    // ---- restricted 明文拒绝与强 TLS ----

    @Test(timeout = 30_000)
    fun restrictedPresetRefusesPlaintextHttpBeforeAnyConnectionOnDirectAndProxyPaths() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "should-not-reach") }
        val proxy = MockHttpProxy(respond = { WireResponse(200, emptyMap(), "proxy-should-not-reach") })
        val recorder = HttpEventRecorder()
        try {
            presetClient(
                File(temp.newFolder(), "cookies.json"),
                allow("127.0.0.1"),
                recorder,
                TlsPolicy.RESTRICTED,
            ).use { http ->
                val direct = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/plain-direct"),
                        proxyTestCall("req-restricted-direct"),
                    )
                }
                assertEquals(PackErrorCode.IO_FAILED, direct.diagnostic.code)
                assertEquals("http", direct.diagnostic.path)

                val viaProxy = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/plain-proxy"),
                        proxyTestCall(
                            "req-restricted-proxy",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy, keyName = "restricted-plain")),
                        ),
                    )
                }
                assertEquals(PackErrorCode.IO_FAILED, viaProxy.diagnostic.code)
                assertEquals("http", viaProxy.diagnostic.path)
            }
            assertEquals("no plaintext request may reach the origin", 0, origin.requests.size)
            assertEquals("no plaintext request may reach the proxy", 0, proxy.requests.size)
            val failed = recorder.events.filter { it.event == "http.failed" }
            assertEquals(2, failed.size)
            assertTrue(failed.all { it.outcome == "IO_FAILED" })
            assertEquals(
                listOf("req-restricted-direct", "req-restricted-proxy"),
                failed.map { it.requestId },
            )
            assertEquals(0, recorder.events.count { it.event == "http.completed" })
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test(timeout = 30_000)
    fun restrictedPresetStillCompletesLoopbackHttpsWithinStrongParameters() {
        val secure = tlsOrigin { WireResponse(200, emptyMap(), "tls-ok") }
        val recorder = HttpEventRecorder()
        val capture = SpecCapture()
        try {
            presetClient(
                File(temp.newFolder(), "cookies.json"),
                allow("127.0.0.1"),
                recorder,
                TlsPolicy.RESTRICTED,
                capture,
                trust = LoopbackTls.trust::customize,
            ).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", secure.baseUrl + "/tls"),
                    proxyTestCall("req-restricted-tls"),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("tls-ok", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    response.close()
                }
            }
            assertEquals(listOf(restrictedSpecs), capture.builtBaseSpecs)
            assertEquals(listOf(restrictedSpecs), capture.executingClientSpecs)
            assertEquals(1, secure.requests.size)
            assertEquals(0, secure.plaintextAttempts.get())
        } finally {
            secure.close()
        }
    }

    // ---- 每档白名单拒绝／open 同意门不变 ----

    @Test(timeout = 30_000)
    fun whitelistRejectionIsUnchangedForEveryPreset() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "should-not-reach") }
        try {
            for (preset in presets) {
                val recorder = HttpEventRecorder()
                val capture = SpecCapture()
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                    capture,
                ).use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "http://localhost:${origin.port}/blocked"),
                            proxyTestCall("req-denied"),
                        )
                    }
                    assertEquals(
                        "allowlist denial must be unchanged for $preset",
                        PackErrorCode.PERMISSION_DENIED,
                        failure.diagnostic.code,
                    )
                    assertEquals("network", failure.diagnostic.path)
                    assertEquals(mapOf("host" to "localhost"), failure.diagnostic.details)
                }
                val denied = recorder.events.single { it.event == "http.denied" }
                assertEquals("PERMISSION_DENIED", denied.outcome)
                assertEquals("localhost", denied.targetHost)
                assertEquals("the denied hop never builds a client for $preset", 0, capture.builtBaseSpecs.size)
                assertEquals(0, capture.executingClientSpecs.size)
            }
            assertEquals(0, origin.requests.size)
        } finally {
            origin.close()
        }
    }

    @Test(timeout = 30_000)
    fun openNetworkConsentGateIsUnchangedForEveryPreset() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "ok") }
        try {
            for (preset in presets) {
                val recorder = HttpEventRecorder()
                val capture = SpecCapture()
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    NetworkPolicy.Open("preset-test"),
                    recorder,
                    preset,
                    capture,
                    openApproved = false,
                ).use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", origin.baseUrl + "/open"),
                            proxyTestCall("req-open"),
                        )
                    }
                    assertEquals(
                        "open network consent must be unchanged for $preset",
                        PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT,
                        failure.diagnostic.code,
                    )
                    assertEquals("network", failure.diagnostic.path)
                }
                val denied = recorder.events.single { it.event == "http.denied" }
                assertEquals("NETWORK_OPEN_REQUIRES_CONSENT", denied.outcome)
                assertEquals("open denial never builds a client for $preset", 0, capture.builtBaseSpecs.size)
            }
            assertEquals(0, origin.requests.size)
        } finally {
            origin.close()
        }
    }

    // ---- 代理认证／客户端缓存／错误投影批八回归 ----

    @Test(timeout = 30_000)
    fun proxyAuthenticationAndClientCacheStayUnchangedForCleartextPresets() {
        for (preset in cleartextPresets) {
            val origin = MockOriginServer { WireResponse(200, emptyMap(), "origin-ok") }
            val proxy = MockHttpProxy(
                respond = { request ->
                    if (request.header("proxy-authorization") == null) {
                        WireResponse(
                            407,
                            mapOf("Proxy-Authenticate" to "Basic realm=\"unit\""),
                            "",
                        )
                    } else {
                        null
                    }
                },
            )
            val recorder = HttpEventRecorder()
            val basic = Credentials.basic("batch8-user", "batch8-pass")
            val authCalls = CopyOnWriteArrayList<Triple<Int, Boolean, Int>>()
            val transport = httpProxyTransport(
                proxy,
                keyName = "auth-$preset",
                authorization = { code, hasAuthorization, challenges ->
                    authCalls += Triple(code, hasAuthorization, challenges)
                    if (code == 407 && !hasAuthorization && challenges == 1) basic else null
                },
            )
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                ).use { http ->
                    val network = PackRuntimeNetwork.Proxy(transport)
                    val first = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/auth"),
                        proxyTestCall("req-auth-1", network),
                    )
                    try {
                        assertEquals(200, first.statusCode)
                        assertEquals("origin-ok", first.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        first.close()
                    }
                    val afterFirst = http.cacheStats()
                    assertEquals("one cached proxy base client for $preset", 1, afterFirst.proxyClientCount)
                    assertFalse("direct client is not built for a proxy-only call", afterFirst.directClientCreated)

                    val second = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/auth-2"),
                        proxyTestCall("req-auth-2", network),
                    )
                    try {
                        assertEquals(200, second.statusCode)
                        second.bodyStream().readBytes()
                    } finally {
                        second.close()
                    }
                    val afterSecond = http.cacheStats()
                    assertEquals(
                        "same proxy key reuses one cached base client for $preset",
                        1,
                        afterSecond.proxyClientCount,
                    )
                    assertEquals(0, afterSecond.namedJarCount)
                }
                assertEquals("407 is retried exactly once per request for $preset", 4, proxy.requests.size)
                assertNull("first attempt carries no Proxy-Authorization", proxy.requests[0].header("Proxy-Authorization"))
                assertEquals(basic, proxy.requests[1].header("Proxy-Authorization"))
                assertEquals(basic, proxy.requests[3].header("Proxy-Authorization"))
                assertEquals(2, origin.requests.size)
                assertNull("credentials never reach the origin", origin.requests[0].header("Proxy-Authorization"))
                assertEquals(
                    listOf(Triple(407, false, 1), Triple(407, false, 1)),
                    authCalls,
                )
                assertEquals(2, recorder.events.count { it.event == "http.completed" })
                assertEquals(0, recorder.events.count { it.event == "http.failed" })
            } finally {
                proxy.close()
                origin.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun restrictedProxyAuthenticationOverConnectWithTlsStillWorks() {
        val secure = tlsOrigin { WireResponse(200, emptyMap(), "secure-through-proxy") }
        val proxy = MockHttpProxy()
        val recorder = HttpEventRecorder()
        val capture = SpecCapture()
        val basic = Credentials.basic("batch8-user", "batch8-pass")
        val transport = httpProxyTransport(
            proxy,
            keyName = "restricted-connect",
            authorization = { code, _, _ -> if (code == 407) basic else null },
        )
        try {
            presetClient(
                File(temp.newFolder(), "cookies.json"),
                allow("127.0.0.1"),
                recorder,
                TlsPolicy.RESTRICTED,
                capture,
                trust = LoopbackTls.trust::customize,
            ).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", secure.baseUrl + "/connect"),
                    proxyTestCall("req-restricted-connect", PackRuntimeNetwork.Proxy(transport)),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals(
                        "secure-through-proxy",
                        response.bodyStream().readBytes().toString(Charsets.UTF_8),
                    )
                } finally {
                    response.close()
                }
                assertEquals(1, http.cacheStats().proxyClientCount)
            }
            assertEquals(1, proxy.requests.size)
            assertTrue(proxy.requests.single().method.equals("CONNECT", ignoreCase = true))
            assertEquals(basic, proxy.requests.single().header("Proxy-Authorization"))
            assertEquals(1, secure.requests.size)
            assertEquals(0, secure.plaintextAttempts.get())
            assertEquals(listOf(restrictedSpecs), capture.builtBaseSpecs)
            assertEquals(listOf(restrictedSpecs), capture.executingClientSpecs)
            assertEquals(1, recorder.events.count { it.event == "http.completed" })
            assertEquals(0, recorder.events.count { it.event == "http.failed" })
        } finally {
            proxy.close()
            secure.close()
        }
    }

    @Test(timeout = 30_000)
    fun errorProjectionForProxyAuthAndConnectFailuresIsUnchangedByPresets() {
        // Persistent 407 -> PROXY_AUTH_FAILED after the single retry (cleartext presets).
        for (preset in cleartextPresets) {
            val proxy = MockHttpProxy(
                respond = {
                    WireResponse(407, mapOf("Proxy-Authenticate" to "Basic realm=\"unit\""), "")
                },
            )
            val recorder = HttpEventRecorder()
            val transport = httpProxyTransport(
                proxy,
                keyName = "persistent-$preset",
                authorization = { code, hasAuthorization, challenges ->
                    if (code == 407 && !hasAuthorization && challenges == 1) {
                        Credentials.basic("batch8-user", "batch8-pass")
                    } else {
                        null
                    }
                },
            )
            try {
                presetClient(
                    File(temp.newFolder(), "cookies.json"),
                    allow("127.0.0.1"),
                    recorder,
                    preset,
                ).use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "http://127.0.0.1:${proxy.port}/always-407"),
                            proxyTestCall("req-407-final", PackRuntimeNetwork.Proxy(transport)),
                        )
                    }
                    assertEquals(PackErrorCode.PROXY_AUTH_FAILED, failure.diagnostic.code)
                    assertEquals("http.proxy.auth", failure.diagnostic.path)
                }
                assertEquals("407 keeps its single retry for $preset", 2, proxy.requests.size)
                val failed = recorder.events.single { it.event == "http.failed" }
                assertEquals("PROXY_AUTH_FAILED", failed.outcome)
                assertEquals("req-407-final", failed.requestId)
                assertEquals(0, recorder.events.count { it.event == "http.completed" })
            } finally {
                proxy.close()
            }
        }

        // Connection failure to a closed proxy port -> IO_FAILED (cleartext presets)
        // and restricted short-circuits at the cleartext check with the same code shape.
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        for (preset in presets) {
            val recorder = HttpEventRecorder()
            val transport = TestTransport(
                keyName = "closed-proxy-$preset",
                endpoint = PackProxyEndpoint("http", "127.0.0.1", closedPort),
                proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", closedPort)),
            )
            presetClient(
                File(temp.newFolder(), "cookies.json"),
                allow("127.0.0.1"),
                recorder,
                preset,
            ).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", "http://127.0.0.1:1/closed-proxy"),
                        proxyTestCall("req-connect-fail-$preset", PackRuntimeNetwork.Proxy(transport)),
                    )
                }
                assertEquals(
                    "transport failure projection for $preset",
                    PackErrorCode.IO_FAILED,
                    failure.diagnostic.code,
                )
                assertEquals("http", failure.diagnostic.path)
            }
            val failed = recorder.events.single { it.event == "http.failed" }
            assertEquals("IO_FAILED", failed.outcome)
            assertEquals("req-connect-fail-$preset", failed.requestId)
        }
    }
}
