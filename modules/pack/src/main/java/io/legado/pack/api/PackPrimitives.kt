package io.legado.pack.api

import java.io.File
import java.io.InputStream

/**
 * Import/execution bounds. These are host limits, not suggestions; a future
 * manager/primitive implementation must reject before allocating beyond them.
 */
data class PackResourceLimits(
    val maxManifestChars: Int = 1_048_576,
    val maxPackBytes: Long = 64L * 1024 * 1024,
    val maxUncompressedBytes: Long = 256L * 1024 * 1024,
    val maxFileCount: Int = 4_096,
    val maxSingleFileBytes: Long = 64L * 1024 * 1024,
    val maxKvKeyChars: Int = 256,
    val maxKvValueBytes: Int = 1024 * 1024,
    val maxLogBytesPerPack: Long = 5L * 1024 * 1024,
    val maxLogBytesTotal: Long = 100_000_000L,
    val maxHttpResponseBytes: Long = 16L * 1024 * 1024,
) {
    init {
        require(maxManifestChars > 0)
        require(maxPackBytes > 0L)
        require(maxUncompressedBytes >= maxPackBytes) {
            "maxUncompressedBytes must be >= maxPackBytes"
        }
        require(maxFileCount > 0)
        require(maxSingleFileBytes in 1L..maxUncompressedBytes)
        require(maxKvKeyChars > 0)
        require(maxKvValueBytes > 0)
        require(maxLogBytesPerPack > 0L)
        require(maxLogBytesTotal in maxLogBytesPerPack..100_000_000L) {
            "maxLogBytesTotal must be >= per-pack budget and <= 100000000"
        }
        require(maxHttpResponseBytes > 0L)
    }

    companion object {
        const val HARD_LOG_BUDGET_BYTES: Long = 100_000_000L
    }
}

/**
 * Read-only access to the currently loaded revision plus the pack's private
 * data directory. No API exposes the pack root; implementations must reject
 * paths outside the intended directory even though [RelativePath] is already
 * normalized.
 */
interface PackStorage {
    /** Opens a file from the active code revision. Caller closes the stream. */
    fun openResource(relative: RelativePath): InputStream

    fun resourceExists(relative: RelativePath): Boolean

    /**
     * Returns a path below this pack's private `data/` directory. The
     * implementation verifies containment (including symlinks) and never
     * returns a shared host directory.
     */
    fun dataFile(relative: RelativePath): File
}

/** Per-pack, epoch-validated key/value store. Keys never cross packs. */
interface PackKeyValueStore {
    fun get(key: String): String?

    fun put(key: String, value: String)

    fun remove(key: String)

    fun keys(): Set<String>
}

/**
 * Request passed to the pack's isolated HTTP client. [url] must be an absolute
 * http/https URL; implementations must reject other schemes, strip host-level
 * Cookie/Host overrides and check the pack network policy before connecting.
 *
 * [cookieJar] optionally selects an isolated named cookie jar
 * (`cookies/<name>.json`); null keeps the default jar (`cookies.json`)
 * unchanged. Implementations must validate the name with the same rules as
 * [PackJsHttpJson.validateCookieJarName] before any jar is created, because
 * DEX callers do not pass through the JSON codec.
 */
data class PackHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: ByteArray? = null,
    val followRedirects: Boolean = true,
    val maxResponseBytes: Long? = null,
    val cookieJar: String? = null,
) {
    init {
        require(method.isNotBlank()) { "HTTP method must not be blank" }
        require(url.isNotBlank()) { "HTTP URL must not be blank" }
        require(maxResponseBytes == null || maxResponseBytes > 0L) {
            "maxResponseBytes must be positive"
        }
    }
}

/**
 * Streaming response. Closing the response must close the body stream and the
 * underlying connection; callers must not rely on GC.
 */
interface PackHttpResponse : AutoCloseable {
    val statusCode: Int
    val headers: Map<String, List<String>>
    val finalUrl: String
    val contentLength: Long?

    fun bodyStream(): InputStream

    override fun close()
}

/**
 * Network primitive bound to one pack, its epoch and its network policy.
 * Every implementation must re-check every redirect hop and register the
 * active call with [PackCallContext.cancellation].
 */
interface PackHttpClient {
    fun execute(request: PackHttpRequest, call: PackCallContext): PackHttpResponse

    /**
     * Clears the cookies of one jar: [jar] selects the named jar addressed by
     * [PackHttpRequest.cookieJar]; null clears the default jar. Both the
     * in-memory and the persisted state are emptied (the file is rewritten
     * with an empty cookie list). Requires the same declared network policy
     * as [execute]; a closed or inactive client fails closed instead of
     * silently succeeding. Jars never cross packs.
     */
    fun cookieClear(jar: String?)
}

/**
 * Minimal crypto facade. Algorithms not actually implemented must throw a
 * [PackException] with [PackErrorCode.CRYPTO_UNSUPPORTED], never return empty
 * bytes or silently substitute another algorithm.
 *
 * [cipher] performs encryption and [decipher] performs decryption; there is
 * no direction parameter and neither operation may stand in for the other.
 */
interface PackCrypto {
    fun digest(algorithm: String, data: ByteArray): ByteArray

    fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray

    fun cipher(spec: String, key: ByteArray, iv: ByteArray?, data: ByteArray): ByteArray

    /**
     * Decrypts [data] under the same spec/key/IV contract as [cipher], but
     * with `Cipher.DECRYPT_MODE`. The default body fails with
     * [PackErrorCode.CRYPTO_UNSUPPORTED] (path `crypto.decipher`, message
     * stating that the implementation does not provide decryption) so a
     * [PackCrypto] implementation that has not been updated to decrypt
     * fails explicitly instead of silently encrypting; the default never
     * delegates to [cipher].
     */
    fun decipher(spec: String, key: ByteArray, iv: ByteArray?, data: ByteArray): ByteArray =
        throw PackException(
            PackDiagnostic(
                code = PackErrorCode.CRYPTO_UNSUPPORTED,
                message = "this PackCrypto implementation does not provide decipher",
                path = "crypto.decipher",
            ),
        )
}

/** Pack-scoped logger. The host applies ring-buffer and 100 MB disk budgets. */
interface PackLogger {
    fun log(
        level: PackLogLevel,
        message: String,
        details: Map<String, String> = emptyMap(),
    )
}

/**
 * Invokes another declared component of the same pack. Only components named
 * in the manifest may be addressed; implementations must reject anything else
 * with COMPONENT_MISSING/PERMISSION_DENIED before loading code.
 */
interface PackComponentInvoker {
    fun invoke(
        componentId: String,
        command: String,
        argJson: String,
        call: PackCallContext,
    ): String
}

/**
 * Bound runtime context handed to a package entry point. It deliberately has
 * no Android Context, ClassLoader, raw pack root, global OkHttp client or
 * global cookie store.
 *
 * It also intentionally does not store a mutable "current call": the runtime
 * receives the exact [PackCallContext] in
 * [PackRuntimeProvider.load]/[PackEntry.initialize]/[PackInstance.invoke] and
 * passes that same context to primitives. This keeps first-load deadlines and
 * cancellation from being replaced by a thread-local or a fresh clock.
 */
interface PackContext {
    val ref: PackRef
    val manifest: PackManifest
    val platform: PackPlatform
    val storage: PackStorage
    val kv: PackKeyValueStore
    val http: PackHttpClient
    val crypto: PackCrypto
    val logger: PackLogger
    val components: PackComponentInvoker
    val limits: PackResourceLimits

    /**
     * Effective device-profile view, present only when the manifest declared
     * a `deviceProfile` section. Packs without the section see null and none
     * of the three runtimes mounts a device surface, so their observable
     * contract is byte-identical to the pre-deviceProfile build. Still no
     * Android Context: DEX host-semantics wrapping goes through the view's
     * fake [android.content.pm.ApplicationInfo] data carrier, which is a
     * compatibility facade for trusted in-process code, not a sandbox.
     *
     * Default null keeps every existing implementation (including test
     * fixtures) compiling and behaving exactly as before; production wiring
     * overrides it in the manager's context assembly.
     */
    val device: PackDeviceView?
        get() = null
}