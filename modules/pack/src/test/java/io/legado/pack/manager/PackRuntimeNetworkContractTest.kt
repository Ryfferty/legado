package io.legado.pack.manager

import io.legado.pack.TestPacks
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.HttpEventRecorder
import io.legado.pack.primitives.MockHttpProxy
import io.legado.pack.primitives.MockOriginServer
import io.legado.pack.primitives.WireResponse
import io.legado.pack.primitives.httpProxyTransport
import io.legado.pack.registry.PackRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * §5.1 第 6 行（pack manager 侧）：注入／准入／跨源不串代理。
 *
 * 真实 DefaultPackManager + 真实 worker/HTTP 客户端 + 假 JS provider：provider
 * 的实例在收到调用后经 `context.http.execute(request, call)` 走真实 HTTP 栈，
 * 因此网络旁载经过 admit→InvocationPlan→runPlan→PackCallContext→HTTP 全链。
 *
 * 覆盖：源 A 代理 → 源 B 代理 → 旧入口 Direct（组件实例复用不串代理）；嵌套
 * 组件沿同一 call；旧 ref 拒绝先于任何组件加载/网络；MCP／Web／SelfTest 旧
 * 入口不继承最近一次 Source 代理。
 */
class PackRuntimeNetworkContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var manager: DefaultPackManager
    private lateinit var registry: PackRegistry
    private lateinit var provider: FakeRuntimeProvider
    private lateinit var origin: MockOriginServer
    private lateinit var proxyA: MockHttpProxy
    private lateinit var proxyB: MockHttpProxy

    private val calls = CopyOnWriteArrayList<InstanceCall>()
    private val packId = PackId.require("proxy-manager")
    private lateinit var installed: PackFixtures.InstalledPack

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        origin = MockOriginServer { WireResponse(200, emptyMap(), "manager-body") }
        proxyA = MockHttpProxy()
        proxyB = MockHttpProxy()
        calls.clear()
        provider = FakeRuntimeProvider(
            loader = { ref, component, context, _ ->
                FakeInstance(ref, component.id, invoker = { command, arg, call ->
                    calls += InstanceCall(component.id, command, call)
                    when (command) {
                        "http", "inner_http", "hello" -> performHttp(context, call)
                        "nested" -> context.components.invoke("inner", "inner_http", arg, call)
                        "crypto" -> "{\"crypto\":\"ok\"}"
                        else -> "{}"
                    }
                })
            },
        )
        registry = PackRegistry()
        manager = DefaultPackManager(
            FakeEnvironment(root, mapOf(ComponentKind.JS to provider)),
            registry,
        )
        installed = runBlockingInstall()
    }

    @After
    fun tearDown() {
        runCatching { proxyA.close() }
        runCatching { proxyB.close() }
        runCatching { origin.close() }
        runCatching { manager.close() }
        runCatching { registry.close() }
    }

    @Test
    fun perCallNetworkFollowsSourceAcrossReusedComponentAndFallsBackToDirectOnLegacyEntry() {
        val networkA = PackRuntimeNetwork.Proxy(
            httpProxyTransport(proxyA, keyName = "manager-a"),
        )
        val sourceA = sourceCall("source-a")
        val first = manager.invokeRuntimeBlocking(PackRuntimeInvocation(sourceA, networkA))
        assertEquals("OK", first.code)
        assertEquals(1, proxyA.requests.size)
        assertSame("the call snapshot must be the exact frozen network", networkA, calls.last().call.runtimeNetwork)

        val networkB = PackRuntimeNetwork.Proxy(
            httpProxyTransport(proxyB, keyName = "manager-b"),
        )
        val sourceB = sourceCall("source-b")
        val second = manager.invokeRuntimeBlocking(PackRuntimeInvocation(sourceB, networkB))
        assertEquals("OK", second.code)
        assertEquals("source B uses its own proxy", 1, proxyB.requests.size)
        assertEquals("source A's proxy is not reused for source B", 1, proxyA.requests.size)
        assertSame(networkB, calls.last().call.runtimeNetwork)

        // The old entry (used by legacy callers) admits with Direct; the cached
        // component instance from the two proxy calls must not leak a transport.
        val legacy = manager.invokeBlocking(sourceCall("source-a"))
        assertEquals("OK", legacy.code)
        assertEquals(3, origin.requests.size)
        assertEquals("legacy Direct must not touch either proxy", 1, proxyA.requests.size)
        assertEquals(1, proxyB.requests.size)
        assertSame(PackRuntimeNetwork.Direct, calls.last().call.runtimeNetwork)

        assertEquals("the component instance is reused across calls", 1, provider.loadCount.get())
        assertEquals(3, calls.size)
    }

    @Test
    fun nestedComponentInheritsTheSameCallAndProxyTransport() {
        val network = PackRuntimeNetwork.Proxy(
            httpProxyTransport(proxyA, keyName = "manager-nested"),
        )
        val invocation = PackInvocation(
            expectedRef = installed.info.ref,
            entry = io.legado.pack.api.PackEntryPoint.SourceCommand("nested"),
            argJson = "{}",
            caller = PackCaller.Source("source-nested"),
        )
        val result = manager.invokeRuntimeBlocking(PackRuntimeInvocation(invocation, network))
        assertEquals("OK", result.code)
        assertEquals(1, proxyA.requests.size)
        assertEquals("outer + inner components loaded", 2, provider.loadCount.get())
        assertEquals(2, calls.size)
        val outer = calls.first { it.command == "nested" }
        val inner = calls.first { it.command == "inner_http" }
        assertSame("nested component must receive the outer call", outer.call, inner.call)
        assertSame(network, inner.call.runtimeNetwork)
        assertEquals("main", outer.componentId)
        assertEquals("inner", inner.componentId)
    }

    @Test
    fun stalePackRefIsRejectedBeforeAnyComponentOrNetworkWork() {
        val current = installed.info.ref
        val fileBefore = origin.requests.size
        val staleRevision = PackRef(
            id = packId,
            revision = RevisionId.require("b".repeat(64)),
            epoch = current.epoch,
        )
        val staleEpoch = PackRef(
            id = packId,
            revision = current.revision,
            epoch = current.epoch + 1,
        )
        for (stale in listOf(staleRevision, staleEpoch)) {
            val invocation = PackInvocation(
                expectedRef = stale,
                entry = io.legado.pack.api.PackEntryPoint.SourceCommand("http"),
                argJson = "{}",
                caller = PackCaller.Source("source-stale"),
            )
            val result = manager.invokeRuntimeBlocking(
                PackRuntimeInvocation(
                    invocation,
                    PackRuntimeNetwork.Proxy(httpProxyTransport(proxyA, keyName = "stale")),
                ),
            )
            assertTrue(result.isError)
            assertEquals(PackErrorCode.INVALID_REQUEST, result.error!!.code)
            assertTrue(result.message!!.contains("stale pack reference"))
        }
        assertEquals("no component may load for a stale ref", 0, provider.loadCount.get())
        assertEquals(0, proxyA.requests.size)
        assertEquals(fileBefore, origin.requests.size)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun mcpWebAndSelfTestLegacyEntriesNeverInheritTheLastSourceProxy() {
        // Establish a real "most recent source proxy" on the live scope.
        val network = PackRuntimeNetwork.Proxy(
            httpProxyTransport(proxyA, keyName = "manager-last-source"),
        )
        val sourceResult = manager.invokeRuntimeBlocking(
            PackRuntimeInvocation(sourceCall("source-last"), network),
        )
        assertEquals("OK", sourceResult.code)
        assertEquals(1, proxyA.requests.size)
        assertEquals(1, origin.requests.size)

        val mcp = manager.invokeBlocking(
            PackInvocation(
                expectedRef = installed.info.ref,
                entry = io.legado.pack.api.PackEntryPoint.McpTool("probe_tool"),
                argJson = "{}",
                caller = PackCaller.Mcp("batch8"),
            ),
        )
        assertEquals("OK", mcp.code)
        assertEquals("MCP must be Direct", 1, proxyA.requests.size)
        assertEquals(2, origin.requests.size)
        assertSame(PackRuntimeNetwork.Direct, calls.last().call.runtimeNetwork)

        val web = manager.invokeBlocking(
            PackInvocation(
                expectedRef = installed.info.ref,
                entry = io.legado.pack.api.PackEntryPoint.WebRoute("probe_route"),
                argJson = "{}",
                caller = PackCaller.Web("127.0.0.1"),
            ),
        )
        assertEquals("OK", web.code)
        assertEquals("Web must be Direct", 1, proxyA.requests.size)
        assertEquals(3, origin.requests.size)
        assertSame(PackRuntimeNetwork.Direct, calls.last().call.runtimeNetwork)

        val report = kotlinx.coroutines.runBlocking { manager.selfTest(packId) }
        assertTrue("self-test command must run", report.passed)
        assertEquals("SelfTest must be Direct", 1, proxyA.requests.size)
        assertEquals(4, origin.requests.size)
        assertSame(PackRuntimeNetwork.Direct, calls.last().call.runtimeNetwork)
    }

    // --- helpers ------------------------------------------------------------

    private fun runBlockingInstall(): PackFixtures.InstalledPack {
        val content = PackFixtures.zip(
            manifestJson = TestPacks.manifestJson(
                id = packId.value,
                components = """[{"id":"main","type":"js","entry":"main.js"},""" +
                    """{"id":"inner","type":"js","entry":"inner.js"}]""",
                commands = """[{"name":"http","component":"main","source":true},""" +
                    """{"name":"nested","component":"main","source":true},""" +
                    """{"name":"inner_http","component":"inner","source":true},""" +
                    """{"name":"hello","component":"main"}]""",
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS","API_ROUTES","SELF_TEST","HTTP"]""",
                network = """{"mode":"patterns","patterns":["127.0.0.1"]}""",
                mcpTools = """[{"name":"probe_tool","command":"http","write":false}]""",
                apiRoutes = """[{"name":"probe_route","method":"GET","command":"http","write":false}]""",
                selfTests = """[{"name":"smoke","command":"hello","timeoutMs":5000}]""",
            ),
            files = mapOf("main.js" to "", "inner.js" to ""),
        )
        var result: PackFixtures.InstalledPack? = null
        kotlinx.coroutines.runBlocking {
            result = PackFixtures.install(
                manager,
                content,
                grant = { preview ->
                    PackFixtures.defaultGrant(
                        preview,
                        toolPermissions = mapOf("probe_tool" to true),
                        routePermissions = mapOf("probe_route" to true),
                    )
                },
            )
        }
        return result!!
    }

    private fun sourceCall(sourceKey: String): PackInvocation = PackInvocation(
        expectedRef = installed.info.ref,
        entry = io.legado.pack.api.PackEntryPoint.SourceCommand("http"),
        argJson = "{}",
        caller = PackCaller.Source(sourceKey),
    )

    private fun performHttp(context: io.legado.pack.api.PackContext, call: PackCallContext): String {
        val response = context.http.execute(
            PackHttpRequest("GET", origin.baseUrl + "/manager"),
            call,
        )
        val body = response.use { it.bodyStream().readBytes().toString(Charsets.UTF_8) }
        return "{\"status\":${response.statusCode},\"body\":\"$body\"}"
    }

    private data class InstanceCall(
        val componentId: String,
        val command: String,
        val call: PackCallContext,
    )
}