package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import javax.net.SocketFactory

/**
 * §5.1 第 4 行（pack 侧）：按代理键复用客户端。
 *
 * * 同配置（同 cacheKey）+ 同 jar → 同 client identity、同基础 pool；
 * * 不同代理键（不同凭证在宿主键里表现为不同 cacheKey）→ 不同 client；
 * * 认证 SOCKS5 是 `Proxy.NO_PROXY` 的 Proxy 旁载，与 Direct 结构性不同；
 * * 同代理不同命名 jar → 共享基础 pool/dispatcher，但 Cookie 隔离；
 * * 不同 scope（不同包/epoch 的 PackHttpClientImpl 实例）永不共享表项。
 *
 * 「同配置重复解析键相等／换凭证键必变」的宿主键语义见
 * `io.legado.app.help.http.PackProxyTransportFactoryTest`。
 */
class PackProxyClientReuseContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun sameProxyKeyAndSameJarReuseTheSameClientAndPool() {
        val transport = TestTransport(
            keyName = "reuse",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", 1),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 1)),
        )
        val jar = PackCookieJar(File(temp.newFolder("jar"), "cookies.json"))
        val http = client()
        try {
            val a1 = proxyClientFor(http, jar, transport)
            val a2 = proxyClientFor(http, jar, transport)
            assertSame("same key + same jar must reuse the same client", a1, a2)
            assertSame("reuse must keep the same connection pool", a1.connectionPool, a2.connectionPool)
            assertSame("reuse must keep the same dispatcher", a1.dispatcher, a2.dispatcher)
            assertEquals(1, proxyClientsSize(http))
        } finally {
            http.close()
        }
    }

    @Test
    fun differentProxyKeysAndCredentialsDoNotShareClients() {
        val jar = PackCookieJar(File(temp.newFolder("jar"), "cookies.json"))
        val sameEndpointKeyA = TestTransport(
            keyName = "credential-a",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", 9),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 9)),
        )
        // Same server address, different cache key == different credentials in
        // the host key (HostProxyCacheKey equals includes ProxyConfig.credentials).
        val sameEndpointKeyB = TestTransport(
            keyName = "credential-b",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", 9),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 9)),
        )
        val otherProxy = TestTransport(
            keyName = "other-proxy",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", 10),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 10)),
        )
        val http = client()
        try {
            val a = proxyClientFor(http, jar, sameEndpointKeyA)
            val b = proxyClientFor(http, jar, sameEndpointKeyB)
            val c = proxyClientFor(http, jar, otherProxy)
            assertNotSame("a different cache key must not reuse the client", a, b)
            assertNotSame(a.connectionPool, b.connectionPool)
            assertNotSame(a, c)
            assertEquals(3, proxyClientsSize(http))
        } finally {
            http.close()
        }
    }

    @Test
    fun authenticatedSocks5NoProxyClientIsDistinctFromDirect() {
        val jar = PackCookieJar(File(temp.newFolder("jar"), "cookies.json"))
        val socks = TestTransport(
            keyName = "socks-auth",
            endpoint = PackProxyEndpoint("socks5", "127.0.0.1", 1080),
            proxy = Proxy.NO_PROXY,
            socketFactory = StubSocketFactory(),
            dnsLookup = { host -> listOf(InetAddress.getByAddress(host, byteArrayOf(0, 0, 0, 0))) },
        )
        val http = client()
        try {
            val socksClient = proxyClientFor(http, jar, socks)
            val directClient = directClientFor(http, jar)
            assertSame(
                "authenticated SOCKS5 transport must stay NO_PROXY on the wire",
                Proxy.NO_PROXY,
                socksClient.proxy,
            )
            assertNotSame(
                "authenticated SOCKS5 must not share a client with Direct",
                directClient,
                socksClient,
            )
            assertNotSame(directClient.connectionPool, socksClient.connectionPool)
            assertEquals("only the proxy key enters the proxy table", 1, proxyClientsSize(http))
        } finally {
            http.close()
        }
    }

    @Test
    fun separateScopesNeverShareProxyClients() {
        val transport = TestTransport(
            keyName = "scope-key",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", 11),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 11)),
        )
        val jarA = PackCookieJar(File(temp.newFolder("scope-a"), "cookies.json"))
        val jarB = PackCookieJar(File(temp.newFolder("scope-b"), "cookies.json"))
        val first = client()
        val second = client()
        val a: OkHttpClient
        val b: OkHttpClient
        try {
            a = proxyClientFor(first, jarA, transport)
            b = proxyClientFor(second, jarB, transport)
            assertNotSame(
                "proxy clients must be scoped to the pack revision/epoch (one impl per scope)",
                a,
                b,
            )
            assertNotSame(a.connectionPool, b.connectionPool)
            assertEquals(1, proxyClientsSize(first))
            assertEquals(1, proxyClientsSize(second))
            first.close()
            assertTrue("closing one scope releases its dispatcher", a.dispatcher.executorService.isShutdown)
            assertFalse(
                "closing one scope must not touch another scope's resources",
                b.dispatcher.executorService.isShutdown,
            )
        } finally {
            first.close()
            second.close()
        }
        assertTrue(b.dispatcher.executorService.isShutdown)
    }

    @Test
    fun sameProxyDifferentJarsSharePoolButKeepCookiesIsolated() {
        val proxy = MockHttpProxy(
            respond = { request ->
                when {
                    request.target.endsWith("/set") -> WireResponse(
                        status = 200,
                        headers = mapOf("Set-Cookie" to "session=jar-a; Path=/"),
                        body = "set",
                    )

                    else -> WireResponse(200, emptyMap(), request.header("Cookie") ?: "")
                }
            },
        )
        val transport = httpProxyTransport(proxy, keyName = "cookie-proxy")
        val recorder = HttpEventRecorder()
        val http = client(recorder = recorder)
        try {
            assertEquals("set", executeText(http, transport, "http://127.0.0.1:${proxy.port}/set", "acct-a"))
            assertEquals(
                "jar A must keep its cookie",
                "session=jar-a",
                executeText(http, transport, "http://127.0.0.1:${proxy.port}/echo", "acct-a"),
            )
            assertEquals(
                "jar B must not see jar A's cookie",
                "",
                executeText(http, transport, "http://127.0.0.1:${proxy.port}/echo", "acct-b"),
            )

            val jarA = namedJar(http, "acct-a")
            val jarB = namedJar(http, "acct-b")
            assertNotSame(jarA, jarB)
            val clientA = proxyClientFor(http, jarA, transport)
            val clientB = proxyClientFor(http, jarB, transport)
            assertNotSame(clientA, clientB)
            assertSame(
                "named jars of one proxy key share the base pool",
                clientA.connectionPool,
                clientB.connectionPool,
            )
            assertSame(clientA.dispatcher, clientB.dispatcher)
            assertSame("derived client A keeps its jar", jarA, clientA.cookieJar)
            assertSame("derived client B keeps its jar", jarB, clientB.cookieJar)
        } finally {
            http.close()
            proxy.close()
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun client(recorder: HttpEventRecorder = HttpEventRecorder()): PackHttpClientImpl =
        PackHttpClientImpl(
            policy = NetworkPolicy.Allowlist(listOf(DomainPattern.require("127.0.0.1"))),
            openNetworkApproved = true,
            cookieFile = File(temp.newFolder(), "cookies.json"),
            limits = PackResourceLimits(maxHttpResponseBytes = 1024),
            guard = PackEpochGuard { true },
            tracker = PackMetricsTracker(),
            onDiagnostic = { requestId, diagnostic -> recorder.diagnostics += requestId to diagnostic },
            onHttpEvent = { _, event -> recorder.events += event },
        )

    private fun executeText(
        http: PackHttpClientImpl,
        transport: PackProxyTransport,
        url: String,
        jar: String,
    ): String {
        val response = http.execute(
            PackHttpRequest("GET", url, cookieJar = jar),
            proxyTestCall("cookie-$jar-$url", PackRuntimeNetwork.Proxy(transport)),
        )
        return response.use { it.bodyStream().readBytes().toString(Charsets.UTF_8) }
    }

    private fun namedJar(http: PackHttpClientImpl, name: String): PackCookieJar {
        val field = PackHttpClientImpl::class.java.getDeclaredField("namedJars")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val named = field.get(http) as LinkedHashMap<String, PackCookieJar>
        return named[name] ?: throw AssertionError("named jar '$name' was not resolved")
    }

    private fun proxyClientFor(
        http: PackHttpClientImpl,
        jar: PackCookieJar,
        transport: PackProxyTransport,
    ): OkHttpClient {
        val method = PackHttpClientImpl::class.java.getDeclaredMethod(
            "clientFor",
            PackCookieJar::class.java,
            PackProxyTransport::class.java,
        )
        method.isAccessible = true
        return method.invoke(http, jar, transport) as OkHttpClient
    }

    private fun directClientFor(http: PackHttpClientImpl, jar: PackCookieJar): OkHttpClient {
        val method = PackHttpClientImpl::class.java.getDeclaredMethod(
            "clientFor",
            PackCookieJar::class.java,
        )
        method.isAccessible = true
        return method.invoke(http, jar) as OkHttpClient
    }

    private fun proxyClientsSize(http: PackHttpClientImpl): Int {
        val field = PackHttpClientImpl::class.java.getDeclaredField("proxyClients")
        field.isAccessible = true
        return (field.get(http) as Map<*, *>).size
    }
}