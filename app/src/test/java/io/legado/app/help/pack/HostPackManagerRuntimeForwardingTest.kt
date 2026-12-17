package io.legado.app.help.pack

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackException
import io.legado.pack.api.PackErrorCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import javax.net.SocketFactory

/**
 * §5.1 第 6 行（宿主包装层）：HostPackManager 的 runtime 旁载转发。
 *
 * * `invokeRuntime*` 原样转发给 delegate（含非 Direct 网络），不重建准入；
 * * MCP／Web／SelfTest 等旧入口调用旧 `invoke*`，接口上没有 network 字段，
 *   包装层不得把最近一次 Source 的旁载注入旧入口；
 * * 不支持 `PackRuntimeInvoker` 的旧 delegate：Direct 保持旧行为，非 Direct
 *   显式 PROXY_UNAVAILABLE（不回落直连）。
 */
class HostPackManagerRuntimeForwardingTest {

    private val packRef = PackFixtures.ref()

    @Test
    fun runtimeEntryIsForwardedToTheDelegateWithoutAlteration() {
        val delegate = RecordingManager()
        val host = host(delegate)
        val network = PackRuntimeNetwork.Proxy(TestTransport())
        val invocation = sourceInvocation()
        val call = PackRuntimeInvocation(invocation, network)
        val result = host.invokeRuntimeBlocking(call)
        assertFalse(result.isError)
        assertEquals("OK", result.code)
        assertEquals(1, delegate.runtimeCalls.size)
        assertSame("the exact side-load object must be forwarded", network, delegate.runtimeCalls.single().network)
        assertEquals("no legacy entry may be used", 0, delegate.legacyCalls.size)

        val suspended = runBlocking { host.invokeRuntime(PackRuntimeInvocation(invocation, network)) }
        assertEquals("OK", suspended.code)
        assertEquals(2, delegate.runtimeCalls.size)
        assertSame(network, delegate.runtimeCalls.last().network)
    }

    @Test
    fun legacyEntriesUsedByMcpWebAndSelfTestNeverCarryANetworkSideLoad() {
        val delegate = RecordingManager()
        val host = host(delegate)

        // A real Source runtime call (the only one that can carry a proxy).
        val network = PackRuntimeNetwork.Proxy(TestTransport())
        host.invokeRuntimeBlocking(PackRuntimeInvocation(sourceInvocation(), network))
        assertEquals(1, delegate.runtimeCalls.size)

        // Legacy entries used by MCP/Web/SelfTest go through PackManager.invoke*
        // and cannot carry a network at all.
        val mcp = PackInvocation(
            expectedRef = packRef,
            entry = PackEntryPoint.McpTool("demo_add"),
            argJson = "{}",
            caller = PackCaller.Mcp("batch8"),
        )
        val web = PackInvocation(
            expectedRef = packRef,
            entry = PackEntryPoint.WebRoute("echo"),
            argJson = "{}",
            caller = PackCaller.Web("127.0.0.1"),
        )
        val selfTest = PackInvocation(
            expectedRef = packRef,
            entry = PackEntryPoint.DirectCommand("add"),
            argJson = "{}",
            caller = PackCaller.Host,
        )
        host.invokeBlocking(mcp)
        host.invokeBlocking(web)
        host.invokeBlocking(selfTest)
        runBlocking { host.invoke(mcp) }

        assertEquals(
            "legacy entries must not be redirected through the runtime side-load",
            1,
            delegate.runtimeCalls.size,
        )
        assertEquals(4, delegate.legacyCalls.size)
    }

    @Test
    fun nonDirectRuntimeOnLegacyDelegateFailsExplicitlyWithProxyUnavailable() {
        val delegate = LegacyManager()
        val host = host(delegate)
        val network = PackRuntimeNetwork.Proxy(TestTransport())
        val failure = assertThrows(PackException::class.java) {
            host.invokeRuntimeBlocking(PackRuntimeInvocation(sourceInvocation(), network))
        }
        assertEquals(PackErrorCode.PROXY_UNAVAILABLE, failure.diagnostic.code)
        assertEquals("http.proxy", failure.diagnostic.path)
        assertEquals("must not fall back to Direct", 0, delegate.legacyCalls.size)
    }

    @Test
    fun directRuntimeOnLegacyDelegateKeepsLegacyBehavior() {
        val delegate = LegacyManager()
        val host = host(delegate)
        val result = host.invokeRuntimeBlocking(
            PackRuntimeInvocation(sourceInvocation(), PackRuntimeNetwork.Direct),
        )
        assertEquals("OK", result.code)
        assertEquals(1, delegate.legacyCalls.size)
    }

    // --- helpers ------------------------------------------------------------

    private fun host(delegate: PackManager): HostPackManager = HostPackManager(
        delegate = delegate,
        permissions = PackToolPermissionStore(
            Files.createTempDirectory("host-runtime").resolve("grants.json").toFile(),
        ),
    )

    private fun sourceInvocation(): PackInvocation = PackInvocation(
        expectedRef = packRef,
        entry = PackEntryPoint.SourceCommand("source_echo"),
        argJson = "{}",
        caller = PackCaller.Source("source-key"),
    )

    private class RecordingManager : PackManager by FakePackManager(listOf(PackFixtures.info())),
        PackRuntimeInvoker {

        val runtimeCalls = mutableListOf<PackRuntimeInvocation>()
        val legacyCalls = mutableListOf<PackInvocation>()

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return PackResult.ok("runtime", "{\"ok\":true}", 1L)
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return PackResult.ok("runtime", "{\"ok\":true}", 1L)
        }

        // Override only the invocation-shaped legacy entries so the recording is
        // unambiguous; the FakePackManager implementations stay in use otherwise.
        override fun invokeBlocking(invocation: PackInvocation): PackResult {
            legacyCalls += invocation
            return PackResult.ok("legacy", "{\"ok\":true}", 1L)
        }

        override suspend fun invoke(invocation: PackInvocation): PackResult {
            legacyCalls += invocation
            return PackResult.ok("legacy", "{\"ok\":true}", 1L)
        }
    }

    private class LegacyManager : PackManager by FakePackManager(listOf(PackFixtures.info())) {
        val legacyCalls = mutableListOf<PackInvocation>()

        override fun invokeBlocking(invocation: PackInvocation): PackResult {
            legacyCalls += invocation
            return PackResult.ok("legacy", "{\"ok\":true}", 1L)
        }
    }

    private class TestKey : PackProxyCacheKey {
        override fun equals(other: Any?): Boolean = other is TestKey
        override fun hashCode(): Int = 1
    }

    private class TestTransport : PackProxyTransport {
        override val cacheKey: PackProxyCacheKey = TestKey()
        override val endpoint: PackProxyEndpoint = PackProxyEndpoint("http", "127.0.0.1", 1)
        override val proxy: Proxy = Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 1))
        override val socketFactory: SocketFactory? = null
        override val dnsLookup: ((String) -> List<InetAddress>)? = null

        override fun httpAuthorization(
            code: Int,
            hasAuthorization: Boolean,
            consecutiveChallenges: Int,
        ): String? = null

        override fun toString(): String = "TestTransport($endpoint)"
    }
}