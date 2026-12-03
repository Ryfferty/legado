package io.legado.app.help.pack

import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 受限下载器的 JVM 单测：用 [ServerSocket] 在 127.0.0.1 上起真实回环
 * 服务（不访问外部网络），真实验证 HTTPS 默认策略、逐跳重定向、
 * 连接/读取/总时限、流式上限与双哈希结果。
 *
 * 回环目标按生产规则必须经用户显式选择「局域网开发用途」，因此下载
 * 入口显式传 allowLanDevelopment=true（与 UI 确认后的构造一致）；
 * 未确认时的拒绝路径单独断言服务端零请求。
 *
 * 不用 `com.sun.net.httpserver`：app 单测以 android.jar 作引导类路径编译，
 * 该 JDK 专有模块不在其中（门禁实测 `Unresolved reference 'sun'`）。
 */
class PackImportDownloaderTest {

    private lateinit var cacheDir: File
    private lateinit var server: TestHttpServer

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("pack-import-download").toFile()
        server = TestHttpServer()
    }

    @After
    fun tearDown() {
        server.close()
        cacheDir.deleteRecursively()
    }

    @Test(timeout = 15_000)
    fun `downloads bytes and reports both hashes size and source`() {
        val payload = ByteArray(3 * 1024 + 17) { (it * 31 % 251).toByte() }
        server.route("/packs/demo.pack.zip") { exchange -> exchange.respondBytes(payload) }

        val result = downloader().download(
            "${server.baseUrl}/packs/demo.pack.zip",
            expectedSha256 = sha256Hex(payload).uppercase(Locale.ROOT),
            expectedMd5 = md5Hex(payload),
        )

        assertArrayEquals(payload, result.file.readBytes())
        assertEquals(payload.size.toLong(), result.sizeBytes)
        assertEquals(payload.size.toLong(), result.file.length())
        assertEquals(sha256Hex(payload), result.sha256)
        assertEquals(md5Hex(payload), result.md5)
        assertEquals("${server.baseUrl}/packs/demo.pack.zip", result.sourceUrl)
        assertEquals(result.sourceUrl, result.finalUrl)
        assertEquals("application/zip", result.contentType)
        assertEquals("demo.pack.zip", result.suggestedFileName)
        assertEquals(cacheDir.canonicalFile, result.file.canonicalFile.parentFile)
    }

    @Test(timeout = 15_000)
    fun `sha256 mismatch fails and leaves no cache file`() {
        server.route("/demo.pack.zip") { exchange ->
            exchange.respondBytes("tampered".toByteArray())
        }

        val error = assertThrows(PackException::class.java) {
            downloader().download(
                "${server.baseUrl}/demo.pack.zip",
                expectedSha256 = "0".repeat(64),
            )
        }

        assertEquals(PackErrorCode.IO_FAILED, error.diagnostic.code)
        assertTrue(error.diagnostic.message.contains("sha256"))
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `md5 mismatch fails independently of a matching sha256`() {
        val payload = "md5-check".toByteArray()
        server.route("/demo.pack.zip") { exchange -> exchange.respondBytes(payload) }

        val error = assertThrows(PackException::class.java) {
            downloader().download(
                "${server.baseUrl}/demo.pack.zip",
                expectedSha256 = sha256Hex(payload),
                expectedMd5 = "f".repeat(32),
            )
        }

        assertEquals(PackErrorCode.IO_FAILED, error.diagnostic.code)
        assertTrue(error.diagnostic.message.contains("md5"))
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `malformed expected hash is rejected before any request`() {
        val error = assertThrows(PackException::class.java) {
            downloader().download(
                "${server.baseUrl}/demo.pack.zip",
                expectedSha256 = "not-a-hash",
            )
        }

        assertEquals(PackErrorCode.INVALID_REQUEST, error.diagnostic.code)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `streaming limit aborts a chunked response without content length`() {
        val payload = ByteArray(4 * 1024) { it.toByte() }
        server.route("/big.pack.zip") { exchange ->
            // sendResponseHeaders(200, 0) 使用 chunked 编码，没有 Content-Length，
            // 只能靠流式累计上限发现超限。
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(payload) }
        }

        val error = assertThrows(PackException::class.java) {
            downloader(maxBytes = 1024).download("${server.baseUrl}/big.pack.zip")
        }

        assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, error.diagnostic.code)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `declared content length over the limit is rejected before reading`() {
        server.route("/declared.pack.zip") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/zip")
            exchange.sendResponseHeaders(200, 4096)
            exchange.responseBody.use { it.write(ByteArray(16)) }
        }

        val error = assertThrows(PackException::class.java) {
            downloader(maxBytes = 1024).download("${server.baseUrl}/declared.pack.zip")
        }

        assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, error.diagnostic.code)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `follows redirects manually and reports the final url`() {
        val payload = "redirect-target".toByteArray()
        server.route("/start.zip") { exchange ->
            exchange.responseHeaders.add("Location", "/final/demo.pack.zip")
            exchange.sendResponseHeaders(302, -1)
        }
        server.route("/final/demo.pack.zip") { exchange -> exchange.respondBytes(payload) }

        val result = downloader().download("${server.baseUrl}/start.zip")

        assertArrayEquals(payload, result.file.readBytes())
        assertEquals("${server.baseUrl}/start.zip", result.sourceUrl)
        assertEquals("${server.baseUrl}/final/demo.pack.zip", result.finalUrl)
    }

    @Test(timeout = 15_000)
    fun `redirect to a cleartext remote host is refused by policy`() {
        // 字面公网地址: 重定向目标解析不依赖外部 DNS, 仍必须是策略拒绝。
        server.route("/start.zip") { exchange ->
            exchange.responseHeaders.add("Location", "http://8.8.8.8/evil.zip")
            exchange.sendResponseHeaders(302, -1)
        }

        val error = assertThrows(PackException::class.java) {
            downloader().download("${server.baseUrl}/start.zip")
        }

        assertEquals(PackErrorCode.PERMISSION_DENIED, error.diagnostic.code)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `redirect policy rechecks scheme and resolved target scope on every hop`() {
        val publicFrom = "https://pack.example.com/start.zip".toHttpUrl()
        val publicTarget = resolvedTarget("8.8.8.8")
        val loopbackTarget = resolvedTarget("127.0.0.1")

        // HTTPS→HTTP 降级一律拒绝（即便本次下载已确认局域网用途）。
        listOf(
            "http://127.0.0.1:8080/evil.zip",
            "http://[::1]:8080/evil.zip",
        ).forEach { target ->
            listOf(false, true).forEach { allowLan ->
                val error = assertThrows(PackException::class.java) {
                    PackImportDownloadPolicy.checkRedirectStatic(
                        publicFrom,
                        target.toHttpUrl(),
                        allowLanDevelopment = allowLan,
                    )
                }
                assertEquals(PackErrorCode.PERMISSION_DENIED, error.diagnostic.code)
                assertTrue(error.diagnostic.message.contains("HTTPS"))
            }
        }

        // 公网 HTTPS → 公网 HTTPS: 放行。
        PackImportDownloadPolicy.checkRedirectStatic(
            publicFrom,
            "https://pack.example.com/final.zip".toHttpUrl(),
            allowLanDevelopment = false,
        )

        // 公网来源 → 私网/环回目标: 即使已确认局域网用途也拒绝, 防止远端源
        // 把下载引向本机/局域网服务。
        val loopbackHttps = "https://127.0.0.1:8443/evil.zip".toHttpUrl()
        listOf(false, true).forEach { allowLan ->
            val error = assertThrows(PackException::class.java) {
                PackImportDownloadPolicy.checkRedirectTarget(
                    fromTarget = publicTarget,
                    to = loopbackHttps,
                    toTarget = loopbackTarget,
                    allowLanDevelopment = allowLan,
                )
            }
            assertEquals(PackErrorCode.PERMISSION_DENIED, error.diagnostic.code)
            assertTrue(
                error.diagnostic.message.contains("私网") ||
                    error.diagnostic.message.contains("环回"),
            )
        }

        // 局域网/环回来源 → 局域网/环回目标: 仅在用户确认后允许。
        PackImportDownloadPolicy.checkRedirectTarget(
            fromTarget = loopbackTarget,
            to = loopbackHttps,
            toTarget = loopbackTarget,
            allowLanDevelopment = true,
        )
        val unconfirmed = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.checkRedirectTarget(
                fromTarget = loopbackTarget,
                to = loopbackHttps,
                toTarget = loopbackTarget,
                allowLanDevelopment = false,
            )
        }
        assertEquals(PackErrorCode.PERMISSION_DENIED, unconfirmed.diagnostic.code)

        // 已确认局域网开发用途的 http→http 环回重定向仍允许（本地联调路径）。
        PackImportDownloadPolicy.checkRedirectStatic(
            "http://127.0.0.1:8080/start.zip".toHttpUrl(),
            "http://127.0.0.1:8080/final.zip".toHttpUrl(),
            allowLanDevelopment = true,
        )
        PackImportDownloadPolicy.checkRedirectTarget(
            fromTarget = loopbackTarget,
            to = "http://127.0.0.1:8080/final.zip".toHttpUrl(),
            toTarget = loopbackTarget,
            allowLanDevelopment = true,
        )
    }

    @Test(timeout = 15_000)
    fun `redirect limit is enforced`() {
        server.route("/loop.zip") { exchange ->
            exchange.responseHeaders.add("Location", "/loop.zip")
            exchange.sendResponseHeaders(302, -1)
        }

        val error = assertThrows(PackException::class.java) {
            downloader(maxRedirects = 2).download("${server.baseUrl}/loop.zip")
        }

        assertEquals(PackErrorCode.INVALID_REQUEST, error.diagnostic.code)
        assertTrue(error.diagnostic.message.contains("重定向"))
    }

    @Test(timeout = 15_000)
    fun `read timeout aborts a stalled response`() {
        server.route("/slow.pack.zip") { exchange ->
            Thread.sleep(1_500)
            exchange.respondBytes(ByteArray(8))
        }

        val error = assertThrows(PackException::class.java) {
            downloader(readTimeoutMs = 200, totalTimeoutMs = 10_000)
                .download("${server.baseUrl}/slow.pack.zip")
        }

        assertEquals(PackErrorCode.TIMEOUT, error.diagnostic.code)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `total time limit aborts a slow trickle before it finishes`() {
        server.route("/trickle.pack.zip") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                repeat(400) {
                    output.write(1)
                    output.flush()
                    Thread.sleep(10)
                }
            }
        }

        val startedNanos = System.nanoTime()
        val error = assertThrows(PackException::class.java) {
            downloader(readTimeoutMs = 5_000, totalTimeoutMs = 400)
                .download("${server.baseUrl}/trickle.pack.zip")
        }
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000

        assertEquals(PackErrorCode.TIMEOUT, error.diagnostic.code)
        // 服务端要写 4s；总时限（而不是单次读取超时）必须在预算附近中止。
        assertTrue("总时限未生效，耗时 $elapsedMs ms", elapsedMs < 3_000)
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `non success status fails without leaving a cache file`() {
        server.route("/missing.pack.zip") { exchange ->
            exchange.sendResponseHeaders(404, -1)
        }

        val error = assertThrows(PackException::class.java) {
            downloader().download("${server.baseUrl}/missing.pack.zip")
        }

        assertEquals(PackErrorCode.IO_FAILED, error.diagnostic.code)
        assertTrue(error.diagnostic.message.contains("404"))
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `download target directory is created and suggested name is sanitized`() {
        val nestedCache = File(cacheDir, "packs/cache")
        // 服务端按解码后的 URI 路径分派；文件名提示里的 ":" 与 "\" 必须被
        // 替换掉，不能把 Windows 保留字符或路径分隔符带进 PackImportHint。
        server.route("/packs/demo:name\\evil.zip") { exchange ->
            exchange.respondBytes(byteArrayOf(1, 2, 3))
        }

        val result = downloader(cacheDir = nestedCache)
            .download("${server.baseUrl}/packs/demo%3Aname%5Cevil.zip?download=1")

        assertEquals(3L, result.sizeBytes)
        assertEquals(nestedCache.canonicalFile, result.file.canonicalFile.parentFile)
        assertEquals("demo_name_evil.zip", result.suggestedFileName)
        assertTrue(result.suggestedFileName.none { it.isISOControl() })
    }

    @Test
    fun `policy gates cleartext and internal targets on explicit LAN development confirmation`() {
        val publicTarget = resolvedTarget("8.8.8.8")
        val loopbackTarget = resolvedTarget("127.0.0.1")
        val publicHttp = "http://example.com/demo.pack.zip".toHttpUrl()
        val loopbackHttp = "http://127.0.0.1:8080/x.zip".toHttpUrl()
        val loopbackHttps = "https://127.0.0.1:8443/x.zip".toHttpUrl()
        val publicHttps = "https://example.com/x.zip".toHttpUrl()

        // 未确认局域网开发用途: 明文 HTTP 在 DNS 之前就被拒绝。
        val cleartextDenied = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.checkInitialStatic(publicHttp, allowLanDevelopment = false)
        }
        assertEquals(PackErrorCode.PERMISSION_DENIED, cleartextDenied.diagnostic.code)

        // 用户确认后, 明文也只允许私网/环回目标; 公网明文一律拒绝。
        PackImportDownloadPolicy.checkInitialStatic(loopbackHttp, allowLanDevelopment = true)
        val publicCleartext = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.checkInitialTarget(
                publicHttp,
                publicTarget,
                allowLanDevelopment = true,
            )
        }
        assertEquals(PackErrorCode.PERMISSION_DENIED, publicCleartext.diagnostic.code)

        // 私网/环回 HTTPS 目标同样必须确认; 公网 HTTPS 默认放行。
        val lanHttpsDenied = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.checkInitialTarget(
                loopbackHttps,
                loopbackTarget,
                allowLanDevelopment = false,
            )
        }
        assertEquals(PackErrorCode.PERMISSION_DENIED, lanHttpsDenied.diagnostic.code)
        PackImportDownloadPolicy.checkInitialTarget(
            loopbackHttps,
            loopbackTarget,
            allowLanDevelopment = true,
        )
        PackImportDownloadPolicy.checkInitialTarget(
            publicHttps,
            publicTarget,
            allowLanDevelopment = false,
        )

        listOf(
            "https://user:pass@example.com/x.zip",
            "https://example.com/x.zip#fragment",
        ).forEach { raw ->
            val error = assertThrows(PackException::class.java) {
                PackImportDownloadPolicy.parse(raw)
            }
            assertEquals(PackErrorCode.INVALID_REQUEST, error.diagnostic.code)
        }

        val notAUrl = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.parse("not a url")
        }
        assertEquals(PackErrorCode.INVALID_REQUEST, notAUrl.diagnostic.code)
    }

    @Test
    fun `resolved address classification covers internal ranges without host string checks`() {
        listOf(
            "127.0.0.1",
            "127.255.0.1",
            "::1",
            "10.1.2.3",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.1.1",
            "100.64.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "::ffff:192.168.1.1",
        ).forEach { literal ->
            assertTrue(
                "内部地址未识别: $literal",
                PackImportDownloadPolicy.isLanDevelopmentAddress(InetAddress.getByName(literal)),
            )
        }
        listOf(
            "8.8.8.8",
            "1.1.1.1",
            "172.32.0.1",
            "192.169.0.1",
            "2001:4860:4860::8888",
        ).forEach { literal ->
            assertFalse(
                "公网地址被误判为内部地址: $literal",
                PackImportDownloadPolicy.isLanDevelopmentAddress(InetAddress.getByName(literal)),
            )
        }
    }

    @Test
    fun `preflight asks for LAN confirmation only for cleartext or internal targets`() {
        val loopbackHttp = PackImportDownloadPolicy.preflight("http://127.0.0.1:8080/pack.zip")
        assertTrue(loopbackHttp is PackImportDownloadPolicy.Preflight.RequiresLanDevelopment)
        val loopbackHttpConfirmation =
            loopbackHttp as PackImportDownloadPolicy.Preflight.RequiresLanDevelopment
        assertTrue("明文目标必须提示明文风险", loopbackHttpConfirmation.cleartext)
        assertTrue(loopbackHttpConfirmation.addresses.contains("127.0.0.1"))

        val loopbackHttps = PackImportDownloadPolicy.preflight("https://127.0.0.1:8443/pack.zip")
        assertTrue(loopbackHttps is PackImportDownloadPolicy.Preflight.RequiresLanDevelopment)
        val loopbackHttpsConfirmation =
            loopbackHttps as PackImportDownloadPolicy.Preflight.RequiresLanDevelopment
        assertFalse("HTTPS 目标不应误报明文风险", loopbackHttpsConfirmation.cleartext)

        // 域名同样按解析结果判定, localhost 不再是隐式放行的特殊字符串。
        val namedLoopback = PackImportDownloadPolicy.preflight("https://localhost:8443/pack.zip")
        assertTrue(namedLoopback is PackImportDownloadPolicy.Preflight.RequiresLanDevelopment)

        val publicHttps = PackImportDownloadPolicy.preflight("https://8.8.8.8/pack.zip")
        assertTrue(publicHttps is PackImportDownloadPolicy.Preflight.Allowed)

        // 公网明文不属于局域网开发用途: 预检直接拒绝, 不弹确认。
        val publicCleartext = assertThrows(PackException::class.java) {
            PackImportDownloadPolicy.preflight("http://8.8.8.8/pack.zip")
        }
        assertEquals(PackErrorCode.PERMISSION_DENIED, publicCleartext.diagnostic.code)
    }

    @Test(timeout = 15_000)
    fun `loopback download without LAN confirmation is refused before any request`() {
        server.route("/demo.pack.zip") { exchange -> exchange.respondBytes(byteArrayOf(1)) }
        val before = server.requestCount.get()

        val error = assertThrows(PackException::class.java) {
            downloader(allowLanDevelopment = false)
                .download("${server.baseUrl}/demo.pack.zip")
        }

        assertEquals(PackErrorCode.PERMISSION_DENIED, error.diagnostic.code)
        assertEquals("未确认局域网用途时不得发出任何请求", before, server.requestCount.get())
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `managed cache ownership is limited to this downloader directory`() {
        val owned = File(cacheDir, "pack_import_0123456789abcdef.download")
            .apply { writeText("owned") }
        assertTrue(PackImportDownloader.isManagedCacheFile(owned, cacheDir))

        val foreignDir = File(cacheDir.parentFile, cacheDir.name + "-foreign").apply { mkdirs() }
        try {
            val foreign = File(foreignDir, "pack_import_0123456789abcdef.download")
                .apply { writeText("foreign") }
            assertFalse(PackImportDownloader.isManagedCacheFile(foreign, cacheDir))
        } finally {
            foreignDir.deleteRecursively()
        }

        val unrelated = File(cacheDir, "user-upload.zip").apply { writeText("user") }
        assertFalse(PackImportDownloader.isManagedCacheFile(unrelated, cacheDir))
        assertFalse(
            PackImportDownloader.isManagedCacheFile(
                File(cacheDir, "pack_import_missing.download"),
                cacheDir,
            )
        )
    }

    @Test
    fun `managed cache deletion reports ownership and leaves no residue`() {
        val owned = File(cacheDir, "pack_import_0123456789abcdef.download")
            .apply { writeText("owned") }
        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.DELETED,
            PackImportDownloader.deleteManagedCacheFile(owned, cacheDir),
        )
        assertFalse(owned.exists())
        assertTrue(cacheDir.listFiles().isNullOrEmpty())

        // 已不存在与不属于下载器的文件都不会被当作“删除成功”或误删。
        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING,
            PackImportDownloader.deleteManagedCacheFile(owned, cacheDir),
        )
        val unrelated = File(cacheDir, "user-upload.zip").apply { writeText("user") }
        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED,
            PackImportDownloader.deleteManagedCacheFile(unrelated, cacheDir),
        )
        assertTrue(unrelated.exists())
    }

    /** 用字面地址构造解析结果，避免策略单测依赖外部 DNS。 */
    private fun resolvedTarget(literal: String): PackImportDownloadPolicy.ResolvedTarget {
        val address = InetAddress.getByName(literal)
        val scope = if (PackImportDownloadPolicy.isLanDevelopmentAddress(address)) {
            PackImportDownloadPolicy.TargetScope.LAN_DEVELOPMENT
        } else {
            PackImportDownloadPolicy.TargetScope.PUBLIC
        }
        return PackImportDownloadPolicy.ResolvedTarget(scope, listOf(address))
    }

    /**
     * 单测服务只监听 `127.0.0.1`；按生产规则，这属于必须经用户显式选择
     * 「局域网开发用途」的目标，因此在测试下载入口显式传入确认标志，
     * 与 UI 确认后的构造方式一致。拒绝路径单测单独传 false。
     */
    private fun downloader(
        cacheDir: File = this.cacheDir,
        maxBytes: Long = PackImportDownloader.DEFAULT_MAX_BYTES,
        connectTimeoutMs: Long = 2_000,
        readTimeoutMs: Long = 2_000,
        totalTimeoutMs: Long = 10_000,
        maxRedirects: Int = PackImportDownloader.DEFAULT_MAX_REDIRECTS,
        allowLanDevelopment: Boolean = true,
    ): PackImportDownloader = PackImportDownloader(
        cacheDir = cacheDir,
        maxBytes = maxBytes,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        totalTimeoutMs = totalTimeoutMs,
        maxRedirects = maxRedirects,
        allowLanDevelopment = allowLanDevelopment,
    )

    private fun TestExchange.respondBytes(
        body: ByteArray,
        status: Int = 200,
        contentType: String = "application/zip",
    ) {
        responseHeaders.add("Content-Type", contentType)
        sendResponseHeaders(status, body.size.toLong())
        responseBody.use { it.write(body) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun md5Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("MD5").digest(bytes))

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { byte ->
            val value = byte.toInt() and 0xff
            append(HEX_ALPHABET[value ushr 4])
            append(HEX_ALPHABET[value and 0x0f])
        }
    }

    /**
     * 回环 HTTP mock：按解码后的请求路径精确分派到测试注册的处理器。
     * 只实现测试需要的固定长度与 chunked 两种响应；超限/超时用例中客户端会
     * 主动断开，处理器写入失败被吞掉是预期行为。
     */
    private class TestHttpServer : AutoCloseable {

        /** 收到的连接请求数; “确认前不得访问”用例据此断言零请求。 */
        val requestCount = AtomicInteger()

        private val routes = ConcurrentHashMap<String, (TestExchange) -> Unit>()
        private val executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "pack-import-test-http").apply { isDaemon = true }
        }
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

        init {
            Thread({ acceptLoop() }, "pack-import-test-http-accept").apply {
                isDaemon = true
                start()
            }
        }

        val port: Int get() = server.localPort

        val baseUrl: String get() = "http://127.0.0.1:$port"

        fun route(path: String, handler: (TestExchange) -> Unit) {
            routes[path] = handler
        }

        private fun acceptLoop() {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    if (server.isClosed) return
                    continue
                }
                executor.execute { serve(client) }
            }
        }

        private fun serve(client: Socket) {
            requestCount.incrementAndGet()
            client.use { socket ->
                val exchange = try {
                    TestExchange(socket, readRequestPath(socket.getInputStream()))
                } catch (_: Throwable) {
                    return
                }
                try {
                    val handler = routes[exchange.path]
                    if (handler == null) {
                        exchange.sendResponseHeaders(404, -1)
                    } else {
                        handler(exchange)
                    }
                } catch (_: Throwable) {
                    // 客户端已中止连接（超限/超时用例），忽略服务端写入失败。
                } finally {
                    try {
                        exchange.finish()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        private fun readRequestPath(input: InputStream): String {
            val buffered = BufferedInputStream(input)
            val requestLine = readLine(buffered) ?: throw IOException("empty request")
            val target = requestLine.split(' ').getOrNull(1)
                ?: throw IOException("malformed request line: $requestLine")
            while (true) {
                val header = readLine(buffered) ?: break
                if (header.isEmpty()) break
            }
            // 与 HttpServer.requestURI.path 一致：按百分号解码后的路径分派。
            return URI.create(target).path ?: "/"
        }

        private fun readLine(input: InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val value = input.read()
                if (value == -1) return if (line.isEmpty()) null else line.toString()
                if (value == '\n'.code) {
                    if (line.isNotEmpty() && line.last() == '\r') {
                        line.setLength(line.length - 1)
                    }
                    return line.toString()
                }
                line.append(value.toChar())
            }
        }

        override fun close() {
            try {
                server.close()
            } catch (_: IOException) {
            }
            executor.shutdownNow()
        }
    }

    private class TestExchange(
        socket: Socket,
        val path: String,
    ) {

        val responseHeaders = TestResponseHeaders()

        private val output = socket.getOutputStream()
        private var body: OutputStream? = null

        /**
         * 与 HttpServer 语义对齐：`-1` 无响应体，`0` 走 chunked（无
         * Content-Length），正数为声明的固定长度。
         */
        fun sendResponseHeaders(status: Int, responseLength: Long) {
            val head = buildString {
                append("HTTP/1.1 ").append(status).append(' ')
                    .append(reasonPhrase(status)).append("\r\n")
                responseHeaders.entries().forEach { (name, value) ->
                    append(name).append(": ").append(value).append("\r\n")
                }
                when {
                    responseLength == 0L -> {
                        append("Transfer-Encoding: chunked\r\n")
                        body = ChunkedOutputStream(output)
                    }

                    responseLength > 0L -> {
                        append("Content-Length: ").append(responseLength).append("\r\n")
                        body = output
                    }

                    else -> {
                        append("Content-Length: 0\r\n")
                        body = null
                    }
                }
                append("Connection: close\r\n\r\n")
            }
            output.write(head.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        val responseBody: OutputStream
            get() = body ?: output

        fun finish() {
            body?.close()
            output.flush()
        }
    }

    private class TestResponseHeaders {

        private val values = LinkedHashMap<String, MutableList<String>>()

        fun add(name: String, value: String) {
            values.getOrPut(name) { ArrayList() }.add(value)
        }

        fun entries(): List<Pair<String, String>> =
            values.flatMap { (name, entries) -> entries.map { name to it } }
    }

    /**
     * 极简 chunked 编码：每次 write 输出一个 chunk，close 写结束块。
     * 不关闭底层流，由 [TestExchange.finish] 统一收尾。
     */
    private class ChunkedOutputStream(private val target: OutputStream) : OutputStream() {

        private var closed = false

        override fun write(value: Int) {
            write(byteArrayOf(value.toByte()), 0, 1)
        }

        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            if (closed) throw IOException("chunked stream closed")
            if (count == 0) return
            target.write(Integer.toHexString(count).toByteArray(Charsets.ISO_8859_1))
            target.write(CRLF)
            target.write(bytes, offset, count)
            target.write(CRLF)
        }

        override fun flush() {
            target.flush()
        }

        override fun close() {
            if (closed) return
            closed = true
            target.write(TERMINATOR)
            target.flush()
        }

        private companion object {
            val CRLF = "\r\n".toByteArray(Charsets.ISO_8859_1)
            val TERMINATOR = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        }
    }

    companion object {
        private const val HEX_ALPHABET = "0123456789abcdef"
    }
}

private fun reasonPhrase(status: Int): String = when (status) {
    200 -> "OK"
    302 -> "Found"
    404 -> "Not Found"
    else -> "Status"
}