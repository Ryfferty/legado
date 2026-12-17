package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackRuntimeNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * §5.1 第 1 行（pack 侧）：同一 mock 目标 + 同一 body 的 Direct／HTTP 代理双请求。
 *
 * * Direct 请求只出现在目标服务器；
 * * HTTP 代理请求以 absolute-form 出现在代理，目标收到同内容；
 * * CONNECT 隧道用于 https 目标（TLS 失败仍证明代理线级已收到 CONNECT）；
 * * 成功事件 transport／出口不同（Direct 无 proxyEndpoint，Proxy 有规范
 *   `scheme://host:port`），包自填 Proxy-Authorization 不进入目标。
 *
 * SOCKS5 RFC1929 的「app 真实工件 + pack 真实 client」在
 * `io.legado.app.help.http.PackProxyTransportFactoryTest`。
 */
class PackHttpProxyContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun directAndHttpProxyRequestsReachTheSameMockTargetWithSameBody() {
        val origin = MockOriginServer { WireResponse(200, mapOf("X-Origin" to "yes"), "same-body") }
        val proxy = MockHttpProxy()
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val direct = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/dual"),
                        proxyTestCall("req-direct"),
                    )
                    try {
                        assertEquals(200, direct.statusCode)
                        assertEquals("same-body", direct.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        direct.close()
                    }
                    assertEquals("direct must not touch the proxy", 0, proxy.requests.size)
                    assertEquals(1, origin.requests.size)

                    val proxied = http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/dual"),
                        proxyTestCall(
                            "req-proxy",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                        ),
                    )
                    try {
                        assertEquals(200, proxied.statusCode)
                        assertEquals("same-body", proxied.bodyStream().readBytes().toString(Charsets.UTF_8))
                    } finally {
                        proxied.close()
                    }
                }

            assertEquals("proxy must see exactly the proxied request", 1, proxy.requests.size)
            val proxiedLine = proxy.requests.single()
            assertTrue(
                "HTTP proxy must receive absolute-form, got: ${proxiedLine.requestLine}",
                proxiedLine.target == origin.baseUrl + "/dual",
            )
            assertEquals("both requests reach the target", 2, origin.requests.size)
            origin.requests.forEach { request ->
                assertNull(
                    "Proxy-Authorization must never reach the target",
                    request.header("Proxy-Authorization"),
                )
            }

            val selected = recorder.events.filter { it.event == "http.transport.selected" }
            assertEquals(2, selected.size)
            val directEvent = selected.first { it.requestId == "req-direct" }
            assertEquals("direct", directEvent.transport)
            assertNull(directEvent.proxyEndpoint)
            assertEquals("127.0.0.1", directEvent.targetHost)
            val proxyEvent = selected.first { it.requestId == "req-proxy" }
            assertEquals("proxy", proxyEvent.transport)
            assertEquals("http://127.0.0.1:${proxy.port}", proxyEvent.proxyEndpoint)
            assertEquals("127.0.0.1", proxyEvent.targetHost)
            assertEquals(
                "each call completes exactly once",
                listOf("req-direct", "req-proxy"),
                recorder.events.filter { it.event == "http.completed" }.map { it.requestId },
            )
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun httpProxyConnectIsUsedForHttpsTargets() {
        // A CONNECT proxy that accepts the tunnel and closes: the client fails at
        // TLS, which also proves the wire-level CONNECT reached the proxy.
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
                                "req-connect",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                            ),
                        )
                    }
                    // 失败归类由 PackHttpProxyErrorContractTest 断言；这里只证明 CONNECT
                    // 线级到达代理且目标没有收到任何直连。
                    assertTrue(failure.diagnostic.code.wire.isNotEmpty())
                }
            val connect = proxy.requests.single()
            assertTrue("proxy must receive CONNECT", connect.method.equals("CONNECT", ignoreCase = true))
            assertEquals("127.0.0.1:${origin.port}", connect.target)
            assertEquals("no direct TLS connection may reach the origin", 0, origin.requests.size)
            val selected = recorder.events.single { it.event == "http.transport.selected" }
            assertEquals("proxy", selected.transport)
            assertEquals("http://127.0.0.1:${proxy.port}", selected.proxyEndpoint)
            val failed = recorder.events.single { it.event == "http.failed" }
            assertTrue("failed outcome must carry a stable wire code", failed.outcome.isNotEmpty())
            assertEquals("req-connect", failed.requestId)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    private fun allow(vararg hosts: String): NetworkPolicy = NetworkPolicy.Allowlist(
        hosts.map { DomainPattern.require(it) },
    )
}