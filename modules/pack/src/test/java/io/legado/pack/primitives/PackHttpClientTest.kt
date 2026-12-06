package io.legado.pack.primitives

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackHttpResponse
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.TestPacks
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class PackHttpClientTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
    }

    private fun client(
        policy: NetworkPolicy,
        approved: Boolean = true,
        limits: PackResourceLimits = PackResourceLimits(maxHttpResponseBytes = 1024),
        cookieFile: File = File(temp.newFolder(), "cookies.json"),
    ): PackHttpClientImpl = PackHttpClientImpl(
        policy = policy,
        openNetworkApproved = approved,
        cookieFile = cookieFile,
        limits = limits,
        guard = PackEpochGuard { true },
        tracker = PackMetricsTracker(),
    )

    private fun call(): PackCallContext = PackCallContext.after(
        requestId = "req-http",
        packRef = TestPacks.ref("http-pack", 'a'),
        caller = PackCaller.Host,
        timeoutMs = 5_000,
    )

    @Test
    fun getRequestUsesHeadersAndReturnsBody() {
        val server = TestHttpServer { request ->
            if (request.path == "/hello") {
                TestHttpServer.Response(
                    status = 200,
                    headers = mapOf("X-Reply" to "yes", "Content-Type" to "text/plain"),
                    body = "world",
                )
            } else {
                TestHttpServer.Response(404, emptyMap(), "")
            }
        }
        try {
            val response = client(allowLocalhost()).execute(
                PackHttpRequest(
                    method = "GET",
                    url = server.baseUrl + "/hello",
                    headers = mapOf("X-Input" to listOf("v")),
                ),
                call(),
            )
            try {
                assertEquals(200, response.statusCode)
                assertEquals("world", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                assertEquals(
                    listOf("yes"),
                    response.headers.entries.firstOrNull { it.key.equals("X-Reply", ignoreCase = true) }?.value,
                )
            } finally {
                response.close()
            }
            assertEquals(1, server.requests.size)
            assertEquals("v", server.requests.single().headers["X-Input"])
        } finally {
            server.close()
        }
    }

    @Test
    fun redirectToHostOutsideAllowlistIsRejectedPerHop() {
        val server = TestHttpServer { request ->
            when (request.path) {
                "/start" -> TestHttpServer.Response(
                    302,
                    mapOf("Location" to "http://example.com/secret"),
                    "",
                )

                else -> TestHttpServer.Response(200, emptyMap(), "secret")
            }
        }
        try {
            try {
                client(allowLocalhost()).execute(
                    PackHttpRequest("GET", server.baseUrl + "/start", followRedirects = true),
                    call(),
                )
                fail("expected redirect policy failure")
            } catch (e: PackException) {
                assertEquals(PackErrorCode.PERMISSION_DENIED, e.diagnostic.code)
            }
            assertEquals(1, server.requests.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun sameHostRedirectIsFollowedAndFinalUrlIsReported() {
        val server = TestHttpServer { request ->
            when (request.path) {
                "/start" -> TestHttpServer.Response(302, mapOf("Location" to "/final"), "")
                "/final" -> TestHttpServer.Response(200, emptyMap(), "done")
                else -> TestHttpServer.Response(404, emptyMap(), "")
            }
        }
        try {
            val response = client(allowLocalhost()).execute(
                PackHttpRequest("GET", server.baseUrl + "/start", followRedirects = true),
                call(),
            )
            try {
                assertEquals(200, response.statusCode)
                assertEquals("done", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                assertTrue(response.finalUrl.endsWith("/final"))
            } finally {
                response.close()
            }
            assertEquals(2, server.requests.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun responseSizeLimitIsEnforced() {
        val server = TestHttpServer {
            TestHttpServer.Response(200, emptyMap(), "x".repeat(4_096))
        }
        try {
            try {
                client(allowLocalhost()).execute(
                    PackHttpRequest(
                        method = "GET",
                        url = server.baseUrl + "/big",
                        maxResponseBytes = 512,
                    ),
                    call(),
                )
                fail("expected response limit failure")
            } catch (e: PackException) {
                assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, e.diagnostic.code)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun networkNoneAndUnapprovedOpenAreDeniedBeforeConnecting() {
        val server = TestHttpServer {
            TestHttpServer.Response(200, emptyMap(), "unexpected")
        }
        try {
            try {
                client(NetworkPolicy.None).execute(
                    PackHttpRequest("GET", server.baseUrl + "/x"),
                    call(),
                )
                fail("expected network deny")
            } catch (e: PackException) {
                assertEquals(PackErrorCode.PERMISSION_DENIED, e.diagnostic.code)
            }
            try {
                client(NetworkPolicy.Open("dynamic"), approved = false).execute(
                    PackHttpRequest("GET", server.baseUrl + "/x"),
                    call(),
                )
                fail("expected open-network consent failure")
            } catch (e: PackException) {
                assertEquals(PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT, e.diagnostic.code)
            }
            assertEquals(0, server.requests.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun hostControlledHeadersAreRejected() {
        try {
            client(allowLocalhost()).execute(
                PackHttpRequest(
                    method = "GET",
                    url = "http://127.0.0.1:1/x",
                    headers = mapOf("Host" to listOf("evil.example")),
                ),
                call(),
            )
            fail("expected invalid header failure")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.INVALID_REQUEST, e.diagnostic.code)
        }
    }

    @Test
    fun cookiesAreIsolatedPerPackAndPersisted() {
        val directory = temp.newFolder("cookie-packs")
        val fileA = File(directory, "a.json")
        val fileB = File(directory, "b.json")
        val url = "http://localhost/app".toHttpUrl()
        val cookie = Cookie.parse(url, "sid=abc; Path=/")!!
        val jarA = PackCookieJar(fileA)
        val jarB = PackCookieJar(fileB)
        jarA.saveFromResponse(url, listOf(cookie))
        assertTrue(jarB.loadForRequest(url).isEmpty())
        assertEquals("abc", jarA.loadForRequest(url).single().value)
        assertTrue(fileA.isFile)

        val reloaded = PackCookieJar(fileA)
        assertEquals("abc", reloaded.loadForRequest(url).single().value)
    }

    @Test
    fun defaultJarBehaviorIsUnchangedWithoutCookieJarName() {
        val directory = temp.newFolder("default-jar")
        val cookieFile = File(directory, "cookies.json")
        val server = cookieEchoServer()
        try {
            client(allowLocalhost(), cookieFile = cookieFile).use { first ->
                first.get(server, "/login/legacy").close()
            }
            // Only the legacy default jar file exists, with the legacy name.
            assertEquals(listOf("cookies.json"), directory.list()!!.toList())
            client(allowLocalhost(), cookieFile = cookieFile).use { second ->
                assertEquals("sid=legacy", second.echo(server, jar = null))
                assertEquals("", second.echo(server, jar = "unrelated"))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun namedJarsAreIsolatedFromEachOtherAndFromDefaultJar() {
        val directory = temp.newFolder("named-jars")
        val server = cookieEchoServer()
        try {
            client(allowLocalhost(), cookieFile = File(directory, "cookies.json")).use { http ->
                http.get(server, "/login/alice", cookieJar = "acct-a").close()
                // Serial cross-read must be impossible in both directions.
                assertEquals("", http.echo(server, jar = "acct-b"))
                assertEquals("", http.echo(server, jar = null))
                assertEquals("sid=alice", http.echo(server, jar = "acct-a"))
                http.get(server, "/login/bob", cookieJar = "acct-b").close()
                assertEquals("sid=bob", http.echo(server, jar = "acct-b"))
                assertEquals("sid=alice", http.echo(server, jar = "acct-a"))
                assertEquals("", http.echo(server, jar = null))
            }
            assertTrue(File(directory, "acct-a.json").isFile)
            assertTrue(File(directory, "acct-b.json").isFile)
        } finally {
            server.close()
        }
    }

    @Test
    fun redirectsKeepCookiesInsideTheOwningJar() {
        val directory = temp.newFolder("redirect-jars")
        val server = TestHttpServer { request ->
            when (request.path) {
                "/start" -> TestHttpServer.Response(
                    302,
                    mapOf(
                        "Location" to "/target",
                        "Set-Cookie" to "sid=hopper; Path=/",
                    ),
                    "",
                )

                "/target" -> TestHttpServer.Response(200, emptyMap(), request.headers["Cookie"] ?: "")
                "/echo" -> TestHttpServer.Response(200, emptyMap(), request.headers["Cookie"] ?: "")
                else -> TestHttpServer.Response(404, emptyMap(), "")
            }
        }
        try {
            client(allowLocalhost(), cookieFile = File(directory, "cookies.json")).use { http ->
                val response = http.get(server, "/start", cookieJar = "hop-a")
                try {
                    assertEquals(200, response.statusCode)
                    assertTrue(response.finalUrl.endsWith("/target"))
                    assertEquals("sid=hopper", response.bodyStream().readBytes().toString(Charsets.UTF_8))
                } finally {
                    response.close()
                }
                // The cookie set on the redirect hop belongs to hop-a only.
                assertEquals("", http.echo(server, jar = "hop-b"))
                assertEquals("", http.echo(server, jar = null))
                assertEquals("sid=hopper", http.echo(server, jar = "hop-a"))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun namedJarPersistsAcrossClientInstances() {
        val directory = temp.newFolder("persist-jars")
        val cookieFile = File(directory, "cookies.json")
        val server = cookieEchoServer()
        try {
            client(allowLocalhost(), cookieFile = cookieFile).use { first ->
                first.get(server, "/login/alice", cookieJar = "acct-a").close()
            }
            client(allowLocalhost(), cookieFile = cookieFile).use { second ->
                assertEquals("sid=alice", second.echo(server, jar = "acct-a"))
                assertEquals("", second.echo(server, jar = "acct-b"))
                assertEquals("", second.echo(server, jar = null))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun cookieClearEmptiesMemoryAndDiskOfOneJarOnly() {
        val directory = temp.newFolder("clear-jars")
        val server = cookieEchoServer()
        try {
            client(allowLocalhost(), cookieFile = File(directory, "cookies.json")).use { http ->
                http.get(server, "/login/alice", cookieJar = "acct-a").close()
                http.get(server, "/login/legacy").close()
                assertEquals("sid=alice", http.echo(server, jar = "acct-a"))
                assertEquals("sid=legacy", http.echo(server, jar = null))

                http.cookieClear("acct-a")
                assertEquals("", http.echo(server, jar = "acct-a"))
                // Clearing one jar must leave other jars untouched.
                assertEquals("sid=legacy", http.echo(server, jar = null))
                val cleared = File(directory, "acct-a.json").readText(Charsets.UTF_8)
                assertTrue("persisted jar must be empty: $cleared", cleared.contains("\"cookies\":[]"))

                http.cookieClear(null)
                assertEquals("", http.echo(server, jar = null))
                assertTrue(File(directory, "cookies.json").readText(Charsets.UTF_8).contains("\"cookies\":[]"))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun invalidCookieJarNamesAreRejectedExplicitly() {
        val directory = temp.newFolder("bad-names")
        val cookieFile = File(directory, "cookies.json")
        val badNames = listOf(
            "", " ", " x", "x ", ".", "..", ".hidden", "trail.",
            "a/b", "/abs", "a\\b", "..\\escape", "../escape", "a:b", "a b",
            "a\tb", "a\u0000b", "cookies", "Cookies", "COOKIES",
            "A".repeat(65), "中文",
        )
        for (name in badNames) {
            client(allowLocalhost(), cookieFile = cookieFile).use { http ->
                val request = PackHttpRequest("GET", "http://127.0.0.1:1/x", cookieJar = name)
                val executeFailure = org.junit.Assert.assertThrows(
                    PackException::class.java,
                ) { http.execute(request, call()) }
                assertEquals("name '$name' must be rejected", PackErrorCode.INVALID_REQUEST, executeFailure.diagnostic.code)
                val clearFailure = org.junit.Assert.assertThrows(
                    PackException::class.java,
                ) { http.cookieClear(name) }
                assertEquals(PackErrorCode.INVALID_REQUEST, clearFailure.diagnostic.code)
            }
        }
        // No jar file was created anywhere: rejection is explicit, not a
        // fallback that wrote a normalized or truncated name.
        assertEquals(emptyList<String>(), directory.list()!!.toList())
        assertEquals(listOf("bad-names"), temp.root.list()!!.toList())
    }

    @Test
    fun namedJarCountIsCappedAtEight() {
        val directory = temp.newFolder("cap-jars")
        client(allowLocalhost(), cookieFile = File(directory, "cookies.json")).use { http ->
            repeat(PackHttpClientImpl.MaxNamedJars) { index -> http.cookieClear("jar-$index") }
            assertEquals(PackHttpClientImpl.MaxNamedJars, directory.list()!!.size)
            val failure = org.junit.Assert.assertThrows(
                PackException::class.java,
            ) { http.cookieClear("overflow") }
            assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
            // The default jar is not part of the named-jar budget.
            http.cookieClear(null)
        }
        assertEquals(PackHttpClientImpl.MaxNamedJars + 1, directory.list()!!.size)
    }

    @Test(timeout = 30_000)
    fun concurrentRequestsAcrossJarsDoNotCrossPollute() {
        val directory = temp.newFolder("concurrent-jars")
        val server = cookieEchoServer()
        val http = client(allowLocalhost(), cookieFile = File(directory, "cookies.json"))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val echoCount = 8
            val futures = listOf("acct-a" to "alice", "acct-b" to "bob").map { (jar, who) ->
                pool.submit(
                    java.util.concurrent.Callable {
                        http.get(server, "/login/$who", cookieJar = jar).close()
                        List(echoCount) { http.echo(server, jar) }
                    },
                )
            }
            val results = futures.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(List(echoCount) { "sid=alice" }, results[0])
            assertEquals(List(echoCount) { "sid=bob" }, results[1])
        } finally {
            pool.shutdownNow()
            http.close()
            server.close()
        }
    }

    @Test
    fun closedAndInactiveClientsFailClosedAcrossJars() {
        val directory = temp.newFolder("closed-jars")
        val server = cookieEchoServer()
        try {
            val http = client(allowLocalhost(), cookieFile = File(directory, "cookies.json"))
            http.get(server, "/login/alice", cookieJar = "acct-a").close()
            http.close()
            val executeFailure = org.junit.Assert.assertThrows(
                PackException::class.java,
            ) { http.execute(PackHttpRequest("GET", server.baseUrl + "/echo", cookieJar = "acct-a"), call()) }
            assertEquals(PackErrorCode.CANCELLED, executeFailure.diagnostic.code)
            val clearFailure = org.junit.Assert.assertThrows(
                PackException::class.java,
            ) { http.cookieClear("acct-a") }
            assertEquals(PackErrorCode.CANCELLED, clearFailure.diagnostic.code)
            val defaultClearFailure = org.junit.Assert.assertThrows(
                PackException::class.java,
            ) { http.cookieClear(null) }
            assertEquals(PackErrorCode.CANCELLED, defaultClearFailure.diagnostic.code)

            // An inactive epoch fails the same way before anything is touched.
            val stale = PackHttpClientImpl(
                policy = allowLocalhost(),
                openNetworkApproved = true,
                cookieFile = File(directory, "cookies.json"),
                limits = PackResourceLimits(maxHttpResponseBytes = 1024),
                guard = PackEpochGuard { false },
                tracker = PackMetricsTracker(),
            )
            org.junit.Assert.assertThrows(
                PackCancelledException::class.java,
            ) { stale.cookieClear(null) }
            org.junit.Assert.assertThrows(
                PackCancelledException::class.java,
            ) { stale.execute(PackHttpRequest("GET", server.baseUrl + "/echo", cookieJar = "stale"), call()) }
            stale.close()
        } finally {
            server.close()
        }
    }

    /** Sets `sid=<who>` on /login/<who> and echoes the Cookie header on /echo. */
    private fun cookieEchoServer(): TestHttpServer = TestHttpServer { request ->
        when {
            request.path.startsWith("/login/") -> TestHttpServer.Response(
                200,
                mapOf("Set-Cookie" to "sid=${request.path.removePrefix("/login/")}; Path=/"),
                "",
            )

            request.path == "/echo" -> TestHttpServer.Response(200, emptyMap(), request.headers["Cookie"] ?: "")
            else -> TestHttpServer.Response(404, emptyMap(), "")
        }
    }

    private fun PackHttpClientImpl.get(server: TestHttpServer, path: String, cookieJar: String? = null):
        PackHttpResponse =
        execute(PackHttpRequest("GET", server.baseUrl + path, cookieJar = cookieJar), call())

    private fun PackHttpClientImpl.echo(server: TestHttpServer, jar: String?): String =
        get(server, "/echo", cookieJar = jar).use { response ->
            response.bodyStream().readBytes().toString(Charsets.UTF_8)
        }

    private fun allowLocalhost(): NetworkPolicy = NetworkPolicy.Allowlist(
        listOf(DomainPattern.require("127.0.0.1")),
    )

    private class TestHttpServer(
        private val handler: (Request) -> Response,
    ) : AutoCloseable {

        data class Request(
            val method: String,
            val path: String,
            val headers: Map<String, String>,
        )

        data class Response(
            val status: Int,
            val headers: Map<String, String>,
            val body: String,
        )

        private val serverSocket = ServerSocket(
            0,
            50,
            InetAddress.getByName("127.0.0.1"),
        )
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"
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

        private fun handle(socket: java.net.Socket) {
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
                path = parts[1].substringBefore('?'),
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
            output.write(head.toString().toByteArray(StandardCharsets.US_ASCII))
            output.write(body)
            output.flush()
        }

        override fun close() {
            serverSocket.close()
            thread.interrupt()
        }
    }
}