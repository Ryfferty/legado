package io.legado.pack.manager

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.RevisionId
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * W4-A independent counterexample suite for G2 MCP command admission on the
 * real manager/worker chain (方案 §4.2 / §4.3 / §4.4):
 *
 * - missing / false / throwing authority denies by default while the legacy
 *   Host DirectCommand + Host path keeps executing;
 * - clientId reaches the authority; command grant plus read/write alias rules;
 * - stale ref / upgrade / unknown command / disabled / uninstalled projections;
 * - revoked queued call does not execute while the running call completes;
 * - non-cooperative timeout quarantine projects NEEDS_RESTART on later calls.
 */
class PackMcpCommandAdmissionCounterexampleTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private lateinit var environment: AuthorityEnvironment
    private lateinit var provider: FakeRuntimeProvider
    private lateinit var manager: DefaultPackManager
    private val calls = CopyOnWriteArrayList<Pair<String, String>>()
    private val blockedCommands = ConcurrentHashMap.newKeySet<String>()
    private val blockEntered = CountDownLatch(1)
    private val blockRelease = CountDownLatch(1)
    private val packId = PackId.require("cx-command-pack")

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
        provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref,
                    component.id,
                    invoker = { command, arg, _ ->
                        calls += command to arg
                        if (blockedCommands.remove(command)) {
                            blockEntered.countDown()
                            blockRelease.await(5, TimeUnit.SECONDS)
                        }
                        "{\"command\":\"$command\",\"arg\":${if (arg.isBlank()) "\"\"" else arg}}"
                    },
                )
            },
        )
        environment = AuthorityEnvironment(root, mapOf(ComponentKind.JS to provider))
        manager = DefaultPackManager(
            environment,
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 8_000,
                hardTimeoutMs = 8_000,
                closeTimeoutMs = 500,
            ),
        )
    }

    @After
    fun tearDown() {
        blockRelease.countDown()
        runCatching { manager.close() }
        runCatching { registry.close() }
    }

    // ------------------------------------------------------------------
    // 1. Missing / false authority vs legacy DirectCommand+Host
    // ------------------------------------------------------------------

    @Test
    fun missingOrFalseAuthorityDeniesMcpCommandWhileDirectHostPathStillExecutes() {
        // (a) Manager environment without PackMcpCommandAuthority.
        val noAuthRoot = temp.newFolder("packs-no-authority")
        val noAuthRegistry = PackRegistry()
        val noAuthProvider = FakeRuntimeProvider()
        val noAuthCalls = CopyOnWriteArrayList<String>()
        val noAuthManager = DefaultPackManager(
            FakeEnvironment(noAuthRoot, mapOf(ComponentKind.JS to noAuthProvider)),
            noAuthRegistry,
        )
        try {
            val id = PackId.require("no-authority-cx")
            val info = runBlocking {
                PackFixtures.install(
                    noAuthManager,
                    packContent(id),
                    grant = { PackFixtures.defaultGrant(it) },
                ).info
            }
            val denied = noAuthManager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.McpCommand("internal_cmd"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-no-authority"),
                ),
            )
            assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
            assertEquals(0, noAuthProvider.loadCount.get())

            // Legacy Host direct-command entry: both the convenience overload
            // and the entry-aware DirectCommand+Host form keep working.
            val legacy = noAuthManager.invokeBlocking(id, "internal_cmd", "{}", PackCaller.Host)
            assertEquals("OK", legacy.code)
            noAuthCalls += "legacy"
            val direct = noAuthManager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.DirectCommand("internal_cmd"),
                    argJson = "{}",
                    caller = PackCaller.Host,
                ),
            )
            assertEquals("OK", direct.code)
            assertEquals(1, noAuthProvider.loadCount.get())
        } finally {
            runCatching { noAuthManager.close() }
            runCatching { noAuthRegistry.close() }
        }

        // (b) Authority present but returning false for the command.
        environment.denyAll = true
        try {
            val info = install(toolPermissions = emptyMap())
            val denied = invokeMcp(info, "internal_cmd")
            assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
            assertTrue(denied.isError)
            assertEquals(0, provider.loadCount.get())
            val legacy = manager.invokeBlocking(packId, "internal_cmd", "{}", PackCaller.Host)
            assertEquals("OK", legacy.code)
            assertEquals("internal_cmd", calls.single().first)
        } finally {
            environment.denyAll = false
        }
    }

    // ------------------------------------------------------------------
    // 2. ClientId forwarding + command grant + alias rules
    // ------------------------------------------------------------------

    @Test
    fun mcpCommandAdmissionPassesClientIdAndRequiresCommandGrantPlusAliases() {
        val info = install(toolPermissions = mapOf("search_tool" to true, "read_a" to true))
        val beforeLoads = provider.loadCount.get()

        // No command grant yet: denied; clientId was forwarded to the authority.
        val denied = invokeMcp(info, "search", clientId = "session-cx")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
        assertEquals(0, provider.loadCount.get() - beforeLoads)
        val check = environment.checks.last()
        assertEquals("search", check.first)
        assertEquals(info.ref.revision.value, check.second)
        assertEquals("session-cx", check.third)

        environment.commandGrants["search"] = true
        val allowed = invokeMcp(info, "search", clientId = "session-cx")
        assertEquals("OK", allowed.code)
        assertEquals("search", calls.last().first)

        // source=false command is reachable by MCP once granted.
        environment.commandGrants["internal_cmd"] = true
        assertEquals("OK", invokeMcp(info, "internal_cmd").code)
        assertEquals("internal_cmd", calls.last().first)

        // Write command: command grant alone is not enough; every write alias
        // must hold the dynamic grant through the authority.
        environment.commandGrants["write_cmd"] = true
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, invokeMcp(info, "write_cmd").code)
        environment.writeAliasGrants["write_a"] = true
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, invokeMcp(info, "write_cmd").code)
        environment.writeAliasGrants["write_b"] = true
        assertEquals("OK", invokeMcp(info, "write_cmd").code)
        assertEquals("write_cmd", calls.last().first)
        environment.writeAliasGrants["write_b"] = false
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, invokeMcp(info, "write_cmd").code)

        // Mixed command: read alias is checked against the import grant.
        environment.commandGrants["mixed_cmd"] = true
        environment.writeAliasGrants["write_c"] = true
        assertEquals("OK", invokeMcp(info, "mixed_cmd").code)
        assertEquals("mixed_cmd", calls.last().first)

        // A second pack with no import grant for its read alias stays denied
        // even when command + write alias grants hold.
        val id2 = PackId.require("cx-command-pack2")
        val info2 = install(id = id2, toolPermissions = emptyMap(), suffix = "2")
        environment.commandGrants["mixed_cmd2"] = true
        environment.writeAliasGrants["write_c2"] = true
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, invokeMcp(info2, "mixed_cmd2").code)
        assertTrue(calls.none { it.first == "mixed_cmd2" })

        // A third pack with the read alias import grant succeeds.
        val id3 = PackId.require("cx-command-pack3")
        val info3 = install(id = id3, toolPermissions = mapOf("read_a3" to true), suffix = "3")
        environment.commandGrants["mixed_cmd3"] = true
        environment.writeAliasGrants["write_c3"] = true
        assertEquals("OK", invokeMcp(info3, "mixed_cmd3").code)
        assertEquals("mixed_cmd3", calls.last().first)

        // Authority exception fails closed (PERMISSION_DENIED, no execution).
        val loadsBeforeThrow = provider.loadCount.get()
        environment.throwOnCheck = true
        try {
            assertTrue(loadsBeforeThrow >= 1)
            assertEquals(PackErrorCode.PERMISSION_DENIED.wire, invokeMcp(info, "search").code)
            assertEquals(loadsBeforeThrow, provider.loadCount.get())
        } finally {
            environment.throwOnCheck = false
        }
    }

    // ------------------------------------------------------------------
    // 3. Error projections: stale ref / upgrade / unknown / disabled / uninstall
    // ------------------------------------------------------------------

    @Test
    fun staleRefUpgradeUnknownCommandDisabledAndUninstalledMapToExpectedCodes() {
        val info = install(toolPermissions = mapOf("search_tool" to true))
        environment.commandGrants["search"] = true

        // Unknown declared command.
        val unknown = invokeMcp(info, "missing_cmd")
        assertEquals(PackErrorCode.COMMAND_NOT_FOUND.wire, unknown.code)
        assertEquals(0, provider.loadCount.get())

        // Stale revision / stale epoch (old ref) reject instead of redirecting.
        val staleRevision = PackRef(
            id = packId,
            revision = RevisionId.require("b".repeat(64)),
            epoch = info.ref.epoch,
        )
        assertEquals(
            PackErrorCode.INVALID_REQUEST.wire,
            manager.invokeBlocking(
                PackInvocation(
                    expectedRef = staleRevision,
                    entry = PackEntryPoint.McpCommand("search"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-1"),
                ),
            ).code,
        )
        assertEquals(
            PackErrorCode.INVALID_REQUEST.wire,
            manager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref.copy(epoch = info.ref.epoch + 1),
                    entry = PackEntryPoint.McpCommand("search"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-1"),
                ),
            ).code,
        )
        assertEquals(0, provider.loadCount.get())

        // Disable advances the epoch: old ref is stale, current ref is disabled.
        assertFalse(runBlocking { manager.setEnabled(packId, false) }.isError)
        val disabledInfo = manager.info(packId)!!
        assertEquals(PackState.DISABLED, disabledInfo.state)
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, invokeMcp(info, "search").code)
        assertEquals(PackErrorCode.PACK_DISABLED.wire, invokeMcp(disabledInfo, "search").code)
        assertEquals(0, provider.loadCount.get())

        // Re-enable and verify the current ref works again.
        assertFalse(runBlocking { manager.setEnabled(packId, true) }.isError)
        val enabledInfo = manager.info(packId)!!
        assertEquals("OK", invokeMcp(enabledInfo, "search").code)
        assertEquals("search", calls.last().first)

        // Upgrade: install version 2 of the same pack; the pre-upgrade ref is
        // rejected as stale while the new ref executes.
        val version2 = PackFixtures.zip(
            PackFixtures.manifestJson(
                id = packId.value,
                version = "2.0.0",
                versionCode = 2L,
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                commands = commandsJson(""),
                mcpTools = toolsJson(""),
            ),
            mapOf("main.js" to ""),
        )
        val upgraded = runBlocking {
            PackFixtures.install(
                manager,
                version2,
                grant = { PackFixtures.defaultGrant(it, toolPermissions = mapOf("search_tool" to true)) },
            ).info
        }
        assertEquals("2.0.0", upgraded.manifest.version)
        environment.commandGrants["search"] = true
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, invokeMcp(enabledInfo, "search").code)
        assertEquals("OK", invokeMcp(upgraded, "search").code)

        // Uninstall removes it entirely -> PACK_NOT_FOUND.
        runBlocking { manager.uninstall(packId) }
        assertEquals(PackErrorCode.PACK_NOT_FOUND.wire, invokeMcp(upgraded, "search").code)
        // With no record, even an old arbitrary ref maps to PACK_NOT_FOUND.
        assertEquals(
            PackErrorCode.PACK_NOT_FOUND.wire,
            manager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.McpCommand("search"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-1"),
                ),
            ).code,
        )
    }

    // ------------------------------------------------------------------
    // 4. Queued revocation: queued call never executes, running completes
    // ------------------------------------------------------------------

    @Test
    fun revokedQueuedMcpCommandDoesNotExecuteWhileRunningCallCompletes() {
        environment.commandGrants["block_cmd"] = true
        environment.commandGrants["search"] = true
        val info = install(toolPermissions = mapOf("search_tool" to true))
        blockedCommands += "block_cmd"

        val first = AtomicReference<PackResult>()
        val second = AtomicReference<PackResult>()
        val firstError = AtomicReference<Throwable?>()
        val secondError = AtomicReference<Throwable?>()
        val firstThread = Thread {
            try {
                first.set(invokeMcp(info, "block_cmd", timeoutMs = 6_000L))
            } catch (t: Throwable) {
                firstError.set(t)
            }
        }
        val secondThread = Thread {
            try {
                second.set(invokeMcp(info, "search", timeoutMs = 6_000L))
            } catch (t: Throwable) {
                secondError.set(t)
            }
        }
        firstThread.start()
        assertTrue("first call must enter the worker", blockEntered.await(3, TimeUnit.SECONDS))
        secondThread.start()
        awaitQueueDepth(1)
        // Revoke the queued command while it is waiting for the single worker.
        environment.commandGrants["search"] = false
        blockRelease.countDown()
        firstThread.join(5_000)
        secondThread.join(5_000)

        assertEquals(null, firstError.get())
        assertEquals(null, secondError.get())
        assertEquals("OK", first.get().code)
        val queued = second.get()
        assertEquals(PackCallStatus.CANCELLED, queued.status)
        assertEquals(PackErrorCode.CANCELLED.wire, queued.code)
        assertTrue(queued.message!!.contains("authorization revoked"))
        assertEquals(listOf("block_cmd"), calls.map { it.first })
        assertEquals(1, provider.loadCount.get())
    }

    // ------------------------------------------------------------------
    // 5. Non-cooperative timeout quarantine -> NEEDS_RESTART projection
    // ------------------------------------------------------------------

    @Test
    fun nonCooperativeTimeoutQuarantinesThenMcpCommandProjectsNeedsRestart() {
        val release = CountDownLatch(1)
        val stuckProvider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, _ ->
                        while (release.count > 0L) {
                            try {
                                Thread.sleep(10)
                            } catch (_: InterruptedException) {
                                // Deliberately non-cooperative.
                            }
                        }
                        "{}"
                    },
                )
            },
        )
        val stuckRoot = temp.newFolder("packs-stuck")
        val stuckEnv = AuthorityEnvironment(stuckRoot, mapOf(ComponentKind.JS to stuckProvider))
        val stuckRegistry = PackRegistry()
        val stuckManager = DefaultPackManager(
            stuckEnv,
            stuckRegistry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 2_000,
                hardTimeoutMs = 2_000,
                closeTimeoutMs = 120,
            ),
        )
        try {
            val id = PackId.require("stuck-cx")
            stuckEnv.commandGrants["stuck"] = true
            val manifestJson = PackFixtures.manifestJson(
                id = id.value,
                capabilities = """["SOURCE_COMMANDS"]""",
                commands = """[{"name":"stuck","component":"main","source":true}]""",
            )
            val info = runBlocking {
                PackFixtures.install(
                    stuckManager,
                    PackFixtures.zip(manifestJson, mapOf("main.js" to "")),
                ).info
            }
            val first = stuckManager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.McpCommand("stuck"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-stuck"),
                    timeoutMs = 100L,
                ),
            )
            assertEquals(PackCallStatus.NEEDS_RESTART, first.status)
            assertEquals(PackErrorCode.NEEDS_RESTART.wire, first.code)
            assertEquals(PackState.NEEDS_RESTART, stuckManager.info(id)!!.state)
            assertEquals(1, stuckProvider.loadCount.get())

            val second = stuckManager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.McpCommand("stuck"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-stuck"),
                ),
            )
            assertEquals(PackErrorCode.NEEDS_RESTART.wire, second.code)
            assertEquals("quarantined pack must not execute again", 1, stuckProvider.loadCount.get())
        } finally {
            release.countDown()
            runCatching { stuckManager.close() }
            runCatching { stuckRegistry.close() }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun invokeMcp(
        info: PackInfo,
        command: String,
        argJson: String = "{}",
        timeoutMs: Long? = null,
        clientId: String = "session-1",
    ): PackResult = manager.invokeBlocking(
        PackInvocation(
            expectedRef = info.ref,
            entry = PackEntryPoint.McpCommand(command),
            argJson = argJson,
            caller = PackCaller.Mcp(clientId),
            timeoutMs = timeoutMs,
        ),
    )

    private fun install(
        id: PackId = packId,
        toolPermissions: Map<String, Boolean>,
        suffix: String = "",
    ): PackInfo = runBlocking {
        PackFixtures.install(
            manager,
            packContent(id, suffix),
            grant = { preview ->
                PackFixtures.defaultGrant(preview, toolPermissions = toolPermissions)
            },
        ).info
    }

    private fun commandsJson(suffix: String): String = listOf(
        """{"name":"search$suffix","component":"main","source":true}""",
        """{"name":"internal_cmd$suffix","component":"main"}""",
        """{"name":"write_cmd$suffix","component":"main"}""",
        """{"name":"mixed_cmd$suffix","component":"main"}""",
        """{"name":"block_cmd$suffix","component":"main"}""",
    ).joinToString(",", "[", "]")

    private fun toolsJson(suffix: String): String = listOf(
        """{"name":"search_tool$suffix","command":"search$suffix","write":false}""",
        """{"name":"write_a$suffix","command":"write_cmd$suffix","write":true}""",
        """{"name":"write_b$suffix","command":"write_cmd$suffix","write":true}""",
        """{"name":"read_a$suffix","command":"mixed_cmd$suffix","write":false}""",
        """{"name":"write_c$suffix","command":"mixed_cmd$suffix","write":true}""",
    ).joinToString(",", "[", "]")

    private fun packContent(id: PackId, suffix: String = ""): ByteArray {
        val manifest = PackFixtures.manifestJson(
            id = id.value,
            capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
            commands = commandsJson(suffix),
            mcpTools = toolsJson(suffix),
        )
        return PackFixtures.zip(manifest, mapOf("main.js" to ""))
    }

    private fun awaitQueueDepth(expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (manager.readMetrics(packId)?.worker?.queueDepth == expected) return
            Thread.sleep(5)
        }
        throw AssertionError("queue depth never reached $expected")
    }

    private class AuthorityEnvironment(
        override val packsRoot: File,
        private val providers: Map<ComponentKind, PackRuntimeProvider>,
    ) : PackHostEnvironment, PackMcpCommandAuthority {

        override val platform = PackPlatform(
            sdkInt = 34,
            supportedAbis = setOf(NativeAbi.ARM64_V8A),
            pageSizeBytes = 4096,
        )
        override val frameworkPackLibVersion = PackLibVersion(1, 0, 0)
        override val defaultNativeLoadMode = NativeLoadMode.FILE

        val commandGrants = ConcurrentHashMap<String, Boolean>()
        val writeAliasGrants = ConcurrentHashMap<String, Boolean>()
        val checks = CopyOnWriteArrayList<Triple<String, String, String?>>()
        @Volatile
        var denyAll = false
        @Volatile
        var throwOnCheck = false

        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = providers[kind]

        override fun isCommandGranted(
            ref: PackRef,
            manifest: PackManifest,
            command: String,
            clientId: String?,
        ): Boolean {
            checks += Triple(command, ref.revision.value, clientId)
            if (throwOnCheck) throw IllegalStateException("authority failure")
            if (denyAll) return false
            if (commandGrants[command] != true) return false
            for (tool in manifest.mcpTools) {
                if (tool.command == command && tool.isWrite &&
                    writeAliasGrants[tool.name] != true
                ) {
                    return false
                }
            }
            return true
        }
    }
}
