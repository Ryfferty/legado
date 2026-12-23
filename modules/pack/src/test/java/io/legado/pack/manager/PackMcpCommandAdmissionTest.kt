package io.legado.pack.manager

import io.legado.pack.TestPacks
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
import io.legado.pack.api.RevisionId
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * W2-A (G2): MCP command admission matrix on the real manager/worker chain.
 *
 * Command authorization is composed of the host [PackMcpCommandAuthority]
 * (command grant + dynamic write aliases) and the manager's import grant for
 * read-only aliases; a command revoked between admission and worker start must
 * not execute anything.
 */
class PackMcpCommandAdmissionTest {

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
    private val packId = PackId.require("command-pack")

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

    @Test
    fun declaredCommandsAdmitOnlyWithCommandAuthorityAndNoAliasGrantRegression() {
        val info = install(toolPermissions = mapOf("search_tool" to true))

        val denied = invokeMcp(info, "internal_cmd", "{\"x\":1}")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
        assertEquals(0, provider.loadCount.get())
        assertTrue(calls.isEmpty())

        // Commands without mcpTools mapping are write-class and denied until
        // explicitly granted; source=false declarations are callable via MCP.
        environment.commandGrants["internal_cmd"] = true
        val allowed = invokeMcp(info, "internal_cmd", "{\"x\":1}")
        assertEquals("OK", allowed.code)
        assertFalse(allowed.isError)
        assertTrue(allowed.requestId.isNotBlank())
        assertEquals("{\"command\":\"internal_cmd\",\"arg\":{\"x\":1}}", allowed.dataJson)
        assertEquals(1, provider.loadCount.get())
        assertEquals("internal_cmd" to "{\"x\":1}", calls.single())

        environment.commandGrants["search"] = true
        val sourceCmd = invokeMcp(info, "search", "{}")
        assertEquals("OK", sourceCmd.code)
        assertEquals("search", calls.last().first)
        assertEquals(
            "MCP caller clientId must reach the host authority",
            "session-1",
            environment.checks.last().third,
        )
    }

    @Test
    fun missingAuthorityDeniesMcpCommandByDefault() {
        val otherRoot = temp.newFolder("packs-without-authority")
        val otherRegistry = PackRegistry()
        val otherProvider = FakeRuntimeProvider()
        val otherManager = DefaultPackManager(
            FakeEnvironment(otherRoot, mapOf(ComponentKind.JS to otherProvider)),
            otherRegistry,
        )
        try {
            val id = PackId.require("no-authority")
            val info = runBlocking {
                PackFixtures.install(
                    otherManager,
                    packContent(id),
                    grant = { PackFixtures.defaultGrant(it) },
                ).info
            }
            val denied = otherManager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.McpCommand("internal_cmd"),
                    argJson = "{}",
                    caller = PackCaller.Mcp("session-no-authority"),
                ),
            )
            assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
            assertEquals(0, otherProvider.loadCount.get())

            // Legacy Host direct-command path stays untouched.
            val direct = otherManager.invokeBlocking(
                id,
                "internal_cmd",
                "{}",
                PackCaller.Host,
            )
            assertEquals("OK", direct.code)
            assertEquals(1, otherProvider.loadCount.get())
        } finally {
            runCatching { otherManager.close() }
            runCatching { otherRegistry.close() }
        }
    }

    @Test
    fun unknownCommandAndStaleRefAndDisabledStateMapToExpectedCodes() {
        val info = install(toolPermissions = mapOf("search_tool" to true))
        environment.commandGrants["search"] = true

        val unknown = invokeMcp(info, "missing_cmd")
        assertEquals(PackErrorCode.COMMAND_NOT_FOUND.wire, unknown.code)
        assertEquals(0, provider.loadCount.get())

        val staleRevision = PackRef(
            id = packId,
            revision = RevisionId.require("b".repeat(64)),
            epoch = info.ref.epoch,
        )
        val staleRevisionResult = manager.invokeBlocking(
            PackInvocation(
                expectedRef = staleRevision,
                entry = PackEntryPoint.McpCommand("search"),
                argJson = "{}",
                caller = PackCaller.Mcp("session-1"),
            ),
        )
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, staleRevisionResult.code)

        val staleEpochResult = manager.invokeBlocking(
            PackInvocation(
                expectedRef = info.ref.copy(epoch = info.ref.epoch + 1),
                entry = PackEntryPoint.McpCommand("search"),
                argJson = "{}",
                caller = PackCaller.Mcp("session-1"),
            ),
        )
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, staleEpochResult.code)
        assertEquals(0, provider.loadCount.get())

        val disabled = runBlocking { manager.setEnabled(packId, false) }
        assertFalse(disabled.isError)
        // Disable advances the admission epoch: the old ref is stale, while
        // the current (disabled) ref maps to PACK_DISABLED.
        val currentInfo = manager.info(packId)!!
        assertEquals(io.legado.pack.api.PackState.DISABLED, currentInfo.state)
        val staleAfterDisable = invokeMcp(info, "search")
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, staleAfterDisable.code)
        val disabledResult = invokeMcp(currentInfo, "search")
        assertEquals(PackErrorCode.PACK_DISABLED.wire, disabledResult.code)
        assertEquals(0, provider.loadCount.get())
    }

    @Test
    fun readAliasRequiresImportGrantEvenWhenCommandGranted() {
        environment.commandGrants["search"] = true
        environment.commandGrants["search2"] = true
        val deniedInfo = install(
            id = PackId.require("read-denied"),
            toolPermissions = emptyMap(),
        )
        val denied = invokeMcp(deniedInfo, "search")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
        assertEquals(0, provider.loadCount.get())

        val allowedInfo = install(
            id = PackId.require("read-allowed"),
            toolPermissions = mapOf("search_tool2" to true),
            suffix = "2",
        )
        val allowed = invokeMcp(allowedInfo, "search2")
        assertEquals("OK", allowed.code)
        assertEquals(1, provider.loadCount.get())
        assertEquals("search2", calls.single().first)
    }

    @Test
    fun writeAliasRequiresDynamicHostGrantThroughAuthority() {
        environment.commandGrants["write_cmd"] = true
        environment.commandGrants["mixed_cmd"] = true
        val info = install(toolPermissions = mapOf("read_a" to true))

        val noAliasGrant = invokeMcp(info, "write_cmd")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, noAliasGrant.code)
        environment.writeAliasGrants["write_a"] = true
        val missingSecondAlias = invokeMcp(info, "write_cmd")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, missingSecondAlias.code)
        assertEquals(0, provider.loadCount.get())

        environment.writeAliasGrants["write_b"] = true
        val allowed = invokeMcp(info, "write_cmd")
        assertEquals("OK", allowed.code)
        assertEquals("write_cmd", calls.single().first)

        val mixedDenied = invokeMcp(info, "mixed_cmd")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, mixedDenied.code)
        environment.writeAliasGrants["write_c"] = true
        val mixedAllowed = invokeMcp(info, "mixed_cmd")
        assertEquals("OK", mixedAllowed.code)
        assertEquals("mixed_cmd", calls.last().first)
    }

    @Test
    fun allReadAliasesStillRequireCommandGrant() {
        val info = install(toolPermissions = mapOf("search_tool" to true))
        val denied = invokeMcp(info, "search")
        assertEquals(PackErrorCode.PERMISSION_DENIED.wire, denied.code)
        assertEquals(0, provider.loadCount.get())

        environment.commandGrants["search"] = true
        val allowed = invokeMcp(info, "search")
        assertEquals("OK", allowed.code)
        assertEquals(1, provider.loadCount.get())
    }

    @Test
    fun workerRecheckBlocksCommandRevokedAfterAdmissionAndBeforeStart() {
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
        // Revoke after admission (second call is already queued) but before
        // the worker starts it.
        environment.commandGrants["search"] = false
        blockRelease.countDown()
        firstThread.join(5_000)
        secondThread.join(5_000)

        assertNull(firstError.get())
        assertNull(secondError.get())
        assertEquals("OK", first.get().code)
        val queuedResult = second.get()
        assertEquals(PackCallStatus.CANCELLED, queuedResult.status)
        assertEquals(PackErrorCode.CANCELLED.wire, queuedResult.code)
        assertTrue(queuedResult.message!!.contains("authorization revoked"))
        assertEquals(
            "the revoked queued command must not execute",
            listOf("block_cmd"),
            calls.map { it.first },
        )
        assertEquals(1, provider.loadCount.get())
    }

    @Test
    fun workerRecheckBlocksWriteAliasRevokedAfterAdmission() {
        environment.commandGrants["write_cmd"] = true
        environment.writeAliasGrants["write_a"] = true
        environment.writeAliasGrants["write_b"] = true
        val info = install(toolPermissions = emptyMap())
        blockedCommands += "write_cmd"

        val first = AtomicReference<PackResult>()
        val second = AtomicReference<PackResult>()
        val firstError = AtomicReference<Throwable?>()
        val secondError = AtomicReference<Throwable?>()
        val firstThread = Thread {
            try {
                first.set(invokeMcp(info, "write_cmd", timeoutMs = 6_000L))
            } catch (t: Throwable) {
                firstError.set(t)
            }
        }
        val secondThread = Thread {
            try {
                second.set(invokeMcp(info, "write_cmd", timeoutMs = 6_000L))
            } catch (t: Throwable) {
                secondError.set(t)
            }
        }

        firstThread.start()
        assertTrue("first call must enter the worker", blockEntered.await(3, TimeUnit.SECONDS))
        secondThread.start()
        awaitQueueDepth(1)
        environment.writeAliasGrants["write_a"] = false
        blockRelease.countDown()
        firstThread.join(5_000)
        secondThread.join(5_000)

        assertNull(firstError.get())
        assertNull(secondError.get())
        assertEquals("OK", first.get().code)
        assertEquals(PackErrorCode.CANCELLED.wire, second.get().code)
        assertEquals(
            "the queued call whose write alias was revoked must not execute",
            1,
            calls.size,
        )
        assertEquals("write_cmd", calls.single().first)
    }

    // --- helpers ------------------------------------------------------------

    private fun invokeMcp(
        info: PackInfo,
        command: String,
        argJson: String = "{}",
        timeoutMs: Long? = null,
    ): PackResult = manager.invokeBlocking(
        PackInvocation(
            expectedRef = info.ref,
            entry = PackEntryPoint.McpCommand(command),
            argJson = argJson,
            caller = PackCaller.Mcp("session-1"),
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

    private fun packContent(id: PackId, suffix: String = ""): ByteArray {
        val commands = listOf(
            """{"name":"search$suffix","component":"main","source":true}""",
            """{"name":"internal_cmd$suffix","component":"main"}""",
            """{"name":"write_cmd$suffix","component":"main"}""",
            """{"name":"mixed_cmd$suffix","component":"main"}""",
            """{"name":"block_cmd$suffix","component":"main"}""",
        )
        val tools = listOf(
            """{"name":"search_tool$suffix","command":"search$suffix","write":false}""",
            """{"name":"write_a$suffix","command":"write_cmd$suffix","write":true}""",
            """{"name":"write_b$suffix","command":"write_cmd$suffix","write":true}""",
            """{"name":"read_a$suffix","command":"mixed_cmd$suffix","write":false}""",
            """{"name":"write_c$suffix","command":"mixed_cmd$suffix","write":true}""",
        )
        val manifest = TestPacks.manifestJson(
            id = id.value,
            capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
            commands = commands.joinToString(",", "[", "]"),
            mcpTools = tools.joinToString(",", "[", "]"),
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

        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = providers[kind]

        override fun isCommandGranted(
            ref: PackRef,
            manifest: PackManifest,
            command: String,
            clientId: String?,
        ): Boolean {
            checks += Triple(command, ref.revision.value, clientId)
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
