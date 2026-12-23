package io.legado.app.help.pack

import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.IsolationLevel
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.api.RuntimeCapabilities
import io.legado.pack.api.RuntimeTrust
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * W2-A G2 end-to-end on the real manager chain:
 * `PackCommandBridge -> HostPackManager.invokeRuntime -> DefaultPackManager
 * -> admit -> worker -> result projection`, with real grant stores.
 */
class PackCommandBridgeIntegrationTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var registry: PackRegistry
    private lateinit var manager: DefaultPackManager
    private lateinit var provider: TestProvider
    private lateinit var toolStore: PackToolPermissionStore
    private lateinit var commandStore: PackCommandGrantStore
    private lateinit var host: HostPackManager
    private lateinit var bridge: PackCommandBridge
    private val calls = CopyOnWriteArrayList<Pair<String, String>>()

    @Before
    fun setUp() {
        val dir = temp.newFolder("integration")
        val packsRoot = File(dir, "packs")
        val hostDir = File(packsRoot, ".host")
        toolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
        commandStore = PackCommandGrantStore(File(hostDir, "command-grants.json"))
        val authority = HostPackCommandAuthority(commandStore, toolStore)
        provider = TestProvider(calls)
        val environment = TestCommandEnvironment(
            packsRoot = packsRoot,
            providers = mapOf(ComponentKind.JS to provider),
            authority = authority,
        )
        registry = PackRegistry()
        manager = DefaultPackManager(
            environment,
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 5_000,
                hardTimeoutMs = 5_000,
                closeTimeoutMs = 500,
            ),
            dynamicWriteToolGrant = { ref, manifest, tool ->
                toolStore.isWriteToolEnabled(ref, manifest, tool)
            },
        )
        host = HostPackManager(manager, toolStore, commandStore)
        bridge = PackCommandBridge(
            managerProvider = { host },
            prepareAuthorization = {
                commandStore.ensureLoaded()
                toolStore.ensureLoaded()
            },
        )
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
    }

    @Test
    fun packCallRunsThroughHostPackManagerAdmitWorkerAndReturnsRealResult() = runBlocking {
        val info = install("cmd-integration", toolPermissions = mapOf("search_read" to true))
        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "search", true))

        val result = bridge.invokeCommand(
            args("cmd-integration", "search", "{\"q\":\"x\"}"),
            "session-e2e",
        )
        assertEquals("OK", codeOf(result))
        assertFalse(result.isError == true)
        val payload = result.structuredContent!!
        assertTrue(payload.getValue("requestId").jsonPrimitive.content.isNotBlank())
        assertTrue(payload.getValue("elapsedMs").jsonPrimitive.long >= 0L)
        val data = payload.getValue("data").jsonObject
        assertEquals("search", data.getValue("command").jsonPrimitive.content)
        assertEquals("x", data.getValue("arg").jsonObject.getValue("q").jsonPrimitive.content)
        assertEquals(1, provider.loadCount.get())
        assertEquals("search" to "{\"q\":\"x\"}", calls.single())

        // A source=false declared command without aliases works through the
        // same real chain once the host grants it explicitly.
        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "internal", true))
        val internal = bridge.invokeCommand(args("cmd-integration", "internal"), "session-e2e")
        assertEquals("OK", codeOf(internal))
        assertEquals("internal", calls.last().first)
        assertEquals(1, provider.loadCount.get())

        // Revoking the command grant cooperatively cancels an in-flight MCP
        // command call (already-running native/DEX work is never hard-killed).
        provider.blockedCommand = "search"
        val revokedResult = AtomicReference<CallToolResult>()
        val revokedError = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                revokedResult.set(
                    runBlocking {
                        bridge.invokeCommand(args("cmd-integration", "search"), "session-e2e")
                    },
                )
            } catch (t: Throwable) {
                revokedError.set(t)
            }
        }
        worker.start()
        try {
            assertTrue("call must be running on the worker", provider.blockEntered.await(3, TimeUnit.SECONDS))
            val authorizer = HostPackCommandGrantAuthorizer(
                managerProvider = { host },
                storeProvider = { commandStore },
            )
            assertTrue(authorizer.setEnabled(PackId.require("cmd-integration"), "search", false))
            assertFalse(commandStore.isCommandGrantedSnapshot(info.ref, info.manifest, "search"))
            assertTrue(commandStore.isCommandGrantedSnapshot(info.ref, info.manifest, "internal"))
        } finally {
            provider.blockRelease.countDown()
        }
        worker.join(5_000)
        assertEquals("worker must finish", false, worker.isAlive)
        assertNull(revokedError.get())
        val cancelled = revokedResult.get()
        assertEquals("CANCELLED", codeOf(cancelled))
        assertTrue(
            cancelled.structuredContent!!.getValue("message").jsonPrimitive.content
                .contains("command authorization revoked"),
        )
        assertEquals("cancelled in-flight search must not be recorded as completed", 2, calls.size)
    }

    @Test
    fun packCallAuthorizationMatrixWithRealStores() = runBlocking {
        val packId = PackId.require("cmd-matrix")
        val info = install(packId.value, toolPermissions = mapOf("search_read" to true))

        // No command grant -> PERMISSION_DENIED with the manager requestId.
        val denied = bridge.invokeCommand(args(packId.value, "internal"), "session-1")
        assertEquals("PERMISSION_DENIED", codeOf(denied))
        val deniedPayload = denied.structuredContent!!
        assertTrue(deniedPayload.containsKey("requestId"))
        assertEquals(JsonNull, deniedPayload.getValue("data"))
        assertTrue(calls.isEmpty())
        assertEquals(0, provider.loadCount.get())

        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "internal", true))
        assertEquals("OK", codeOf(bridge.invokeCommand(args(packId.value, "internal"), "session-1")))
        assertEquals("internal", calls.last().first)

        // Write alias requires both the command grant and the dynamic write
        // grant; revoking the write tool blocks the whole command again.
        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "write_cmd", true))
        assertEquals(
            "PERMISSION_DENIED",
            codeOf(bridge.invokeCommand(args(packId.value, "write_cmd"), "session-1")),
        )
        assertTrue(toolStore.setWriteToolEnabled(info.ref, info.manifest, "write_io", true))
        assertEquals("OK", codeOf(bridge.invokeCommand(args(packId.value, "write_cmd"), "session-1")))
        assertEquals("write_cmd", calls.last().first)
        assertTrue(toolStore.setWriteToolEnabled(info.ref, info.manifest, "write_io", false))
        assertEquals(
            "PERMISSION_DENIED",
            codeOf(bridge.invokeCommand(args(packId.value, "write_cmd"), "session-1")),
        )

        // Read alias uses the original import grant.
        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "search", true))
        assertEquals("OK", codeOf(bridge.invokeCommand(args(packId.value, "search"), "session-1")))
        assertEquals("search", calls.last().first)

        // Mixed read+write alias on a pack missing the read import grant is
        // denied even when the command grant and write tool grant hold.
        assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "mixed", true))
        assertTrue(toolStore.setWriteToolEnabled(info.ref, info.manifest, "mixed_write", true))
        val mixedDenied = bridge.invokeCommand(args(packId.value, "mixed"), "session-1")
        assertEquals("PERMISSION_DENIED", codeOf(mixedDenied))
        assertEquals(
            "mixed must not execute without the read alias grant",
            "search",
            calls.last().first,
        )
        assertTrue("calls list must not contain the denied mixed command", calls.none { it.first.startsWith("mixed") })

        val mixedId = PackId.require("cmd-mixed-ok")
        val mixedInfo = install(
            mixedId.value,
            toolPermissions = mapOf("mixed_read2" to true),
            suffix = "2",
        )
        assertTrue(commandStore.setCommandEnabled(mixedInfo.ref, mixedInfo.manifest, "mixed2", true))
        assertTrue(toolStore.setWriteToolEnabled(mixedInfo.ref, mixedInfo.manifest, "mixed_write2", true))
        assertEquals("OK", codeOf(bridge.invokeCommand(args(mixedId.value, "mixed2"), "session-1")))
        assertEquals("mixed2", calls.last().first)

        // Disabled pack maps to PACK_DISABLED on the manager result path.
        assertFalse(host.setEnabled(packId, false).isError)
        val disabled = bridge.invokeCommand(args(packId.value, "search"), "session-1")
        assertEquals("PACK_DISABLED", codeOf(disabled))
        assertTrue(disabled.structuredContent!!.containsKey("requestId"))

        // Uninstalled pack fails before admission with the new failure shape
        // and no fabricated manager requestId.
        host.uninstall(mixedId)
        val missing = bridge.invokeCommand(args(mixedId.value, "mixed2"), "session-1")
        assertEquals("PACK_NOT_FOUND", codeOf(missing))
        val missingPayload = missing.structuredContent!!
        assertFalse(missingPayload.containsKey("requestId"))
        assertEquals(setOf("code", "data", "message", "isError"), missingPayload.keys)
        val missingData = missingPayload.getValue("data").jsonObject
        assertEquals(1, missingData.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals("PACK_NOT_FOUND", missingData.getValue("reason").jsonPrimitive.content)
    }

    // --- helpers ------------------------------------------------------------

    private fun install(
        id: String,
        toolPermissions: Map<String, Boolean>,
        suffix: String = "",
    ): PackInfo = runBlocking {
        val preview = manager.prepareImport(ByteArrayInputStream(packZip(id, suffix)))
        manager.commitImport(
            preview.token,
            PackGrant(preview.permissionHash, toolPermissions = toolPermissions),
        )
    }

    private fun packZip(id: String, suffix: String = ""): ByteArray {
        val json = """
            {
              "schemaVersion": 1,
              "id": "$id",
              "name": "Command Integration",
              "version": "1.0.0",
              "versionCode": 1,
              "packLib": ">=1.0.0 <2.0.0",
              "capabilities": ["SOURCE_COMMANDS","MCP_TOOLS"],
              "components": [{"id":"main","type":"js","entry":"main.js"}],
              "commands": [
                {"name":"search$suffix","component":"main","source":true},
                {"name":"internal$suffix","component":"main"},
                {"name":"write_cmd$suffix","component":"main"},
                {"name":"mixed$suffix","component":"main"}
              ],
              "mcpTools": [
                {"name":"search_read$suffix","command":"search$suffix","write":false},
                {"name":"write_io$suffix","command":"write_cmd$suffix","write":true},
                {"name":"mixed_read$suffix","command":"mixed$suffix","write":false},
                {"name":"mixed_write$suffix","command":"mixed$suffix","write":true}
              ]
            }
        """.trimIndent()
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(json.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(ByteArray(0))
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun args(id: String, command: String, argJson: String? = null): JsonObject =
        buildJsonObject {
            put("id", id)
            put("command", command)
            if (argJson != null) put("argJson", argJson)
        }

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private class TestProvider(
        private val calls: MutableList<Pair<String, String>>,
    ) : PackRuntimeProvider {
        val loadCount = AtomicInteger()
        @Volatile
        var blockedCommand: String? = null
        val blockEntered = CountDownLatch(1)
        val blockRelease = CountDownLatch(1)
        override val kind: ComponentKind get() = ComponentKind.JS
        override val trust: RuntimeTrust = RuntimeTrust.SANDBOXED_JS
        override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
            hardCancellation = false,
            safeUnload = true,
            fileIsolation = IsolationLevel.ENFORCED,
            networkIsolation = IsolationLevel.ENFORCED,
            jsSandbox = IsolationLevel.ENFORCED,
        )

        override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability =
            RuntimeAvailability.Available

        override fun load(
            ref: PackRef,
            component: ComponentSpec,
            context: PackContext,
            call: PackCallContext,
        ): PackInstance {
            loadCount.incrementAndGet()
            return TestInstance(ref, component.id, calls, this)
        }
    }

    private class TestInstance(
        override val ref: PackRef,
        override val componentId: String,
        private val calls: MutableList<Pair<String, String>>,
        private val provider: TestProvider,
    ) : PackInstance {
        @Volatile
        override var closed: Boolean = false
            private set

        override fun invoke(command: String, argJson: String, call: PackCallContext): String {
            call.checkActive()
            if (command == provider.blockedCommand) {
                provider.blockEntered.countDown()
                provider.blockRelease.await(5, TimeUnit.SECONDS)
                // Cooperative cancellation becomes observable at the next
                // checkActive after the in-flight work returns.
                call.checkActive()
            }
            calls += command to argJson
            return "{\"command\":\"$command\",\"arg\":${if (argJson.isBlank()) "\"\"" else argJson}}"
        }

        override fun close(): CloseOutcome {
            closed = true
            return CloseOutcome.released()
        }
    }

    private class TestCommandEnvironment(
        override val packsRoot: File,
        private val providers: Map<ComponentKind, PackRuntimeProvider>,
        authority: PackMcpCommandAuthority,
    ) : PackHostEnvironment, PackMcpCommandAuthority by authority {
        override val platform = PackPlatform(
            sdkInt = 36,
            supportedAbis = setOf(NativeAbi.ARM64_V8A),
            pageSizeBytes = 4096,
        )
        override val frameworkPackLibVersion = PackLibVersion.CURRENT
        override val defaultNativeLoadMode = NativeLoadMode.FILE

        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = providers[kind]
    }
}
