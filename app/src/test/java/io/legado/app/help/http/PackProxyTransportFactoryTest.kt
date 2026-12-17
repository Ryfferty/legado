package io.legado.app.help.http

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackId
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.RevisionId
import io.legado.pack.diagnostics.PackHttpEvent
import io.legado.pack.diagnostics.PackMetricsTracker
import io.legado.pack.primitives.PackEpochGuard
import io.legado.pack.primitives.PackHttpClientImpl
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * §5.1 第 1/2 行（app 真实工件侧）：`PackProxyTransportFactory` + 真实
 * `PackHttpClientImpl`。
 *
 * * 宿主的 `HostProxyCacheKey`：同配置重复解析键相等、换凭证键必变，toString
 *   不含凭证；
 * * 真实 HTTP 代理 transport 端到端：Direct 只见目标，Proxy 在代理见
 *   absolute-form 且目标收到同内容，认证头不达目标；
 * * 真实 SOCKS5 RFC1929 假服务一例：05/02 协商、01 认证、CONNECT 目标域名/
 *   端口正确、返回目标数据；
 * * wrong password 明确 PROXY_AUTH_FAILED、不直连。
 */
class PackProxyTransportFactoryTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun httpTransportHidesCredentialsAndCacheKeyTracksCredentialIdentity() {
        val config = parseProxyConfig("http://user:pass@127.0.0.1:3128")
        val transport = PackProxyTransportFactory.create(config)
        assertEquals("http://127.0.0.1:3128", transport.endpoint.toString())
        assertEquals(Proxy.Type.HTTP, transport.proxy.type())
        assertEquals(
            InetSocketAddress("127.0.0.1", 3128),
            transport.proxy.address(),
        )
        assertEquals("HostProxyTransport(http://127.0.0.1:3128)", transport.toString())
        assertFalse(transport.toString().contains("user"))
        assertFalse(transport.toString().contains("pass"))
        assertFalse(transport.cacheKey.toString().contains("user"))
        assertFalse(transport.cacheKey.toString().contains("pass"))

        val same = PackProxyTransportFactory.create(
            parseProxyConfig("http://user:pass@127.0.0.1:3128"),
        )
        assertEquals("same config must produce an equal cache key", transport.cacheKey, same.cacheKey)
        assertEquals(transport.cacheKey.hashCode(), same.cacheKey.hashCode())

        val otherPassword = PackProxyTransportFactory.create(
            parseProxyConfig("http://user:other@127.0.0.1:3128"),
        )
        assertNotEquals(
            "different credentials must produce a different cache key",
            transport.cacheKey,
            otherPassword.cacheKey,
        )
        val otherPort = PackProxyTransportFactory.create(
            parseProxyConfig("http://user:pass@127.0.0.1:3129"),
        )
        assertNotEquals(transport.cacheKey, otherPort.cacheKey)

        val basic = Credentials.basic("user", "pass")
        assertEquals(basic, transport.httpAuthorization(407, false, 1))
        assertEquals(null, transport.httpAuthorization(407, true, 1))
        assertEquals(null, transport.httpAuthorization(407, false, 2))
        assertEquals(null, transport.httpAuthorization(200, false, 1))

        val socks = PackProxyTransportFactory.create(
            parseProxyConfig("socks5://socks-user:socks-pass@127.0.0.1:1080"),
        )
        assertSame(Proxy.NO_PROXY, socks.proxy)
        assertNotNull(socks.socketFactory)
        assertNotNull(socks.dnsLookup)
        assertEquals("socks5://127.0.0.1:1080", socks.endpoint.toString())
        assertEquals(null, socks.httpAuthorization(407, false, 1))
        assertFalse(socks.toString().contains("socks-user"))
    }

    @Test
    fun httpProxyRoundTripUsesAbsoluteFormAndOriginSeesTheSameBody() {
        val origin = AppMockOriginServer {
            AppWireResponse(200, emptyMap(), "factory-body")
        }
        val proxy = AppMockHttpProxy()
        val recorder = AppHttpEventRecorder()
        val transport = PackProxyTransportFactory.create(
            parseProxyConfig("http://batch8-user:batch8-pass@127.0.0.1:${proxy.port}"),
        )
        try {
            appProxyClient(recorder).use { http ->
                val direct = http.execute(
                    PackHttpRequest("GET", origin.baseUrl + "/factory"),
                    appProxyCall("req-direct"),
                )
                try {
                    assertEquals("factory-body", direct.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    direct.close()
                }
                assertEquals("Direct must not touch the proxy", 0, proxy.requests.size)
                assertEquals(1, origin.requests.size)

                val proxied = http.execute(
                    PackHttpRequest("GET", origin.baseUrl + "/factory"),
                    appProxyCall("req-proxy", PackRuntimeNetwork.Proxy(transport)),
                )
                try {
                    assertEquals(200, proxied.statusCode)
                    assertEquals("factory-body", proxied.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    proxied.close()
                }
            }
            assertEquals(1, proxy.requests.size)
            assertEquals(
                "HTTP proxy must receive absolute-form",
                origin.baseUrl + "/factory",
                proxy.requests.single().target,
            )
            assertEquals(2, origin.requests.size)
            origin.requests.forEach { request ->
                assertEquals(
                    "host credentials must never reach the target",
                    null,
                    request.header("Proxy-Authorization"),
                )
            }
            val selected = recorder.events.filter { it.event == "http.transport.selected" }
            assertEquals(2, selected.size)
            assertEquals("direct", selected.first { it.requestId == "req-direct" }.transport)
            val proxyEvent = selected.first { it.requestId == "req-proxy" }
            assertEquals("proxy", proxyEvent.transport)
            assertEquals("http://127.0.0.1:${proxy.port}", proxyEvent.proxyEndpoint)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun socks5Rfc1929AuthenticatedRoundTripUsesRealHostArtifacts() {
        val username = "BATCH8-SOCKS-USER-4d1e"
        val password = "BATCH8-SOCKS-PASS-8a2f"
        val origin = AppMockOriginServer {
            AppWireResponse(200, emptyMap(), "socks-body")
        }
        val socks = MockSocks5Server(username, password)
        val recorder = AppHttpEventRecorder()
        val transport = PackProxyTransportFactory.create(
            parseProxyConfig("socks5://$username:$password@127.0.0.1:${socks.port}"),
        )
        try {
            assertSame(Proxy.NO_PROXY, transport.proxy)
            appProxyClient(recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", origin.baseUrl + "/socks"),
                    appProxyCall("req-socks", PackRuntimeNetwork.Proxy(transport)),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("socks-body", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    response.close()
                }
            }
            assertEquals("greeting must offer exactly username/password", listOf(5, 1, 2), socks.greetings.single().map { it.toInt() and 0xff })
            assertEquals(listOf(username to password), socks.credentialsSeen)
            assertEquals(
                "CONNECT must carry the target host and port seen by the client",
                listOf("127.0.0.1" to origin.port),
                socks.connectTargets,
            )
            assertEquals(1, origin.requests.size)
            val selected = recorder.events.single { it.event == "http.transport.selected" }
            assertEquals("proxy", selected.transport)
            assertEquals("socks5://127.0.0.1:${socks.port}", selected.proxyEndpoint)
            assertEquals(1, recorder.events.count { it.event == "http.completed" })
        } finally {
            socks.close()
            origin.close()
        }
    }

    @Test
    fun socks5WrongPasswordIsProxyAuthFailedWithoutDirectFallback() {
        val origin = AppMockOriginServer {
            AppWireResponse(200, emptyMap(), "must-not-be-reached")
        }
        val socks = MockSocks5Server("BATCH8-RIGHT-USER", "BATCH8-RIGHT-PASS")
        val recorder = AppHttpEventRecorder()
        val transport = PackProxyTransportFactory.create(
            parseProxyConfig(
                "socks5://BATCH8-RIGHT-USER:BATCH8-WRONG-PASS@127.0.0.1:${socks.port}",
            ),
        )
        try {
            appProxyClient(recorder).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/wrong-pass"),
                        appProxyCall("req-wrong-pass", PackRuntimeNetwork.Proxy(transport)),
                    )
                }
                assertEquals(PackErrorCode.PROXY_AUTH_FAILED, failure.diagnostic.code)
                assertEquals("http.proxy.auth", failure.diagnostic.path)
            }
            assertEquals("no direct fallback may reach the origin", 0, origin.requests.size)
            assertEquals("authentication was attempted exactly once", 1, socks.rejectedAuthCount.get())
            assertTrue(socks.credentialsSeen.contains("BATCH8-RIGHT-USER" to "BATCH8-WRONG-PASS"))
            val failed = recorder.events.single { it.event == "http.failed" }
            assertEquals("PROXY_AUTH_FAILED", failed.outcome)
            assertEquals("req-wrong-pass", failed.requestId)
        } finally {
            socks.close()
            origin.close()
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun appProxyClient(recorder: AppHttpEventRecorder): PackHttpClientImpl =
        PackHttpClientImpl(
            policy = NetworkPolicy.Allowlist(listOf(DomainPattern.require("127.0.0.1"))),
            openNetworkApproved = true,
            cookieFile = File(temp.newFolder(), "cookies.json"),
            limits = PackResourceLimits(maxHttpResponseBytes = 4096),
            guard = PackEpochGuard { true },
            tracker = PackMetricsTracker(),
            onDiagnostic = { requestId, diagnostic ->
                recorder.diagnostics += requestId to diagnostic
            },
            onHttpEvent = { _, event -> recorder.events += event },
        )

    /**
     * App tests cannot call the pack-internal six-parameter constructor directly;
     * use the JVM overload reflectively (same layer used by W1-A's ABI tests).
     */
    private fun appProxyCall(
        requestId: String,
        network: PackRuntimeNetwork = PackRuntimeNetwork.Direct,
        deadlineNanos: Long = System.nanoTime() + 60_000_000_000L,
        cancellation: CancellationSignal = CancellationSignal(),
    ): PackCallContext {
        val constructor = PackCallContext::class.java.getDeclaredConstructor(
            String::class.java,
            PackRef::class.java,
            PackCaller::class.java,
            java.lang.Long.TYPE,
            CancellationSignal::class.java,
            PackRuntimeNetwork::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance(
            requestId,
            PackRef(
                id = PackId.require("app-proxy"),
                revision = RevisionId.require("a".repeat(64)),
                epoch = 1L,
            ),
            PackCaller.Source("source-key"),
            deadlineNanos,
            cancellation,
            network,
        )
    }

    private class AppHttpEventRecorder {
        val events: MutableList<PackHttpEvent> = CopyOnWriteArrayList()
        val diagnostics: MutableList<Pair<String?, io.legado.pack.api.PackDiagnostic>> =
            CopyOnWriteArrayList()
    }
}