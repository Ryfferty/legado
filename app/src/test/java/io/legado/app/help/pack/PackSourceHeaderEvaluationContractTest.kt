package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.PackEpochGuard
import io.legado.pack.primitives.PackHttpClientImpl
import io.legado.pack.registry.PackRegistry
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * §5.1 第 6 行（app 侧）：动态头执行次数与递归边界。
 *
 * * 无快照的每次 engineCall 恰求值一次 `getHeaderMap(false)`（不缓存、不合并）；
 * * header 求值内再 engineCall：护栏命中 → 该次调用 PROXY_CONTEXT_UNAVAILABLE，
 *   不递归求值、不回落 Direct；
 * * 递归调用若只做 crypto/KV（本例 crypto），仍成功；
 * * 递归调用若做 HTTP，由真实 `PackHttpClientImpl` 显式失败，目标零连接；
 * * 外层求值结束后护栏移除，后续 engineCall 正常拿到代理快照。
 *
 * `headerMapF` 覆盖分支 0 次头求值已由 W1-A 的
 * `PackSourceNetworkContextTest#analyzeUrlHeaderMapFDoesNotSetTheGuardOrEvaluateHeaders`
 * 覆盖（本段复跑、不重复造）。
 */
class PackSourceHeaderEvaluationContractTest {

    private lateinit var root: File

    @org.junit.Before
    fun setUp() {
        root = Files.createTempDirectory("pack-header-eval").toFile()
    }

    @org.junit.After
    fun tearDown() {
        PackHost.resetForTest()
    }

    @org.junit.Test
    fun eachEngineCallEvaluatesHeadersExactlyOnceWithoutCaching() {
        val manager = RecordingRuntimeManager(listOf(info()))
        installManager(manager)
        val source = HeaderProbeSource(
            headers = mapOf("proxy" to "http://127.0.0.1:7890"),
        )
        val first = PackSourceBridge.engineCallBlocking("demo.pack", "crypto", null, source)
        val second = PackSourceBridge.engineCallBlocking("demo.pack", "crypto", null, source)
        org.junit.Assert.assertNotNull(first)
        org.junit.Assert.assertNotNull(second)
        org.junit.Assert.assertEquals(
            "each engineCall must evaluate getHeaderMap exactly once (no cache)",
            2,
            source.headerMapCalls,
        )
        org.junit.Assert.assertEquals(2, manager.invocations.size)
        manager.invocations.forEach { invocation ->
            val proxy = invocation.network as PackRuntimeNetwork.Proxy
            org.junit.Assert.assertEquals(
                "http://127.0.0.1:7890",
                proxy.transport.endpoint.toString(),
            )
        }
    }

    @org.junit.Test
    fun recursiveHeaderEngineCallKeepsPureCryptoWorking() {
        val manager = RecordingRuntimeManager(listOf(info()))
        installManager(manager)
        val source = NestedHeaderSource(command = "crypto")
        val outer = PackSourceNetworkContext.forSource(source)
        org.junit.Assert.assertTrue(
            "the outer header must still resolve its proxy after the nested call",
            outer is PackRuntimeNetwork.Proxy,
        )
        org.junit.Assert.assertEquals(
            "outer header evaluation ran exactly once",
            1,
            source.headerMapCalls,
        )
        val nested = source.nestedResult
        org.junit.Assert.assertTrue(
            "pure crypto must succeed in a recursive header call, got: $nested",
            nested is String && nested.contains("ok"),
        )
        org.junit.Assert.assertEquals(1, manager.invocations.size)
        val nestedNetwork = manager.invocations.single().network
        org.junit.Assert.assertTrue(
            "the recursive call must be context-unavailable, not Direct",
            nestedNetwork is PackRuntimeNetwork.Unavailable,
        )
        org.junit.Assert.assertEquals(
            PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
            (nestedNetwork as PackRuntimeNetwork.Unavailable).diagnostic.code,
        )
        org.junit.Assert.assertFalse(
            PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)),
        )
    }

    @org.junit.Test
    fun recursiveHeaderEngineCallFailsHttpExplicitlyWithoutConnecting() {
        val origin = io.legado.app.help.http.AppMockOriginServer {
            io.legado.app.help.http.AppWireResponse(200, emptyMap(), "must-not-connect")
        }
        try {
            val manager = RecordingRuntimeManager(
                initial = listOf(info()),
                targetUrl = origin.baseUrl + "/nested",
                httpFactory = {
                    PackHttpClientImpl(
                        policy = io.legado.pack.api.NetworkPolicy.Allowlist(
                            listOf(io.legado.pack.api.DomainPattern.require("127.0.0.1")),
                        ),
                        openNetworkApproved = true,
                        cookieFile = File(root, "nested-cookies.json"),
                        limits = PackResourceLimits(maxHttpResponseBytes = 1024),
                        guard = PackEpochGuard { true },
                        tracker = io.legado.pack.diagnostics.PackMetricsTracker(),
                    )
                },
            )
            installManager(manager)
            val source = NestedHeaderSource(command = "http", swallowFailure = true)
            val outer = PackSourceNetworkContext.forSource(source)
            val nested = source.nestedResult
            org.junit.Assert.assertTrue(
                "nested HTTP must fail explicitly with PROXY_CONTEXT_UNAVAILABLE, got: $nested",
                nested is Throwable &&
                    nested.message!!.contains("PROXY_CONTEXT_UNAVAILABLE"),
            )
            org.junit.Assert.assertEquals(
                "the recursive HTTP primitive must not connect",
                0,
                origin.requests.size,
            )
            org.junit.Assert.assertTrue(
                "a failed header rule yields no proxy key for the outer call",
                outer is PackRuntimeNetwork.Direct,
            )
            org.junit.Assert.assertEquals(1, source.headerMapCalls)
            val nestedNetwork = manager.invocations.single().network
            org.junit.Assert.assertEquals(
                PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
                (nestedNetwork as PackRuntimeNetwork.Unavailable).diagnostic.code,
            )
            org.junit.Assert.assertFalse(
                PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)),
            )
        } finally {
            origin.close()
        }
    }

    @org.junit.Test
    fun outerHeaderProxyTakesEffectAfterNestedEvaluation() {
        val manager = RecordingRuntimeManager(listOf(info()))
        installManager(manager)
        val source = NestedHeaderSource(command = "crypto", proxy = "http://127.0.0.1:7891")
        val outer = PackSourceNetworkContext.forSource(source)
        org.junit.Assert.assertEquals(
            "http://127.0.0.1:7891",
            (outer as PackRuntimeNetwork.Proxy).transport.endpoint.toString(),
        )
        // The guard is gone: another engineCall evaluates once more and still
        // gets the proxy (no sticky Unavailable).
        val next = PackSourceBridge.engineCallBlocking("demo.pack", "crypto", null, source)
        org.junit.Assert.assertTrue(next != null)
        org.junit.Assert.assertEquals(2, source.headerMapCalls)
        val last = manager.invocations.last().network as PackRuntimeNetwork.Proxy
        org.junit.Assert.assertEquals("http://127.0.0.1:7891", last.transport.endpoint.toString())
    }

    // --- helpers ------------------------------------------------------------

    private fun info(): PackInfo {
        val base = PackFixtures.manifest(sourceCommand = "crypto")
        val manifest = base.copy(
            commands = base.commands + CommandSpec("http", "main", sourceExported = true),
        )
        return PackFixtures.info(manifest)
    }

    private fun installManager(manager: PackManager) {
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants-${System.nanoTime()}.json")),
        )
    }

    private class HeaderProbeSource(
        private val headers: Map<String, String>,
    ) : BaseSource by BookSource(
        bookSourceUrl = "https://example.com/book",
        bookSourceName = "Example",
    ) {
        override var header: String? = "@js:{}"

        var headerMapCalls: Int = 0
            private set

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            return HashMap(headers)
        }

        override fun getKey(): String = "https://example.com/book"
    }

    /**
     * Mirrors a header JS that calls `java.engineCall` recursively:
     * * [command] crypto: nested call succeeds and the header map still contains
     *   the proxy;
     * * [command] http with [swallowFailure]: BaseSource-style swallow (log and
     *   fall back to UA-only headers) so the outer evaluation returns Direct —
     *   but the nested HTTP call itself failed explicitly and sent nothing.
     */
    private class NestedHeaderSource(
        private val command: String,
        private val proxy: String = "http://127.0.0.1:7890",
        private val swallowFailure: Boolean = false,
    ) : BaseSource by BookSource(
        bookSourceUrl = "https://example.com/book",
        bookSourceName = "Example",
    ) {
        override var header: String? = "@js:{}"

        var headerMapCalls: Int = 0
            private set

        var nestedResult: Any? = null
            private set

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            try {
                nestedResult = PackSourceBridge.engineCallBlocking(
                    "demo.pack",
                    command,
                    null,
                    this,
                )
            } catch (error: Throwable) {
                nestedResult = error
                if (!swallowFailure) throw error
            }
            return if (nestedResult is Throwable) {
                hashMapOf("X-Probe" to "applied")
            } else {
                hashMapOf("X-Probe" to "applied", "proxy" to proxy)
            }
        }

        override fun getKey(): String = "https://example.com/book"
    }

    private class RecordingRuntimeManager(
        initial: List<PackInfo>,
        private val targetUrl: String? = null,
        private val httpFactory: (() -> PackHttpClientImpl)? = null,
    ) : PackManager by FakePackManager(initial), PackRuntimeInvoker {

        val invocations = CopyOnWriteArrayList<PackRuntimeInvocation>()

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult =
            invokeRuntimeBlocking(call)

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            invocations += call
            val command = (call.invocation.entry as? io.legado.pack.api.PackEntryPoint.SourceCommand)
                ?.name
                ?: return PackResult.ok("recorded", "{\"ok\":true}", 1L)
            if (command != "http") {
                return PackResult.ok("recorded", "{\"ok\":true}", 1L)
            }
            val factory = httpFactory
                ?: return PackResult.ok("recorded", "{\"http\":\"ok\"}", 1L)
            val context = callContext(call.invocation, call.network)
            return try {
                factory().use { http ->
                    val response = http.execute(PackHttpRequest("GET", targetUrl!!), context)
                    response.use { it.bodyStream().readBytes() }
                }
                PackResult.ok("recorded", "{\"http\":\"ok\"}", 1L)
            } catch (e: PackException) {
                PackResult.failure("recorded", e.diagnostic, 1L)
            }
        }

        private fun callContext(
            invocation: PackInvocation,
            network: PackRuntimeNetwork,
        ): PackCallContext {
            val constructor = PackCallContext::class.java.getDeclaredConstructor(
                String::class.java,
                PackRef::class.java,
                PackCaller::class.java,
                java.lang.Long.TYPE,
                CancellationSignal::class.java,
                PackRuntimeNetwork::class.java,
            )
            constructor.isAccessible = true
            return constructor.newInstance(
                "nested-request",
                invocation.expectedRef,
                PackCaller.Source("source-key"),
                System.nanoTime() + 60_000_000_000L,
                CancellationSignal(),
                network,
            )
        }
    }
}