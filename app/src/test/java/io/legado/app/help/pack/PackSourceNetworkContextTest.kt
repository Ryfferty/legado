package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.registry.PackRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * W1-A D2 mechanism tests: source → PackRuntimeNetwork evaluation, the
 * dynamic-header evaluation guard and the admission-before-evaluation order.
 *
 * The full mock proxy matrix (HTTP/SOCKS5 wire behaviour) is the W2-A
 * deliverable; this class only proves the host-side snapshot/guard/ordering
 * rules that the frozen contract §2.2 requires.
 */
class PackSourceNetworkContextTest {

    private lateinit var root: java.io.File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pack-network-context").toFile()
    }

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    // --- snapshot parsing ---------------------------------------------------

    @Test
    fun blankProxyMeansDirectAndInvalidProxyIsUnavailable() {
        assertSame(
            PackRuntimeNetwork.Direct,
            PackSourceNetworkContext.fromResolvedProxy(null, null),
        )
        assertSame(
            PackRuntimeNetwork.Direct,
            PackSourceNetworkContext.fromResolvedProxy("   ", null),
        )
        val proxy = PackSourceNetworkContext.fromResolvedProxy("http://127.0.0.1:7890", null)
        assertTrue(proxy is PackRuntimeNetwork.Proxy)
        assertEquals(
            "http://127.0.0.1:7890",
            (proxy as PackRuntimeNetwork.Proxy).transport.endpoint.toString(),
        )
        // Secrets never enter toString.
        val withCredentials = PackSourceNetworkContext.fromResolvedProxy(
            "http://user:pass@127.0.0.1:7890",
            null,
        ) as PackRuntimeNetwork.Proxy
        assertFalse(withCredentials.toString().contains("user"))
        assertFalse(withCredentials.transport.toString().contains("pass"))
        assertEquals(
            "http://127.0.0.1:7890",
            withCredentials.transport.endpoint.toString(),
        )

        val invalid = PackSourceNetworkContext.fromResolvedProxy("not-a-proxy", null)
        assertTrue(invalid is PackRuntimeNetwork.Unavailable)
        val diagnostic = (invalid as PackRuntimeNetwork.Unavailable).diagnostic
        assertEquals(io.legado.pack.api.PackErrorCode.PROXY_INVALID_CONFIG, diagnostic.code)
        assertEquals("http.proxy", diagnostic.path)
        assertFalse(diagnostic.message.contains("not-a-proxy"))
    }

    @Test
    fun proxyAndDnsIpAreMutuallyExclusive() {
        val network = PackSourceNetworkContext.fromResolvedProxy(
            "http://127.0.0.1:7890",
            "1.2.3.4",
        )
        assertTrue(network is PackRuntimeNetwork.Unavailable)
        assertEquals(
            io.legado.pack.api.PackErrorCode.PROXY_INVALID_CONFIG,
            (network as PackRuntimeNetwork.Unavailable).diagnostic.code,
        )
        // dnsIp without a proxy is a normal Direct call (dnsIp keeps working
        // through the legacy client path, unchanged).
        assertSame(
            PackRuntimeNetwork.Direct,
            PackSourceNetworkContext.fromResolvedProxy(null, "1.2.3.4"),
        )
    }

    // --- path 3: forSource --------------------------------------------------

    @Test
    fun blankHeaderSourceSkipsEvaluationEntirely() {
        val source = HeaderProbeSource(headerRule = null)
        assertSame(PackRuntimeNetwork.Direct, PackSourceNetworkContext.forSource(source))
        assertEquals(0, source.headerMapCalls)
    }

    @Test
    fun sourceHeaderProxyBecomesHostTransport() {
        val source = HeaderProbeSource(headerRule = "@js:{}", headers = mapOf(
            "X-Probe" to "applied",
            "proxy" to "socks5://user:pass@127.0.0.1:1080",
        ))
        val network = PackSourceNetworkContext.forSource(source) as PackRuntimeNetwork.Proxy
        assertEquals(1, source.headerMapCalls)
        assertEquals("socks5://127.0.0.1:1080", network.transport.endpoint.toString())
        assertFalse(network.transport.toString().contains("user"))
        // Guard is removed after a successful evaluation.
        assertFalse(
            PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)),
        )
    }

    @Test
    fun headerEvaluationFailureBecomesContextUnavailable() {
        val source = HeaderProbeSource(headerRule = "{}", failEval = true)
        val network = PackSourceNetworkContext.forSource(source)
        assertTrue(network is PackRuntimeNetwork.Unavailable)
        assertEquals(
            io.legado.pack.api.PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
            (network as PackRuntimeNetwork.Unavailable).diagnostic.code,
        )
        assertEquals(1, source.headerMapCalls)
        assertFalse(
            PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)),
        )
    }

    @Test
    fun recursiveHeaderEvaluationIsAGuardHitAndCleansUp() {
        val source = HeaderProbeSource(headerRule = "{}", headers = mapOf(
            "proxy" to "http://127.0.0.1:7890",
        ))
        val sourceKey = PackSourceIdentity.of(source)!!
        PackSourceNetworkContext.beginHeaderEvaluation(sourceKey)
        try {
            val nested = PackSourceNetworkContext.forSource(source)
            assertTrue(nested is PackRuntimeNetwork.Unavailable)
            assertEquals(
                io.legado.pack.api.PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
                (nested as PackRuntimeNetwork.Unavailable).diagnostic.code,
            )
            // No recursive header evaluation happened.
            assertEquals(0, source.headerMapCalls)
        } finally {
            PackSourceNetworkContext.endHeaderEvaluation(sourceKey)
        }
        // After the outer evaluation ended, the same source resolves normally.
        val outer = PackSourceNetworkContext.forSource(source) as PackRuntimeNetwork.Proxy
        assertEquals("http://127.0.0.1:7890", outer.transport.endpoint.toString())
        assertEquals(1, source.headerMapCalls)
        assertFalse(PackSourceNetworkContext.isEvaluating(sourceKey))
    }

    // --- admission before header evaluation ---------------------------------

    @Test
    fun missingPackIsRejectedBeforeAnyHeaderEvaluation() {
        installManager(FakePackManager())
        val source = HeaderProbeSource(
            headerRule = "@js:{}",
            headers = mapOf("proxy" to "http://127.0.0.1:7890"),
        )
        val failure = assertThrows(IllegalStateException::class.java) {
            PackSourceBridge.engineCallBlocking("missing.pack", "source_echo", "{}", source)
        }
        assertTrue(failure.message!!.contains("[PACK_NOT_FOUND]"))
        assertEquals("admission must run before header evaluation", 0, source.headerMapCalls)
    }

    @Test
    fun nonDirectSideLoadWithoutRuntimeInvokerIsExplicitProxyUnavailable() {
        installManager(FakePackManager(listOf(PackFixtures.info())))
        val source = HeaderProbeSource(
            headerRule = "@js:{}",
            headers = mapOf("proxy" to "http://127.0.0.1:7890"),
        )
        val failure = assertThrows(IllegalStateException::class.java) {
            PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{}", source)
        }
        assertTrue(failure.message!!.contains("[PROXY_UNAVAILABLE]"))
        assertFalse("must never fall back to Direct", failure.message!!.contains("PACK_NOT_FOUND"))
        assertEquals(1, source.headerMapCalls)
    }

    @Test
    fun runtimeInvokerReceivesTheEvaluatedNetworkAndSnapshotBypassesReevaluation() {
        val manager = RuntimeAwareManager(listOf(PackFixtures.info()))
        installManager(manager)
        val source = HeaderProbeSource(
            headerRule = "@js:{}",
            headers = mapOf("proxy" to "http://127.0.0.1:7890"),
        )

        val result = PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{}", source)
        assertEquals("{\"ok\":true}", result)
        assertEquals(1, source.headerMapCalls)
        val evaluated = manager.lastRuntimeInvocation!!
        val proxy = evaluated.network as PackRuntimeNetwork.Proxy
        assertEquals("http://127.0.0.1:7890", proxy.transport.endpoint.toString())

        // AnalyzeUrl/pack:// callers pass their already-evaluated snapshot:
        // the bridge must not evaluate getHeaderMap a second time.
        val snapshot = PackSourceNetworkContext.evaluateProxyString("http://127.0.0.1:7891")
        val second = PackSourceBridge.engineCallBlocking(
            "demo.pack",
            "source_echo",
            "{}",
            source,
            network = snapshot,
        )
        assertEquals("{\"ok\":true}", second)
        assertEquals("snapshot must be reused without re-evaluation", 1, source.headerMapCalls)
        assertSame(snapshot, manager.lastRuntimeInvocation!!.network)
    }

    // --- AnalyzeUrl construction guard -------------------------------------

    @Test
    fun analyzeUrlMarksHeaderEvaluationAndClearsItAfterwards() {
        val source = GuardObservingSource()
        val analyzeUrl = AnalyzeUrl(
            "https://example.com/search?q=x",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("guard must be set during getHeaderMap", true, source.evaluatingDuringEval)
        assertFalse(PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)))
        assertEquals("X-Probe", analyzeUrl.headerMap.keys.first())
    }

    @Test
    fun analyzeUrlHeaderMapFDoesNotSetTheGuardOrEvaluateHeaders() {
        val source = GuardObservingSource()
        val analyzeUrl = AnalyzeUrl(
            "https://example.com/search?q=x",
            baseUrl = "https://example.com/book",
            source = source,
            headerMapF = mapOf("X-Probe" to "from-caller"),
        )
        assertEquals(0, source.headerMapCalls)
        assertNull(source.evaluatingDuringEval)
        assertEquals("from-caller", analyzeUrl.headerMap["X-Probe"])
        assertFalse(PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)))
    }

    @Test
    fun analyzeUrlClearsTheGuardWhenHeaderEvaluationThrows() {
        val source = GuardObservingSource(throwFromHeader = true)
        assertThrows(IllegalStateException::class.java) {
            AnalyzeUrl(
                "https://example.com/search?q=x",
                baseUrl = "https://example.com/book",
                source = source,
            )
        }
        assertFalse(PackSourceNetworkContext.isEvaluating(PackSourceIdentity.of(source)))
    }

    // --- AnalyzeUrl script engineCall override -----------------------------

    @Test
    fun analyzeUrlScriptEngineCallReachesRuntimeInvokerWithDirectSnapshot() {
        val manager = RuntimeAwareManager(listOf(PackFixtures.info()))
        installManager(manager)
        val source = HeaderProbeSource(headerRule = null)
        val analyzeUrl = AnalyzeUrl(
            "https://example.com/search?q=x",
            baseUrl = "https://example.com/book",
            source = source,
            headerMapF = emptyMap(),
        )
        val result = analyzeUrl.evalJS("java.engineCall('demo.pack','source_echo', null)")
        assertEquals("{\"ok\":true}", result)
        val call = manager.lastRuntimeInvocation!!
        assertSame(PackRuntimeNetwork.Direct, call.network)
        assertEquals(
            io.legado.pack.api.PackEntryPoint.SourceCommand("source_echo"),
            call.invocation.entry,
        )
        assertEquals("headerMapF path must not evaluate headers", 0, source.headerMapCalls)
    }

    @Test
    fun analyzeUrlScriptEngineCallReusesTheEvaluatedProxySnapshot() {
        val manager = RuntimeAwareManager(listOf(PackFixtures.info()))
        installManager(manager)
        val source = HeaderProbeSource(headerRule = null)
        val analyzeUrl = AnalyzeUrl(
            "https://example.com/search?q=x",
            baseUrl = "https://example.com/book",
            source = source,
            headerMapF = mapOf("proxy" to "http://127.0.0.1:7891"),
        )
        // headerMapF's exact lower-case proxy key is extracted at construction
        // and removed from the request headers (legacy behavior unchanged).
        assertNull(analyzeUrl.headerMap["proxy"])
        val result = analyzeUrl.evalJS("java.engineCall('demo.pack','source_echo', null)")
        assertEquals("{\"ok\":true}", result)
        val call = manager.lastRuntimeInvocation!!
        val proxy = call.network as PackRuntimeNetwork.Proxy
        assertEquals("http://127.0.0.1:7891", proxy.transport.endpoint.toString())
        assertEquals("snapshot reuse must not evaluate headers", 0, source.headerMapCalls)
    }

    // --- helpers ------------------------------------------------------------

    private fun installManager(manager: PackManager) {
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants-${System.nanoTime()}.json")),
        )
    }

    private class HeaderProbeSource(
        headerRule: String? = null,
        private val headers: Map<String, String> = mapOf("X-Probe" to "applied"),
        private val failEval: Boolean = false,
    ) : BaseSource by BookSource(
        bookSourceUrl = "https://example.com/book",
        bookSourceName = "Example",
    ) {
        override var header: String? = headerRule

        var headerMapCalls: Int = 0
            private set

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            if (failEval) throw IllegalStateException("probe failure")
            return HashMap(headers)
        }

        override fun getKey(): String = "https://example.com/book"
    }

    private class GuardObservingSource(
        private val throwFromHeader: Boolean = false,
    ) : BaseSource by BookSource(
        bookSourceUrl = "https://example.com/book",
        bookSourceName = "Example",
    ) {
        override var header: String? = "@js:{}"

        var headerMapCalls: Int = 0
            private set

        var evaluatingDuringEval: Boolean? = null
            private set

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            evaluatingDuringEval = PackSourceNetworkContext.isEvaluating(
                PackSourceIdentity.of(this),
            )
            if (throwFromHeader) throw IllegalStateException("probe header failure")
            return hashMapOf("X-Probe" to "applied")
        }

        override fun getKey(): String = "https://example.com/book"
    }

    private class RuntimeAwareManager(
        initial: List<PackInfo>,
    ) : PackManager by FakePackManager(initial), PackRuntimeInvoker {

        var lastRuntimeInvocation: PackRuntimeInvocation? = null
            private set

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            lastRuntimeInvocation = call
            return PackResult.ok(call.invocation.expectedRef.id.value, "{\"ok\":true}", 1L)
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            lastRuntimeInvocation = call
            return PackResult.ok(call.invocation.expectedRef.id.value, "{\"ok\":true}", 1L)
        }
    }
}