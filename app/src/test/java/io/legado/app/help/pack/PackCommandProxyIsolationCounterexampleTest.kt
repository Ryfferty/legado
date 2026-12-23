package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.web.mcp.PackMcpBridge
import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.IsolationLevel
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.RevisionId
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.api.RuntimeCapabilities
import io.legado.pack.api.RuntimeTrust
import io.legado.pack.api.ToolSpec
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * W4-A independent counterexample suite for G2 grant binding, pack_call strict
 * validation/error projection and proxy-side-load isolation (方案 §4):
 *
 * - grant bound to id/revision/epoch/permissionHash/command + mapping digest
 *   (component + sorted aliases SHA-256) and revocation generation;
 * - forbidden/unknown fields and strict argJson/timeout policy;
 * - pre-admission vs manager-error projection matrix;
 * - real HostPackManager chain + queued revocation not executing;
 * - SourceA proxy -> SourceB proxy -> MCP Direct never reuses source context;
 * - legacy engineCall and dynamic demo_add paths stay unchanged.
 */
class PackCommandProxyIsolationCounterexampleTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    // ------------------------------------------------------------------
    // 1. Authority: grant binding + write alias rules + mapping digest
    // ------------------------------------------------------------------

    @Test
    fun hostAuthorityRequiresCommandGrantBoundToRevisionEpochPermissionHashAndMappingDigest() {
        val dir = temp.newFolder("authority-cx")
        val commandStore = PackCommandGrantStore(File(dir, "command-grants.json"))
        val toolStore = PackToolPermissionStore(File(dir, "tool-permissions.json"))
        val authority = HostPackCommandAuthority(commandStore, toolStore)

        val baseManifest = PackFixtures.manifest().copy(
            components = listOf(
                ComponentSpec.Js("main", io.legado.pack.api.RelativePath.require("main.js")),
                ComponentSpec.Js("alt", io.legado.pack.api.RelativePath.require("alt.js")),
            ),
            commands = listOf(
                CommandSpec("search", "main", sourceExported = true),
                CommandSpec("write_cmd", "main"),
                CommandSpec("multi", "main"),
            ),
            capabilities = setOf(
                PackCapability.MCP_TOOLS,
                PackCapability.SOURCE_COMMANDS,
            ),
            mcpTools = listOf(
                ToolSpec("search_read", "search", "read", PackFixtures.schema(), isWrite = false),
                ToolSpec("write_a", "write_cmd", "wa", PackFixtures.schema(), isWrite = true),
                ToolSpec("write_b", "write_cmd", "wb", PackFixtures.schema(), isWrite = true),
                ToolSpec("zeta", "multi", "z", PackFixtures.schema(), isWrite = false),
                ToolSpec("alpha", "multi", "a", PackFixtures.schema(), isWrite = false),
            ),
            apiRoutes = emptyList(),
            selfTests = emptyList(),
        )
        val ref = PackRef(baseManifest.id, RevisionId.require("a".repeat(64)), 3L)
        assertFalse("default state denies every command", authority.isCommandGranted(ref, baseManifest, "search", "c"))

        // Pin the exact mapping digest format: command + component + sorted aliases.
        val canonical = "pack-command-mapping/v1\n" +
            "command=multi\n" +
            "component=main\n" +
            "tools=alpha,zeta\n"
        val expectedDigest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expectedDigest, packCommandMappingDigest(baseManifest, "multi"))

        // Read command: command grant alone suffices, no write aliases.
        assertTrue(commandStore.setCommandEnabled(ref, baseManifest, "search", true))
        assertTrue(authority.isCommandGranted(ref, baseManifest, "search", "session-1"))
        assertFalse("bad id", authority.isCommandGranted(ref.copy(id = PackId.require("other.pack")), baseManifest, "search", "s"))
        assertFalse("epoch mismatch", authority.isCommandGranted(ref.copy(epoch = 4L), baseManifest, "search", "s"))
        assertFalse(
            "revision mismatch",
            authority.isCommandGranted(ref.copy(revision = RevisionId.require("b".repeat(64))), baseManifest, "search", "s"),
        )
        val openNetwork = baseManifest.copy(network = NetworkPolicy.Open("test"))
        assertTrue(openNetwork.permissions.digest() != baseManifest.permissions.digest())
        assertFalse(
            "permission hash mismatch",
            authority.isCommandGranted(ref, openNetwork, "search", "s"),
        )
        assertFalse("ungranted command", authority.isCommandGranted(ref, baseManifest, "multi", "s"))

        // Mapping digest: component change invalidates while permission hash stays
        // identical; alias reordering keeps the digest; alias removal invalidates.
        assertTrue(commandStore.setCommandEnabled(ref, baseManifest, "multi", true))
        assertTrue(authority.isCommandGranted(ref, baseManifest, "multi", "s"))
        val movedComponent = baseManifest.copy(
            commands = baseManifest.commands.map { command ->
                if (command.name == "multi") command.copy(componentId = "alt") else command
            },
        )
        assertEquals(baseManifest.permissions.digest(), movedComponent.permissions.digest())
        assertTrue(
            packCommandMappingDigest(baseManifest, "multi") !=
                packCommandMappingDigest(movedComponent, "multi"),
        )
        assertFalse(
            "component change must invalidate the command grant",
            authority.isCommandGranted(ref, movedComponent, "multi", "s"),
        )
        val reordered = baseManifest.copy(mcpTools = baseManifest.mcpTools.reversed())
        assertTrue(authority.isCommandGranted(ref, reordered, "multi", "s"))
        val aliasRemoved = baseManifest.copy(
            mcpTools = baseManifest.mcpTools.filter { it.name != "zeta" },
        )
        assertFalse(authority.isCommandGranted(ref, aliasRemoved, "multi", "s"))

        // Write command: every write alias must hold the dynamic store snapshot.
        assertTrue(commandStore.setCommandEnabled(ref, baseManifest, "write_cmd", true))
        assertFalse(authority.isCommandGranted(ref, baseManifest, "write_cmd", "s"))
        assertTrue(toolStore.setWriteToolEnabled(ref, baseManifest, "write_a", true))
        assertFalse(authority.isCommandGranted(ref, baseManifest, "write_cmd", "s"))
        assertTrue(toolStore.setWriteToolEnabled(ref, baseManifest, "write_b", true))
        assertTrue(authority.isCommandGranted(ref, baseManifest, "write_cmd", "s"))
        assertTrue(toolStore.setWriteToolEnabled(ref, baseManifest, "write_a", false))
        assertFalse(authority.isCommandGranted(ref, baseManifest, "write_cmd", "s"))
    }

    // ------------------------------------------------------------------
    // 2. Revocation generation vs stale grants file rewrite
    // ------------------------------------------------------------------

    @Test
    fun commandGrantStoreRevocationGenerationRejectsStaleGrantsFileRewrite() {
        val dir = temp.newFolder("revocation-cx")
        val file = File(dir, "command-grants.json")
        val manifest = PackFixtures.manifest()
        val ref = PackFixtures.ref(manifest)
        val store = PackCommandGrantStore(file)
        store.ensureLoaded()

        // (a) Single-command revoke: a stale copy of the grants file must not revive.
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val staleAfterFirstGrant = file.readText(Charsets.UTF_8)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", false))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        // Simulate a stale grants-file copy reappearing after revocation (e.g.
        // backup restore / pre-revoke main write that never landed).
        file.writeText(staleAfterFirstGrant, Charsets.UTF_8)
        val restarted1 = PackCommandGrantStore(file)
        restarted1.ensureLoaded()
        assertFalse(
            "revocation journal must block a stale grants file",
            restarted1.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        // Re-grant after revocation receives a newer generation and persists.
        assertTrue(restarted1.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(restarted1.isCommandGrantedSnapshot(ref, manifest, "add"))
        val restarted2 = PackCommandGrantStore(file)
        restarted2.ensureLoaded()
        assertTrue(restarted2.isCommandGrantedSnapshot(ref, manifest, "add"))

        // (b) Pack-wide removePack after a re-grant (entry generation > 1): the
        // journal write succeeds while the main grants file stays stale, so a
        // restart loads the stale gen-2 entry with only a pack-wide revocation.
        val dir2 = temp.newFolder("revocation-pack-cx")
        val file2 = File(dir2, "command-grants.json")
        val blockMainWrite = java.util.concurrent.atomic.AtomicBoolean(false)
        val store2 = PackCommandGrantStore(file2) { target, content ->
            if (blockMainWrite.get() && target.name == "command-grants.json") {
                throw IllegalStateException("main grants write blocked")
            }
            writeHostGrantFileAtomically(target, content)
        }
        val manifest2 = PackFixtures.manifest()
        val ref2 = PackFixtures.ref(manifest2)
        assertTrue(store2.setCommandEnabled(ref2, manifest2, "add", true))
        assertTrue(store2.setCommandEnabled(ref2, manifest2, "add", false))
        assertTrue(store2.setCommandEnabled(ref2, manifest2, "add", true))
        val staleGen2 = file2.readText(Charsets.UTF_8)
        blockMainWrite.set(true)
        store2.removePack(PackFixtures.packId)
        assertFalse(store2.isCommandGrantedSnapshot(ref2, manifest2, "add"))
        assertEquals("stale gen-2 grants file stays on disk", staleGen2, file2.readText(Charsets.UTF_8))
        blockMainWrite.set(false)
        val restarted3 = PackCommandGrantStore(file2)
        restarted3.ensureLoaded()
        assertFalse(
            "stale grants file must not resurrect a command revoked by pack-wide removePack",
            restarted3.isCommandGrantedSnapshot(ref2, manifest2, "add"),
        )
    }

    // ------------------------------------------------------------------
    // 3. pack_call forbidden / unknown / malformed arguments
    // ------------------------------------------------------------------

    @Test
    fun packCallRejectsForbiddenUnknownAndMalformedArgumentsBeforeManager() = runBlocking {
        val manager = RecordingRuntimeManager()
        var prepared = 0
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { prepared++ },
        )

        val badArgs = mutableListOf<JsonObject?>()
        badArgs += null
        badArgs += buildJsonObject { }
        badArgs += buildJsonObject { put("id", "demo.pack") }
        badArgs += buildJsonObject { put("command", "add") }
        badArgs += buildJsonObject { put("id", 1); put("command", "add") }
        badArgs += buildJsonObject { put("id", JsonNull); put("command", "add") }
        badArgs += buildJsonObject { put("id", ""); put("command", "add") }
        badArgs += buildJsonObject { put("id", " "); put("command", "add") }
        badArgs += buildJsonObject { put("id", "Bad Id"); put("command", "add") }
        badArgs += buildJsonObject { put("id", "a".repeat(65)); put("command", "add") }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", 1) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "") }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "Bad Name") }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add_") }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("argJson", 1) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("argJson", true) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("argJson", JsonNull) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", "1000") }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", 1.5) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", true) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", JsonNull) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", 0) }
        badArgs += buildJsonObject { put("id", "demo.pack"); put("command", "add"); put("timeoutMs", -5) }
        val forbiddenKeys = listOf(
            "sourceKey",
            "url",
            "proxy",
            "network",
            "caller",
            "component",
            "path",
            "isWrite",
            "readOnly",
            "extra",
            "result",
        )
        forbiddenKeys.forEach { key ->
            listOf<kotlinx.serialization.json.JsonElement>(
                JsonPrimitive("x"),
                JsonPrimitive(true),
                buildJsonObject { },
            ).forEach { value ->
                badArgs += buildJsonObject {
                    put("id", "demo.pack")
                    put("command", "add")
                    put(key, value)
                }
            }
        }
        badArgs.forEachIndexed { index, args ->
            val result = bridge.invokeCommand(args, "session-1")
            assertEquals("case $index: $args", "INVALID_REQUEST", codeOf(result))
            assertTrue(result.isError == true)
            val payload = result.structuredContent!!
            assertEquals(setOf("code", "data", "message", "isError"), payload.keys)
            assertTrue(payload.getValue("message").jsonPrimitive.content.isNotBlank())
            val data = dataOf(result)
            assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
            assertEquals("INVALID_REQUEST", data.getValue("reason").jsonPrimitive.content)
            assertTrue(data.getValue("guidance") is JsonNull)
        }
        assertTrue("validation must not touch the manager", manager.runtimeCalls.isEmpty())
        assertTrue(manager.legacyInvocationCalls.isEmpty())
        assertEquals("validation must not prepare authorization", 0, prepared)

        // A throwing manager provider maps to INTERNAL with the new envelope
        // and never fabricates a manager requestId.
        val failingBridge = PackCommandBridge(
            managerProvider = { throw IllegalStateException("manager down") },
            prepareAuthorization = { },
        )
        val failure = failingBridge.invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("INTERNAL", codeOf(failure))
        assertEquals(setOf("code", "data", "message", "isError"), failure.structuredContent!!.keys)
        assertEquals("INTERNAL", dataOf(failure).getValue("reason").jsonPrimitive.content)
    }

    // ------------------------------------------------------------------
    // 4. Strict argJson + timeout policy boundaries
    // ------------------------------------------------------------------

    @Test
    fun packCallArgJsonStrictBoundariesAndTimeoutPolicy() = runBlocking {
        val manager = RecordingRuntimeManager()
        val bridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        fun args(
            argJson: String? = null,
            timeoutMs: Number? = null,
        ): JsonObject = buildJsonObject {
            put("id", "demo.pack")
            put("command", "add")
            if (argJson != null) put("argJson", argJson)
            if (timeoutMs != null) put("timeoutMs", timeoutMs)
        }

        val validArgCases = listOf(
            null to "",
            "" to "",
            " \t\n " to "",
            "123" to "123",
            "-0.5e2" to "-0.5e2",
            "true" to "true",
            "false" to "false",
            "null" to "null",
            "\"text\"" to "\"text\"",
            "[1,{\"a\":\"b\"}]" to "[1,{\"a\":\"b\"}]",
            "{\"x\":1}" to "{\"x\":1}",
        )
        validArgCases.forEachIndexed { index, (raw, expected) ->
            val before = manager.runtimeCalls.size
            val result = bridge.invokeCommand(args(argJson = raw), "session-cx")
            assertEquals("valid arg case $index", "OK", codeOf(result))
            assertEquals(before + 1, manager.runtimeCalls.size)
            val call = manager.runtimeCalls.last()
            assertSame(PackRuntimeNetwork.Direct, call.network)
            assertEquals(expected, call.invocation.argJson)
            assertEquals(PackEntryPoint.McpCommand("add"), call.invocation.entry)
            assertEquals(PackCaller.Mcp("session-cx"), call.invocation.caller)
            assertEquals(validInfoRef(), call.invocation.expectedRef)
        }

        val invalidArgCases = listOf(
            "{bad",
            "{",
            "not-json",
            "foo",
            "{\"a\":foo}",
            "[bare]",
            "NaN",
            "Infinity",
            "\"unterminated",
            "{'a':1}",
        )
        invalidArgCases.forEachIndexed { index, raw ->
            val before = manager.runtimeCalls.size
            val result = bridge.invokeCommand(args(argJson = raw), "session-cx")
            assertEquals("invalid arg case $index: $raw", "INVALID_REQUEST", codeOf(result))
            assertEquals(before, manager.runtimeCalls.size)
            assertEquals("INVALID_REQUEST", dataOf(result).getValue("reason").jsonPrimitive.content)
        }

        // Size and nesting boundaries.
        val maxChars = "\"" + "a".repeat(1_048_574) + "\""
        assertEquals(1_048_576, maxChars.length)
        assertEquals("OK", codeOf(bridge.invokeCommand(args(argJson = maxChars), "s")))
        val overChars = "\"" + "a".repeat(1_048_575) + "\""
        assertEquals(1_048_577, overChars.length)
        assertEquals("INVALID_REQUEST", codeOf(bridge.invokeCommand(args(argJson = overChars), "s")))
        val overBytes = "\"" + "汉".repeat(350_000) + "\""
        assertTrue(overBytes.length < 1_048_576)
        assertTrue(overBytes.toByteArray(Charsets.UTF_8).size > 1_048_576)
        assertEquals("INVALID_REQUEST", codeOf(bridge.invokeCommand(args(argJson = overBytes), "s")))
        val depth64 = "[".repeat(64) + "0" + "]".repeat(64)
        assertEquals("OK", codeOf(bridge.invokeCommand(args(argJson = depth64), "s")))
        val depth65 = "[".repeat(65) + "0" + "]".repeat(65)
        assertEquals("INVALID_REQUEST", codeOf(bridge.invokeCommand(args(argJson = depth65), "s")))
        val bracketsInString = "{\"s\":\"" + "[".repeat(100) + "\"}"
        assertEquals("OK", codeOf(bridge.invokeCommand(args(argJson = bracketsInString), "s")))

        // Timeout: omitted -> 10000; positive values kept; capped at 30000.
        val timeoutCases: List<Pair<Number?, Long>> = listOf(
            null to 10_000L,
            1 to 1L,
            1_500 to 1_500L,
            10_000 to 10_000L,
            29_999 to 29_999L,
            30_000 to 30_000L,
            30_001 to 30_000L,
            Int.MAX_VALUE to 30_000L,
            Long.MAX_VALUE to 30_000L,
        )
        timeoutCases.forEach { (requested, expected) ->
            val result = bridge.invokeCommand(args(timeoutMs = requested), "s")
            assertEquals("requested=$requested", "OK", codeOf(result))
            assertEquals("requested=$requested", expected, manager.runtimeCalls.last().invocation.timeoutMs)
        }
    }

    // ------------------------------------------------------------------
    // 5. Pre-admission and manager error projection matrix
    // ------------------------------------------------------------------

    @Test
    fun packCallPreAdmissionAndManagerErrorProjectionMatrix() = runBlocking {
        val validInfo = PackFixtures.info()
        val bridge = PackCommandBridge(
            managerProvider = { RecordingRuntimeManager(emptyList()) },
            prepareAuthorization = { },
        )
        // Uninstalled pack: pre-admission schema failure, never a fake requestId.
        val missing = bridge.invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("PACK_NOT_FOUND", codeOf(missing))
        assertFalse(missing.structuredContent!!.containsKey("requestId"))
        assertEquals(setOf("code", "data", "message", "isError"), missing.structuredContent!!.keys)
        assertEquals("PACK_NOT_FOUND", dataOf(missing).getValue("reason").jsonPrimitive.content)

        // Manager PackResult failures keep the 6-key projection.
        val manager = RecordingRuntimeManager()
        val errorBridge = PackCommandBridge(
            managerProvider = { manager },
            prepareAuthorization = { },
        )
        val codes = listOf(
            PackErrorCode.COMMAND_NOT_FOUND,
            PackErrorCode.PERMISSION_DENIED,
            PackErrorCode.PACK_DISABLED,
            PackErrorCode.NEEDS_RESTART,
            PackErrorCode.TIMEOUT,
            PackErrorCode.CANCELLED,
            PackErrorCode.COMPONENT_MISSING,
            PackErrorCode.INVALID_REQUEST,
        )
        codes.forEach { code ->
            manager.resultFactory = {
                PackResult.failure("mgr-req-7", PackDiagnostic(code, "failure ${code.wire}"), 9L)
            }
            val result = errorBridge.invokeCommand(
                buildJsonObject { put("id", "demo.pack"); put("command", "add") },
                "session-1",
            )
            val payload = result.structuredContent!!
            assertEquals(code.wire, payload.getValue("code").jsonPrimitive.content)
            assertTrue(payload.getValue("isError").jsonPrimitive.content.toBoolean())
            assertEquals(JsonNull, payload.getValue("data"))
            assertEquals("failure ${code.wire}", payload.getValue("message").jsonPrimitive.content)
            assertEquals("mgr-req-7", payload.getValue("requestId").jsonPrimitive.content)
            assertEquals(9L, payload.getValue("elapsedMs").jsonPrimitive.content.toLong())
            assertEquals(
                setOf("code", "data", "message", "isError", "requestId", "elapsedMs"),
                payload.keys,
            )
        }

        // FakePackManager mirrors real manager admission for disabled/needs-restart/uninstalled.
        val disabledInfo = validInfo.copy(state = PackState.DISABLED)
        val disabledManager = FakePackManager(listOf(disabledInfo))
        val disabledResult = PackCommandBridge(
            managerProvider = { disabledManager },
            prepareAuthorization = { },
        ).invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("PACK_DISABLED", codeOf(disabledResult))
        assertTrue(disabledResult.structuredContent!!.containsKey("requestId"))

        val restartInfo = validInfo.copy(state = PackState.NEEDS_RESTART)
        val restartManager = FakePackManager(listOf(restartInfo))
        val restartResult = PackCommandBridge(
            managerProvider = { restartManager },
            prepareAuthorization = { },
        ).invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("NEEDS_RESTART", codeOf(restartResult))
        assertTrue(restartResult.structuredContent!!.containsKey("requestId"))

        val uninstalledManager = FakePackManager(listOf(validInfo))
        runBlocking { uninstalledManager.uninstall(validInfo.ref.id) }
        val uninstalledResult = PackCommandBridge(
            managerProvider = { uninstalledManager },
            prepareAuthorization = { },
        ).invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("PACK_NOT_FOUND", codeOf(uninstalledResult))
        assertFalse(uninstalledResult.structuredContent!!.containsKey("requestId"))

        // Stale ref / upgrade race: the manager rejects after the bridge snapshots info.ref.
        val upgradingManager = UpgradingManager(validInfo)
        val staleResult = PackCommandBridge(
            managerProvider = { upgradingManager },
            prepareAuthorization = { },
        ).invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("INVALID_REQUEST", codeOf(staleResult))
        assertTrue(staleResult.structuredContent!!.containsKey("requestId"))

        // Thrown PackException maps to the new failure envelope without requestId.
        manager.resultFactory = {
            throw PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "io broke"))
        }
        val thrown = errorBridge.invokeCommand(
            buildJsonObject { put("id", "demo.pack"); put("command", "add") },
            "session-1",
        )
        assertEquals("IO_FAILED", codeOf(thrown))
        assertEquals(setOf("code", "data", "message", "isError"), thrown.structuredContent!!.keys)
        assertEquals("IO_FAILED", dataOf(thrown).getValue("reason").jsonPrimitive.content)

        // HostPackManager forwards Direct to a delegate without PackRuntimeInvoker
        // and rejects Proxy explicitly instead of falling back to Direct.
        val toolStore = PackToolPermissionStore(File(temp.newFolder("host-fwd"), "tool-permissions.json"))
        val plainDelegate = FakePackManager(listOf(validInfo))
        val host = HostPackManager(plainDelegate, toolStore)
        val directCall = PackRuntimeInvocation(
            PackInvocation(
                expectedRef = validInfo.ref,
                entry = PackEntryPoint.McpCommand("add"),
                argJson = "{}",
                caller = PackCaller.Mcp("session-fwd"),
            ),
            PackRuntimeNetwork.Direct,
        )
        assertEquals("OK", host.invokeRuntimeBlocking(directCall).code)
        assertEquals(PackEntryPoint.McpCommand("add"), plainDelegate.lastBlockingInvocation!!.entry)
        val proxyCall = PackRuntimeInvocation(
            directCall.invocation,
            PackRuntimeNetwork.Proxy(FakeProxyTransport()),
        )
        val failure = assertThrows(PackException::class.java) {
            host.invokeRuntimeBlocking(proxyCall)
        }
        assertEquals(PackErrorCode.PROXY_UNAVAILABLE, failure.diagnostic.code)
    }

    // ------------------------------------------------------------------
    // 6. Real HostPackManager chain + queued revocation not executed
    // ------------------------------------------------------------------

    @Test
    fun packCallThroughRealHostChainAndQueuedRevocationDoesNotExecute() = runBlocking {
        val dir = temp.newFolder("real-chain-cx")
        val packsRoot = File(dir, "packs")
        val hostDir = File(packsRoot, ".host")
        val toolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(File(hostDir, "command-grants.json"))
        val authority = HostPackCommandAuthority(commandStore, toolStore)
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        val provider = ChainProvider(calls)
        val environment = ChainEnvironment(
            packsRoot = packsRoot,
            providers = mapOf(ComponentKind.JS to provider),
            authority = authority,
        )
        val packRegistry = PackRegistry()
        val manager = DefaultPackManager(
            environment,
            packRegistry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 6_000,
                hardTimeoutMs = 6_000,
                closeTimeoutMs = 500,
            ),
            dynamicWriteToolGrant = { ref, manifest, tool ->
                toolStore.isWriteToolEnabled(ref, manifest, tool)
            },
        )
        val host = HostPackManager(manager, toolStore, commandStore)
        val bridge = PackCommandBridge(
            managerProvider = { host },
            prepareAuthorization = {
                commandStore.ensureLoaded()
                toolStore.ensureLoaded()
            },
        )
        try {
            val id = PackId.require("cx-real-chain")
            val manifestJson = packManifestJson(
                id = id.value,
                commands = """
                    [
                      {"name":"search","component":"main","source":true},
                      {"name":"internal","component":"main"}
                    ]
                """.trimIndent(),
                mcpTools = """[{"name":"search_read","command":"search","write":false}]""",
            )
            val preview = manager.prepareImport(
                ByteArrayInputStream(packZip(manifestJson)),
                PackImportHint(fileName = "chain.zip"),
            )
            val info = manager.commitImport(
                preview.token,
                PackGrant(
                    permissionHash = preview.permissionHash,
                    toolPermissions = mapOf("search_read" to true),
                ),
            )
            assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "search", true))
            assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "internal", true))

            val ok = bridge.invokeCommand(args(id.value, "search", "{\"q\":1}"), "session-e2e")
            assertEquals("OK", codeOf(ok))
            val okPayload = ok.structuredContent!!
            assertTrue(okPayload.getValue("requestId").jsonPrimitive.content.isNotBlank())
            assertEquals(1, provider.loadCount.get())
            assertEquals("search" to "{\"q\":1}", calls.single())
            assertTrue(calls.isNotEmpty())

            // Queued revocation through the real chain: the first (running) call
            // completes; the queued call is cancelled at worker-start re-check.
            provider.blockedCommand = "search"
            val first = AtomicReference<CallToolResult>()
            val second = AtomicReference<CallToolResult>()
            val firstError = AtomicReference<Throwable?>()
            val secondError = AtomicReference<Throwable?>()
            val firstThread = Thread {
                try {
                    first.set(runBlocking {
                        bridge.invokeCommand(args(id.value, "search", "{}"), "session-e2e")
                    })
                } catch (t: Throwable) {
                    firstError.set(t)
                }
            }
            val secondThread = Thread {
                try {
                    second.set(runBlocking {
                        bridge.invokeCommand(args(id.value, "internal", "{}"), "session-e2e")
                    })
                } catch (t: Throwable) {
                    secondError.set(t)
                }
            }
            firstThread.start()
            assertTrue("first call must enter the worker", provider.blockEntered.await(3, TimeUnit.SECONDS))
            secondThread.start()
            awaitQueueDepth(manager, id, 1)
            assertTrue(commandStore.setCommandEnabled(info.ref, info.manifest, "internal", false))
            assertFalse(commandStore.isCommandGrantedSnapshot(info.ref, info.manifest, "internal"))
            provider.blockRelease.countDown()
            firstThread.join(5_000)
            secondThread.join(5_000)

            assertEquals(null, firstError.get())
            assertEquals(null, secondError.get())
            assertEquals("OK", codeOf(first.get()))
            val cancelled = second.get()
            assertEquals("CANCELLED", codeOf(cancelled))
            assertTrue(
                cancelled.structuredContent!!.getValue("message").jsonPrimitive.content
                    .contains("authorization revoked"),
            )
            assertEquals(
                "revoked queued call must not execute",
                listOf("search", "search"),
                calls.map { it.first },
            )
        } finally {
            provider.blockRelease.countDown()
            runCatching { manager.close() }
            runCatching { packRegistry.close() }
        }
    }

    // ------------------------------------------------------------------
    // 7. SourceA proxy -> SourceB proxy -> MCP Direct isolation
    // ------------------------------------------------------------------

    @Test
    fun sourceAProxyToSourceBProxyToMcpDirectIsolation() {
        val root = temp.newFolder("proxy-isolation")
        val runtimeManager = SourceAwareRuntimeManager(listOf(PackFixtures.info()))
        installHostManager(root, runtimeManager)
        val sourceA = HeaderProbeSource(
            sourceUrl = "https://a.example.com/book",
            proxy = "http://127.0.0.1:7901",
        )
        val sourceB = HeaderProbeSource(
            sourceUrl = "https://b.example.com/book",
            proxy = "http://127.0.0.1:7902",
        )

        val a1 = PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{}", sourceA)
        assertEquals("{\"ok\":true}", a1)
        assertEquals(1, sourceA.headerMapCalls)
        val proxyA1 = runtimeManager.runtimeCalls.single().network
        assertTrue(proxyA1 is PackRuntimeNetwork.Proxy)
        assertEquals(
            "http://127.0.0.1:7901",
            (proxyA1 as PackRuntimeNetwork.Proxy).transport.endpoint.toString(),
        )

        val b1 = PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{}", sourceB)
        assertEquals("{\"ok\":true}", b1)
        assertEquals(1, sourceB.headerMapCalls)
        val proxyB = runtimeManager.runtimeCalls.last().network as PackRuntimeNetwork.Proxy
        assertEquals("http://127.0.0.1:7902", proxyB.transport.endpoint.toString())

        // MCP pack_call after two source proxy calls must be Direct and must
        // not evaluate any source headers or reuse the last source proxy.
        val bridge = PackCommandBridge(
            managerProvider = { runtimeManager },
            prepareAuthorization = { },
        )
        val mcpResult = runBlocking {
            bridge.invokeCommand(
                buildJsonObject {
                    put("id", "demo.pack")
                    put("command", "add")
                    put("argJson", "{}")
                },
                "session-mcp",
            )
        }
        assertEquals("OK", codeOf(mcpResult))
        val mcpCall = runtimeManager.runtimeCalls.last()
        assertSame("MCP must always be Direct", PackRuntimeNetwork.Direct, mcpCall.network)
        assertEquals(PackEntryPoint.McpCommand("add"), mcpCall.invocation.entry)
        assertEquals(PackCaller.Mcp("session-mcp"), mcpCall.invocation.caller)
        assertEquals("MCP must not evaluate source headers", 1, sourceA.headerMapCalls)
        assertEquals("MCP must not evaluate source headers", 1, sourceB.headerMapCalls)

        // SourceA again still resolves its own proxy (no last-source leakage).
        val a2 = PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{}", sourceA)
        assertEquals("{\"ok\":true}", a2)
        assertEquals(2, sourceA.headerMapCalls)
        val proxyA2 = runtimeManager.runtimeCalls.last().network as PackRuntimeNetwork.Proxy
        assertEquals("http://127.0.0.1:7901", proxyA2.transport.endpoint.toString())

        // An explicit Direct snapshot bypasses header evaluation entirely.
        val explicitDirect = PackSourceBridge.engineCallBlocking(
            "demo.pack",
            "source_echo",
            "{}",
            sourceB,
            network = PackRuntimeNetwork.Direct,
        )
        assertEquals("{\"ok\":true}", explicitDirect)
        assertEquals(1, sourceB.headerMapCalls)
        assertSame(PackRuntimeNetwork.Direct, runtimeManager.runtimeCalls.last().network)
    }

    // ------------------------------------------------------------------
    // 8. Legacy engineCall and dynamic demo_add unchanged
    // ------------------------------------------------------------------

    @Test
    fun legacyEngineCallAndDynamicDemoAddRemainUnchanged() = runBlocking {
        val root = temp.newFolder("legacy-cx")
        val runtimeManager = SourceAwareRuntimeManager(listOf(PackFixtures.info()))
        installHostManager(root, runtimeManager)
        val source = HeaderProbeSource(sourceUrl = "https://source.example.com/book", proxy = null)

        // Legacy engineCall: source-exported command runs with Source callers.
        val result = PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "{\"a\":1}", source)
        assertEquals("{\"ok\":true}", result)
        val invocation = runtimeManager.runtimeCalls.single().invocation
        assertEquals(PackEntryPoint.SourceCommand("source_echo"), invocation.entry)
        assertTrue(invocation.caller is PackCaller.Source)
        assertSame(PackRuntimeNetwork.Direct, runtimeManager.runtimeCalls.single().network)
        assertEquals("{\"a\":1}", invocation.argJson)
        assertEquals(0, source.headerMapCalls)

        // Non-exported command / bad pack / bare-identifier arg keep rejecting.
        val notExported = assertThrows(IllegalStateException::class.java) {
            PackSourceBridge.engineCallBlocking("demo.pack", "add", "{}", source)
        }
        assertTrue(notExported.message!!.contains("PERMISSION_DENIED"))
        val missingPack = assertThrows(IllegalStateException::class.java) {
            PackSourceBridge.engineCallBlocking("missing.pack", "source_echo", "{}", source)
        }
        assertTrue(missingPack.message!!.contains("PACK_NOT_FOUND"))
        val badArg = assertThrows(IllegalArgumentException::class.java) {
            PackSourceBridge.engineCallBlocking("demo.pack", "source_echo", "bare-ident", source)
        }
        assertTrue(badArg.message!!.contains("engineCall"))
        assertEquals(1, runtimeManager.runtimeCalls.size)

        // Dynamic demo_add path: unchanged legacy McpTool entry + isWrite grant.
        val server = Server(
            serverInfo = Implementation(name = "legacy-cx", version = "1"),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = true),
                    resources = ServerCapabilities.Resources(),
                    logging = ServerCapabilities.Logging,
                ),
            ),
        )
        val permissions = PackToolPermissionStore(File(root, "legacy-tool-permissions.json"))
        val fakeManager = FakePackManager(listOf(PackFixtures.info()))
        val bridge = PackMcpBridge(server, { fakeManager }, permissions)
        try {
            val registration = PackRegistration(PackFixtures.ref(), PackFixtures.manifest())
            val spec = registration.manifest.mcpTools.single()
            val toolResult = bridge.invoke(registration, spec, "{\"value\":\"hello\"}", "client-1")
            assertFalse(toolResult.isError == true)
            assertEquals("OK", toolResult.structuredContent!!.getValue("code").jsonPrimitive.content)
            val legacyInvocation = fakeManager.lastInvocation!!
            assertEquals(PackEntryPoint.McpTool("demo_add"), legacyInvocation.entry)
            assertEquals(PackCaller.Mcp("client-1"), legacyInvocation.caller)
            assertEquals(PackFixtures.ref(), legacyInvocation.expectedRef)

            // Write tool still requires the dynamic grant.
            val writeRegistration = PackRegistration(
                PackFixtures.ref(),
                PackFixtures.manifest(isWrite = true),
            )
            val writeSpec = writeRegistration.manifest.mcpTools.single()
            val denied = bridge.invoke(writeRegistration, writeSpec, "{}", "client-1")
            assertEquals("PERMISSION_DENIED", denied.structuredContent!!.getValue("code").jsonPrimitive.content)
            assertEquals(
                PackEntryPoint.McpTool("demo_add"),
                fakeManager.lastInvocation!!.entry,
            )
            assertTrue(permissions.setWriteToolEnabled(PackFixtures.ref(), writeRegistration.manifest, "demo_add", true))
            val allowed = bridge.invoke(writeRegistration, writeSpec, "{}", "client-1")
            assertEquals("OK", allowed.structuredContent!!.getValue("code").jsonPrimitive.content)
        } finally {
            runCatching { bridge.close() }
            runCatching { server.close() }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun validInfoRef(): PackRef = PackFixtures.info().ref

    private fun installHostManager(root: File, manager: PackManager) {
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(File(root, "grants-${System.nanoTime()}.json")),
        )
    }

    private fun codeOf(result: CallToolResult): String =
        result.structuredContent!!.getValue("code").jsonPrimitive.content

    private fun dataOf(result: CallToolResult): JsonObject =
        result.structuredContent!!.getValue("data").jsonObject

    private fun args(id: String, command: String, argJson: String? = null): JsonObject =
        buildJsonObject {
            put("id", id)
            put("command", command)
            if (argJson != null) put("argJson", argJson)
        }

    private fun packManifestJson(
        id: String,
        commands: String,
        mcpTools: String,
    ): String = """
        {
          "schemaVersion": 1,
          "id": "$id",
          "name": "Chain CX",
          "version": "1.0.0",
          "versionCode": 1,
          "packLib": ">=1.0.0 <2.0.0",
          "capabilities": ["SOURCE_COMMANDS","MCP_TOOLS"],
          "components": [{"id":"main","type":"js","entry":"main.js"}],
          "commands": $commands,
          "mcpTools": $mcpTools
        }
    """.trimIndent()

    private fun packZip(manifestJson: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifestJson.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(ByteArray(0))
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun awaitQueueDepth(
        manager: DefaultPackManager,
        id: PackId,
        expected: Int,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (manager.readMetrics(id)?.worker?.queueDepth == expected) return
            Thread.sleep(5)
        }
        throw AssertionError("queue depth never reached $expected")
    }

    private class RecordingRuntimeManager(
        initial: List<PackInfo> = listOf(PackFixtures.info()),
    ) : PackManager by FakePackManager(initial), PackRuntimeInvoker {

        val runtimeCalls = CopyOnWriteArrayList<PackRuntimeInvocation>()
        val legacyInvocationCalls = CopyOnWriteArrayList<PackInvocation>()

        var resultFactory: (PackInvocation) -> PackResult = {
            PackResult.ok("req-cx", "{\"actual\":true}", 7L)
        }

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return resultFactory(call.invocation)
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return resultFactory(call.invocation)
        }

        override suspend fun invoke(invocation: PackInvocation): PackResult {
            legacyInvocationCalls += invocation
            return resultFactory(invocation)
        }

        override fun invokeBlocking(invocation: PackInvocation): PackResult {
            legacyInvocationCalls += invocation
            return resultFactory(invocation)
        }
    }

    private class UpgradingManager(
        private val initial: PackInfo,
    ) : PackManager by FakePackManager(listOf(initial)), PackRuntimeInvoker {
        private val upgraded = initial.copy(
            ref = initial.ref.copy(
                revision = RevisionId.require("c".repeat(64)),
                epoch = initial.ref.epoch + 1,
            ),
        )

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult =
            rejectStale(call.invocation)

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult =
            rejectStale(call.invocation)

        private fun rejectStale(invocation: PackInvocation): PackResult {
            return if (invocation.expectedRef != upgraded.ref) {
                PackResult.failure(
                    "upgrade-req",
                    PackDiagnostic(
                        PackErrorCode.INVALID_REQUEST,
                        "stale pack reference; entry belongs to another revision or epoch",
                    ),
                    0L,
                )
            } else {
                PackResult.ok("upgrade-req", "{}", 0L)
            }
        }
    }

    private class SourceAwareRuntimeManager(
        initial: List<PackInfo>,
    ) : PackManager by FakePackManager(initial), PackRuntimeInvoker {
        val runtimeCalls = CopyOnWriteArrayList<PackRuntimeInvocation>()

        override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return PackResult.ok(call.invocation.expectedRef.id.value, "{\"ok\":true}", 1L)
        }

        override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
            runtimeCalls += call
            return PackResult.ok(call.invocation.expectedRef.id.value, "{\"ok\":true}", 1L)
        }
    }

    private class HeaderProbeSource(
        private val sourceUrl: String,
        private val proxy: String?,
    ) : BaseSource by BookSource(
        bookSourceUrl = sourceUrl,
        bookSourceName = "Probe",
    ) {
        override var header: String? = if (proxy == null) null else "@js:{}"

        var headerMapCalls: Int = 0
            private set

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            val headers = hashMapOf("X-Probe" to "applied")
            if (proxy != null) headers["proxy"] = proxy
            return headers
        }

        override fun getKey(): String = sourceUrl
    }

    private class FakeProxyTransport : PackProxyTransport {
        override val cacheKey: PackProxyCacheKey = object : PackProxyCacheKey { }
        override val endpoint: PackProxyEndpoint = PackProxyEndpoint("http", "127.0.0.1", 7890)
        override val proxy: java.net.Proxy = java.net.Proxy.NO_PROXY
        override val socketFactory: javax.net.SocketFactory? = null
        override val dnsLookup: ((String) -> List<java.net.InetAddress>)? = null
        override fun httpAuthorization(
            code: Int,
            hasAuthorization: Boolean,
            consecutiveChallenges: Int,
        ): String? = null

        override fun toString(): String = "FakeProxyTransport(http://127.0.0.1:7890)"
    }

    private class ChainProvider(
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
            return ChainInstance(ref, component.id, calls, this)
        }
    }

    private class ChainInstance(
        override val ref: PackRef,
        override val componentId: String,
        private val calls: MutableList<Pair<String, String>>,
        private val provider: ChainProvider,
    ) : PackInstance {
        @Volatile
        override var closed: Boolean = false
            private set

        override fun invoke(command: String, argJson: String, call: PackCallContext): String {
            call.checkActive()
            if (command == provider.blockedCommand) {
                provider.blockEntered.countDown()
                provider.blockRelease.await(5, TimeUnit.SECONDS)
                call.checkActive()
            }
            calls += command to argJson
            return "{\"command\":\"$command\"}"
        }

        override fun close(): CloseOutcome {
            closed = true
            return CloseOutcome.released()
        }
    }

    private class ChainEnvironment(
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
