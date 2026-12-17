package io.legado.app.help.http

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 批八 W2-A 本机 loopback mock 夹具（app 模块侧）：
 * * 目标服务器与 HTTP 代理（absolute-form／CONNECT）；
 * * RFC1929 SOCKS5 假服务（方法协商、用户名口令子协商、CONNECT 隧道）；
 * * 仅监听 127.0.0.1 动态端口、有限线程、close 时 join；不访问外站。
 */

internal data class AppWireRequest(
    val requestLine: String,
    val method: String,
    val target: String,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

internal data class AppWireResponse(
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

internal object AppWireHttp {

    fun readRequest(socket: Socket): AppWireRequest? {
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
        return AppWireRequest(lines.first(), parts[0], parts[1], headers)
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

    fun writeResponse(output: OutputStream, response: AppWireResponse) {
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
        407 -> "Proxy Authentication Required"
        404 -> "Not Found"
        else -> "Status"
    }
}

internal class AppMockOriginServer(
    private val handler: (AppWireRequest) -> AppWireResponse = {
        AppWireResponse(200, emptyMap(), "ok")
    },
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val baseUrl: String = "http://127.0.0.1:$port"
    val requests: MutableList<AppWireRequest> = CopyOnWriteArrayList()
    private val thread = Thread({ acceptLoop() }, "app-mock-origin").apply {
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
                val request = AppWireHttp.readRequest(socket) ?: continue
                requests += request
                AppWireHttp.writeResponse(socket.getOutputStream(), handler(request))
            } catch (_: Exception) {
                // Local fixed server; broken connections are not test assertions.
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

internal class AppMockHttpProxy(
    private val respond: ((AppWireRequest) -> AppWireResponse?)? = null,
    private val connectMode: ConnectMode = ConnectMode.TUNNEL,
) : AutoCloseable {

    enum class ConnectMode {
        TUNNEL,
        ACCEPT_AND_CLOSE,
    }

    private val serverSocket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val requests: MutableList<AppWireRequest> = CopyOnWriteArrayList()
    private val thread = Thread({ acceptLoop() }, "app-mock-http-proxy").apply {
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
                // Local fixed proxy.
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val request = AppWireHttp.readRequest(socket) ?: return
        requests += request
        if (request.method.equals("CONNECT", ignoreCase = true)) {
            handleConnect(socket, request)
        } else {
            handleAbsoluteForm(socket, request)
        }
    }

    private fun handleConnect(socket: Socket, request: AppWireRequest) {
        if (connectMode == ConnectMode.ACCEPT_AND_CLOSE) {
            socket.getOutputStream().write(
                "HTTP/1.1 200 Connection Established\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
            return
        }
        val separator = request.target.lastIndexOf(':')
        if (separator <= 0) return
        val host = request.target.substring(0, separator)
        val port = request.target.substring(separator + 1).toIntOrNull() ?: return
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

    private fun handleAbsoluteForm(socket: Socket, request: AppWireRequest) {
        val custom = respond?.invoke(request)
        if (custom != null) {
            AppWireHttp.writeResponse(socket.getOutputStream(), custom)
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

/**
 * RFC1929 假 SOCKS5 服务：只实现测试对端所需的 05/02 协商、01 用户名口令
 * 子协商与 CONNECT 隧道；不是 pack 协议实现（真实协议由
 * `Socks5SocketFactory`/`Socks5Protocol` 产生）。
 *
 * [wrongPasswordMode] 为 true 时任何认证都回 `01 01` 拒绝，用于验证
 * PROXY_AUTH_FAILED 且不发生直连回退。
 */
internal class MockSocks5Server(
    private val expectedUsername: String,
    private val expectedPassword: String,
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val greetings: MutableList<ByteArray> = CopyOnWriteArrayList()
    val credentialsSeen: MutableList<Pair<String, String>> = CopyOnWriteArrayList()
    val connectTargets: MutableList<Pair<String, Int>> = CopyOnWriteArrayList()
    val rejectedAuthCount = AtomicInteger()
    val acceptedConnections = AtomicInteger()
    private val connectionThreads = CopyOnWriteArrayList<Thread>()
    private val thread = Thread({ acceptLoop() }, "app-mock-socks5").apply {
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
            acceptedConnections.incrementAndGet()
            val connection = Thread({ handle(socket) }, "app-mock-socks5-conn").apply {
                isDaemon = true
            }
            connectionThreads += connection
            connection.start()
        }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 15_000
            val input = DataInputStream(BufferedInputStream(client.getInputStream()))
            val output = client.getOutputStream()
            val version = input.readUnsignedByte()
            val methodCount = input.readUnsignedByte()
            val methods = ByteArray(methodCount).also { input.readFully(it) }
            greetings += byteArrayOf(version.toByte(), methodCount.toByte()) + methods
            if (version != 5 || methods.none { (it.toInt() and 0xff) == 2 }) {
                output.write(byteArrayOf(5, 0xff.toByte()))
                output.flush()
                return
            }
            output.write(byteArrayOf(5, 2))
            output.flush()

            val authVersion = input.readUnsignedByte()
            val usernameLength = input.readUnsignedByte()
            val username = ByteArray(usernameLength).also { input.readFully(it) }
                .toString(Charsets.UTF_8)
            val passwordLength = input.readUnsignedByte()
            val password = ByteArray(passwordLength).also { input.readFully(it) }
                .toString(Charsets.UTF_8)
            credentialsSeen += username to password
            if (authVersion != 1 || username != expectedUsername || password != expectedPassword) {
                rejectedAuthCount.incrementAndGet()
                output.write(byteArrayOf(1, 1))
                output.flush()
                return
            }
            output.write(byteArrayOf(1, 0))
            output.flush()

            val requestVersion = input.readUnsignedByte()
            val command = input.readUnsignedByte()
            input.readUnsignedByte() // reserved
            val addressType = input.readUnsignedByte()
            val host = when (addressType) {
                1 -> InetAddress.getByAddress(ByteArray(4).also { input.readFully(it) })
                    .hostAddress

                3 -> {
                    val length = input.readUnsignedByte()
                    ByteArray(length).also { input.readFully(it) }.toString(Charsets.UTF_8)
                }

                4 -> InetAddress.getByAddress(ByteArray(16).also { input.readFully(it) })
                    .hostAddress

                else -> return
            } ?: return
            val port = (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
            connectTargets += host to port
            if (requestVersion != 5 || command != 1) return

            val target = try {
                Socket(host, port)
            } catch (_: IOException) {
                output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }
            try {
                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                relay(client, target)
            } finally {
                runCatching { target.close() }
            }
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
        connectionThreads.forEach { it.join(1_000) }
    }
}