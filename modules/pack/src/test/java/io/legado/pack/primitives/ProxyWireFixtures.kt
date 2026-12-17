package io.legado.pack.primitives

import io.legado.pack.TestPacks
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.diagnostics.PackHttpEvent
import io.legado.pack.diagnostics.PackMetricsTracker
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * 批八 W2-A 本机 loopback mock 夹具（pack 模块侧）：
 * * 真实 raw-socket 目标服务器与 HTTP 代理服务器（absolute-form 转发、CONNECT、
 *   固定响应、分块响应）；仅监听 127.0.0.1 动态端口，有限线程，close 时 join；
 * * 传输工件 Fake/Test 实现（不依赖 app 模块）；
 * * 供白名单、407、事件、复用、并发 close 用例共享。
 *
 * 不访问外站、不设置系统代理；所有响应体为固定测试数据。
 */

internal data class WireRequest(
    val requestLine: String,
    val method: String,
    val target: String,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

internal data class WireResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val chunked: Boolean = false,
) {
    constructor(status: Int, headers: Map<String, String>, body: String) : this(
        status = status,
        headers = headers,
        body = body.toByteArray(StandardCharsets.UTF_8),
    )
}

internal object WireHttp {

    fun readRequest(socket: Socket): WireRequest? {
        val head = readHead(socket.getInputStream()) ?: return null
        val text = String(head, StandardCharsets.ISO_8859_1)
        val lines = text.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val parts = lines.first().split(' ')
        if (parts.size < 2) return null
        val headers = LinkedHashMap<String, String>()
        lines.drop(1).forEach { line ->
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }
        return WireRequest(lines.first(), parts[0], parts[1], headers)
    }

    private fun readHead(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (out.size() == 0) null else out.toByteArray()
            out.write(byte)
            val c = byte.toChar()
            matched = when {
                matched == 0 && c == '\r' -> 1
                matched == 1 && c == '\n' -> 2
                matched == 2 && c == '\r' -> 3
                matched == 3 && c == '\n' -> return out.toByteArray()
                c == '\r' -> 1
                else -> 0
            }
        }
    }

    fun writeResponse(output: OutputStream, response: WireResponse) {
        val head = StringBuilder()
            .append("HTTP/1.1 ").append(response.status).append(' ')
            .append(statusText(response.status)).append("\r\n")
        if (response.chunked) {
            head.append("Transfer-Encoding: chunked\r\n")
        } else {
            head.append("Content-Length: ").append(response.body.size).append("\r\n")
        }
        head.append("Connection: close\r\n")
        response.headers.forEach { (name, value) ->
            head.append(name).append(": ").append(value).append("\r\n")
        }
        head.append("\r\n")
        output.write(head.toString().toByteArray(StandardCharsets.ISO_8859_1))
        if (response.chunked) {
            var offset = 0
            while (offset < response.body.size) {
                val size = minOf(16, response.body.size - offset)
                output.write(
                    (Integer.toHexString(size) + "\r\n").toByteArray(StandardCharsets.ISO_8859_1),
                )
                output.write(response.body, offset, size)
                output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                offset += size
            }
            output.write("0\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        } else {
            output.write(response.body)
        }
        output.flush()
    }

    fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        302 -> "Found"
        401 -> "Unauthorized"
        404 -> "Not Found"
        407 -> "Proxy Authentication Required"
        else -> "Status"
    }
}

internal class MockOriginServer(
    private val handler: (WireRequest) -> WireResponse = { WireResponse(200, emptyMap(), "ok") },
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val baseUrl: String = "http://127.0.0.1:$port"
    val requests: MutableList<WireRequest> = CopyOnWriteArrayList()
    private val thread = Thread({ acceptLoop() }, "mock-origin").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Exception) {
                return
            }
            try {
                val request = WireHttp.readRequest(socket) ?: continue
                requests += request
                WireHttp.writeResponse(socket.getOutputStream(), handler(request))
            } catch (_: Exception) {
                // Fixed test server: a broken connection is not a test failure here.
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

internal class MockHttpProxy(
    /** Non-null: answer absolute-form requests directly instead of forwarding. */
    private val respond: ((WireRequest) -> WireResponse?)? = null,
    private val connectMode: ConnectMode = ConnectMode.TUNNEL,
) : AutoCloseable {

    enum class ConnectMode {
        /** CONNECT 200 then bidirectional tunnel (plain bytes; TLS may fail). */
        TUNNEL,

        /** CONNECT 200 then close: the client observes a TLS/EOF failure. */
        ACCEPT_AND_CLOSE,
    }

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val requests: MutableList<WireRequest> = CopyOnWriteArrayList()
    private val thread = Thread({ acceptLoop() }, "mock-http-proxy").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: Exception) {
                return
            }
            try {
                handle(socket)
            } catch (_: Exception) {
                // Fixed test proxy: errors stay local to one connection.
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val request = WireHttp.readRequest(socket) ?: return
        requests += request
        if (request.method.equals("CONNECT", ignoreCase = true)) {
            handleConnect(socket, request)
        } else {
            handleAbsoluteForm(socket, request)
        }
    }

    private fun handleConnect(socket: Socket, request: WireRequest) {
        if (connectMode == ConnectMode.ACCEPT_AND_CLOSE) {
            socket.getOutputStream().write(
                "HTTP/1.1 200 Connection Established\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            return
        }
        val hostPort = request.target
        val separator = hostPort.lastIndexOf(':')
        if (separator <= 0) return
        val host = hostPort.substring(0, separator)
        val port = hostPort.substring(separator + 1).toIntOrNull() ?: return
        val target = Socket(host, port)
        try {
            socket.getOutputStream().write(
                "HTTP/1.1 200 Connection Established\r\n\r\n"
                    .toByteArray(StandardCharsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            relay(socket, target)
        } finally {
            runCatching { target.close() }
        }
    }

    private fun handleAbsoluteForm(socket: Socket, request: WireRequest) {
        val custom = respond?.invoke(request)
        if (custom != null) {
            WireHttp.writeResponse(socket.getOutputStream(), custom)
            return
        }
        val uri = java.net.URI(request.target)
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        Socket(uri.host, port).use { target ->
            val out = target.getOutputStream()
            val head = buildString {
                append(request.method).append(' ').append(path).append(" HTTP/1.1\r\n")
                request.headers.forEach { (name, value) ->
                    if (name != "proxy-authorization" && name != "proxy-connection") {
                        append(name).append(": ").append(value).append("\r\n")
                    }
                }
                append("\r\n")
            }
            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()
            target.getInputStream().copyTo(socket.getOutputStream())
            socket.getOutputStream().flush()
        }
    }

    private fun relay(client: Socket, target: Socket) {
        val clientToTarget = Thread {
            runCatching { client.getInputStream().copyTo(target.getOutputStream()) }
        }.apply { isDaemon = true }
        val targetToClient = Thread {
            runCatching { target.getInputStream().copyTo(client.getOutputStream()) }
        }.apply { isDaemon = true }
        clientToTarget.start()
        targetToClient.start()
        clientToTarget.join(10_000)
        targetToClient.join(10_000)
    }

    override fun close() {
        runCatching { serverSocket.close() }
        thread.join(2_000)
    }
}

internal class TestProxyKey(private val name: String) : PackProxyCacheKey {
    override fun equals(other: Any?): Boolean = other is TestProxyKey && other.name == name
    override fun hashCode(): Int = name.hashCode()
    override fun toString(): String = "TestProxyKey($name)"
}

/** javax.net.SocketFactory 的所有重载都是抽象的；测试用中性实现。 */
internal class StubSocketFactory(
    private val socketProvider: () -> Socket = { Socket() },
) : SocketFactory() {
    override fun createSocket(): Socket = socketProvider()

    override fun createSocket(host: String?, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = createSocket().apply {
        if (localHost != null) bind(InetSocketAddress(localHost, localPort))
        connect(InetSocketAddress(host, port))
    }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(
        host: InetAddress?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = createSocket().apply {
        if (localHost != null) bind(InetSocketAddress(localHost, localPort))
        connect(InetSocketAddress(host, port))
    }
}

/**
 * 以 [gate] 卡住第一次 hashCode 求值，用于确定性的「构建中 close」交错：
 * clientFor 的查表/构造/发布都在 HTTP lock 内，hashCode 在锁内被调用。
 */
internal class GatedProxyKey(
    private val name: String,
    private val gate: CountDownLatch,
    val entered: CountDownLatch = CountDownLatch(1),
) : PackProxyCacheKey {
    override fun equals(other: Any?): Boolean = other is GatedProxyKey && other.name == name
    override fun hashCode(): Int {
        entered.countDown()
        gate.await(10, TimeUnit.SECONDS)
        return name.hashCode()
    }
    override fun toString(): String = "GatedProxyKey($name)"
}

internal class TestTransport(
    private val keyName: String,
    override val endpoint: PackProxyEndpoint,
    override val proxy: Proxy,
    override val socketFactory: SocketFactory? = null,
    override val dnsLookup: ((String) -> List<InetAddress>)? = null,
    private val key: PackProxyCacheKey? = null,
    private val authorization: (Int, Boolean, Int) -> String? = { _, _, _ -> null },
) : PackProxyTransport {

    override val cacheKey: PackProxyCacheKey = key ?: TestProxyKey(keyName)

    override fun httpAuthorization(
        code: Int,
        hasAuthorization: Boolean,
        consecutiveChallenges: Int,
    ): String? = authorization(code, hasAuthorization, consecutiveChallenges)

    override fun toString(): String = "TestTransport($endpoint)"
}

internal fun httpProxyTransport(
    proxy: MockHttpProxy,
    keyName: String = "http-proxy-${proxy.port}",
    authorization: (Int, Boolean, Int) -> String? = { _, _, _ -> null },
): TestTransport = TestTransport(
    keyName = keyName,
    endpoint = PackProxyEndpoint("http", "127.0.0.1", proxy.port),
    proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)),
    authorization = authorization,
)

internal class HttpEventRecorder {
    val events: MutableList<PackHttpEvent> = CopyOnWriteArrayList()
    val diagnostics: MutableList<Pair<String?, PackDiagnostic>> = CopyOnWriteArrayList()

    fun allText(): String = buildString {
        events.forEach { append(it.toString()).append('\n') }
        diagnostics.forEach { (requestId, diagnostic) ->
            append(requestId).append('\n')
            append(diagnostic.code.wire).append('\n')
            append(diagnostic.message).append('\n')
            append(diagnostic.path).append('\n')
            diagnostic.details.forEach { (name, value) ->
                append(name).append('=').append(value).append('\n')
            }
        }
    }
}

internal fun proxyTestClient(
    cookieFile: File,
    policy: io.legado.pack.api.NetworkPolicy,
    recorder: HttpEventRecorder,
    limits: PackResourceLimits = PackResourceLimits(maxHttpResponseBytes = 1024),
    openApproved: Boolean = true,
): PackHttpClientImpl = PackHttpClientImpl(
    policy = policy,
    openNetworkApproved = openApproved,
    cookieFile = cookieFile,
    limits = limits,
    guard = PackEpochGuard { true },
    tracker = PackMetricsTracker(),
    onDiagnostic = { requestId, diagnostic -> recorder.diagnostics += requestId to diagnostic },
    onHttpEvent = { _, event -> recorder.events += event },
)

internal fun proxyTestCall(
    requestId: String,
    network: PackRuntimeNetwork = PackRuntimeNetwork.Direct,
    deadlineNanos: Long = System.nanoTime() + 60_000_000_000L,
    cancellation: CancellationSignal = CancellationSignal(),
): PackCallContext = PackCallContext(
    requestId = requestId,
    packRef = TestPacks.ref("proxy-matrix", 'a'),
    caller = PackCaller.Source("source-key", null),
    deadlineNanos = deadlineNanos,
    cancellation = cancellation,
    runtimeNetwork = network,
)