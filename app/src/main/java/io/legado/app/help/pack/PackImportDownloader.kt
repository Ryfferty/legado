package io.legado.app.help.pack

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val DOWNLOAD_DIAGNOSTIC_PATH = "import.download"
private const val HEX_ALPHABET = "0123456789abcdef"
private const val HEX_DIGITS = "0123456789abcdefABCDEF"

/**
 * 扩展包导入的受限下载器（深链/URL/粘贴/扫码四个下载入口共用，纯组件）。
 *
 * 安全约束均在本类内真实生效，不依赖全局 `HttpHelper.okHttpClient`：
 *
 * * **来源确认**：默认只接受公网 HTTPS。明文 `http` 与解析后落入私网/
 *   环回/链路本地等内部范围的 `https` 目标都只用于局域网开发用途：调用方
 *   必须在用户通过「局域网开发用途」确认后，以
 *   `allowLanDevelopment = true` 构造实例；本组件不发确认弹窗、也不静默
 *   放行。目标一律按 DNS 解析后的真实地址分类（`localhost` 等域名同样
 *   解析后判定），不做主机名字符串比对；公网明文一律拒绝。
 * * **独立 TLS 信任链**：使用 OkHttp 的默认 `SSLSocketFactory`/主机名校验，
 *   不安装 `SSLHelper` 的 unsafe trust manager，也不共享全局 client（全局
 *   client 关闭了证书校验，并带 cookie/日志/Cronet 拦截器）。
 * * **手动逐跳重定向**：`followRedirects(false)`/`followSslRedirects(false)`，
 *   每一跳重新解析目标主机并按真实地址分类：HTTPS→HTTP 降级一律拒绝，
 *   公网来源不得重定向到私网/环回地址（即使本次下载已确认局域网开发
 *   用途），明文重定向只允许在已确认的局域网开发用途下进行；超过
 *   [maxRedirects] 报错。实际连接只使用本组件已校验的解析结果（自定义
 *   [Dns]），避免校验与实际连接之间被 DNS 重绑定。请求不携带
 *   Cookie/Authorization（默认 `CookieJar.NO_COOKIES`，只加固定
 *   `User-Agent`/`Accept`）。
 * * **时限**：连接超时 [connectTimeoutMs]、单次读取超时 [readTimeoutMs]、
 *   覆盖重定向与响应体读取的整次下载总时限 [totalTimeoutMs]。总时限通过
 *   每跳 `Call.timeout()` 的剩余预算加流式循环内的截止时间检查双重落实。
 * * **流式上限**：先按 `Content-Length` 预检，再在写盘循环中逐块累计，超过
 *   [maxBytes] 立即中止并删除半成品；响应体不会整体读入内存。
 * * **双哈希**：单次读取同时计算 SHA-256（对应导入链接 `?sha256=` 参数）与
 *   MD5（第二种独立算法），两个值都写入 [PackDownloadResult]。调用方传入
 *   [download] 的 `expectedSha256`/`expectedMd5` 时逐一比对，任一不符即按
 *   完整性失败处理（`IO_FAILED`，与框架 `verifyStagedContent` 校验暂存内容
 *   使用同一错误码），并删除已下载文件。
 *
 * 产物与副作用：下载文件写入 [cacheDir]（默认可经 [fromAppCache] 使用
 * `cacheDir/pack_import`，跟随 `SharedJsScope` 的 `cacheDir/shareJs` 等既有
 * 缓存目录习惯），文件名随机生成；它只是给 `PackManager.prepareImport`
 * 读取的缓存副本，导入器会自行再暂存，调用方应在预览结束后用
 * [deleteManagedCacheFile] 删除并检查结果。需要把副本转交给另一个页面/
 * 组件时，用 [isManagedCacheFile] 确认文件确实由本类在该缓存目录创建，
 * 再在 `prepareImport` 完成（成功、失败或取消）后删除；不要按 URI/路径
 * 任意删除用户文件。本类不注册后台任务、开机自启或定期清理，未被调用时
 * 零副作用（纯增量）。
 *
 * 线程：`download` 是阻塞调用，必须在 IO 线程/协程派发器中执行，不得在主
 * 线程直接调用。
 */
class PackImportDownloader(
    private val cacheDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    /**
     * 用户已显式选择「局域网开发用途」：允许明文 HTTP，并允许访问解析后
     * 属于私网/环回范围的 HTTPS 目标。只应由 UI 在用户确认后置位；
     * 本组件不会自行确认或静默放行。
     */
    private val allowLanDevelopment: Boolean = false,
) {

    init {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        require(connectTimeoutMs > 0L) { "connectTimeoutMs must be positive" }
        require(readTimeoutMs > 0L) { "readTimeoutMs must be positive" }
        require(totalTimeoutMs > 0L) { "totalTimeoutMs must be positive" }
        require(maxRedirects >= 0) { "maxRedirects must not be negative" }
    }

    /** [deleteManagedCacheFile] 的结果; 调用方据此记录失败诊断。 */
    enum class CacheFileDeleteResult {
        DELETED,
        ALREADY_MISSING,
        NOT_MANAGED,
        FAILED,
    }

    /**
     * 下载 [urlText] 到 [cacheDir] 下的随机缓存文件，返回本地路径、两哈希、
     * 字节数与来源 URL。
     *
     * @param expectedSha256 可选；导入链接声明的 SHA-256（64 位十六进制，
     *   大小写均可）。非空时下载完成后必须一致，否则抛 `IO_FAILED` 并删除
     *   文件。
     * @param expectedMd5 可选；第二种算法的期望值（32 位十六进制），校验语义
     *   同上。
     * @throws PackException 协议/权限错误用 `INVALID_REQUEST`/`PERMISSION_DENIED`，
     *   网络与哈希失败用 `IO_FAILED`，超限用 `IMPORT_LIMIT_EXCEEDED`，超时用
     *   `TIMEOUT`；任何失败都不会留下半成品文件。
     */
    fun download(
        urlText: String,
        expectedSha256: String? = null,
        expectedMd5: String? = null,
    ): PackDownloadResult {
        // 不依赖 DNS 的协议/明文检查先做：被拒绝的目标不触发任何解析或网络访问。
        val startUrl = PackImportDownloadPolicy.parse(urlText)
        PackImportDownloadPolicy.checkInitialStatic(startUrl, allowLanDevelopment)
        val expectedSha = normalizeExpected(expectedSha256, 64, "sha256")
        val expectedMd = normalizeExpected(expectedMd5, 32, "md5")
        val deadline = deadlineNanos()
        // 目标分类与实际连接使用同一次 DNS 解析结果（见 [PolicyDns]），
        // 避免校验之后再次解析被重绑定到另一类地址。
        var currentTarget = PackImportDownloadPolicy.resolve(startUrl)
        PackImportDownloadPolicy.checkInitialTarget(startUrl, currentTarget, allowLanDevelopment)
        ensureCacheDir()
        val targetFile = try {
            File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, cacheDir)
        } catch (error: IOException) {
            throw ioFailure("创建下载缓存文件失败: ${describe(error)}", error)
        }
        val hasher = DualHasher()
        val dns = PolicyDns()
        dns.remember(startUrl.host, currentTarget.addresses)
        val client = buildClient(dns)
        var currentResponse: Response? = null
        var completed = false
        try {
            var url = startUrl
            var redirects = 0
            while (true) {
                ensureWithinDeadline(deadline)
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", ACCEPT)
                    .build()
                val call = client.newCall(request)
                // 总时限：每一跳只拿到剩余预算，跨重定向累计也不可能超出。
                call.timeout().timeout(remainingMillis(deadline), TimeUnit.MILLISECONDS)
                val response = try {
                    call.execute()
                } catch (error: InterruptedIOException) {
                    throw timeoutFailure(error)
                } catch (error: IOException) {
                    throw ioFailure("下载请求失败: ${describe(error)}", error)
                }
                currentResponse = response
                val location = response.header("Location")
                if (response.code in REDIRECT_CODES && location != null) {
                    if (redirects >= maxRedirects) {
                        throw invalidRequest("重定向次数超过上限 $maxRedirects")
                    }
                    val next = url.resolve(location)
                        ?: throw invalidRequest("重定向地址无效")
                    // 降级/明文检查先于解析；再解析目标真实地址并按私网/
                    // 环回范围约束，校验结果同时钉住下一跳的实际连接。
                    PackImportDownloadPolicy.checkRedirectStatic(
                        url,
                        next,
                        allowLanDevelopment,
                    )
                    val nextTarget = PackImportDownloadPolicy.resolve(next)
                    PackImportDownloadPolicy.checkRedirectTarget(
                        fromTarget = currentTarget,
                        to = next,
                        toTarget = nextTarget,
                        allowLanDevelopment = allowLanDevelopment,
                    )
                    dns.remember(next.host, nextTarget.addresses)
                    response.close()
                    currentResponse = null
                    url = next
                    currentTarget = nextTarget
                    redirects++
                    continue
                }
                if (!response.isSuccessful) {
                    throw ioFailure("下载失败: HTTP ${response.code}", null)
                }
                val body = response.body
                val declaredBytes = body.contentLength()
                if (declaredBytes > maxBytes) {
                    throw limitFailure("声明长度", declaredBytes)
                }
                val contentType = body.contentType()?.toString()
                val sizeBytes = streamToFile(body, targetFile, deadline, hasher)
                val sha256 = hasher.sha256Hex()
                val md5 = hasher.md5Hex()
                verifyExpected("sha256", expectedSha, sha256)
                verifyExpected("md5", expectedMd, md5)
                completed = true
                return PackDownloadResult(
                    file = targetFile,
                    sourceUrl = startUrl.toString(),
                    finalUrl = url.toString(),
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                    md5 = md5,
                    contentType = contentType,
                    suggestedFileName = suggestFileName(url),
                )
            }
        } finally {
            currentResponse?.let { closeQuietly(it) }
            shutdownClient(client)
            if (!completed) {
                // 超限/超时/哈希不符/写盘失败都不留半成品。
                targetFile.delete()
            }
        }
    }

    /**
     * 把响应体流式写入 [target]，同时累计双哈希并执行字节上限检查。
     * 任何读取/写入失败都转成带诊断的 [PackException]。
     */
    private fun streamToFile(
        body: ResponseBody,
        target: File,
        deadline: Long,
        hasher: DualHasher,
    ): Long {
        var received = 0L
        try {
            FileOutputStream(target).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        ensureWithinDeadline(deadline)
                        val read = try {
                            input.read(buffer)
                        } catch (error: InterruptedIOException) {
                            throw timeoutFailure(error)
                        } catch (error: IOException) {
                            throw ioFailure("读取下载内容失败: ${describe(error)}", error)
                        }
                        if (read < 0) break
                        received += read
                        if (received > maxBytes) {
                            throw limitFailure("已接收", received)
                        }
                        hasher.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
                output.flush()
            }
        } catch (error: PackException) {
            throw error
        } catch (error: IOException) {
            throw ioFailure("写入下载缓存失败: ${describe(error)}", error)
        }
        if (target.length() != received) {
            throw ioFailure(
                "缓存文件写入不完整: 期望 $received 字节, 实际 ${target.length()} 字节",
                null,
            )
        }
        return received
    }

    private fun buildClient(dns: Dns): OkHttpClient =
        OkHttpClient.Builder()
            .dns(dns)
            // 直连才能保证“校验过的解析地址 == 实际连接地址”; 若走系统代理,
            // Dns 只会解析代理主机, 目标私网/环回判定将失去意义。
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

    private fun shutdownClient(client: OkHttpClient) {
        client.connectionPool.evictAll()
        try {
            // 同步调用不依赖 dispatcher 线程池；关闭失败只影响资源回收，
            // 不覆盖已经产生的下载结果或错误。
            client.dispatcher.executorService.shutdown()
        } catch (_: Exception) {
            // 与 PackHttpClientImpl.close 的处理保持一致：尽力释放。
        }
    }

    /**
     * 只返回下载器已解析并校验过的地址。
     *
     * OkHttp 在连接阶段会再次调用 `Dns.lookup`；若允许其自行解析，策略校验
     * 与实际连接之间就可能被 DNS 重绑定换到另一类地址（例如校验时公网、
     * 连接时私网）。每一跳在发起请求前先 [remember]，未登记的 host 理论上
     * 不会出现，出现时 fail-closed。
     */
    private class PolicyDns : Dns {
        private val addressesByHost = HashMap<String, List<InetAddress>>()

        fun remember(host: String, addresses: List<InetAddress>) {
            synchronized(addressesByHost) {
                addressesByHost[host.lowercase(Locale.ROOT)] = addresses
            }
        }

        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = synchronized(addressesByHost) {
                addressesByHost[hostname.lowercase(Locale.ROOT)]
            }
            return addresses ?: throw UnknownHostException(
                "下载目标主机未经受限解析校验: $hostname"
            )
        }
    }

    private fun ensureCacheDir() {
        if (cacheDir.isDirectory) return
        if (!cacheDir.mkdirs() && !cacheDir.isDirectory) {
            throw ioFailure("无法创建下载缓存目录: ${cacheDir.absolutePath}", null)
        }
    }

    private fun deadlineNanos(): Long =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)

    private fun ensureWithinDeadline(deadline: Long) {
        remainingMillis(deadline)
    }

    private fun remainingMillis(deadline: Long): Long {
        val remaining = (deadline - System.nanoTime()) / 1_000_000L
        if (remaining <= 0L) throw timeoutFailure(null)
        return remaining
    }

    private fun normalizeExpected(raw: String?, hexChars: Int, label: String): String? {
        if (raw == null) return null
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.length != hexChars || value.any { it !in HEX_DIGITS }) {
            throw invalidRequest("$label 期望值必须是 $hexChars 位十六进制字符串")
        }
        return value.lowercase(Locale.ROOT)
    }

    private fun verifyExpected(label: String, expected: String?, actual: String) {
        if (expected == null || expected == actual) return
        throw PackException(
            PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = "下载内容 $label 校验失败: 期望 $expected, 实际 $actual",
                path = DOWNLOAD_DIAGNOSTIC_PATH,
                details = mapOf(
                    "expected_$label" to expected,
                    "actual_$label" to actual,
                ),
            )
        )
    }

    /**
     * 缓存文件名只是 [PackImportHint.fileName] 的展示提示，导入格式由内容
     * 探测决定；这里去掉路径分隔符、控制字符与 Windows 保留字符，避免把
     * URL 里的异常片段带进文件名。
     */
    private fun suggestFileName(url: HttpUrl): String {
        val raw = url.pathSegments.lastOrNull().orEmpty()
        val cleaned = buildString {
            raw.forEach { char ->
                val invalid = char == '/' || char == '\\' ||
                    char in WINDOWS_INVALID_FILE_CHARS || char.isISOControl()
                append(if (invalid) '_' else char)
            }
        }.trim().trim('.', ' ').take(MAX_FILE_NAME_CHARS)
        return cleaned.ifBlank { FALLBACK_FILE_NAME }
    }

    private fun timeoutFailure(cause: Throwable?): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.TIMEOUT,
                message = "扩展包下载超时（连接 ${connectTimeoutMs}ms / " +
                    "读取 ${readTimeoutMs}ms / 总时限 ${totalTimeoutMs}ms）",
                path = DOWNLOAD_DIAGNOSTIC_PATH,
            ),
            cause,
        )

    private fun limitFailure(kind: String, bytes: Long): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                message = "扩展包下载超过 $maxBytes 字节上限（$kind $bytes 字节）",
                path = DOWNLOAD_DIAGNOSTIC_PATH,
                details = mapOf(
                    "maxBytes" to maxBytes.toString(),
                    "observedBytes" to bytes.toString(),
                ),
            )
        )

    private fun ioFailure(message: String, cause: Throwable?): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = message,
                path = DOWNLOAD_DIAGNOSTIC_PATH,
            ),
            cause,
        )

    private fun invalidRequest(message: String): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.INVALID_REQUEST,
                message = message,
                path = DOWNLOAD_DIAGNOSTIC_PATH,
            )
        )

    private fun describe(error: Throwable): String {
        val text = error.message?.trim().orEmpty()
        return if (text.isEmpty()) error.javaClass.simpleName else text.take(200)
    }

    private fun closeQuietly(response: Response) {
        try {
            response.close()
        } catch (_: IOException) {
            // 关闭失败不影响主流程；连接由 client 回收兜底。
        }
    }

    /** 两个独立摘要（SHA-256 + MD5）在同一次读取中累计。 */
    private class DualHasher {
        private val sha256 = MessageDigest.getInstance("SHA-256")
        private val md5 = MessageDigest.getInstance("MD5")

        fun update(buffer: ByteArray, offset: Int, length: Int) {
            sha256.update(buffer, offset, length)
            md5.update(buffer, offset, length)
        }

        fun sha256Hex(): String = hex(sha256.digest())

        fun md5Hex(): String = hex(md5.digest())

        private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            bytes.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(HEX_ALPHABET[value ushr 4])
                append(HEX_ALPHABET[value and 0x0f])
            }
        }
    }

    companion object {

        /** 应用缓存目录下的下载子目录，与 `cacheDir/shareJs` 等既有习惯一致。 */
        const val CACHE_DIR_NAME = "pack_import"

        /** 与框架 `PackResourceLimits.maxPackBytes` 默认值 64 MiB 对齐。 */
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024 * 1024

        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 15_000L
        const val DEFAULT_READ_TIMEOUT_MS: Long = 30_000L
        const val DEFAULT_TOTAL_TIMEOUT_MS: Long = 120_000L
        const val DEFAULT_MAX_REDIRECTS: Int = 5

        private const val BUFFER_SIZE = 16 * 1024
        private const val TEMP_FILE_PREFIX = "pack_import_"
        private const val TEMP_FILE_SUFFIX = ".download"
        private const val FALLBACK_FILE_NAME = "pack.zip"
        private const val MAX_FILE_NAME_CHARS = 120
        private const val USER_AGENT = "Legado-PackImport/1"
        private const val ACCEPT = "application/zip, application/octet-stream, */*"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val WINDOWS_INVALID_FILE_CHARS =
            charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')

        /**
         * 按应用缓存目录惯例创建下载器：`cacheDir/pack_import`。
         * 目录在真正下载时才创建，构造本身无文件副作用。
         *
         * @param allowLanDevelopment 用户已通过界面对本次来源显式选择
         *   「局域网开发用途」；只有此时才允许明文 HTTP 或私网/环回目标。
         */
        fun fromAppCache(allowLanDevelopment: Boolean = false): PackImportDownloader =
            PackImportDownloader(
                cacheDir = File(appCtx.cacheDir, CACHE_DIR_NAME),
                allowLanDevelopment = allowLanDevelopment,
            )

        /**
         * 文件是否由 [download] 在 [cacheDir] 中创建。
         *
         * 只用于“转交下载副本后清理”的所有权判定：要求父目录（canonical）
         * 正好是下载缓存目录，且文件名符合 [download] 生成的随机前缀/后缀。
         * 任意 `content://`/`file://`、用户文件或缓存目录之外的文件一律返回
         * false，调用方不得删除。
         */
        fun isManagedCacheFile(
            file: File,
            cacheDir: File = File(appCtx.cacheDir, CACHE_DIR_NAME),
        ): Boolean {
            if (!file.isFile) return false
            if (!file.name.startsWith(TEMP_FILE_PREFIX) ||
                !file.name.endsWith(TEMP_FILE_SUFFIX)
            ) {
                return false
            }
            return runCatching {
                file.canonicalFile.parentFile == cacheDir.canonicalFile
            }.getOrDefault(false)
        }

        /**
         * 删除 [download] 创建的缓存副本, 把“已删除/本来就不存在/不是本类
         * 文件/删除失败”分开报告。只删除父目录为下载缓存目录且文件名符合
         * 下载器前缀/后缀的文件, 绝不按任意路径删除用户文件。
         */
        fun deleteManagedCacheFile(
            file: File,
            cacheDir: File = File(appCtx.cacheDir, CACHE_DIR_NAME),
        ): PackImportDownloader.CacheFileDeleteResult {
            if (!file.exists()) return PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING
            if (!isManagedCacheFile(file, cacheDir)) {
                return PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED
            }
            return if (file.delete() || !file.exists()) {
                PackImportDownloader.CacheFileDeleteResult.DELETED
            } else {
                PackImportDownloader.CacheFileDeleteResult.FAILED
            }
        }
    }
}

/**
 * URL 与解析后目标地址的安全策略（下载器内部使用，亦供 JVM 单测与入口
 * 下载前预检）。
 *
 * * 公网 HTTPS 默认放行；
 * * 明文 HTTP 与解析后属于私网/环回/链路本地等内部范围的 HTTPS 目标，
 *   都只用于局域网开发用途，必须由调用方在用户显式确认后传入
 *   `allowLanDevelopment = true`；公网明文一律拒绝；
 * * 目标按 [InetAddress] 真实地址分类（环回、链路本地、RFC1918、IPv6
 *   ULA、CGNAT 等），不对主机名字符串做放行判断，`localhost` 同样解析后
 *   判定；
 * * 重定向逐跳重新解析：HTTPS→HTTP 降级一律拒绝；公网来源不得重定向到
 *   私网/环回目标；明文重定向只允许已确认的局域网开发用途；
 * * [preflight] 只做 URL 解析与 DNS 解析，不发起 HTTP 请求，供界面在
 *   下载前弹出「局域网开发用途」确认。
 */
internal object PackImportDownloadPolicy {

    const val MAX_URL_CHARS = 8_192

    enum class TargetScope {
        PUBLIC,
        LAN_DEVELOPMENT,
    }

    data class ResolvedTarget(
        val scope: TargetScope,
        val addresses: List<InetAddress>,
    )

    /** 下载前预检结果；只有 [RequiresLanDevelopment] 需要用户显式确认。 */
    sealed class Preflight {
        data class Allowed(val url: HttpUrl) : Preflight()

        data class RequiresLanDevelopment(
            val url: HttpUrl,
            val addresses: List<String>,
            val cleartext: Boolean,
        ) : Preflight()
    }

    fun parse(raw: String): HttpUrl {
        val text = raw.trim()
        if (text.isEmpty()) throw invalid("下载 URL 为空")
        if (text.length > MAX_URL_CHARS) {
            throw invalid("下载 URL 超过 $MAX_URL_CHARS 字符")
        }
        val url = text.toHttpUrlOrNull()
            ?: throw invalid("下载 URL 必须是绝对 http(s) 地址")
        checkStatic(url)
        return url
    }

    private fun checkStatic(url: HttpUrl) {
        if (url.scheme != "https" && url.scheme != "http") {
            throw invalid("下载 URL 协议必须是 https（明文 http 仅限局域网开发用途）")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw invalid("下载 URL 不允许携带用户名或密码")
        }
        if (url.fragment != null) {
            throw invalid("下载 URL 不允许 fragment")
        }
    }

    /**
     * 下载前预检：解析 URL 与目标主机（DNS），不发起 HTTP 请求。
     *
     * * 明文 HTTP：目标解析为公网地址时直接拒绝（公网明文不属于局域网
     *   开发用途）；私网/环回地址返回需确认；
     * * HTTPS：目标解析为私网/环回地址时返回需确认，公网直接放行。
     */
    fun preflight(raw: String): Preflight {
        val url = parse(raw)
        val target = resolve(url)
        if (url.scheme == "http" && target.scope == TargetScope.PUBLIC) {
            throw permissionDenied(
                message = "扩展包下载默认仅允许 HTTPS；明文 HTTP 只用于局域网开发用途，" +
                    "不能指向公网地址",
                details = lanDetails(url, target),
            )
        }
        if (url.scheme == "http" || target.scope == TargetScope.LAN_DEVELOPMENT) {
            return Preflight.RequiresLanDevelopment(
                url = url,
                addresses = target.addresses.map { it.hostAddress.orEmpty() },
                cleartext = url.scheme == "http",
            )
        }
        return Preflight.Allowed(url)
    }

    /** 解析目标主机并按真实地址分类；解析失败是网络红牌，不静默回退。 */
    fun resolve(url: HttpUrl): ResolvedTarget {
        val addresses = try {
            InetAddress.getAllByName(url.host)
        } catch (error: UnknownHostException) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "无法解析下载主机: ${url.host}",
                    path = DOWNLOAD_DIAGNOSTIC_PATH,
                ),
                error,
            )
        }
        if (addresses.isEmpty()) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "下载主机没有可用地址: ${url.host}",
                    path = DOWNLOAD_DIAGNOSTIC_PATH,
                )
            )
        }
        val scope = if (addresses.any { isLanDevelopmentAddress(it) }) {
            TargetScope.LAN_DEVELOPMENT
        } else {
            TargetScope.PUBLIC
        }
        return ResolvedTarget(scope, addresses.toList())
    }

    /**
     * 初始地址中不依赖 DNS 的策略（协议、凭据、fragment）。未确认局域网
     * 开发用途时明文 HTTP 直接拒绝，不触发任何解析或网络访问。
     */
    fun checkInitialStatic(url: HttpUrl, allowLanDevelopment: Boolean) {
        checkStatic(url)
        if (url.scheme == "http" && !allowLanDevelopment) {
            throw permissionDenied(
                message = "扩展包下载默认仅允许 HTTPS；明文 HTTP 只用于经用户确认的" +
                    "局域网开发用途（127.0.0.1、[::1] 等也不例外）",
                details = mapOf("host" to url.host, "scheme" to url.scheme),
            )
        }
    }

    /** 初始地址按解析后真实地址的策略。 */
    fun checkInitialTarget(
        url: HttpUrl,
        target: ResolvedTarget,
        allowLanDevelopment: Boolean,
    ) {
        if (target.scope == TargetScope.LAN_DEVELOPMENT && !allowLanDevelopment) {
            throw permissionDenied(
                message = "目标主机解析到私网/环回地址；只有用户明确选择局域网开发用途后" +
                    "才允许下载",
                details = lanDetails(url, target),
            )
        }
        if (url.scheme == "http" && target.scope == TargetScope.PUBLIC) {
            throw permissionDenied(
                message = "明文 HTTP 仅用于局域网开发用途，不能指向公网地址",
                details = lanDetails(url, target),
            )
        }
    }

    /**
     * 重定向目标中不依赖 DNS 的策略；先于解析执行，保证 HTTPS→HTTP 降级
     * 与未确认的明文重定向不会触发对目标主机的 DNS 查询。
     */
    fun checkRedirectStatic(from: HttpUrl, to: HttpUrl, allowLanDevelopment: Boolean) {
        checkStatic(to)
        if (from.scheme == "https" && to.scheme == "http") {
            throw permissionDenied(
                message = "拒绝 HTTPS→HTTP 重定向降级（包括局域网/环回目标）",
                details = mapOf(
                    "from" to from.scheme,
                    "to" to to.scheme,
                    "toHost" to to.host,
                ),
            )
        }
        if (to.scheme == "http" && !allowLanDevelopment) {
            throw permissionDenied(
                message = "重定向目标使用明文 HTTP；只有局域网开发用途确认后才允许",
                details = mapOf("host" to to.host),
            )
        }
    }

    /**
     * 重定向目标按解析后真实地址的约束：
     * * 私网/环回目标只在本次下载已确认局域网开发用途、且来源本身也是
     *   私网/环回时才允许——公网源不能把下载引向本机/局域网服务；
     * * 明文重定向的最终目标仍必须是私网/环回地址，不能借重定向转向公网
     *   明文。
     */
    fun checkRedirectTarget(
        fromTarget: ResolvedTarget,
        to: HttpUrl,
        toTarget: ResolvedTarget,
        allowLanDevelopment: Boolean,
    ) {
        if (toTarget.scope == TargetScope.LAN_DEVELOPMENT) {
            if (!allowLanDevelopment) {
                throw permissionDenied(
                    message = "重定向目标解析到私网/环回地址；只有用户明确选择" +
                        "局域网开发用途后才允许",
                    details = lanDetails(to, toTarget),
                )
            }
            if (fromTarget.scope != TargetScope.LAN_DEVELOPMENT) {
                throw permissionDenied(
                    message = "拒绝从公网来源重定向到私网/环回地址",
                    details = lanDetails(to, toTarget),
                )
            }
        }
        if (to.scheme == "http" && toTarget.scope == TargetScope.PUBLIC) {
            throw permissionDenied(
                message = "明文 HTTP 重定向只能指向局域网开发服务",
                details = lanDetails(to, toTarget),
            )
        }
    }

    /**
     * 真实地址是否属于只应经局域网开发用途确认后访问的范围：环回、
     * 链路本地、站点本地（RFC1918）、任意本地、组播、IPv6 ULA（fc00::/7）、
     * CGNAT（100.64/10）、保留段（0/8、240/4）以及 IPv4-mapped IPv6。
     */
    fun isLanDevelopmentAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        return when (bytes.size) {
            4 -> isLanDevelopmentIpv4(bytes)
            16 -> {
                if ((bytes[0].toInt() and 0xfe) == 0xfc) return true // fc00::/7
                val mapped = bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
                mapped && isLanDevelopmentIpv4(bytes.copyOfRange(12, 16))
            }

            else -> false
        }
    }

    private fun isLanDevelopmentIpv4(bytes: ByteArray): Boolean {
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        return first == 0 || // 0.0.0.0/8
            first == 10 || // 10.0.0.0/8
            first == 127 || // 127.0.0.0/8
            (first == 172 && second in 16..31) || // 172.16.0.0/12
            (first == 192 && second == 168) || // 192.168.0.0/16
            (first == 169 && second == 254) || // 169.254.0.0/16
            first >= 240 || // 240.0.0.0/4 保留
            (first == 100 && second in 64..127) // 100.64.0.0/10 CGNAT
    }

    private fun lanDetails(url: HttpUrl, target: ResolvedTarget): Map<String, String> = mapOf(
        "host" to url.host,
        "addresses" to target.addresses.joinToString(",") { it.hostAddress.orEmpty() },
    )

    private fun invalid(message: String): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.INVALID_REQUEST,
                message = message,
                path = DOWNLOAD_DIAGNOSTIC_PATH,
            )
        )

    private fun permissionDenied(
        message: String,
        details: Map<String, String>,
    ): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.PERMISSION_DENIED,
                message = message,
                path = DOWNLOAD_DIAGNOSTIC_PATH,
                details = details,
            )
        )
}

/**
 * 一次受限下载的结果。
 *
 * [sourceUrl] 是调用方传入并经规范化后的原始地址；[finalUrl] 是手动跟随
 * 重定向后的最终地址（无重定向时两者相同）。[sha256]/[md5] 是对实际写入
 * [file] 的字节流计算的完整摘要，均为小写十六进制；[sizeBytes] 为写入字节数。
 * [suggestedFileName] 仅用于导入提示，导入格式由内容探测决定。
 */
data class PackDownloadResult(
    val file: File,
    val sourceUrl: String,
    val finalUrl: String,
    val sizeBytes: Long,
    val sha256: String,
    val md5: String,
    val contentType: String?,
    val suggestedFileName: String,
)

/**
 * 确认页要展示的下载来源与原始字节摘要。
 *
 * [sourceUrl] 是调用方传入（规范化后）的初始地址，[finalUrl] 是手动跟随
 * 重定向后的最终地址（无重定向时二者相同），[sha256] 是实际写入缓存文件的
 * 字节流 SHA-256。它与框架 `pack-content/v1` 内容树摘要
 * （[io.legado.pack.api.ImportPreview.contentSha256]）口径不同：前者对应
 * `sha256sum`/深链 `?sha256=`，后者覆盖解包后的 manifest 与组件文件，
 * 确认页必须分栏展示、不能互相比对。
 *
 * 单独定义而不直接复用 [PackDownloadResult]，是因为确认页要跨 Activity
 * 的 Intent 边界接收来源信息，不能携带缓存 [File]、contentType 等下载期字段。
 */
data class PackDownloadInfo(
    val sourceUrl: String,
    val finalUrl: String,
    val sha256: String,
) {
    companion object {
        fun from(result: PackDownloadResult): PackDownloadInfo = PackDownloadInfo(
            sourceUrl = result.sourceUrl,
            finalUrl = result.finalUrl,
            sha256 = result.sha256,
        )
    }
}

/**
 * 下载前「局域网开发用途」确认的展示数据。
 *
 * 深链、网络导入、粘贴导入、扫码导入四个下载入口共用：预检发现目标为
 * 明文 HTTP 或解析到私网/环回地址时，界面必须先展示 [host]/[addresses]
 * 并取得用户明确同意；只有确认后的同一次下载才能以
 * `allowLanDevelopment = true` 构造 [PackImportDownloader]。
 */
data class PackLanDevelopmentConfirmation(
    val url: String,
    val sha256: String?,
    val host: String,
    val addresses: List<String>,
    val cleartext: Boolean,
)