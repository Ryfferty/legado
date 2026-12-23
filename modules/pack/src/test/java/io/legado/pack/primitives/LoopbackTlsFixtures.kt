package io.legado.pack.primitives

import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.diagnostics.PackMetricsTracker
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * 批九 W3-T t1 回环 TLS 夹具（pack 模块侧，仅供 `PackHttpClientRedirectDowngradeTest`）。
 *
 * 生产客户端（Direct 与两条代理 base builder）都用 OkHttp 的平台默认信任，本机
 * 自签 mock 的握手不可能通过，所以：
 *
 * * 证书在本次 JVM 内现场生成（一次性 RSA 密钥 + 自签 X.509v3），只用 `java.base`
 *   公开 API 和最小 DER 编码；私钥只在内存，不落盘、不入库、不进任何事件或断言文本。
 * * 客户端经 `PackHttpClientImpl` 的 internal 加法副构造测试缝，装配成**只信任这一张
 *   证书**的信任管理器；主机名校验仍用 OkHttp 默认实现，证书 SAN 含全部用到的名字。
 * * mock 只监听回环地址动态端口，有限线程，close 时 join；不访问外站。
 */

internal class LoopbackTlsIdentity(
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
)

internal object LoopbackTls {

    /** 该 JVM 内只生成一次；全部用例共享同一张证书（仅内存）。 */
    val identity: LoopbackTlsIdentity by lazy {
        SelfSignedLoopbackCertificate.generate(
            dnsNames = listOf("localhost", "a.test"),
            ipAddresses = listOf("127.0.0.1"),
        )
    }

    /** 只信任上面那张证书的信任管理器，同样只建一次。 */
    val trust: PinnedLoopbackTrust by lazy { PinnedLoopbackTrust(identity.certificate) }
}

/**
 * 现场生成一次性自签证书。DER 结构（RFC 5280）：
 * `Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }`，
 * 其中 tbs 依次为 `[0] EXPLICIT version`、serialNumber、签名算法、issuer、validity、
 * subject、subjectPublicKeyInfo、`[3] EXPLICIT extensions`（只放 subjectAltName）。
 */
internal object SelfSignedLoopbackCertificate {

    private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    private const val OID_COMMON_NAME = "2.5.4.3"
    private const val OID_SUBJECT_ALT_NAME = "2.5.29.17"
    private const val RSA_KEY_BITS = 2048

    fun generate(dnsNames: List<String>, ipAddresses: List<String>): LoopbackTlsIdentity {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(RSA_KEY_BITS)
        val keyPair = generator.generateKeyPair()

        val now = System.currentTimeMillis()
        val serialBytes = ByteArray(16)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7f).toByte()
        val serial = BigInteger(1, serialBytes)

        val signatureAlgorithm = Der.sequence(Der.oid(OID_SHA256_WITH_RSA))
        val name = Der.sequence(
            Der.set(Der.sequence(Der.oid(OID_COMMON_NAME), Der.utf8String("legado pack t1 loopback test"))),
        )
        val validity = Der.sequence(
            Der.utcTime(Date(now - TimeUnit.DAYS.toMillis(1))),
            Der.utcTime(Date(now + TimeUnit.DAYS.toMillis(1))),
        )
        val generalNames = ArrayList<ByteArray>()
        dnsNames.forEach { generalNames += Der.dnsName(it) }
        ipAddresses.forEach { generalNames += Der.ipAddress(InetAddress.getByName(it).address) }
        val subjectAltName = Der.octetString(Der.sequence(*generalNames.toTypedArray()))
        val extensions = Der.explicit(3, Der.sequence(Der.sequence(Der.oid(OID_SUBJECT_ALT_NAME), subjectAltName)))

        // X.509 的 SubjectPublicKeyInfo 就是 JDK 的 "X.509" 公钥编码。
        val subjectPublicKeyInfo = keyPair.public.encoded
        val tbsCertificate = Der.sequence(
            Der.explicit(0, Der.integer(BigInteger.valueOf(2L))),
            Der.integer(serial),
            signatureAlgorithm,
            name,
            validity,
            name,
            subjectPublicKeyInfo,
            extensions,
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private)
            update(tbsCertificate)
        }.sign()
        val encoded = Der.sequence(tbsCertificate, signatureAlgorithm, Der.bitString(signature))

        // 解析回来并验签：编码有误会在这里直接失败，而不是表现为握手超时。
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
        certificate.verify(keyPair.public)
        return LoopbackTlsIdentity(certificate, keyPair.private)
    }
}

/** 最小 DER（定长）编码子集，只为上面的自签证书服务。 */
private object Der {

    private val UTC by lazy {
        SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, *parts)

    fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, *parts)

    fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())

    fun bitString(bytes: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0), bytes)

    fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)

    fun utf8String(text: String): ByteArray = tlv(0x0c, text.toByteArray(Charsets.UTF_8))

    fun utcTime(date: Date): ByteArray = tlv(0x17, UTC.format(date).toByteArray(Charsets.US_ASCII))

    fun explicit(index: Int, content: ByteArray): ByteArray = tlv(0xa0 + index, content)

    /** GeneralName [2] IMPLICIT IA5String。 */
    fun dnsName(host: String): ByteArray = tlv(0x82, host.toByteArray(Charsets.US_ASCII))

    /** GeneralName [7] IMPLICIT OCTET STRING（IPv4 为 4 字节）。 */
    fun ipAddress(address: ByteArray): ByteArray = tlv(0x87, address)

    /** OBJECT IDENTIFIER：首字节 40×a+b，其余各段按 base-128 编码。 */
    fun oid(dotted: String): ByteArray {
        val numbers = dotted.split('.').map { it.toInt() }
        require(numbers.size >= 2)
        val body = ByteArrayOutputStream()
        body.write(40 * numbers[0] + numbers[1])
        for (number in numbers.drop(2)) {
            val highGroups = ArrayList<Int>()
            var remaining = number ushr 7
            while (remaining > 0) {
                highGroups += (remaining and 0x7f) or 0x80
                remaining = remaining ushr 7
            }
            for (group in highGroups.asReversed()) body.write(group)
            body.write(number and 0x7f)
        }
        return tlv(0x06, body.toByteArray())
    }

    private fun tlv(tag: Int, vararg content: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        content.forEach(body::write)
        val bytes = body.toByteArray()
        val size = bytes.size
        val out = ByteArrayOutputStream()
        out.write(tag)
        when {
            size < 0x80 -> out.write(size)
            size <= 0xff -> {
                out.write(0x81)
                out.write(size)
            }

            size <= 0xffff -> {
                out.write(0x82)
                out.write(size ushr 8)
                out.write(size)
            }

            else -> {
                out.write(0x83)
                out.write(size ushr 16)
                out.write(size ushr 8)
                out.write(size)
            }
        }
        out.write(bytes)
        return out.toByteArray()
    }
}

/** 只信任本次 JVM 生成的那一张回环证书；主机名校验仍由 OkHttp 默认实现完成。 */
internal class PinnedLoopbackTrust(private val expected: X509Certificate) : X509TrustManager {

    private val context: SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<X509TrustManager>(this@PinnedLoopbackTrust), null)
    }

    /** 只替换 TLS 信任装配，builder 的其余项原样保留。 */
    fun customize(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder.sslSocketFactory(context.socketFactory, this)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("the loopback mock never asks for client authentication")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (chain.size != 1 || !chain[0].encoded.contentEquals(expected.encoded)) {
            throw CertificateException("unexpected certificate from the loopback mock")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(expected)
}

/** 经测试缝装配回环信任的 pack HTTP 客户端；其余参数与 `proxyTestClient` 一致。 */
internal fun tlsTestClient(
    cookieFile: File,
    policy: NetworkPolicy,
    recorder: HttpEventRecorder,
): PackHttpClientImpl = PackHttpClientImpl(
    policy = policy,
    openNetworkApproved = true,
    cookieFile = cookieFile,
    limits = PackResourceLimits(maxHttpResponseBytes = 64 * 1024),
    guard = PackEpochGuard { true },
    tracker = PackMetricsTracker(),
    onDiagnostic = { requestId, diagnostic -> recorder.diagnostics += requestId to diagnostic },
    onHttpEvent = { _, event -> recorder.events += event },
    baseClientCustomizer = LoopbackTls.trust::customize,
)

/** 明文回环目标；记录到达的每一行请求，用于证明"零明文下一跳"。 */
internal class MockPlainOriginServer(
    val hostName: String,
    bind: InetAddress,
    private val handler: (WireRequest) -> WireResponse = { WireResponse(200, emptyMap(), "plaintext-reached") },
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 64, bind)
    val port: Int get() = serverSocket.localPort
    val baseUrl: String get() = "http://$hostName:$port"
    val requests: MutableList<WireRequest> = CopyOnWriteArrayList()
    private val thread = Thread({ acceptLoop() }, "mock-plain-origin").apply {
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
                socket.soTimeout = 15_000
                val request = WireHttp.readRequest(socket) ?: continue
                requests += request
                WireHttp.writeResponse(socket.getOutputStream(), handler(request))
            } catch (_: Exception) {
                // 固定测试服务器：连接异常不是测试失败。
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

/** TLS 回环目标；记录到达的每一行请求与请求体，并统计打到 TLS 端口的明文连接。 */
internal class MockTlsOriginServer(
    identity: LoopbackTlsIdentity,
    val hostName: String,
    bind: InetAddress,
    private val handler: (WireRequest) -> WireResponse,
) : AutoCloseable {

    private val keyStore = KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        setKeyEntry(
            "loopback",
            identity.privateKey,
            KEY_PASSWORD.toCharArray(),
            arrayOf(identity.certificate),
        )
    }
    private val serverSocket: SSLServerSocket = SSLContext.getInstance("TLS").apply {
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, KEY_PASSWORD.toCharArray()) }
            .keyManagers
        init(keyManagers, null, null)
    }.serverSocketFactory.createServerSocket(0, 64, bind) as SSLServerSocket

    val port: Int get() = serverSocket.localPort
    val baseUrl: String get() = "https://$hostName:$port"
    val requests: MutableList<WireRequest> = CopyOnWriteArrayList()

    /** 与 [requests] 下标对应的请求体（无体为空数组）。 */
    val bodies: MutableList<ByteArray> = CopyOnWriteArrayList()

    /** 握手阶段收到非 TLS 字节（明文连接打到了 TLS 端口）的次数。 */
    val plaintextAttempts: AtomicInteger = AtomicInteger()

    private val thread = Thread({ acceptLoop() }, "mock-tls-origin").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val socket = try {
                serverSocket.accept() as SSLSocket
            } catch (_: Exception) {
                return
            }
            try {
                socket.soTimeout = 15_000
                socket.startHandshake()
                val input = DataInputStream(socket.getInputStream())
                val request = WireHttp.readRequest(socket) ?: continue
                val contentLength = request.header("content-length")?.toIntOrNull() ?: 0
                val body = if (contentLength > 0) {
                    ByteArray(minOf(contentLength, MAX_RECORDED_BODY_BYTES)).also { input.readFully(it) }
                } else {
                    ByteArray(0)
                }
                requests += request
                bodies += body
                WireHttp.writeResponse(socket.getOutputStream(), handler(request))
            } catch (e: SSLException) {
                plaintextAttempts.incrementAndGet()
            } catch (_: Exception) {
                // 固定测试服务器：连接异常不是测试失败。
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
        thread.join(2_000)
    }

    companion object {
        private const val KEY_PASSWORD = "pack-t1-loopback-only"

        /** 仅用于回显断言，远低于包请求体上限。 */
        private const val MAX_RECORDED_BODY_BYTES = 1024 * 1024
    }
}

/**
 * 带宿主 `SocketFactory` 与合成 DNS 的传输工件（认证 SOCKS5 的形态：
 * `Proxy.NO_PROXY` + socketFactory + dnsLookup）。生产用它做 SOCKS5 用户名/口令认证；
 * 这里只借它覆盖 `newProxyBaseBuilder` 的第二条装配分支，并让任意主机名解析到回环。
 */
internal fun socksAuthStyleTransport(keyName: String, resolveTo: InetAddress): TestTransport = TestTransport(
    keyName = keyName,
    endpoint = PackProxyEndpoint("socks5", "127.0.0.1", 1080),
    proxy = Proxy.NO_PROXY,
    socketFactory = StubSocketFactory(),
    dnsLookup = { listOf(resolveTo) },
)
