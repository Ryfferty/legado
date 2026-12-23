package io.legado.pack.primitives

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpClient
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackHttpResponse
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyIOException
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackTimeoutException
import io.legado.pack.api.TlsPolicy
import io.legado.pack.diagnostics.PackHttpEvent
import io.legado.pack.diagnostics.PackMetricsTracker
import io.legado.pack.diagnostics.Redaction
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One isolated OkHttp stack per pack revision.
 *
 * * The client has its own [ConnectionPool] and [PackCookieJar]; the host's
 *   global client/cookies are never touched.
 * * Requests may select additional isolated cookie jars by name
 *   ([PackHttpRequest.cookieJar]); each named jar persists to
 *   `cookies/<name>.json` with the same [PackCookieJar] limits, up to
 *   [MaxNamedJars] jars. Requests without a name keep the default jar
 *   (`cookies.json`) byte-for-byte compatible with the legacy behavior.
 *   Cookies never cross jars, packs or the host; redirects stay in the
 *   request's jar for every hop.
 * * Redirects are followed manually, so every hop re-checks the domain policy,
 *   cancellation and deadline, and credentials/cookies are stripped when the
 *   host changes.
 * * Batch 9 (W3-T T1): a redirect received over HTTPS is never followed to a
 *   plaintext `http` target, same host or cross host, on the Direct and the
 *   proxy path alike. The hop is refused before any connection is attempted
 *   with `PERMISSION_DENIED` and `path = http.redirect`. Only a pack's own
 *   explicit initial `http` request keeps the pre-existing plaintext behavior.
 * * Response bodies are bounded while streaming, not after reading everything.
 * * Batch 9 (W3-N, F3-03): an optional preset [TlsPolicy] (manifest
 *   `network.tlsPolicy` or the single-file `@networkTls` header) selects a
 *   fixed [ConnectionSpec] list on both base builders (Direct and proxy
 *   base). Named-jar and per-request clients derive through `newBuilder()`
 *   and inherit it. Undeclared leaves the OkHttp defaults untouched;
 *   `modern` is the same `[MODERN_TLS, CLEARTEXT]` list; `compatible` is
 *   `[COMPATIBLE_TLS, MODERN_TLS, CLEARTEXT]`; `restricted` is
 *   `[RESTRICTED_TLS]` only, so plaintext HTTP is refused at the connection
 *   layer. No arbitrary cipher list, custom spec or certificate bypass is
 *   opened by these presets.
 * * Batch 8: the call-level [PackRuntimeNetwork] side-load selects a host
 *   transport per call. Proxy transports are cached per scope by their
 *   host-provided cache key (at most [MaxProxyClients] keys, on top of the
 *   lazily created Direct client); a proxy key never shares a client with
 *   Direct, another proxy credential or another pack/revision. Package code
 *   can never provide a proxy or a `Proxy-Authorization` header: the latter
 *   is rejected at this execute layer for both the JS protocol and DEX
 *   callers, and the host authenticator is per-request only.
 */
public class PackHttpClientImpl(
    private val policy: NetworkPolicy,
    private val openNetworkApproved: Boolean,
    private val cookieFile: java.io.File,
    private val limits: PackResourceLimits,
    private val guard: PackEpochGuard,
    private val tracker: PackMetricsTracker,
    private val onDiagnostic: (requestId: String?, diagnostic: PackDiagnostic) -> Unit = { _, _ -> },
    private val onHttpEvent: (requestId: String, event: PackHttpEvent) -> Unit = { _, _ -> },
) : PackHttpClient, AutoCloseable {

    private val lock = Any()
    private var client: OkHttpClient? = null
    private val closed = AtomicBoolean(false)
    private val activeCalls: MutableSet<Call> =
        Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val cookieJar = PackCookieJar(cookieFile) { diagnostic ->
        // Cookie-file diagnostics happen outside one HTTP request: requestId is null.
        onDiagnostic(null, diagnostic)
    }
    private val cookiesDirectory: java.io.File? = cookieFile.parentFile
    private val jarsLock = Any()
    private val namedJars = LinkedHashMap<String, PackCookieJar>()

    /** Proxy-keyed base clients; only accessed under [lock]. Direct is never in this table. */
    private val proxyClients = LinkedHashMap<PackProxyCacheKey, ProxyClientEntry>()
    private val httpSequenceCounter = AtomicLong(0L)

    private class ProxyClientEntry(val base: OkHttpClient) {
        /** (proxy key, jar identity) -> derived client sharing the base pool/dispatcher. */
        val derivedByJar = LinkedHashMap<PackCookieJar, OkHttpClient>()
    }

    /**
     * Additive test seam (batch 9, W3-T T1). It is applied to the Direct
     * builder and to every proxy base builder right before `build()`; the
     * public constructor leaves it as the identity function, so production
     * clients are assembled exactly as before. It runs under [lock] and must
     * stay side-effect free and non-blocking. It never takes part in request
     * handling, redirect following or any policy check.
     */
    private var baseClientCustomizer: (OkHttpClient.Builder) -> OkHttpClient.Builder = { it }

    /**
     * 批九 F3-03（W3-N）：manifest `network.tlsPolicy` 的预设档位；null＝未声明
     * ＝不设置 `connectionSpecs`、保持 OkHttp 默认行为零变化。旧 8 参主构造
     * 路径恒为 null。
     */
    private var tlsPolicy: TlsPolicy? = null

    /**
     * 测试缝（加法副构造；生产不调用）。仅同模块测试用它给回环 TLS mock 注入
     * 仅信任该 mock 证书的 [OkHttpClient.Builder] 装配；公共主构造及其描述符不变。
     */
    internal constructor(
        policy: NetworkPolicy,
        openNetworkApproved: Boolean,
        cookieFile: java.io.File,
        limits: PackResourceLimits,
        guard: PackEpochGuard,
        tracker: PackMetricsTracker,
        onDiagnostic: (requestId: String?, diagnostic: PackDiagnostic) -> Unit,
        onHttpEvent: (requestId: String, event: PackHttpEvent) -> Unit,
        baseClientCustomizer: (OkHttpClient.Builder) -> OkHttpClient.Builder,
    ) : this(
        policy = policy,
        openNetworkApproved = openNetworkApproved,
        cookieFile = cookieFile,
        limits = limits,
        guard = guard,
        tracker = tracker,
        onDiagnostic = onDiagnostic,
        onHttpEvent = onHttpEvent,
    ) {
        this.baseClientCustomizer = baseClientCustomizer
    }

    /**
     * 批九 F3-03（W3-N）加法副构造：生产由 manager 传入 manifest 的 tlsPolicy。
     * 公共 8 参主构造及其描述符保持不变，默认不设档位。
     */
    internal constructor(
        policy: NetworkPolicy,
        openNetworkApproved: Boolean,
        cookieFile: java.io.File,
        limits: PackResourceLimits,
        guard: PackEpochGuard,
        tracker: PackMetricsTracker,
        onDiagnostic: (requestId: String?, diagnostic: PackDiagnostic) -> Unit,
        onHttpEvent: (requestId: String, event: PackHttpEvent) -> Unit,
        tlsPolicy: TlsPolicy?,
    ) : this(
        policy = policy,
        openNetworkApproved = openNetworkApproved,
        cookieFile = cookieFile,
        limits = limits,
        guard = guard,
        tracker = tracker,
        onDiagnostic = onDiagnostic,
        onHttpEvent = onHttpEvent,
    ) {
        this.tlsPolicy = tlsPolicy
    }

    /** 批九 F3-03：同时带档位与测试缝的加法副构造（仅同模块测试使用）。 */
    internal constructor(
        policy: NetworkPolicy,
        openNetworkApproved: Boolean,
        cookieFile: java.io.File,
        limits: PackResourceLimits,
        guard: PackEpochGuard,
        tracker: PackMetricsTracker,
        onDiagnostic: (requestId: String?, diagnostic: PackDiagnostic) -> Unit,
        onHttpEvent: (requestId: String, event: PackHttpEvent) -> Unit,
        tlsPolicy: TlsPolicy?,
        baseClientCustomizer: (OkHttpClient.Builder) -> OkHttpClient.Builder,
    ) : this(
        policy = policy,
        openNetworkApproved = openNetworkApproved,
        cookieFile = cookieFile,
        limits = limits,
        guard = guard,
        tracker = tracker,
        onDiagnostic = onDiagnostic,
        onHttpEvent = onHttpEvent,
    ) {
        this.tlsPolicy = tlsPolicy
        this.baseClientCustomizer = baseClientCustomizer
    }

    /** Per-execute mutable state; never stored on a cached transport or client. */
    private class ProxyRequestState {
        @Volatile
        var authRejected = false
    }

    override fun execute(request: PackHttpRequest, call: PackCallContext): PackHttpResponse {
        guard.ensureActive()
        if (closed.get()) throw cancelled("HTTP client is closed")
        call.checkActive()
        val jar = resolveJar(request.cookieJar)
        var url = parseUrl(request.url)
        var method = validateMethod(request.method)
        var body = request.body
        if (body != null && body.size.toLong() > io.legado.pack.api.PackJsHttpJson.MAX_REQUEST_BODY_BYTES) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                    message = "HTTP request body exceeds ${io.legado.pack.api.PackJsHttpJson.MAX_REQUEST_BODY_BYTES} bytes",
                    path = "http",
                ),
            )
        }
        if (body != null && method !in METHODS_WITH_BODY) {
            throw invalid("HTTP method $method must not carry a request body")
        }
        var headers = validateHeaders(request.headers)
        val maxResponseBytes = minOf(
            request.maxResponseBytes ?: limits.maxHttpResponseBytes,
            limits.maxHttpResponseBytes,
        )
        var redirects = 0
        val network = call.runtimeNetwork
        val httpSequence = httpSequenceCounter.incrementAndGet()
        val requestState = ProxyRequestState()
        var hop = 0
        while (true) {
            guard.ensureActive()
            call.checkActive()
            // Resolve the call transport only after the network policy check passes:
            // the proxy is a host-chosen transport endpoint, not a permission bypass.
            val transport = (network as? PackRuntimeNetwork.Proxy)?.transport
            // Unavailable 是"有代理意图但工件不可用"，事件口径仍记 proxy，
            // 但不会产生任何连接；Direct 才是真正的无代理路径。
            val transportLabel = when {
                transport != null -> "proxy"
                network is PackRuntimeNetwork.Unavailable -> "proxy"
                else -> "direct"
            }
            val endpointText = transport?.endpoint?.toString()
            try {
                checkNetwork(url)
            } catch (e: PackException) {
                emitEvent(
                    call = call,
                    event = "http.denied",
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    outcome = e.diagnostic.code.wire,
                )
                throw e
            }
            if (network is PackRuntimeNetwork.Unavailable) {
                emitEvent(
                    call = call,
                    event = "http.denied",
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = "proxy",
                    proxyEndpoint = null,
                    targetHost = url.host,
                    method = method,
                    outcome = network.diagnostic.code.wire,
                )
                throw PackException(network.diagnostic)
            }
            emitEvent(
                call = call,
                event = "http.transport.selected",
                httpSequence = httpSequence,
                hop = hop,
                transport = transportLabel,
                proxyEndpoint = endpointText,
                targetHost = url.host,
                method = method,
                outcome = "selected",
            )
            val startedAt = System.nanoTime()
            val okRequest = try {
                buildRequest(url, method, headers, body)
            } catch (e: PackException) {
                emitFailed(
                    call = call,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    code = e.diagnostic.code,
                    startedAt = startedAt,
                )
                throw e
            }
            val cachedClient = try {
                if (transport == null) {
                    clientFor(jar)
                } else {
                    validateTransport(transport)
                    clientFor(jar, transport)
                }
            } catch (e: PackException) {
                emitFailed(
                    call = call,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    code = e.diagnostic.code,
                    startedAt = startedAt,
                )
                throw e
            }
            val requestClient = if (transport != null && transport.endpoint.scheme == "http") {
                // Request-level authenticator: captures this execute's local state only.
                cachedClient.newBuilder()
                    .proxyAuthenticator { _, response ->
                        val challenges = response.consecutiveProxyChallengeCount()
                        val hasAuthorization =
                            response.request.header(PROXY_AUTHORIZATION) != null
                        val value = transport.httpAuthorization(
                            response.code,
                            hasAuthorization,
                            challenges,
                        )
                        if (value == null) {
                            // OkHttp 5.4 calls this authenticator with a synthetic
                            // pre-CONNECT "407 Preemptive Authenticate" response.
                            // With no credential to offer that null is not a
                            // rejection: a later TLS/IO failure must stay
                            // IO_FAILED. A real challenge (or an already-sent
                            // credential) is still an auth rejection.
                            if (!response.isPreemptiveProxyChallenge() || hasAuthorization) {
                                requestState.authRejected = true
                            }
                            null
                        } else {
                            response.request.newBuilder()
                                .header(PROXY_AUTHORIZATION, value)
                                .build()
                        }
                    }
                    .build()
            } else {
                cachedClient
            }
            val okCall = requestClient.newCall(okRequest)
            activeCalls += okCall
            val cancelHandle = call.cancellation.onCancel { okCall.cancel() }
            tracker.addNetworkOut(body?.size?.toLong() ?: 0L)
            val response = try {
                okCall.execute()
            } catch (e: IOException) {
                cancelHandle.close()
                activeCalls.remove(okCall)
                throw failTransport(
                    error = e,
                    call = call,
                    requestState = requestState,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    startedAt = startedAt,
                )
            } catch (e: Exception) {
                cancelHandle.close()
                activeCalls.remove(okCall)
                throw failTransport(
                    error = e,
                    call = call,
                    requestState = requestState,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    startedAt = startedAt,
                )
            }

            // A final 407 from a proxy path is an authentication failure, never a
            // normal response. Direct-mode 407 stays a normal response (unchanged).
            if (transport != null && response.code == 407) {
                response.close()
                cancelHandle.close()
                activeCalls.remove(okCall)
                emitFailed(
                    call = call,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transportLabel,
                    proxyEndpoint = endpointText,
                    targetHost = url.host,
                    method = method,
                    code = PackErrorCode.PROXY_AUTH_FAILED,
                    startedAt = startedAt,
                )
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.PROXY_AUTH_FAILED,
                        message = "代理认证失败：407",
                        path = "http.proxy.auth",
                    ),
                )
            }

            val location = response.header("Location")
            val shouldFollow = request.followRedirects &&
                response.code in 300..399 &&
                location != null
            if (shouldFollow) {
                val next = url.resolve(location)
                if (next == null ||
                    next.fragment != null ||
                    next.username.isNotEmpty() ||
                    next.password.isNotEmpty()
                ) {
                    response.close()
                    cancelHandle.close()
                    activeCalls.remove(okCall)
                    emitFailed(
                        call, httpSequence, hop, transportLabel, endpointText,
                        url.host, method, PackErrorCode.INVALID_REQUEST, startedAt,
                    )
                    throw invalid("HTTP redirect location is not an acceptable http(s) URL")
                }
                val nextMethod = when {
                    response.code == 303 -> "GET"
                    (response.code == 301 || response.code == 302) && method == "POST" -> "GET"
                    else -> method
                }
                if (url.isHttps && !next.isHttps) {
                    // Batch 9 (W3-T T1): a redirect that was received over HTTPS
                    // must not continue in plaintext, whoever the target host
                    // is and whichever transport is in use. The hop is refused
                    // here, before anything of this request - headers, cookies
                    // or body - can reach the http target. An initial request
                    // the pack made to http itself is not a redirect and never
                    // comes through here.
                    response.close()
                    cancelHandle.close()
                    activeCalls.remove(okCall)
                    val denied = PackDiagnostic(
                        code = PackErrorCode.PERMISSION_DENIED,
                        message = "HTTPS to HTTP redirect downgrade is not allowed",
                        path = "http.redirect",
                        details = mapOf("host" to next.host),
                    )
                    // Same shape as the allowlist denial of a later hop: the
                    // event names the hop that was refused and its target host.
                    emitEvent(
                        call = call,
                        event = "http.denied",
                        httpSequence = httpSequence,
                        hop = hop + 1,
                        transport = transportLabel,
                        proxyEndpoint = endpointText,
                        targetHost = next.host,
                        method = nextMethod,
                        outcome = denied.code.wire,
                    )
                    throw PackException(denied)
                }
                redirects++
                if (redirects > MaxRedirects) {
                    response.close()
                    cancelHandle.close()
                    activeCalls.remove(okCall)
                    emitFailed(
                        call, httpSequence, hop, transportLabel, endpointText,
                        url.host, method, PackErrorCode.INVALID_REQUEST, startedAt,
                    )
                    throw invalid("HTTP redirect limit ($MaxRedirects) exceeded")
                }
                if (!next.host.equals(url.host, ignoreCase = true)) {
                    // A same-host https→http hop is refused above, so a host
                    // change is the only case left: credentials and cookies
                    // are still stripped for it.
                    headers = stripSensitiveHeaders(headers)
                }
                if (nextMethod == "GET" && method != "GET") {
                    body = null
                }
                response.close()
                cancelHandle.close()
                activeCalls.remove(okCall)
                url = next
                method = nextMethod
                hop++
                continue
            }

            val responseBody = response.body
            val contentLength = responseBody?.contentLength()?.takeIf { it >= 0L }
            if (contentLength != null && contentLength > maxResponseBytes) {
                response.close()
                cancelHandle.close()
                activeCalls.remove(okCall)
                emitFailed(
                    call, httpSequence, hop, transportLabel, endpointText,
                    url.host, method, PackErrorCode.IMPORT_LIMIT_EXCEEDED, startedAt,
                )
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                        message = "HTTP response exceeds $maxResponseBytes bytes",
                        path = "http",
                        details = mapOf("host" to url.host, "contentLength" to contentLength.toString()),
                    ),
                )
            }
            val stream = responseBody?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
            val responseHeaders = if (transport == null) {
                response.headers.toMultimap()
            } else {
                stripProxyResponseHeaders(response.headers.toMultimap())
            }
            val terminal = ResponseTerminal(
                call = call,
                httpSequence = httpSequence,
                hop = hop,
                transport = transportLabel,
                proxyEndpoint = endpointText,
                targetHost = url.host,
                method = method,
                startedAt = startedAt,
            )
            return PackHttpResponseImpl(
                statusCode = response.code,
                headers = responseHeaders,
                finalUrl = response.request.url.toString(),
                contentLength = contentLength,
                rawStream = stream,
                maxBytes = maxResponseBytes,
                call = call,
                tracker = tracker,
                terminal = terminal,
                onClose = {
                    cancelHandle.close()
                    activeCalls.remove(okCall)
                    response.close()
                    terminal.completed(response.code)
                },
            )
        }
    }

    /**
     * 只读缓存占用快照（X3）。两段锁各自独立获取、从不嵌套（沿 W1-A 锁规则）；
     * 子项 point-in-time 非全局原子。Direct 查询不触发 client()；关闭后读得 0/0。
     */
    internal fun cacheStats(): PackMetricsSnapshot.HttpCacheSnapshot {
        val proxyCount: Int
        val directCreated: Boolean
        synchronized(lock) {
            proxyCount = proxyClients.size
            directCreated = client != null
        }
        val jars = synchronized(jarsLock) { namedJars.size }
        return PackMetricsSnapshot.HttpCacheSnapshot(
            scope = "pack-epoch",
            proxyClientCount = proxyCount,
            proxyClientLimit = MaxProxyClients,
            directClientCreated = directCreated,
            namedJarCount = jars,
            reason = null,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val calls = activeCalls.toList()
        calls.forEach { it.cancel() }
        activeCalls.clear()
        synchronized(lock) {
            client?.let { okHttp ->
                releaseBaseClient(okHttp)
            }
            client = null
            val proxies = proxyClients.values.toList()
            proxyClients.clear()
            // Derived jar clients share the base pool/dispatcher; releasing each
            // base exactly once covers every derived client as well.
            proxies.forEach { entry -> releaseBaseClient(entry.base) }
        }
        // Named-jar clients only derive from the base client (shared
        // dispatcher/connection pool), so releasing the base covers them all.
        // Every jar is closed regardless; a late reader then observes the
        // fail-closed cookie semantics of PackCookieJar.
        val jarsToClose: List<PackCookieJar>
        synchronized(jarsLock) {
            jarsToClose = namedJars.values.toList()
            namedJars.clear()
        }
        jarsToClose.forEach { it.close() }
        cookieJar.close()
    }

    private fun releaseBaseClient(okHttp: OkHttpClient) {
        okHttp.connectionPool.evictAll()
        try {
            okHttp.dispatcher.executorService.shutdown()
        } catch (_: Exception) {
            // Nothing else to release; no background writer is owned.
        }
    }

    override fun cookieClear(jar: String?) {
        guard.ensureActive()
        if (closed.get()) throw cancelled("HTTP client is closed")
        if (policy is NetworkPolicy.None) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "pack did not declare network access",
                    path = "network",
                ),
            )
        }
        resolveJar(jar).clear()
    }

    private fun client(): OkHttpClient {
        synchronized(lock) {
            client?.let { return it }
            val builder = OkHttpClient.Builder()
                .cookieJar(cookieJar)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectionPool(ConnectionPool(2, 5, TimeUnit.MINUTES))
            connectionSpecsFor(tlsPolicy)?.let { builder.connectionSpecs(it) }
            val created = baseClientCustomizer(builder).build()
            client = created
            return created
        }
    }

    /**
     * Client used for one request. The default jar keeps the base client
     * exactly as before; a named jar gets a derived client that differs only
     * in its [okhttp3.CookieJar] and shares the base dispatcher and
     * [ConnectionPool], so cookies cannot cross jars while connections stay
     * pooled and [close] releases them in one place.
     */
    private fun clientFor(jar: PackCookieJar): OkHttpClient {
        if (jar === cookieJar) return client()
        synchronized(lock) {
            return client().newBuilder()
                .cookieJar(jar)
                .build()
        }
    }

    /**
     * Proxy-path client lookup. All lookup/build/publish happen under [lock]
     * (linearized), never nested with [jarsLock]: the caller resolved the jar
     * before entering. The 32-key budget is checked before building, so a
     * rejecting call creates no client, evicts nothing and sends no request.
     */
    private fun clientFor(jar: PackCookieJar, transport: PackProxyTransport): OkHttpClient {
        synchronized(lock) {
            if (closed.get()) throw cancelled("HTTP client is closed")
            val entry = proxyClients[transport.cacheKey] ?: createProxyEntry(transport)
            if (jar === cookieJar) return entry.base
            entry.derivedByJar[jar]?.let { return it }
            val derived = entry.base.newBuilder()
                .cookieJar(jar)
                .build()
            entry.derivedByJar[jar] = derived
            return derived
        }
    }

    private fun createProxyEntry(transport: PackProxyTransport): ProxyClientEntry {
        if (proxyClients.size >= MaxProxyClients) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_CLIENT_LIMIT,
                    message = "proxy client limit ($MaxProxyClients) exceeded",
                    path = "http.proxy.cache",
                ),
            )
        }
        val base = baseClientCustomizer(newProxyBaseBuilder(transport)).build()
        val entry = ProxyClientEntry(base)
        proxyClients[transport.cacheKey] = entry
        return entry
    }

    /**
     * Mirrors the Direct builder plus the transport difference. Deliberately a
     * pure pack-owned builder: no host interceptors, no Cronet, no system
     * ProxySelector. The cookie jar is the default one so a default-jar request
     * keeps cookie semantics identical to Direct; named jars derive from this
     * base (shared pool/dispatcher).
     *
     * No proxyAuthenticator here: the cached base/derived client must never
     * capture one request's local state. The per-request authenticator is
     * added by [execute] through `newBuilder()`.
     */
    private fun newProxyBaseBuilder(transport: PackProxyTransport): OkHttpClient.Builder {
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(2, 5, TimeUnit.MINUTES))
        connectionSpecsFor(tlsPolicy)?.let { builder.connectionSpecs(it) }
        val socketFactory = transport.socketFactory
        when {
            socketFactory != null -> {
                val dns = transport.dnsLookup
                    ?: throw PackException(
                        PackDiagnostic(
                            code = PackErrorCode.PROXY_UNAVAILABLE,
                            message = "proxy transport artifact is incomplete",
                            path = "http.proxy",
                        ),
                    )
                builder
                    .proxy(Proxy.NO_PROXY)
                    .socketFactory(socketFactory)
                    .dns(Dns { host -> dns.invoke(host) })
            }

            else -> builder.proxy(transport.proxy)
        }
        return builder
    }

    /**
     * The host factory should never produce an incomplete authenticated-SOCKS5
     * artifact. If a future host does, fail explicitly (PROXY_UNAVAILABLE)
     * instead of silently connecting without the SOCKS tunnel.
     */
    private fun validateTransport(transport: PackProxyTransport) {
        if (transport.endpoint.scheme == "socks5" && transport.proxy === Proxy.NO_PROXY) {
            if (transport.socketFactory == null || transport.dnsLookup == null) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.PROXY_UNAVAILABLE,
                        message = "proxy transport artifact is incomplete",
                        path = "http.proxy",
                    ),
                )
            }
        }
    }

    /**
     * Resolves the jar for one request/clear. null keeps the default jar.
     * Named jars are validated (the DEX path bypasses the JSON codec), created
     * lazily under [jarsLock], capped at [MaxNamedJars] and their file is
     * verified to stay inside the pack's `cookies/` directory even though the
     * validated charset already cannot express traversal.
     */
    private fun resolveJar(name: String?): PackCookieJar {
        if (name == null) return cookieJar
        io.legado.pack.api.PackJsHttpJson.validateCookieJarName(name, "http.cookieJar")
        synchronized(jarsLock) {
            namedJars[name]?.let { return it }
            if (closed.get()) throw cancelled("HTTP client is closed")
            if (namedJars.size >= MaxNamedJars) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                        message = "cookie jar limit ($MaxNamedJars) exceeded",
                        path = "http.cookieJar",
                    ),
                )
            }
            val directory = cookiesDirectory
                ?: throw invalid("cookie directory is unavailable for named cookie jars")
            val file = java.io.File(directory, "$name.json")
            val canonicalDirectory = directory.canonicalFile
            val canonicalFile = file.canonicalFile
            if (canonicalFile != canonicalDirectory &&
                !canonicalFile.path.startsWith(canonicalDirectory.path + java.io.File.separator)
            ) {
                throw invalid("cookie jar name escapes the cookies directory")
            }
            val created = PackCookieJar(file) { diagnostic -> onDiagnostic(null, diagnostic) }
            namedJars[name] = created
            return created
        }
    }

    private fun parseUrl(raw: String): HttpUrl {
        if (raw.length > MaxUrlChars) {
            throw invalid("HTTP URL is too long")
        }
        val url = raw.toHttpUrlOrNull()
            ?: throw invalid("HTTP URL must be absolute http(s)")
        if (url.scheme != "http" && url.scheme != "https") {
            throw invalid("HTTP URL scheme must be http or https")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw invalid("HTTP URL userinfo is not allowed")
        }
        if (url.fragment != null) {
            throw invalid("HTTP URL fragment is not allowed")
        }
        return url
    }

    private fun checkNetwork(url: HttpUrl) {
        when (val current = policy) {
            NetworkPolicy.None -> throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "pack did not declare network access",
                    path = "network",
                    details = mapOf("host" to url.host),
                ),
            )

            is NetworkPolicy.Allowlist -> {
                if (!current.permits(url.host)) {
                    throw PackException(
                        PackDiagnostic(
                            code = PackErrorCode.PERMISSION_DENIED,
                            message = "host '${url.host}' is not in the pack network allowlist",
                            path = "network",
                            details = mapOf("host" to url.host),
                        ),
                    )
                }
            }

            is NetworkPolicy.Open -> {
                if (!openNetworkApproved) {
                    throw PackException(
                        PackDiagnostic(
                            code = PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT,
                            message = "open network access was not approved for this pack",
                            path = "network",
                        ),
                    )
                }
            }
        }
    }

    private fun buildRequest(
        url: HttpUrl,
        method: String,
        headers: Map<String, List<String>>,
        body: ByteArray?,
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, values) ->
            values.forEach { value -> builder.addHeader(name, value) }
        }
        val requestBody = when {
            body != null -> body.toRequestBody("application/octet-stream".toMediaType())
            method in METHODS_WITH_BODY -> ByteArray(0).toRequestBody("application/octet-stream".toMediaType())
            else -> null
        }
        return try {
            builder.method(method, requestBody).build()
        } catch (e: IllegalArgumentException) {
            throw invalid("invalid HTTP request: ${Redaction.redactText(e.message ?: "bad request")}")
        }
    }

    private fun validateMethod(raw: String): String {
        val method = raw.uppercase(Locale.ROOT)
        if (raw != method || method.length > 16 || !METHOD.matches(method)) {
            throw invalid("HTTP method must be an uppercase HTTP token")
        }
        if (method !in SUPPORTED_METHODS) {
            throw invalid("HTTP method $method is not supported")
        }
        return method
    }

    private fun validateHeaders(headers: Map<String, List<String>>): Map<String, List<String>> {
        if (headers.size > MaxHeaders) throw invalid("too many HTTP headers")
        val result = LinkedHashMap<String, List<String>>()
        headers.forEach { (name, values) ->
            if (name.length > MaxHeaderNameChars || !HEADER_NAME.matches(name)) {
                throw invalid("invalid HTTP header name")
            }
            val lower = name.lowercase(Locale.ROOT)
            // Batch 8: the host authenticator is the only producer of this
            // header. Reject package-provided values at the execute layer for
            // BOTH the JS protocol and direct DEX callers (the DEX path never
            // passes through the JSON codec). FORBIDDEN_REQUEST_HEADERS itself
            // stays byte-for-byte unchanged.
            if (lower in FORBIDDEN_REQUEST_HEADERS || lower == PROXY_AUTHORIZATION) {
                throw invalid("HTTP header '$name' is controlled by the host")
            }
            if (values.size > MaxHeaderValues) throw invalid("too many values for HTTP header '$name'")
            result[name] = values.map { value ->
                if (value.length > MaxHeaderValueChars ||
                    value.contains('\r') ||
                    value.contains('\n') ||
                    value.contains('\u0000')
                ) {
                    throw invalid("invalid value for HTTP header '$name'")
                }
                value
            }
        }
        return result
    }

    private fun stripSensitiveHeaders(headers: Map<String, List<String>>): Map<String, List<String>> =
        headers.filterKeys { it.lowercase(Locale.ROOT) !in CROSS_HOST_STRIPPED_HEADERS }

    /**
     * Hop-by-hop proxy credentials never belong to the origin response. Only
     * proxy-mode responses are filtered; Direct header behavior is unchanged.
     */
    private fun stripProxyResponseHeaders(
        headers: Map<String, List<String>>,
    ): Map<String, List<String>> =
        headers.filterKeys { !it.equals(PROXY_AUTHORIZATION, ignoreCase = true) }

    private fun mapTransportFailure(
        error: Exception,
        call: PackCallContext,
        state: ProxyRequestState,
    ): Exception {
        if (call.cancellation.isCancelled) {
            return cancelled(call.cancellation.reason ?: "cancelled")
        }
        if (call.isExpired()) {
            return PackTimeoutException(call.requestId)
        }
        when (findProxyIOException(error)) {
            is PackProxyIOException.Authentication -> return PackException(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_AUTH_FAILED,
                    message = "代理认证失败",
                    path = "http.proxy.auth",
                ),
                error,
            )

            is PackProxyIOException.Connect -> return PackException(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_CONNECT_FAILED,
                    message = "代理连接或协商失败",
                    path = "http.proxy.connect",
                ),
                error,
            )

            else -> Unit
        }
        if (state.authRejected) {
            // This execute's authenticator supplied credentials and the proxy
            // rejected them again (or there was nothing left to retry).
            return PackException(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_AUTH_FAILED,
                    message = "代理认证已被拒绝且不再重试",
                    path = "http.proxy.auth",
                ),
                error,
            )
        }
        val safe = Redaction.redactText(error.message ?: error.javaClass.simpleName).take(512)
        return PackException(
            PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = "HTTP request failed: $safe",
                path = "http",
            ),
            error,
        )
    }

    /**
     * Type-only lookup through causes and suppressed exceptions; message text is
     * never consulted. OkHttp may wrap a socket-factory failure in its own
     * route exception, so the marker is matched anywhere in the chain.
     */
    private fun findProxyIOException(error: Throwable): PackProxyIOException? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            if (current is PackProxyIOException) return current
            val suppressed = current.suppressed
            for (item in suppressed) {
                if (item is PackProxyIOException) return item
            }
            current = current.cause
            depth++
        }
        return null
    }

    private fun failTransport(
        error: Exception,
        call: PackCallContext,
        requestState: ProxyRequestState,
        httpSequence: Long,
        hop: Int,
        transport: String,
        proxyEndpoint: String?,
        targetHost: String,
        method: String,
        startedAt: Long,
    ): Exception {
        val mapped = mapTransportFailure(error, call, requestState)
        val code = when (mapped) {
            is PackException -> mapped.diagnostic.code
            is PackCancelledException -> PackErrorCode.CANCELLED
            is PackTimeoutException -> PackErrorCode.TIMEOUT
            else -> PackErrorCode.IO_FAILED
        }
        emitFailed(
            call = call,
            httpSequence = httpSequence,
            hop = hop,
            transport = transport,
            proxyEndpoint = proxyEndpoint,
            targetHost = targetHost,
            method = method,
            code = code,
            startedAt = startedAt,
        )
        return mapped
    }

    private fun emitFailed(
        call: PackCallContext,
        httpSequence: Long,
        hop: Int,
        transport: String,
        proxyEndpoint: String?,
        targetHost: String,
        method: String,
        code: PackErrorCode,
        startedAt: Long,
    ) {
        emitEvent(
            call = call,
            event = "http.failed",
            httpSequence = httpSequence,
            hop = hop,
            transport = transport,
            proxyEndpoint = proxyEndpoint,
            targetHost = targetHost,
            method = method,
            outcome = code.wire,
            elapsedMs = elapsedMillis(startedAt),
        )
    }

    private fun emitEvent(
        call: PackCallContext,
        event: String,
        httpSequence: Long,
        hop: Int,
        transport: String,
        proxyEndpoint: String?,
        targetHost: String,
        method: String,
        outcome: String,
        status: Int? = null,
        elapsedMs: Long? = null,
    ) {
        try {
            onHttpEvent(
                call.requestId,
                PackHttpEvent(
                    event = event,
                    requestId = call.requestId,
                    httpSequence = httpSequence,
                    hop = hop,
                    transport = transport,
                    proxyEndpoint = proxyEndpoint,
                    targetHost = targetHost,
                    method = method,
                    outcome = outcome,
                    status = status,
                    elapsedMs = elapsedMs,
                ),
            )
        } catch (_: Exception) {
            // Diagnostics callbacks must not break the HTTP path; the store is
            // in-memory and does not throw in production.
        }
    }

    private fun elapsedMillis(startedAt: Long): Long =
        ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)

    private fun cancelled(reason: String): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.CANCELLED,
                message = "pack HTTP call cancelled: $reason",
                path = "http",
            ),
        )

    private fun invalid(message: String): PackException =
        PackException(PackDiagnostic(PackErrorCode.INVALID_REQUEST, message, path = "http"))

    /**
     * Emits exactly one terminal event per response. [completed] fires on the
     * response close/read-complete path, [failed] on the bounded-stream failure
     * path (which also closes the response); the compare-and-set keeps the
     * terminal event single even when close runs after a failure.
     */
    private inner class ResponseTerminal(
        private val call: PackCallContext,
        private val httpSequence: Long,
        private val hop: Int,
        private val transport: String,
        private val proxyEndpoint: String?,
        private val targetHost: String,
        private val method: String,
        private val startedAt: Long,
    ) {
        private val emitted = AtomicBoolean(false)

        fun completed(status: Int) {
            if (!emitted.compareAndSet(false, true)) return
            emitEvent(
                call = call,
                event = "http.completed",
                httpSequence = httpSequence,
                hop = hop,
                transport = transport,
                proxyEndpoint = proxyEndpoint,
                targetHost = targetHost,
                method = method,
                outcome = "ok",
                status = status,
                elapsedMs = elapsedMillis(startedAt),
            )
        }

        fun failed(code: PackErrorCode) {
            if (!emitted.compareAndSet(false, true)) return
            emitEvent(
                call = call,
                event = "http.failed",
                httpSequence = httpSequence,
                hop = hop,
                transport = transport,
                proxyEndpoint = proxyEndpoint,
                targetHost = targetHost,
                method = method,
                outcome = code.wire,
                elapsedMs = elapsedMillis(startedAt),
            )
        }
    }

    private class PackHttpResponseImpl(
        override val statusCode: Int,
        override val headers: Map<String, List<String>>,
        override val finalUrl: String,
        override val contentLength: Long?,
        private val rawStream: InputStream,
        maxBytes: Long,
        private val call: PackCallContext,
        private val tracker: PackMetricsTracker,
        private val terminal: ResponseTerminal?,
        private val onClose: () -> Unit,
    ) : PackHttpResponse {

        private val closed = AtomicBoolean(false)
        private val body = BoundedBodyStream(rawStream, maxBytes, call, tracker, ::close, terminal)

        override fun bodyStream(): InputStream {
            if (closed.get()) throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "HTTP response is already closed",
                    path = "http",
                ),
            )
            return body
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                rawStream.close()
            } catch (_: IOException) {
                // Closing is best effort; the call and connection are released below.
            }
            onClose()
        }
    }

    private class BoundedBodyStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
        private val call: PackCallContext,
        private val tracker: PackMetricsTracker,
        private val closeResponse: () -> Unit,
        private val terminal: ResponseTerminal?,
    ) : InputStream() {

        private var total = 0L
        private var closed = false

        override fun read(): Int {
            val buffer = ByteArray(1)
            val read = read(buffer, 0, 1)
            return if (read < 0) -1 else buffer[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("stream is closed")
            try {
                call.checkActive()
            } catch (e: Exception) {
                terminal?.failed(codeOf(e))
                throw e
            }
            val read = try {
                delegate.read(buffer, offset, length)
            } catch (e: IOException) {
                if (call.cancellation.isCancelled) {
                    terminal?.failed(PackErrorCode.CANCELLED)
                    throw PackCancelledException(
                        call.cancellation.reason ?: "cancelled",
                    )
                }
                if (call.isExpired()) {
                    terminal?.failed(PackErrorCode.TIMEOUT)
                    throw PackTimeoutException(call.requestId)
                }
                terminal?.failed(PackErrorCode.IO_FAILED)
                throw e
            }
            if (read > 0) {
                total += read
                if (total > maxBytes) {
                    terminal?.failed(PackErrorCode.IMPORT_LIMIT_EXCEEDED)
                    closeResponse()
                    throw PackException(
                        PackDiagnostic(
                            code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                            message = "HTTP response exceeds $maxBytes bytes",
                            path = "http",
                        ),
                    )
                }
                tracker.addNetworkIn(read.toLong())
            }
            return read
        }

        override fun close() {
            if (closed) return
            closed = true
            closeResponse()
        }

        private fun codeOf(error: Throwable): PackErrorCode = when (error) {
            is PackCancelledException -> PackErrorCode.CANCELLED
            is PackTimeoutException -> PackErrorCode.TIMEOUT
            is PackException -> error.diagnostic.code
            else -> PackErrorCode.IO_FAILED
        }
    }

    companion object {
        private const val MaxRedirects = 10

        /**
         * Maximum number of proxy-keyed clients per pack scope, on top of the
         * lazily created Direct client. Exceeding it is an explicit red-card
         * failure (PROXY_CLIENT_LIMIT); live entries are never evicted. This is
         * the D3 value and the single source for X3 `caches.http.proxyClientLimit`.
         */
        const val MaxProxyClients = 32

        /**
         * Maximum number of named cookie jars per pack client, on top of the
         * default jar. Exceeding it is an explicit red-card failure, mirroring
         * the per-jar cookie/file limits; it keeps a pack from creating an
         * unbounded number of persisted jar files.
         */
        const val MaxNamedJars = 8

        /**
         * 批九 F3-03 三档预设：只用 OkHttp 既有 [ConnectionSpec] 常量，不开放任意
         * cipher、自定义 spec 或证书校验绕过。null＝未声明＝不设置（保持 OkHttp 默认
         * `[MODERN_TLS, CLEARTEXT]` 不变）。
         */
        private fun connectionSpecsFor(tlsPolicy: TlsPolicy?): List<ConnectionSpec>? = when (tlsPolicy) {
            null -> null
            TlsPolicy.MODERN -> listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
            TlsPolicy.COMPATIBLE -> listOf(
                ConnectionSpec.COMPATIBLE_TLS,
                ConnectionSpec.MODERN_TLS,
                ConnectionSpec.CLEARTEXT,
            )

            TlsPolicy.RESTRICTED -> listOf(ConnectionSpec.RESTRICTED_TLS)
        }

        private const val PROXY_AUTHORIZATION = "proxy-authorization"
        private const val MaxUrlChars = 8_192
        private const val MaxHeaders = 128
        private const val MaxHeaderValues = 32
        private const val MaxHeaderNameChars = 128
        private const val MaxHeaderValueChars = 8_192
        private val METHOD = Regex("[A-Z]+")
        private val SUPPORTED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        private val METHODS_WITH_BODY = setOf("POST", "PUT", "PATCH")
        private val FORBIDDEN_REQUEST_HEADERS = setOf("host", "content-length", "transfer-encoding")
        private val CROSS_HOST_STRIPPED_HEADERS = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
        )
        private val HEADER_NAME = Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")

        private fun Response.consecutiveProxyChallengeCount(): Int {
            var count = 0
            var current: Response? = this
            while (current?.code == 407) {
                count++
                current = current.priorResponse
            }
            return count
        }

        /**
         * OkHttp 5.4 synthesizes this response before sending CONNECT and calls
         * the proxy authenticator with it: `code=407`,
         * `message="Preemptive Authenticate"`,
         * `Proxy-Authenticate: OkHttp-Preemptive` and negative request/response
         * timestamps. The signature is matched exactly so a real proxy response
         * (which always carries positive timestamps) can never be mistaken for
         * the synthetic preflight.
         */
        private fun Response.isPreemptiveProxyChallenge(): Boolean =
            code == 407 &&
                message == "Preemptive Authenticate" &&
                header("Proxy-Authenticate") == "OkHttp-Preemptive" &&
                sentRequestAtMillis < 0L &&
                receivedResponseAtMillis < 0L

    }
}