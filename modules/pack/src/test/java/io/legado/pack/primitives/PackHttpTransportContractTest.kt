package io.legado.pack.primitives

import io.legado.pack.TestPacks
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackJsHttpJson
import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.diagnostics.PackHttpEvent
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch-8 G-proxy mechanism tests owned by W1-A (the full mock HTTP/SOCKS5
 * matrix is the W2-A deliverable):
 * * the execute-layer `Proxy-Authorization` block covers both the DEX direct
 *   caller and a request decoded by the (unchanged) JS protocol;
 * * a host proxy transport actually receives absolute-form traffic and the
 *   proxied response cannot leak hop-by-hop `Proxy-Authorization` headers;
 * * `PackRuntimeNetwork.Unavailable` fails only at the HTTP primitive;
 * * the per-scope 32 proxy-key budget rejects the 33rd key without building a
 *   client, evicting or sending a request;
 * * same-key reuse / named-jar derivation share the base pool through the
 *   internal test-visible client table (read-only reflection, no JS backdoor);
 * * events carry a non-null requestId, hop, transport and a proxy endpoint only
 *   on proxy paths, with exactly one terminal event per response;
 * * `REQUEST_FIELDS` stays the original seven fields and `proxy` remains an
 *   unknown-field INVALID_REQUEST.
 */
class PackHttpTransportContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val callCounter = AtomicInteger()

    @Test
    fun packageProvidedProxyAuthorizationIsRejectedForDexAndJsPaths() {
        val recorder = Recorder()
        val server = TestHttpServer { TestHttpServer.Response(200, emptyMap(), "unexpected") }
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                for (headerName in listOf("Proxy-Authorization", "proxy-authorization")) {
                    val failure = assertThrows(PackException::class.java) {
                        http.execute(
                            PackHttpRequest(
                                method = "GET",
                                url = server.baseUrl + "/x",
                                headers = mapOf(headerName to listOf("Basic c2VjcmV0OnNlY3JldA==")),
                            ),
                            call(),
                        )
                    }
                    assertEquals(PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
                    assertTrue(failure.diagnostic.message.contains("controlled by the host"))
                }

                // The JS protocol layer still accepts the header name (header
                // allowlist unchanged); the execute layer is the single block
                // shared by JS and DEX callers.
                val decoded = PackJsHttpJson.decodeRequest(
                    """{"method":"GET","url":"${server.baseUrl}/x",""" +
                        """"headers":{"Proxy-Authorization":"Basic c2VjcmV0"}}""",
                )
                val jsFailure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest(
                            method = decoded.method,
                            url = decoded.url,
                            headers = decoded.headers,
                        ),
                        call(),
                    )
                }
                assertEquals(PackErrorCode.INVALID_REQUEST, jsFailure.diagnostic.code)
            }
            assertEquals("no request may reach the target", 0, server.requests.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun jsRequestFieldsStayTheOriginalSevenAndProxyIsUnknown() {
        val field = PackJsHttpJson::class.java.getDeclaredField("REQUEST_FIELDS")
        field.isAccessible = true
        val fields = field.get(PackJsHttpJson) as Set<*>
        assertEquals(
            setOf(
                "method",
                "url",
                "headers",
                "bodyBase64",
                "followRedirects",
                "maxResponseBytes",
                "cookieJar",
            ),
            fields,
        )
        val failure = assertThrows(PackException::class.java) {
            PackJsHttpJson.decodeRequest(
                """{"method":"GET","url":"http://example.invalid/","proxy":"http://p:1"}""",
            )
        }
        assertEquals(PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
    }

    @Test
    fun directRequestEmitsSelectedAndExactlyOneCompletedEventWithRequestId() {
        val recorder = Recorder()
        val server = TestHttpServer { TestHttpServer.Response(200, emptyMap(), "world") }
        try {
            val call = call()
            client(allow("127.0.0.1"), recorder).use { http ->
                val response = http.execute(PackHttpRequest("GET", server.baseUrl + "/hello"), call)
                try {
                    assertEquals("world", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    response.close()
                }
            }
            assertTrue(recorder.events.isNotEmpty())
            assertTrue(recorder.events.all { it.requestId == call.requestId })
            val selected = recorder.events.single { it.event == "http.transport.selected" }
            assertEquals("direct", selected.transport)
            assertNull(selected.proxyEndpoint)
            assertEquals(0, selected.hop)
            assertEquals("GET", selected.method)
            assertEquals("127.0.0.1", selected.targetHost)
            assertEquals("selected", selected.outcome)
            val completed = recorder.events.filter { it.event == "http.completed" }
            assertEquals(1, completed.size)
            assertEquals(200, completed.single().status)
            assertEquals("ok", completed.single().outcome)
            assertNotNull(completed.single().elapsedMs)
            assertEquals(0, recorder.events.count { it.event == "http.failed" || it.event == "http.denied" })
        } finally {
            server.close()
        }
    }

    @Test
    fun httpProxyTransportReceivesAbsoluteFormAndStripsProxyAuthorizationResponseHeader() {
        val recorder = Recorder()
        val proxy = TestHttpServer { request ->
            assertEquals("http://example.invalid/hello", request.path)
            TestHttpServer.Response(
                status = 200,
                headers = mapOf(
                    "Proxy-Authorization" to "Basic should-be-stripped",
                    "X-Proxy-Reply" to "yes",
                ),
                body = "proxied-body",
            )
        }
        try {
            val transport = FakeTransport(
                key = "http-proxy",
                endpoint = PackProxyEndpoint("http", "127.0.0.1", proxy.port),
                proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)),
            )
            client(allow("example.invalid"), recorder).use { http ->
                val response = http.execute(
                    PackHttpRequest("GET", "http://example.invalid/hello"),
                    call(PackRuntimeNetwork.Proxy(transport)),
                )
                try {
                    assertEquals(200, response.statusCode)
                    assertEquals("proxied-body", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                    assertTrue(
                        "proxy hop-by-hop header must be stripped",
                        response.headers.keys.none { it.equals("Proxy-Authorization", ignoreCase = true) },
                    )
                    assertEquals(
                        listOf("yes"),
                        response.headers.entries
                            .first { it.key.equals("X-Proxy-Reply", ignoreCase = true) }
                            .value,
                    )
                } finally {
                    response.close()
                }
            }
            assertEquals(1, proxy.requests.size)
            val selected = recorder.events.single { it.event == "http.transport.selected" }
            assertEquals("proxy", selected.transport)
            assertEquals("http://127.0.0.1:${proxy.port}", selected.proxyEndpoint)
            assertEquals("example.invalid", selected.targetHost)
            assertEquals(1, recorder.events.count { it.event == "http.completed" })
        } finally {
            proxy.close()
        }
    }

    @Test
    fun unavailableNetworkFailsOnlyAtTheHttpPrimitive() {
        val recorder = Recorder()
        val server = TestHttpServer { TestHttpServer.Response(200, emptyMap(), "unexpected") }
        try {
            val unavailable = PackRuntimeNetwork.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_INVALID_CONFIG,
                    message = "代理配置被宿主解析器拒绝",
                    path = "http.proxy",
                ),
            )
            val call = call(unavailable)
            client(allow("127.0.0.1"), recorder).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(PackHttpRequest("GET", server.baseUrl + "/x"), call)
                }
                assertEquals(PackErrorCode.PROXY_INVALID_CONFIG, failure.diagnostic.code)
                assertEquals("http.proxy", failure.diagnostic.path)
                assertTrue(
                    "fixed message must not echo the raw proxy string",
                    !failure.diagnostic.message.contains("://"),
                )
            }
            assertEquals(0, server.requests.size)
            val denied = recorder.events.single { it.event == "http.denied" }
            assertEquals("PROXY_INVALID_CONFIG", denied.outcome)
            assertEquals(call.requestId, denied.requestId)
            assertEquals(0, recorder.events.count { it.event == "http.transport.selected" })
        } finally {
            server.close()
        }
    }

    @Test
    fun thirtyThirdProxyKeyIsRejectedWithoutBuildingOrEvicting() {
        val recorder = Recorder()
        val server = TestHttpServer { TestHttpServer.Response(200, emptyMap(), "unexpected") }
        try {
            client(allow("127.0.0.1"), recorder).use { http ->
                repeat(PackHttpClientImpl.MaxProxyClients) { index ->
                    val transport = unreachableProxyTransport("key-$index")
                    try {
                        http.execute(
                            PackHttpRequest("GET", server.baseUrl + "/x"),
                            call(PackRuntimeNetwork.Proxy(transport)),
                        )
                    } catch (_: PackException) {
                        // The entry is created before OkHttp connects; the connect
                        // itself fails fast on loopback. Only the table matters here.
                    }
                }
                assertEquals(PackHttpClientImpl.MaxProxyClients, proxyClientsSize(http))
                val targetRequestsBefore = server.requests.size

                val overflow = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", server.baseUrl + "/x"),
                        call(PackRuntimeNetwork.Proxy(unreachableProxyTransport("key-overflow"))),
                    )
                }
                assertEquals(PackErrorCode.PROXY_CLIENT_LIMIT, overflow.diagnostic.code)
                assertEquals("http.proxy.cache", overflow.diagnostic.path)
                assertEquals(PackHttpClientImpl.MaxProxyClients, proxyClientsSize(http))
                assertEquals(targetRequestsBefore, server.requests.size)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun sameProxyKeyReusesCachedClientAndNamedJarsShareTheBasePool() {
        val transport = unreachableProxyTransport("reuse-key")
        val jarA = PackCookieJar(File(temp.newFolder("jar-a"), "a.json"))
        val jarB = PackCookieJar(File(temp.newFolder("jar-b"), "b.json"))
        val http = PackHttpClientImpl(
            policy = allow("127.0.0.1"),
            openNetworkApproved = true,
            cookieFile = File(temp.newFolder("default"), "cookies.json"),
            limits = PackResourceLimits(maxHttpResponseBytes = 1024),
            guard = PackEpochGuard { true },
            tracker = PackMetricsTracker(),
        )
        lateinit var a1: OkHttpClient
        try {
            val method = PackHttpClientImpl::class.java.getDeclaredMethod(
                "clientFor",
                PackCookieJar::class.java,
                PackProxyTransport::class.java,
            )
            method.isAccessible = true
            a1 = method.invoke(http, jarA, transport) as OkHttpClient
            val a2 = method.invoke(http, jarA, transport) as OkHttpClient
            assertSame("same key + same jar must reuse the derived client", a1, a2)
            val b1 = method.invoke(http, jarB, transport) as OkHttpClient
            assertTrue(a1 !== b1)
            assertSame("named-jar derivation must share the base pool", a1.connectionPool, b1.connectionPool)
            assertSame("named-jar derivation must share the base dispatcher", a1.dispatcher, b1.dispatcher)

            val otherKey = method.invoke(http, jarA, unreachableProxyTransport("other-key")) as OkHttpClient
            assertTrue("different proxy key must not share a client", a1 !== otherKey)
        } finally {
            http.close()
        }
        assertTrue("close must release the owned dispatcher", a1.dispatcher.executorService.isShutdown)
    }

    @Test
    fun responseLimitFailureEmitsExactlyOneTerminalFailedEvent() {
        val recorder = Recorder()
        val server = TestHttpServer { TestHttpServer.Response(200, emptyMap(), "x".repeat(64)) }
        try {
            val call = call()
            client(allow("127.0.0.1"), recorder).use { http ->
                val failure = assertThrows(PackException::class.java) {
                    http.execute(
                        PackHttpRequest("GET", server.baseUrl + "/big", maxResponseBytes = 10),
                        call,
                    )
                }
                assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
            }
            assertEquals(1, recorder.events.count { it.event == "http.failed" })
            assertEquals(0, recorder.events.count { it.event == "http.completed" })
            val failed = recorder.events.single { it.event == "http.failed" }
            assertEquals("IMPORT_LIMIT_EXCEEDED", failed.outcome)
            assertEquals(call.requestId, failed.requestId)
        } finally {
            server.close()
        }
    }

    // --- helpers ------------------------------------------------------------

    private class Recorder {
        val events = CopyOnWriteArrayList<PackHttpEvent>()
        @Suppress("unused")
        val diagnostics = CopyOnWriteArrayList<Pair<String?, PackDiagnostic>>()
    }

    private fun call(network: PackRuntimeNetwork = PackRuntimeNetwork.Direct): PackCallContext =
        PackCallContext(
            requestId = "req-proxy-${callCounter.incrementAndGet()}",
            packRef = TestPacks.ref("proxy-pack", 'a'),
            caller = PackCaller.Source("source-key", null),
            deadlineNanos = System.nanoTime() + 60_000_000_000L,
            cancellation = CancellationSignal(),
            runtimeNetwork = network,
        )

    private fun client(
        policy: NetworkPolicy,
        recorder: Recorder,
    ): PackHttpClientImpl = PackHttpClientImpl(
        policy = policy,
        openNetworkApproved = true,
        cookieFile = File(temp.newFolder(), "cookies.json"),
        limits = PackResourceLimits(maxHttpResponseBytes = 1024),
        guard = PackEpochGuard { true },
        tracker = PackMetricsTracker(),
        onDiagnostic = { requestId, diagnostic -> recorder.diagnostics += requestId to diagnostic },
        onHttpEvent = { _, event -> recorder.events += event },
    )

    private fun allow(vararg hosts: String): NetworkPolicy = NetworkPolicy.Allowlist(
        hosts.map { DomainPattern.require(it) },
    )

    private fun unreachableProxyTransport(key: String): PackProxyTransport = FakeTransport(
        key = key,
        endpoint = PackProxyEndpoint("http", "127.0.0.1", 1),
        proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)),
    )

    private fun proxyClientsSize(http: PackHttpClientImpl): Int {
        val field = PackHttpClientImpl::class.java.getDeclaredField("proxyClients")
        field.isAccessible = true
        return (field.get(http) as Map<*, *>).size
    }

    private fun httpDispatchShutdown(
        transport: PackProxyTransport,
        jar: PackCookieJar,
    ): Boolean {
        val http = PackHttpClientImpl(
            policy = allow("127.0.0.1"),
            openNetworkApproved = true,
            cookieFile = File(temp.newFolder(), "cookies.json"),
            limits = PackResourceLimits(maxHttpResponseBytes = 1024),
            guard = PackEpochGuard { true },
            tracker = PackMetricsTracker(),
        )
        val method = PackHttpClientImpl::class.java.getDeclaredMethod(
            "clientFor",
            PackCookieJar::class.java,
            PackProxyTransport::class.java,
        )
        method.isAccessible = true
        val client = method.invoke(http, jar, transport) as OkHttpClient
        http.close()
        return client.dispatcher.executorService.isShutdown
    }

    private class FakeKey(private val name: String) : PackProxyCacheKey {
        override fun equals(other: Any?): Boolean = other is FakeKey && name == other.name
        override fun hashCode(): Int = name.hashCode()
        override fun toString(): String = "FakeKey($name)"
    }

    private class FakeTransport(
        key: String,
        override val endpoint: PackProxyEndpoint,
        override val proxy: Proxy,
        override val socketFactory: javax.net.SocketFactory? = null,
        override val dnsLookup: ((String) -> List<InetAddress>)? = null,
    ) : PackProxyTransport {
        override val cacheKey: PackProxyCacheKey = FakeKey(key)

        override fun httpAuthorization(
            code: Int,
            hasAuthorization: Boolean,
            consecutiveChallenges: Int,
        ): String? = null

        override fun toString(): String = "FakeTransport($endpoint)"
    }

    private class TestHttpServer(
        private val handler: (Request) -> Response,
    ) : AutoCloseable {

        data class Request(
            val method: String,
            val path: String,
            val requestLine: String,
            val headers: Map<String, String>,
        )

        data class Response(
            val status: Int,
            val headers: Map<String, String>,
            val body: String,
        )

        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val baseUrl: String = "http://127.0.0.1:$port"
        val requests: MutableList<Request> = CopyOnWriteArrayList()
        private val thread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    serverSocket.accept().use { socket -> handle(socket) }
                } catch (_: Exception) {
                    if (serverSocket.isClosed) break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        private fun handle(socket: Socket) {
            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8),
            )
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim()] = line.substring(separator + 1).trim()
                }
            }
            val request = Request(
                method = parts[0],
                path = parts[1],
                requestLine = requestLine,
                headers = headers,
            )
            requests += request
            val response = try {
                handler(request)
            } catch (_: Exception) {
                Response(500, emptyMap(), "")
            }
            val body = response.body.toByteArray(StandardCharsets.UTF_8)
            val output = socket.getOutputStream()
            val statusText = when (response.status) {
                200 -> "OK"
                302 -> "Found"
                407 -> "Proxy Authentication Required"
                404 -> "Not Found"
                else -> "Error"
            }
            val head = StringBuilder()
                .append("HTTP/1.1 ${response.status} $statusText\r\n")
                .append("Content-Length: ${body.size}\r\n")
                .append("Connection: close\r\n")
            response.headers.forEach { (name, value) ->
                if (!name.equals("Content-Length", ignoreCase = true) &&
                    !name.equals("Connection", ignoreCase = true)
                ) {
                    head.append(name).append(": ").append(value).append("\r\n")
                }
            }
            head.append("\r\n")
            output.write(head.toString().toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }

        override fun close() {
            serverSocket.close()
            thread.interrupt()
        }
    }
}