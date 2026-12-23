package io.legado.app.web.mcp

import io.legado.app.help.pack.HostPackManager
import io.legado.app.help.pack.PackImportDownloader
import io.legado.app.help.pack.PackJson
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackId
import io.legado.pack.api.PackState
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * End-to-end JVM tests for the three-step MCP import tools over the real
 * [DefaultPackManager] + [HostPackManager] + [PackToolPermissionStore] stack
 * and the real restricted [PackImportDownloader] against a loopback server.
 *
 * No package code is ever loaded: the injected [ImportTestEnvironment] records
 * and returns no runtime provider, so `runtimeProviderCalls == 0` proves
 * prepare/commit stayed metadata-only.
 */
class McpPackImportIntegrationTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var workDir: File
    private lateinit var packsRoot: File
    private lateinit var registry: PackRegistry
    private lateinit var environment: ImportTestEnvironment
    private lateinit var delegate: DefaultPackManager
    private lateinit var permissions: PackToolPermissionStore
    private lateinit var host: HostPackManager
    private lateinit var previewStore: McpImportPreviewStore
    private lateinit var tools: McpPackImportTools
    private lateinit var cacheDir: File
    private var now = 1_000_000L

    @Before
    fun setUp() {
        workDir = temp.newFolder("mcp-pack-import-it")
        packsRoot = File(workDir, "packs")
        registry = PackRegistry()
        environment = ImportTestEnvironment(packsRoot)
        delegate = DefaultPackManager(environment, registry)
        permissions = PackToolPermissionStore(
            File(File(workDir, "host"), "tool-permissions.json")
        )
        host = HostPackManager(delegate, permissions)
        previewStore = McpImportPreviewStore(clock = { now })
        cacheDir = File(workDir, "download-cache")
        tools = McpPackImportTools(
            managerProvider = { host },
            store = previewStore,
            cacheDirProvider = { cacheDir },
            downloaderFactory = { dir, allowLan ->
                PackImportDownloader(cacheDir = dir, allowLanDevelopment = allowLan)
            },
        )
    }

    @After
    fun tearDown() {
        runCatching { delegate.close() }
        runCatching { registry.close() }
        runCatching { workDir.deleteRecursively() }
    }

    private fun stagingDirs(packId: String): List<File> =
        File(packsRoot, "$packId/.staging")
            .listFiles()
            ?.filter { it.isDirectory }
            .orEmpty()

    private fun commitArgsFromPreview(
        previewData: JsonObject,
        confirmTrust: Boolean = false,
        confirmUpgrade: Boolean = false,
        networkOpenApproved: Boolean = false,
        toolPermissions: Map<String, Boolean> = emptyMap(),
        routePermissions: Map<String, Boolean> = emptyMap(),
    ): JsonObject = commitArguments(
        previewId = previewData.str("previewId"),
        contentSha256 = previewData.str("contentSha256"),
        permissionHash = previewData.str("permissionHash"),
        confirmTrust = confirmTrust,
        confirmUpgrade = confirmUpgrade,
        networkOpenApproved = networkOpenApproved,
        toolPermissions = toolPermissions,
        routePermissions = routePermissions,
    )

    @Test
    fun prepareAndCommitThroughRealManagerRegistersMetadataWithoutRunningCode() = runBlocking {
        val body = "globalThis.ran = true;\n"
        val zip = stagePackZip(
            workDir,
            packManifestJson(id = "demo.import"),
            body = body,
            label = "basic",
        )

        val prepared = tools.prepareResult("s1", prepareBytesArguments(zip, fileName = "demo.pack.zip"))
        assertFalse(prepared.isError == true)
        assertEquals("OK", importCode(prepared))
        val pdata = importData(prepared)
        assertTrue(pdata.isNull("pack"))
        val manifestJson = pdata.obj("manifest")
        assertEquals("demo.import", manifestJson.str("id"))
        assertEquals("1.0.0", manifestJson.str("versionName"))
        assertEquals(1L, manifestJson.long("versionCode"))
        assertEquals("js", manifestJson.arr("components").single().jsonObject.str("kind"))
        assertEquals("hello", manifestJson.arr("commands").single().jsonObject.str("name"))
        assertEquals("main", manifestJson.arr("commands").single().jsonObject.str("component"))
        assertTrue(manifestJson.arr("commands").single().jsonObject.bool("sourceExported"))
        val perms = pdata.obj("permissions")
        assertEquals(listOf("SOURCE_COMMANDS"), perms.stringList("capabilities"))
        assertEquals("none", perms.str("network"))
        assertTrue(perms.arr("tools").isEmpty())
        assertTrue(perms.arr("routes").isEmpty())
        assertTrue(pdata.stringList("risks").isEmpty())
        val requires = pdata.obj("requires")
        assertFalse(requires.bool("trustConfirmation"))
        assertFalse(requires.bool("networkOpenApproval"))
        assertFalse(requires.bool("upgradeConfirmation"))
        assertTrue(pdata.bool("enabledOnCommit"))
        val download = pdata.obj("download")
        assertTrue(download.isNull("initialHost"))
        assertTrue(download.isNull("finalHost"))
        assertEquals(zip.size.toString(), download.str("bytes"))
        assertEquals(sha256HexOf(zip), download.str("sha256"))
        assertTrue(pdata.str("contentSha256").matches(Regex("[0-9a-f]{64}")))
        assertTrue(pdata.str("permissionHash").matches(Regex("[0-9a-f]{64}")))

        // prepare: staging only, no metadata/registration, zero package execution, no token leak
        assertTrue(delegate.list().isEmpty())
        assertTrue(registry.snapshot().registrations.isEmpty())
        assertEquals(0, environment.runtimeProviderCalls.get())
        val staged = stagingDirs("demo.import")
        assertEquals(1, staged.size)
        val rawToken = staged.single().name
        assertFalse(prepared.structuredContent.toString().contains(rawToken))
        assertTrue(previewStore.cleanupRedCards().isEmpty())
        assertEquals(1, previewStore.activeCount())

        // commit through HostPackManager over the real DefaultPackManager
        val commit = tools.commitResult("s1", commitArgsFromPreview(pdata))
        assertFalse(commit.isError == true)
        assertEquals("OK", importCode(commit))
        val cdata = importData(commit)
        assertEquals(setOf("schemaVersion", "info", "enabled", "contentSha256"), cdata.keys)
        val liveInfo = delegate.info(PackId.require("demo.import"))
        assertNotNull(liveInfo)
        val info = liveInfo!!
        assertEquals(PackJson.info(info), cdata.obj("info"))
        val infoJson = cdata.obj("info")
        assertEquals("demo.import", infoJson.str("id"))
        assertEquals(pdata.str("contentSha256"), infoJson.str("revision"))
        assertEquals(1L, infoJson.long("epoch"))
        assertEquals("ENABLED", infoJson.str("state"))
        assertEquals("Import Demo", infoJson.str("name"))
        assertEquals("1.0.0", infoJson.str("version"))
        assertEquals(1L, infoJson.long("versionCode"))
        assertTrue(cdata.bool("enabled"))
        assertEquals(pdata.str("contentSha256"), cdata.str("contentSha256"))

        // registration published as metadata; still zero package code execution
        assertEquals(1, delegate.list().size)
        assertEquals(setOf(PackId.require("demo.import")), registry.snapshot().registrations.keys)
        assertEquals(info.ref, registry.snapshot().registrations[info.ref.id]?.ref)
        assertEquals(0, environment.runtimeProviderCalls.get())
        assertEquals(0, stagingDirs("demo.import").size)
        assertEquals(0, previewStore.activeCount())
        assertTrue(previewStore.cleanupRedCards().isEmpty())
        val revisionDir = File(packsRoot, "demo.import/code/${info.ref.revision.value}")
        assertEquals(body, File(revisionDir, "main.js").readText())

        // consumed preview cannot be committed again; the single install stays intact
        val repeat = tools.commitResult("s1", commitArgsFromPreview(pdata))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(repeat))
        assertEquals(1, delegate.list().size)
    }

    @Test
    fun commitSeedsWriteToolOnlyWhenExplicitlyChecked() = runBlocking {
        val extraCommands = """, {"name": "write_cmd", "component": "main"}"""
        val toolFields = """, "mcpTools": [
            {"name": "demo_write", "command": "write_cmd", "description": "demo write", "write": true},
            {"name": "demo_read", "command": "hello", "description": "demo read"}
        ]"""
        val capabilities = """["SOURCE_COMMANDS", "MCP_TOOLS"]"""
        val id = PackId.require("demo.write")
        fun manifest(version: String, versionCode: Long): String = packManifestJson(
            id = "demo.write",
            version = version,
            versionCode = versionCode,
            extraCommandsJson = extraCommands,
            extraFieldsJson = toolFields,
            capabilitiesJson = capabilities,
        )

        val zipV1 = stagePackZip(workDir, manifest("1.0.0", 1L), body = "v1\n", label = "w1")
        val prep1 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV1)))
        val toolsJson = prep1.obj("permissions").arr("tools").map { it.jsonObject }
        assertEquals(listOf("demo_write", "demo_read"), toolsJson.map { it.str("name") })
        assertEquals(listOf(true, false), toolsJson.map { it.bool("isWrite") })
        assertTrue(prep1.stringList("risks").any { it.contains("写工具") })

        // read tool granted, write tool omitted: nothing write-related is seeded
        val commit1 = tools.commitResult(
            "s1",
            commitArgsFromPreview(prep1, toolPermissions = mapOf("demo_read" to true)),
        )
        assertEquals("OK", importCode(commit1))
        val info1 = delegate.info(id)!!
        assertFalse(permissions.isWriteToolEnabled(info1.ref, info1.manifest, "demo_write"))
        assertFalse(permissions.isWriteToolEnabled(info1.ref, info1.manifest, "demo_read"))
        assertTrue(permissions.snapshot().isEmpty())

        // upgrade with explicit demo_write=false: still not granted
        val zipV2 = stagePackZip(workDir, manifest("2.0.0", 2L), body = "v2\n", label = "w2")
        val prep2 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV2)))
        assertTrue(prep2.obj("requires").bool("upgradeConfirmation"))
        val commit2 = tools.commitResult(
            "s1",
            commitArgsFromPreview(
                prep2,
                confirmUpgrade = true,
                toolPermissions = mapOf("demo_read" to true, "demo_write" to false),
            ),
        )
        assertEquals("OK", importCode(commit2))
        val info2 = delegate.info(id)!!
        assertFalse(permissions.isWriteToolEnabled(info2.ref, info2.manifest, "demo_write"))

        // upgrade with explicit demo_write=true: seeded on the new install identity only
        val zipV3 = stagePackZip(workDir, manifest("3.0.0", 3L), body = "v3\n", label = "w3")
        val prep3 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV3)))
        val commit3 = tools.commitResult(
            "s1",
            commitArgsFromPreview(
                prep3,
                confirmUpgrade = true,
                toolPermissions = mapOf("demo_read" to true, "demo_write" to true),
            ),
        )
        assertEquals("OK", importCode(commit3))
        val info3 = delegate.info(id)!!
        assertTrue(permissions.isWriteToolEnabled(info3.ref, info3.manifest, "demo_write"))
        assertFalse(permissions.isWriteToolEnabled(info2.ref, info2.manifest, "demo_write"))
        assertFalse(permissions.isWriteToolEnabled(info1.ref, info1.manifest, "demo_write"))
        assertEquals(1, delegate.list().size)
    }

    @Test
    fun upgradeKeepsPreviousEnabledFlagAndDisabledUpgradeStaysDisabled() = runBlocking {
        val id = PackId.require("demo.upgrade")
        val zipV1 = stagePackZip(workDir, packManifestJson(id = "demo.upgrade"), body = "v1\n", label = "u1")
        val prep1 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV1)))
        assertEquals("OK", importCode(tools.commitResult("s1", commitArgsFromPreview(prep1))))
        val v1 = delegate.info(id)!!
        assertEquals(PackState.ENABLED, v1.state)

        // disable, then upgrade: new install stays disabled and reports the old ref
        val disableResult = host.setEnabled(id, false)
        assertFalse(disableResult.isError)
        val disabledInfo = delegate.info(id)!!
        assertEquals(PackState.DISABLED, disabledInfo.state)

        val zipV2 = stagePackZip(
            workDir,
            packManifestJson(id = "demo.upgrade", version = "2.0.0", versionCode = 2L),
            body = "v2\n",
            label = "u2",
        )
        val prep2 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV2)))
        assertTrue(prep2.obj("requires").bool("upgradeConfirmation"))
        assertFalse(prep2.bool("enabledOnCommit"))
        assertTrue(prep2.stringList("risks").any { it.contains("升级") })
        val oldPack = prep2.obj("pack")
        assertEquals(disabledInfo.ref.id.value, oldPack.str("id"))
        assertEquals(disabledInfo.ref.revision.value, oldPack.str("revision"))
        assertEquals(disabledInfo.ref.epoch.toString(), oldPack.str("epoch"))

        val mismatch = tools.commitResult("s1", commitArgsFromPreview(prep2, confirmUpgrade = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(mismatch))
        assertEquals("IMPORT_UPGRADE_CONFIRMATION_REQUIRED", mismatch.errorReason())
        assertEquals(disabledInfo.ref, delegate.info(id)!!.ref)
        assertEquals("v1\n", File(packsRoot, "demo.upgrade/code/${disabledInfo.ref.revision.value}/main.js").readText())

        val commit2 = tools.commitResult("s1", commitArgsFromPreview(prep2, confirmUpgrade = true))
        assertEquals("OK", importCode(commit2))
        assertFalse(importData(commit2).bool("enabled"))
        val v2 = delegate.info(id)!!
        assertEquals(PackState.DISABLED, v2.state)
        assertEquals("2.0.0", v2.manifest.version)
        assertTrue(v2.ref.epoch > disabledInfo.ref.epoch)
        assertNotEquals(v1.ref.revision, v2.ref.revision)
        assertEquals("v2\n", File(packsRoot, "demo.upgrade/code/${v2.ref.revision.value}/main.js").readText())

        // re-enable, then upgrade: new install stays enabled
        val enableResult = host.setEnabled(id, true)
        assertFalse(enableResult.isError)
        assertEquals(PackState.ENABLED, delegate.info(id)!!.state)
        val zipV3 = stagePackZip(
            workDir,
            packManifestJson(id = "demo.upgrade", version = "3.0.0", versionCode = 3L),
            body = "v3\n",
            label = "u3",
        )
        val prep3 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV3)))
        assertTrue(prep3.bool("enabledOnCommit"))
        val commit3 = tools.commitResult("s1", commitArgsFromPreview(prep3, confirmUpgrade = true))
        assertEquals("OK", importCode(commit3))
        assertTrue(importData(commit3).bool("enabled"))
        assertEquals(PackState.ENABLED, delegate.info(id)!!.state)
    }

    @Test
    fun concurrentUpgradePreservesNewerInstallAndRejectsStalePreview() = runBlocking {
        val id = PackId.require("demo.concurrent")
        val zipV1 = stagePackZip(workDir, packManifestJson(id = "demo.concurrent"), body = "v1\n", label = "k1")
        val prep1 = importData(tools.prepareResult("s1", prepareBytesArguments(zipV1)))
        assertEquals("OK", importCode(tools.commitResult("s1", commitArgsFromPreview(prep1))))
        val v1 = delegate.info(id)!!

        val zipV2 = stagePackZip(
            workDir,
            packManifestJson(id = "demo.concurrent", version = "2.0.0", versionCode = 2L),
            body = "v2\n",
            label = "k2",
        )
        val zipV3 = stagePackZip(
            workDir,
            packManifestJson(id = "demo.concurrent", version = "3.0.0", versionCode = 3L),
            body = "v3\n",
            label = "k3",
        )
        val stalePrep = importData(tools.prepareResult("sA", prepareBytesArguments(zipV2)))
        val freshPrep = importData(tools.prepareResult("sB", prepareBytesArguments(zipV3)))
        assertEquals(2, previewStore.activeCount())

        // a concurrent upgrade commits first
        val freshCommit = tools.commitResult("sB", commitArgsFromPreview(freshPrep, confirmUpgrade = true))
        assertEquals("OK", importCode(freshCommit))
        val v3 = delegate.info(id)!!
        assertEquals(freshPrep.str("contentSha256"), v3.ref.revision.value)
        assertTrue(v3.ref.epoch > v1.ref.epoch)

        // the stale preview's commit is rejected by the manager's base revision/epoch check
        val stale = tools.commitResult("sA", commitArgsFromPreview(stalePrep, confirmUpgrade = true))
        assertTrue(stale.isError == true)
        assertEquals("INVALID_REQUEST", importCode(stale))
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(stale).keys)
        assertEquals("INVALID_REQUEST", stale.errorReason())

        // the newer install is preserved untouched
        val after = delegate.info(id)!!
        assertEquals(v3.ref, after.ref)
        assertEquals("v3\n", File(packsRoot, "demo.concurrent/code/${after.ref.revision.value}/main.js").readText())
        assertEquals(v3.ref, registry.snapshot().registrations[id]?.ref)
        assertEquals(1, delegate.list().size)
        assertFalse(File(packsRoot, "demo.concurrent/code/${stalePrep.str("contentSha256")}").exists())

        // stale preview is consumed and its host staging was cleaned after the failed commit
        assertEquals(
            "IMPORT_PREVIEW_EXPIRED",
            importCode(tools.commitResult("sA", commitArgsFromPreview(stalePrep, confirmUpgrade = true))),
        )
        assertEquals(0, stagingDirs("demo.concurrent").size)
        assertTrue(previewStore.cleanupRedCards().isEmpty())
        assertEquals(0, environment.runtimeProviderCalls.get())
    }

    @Test
    fun nativeOrDexPackRequiresTrustConfirmationBeforeCommit() = runBlocking {
        val dexZip = stagePackZip(
            workDir,
            packManifestJson(
                id = "demo.dex",
                componentJson = """{"id": "main", "type": "dex", "path": "classes.dex", "class": "com.example.Main"}""",
            ),
            body = "// ignored\n",
            extraFiles = mapOf("classes.dex" to byteArrayOf(0x64, 0x65, 0x78, 0x0a)),
            label = "dex",
        )
        val dexPrepared = tools.prepareResult("sDex", prepareBytesArguments(dexZip))
        assertEquals("OK", importCode(dexPrepared))
        val dexData = importData(dexPrepared)
        assertEquals(
            "dex",
            dexData.obj("manifest").arr("components").single().jsonObject.str("kind"),
        )
        assertTrue(dexData.obj("requires").bool("trustConfirmation"))
        assertTrue(dexData.stringList("risks").any { it.contains("DEX") })
        val dexMismatch = tools.commitResult("sDex", commitArgsFromPreview(dexData, confirmTrust = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(dexMismatch))
        assertEquals("IMPORT_TRUST_CONFIRMATION_REQUIRED", dexMismatch.errorReason())
        assertTrue(delegate.list().isEmpty())
        assertEquals(1, stagingDirs("demo.dex").size)

        val dexCommit = tools.commitResult("sDex", commitArgsFromPreview(dexData, confirmTrust = true))
        assertEquals("OK", importCode(dexCommit))
        assertEquals(1, delegate.list().size)
        assertEquals(0, environment.runtimeProviderCalls.get())
        assertEquals(0, stagingDirs("demo.dex").size)

        val nativeZip = stagePackZip(
            workDir,
            packManifestJson(
                id = "demo.native",
                componentJson = """{"id": "main", "type": "native", "path": "libmain.so", "abi": "arm64-v8a"}""",
            ),
            body = "// ignored\n",
            extraFiles = mapOf("libmain.so" to byteArrayOf(0x7f, 0x45, 0x4c, 0x46)),
            label = "native",
        )
        val nativePrepared = tools.prepareResult("sNative", prepareBytesArguments(nativeZip))
        assertEquals("OK", importCode(nativePrepared))
        val nativeData = importData(nativePrepared)
        assertEquals(
            "native",
            nativeData.obj("manifest").arr("components").single().jsonObject.str("kind"),
        )
        assertTrue(nativeData.obj("requires").bool("trustConfirmation"))
        assertTrue(nativeData.stringList("risks").any { it.contains("native") })
        val nativeMismatch = tools.commitResult("sNative", commitArgsFromPreview(nativeData, confirmTrust = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(nativeMismatch))
        val nativeCommit = tools.commitResult("sNative", commitArgsFromPreview(nativeData, confirmTrust = true))
        assertEquals("OK", importCode(nativeCommit))
        assertEquals(2, delegate.list().size)
        assertEquals(0, environment.runtimeProviderCalls.get())
    }

    @Test
    fun openNetworkPackRequiresExplicitApprovalGrant() = runBlocking {
        val zip = stagePackZip(
            workDir,
            packManifestJson(
                id = "demo.open",
                capabilitiesJson = """["SOURCE_COMMANDS", "HTTP"]""",
                networkJson = """{"mode": "open", "reason": "test"}""",
            ),
            body = "// network\n",
            label = "open",
        )
        val prep = importData(tools.prepareResult("sOpen", prepareBytesArguments(zip)))
        assertTrue(prep.obj("requires").bool("networkOpenApproval"))
        assertEquals("open:4:test", prep.obj("permissions").str("network"))
        assertTrue(prep.stringList("risks").any { it.contains("open") })

        val mismatch = tools.commitResult("sOpen", commitArgsFromPreview(prep, networkOpenApproved = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(mismatch))
        assertEquals("IMPORT_NETWORK_OPEN_APPROVAL_REQUIRED", mismatch.errorReason())
        assertTrue(delegate.list().isEmpty())
        assertEquals(1, stagingDirs("demo.open").size)

        val ok = tools.commitResult("sOpen", commitArgsFromPreview(prep, networkOpenApproved = true))
        assertEquals("OK", importCode(ok))
        assertEquals(1, delegate.list().size)
        // the stored grant was accepted only because networkOpenApproved=true was passed through
        val info = delegate.info(PackId.require("demo.open"))!!
        assertEquals(PackState.ENABLED, info.state)
        assertEquals("open:4:test", info.manifest.network.canonical())
        assertEquals(0, environment.runtimeProviderCalls.get())
    }

    @Test(timeout = 15_000)
    fun urlPrepareDownloadsThroughRestrictedDownloaderAndCleansManagedCache() = runBlocking {
        val body = "// url pack\n"
        val zip = stagePackZip(workDir, packManifestJson(id = "demo.url"), body = body, label = "url")
        val server = ImportTestHttpServer(zip)
        try {
            val args = buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "${server.baseUrl}/demo.pack.zip")
                        put("allowLanDevelopment", true)
                    },
                )
                put("allowLanDevelopmentConfirmed", true)
            }
            val prepared = tools.prepareResult("sUrl", args)
            assertEquals("OK", importCode(prepared))
            val pdata = importData(prepared)
            assertEquals(1, server.requestCount.get())
            val download = pdata.obj("download")
            assertEquals("127.0.0.1", download.str("initialHost"))
            assertEquals("127.0.0.1", download.str("finalHost"))
            assertEquals(zip.size.toString(), download.str("bytes"))
            assertEquals(sha256HexOf(zip), download.str("sha256"))
            assertTrue(pdata.stringList("risks").any { it.contains("局域网") })
            assertTrue(delegate.list().isEmpty())
            assertTrue(registry.snapshot().registrations.isEmpty())
            assertEquals(0, environment.runtimeProviderCalls.get())
            // the downloader-managed cache file is removed after prepareImport ended
            assertTrue(cacheDir.listFiles().isNullOrEmpty())
            assertEquals(1, stagingDirs("demo.url").size)

            val commit = tools.commitResult("sUrl", commitArgsFromPreview(pdata))
            assertEquals("OK", importCode(commit))
            val info = delegate.info(PackId.require("demo.url"))!!
            assertEquals(pdata.str("contentSha256"), info.ref.revision.value)
            assertEquals(body, File(packsRoot, "demo.url/code/${info.ref.revision.value}/main.js").readText())
            assertEquals(1, registry.snapshot().registrations.size)
            assertEquals(0, environment.runtimeProviderCalls.get())
            assertEquals(0, stagingDirs("demo.url").size)
            assertEquals(1, server.requestCount.get())
        } finally {
            server.close()
        }
    }

    @Test(timeout = 15_000)
    fun urlPrepareRejectsPublicCleartextAndUnconfirmedLoopbackWithoutRequest() = runBlocking {
        val server = ImportTestHttpServer(byteArrayOf(1, 2, 3))
        try {
            // loopback without LAN confirmation: rejected by the downloader policy before any request
            val unconfirmed = tools.prepareResult(
                "s1",
                prepareUrlArguments("${server.baseUrl}/demo.pack.zip"),
            )
            assertEquals("PERMISSION_DENIED", importCode(unconfirmed))
            assertEquals("PERMISSION_DENIED", unconfirmed.errorReason())
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(unconfirmed).keys)
            assertTrue(unconfirmed.errorGuidance()?.contains("局域网") == true)
            assertEquals(0, server.requestCount.get())

            // allowLanDevelopment=true without confirmed=true: rejected before the downloader
            val missingConfirm = tools.prepareResult(
                "s1",
                prepareUrlArguments("${server.baseUrl}/demo.pack.zip", allowLanDevelopment = true),
            )
            assertEquals("INVALID_REQUEST", importCode(missingConfirm))
            assertEquals("lan-development-confirmation-required", missingConfirm.errorReason())
            assertEquals(0, server.requestCount.get())

            // public cleartext HTTP is rejected even with the LAN flags set
            val publicCleartext = tools.prepareResult(
                "s1",
                prepareUrlArguments(
                    "http://192.0.2.1/demo.pack.zip",
                    allowLanDevelopment = true,
                    confirmed = true,
                ),
            )
            assertEquals("PERMISSION_DENIED", importCode(publicCleartext))
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(publicCleartext).keys)
            assertTrue(publicCleartext.errorGuidance()?.contains("局域网") == true)
            assertEquals(0, server.requestCount.get())
            assertEquals(0, previewStore.activeCount())
            assertTrue(delegate.list().isEmpty())
            assertEquals(0, environment.runtimeProviderCalls.get())
        } finally {
            server.close()
        }
    }
}
