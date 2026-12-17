package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * §5.1 第 5 行：有界并发与 close。
 *
 * * latch 确定性交错构建/关闭：同键只发布一个 client；close 与建客户端同锁
 *   线性化；
 * * close 后不建新客户端、全部 owned dispatcher 释放、在途请求取消；
 * * 第 33 键拒绝已由 W1-A 的
 *   `PackHttpTransportContractTest#thirtyThirdProxyKeyIsRejectedWithoutBuildingOrEvicting`
 *   覆盖（本段复跑、不重复造）。
 */
class PackHttpClientConcurrencyContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun concurrentSameKeyBuildPublishesExactlyOneClient() {
        val gate = CountDownLatch(1)
        val key = GatedProxyKey("gated", gate)
        val transport = gatedTransport(key)
        val jar = PackCookieJar(File(temp.newFolder("jar"), "cookies.json"))
        val http = client()
        val firstResult = AtomicReference<OkHttpClient>()
        val secondResult = AtomicReference<OkHttpClient>()
        try {
            val first = Thread {
                firstResult.set(proxyClientFor(http, jar, transport))
            }
            first.isDaemon = true
            first.start()
            assertTrue("first thread must reach the cache-key hash", key.entered.await(5, TimeUnit.SECONDS))
            val second = Thread {
                secondResult.set(proxyClientFor(http, jar, transport))
            }
            second.isDaemon = true
            second.start()
            // The second thread is blocked entering the HTTP lock (the first
            // thread holds it while the key hash is latched).
            Thread.sleep(200)
            assertEquals("only one base client may be built", null, secondResult.get())
            gate.countDown()
            first.join(10_000)
            second.join(10_000)
            assertFalse(first.isAlive)
            assertFalse(second.isAlive)
            assertSame(
                "both callers must observe the single published client",
                firstResult.get(),
                secondResult.get(),
            )
            assertEquals(1, proxyClientsSize(http))
        } finally {
            gate.countDown()
            http.close()
        }
    }

    @Test
    fun closeWaitsForConcurrentBuildThenReleasesEverything() {
        val gate = CountDownLatch(1)
        val key = GatedProxyKey("close-gated", gate)
        val transport = gatedTransport(key)
        val jar = PackCookieJar(File(temp.newFolder("jar"), "cookies.json"))
        val http = client()
        val built = AtomicReference<OkHttpClient>()
        val buildFailure = AtomicReference<Throwable>()
        val closed = CountDownLatch(1)
        try {
            val builder = Thread {
                try {
                    built.set(proxyClientFor(http, jar, transport))
                } catch (error: Throwable) {
                    buildFailure.set(error)
                }
            }
            builder.isDaemon = true
            builder.start()
            assertTrue(key.entered.await(5, TimeUnit.SECONDS))
            val closer = Thread {
                http.close()
                closed.countDown()
            }
            closer.isDaemon = true
            closer.start()
            Thread.sleep(200)
            assertEquals(
                "close must wait for the in-lock build to finish",
                1L,
                closed.count,
            )
            gate.countDown()
            builder.join(10_000)
            closer.join(10_000)
            assertTrue("close completed", closed.await(1, TimeUnit.SECONDS))
            assertEquals(null, buildFailure.get())
            val client = built.get() ?: throw AssertionError("client was not built")
            assertTrue("close must release the dispatcher", client.dispatcher.executorService.isShutdown)
            assertEquals("close must clear the proxy table", 0, proxyClientsSize(http))

            // After close no new client may be built.
            val after = assertThrows(PackException::class.java) {
                http.execute(
                    PackHttpRequest("GET", "http://127.0.0.1:1/x"),
                    proxyTestCall("req-after-close", PackRuntimeNetwork.Proxy(transport)),
                )
            }
            assertEquals(PackErrorCode.CANCELLED, after.diagnostic.code)
            assertEquals(0, proxyClientsSize(http))
        } finally {
            gate.countDown()
            http.close()
        }
    }

    @Test
    fun closeCancelsInFlightProxyRequestAndReleasesResources() {
        val stall = StallingServer()
        val transport = TestTransport(
            keyName = "stall",
            endpoint = PackProxyEndpoint("http", "127.0.0.1", stall.port),
            proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", stall.port)),
        )
        val recorder = HttpEventRecorder()
        val http = client(recorder)
        val headersReceived = CountDownLatch(1)
        val readerDone = CountDownLatch(1)
        val readFailure = AtomicReference<Throwable>()
        try {
            val reader = Thread {
                var response: io.legado.pack.api.PackHttpResponse? = null
                try {
                    response = http.execute(
                        PackHttpRequest("GET", "http://127.0.0.1:${stall.port}/stall"),
                        proxyTestCall("req-in-flight", PackRuntimeNetwork.Proxy(transport)),
                    )
                    headersReceived.countDown()
                    val stream = response.bodyStream()
                    while (stream.read() >= 0) {
                        // Keep reading the stalled body; close() must cancel it.
                    }
                } catch (error: Throwable) {
                    readFailure.set(error)
                } finally {
                    runCatching { response?.close() }
                    readerDone.countDown()
                }
            }
            reader.isDaemon = true
            reader.start()
            assertTrue("proxy must accept the request", stall.accepted.await(5, TimeUnit.SECONDS))
            assertTrue("client must receive response headers", headersReceived.await(5, TimeUnit.SECONDS))
            http.close()
            assertTrue("in-flight read must be cancelled", readerDone.await(5, TimeUnit.SECONDS))
            val failure = readFailure.get()
            assertTrue(
                "close must terminate the in-flight read (cancelled or transport-level close), got: $failure",
                failure is java.io.IOException || failure is PackException,
            )
            assertTrue(
                "no in-flight request may hang after close",
                readerDone.await(1, TimeUnit.SECONDS),
            )
            assertEquals(0, proxyClientsSize(http))
        } finally {
            http.close()
            stall.close()
        }
        val terminal = recorder.events.filter { it.event == "http.failed" || it.event == "http.completed" }
        assertTrue("at most one terminal event", terminal.size <= 1)
    }

    @Test
    fun closedClientCreatesNoNewProxyClient() {
        val proxy = MockHttpProxy(respond = { WireResponse(200, emptyMap(), "never") })
        try {
            val transport = httpProxyTransport(proxy, keyName = "closed")
            val http = client()
            http.close()
            val failure = assertThrows(PackException::class.java) {
                http.execute(
                    PackHttpRequest("GET", "http://127.0.0.1:${proxy.port}/x"),
                    proxyTestCall("req-closed", PackRuntimeNetwork.Proxy(transport)),
                )
            }
            assertEquals(PackErrorCode.CANCELLED, failure.diagnostic.code)
            assertTrue(failure.diagnostic.message.contains("closed"))
            assertEquals(0, proxyClientsSize(http))
            assertEquals("closed client must not connect", 0, proxy.requests.size)
        } finally {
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

    private fun gatedTransport(key: GatedProxyKey): TestTransport = TestTransport(
        keyName = "gated",
        endpoint = PackProxyEndpoint("http", "127.0.0.1", 1),
        proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 1)),
        key = key,
    )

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
        try {
            return method.invoke(http, jar, transport) as OkHttpClient
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun proxyClientsSize(http: PackHttpClientImpl): Int {
        val field = PackHttpClientImpl::class.java.getDeclaredField("proxyClients")
        field.isAccessible = true
        return (field.get(http) as Map<*, *>).size
    }

    /**
     * Minimal HTTP proxy that answers with headers and one body byte, then holds
     * the socket open until the client cancels.
     */
    private class StallingServer : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val accepted = CountDownLatch(1)
        private val connections = AtomicInteger()
        private val thread = Thread({ loop() }, "stall-proxy").apply {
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
                connections.incrementAndGet()
                try {
                    WireHttp.readRequest(socket)
                    accepted.countDown()
                    val output = socket.getOutputStream()
                    output.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    output.write(0x41)
                    output.flush()
                    // Wait until the client closes/cancels the connection.
                    while (!serverSocket.isClosed) {
                        val read = socket.getInputStream().read()
                        if (read < 0) break
                    }
                } catch (_: Exception) {
                    // Client cancellation closes the socket; nothing to assert.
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