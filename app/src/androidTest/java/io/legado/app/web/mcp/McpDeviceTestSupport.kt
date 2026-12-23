package io.legado.app.web.mcp

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.pack.PackCommandGrantStore
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.app.model.localBook.TextFile
import io.legado.app.service.McpService
import io.legado.app.ui.about.AboutActivity
import io.legado.app.utils.defaultSharedPreferences
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/*
 * 批九 W4-B 设备测试共享夹具（仅 androidTest，不触碰生产码）。
 *
 * 仅用于 McpDebugControlDeviceTest / McpPackCommandDeviceTest：
 * - 真实生产 McpService（foreground Activity 锚点 + 动态 loopback 端口）启停与恢复；
 * - 仅访问 127.0.0.1 的最小 MCP Streamable HTTP 客户端（JSON/SSE、会话、DELETE、raw socket Host/Origin 探针）；
 * - 临时本地三章离线书、demo 包备份/恢复、MCP 导入步骤与状态清理辅助。
 */

private const val W4B_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
private const val W4B_MCP_PROTOCOL_VERSION = "2025-06-18"
private const val W4B_LOOPBACK = "127.0.0.1"

// ---------------------------------------------------------------------------
// JSON helpers (explicit type checks so JsonNull / string numbers behave)
// ---------------------------------------------------------------------------

internal fun JsonObject?.w4bObj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.w4bArr(key: String): JsonArray? = this?.get(key) as? JsonArray

internal fun JsonObject?.w4bStr(key: String): String? {
    val element = this?.get(key) ?: return null
    if (element !is JsonPrimitive || element is JsonNull || !element.isString) return null
    return element.content
}

/** Numeric or string-encoded scalar content (e.g. epoch is numeric in PackJson.info, string in PackRefJSON). */
internal fun JsonObject?.w4bScalar(key: String): String? {
    val element = this?.get(key) ?: return null
    if (element !is JsonPrimitive || element is JsonNull) return null
    return element.content
}

internal fun JsonObject?.w4bInt(key: String): Int? = w4bScalar(key)?.toIntOrNull()

internal fun JsonObject?.w4bLong(key: String): Long? = w4bScalar(key)?.toLongOrNull()

internal fun JsonObject?.w4bBool(key: String): Boolean? = w4bScalar(key)?.toBooleanStrictOrNull()

internal fun JsonObject?.w4bIsNull(key: String): Boolean {
    val element = this?.get(key) ?: return false
    return element is JsonNull
}

internal fun JsonObject.w4bStringList(key: String): List<String> =
    w4bArr(key)?.mapNotNull { item ->
        val primitive = item as? JsonPrimitive
        primitive?.takeIf { it !is JsonNull && it.isString }?.content
    }.orEmpty()

internal fun w4bSha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = StringBuilder(digest.size * 2)
    for (b in digest) {
        out.append("0123456789abcdef"[(b.toInt() shr 4) and 0xF])
        out.append("0123456789abcdef"[b.toInt() and 0xF])
    }
    return out.toString()
}

// ---------------------------------------------------------------------------
// Bounded waiting helpers
// ---------------------------------------------------------------------------

internal fun awaitUntil(
    timeoutMs: Long,
    description: String,
    intervalMs: Long = 50L,
    condition: () -> Boolean,
) {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        if (condition()) return
        if (SystemClock.uptimeMillis() >= deadline) {
            throw AssertionError("等待超时（${timeoutMs}ms）: $description")
        }
        SystemClock.sleep(intervalMs)
    }
}

internal fun waitUntil(
    timeoutMs: Long,
    intervalMs: Long = 50L,
    condition: () -> Boolean,
): Boolean {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        if (condition()) return true
        if (SystemClock.uptimeMillis() >= deadline) return false
        SystemClock.sleep(intervalMs)
    }
}

internal fun <T : Any> awaitValue(
    timeoutMs: Long,
    description: String,
    intervalMs: Long = 100L,
    block: () -> T?,
): T {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        block()?.let { return it }
        if (SystemClock.uptimeMillis() >= deadline) {
            throw AssertionError("等待超时（${timeoutMs}ms）: $description")
        }
        SystemClock.sleep(intervalMs)
    }
}

// ---------------------------------------------------------------------------
// Minimal MCP Streamable HTTP client over 127.0.0.1 (JSON + SSE)
// ---------------------------------------------------------------------------

internal data class McpHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val contentType: String,
    val body: String,
    val messages: List<JsonObject>,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun rpcResponse(id: Int): JsonObject? = messages.firstOrNull { msg ->
        val msgId = (msg["id"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        msgId == id.toString() && (msg.containsKey("result") || msg.containsKey("error"))
    }
}

private fun w4bParseSseDataBlocks(text: String): List<String> {
    val blocks = ArrayList<String>()
    val dataLines = ArrayList<String>()
    fun flush() {
        if (dataLines.isNotEmpty()) {
            blocks.add(dataLines.joinToString("\n"))
            dataLines.clear()
        }
    }
    for (rawLine in text.split('\n')) {
        val line = rawLine.trimEnd('\r')
        when {
            line.isEmpty() -> flush()
            line.startsWith(":") -> Unit
            line.startsWith("data:") -> dataLines.add(line.removePrefix("data:").trimStart())
        }
    }
    flush()
    return blocks
}

private fun w4bParseMessages(contentType: String, body: String): List<JsonObject> {
    if (body.isBlank()) return emptyList()
    val payloads = if (contentType.contains("text/event-stream", ignoreCase = true)) {
        w4bParseSseDataBlocks(body)
    } else {
        listOf(body)
    }
    val out = ArrayList<JsonObject>()
    for (payload in payloads) {
        val element = runCatching { Json.parseToJsonElement(payload) }.getOrNull() ?: continue
        when (element) {
            is JsonObject -> out.add(element)
            is JsonArray -> element.forEach { item -> if (item is JsonObject) out.add(item) }
            else -> Unit
        }
    }
    return out
}

internal class McpToolCall(
    val http: McpHttpResponse,
    private val requestId: Int,
) {
    val rpc: JsonObject? get() = http.rpcResponse(requestId)

    val rpcResult: JsonObject? get() = rpc?.get("result") as? JsonObject

    val rpcError: JsonObject? get() = rpc?.get("error") as? JsonObject

    val structured: JsonObject? get() = rpcResult?.get("structuredContent") as? JsonObject

    val envelope: JsonObject
        get() = structured ?: throw AssertionError(
            "HTTP ${http.status} 响应没有 structuredContent: ${http.body.take(600)}"
        )

    val contentText: String?
        get() {
            val content = rpcResult?.get("content") as? JsonArray ?: return null
            val first = content.firstOrNull() as? JsonObject ?: return null
            return first.w4bStr("text")
        }

    val code: String get() = envelope.w4bStr("code") ?: ""

    val dataElement: JsonElement? get() = envelope["data"]

    val data: JsonObject? get() = envelope["data"] as? JsonObject

    val message: String? get() = envelope.w4bStr("message")

    val isError: Boolean get() = envelope.w4bBool("isError") ?: false

    val rpcIsError: Boolean get() = rpcResult?.w4bBool("isError") ?: false

    fun assertEnvelopeConsistent() {
        val current = envelope
        assertEquals("HTTP 状态必须为 200", 200, http.status)
        val text = contentText
            ?: throw AssertionError("响应缺少 content[0].text: ${http.body.take(600)}")
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrElse {
            throw AssertionError("content[0].text 不是合法 JSON: ${text.take(400)}", it)
        }
        assertEquals("content[0].text 与 structuredContent 必须同值", current, parsed)
        assertTrue(
            "SDK 顶层 isError 必须与封套 isError 同步（envelope=${current.w4bBool("isError")} rpc=$rpcIsError）",
            current.w4bBool("isError") == rpcIsError,
        )
    }
}

internal class McpSession(
    baseUrl: String,
    val token: String?,
) {
    private val endpoint = "$baseUrl${McpAccess.PATH}"
    private val nextId = AtomicInteger(1)

    @Volatile
    var sessionId: String? = null
        private set

    @Volatile
    var protocolVersion: String = W4B_MCP_PROTOCOL_VERSION
        private set

    fun postRaw(
        body: String,
        tokenHeader: String? = token,
        includeSession: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = 30_000,
    ): McpHttpResponse {
        val connection = URI(endpoint).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json, text/event-stream")
            connection.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            connection.setRequestProperty("Connection", "close")
            if (includeSession) {
                sessionId?.takeIf { it.isNotBlank() }?.let {
                    connection.setRequestProperty("Mcp-Session-Id", it)
                }
            }
            tokenHeader?.takeIf { it.isNotEmpty() }?.let {
                connection.setRequestProperty(McpAccess.TOKEN_HEADER, it)
            }
            extraHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val headers = LinkedHashMap<String, String>()
            connection.headerFields.forEach { (key, values) ->
                if (key != null && values.isNotEmpty()) {
                    headers[key.lowercase()] = values.first()
                }
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val contentType = connection.contentType.orEmpty()
            return McpHttpResponse(
                status = status,
                headers = headers,
                contentType = contentType,
                body = text,
                messages = w4bParseMessages(contentType, text),
            )
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    fun initialize(
        tokenHeader: String? = token,
        extraHeaders: Map<String, String> = emptyMap(),
    ): McpHttpResponse {
        val id = nextId.getAndIncrement()
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", W4B_MCP_PROTOCOL_VERSION)
                putJsonObject("capabilities") { }
                putJsonObject("clientInfo") {
                    put("name", "legado-w4b-device-test")
                    put("version", "1")
                }
            }
        }.toString()
        val response = postRaw(
            body = body,
            tokenHeader = tokenHeader,
            includeSession = false,
            extraHeaders = extraHeaders,
        )
        if (response.status == 200) {
            response.header("mcp-session-id")?.takeIf { it.isNotBlank() }?.let { sessionId = it }
            val result = response.rpcResponse(id)?.get("result") as? JsonObject
            result?.w4bStr("protocolVersion")?.takeIf { it.isNotBlank() }?.let {
                protocolVersion = it
            }
        }
        return response
    }

    fun sendInitialized(tokenHeader: String? = token): McpHttpResponse {
        val body = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        return postRaw(body = body, tokenHeader = tokenHeader, includeSession = true)
    }

    /** Initialize handshake with bounded retry while the freshly started service is listening. */
    fun start(tokenHeader: String? = token, timeoutMs: Long = 10_000) {
        var lastError: Throwable? = null
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                val init = initialize(tokenHeader)
                if (init.status == 200 && sessionId != null) {
                    val notification = sendInitialized(tokenHeader)
                    if (notification.status in 200..299) return
                    lastError = AssertionError("notifications/initialized 返回 HTTP ${notification.status}")
                } else {
                    lastError = AssertionError(
                        "initialize 返回 HTTP ${init.status} sessionId=${sessionId != null} body=${init.body.take(200)}"
                    )
                }
            } catch (t: Throwable) {
                lastError = t
            }
            SystemClock.sleep(150)
        }
        throw AssertionError("MCP initialize 未成功: ${lastError?.message}", lastError)
    }

    fun callTool(
        name: String,
        arguments: JsonObject = JsonObject(emptyMap()),
        tokenHeader: String? = token,
        includeSession: Boolean = true,
        readTimeoutMs: Int = 30_000,
    ): McpToolCall {
        val id = nextId.getAndIncrement()
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", name)
                put("arguments", arguments)
            }
        }.toString()
        val http = postRaw(
            body = body,
            tokenHeader = tokenHeader,
            includeSession = includeSession,
            readTimeoutMs = readTimeoutMs,
        )
        return McpToolCall(http, id)
    }

    fun deleteSession(tokenHeader: String? = token): McpHttpResponse {
        val connection = URI(endpoint).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = "DELETE"
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.useCaches = false
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            sessionId?.takeIf { it.isNotBlank() }?.let {
                connection.setRequestProperty("Mcp-Session-Id", it)
            }
            tokenHeader?.takeIf { it.isNotEmpty() }?.let {
                connection.setRequestProperty(McpAccess.TOKEN_HEADER, it)
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return McpHttpResponse(
                status = status,
                headers = emptyMap(),
                contentType = connection.contentType.orEmpty(),
                body = text,
                messages = emptyList(),
            )
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    fun openSse(tokenHeader: String? = token): McpSseStream {
        val connection = URI(endpoint).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 5_000
        connection.readTimeout = 60_000
        connection.useCaches = false
        connection.setRequestProperty("Accept", "text/event-stream")
        connection.setRequestProperty("MCP-Protocol-Version", protocolVersion)
        sessionId?.takeIf { it.isNotBlank() }?.let {
            connection.setRequestProperty("Mcp-Session-Id", it)
        }
        tokenHeader?.takeIf { it.isNotEmpty() }?.let {
            connection.setRequestProperty(McpAccess.TOKEN_HEADER, it)
        }
        return try {
            connection.connect()
            val status = connection.responseCode
            val contentType = connection.contentType.orEmpty()
            val ok = status == 200 && contentType.contains("text/event-stream", ignoreCase = true)
            if (ok) {
                McpSseStream(
                    status = status,
                    contentType = contentType,
                    connection = connection,
                    reader = connection.inputStream.bufferedReader(Charsets.UTF_8),
                    bodySnippet = "",
                )
            } else {
                val text = runCatching {
                    (connection.errorStream ?: connection.inputStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        .orEmpty()
                }.getOrDefault("")
                runCatching { connection.disconnect() }
                McpSseStream(
                    status = status,
                    contentType = contentType,
                    connection = null,
                    reader = null,
                    bodySnippet = text.take(400),
                )
            }
        } catch (t: Throwable) {
            runCatching { connection.disconnect() }
            McpSseStream(
                status = -1,
                contentType = "",
                connection = null,
                reader = null,
                bodySnippet = t.message.orEmpty(),
            )
        }
    }
}

internal class McpSseStream(
    val status: Int,
    val contentType: String,
    private val connection: HttpURLConnection?,
    private val reader: BufferedReader?,
    val bodySnippet: String,
) : AutoCloseable {
    val ok: Boolean = status == 200 && contentType.contains("text/event-stream", ignoreCase = true)
    val messages: CopyOnWriteArrayList<JsonObject> = CopyOnWriteArrayList()
    private val ended = AtomicBoolean(!ok)
    private val closed = AtomicBoolean(false)
    private val error = AtomicReference<Throwable?>(null)
    private val thread: Thread?

    init {
        if (ok && reader != null) {
            val worker = Thread({
                val dataLines = ArrayList<String>()
                fun emit() {
                    if (dataLines.isEmpty()) return
                    val payload = dataLines.joinToString("\n")
                    dataLines.clear()
                    val element = runCatching { Json.parseToJsonElement(payload) }.getOrNull() ?: return
                    when (element) {
                        is JsonObject -> messages.add(element)
                        is JsonArray -> element.forEach { item -> if (item is JsonObject) messages.add(item) }
                        else -> Unit
                    }
                }
                try {
                    while (!closed.get()) {
                        val line = reader.readLine() ?: break
                        val normalized = line.trimEnd('\r')
                        when {
                            normalized.isEmpty() -> emit()
                            normalized.startsWith(":") -> Unit
                            normalized.startsWith("data:") -> {
                                dataLines.add(normalized.removePrefix("data:").trimStart())
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (!closed.get()) error.set(t)
                } finally {
                    emit()
                    ended.set(true)
                }
            }, "w4b-sse-${UUID.randomUUID().toString().take(8)}")
            worker.isDaemon = true
            worker.start()
            thread = worker
        } else {
            thread = null
        }
    }

    val isEnded: Boolean get() = ended.get()

    fun awaitEnded(timeoutMs: Long): Boolean = waitUntil(timeoutMs) { ended.get() }

    fun awaitMessage(
        timeoutMs: Long,
        fromIndex: Int = 0,
        predicate: (JsonObject) -> Boolean,
    ): JsonObject? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val snapshot = messages.toList()
            for (index in fromIndex until snapshot.size) {
                if (predicate(snapshot[index])) return snapshot[index]
            }
            if (ended.get() || SystemClock.uptimeMillis() >= deadline) return null
            SystemClock.sleep(25)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { reader?.close() }
        runCatching { connection?.disconnect() }
        thread?.join(1_500)
    }
}

internal fun w4bRawHttpStatus(port: Int, request: String, timeoutMs: Int = 5_000): Int {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(W4B_LOOPBACK, port), timeoutMs)
        socket.soTimeout = timeoutMs
        val output = socket.getOutputStream()
        output.write(request.toByteArray(Charsets.UTF_8))
        output.flush()
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        val statusLine = reader.readLine() ?: return -1
        return statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
    }
}

internal fun w4bRawMcpInitializeRequest(
    hostHeader: String,
    tokenHeader: String?,
    originHeader: String? = null,
): String {
    val body = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$W4B_MCP_PROTOCOL_VERSION","capabilities":{},"clientInfo":{"name":"w4b-raw","version":"1"}}}"""
    val bytes = body.toByteArray(Charsets.UTF_8)
    return buildString {
        append("POST ${McpAccess.PATH} HTTP/1.1\r\n")
        append("Host: ").append(hostHeader).append("\r\n")
        append("Accept: application/json, text/event-stream\r\n")
        append("Content-Type: application/json\r\n")
        if (tokenHeader != null) {
            append(McpAccess.TOKEN_HEADER).append(": ").append(tokenHeader).append("\r\n")
        }
        if (originHeader != null) {
            append("Origin: ").append(originHeader).append("\r\n")
        }
        append("Content-Length: ").append(bytes.size).append("\r\n")
        append("Connection: close\r\n\r\n")
        append(body)
    }
}

// ---------------------------------------------------------------------------
// Real production McpService harness (loopback requests only, full restore)
// ---------------------------------------------------------------------------

internal class McpServiceHarness(
    private val instrumentation: Instrumentation,
    context: Context,
) : AutoCloseable {
    private val appContext: Context = context.applicationContext
    private val savedToken: String? = AppConfig.jsSourceApiToken
    private val savedRequired: Boolean = AppConfig.jsSourceApiTokenRequired
    private val savedPort: Int = AppConfig.mcpPort
    private val savedServiceSwitchPresent: Boolean =
        appContext.defaultSharedPreferences.contains(PreferKey.mcpService)
    private val savedServiceSwitch: Boolean? =
        appContext.defaultSharedPreferences.all[PreferKey.mcpService] as? Boolean
    private val wasRunning: Boolean = McpService.isRun
    private var anchorScenario: ActivityScenario<AboutActivity>? = null
    private var touched = false

    @Volatile
    private var activeToken: String = ""

    @Volatile
    private var activeRequired: Boolean = false

    var port: Int = 0
        private set

    val token: String get() = activeToken
    val required: Boolean get() = activeRequired
    val baseUrl: String get() = "http://$W4B_LOOPBACK:$port"

    fun start(token: String, required: Boolean) {
        activeToken = token
        activeRequired = required
        ensureNotificationPermission()
        ensureForeground()
        touched = true
        if (McpService.isRun) {
            stopServiceAndWait()
        }
        var attemptPort = pickFreePort()
        for (attempt in 0 until 2) {
            AppConfig.mcpPort = attemptPort
            AppConfig.jsSourceApiToken = token
            AppConfig.jsSourceApiTokenRequired = required
            try {
                McpService.start(appContext)
            } catch (t: Throwable) {
                // startService may reject on some background-restricted states; report explicitly.
                stopServiceAndWait()
                attemptPort = pickFreePort()
                if (attempt == 1) {
                    throw AssertionError(
                        "启动生产 McpService 失败: ${t.javaClass.simpleName}: ${t.message}",
                        t,
                    )
                }
                continue
            }
            if (waitUntil(8_000) { McpService.isRun }) {
                if (waitTcp(attemptPort, 4_000)) {
                    port = attemptPort
                    return
                }
                stopServiceAndWait()
                throw AssertionError("McpService 标记 isRun=true 但 127.0.0.1:$attemptPort 未监听")
            }
            stopServiceAndWait()
            attemptPort = pickFreePort()
        }
        throw AssertionError("生产 McpService 未能在限定时间内启动")
    }

    fun stopServiceAndWait() {
        runCatching { if (McpService.isRun) McpService.stop(appContext) }
        if (!waitUntil(2_500) { !McpService.isRun }) {
            runCatching { appContext.stopService(Intent(appContext, McpService::class.java)) }
            waitUntil(6_000) { !McpService.isRun }
        }
        runCatching { appContext.stopService(Intent(appContext, McpService::class.java)) }
        waitUntil(5_000) {
            LifecycleHelp.snapshot().services.none { it.name == McpService::class.java.name }
        }
    }

    override fun close() {
        var restoreFailure: AssertionError? = null
        try {
            if (touched) {
                runCatching { stopServiceAndWait() }
                runCatching { McpToolServer.resetForTest() }
                restorePreferences()
                if (wasRunning && !McpService.isRun) {
                    runCatching { McpService.start(appContext) }
                    if (!waitUntil(6_000) { McpService.isRun }) {
                        restoreFailure = AssertionError("清理时未能恢复原运行中的 McpService")
                    }
                }
            }
        } finally {
            runCatching { anchorScenario?.close() }
            anchorScenario = null
            runCatching { instrumentation.waitForIdleSync() }
        }
        restoreFailure?.let { throw it }
    }

    private fun restorePreferences() {
        AppConfig.mcpPort = savedPort
        AppConfig.jsSourceApiToken = savedToken
        AppConfig.jsSourceApiTokenRequired = savedRequired
        val editor = appContext.defaultSharedPreferences.edit()
        if (savedServiceSwitchPresent && savedServiceSwitch != null) {
            editor.putBoolean(PreferKey.mcpService, savedServiceSwitch)
        } else {
            editor.remove(PreferKey.mcpService)
        }
        editor.apply()
    }

    private fun ensureForeground() {
        if (LifecycleHelp.snapshot().foreground) return
        val scenario = ActivityScenario.launch(AboutActivity::class.java)
        anchorScenario = scenario
        awaitUntil(6_000, "应用前台锚点 AboutActivity 未进入 resumed") {
            LifecycleHelp.snapshot().foreground
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                W4B_POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                // 仅为本机 instrumentation 会话授予通知权限（撤销会杀死目标进程，故不撤销）。
                runCatching {
                    instrumentation.uiAutomation.grantRuntimePermission(
                        appContext.packageName,
                        W4B_POST_NOTIFICATIONS,
                    )
                }
            }
        }
    }

    private fun pickFreePort(): Int {
        ServerSocket(0, 1, java.net.InetAddress.getByName(W4B_LOOPBACK)).use {
            return it.localPort
        }
    }

    private fun waitTcp(targetPort: Int, timeoutMs: Long): Boolean = waitUntil(timeoutMs, 80L) {
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(W4B_LOOPBACK, targetPort), 250)
                true
            }
        }.getOrDefault(false)
    }
}

// ---------------------------------------------------------------------------
// Activity helpers (foreground anchor and cleanup of navigate_app destinations)
// ---------------------------------------------------------------------------

internal fun w4bRestoreLocalConfig(saved: Map<String, *>) {
    LocalConfig.edit().clear().apply {
        saved.forEach { (key, value) ->
            when (value) {
                null -> Unit
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is String -> putString(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    putStringSet(key, value as Set<String>)
                }
            }
        }
    }.commit()
}

internal fun w4bResumedActivities(instrumentation: Instrumentation): List<Activity> {
    var result: List<Activity> = emptyList()
    instrumentation.runOnMainSync {
        result = ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .toList()
    }
    return result
}

internal fun w4bFinishActivitiesOfClass(
    instrumentation: Instrumentation,
    activityClass: Class<*>,
    keep: Activity? = null,
) {
    instrumentation.runOnMainSync {
        ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filter { it.javaClass == activityClass && it !== keep }
            .forEach { it.finish() }
    }
    runCatching { instrumentation.waitForIdleSync() }
}

// ---------------------------------------------------------------------------
// Demo pack fixture: backup/restore an existing same-id pack, import via MCP
// ---------------------------------------------------------------------------

internal data class W4bMcpPackImportResult(
    val preview: JsonObject,
    val commit: JsonObject,
    val info: JsonObject,
    val contentSha256: String,
    val permissionHash: String,
)

internal fun w4bImportPackViaMcp(
    session: McpSession,
    instrumentation: Instrumentation,
    assetPath: String,
    fileName: String,
    toolPermissions: Map<String, Boolean> = emptyMap(),
    routePermissions: Map<String, Boolean> = emptyMap(),
): W4bMcpPackImportResult {
    val bytes = instrumentation.context.assets.open(assetPath).use { it.readBytes() }
    val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
    val prepareArgs = buildJsonObject {
        putJsonObject("source") {
            put("kind", "bytes")
            put("fileName", fileName)
            put("base64", base64)
        }
    }
    val prepare = session.callTool("pack_import_prepare", prepareArgs)
    prepare.assertEnvelopeConsistent()
    if (prepare.code != "OK") {
        throw AssertionError("pack_import_prepare 失败: ${prepare.code} ${prepare.message} data=${prepare.data}")
    }
    val preview = prepare.data ?: throw AssertionError("pack_import_prepare 缺少 data")
    val previewId = preview.w4bStr("previewId")
        ?: throw AssertionError("previewId 缺失: $preview")
    val contentSha256 = preview.w4bStr("contentSha256")
        ?: throw AssertionError("contentSha256 缺失: $preview")
    val permissionHash = preview.w4bStr("permissionHash")
        ?: throw AssertionError("permissionHash 缺失: $preview")
    val requires = preview.w4bObj("requires")
        ?: throw AssertionError("requires 缺失: $preview")
    val confirmUpgrade = requires.w4bBool("upgradeConfirmation") == true
    val commitArgs = buildJsonObject {
        put("previewId", previewId)
        put("contentSha256", contentSha256)
        put("permissionHash", permissionHash)
        put("confirmTrust", false)
        put("confirmUpgrade", confirmUpgrade)
        put("networkOpenApproved", false)
        putJsonObject("toolPermissions") {
            toolPermissions.forEach { (name, enabled) -> put(name, enabled) }
        }
        putJsonObject("routePermissions") {
            routePermissions.forEach { (name, enabled) -> put(name, enabled) }
        }
    }
    val commit = session.callTool("pack_import_commit", commitArgs)
    commit.assertEnvelopeConsistent()
    if (commit.code != "OK") {
        throw AssertionError("pack_import_commit 失败: ${commit.code} ${commit.message} data=${commit.data}")
    }
    val commitData = commit.data ?: throw AssertionError("pack_import_commit 缺少 data")
    val info = commitData.w4bObj("info")
        ?: throw AssertionError("pack_import_commit 缺少 info: $commitData")
    return W4bMcpPackImportResult(preview, commitData, info, contentSha256, permissionHash)
}

internal class PackFixtureGuard(
    context: Context,
    private val packIdValue: String,
) : AutoCloseable {
    val packId: PackId = PackId.require(packIdValue)
    private val appContext: Context = context.applicationContext
    private val backupRoot = File(
        appContext.cacheDir,
        "w4b-pack-backup-$packIdValue-${UUID.randomUUID().toString().take(8)}",
    )
    private val hostBackup = File(backupRoot.parentFile, backupRoot.name + "-host")
    private var hadExisting = false
    private var backupCaptured = false
    private var hostExisted = false
    private var hostBackupCaptured = false
    private var originalState: PackState? = null
    private var originalWriteGrants: Set<String> = emptySet()
    private var originalCommandGrants: Set<String> = emptySet()
    private var cleaned = false

    val packsRoot: File get() = PackHost.packsRoot

    fun captureBeforeImport() {
        val existing = runCatching { PackHost.manager.info(packId) }.getOrNull()
        if (existing == null) return
        hadExisting = true
        originalState = existing.state
        val dir = File(packsRoot, packIdValue)
        if (dir.exists()) {
            if (backupRoot.exists()) backupRoot.deleteRecursively()
            dir.copyRecursively(backupRoot, overwrite = true)
            backupCaptured = true
        }
        val hostDir = File(packsRoot, ".host")
        hostExisted = hostDir.exists()
        if (hostExisted) {
            if (hostBackup.exists()) hostBackup.deleteRecursively()
            hostDir.copyRecursively(hostBackup, overwrite = true)
            hostBackupCaptured = true
        }
        originalWriteGrants = runCatching {
            PackHost.toolPermissions.enabledWriteTools(existing.ref, existing.manifest)
        }.getOrDefault(emptySet())
        val grantsView = PackHost.commandGrants
        originalCommandGrants = existing.manifest.commands.mapNotNull { command ->
            command.name.takeIf {
                runCatching { grantsView.view(existing.ref, existing.manifest, command.name).enabled }
                    .getOrDefault(false)
            }
        }.toSet()
    }

    val hadPreExistingPack: Boolean get() = hadExisting
    val savedState: PackState? get() = originalState
    val savedWriteGrants: Set<String> get() = originalWriteGrants
    val savedCommandGrants: Set<String> get() = originalCommandGrants

    override fun close() {
        cleanup()
    }

    fun cleanup() {
        if (cleaned) return
        cleaned = true
        try {
            if (hadExisting) {
                // 还原原有同 id 包：卸载本次导入/升级，再把备份目录与宿主授权文件放回并重建 PackHost。
                runCatching { runBlocking { PackHost.manager.uninstall(packId) } }
                val dir = File(packsRoot, packIdValue)
                if (dir.exists()) dir.deleteRecursively()
                if (backupCaptured && backupRoot.exists()) {
                    backupRoot.copyRecursively(dir, overwrite = true)
                }
                val hostDir = File(packsRoot, ".host")
                if (hostBackupCaptured && hostBackup.exists()) {
                    if (hostDir.exists()) hostDir.deleteRecursively()
                    hostBackup.copyRecursively(hostDir, overwrite = true)
                }
                runCatching { McpToolServer.resetForTest() }
                runCatching { PackHost.resetForTest() }
                val recovered = runCatching { PackHost.manager.info(packId) }.getOrNull()
                    ?: throw AssertionError("恢复原有扩展包失败: $packIdValue")
                if (originalState == PackState.DISABLED && recovered.state != PackState.DISABLED) {
                    runCatching { runBlocking { PackHost.manager.setEnabled(packId, false) } }
                }
                // 新环境中读取备份的授权文件，保证刚恢复的授权可供后续测试/应用使用。
                runCatching { PackHost.toolPermissions.ensureLoaded() }
                runCatching { PackHost.commandGrants.ensureLoaded() }
            } else {
                val report = runCatching { runBlocking { PackHost.manager.uninstall(packId) } }.getOrNull()
                val failure = report?.failure
                if (failure != null && failure.code != PackErrorCode.PACK_NOT_FOUND) {
                    throw AssertionError(
                        "清理扩展包失败 $packIdValue: ${failure.code.wire} ${failure.message}"
                    )
                }
                if (report != null && failure == null && !report.clean) {
                    throw AssertionError(
                        "卸载报告不干净 $packIdValue: residual=${report.residualPaths} " +
                            "resident=${report.loadedCodeStillResident} restart=${report.needsRestart}"
                    )
                }
                val dir = File(packsRoot, packIdValue)
                if (dir.exists()) {
                    throw AssertionError("扩展包清理后目录仍存在: ${dir.absolutePath}")
                }
            }
        } finally {
            runCatching { if (backupRoot.exists()) backupRoot.deleteRecursively() }
            runCatching { if (hostBackup.exists()) hostBackup.deleteRecursively() }
        }
    }

    /** Import via the real production manager (used by read-aloud fixture setup). */
    fun importViaManager(
        instrumentation: Instrumentation,
        assetPath: String,
        fileName: String,
        writeToolGrants: Map<String, Boolean> = emptyMap(),
    ): JsonObject = runBlocking {
        val bytes = instrumentation.context.assets.open(assetPath).use { it.readBytes() }
        val preview = PackHost.manager.prepareImport(
            ByteArrayInputStream(bytes),
            PackImportHint(fileName = fileName),
        )
        val info = PackHost.manager.commitImport(
            preview.token,
            PackGrant(
                permissionHash = preview.permissionHash,
                toolPermissions = writeToolGrants.filterValues { it },
            ),
        )
        if (info.state != PackState.ENABLED) {
            val enableResult = PackHost.manager.setEnabled(info.ref.id, true)
            if (enableResult.isError) {
                throw AssertionError(
                    "导入后启用扩展包失败: ${enableResult.code} ${enableResult.message}"
                )
            }
        }
        PackHost.manager.info(info.ref.id)?.let { current ->
            // Return the same wire shape PackJson.info uses where callers need fields.
            buildJsonObject {
                put("id", current.ref.id.value)
                put("revision", current.ref.revision.value)
                put("epoch", current.ref.epoch)
                put("state", current.state.name)
            }
        } ?: throw AssertionError("导入后无法读取扩展包信息: ${info.ref.id.value}")
    }
}

// ---------------------------------------------------------------------------
// Local three-chapter offline book fixture
// ---------------------------------------------------------------------------

internal class LocalBookFixture(
    context: Context,
    label: String,
) : AutoCloseable {
    private val appContext: Context = context.applicationContext
    private val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
    val fileName: String = "w4b-$label-$suffix.txt"
    val file: File = File(appContext.cacheDir, fileName)
    val bookUrl: String = file.absolutePath
    val bookName: String = "W4B-$label-$suffix"
    val chapterTexts: List<String> = listOf(
        "W4B chapter one paragraph alpha for offline fixture.\n" +
            "W4B chapter one paragraph beta for offline fixture.\n" +
            "W4B chapter one paragraph gamma for offline fixture.\n",
        "W4B chapter two paragraph alpha for offline fixture.\n" +
            "W4B chapter two paragraph beta for offline fixture.\n",
        "W4B chapter three paragraph alpha for offline fixture.\n" +
            "W4B chapter three paragraph beta for offline fixture.\n",
    )
    val chapters: MutableList<BookChapter> = ArrayList()
    val chapterStarts: MutableList<Long> = ArrayList()
    val chapterEnds: MutableList<Long> = ArrayList()
    lateinit var book: Book
        private set
    var initialTime: Long = 0L
        private set
    private var installed = false

    fun install(): Book {
        val all = ByteArrayOutputStream()
        var offset = 0L
        chapterStarts.clear()
        chapterEnds.clear()
        for (text in chapterTexts) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            chapterStarts.add(offset)
            offset += bytes.size
            chapterEnds.add(offset)
            all.write(bytes)
        }
        file.writeBytes(all.toByteArray())
        val oldTime = System.currentTimeMillis() - 180_000L
        file.setLastModified(oldTime)
        initialTime = oldTime
        val now = System.currentTimeMillis()
        val created = Book(
            bookUrl = bookUrl,
            originName = fileName,
            name = bookName,
            author = "W4B Fixture",
            charset = "UTF-8",
            type = BookType.local or BookType.text,
            totalChapterNum = chapterTexts.size,
            durChapterIndex = 0,
            durChapterPos = 0,
            durChapterTime = initialTime,
            durChapterTitle = "Chapter 1",
            latestChapterTime = now,
            group = 0L,
            customTag = "w4b-fixture",
        )
        book = created
        appDb.bookDao.insert(created)
        chapters.clear()
        chapterTexts.forEachIndexed { index, _ ->
            chapters.add(
                BookChapter(
                    url = "w4b-$suffix-ch-$index",
                    title = "Chapter ${index + 1}",
                    bookUrl = bookUrl,
                    index = index,
                    start = chapterStarts[index],
                    end = chapterEnds[index],
                )
            )
        }
        appDb.bookChapterDao.insert(*chapters.toTypedArray())
        installed = true
        return created
    }

    override fun close() {
        if (!installed) {
            runCatching { file.delete() }
            return
        }
        installed = false
        runCatching {
            if (::book.isInitialized) {
                chapters.forEach { chapter -> BookHelp.delContent(book, chapter) }
            }
        }
        runCatching { appDb.bookChapterDao.delByBook(bookUrl) }
        runCatching { if (::book.isInitialized) appDb.bookDao.delete(book) }
        runCatching { TextFile.clear() }
        runCatching { file.delete() }
    }
}

internal fun w4bCreateUncachedBookFixture(
    context: Context,
    label: String,
): Pair<Book, BookChapter> {
    val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
    val url = "https://w4b.invalid/$label/$suffix"
    val book = Book(
        bookUrl = url,
        origin = "https://w4b.invalid/source/$suffix",
        originName = "w4b-$suffix.txt",
        name = "W4B-$label-$suffix",
        author = "W4B Fixture",
        type = BookType.text,
        totalChapterNum = 1,
        durChapterIndex = 0,
        durChapterPos = 0,
        durChapterTime = System.currentTimeMillis() - 60_000L,
    )
    val chapter = BookChapter(
        url = "$url/0",
        title = "Chapter 1",
        bookUrl = url,
        index = 0,
    )
    appDb.bookDao.insert(book)
    appDb.bookChapterDao.insert(chapter)
    return book to chapter
}

internal fun w4bDeleteBookFixture(book: Book, chapters: List<BookChapter> = emptyList()) {
    runCatching { chapters.forEach { BookHelp.delContent(book, it) } }
    runCatching { appDb.bookChapterDao.delByBook(book.bookUrl) }
    runCatching { appDb.bookDao.delete(book) }
}

/**
 * Book.equals 只比较 bookUrl（实体刻意覆盖），因此逐列比较除三个进度字段外的所有列。
 */
internal fun w4bBookExceptProgressEquals(before: Book, after: Book): Boolean =
    before.name == after.name &&
        before.author == after.author &&
        before.origin == after.origin &&
        before.originName == after.originName &&
        before.charset == after.charset &&
        before.type == after.type &&
        before.group == after.group &&
        before.customTag == after.customTag &&
        before.kind == after.kind &&
        before.coverUrl == after.coverUrl &&
        before.customCoverUrl == after.customCoverUrl &&
        before.intro == after.intro &&
        before.customIntro == after.customIntro &&
        before.durChapterTitle == after.durChapterTitle &&
        before.totalChapterNum == after.totalChapterNum &&
        before.latestChapterTitle == after.latestChapterTitle &&
        before.latestChapterTime == after.latestChapterTime &&
        before.lastCheckTime == after.lastCheckTime &&
        before.lastCheckCount == after.lastCheckCount &&
        before.wordCount == after.wordCount &&
        before.canUpdate == after.canUpdate &&
        before.order == after.order &&
        before.syncTime == after.syncTime &&
        before.readConfig == after.readConfig &&
        before.variable == after.variable &&
        before.persistedCoverUrl == after.persistedCoverUrl

internal fun w4bReadAloudState(session: McpSession): JsonObject {
    val result = session.callTool("get_read_aloud_state")
    result.assertEnvelopeConsistent()
    if (result.code != "OK") {
        throw AssertionError("get_read_aloud_state 失败: ${result.code} ${result.message} data=${result.data}")
    }
    return result.data ?: throw AssertionError("get_read_aloud_state 缺少 data")
}

internal fun w4bAssertNewFailure(
    result: McpToolCall,
    expectedCode: String,
    expectedReason: String? = null,
) {
    result.assertEnvelopeConsistent()
    assertEquals("错误码", expectedCode, result.code)
    assertTrue("isError 必须为 true", result.isError)
    val data = result.data ?: throw AssertionError("新失败封套缺少 data: ${result.envelope}")
    assertEquals("schemaVersion", 1, data.w4bInt("schemaVersion"))
    assertTrue("reason 必须非空", !data.w4bStr("reason").isNullOrBlank())
    if (expectedReason != null) {
        assertEquals("reason", expectedReason, data.w4bStr("reason"))
    }
    assertTrue("guidance 必须存在（string 或 null）", data.containsKey("guidance"))
    assertTrue("message 必须非空", !result.message.isNullOrBlank())
    assertEquals("新失败 data 只允许 schemaVersion/reason/guidance", setOf("schemaVersion", "reason", "guidance"), data.keys)
}
