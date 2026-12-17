package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackRuntimeNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * §5.1 第 3 行（pack 侧）：逐跳白名单与 None/Open 原码。
 *
 * 代理只改变传输，不扩大权限：目标 URL host 的准入在每一跳都先于代理选择／
 * 连接；第二跳被拒时代理只收到第一跳；None/Open 未确认保持原错误码与路径。
 */
class PackHttpProxyAllowlistContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun redirectToHostOutsideAllowlistIsDeniedOnSecondHopWithProxyOnlySeeingTheFirst() {
        val proxy = MockHttpProxy(
            respond = { request ->
                if (request.target.endsWith("/start")) {
                    WireResponse(
                        status = 302,
                        headers = mapOf("Location" to "http://blocked.invalid/secret"),
                        body = "",
                    )
                } else {
                    WireResponse(200, emptyMap(), "should-not-be-reached")
                }
            },
        )
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest(
                                "GET",
                                "http://127.0.0.1:${proxy.port}/start",
                                followRedirects = true,
                            ),
                            proxyTestCall(
                                "req-hop",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                            ),
                        )
                    }
                    assertEquals(PackErrorCode.PERMISSION_DENIED, failure.diagnostic.code)
                    assertEquals("network", failure.diagnostic.path)
                    assertEquals(
                        "blocked.invalid",
                        failure.diagnostic.details["host"],
                    )
                }
            assertEquals(
                "the proxy may only receive the first hop",
                1,
                proxy.requests.size,
            )
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("PERMISSION_DENIED", denied.outcome)
            assertEquals(1, denied.hop)
            assertEquals("req-hop", denied.requestId)
            assertEquals(1, recorder.events.count { it.event == "http.transport.selected" })
            assertEquals(0, recorder.events.count { it.event == "http.completed" })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun nonePolicyRejectsBeforeProxyOrTargetConnection() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "unexpected") }
        val proxy = MockHttpProxy()
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(
                File(temp.newFolder(), "cookies.json"),
                NetworkPolicy.None,
                recorder,
            ).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/x"),
                        proxyTestCall(
                            "req-none",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                        ),
                    )
                }
                assertEquals(PackErrorCode.PERMISSION_DENIED, failure.diagnostic.code)
                assertEquals("network", failure.diagnostic.path)
            }
            assertEquals(0, proxy.requests.size)
            assertEquals(0, origin.requests.size)
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("PERMISSION_DENIED", denied.outcome)
            assertEquals("req-none", denied.requestId)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun openPolicyWithoutConsentRejectsBeforeConnection() {
        val origin = MockOriginServer { WireResponse(200, emptyMap(), "unexpected") }
        val proxy = MockHttpProxy()
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(
                cookieFile = File(temp.newFolder(), "cookies.json"),
                policy = NetworkPolicy.Open("dynamic"),
                recorder = recorder,
                openApproved = false,
            ).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", origin.baseUrl + "/x"),
                        proxyTestCall(
                            "req-open",
                            PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                        ),
                    )
                }
                assertEquals(
                    PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT,
                    failure.diagnostic.code,
                )
                assertEquals("network", failure.diagnostic.path)
            }
            assertEquals(0, proxy.requests.size)
            assertEquals(0, origin.requests.size)
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("NETWORK_OPEN_REQUIRES_CONSENT", denied.outcome)
            assertEquals("req-open", denied.requestId)
        } finally {
            proxy.close()
            origin.close()
        }
    }

    @Test
    fun wildcardAllowlistPermitsSubdomainThroughProxy() {
        val proxy = MockHttpProxy(
            respond = { request ->
                WireResponse(200, emptyMap(), "wildcard-ok:${request.target}")
            },
        )
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(
                File(temp.newFolder(), "cookies.json"),
                allow("*.example.invalid"),
                recorder,
            ).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", "http://a.example.invalid/legal"),
                    proxyTestCall(
                        "req-wildcard",
                        PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                    ),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals(
                        "wildcard-ok:http://a.example.invalid/legal",
                        response.bodyStream().readBytes().toString(Charsets.UTF_8),
                    )
                } finally {
                    response.close()
                }
            }
            assertEquals(1, proxy.requests.size)
            assertEquals("http://a.example.invalid/legal", proxy.requests.single().target)
            val selected = recorder.events.single { it.event == "http.transport.selected" }
            assertEquals("a.example.invalid", selected.targetHost)
            assertEquals(1, recorder.events.count { it.event == "http.completed" })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun proxyEndpointIsNotATargetWhitelistBypass() {
        // The proxy address is host-chosen; only the target host needs to be in
        // the allowlist. A pack must not be able to reach an unlisted target by
        // naming an allowed proxy.
        val proxy = MockHttpProxy(respond = { WireResponse(200, emptyMap(), "should-not-happen") })
        val recorder = HttpEventRecorder()
        try {
            proxyTestClient(File(temp.newFolder(), "cookies.json"), allow("127.0.0.1"), recorder)
                .use { http ->
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest("GET", "http://target.invalid/x"),
                            proxyTestCall(
                                "req-target-denied",
                                PackRuntimeNetwork.Proxy(httpProxyTransport(proxy)),
                            ),
                        )
                    }
                    assertEquals(PackErrorCode.PERMISSION_DENIED, failure.diagnostic.code)
                    assertEquals("target.invalid", failure.diagnostic.details["host"])
                }
            assertEquals("no connection may reach the proxy", 0, proxy.requests.size)
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("PERMISSION_DENIED", denied.outcome)
            assertEquals("target.invalid", denied.targetHost)
        } finally {
            proxy.close()
        }
    }

    private fun allow(vararg hosts: String): NetworkPolicy = NetworkPolicy.Allowlist(
        hosts.map { DomainPattern.require(it) },
    )
}