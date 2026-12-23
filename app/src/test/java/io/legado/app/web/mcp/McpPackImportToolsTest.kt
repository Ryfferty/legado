package io.legado.app.web.mcp

import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.config.McpAuthState
import io.legado.app.help.pack.PackImportDownloader
import io.legado.app.help.pack.PackJson
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackManifest
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class McpPackImportToolsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var manager: RecordingImportManager
    private lateinit var store: McpImportPreviewStore
    private lateinit var tools: McpPackImportTools
    private lateinit var cacheDir: File
    private var now = 0L
    private var downloaderFactoryCalls = 0
    private var sessionPresentProvider: (String) -> Boolean = { true }

    @Before
    fun setUp() {
        now = 1_000_000L
        manager = RecordingImportManager()
        store = McpImportPreviewStore(clock = { now })
        cacheDir = File(temp.newFolder(), "download-cache")
        downloaderFactoryCalls = 0
        sessionPresentProvider = { true }
        tools = McpPackImportTools(
            managerProvider = { manager },
            store = store,
            cacheDirProvider = { cacheDir },
            downloaderFactory = { dir, allowLan ->
                downloaderFactoryCalls += 1
                PackImportDownloader(cacheDir = dir, allowLanDevelopment = allowLan)
            },
            sessionPresent = { sessionId -> sessionPresentProvider(sessionId) },
        )
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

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

    private suspend fun assertInvalidPrepare(args: JsonObject?, expectedReason: String? = null) {
        val result = tools.prepareResult("sInvalid", args)
        assertTrue("expected error for $args", result.isError == true)
        assertEquals("INVALID_REQUEST", importCode(result))
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
        assertTrue(result.errorReason().isNotBlank())
        if (expectedReason != null) {
            assertEquals(expectedReason, result.errorReason())
        }
        val message = (result.structuredContent!!["message"] as JsonPrimitive).content
        assertTrue(message.isNotBlank())
    }

    private suspend fun assertInvalidCommit(args: JsonObject?) {
        val result = tools.commitResult("sInvalid", args)
        assertTrue("expected error for $args", result.isError == true)
        assertEquals("INVALID_REQUEST", importCode(result))
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
        val message = (result.structuredContent!!["message"] as JsonPrimitive).content
        assertTrue(message.isNotBlank())
    }

    private suspend fun assertCommitMismatch(
        sessionId: String,
        args: JsonObject,
        expectedReason: String,
    ) {
        val result = tools.commitResult(sessionId, args)
        assertTrue(result.isError == true)
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(result))
        assertEquals(expectedReason, result.errorReason())
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
    }

    private fun JsonObject.plus(key: String, value: JsonElement): JsonObject =
        JsonObject(this + (key to value))

    private fun JsonObject.minusKey(key: String): JsonObject =
        JsonObject(this - key)

    private fun markerMeta(generation: Long): JsonObject = buildJsonObject {
        put(
            McpLayer.REQUEST_AUTH_META_KEY,
            buildJsonObject {
                put("authenticated", true)
                put("tokenGeneration", generation)
            },
        )
    }

    // ------------------------------------------------------------------
    // prepare
    // ------------------------------------------------------------------

    @Test
    fun prepareBytesReportsExactContractWithoutExecutingOrCommitting() = runBlocking {
        val manifest = importTestManifest()
        val bytes = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 1, 2, 3)
        manager.manifestProvider = { _, _, _ -> manifest }
        manager.contentShaProvider = { "c".repeat(64) }

        val result = tools.prepareResult(
            "s1",
            prepareBytesArguments(bytes, fileName = "hello.pack.zip"),
        )
        assertFalse(result.isError == true)
        assertEquals("OK", importCode(result))
        val data = importData(result)
        assertEquals(
            setOf(
                "schemaVersion",
                "previewId",
                "expiresAtEpochMs",
                "pack",
                "manifest",
                "download",
                "contentSha256",
                "permissionHash",
                "permissions",
                "risks",
                "requires",
                "enabledOnCommit",
            ),
            data.keys,
        )
        assertEquals(1L, data.long("schemaVersion"))
        val previewId = data.str("previewId")
        assertTrue(previewId.matches(Regex("[0-9a-f]{48}")))
        assertTrue(previewId.toByteArray(Charsets.UTF_8).size <= 64)
        assertEquals(now + 300_000L, data.long("expiresAtEpochMs"))
        assertTrue(data.isNull("pack"))

        val manifestJson = data.obj("manifest")
        assertEquals(
            setOf("id", "name", "versionName", "versionCode", "components", "commands"),
            manifestJson.keys,
        )
        assertEquals("demo.import", manifestJson.str("id"))
        assertEquals("Import Demo", manifestJson.str("name"))
        assertEquals("1.0.0", manifestJson.str("versionName"))
        assertEquals(1L, manifestJson.long("versionCode"))
        val components = manifestJson.arr("components").map { it.jsonObject }
        assertEquals(1, components.size)
        assertEquals("main", components[0].str("id"))
        assertEquals("js", components[0].str("kind"))
        val commands = manifestJson.arr("commands").map { it.jsonObject }
        assertEquals(2, commands.size)
        assertEquals("echo", commands[0].str("name"))
        assertEquals("main", commands[0].str("component"))
        assertTrue(commands[0].bool("sourceExported"))
        assertEquals("route_echo", commands[1].str("name"))
        assertFalse(commands[1].bool("sourceExported"))

        val download = data.obj("download")
        assertEquals(setOf("initialHost", "finalHost", "bytes", "sha256"), download.keys)
        assertTrue(download.isNull("initialHost"))
        assertTrue(download.isNull("finalHost"))
        assertEquals(bytes.size.toString(), download.str("bytes"))
        assertEquals(sha256HexOf(bytes), download.str("sha256"))
        assertTrue(download.str("sha256").matches(Regex("[0-9a-f]{64}")))

        val preview = manager.prepareCalls.single()
        assertEquals("c".repeat(64), data.str("contentSha256"))
        assertEquals(preview.preview.contentSha256.value, data.str("contentSha256"))
        assertEquals(preview.preview.permissionHash, data.str("permissionHash"))
        assertEquals(manifest.permissions.digest(), data.str("permissionHash"))
        assertTrue(data.str("permissionHash").matches(Regex("[0-9a-f]{64}")))

        val permissions = data.obj("permissions")
        assertEquals(setOf("capabilities", "network", "tools", "routes"), permissions.keys)
        assertEquals(
            listOf("API_ROUTES", "MCP_TOOLS", "SOURCE_COMMANDS"),
            permissions.stringList("capabilities"),
        )
        assertEquals("none", permissions.str("network"))
        val toolsJson = permissions.arr("tools").map { it.jsonObject }
        assertEquals(listOf("demo_read", "demo_write"), toolsJson.map { it.str("name") })
        assertEquals(listOf(false, true), toolsJson.map { it.bool("isWrite") })
        assertEquals(listOf("echo"), permissions.stringList("routes"))

        assertTrue(data.stringList("risks").any { it.contains("写工具") })
        assertEquals(1, data.stringList("risks").size)
        val requires = data.obj("requires")
        assertEquals(
            setOf("trustConfirmation", "networkOpenApproval", "upgradeConfirmation"),
            requires.keys,
        )
        assertFalse(requires.bool("trustConfirmation"))
        assertFalse(requires.bool("networkOpenApproval"))
        assertFalse(requires.bool("upgradeConfirmation"))
        assertTrue(data.bool("enabledOnCommit"))

        // prepare only: no commit/grant/registration, input bytes and hint passed through
        assertEquals(1, manager.prepareCalls.size)
        assertTrue(manager.commitCalls.isEmpty())
        assertTrue(manager.prepareCalls.single().input.contentEquals(bytes))
        assertEquals("hello.pack.zip", preview.hint.fileName)
        assertTrue(manager.infos.isEmpty())
        assertEquals(1, store.activeCount())

        // the raw ImportPreview token is never serialized into any response field
        val token = preview.preview.token
        assertFalse(result.structuredContent.toString().contains(token))
        val text = (result.content.single() as TextContent).text
        assertFalse(text.contains(token))
        assertFalse(preview.preview.toString().isEmpty())
    }

    @Test
    fun prepareRejectsUnknownFieldsWrongTypesAndFileNameViolationsBeforeManager() = runBlocking {
        assertInvalidPrepare(null)
        assertInvalidPrepare(buildJsonObject { })
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", "AAAA")
                        put("extra", 1)
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", "AAAA")
                        put("allowLanDevelopment", true)
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", "AAAA")
                    },
                )
                put("extra", true)
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put("source", JsonPrimitive("bytes"))
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", 1)
                        put("url", "https://example.com/a.zip")
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "file")
                        put("url", "file:///tmp/a.zip")
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", 1)
                        put("base64", "AAAA")
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", 1)
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/a.zip")
                        put("allowLanDevelopment", "true")
                    },
                )
            },
        )
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", "AAAA")
                    },
                )
                put("allowLanDevelopmentConfirmed", "true")
            },
        )
        listOf("", "a/b.zip", "a\\b.zip", "bad\u0001name.zip", "a".repeat(256)).forEach { badName ->
            assertInvalidPrepare(
                buildJsonObject {
                    put(
                        "source",
                        buildJsonObject {
                            put("kind", "bytes")
                            put("fileName", badName)
                            put("base64", "AAAA")
                        },
                    )
                },
            )
        }
        assertTrue(manager.prepareCalls.isEmpty())
        assertTrue(manager.commitCalls.isEmpty())
        assertEquals(0, store.activeCount())
    }

    @Test
    fun prepareBytesEnforcesBase64LengthInvalidEncodingAndDecodedOneMiBLimit() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        val tooLong = buildJsonObject {
            put(
                "source",
                buildJsonObject {
                    put("kind", "bytes")
                    put("fileName", "big.zip")
                    put("base64", "A".repeat(McpPackImportTools.MAX_BASE64_BYTES + 1))
                },
            )
        }
        val tooLongResult = tools.prepareResult("s1", tooLong)
        assertEquals("INVALID_REQUEST", importCode(tooLongResult))
        assertEquals("argument-too-long", tooLongResult.errorReason())

        val invalidEncoding = buildJsonObject {
            put(
                "source",
                buildJsonObject {
                    put("kind", "bytes")
                    put("fileName", "bad.zip")
                    put("base64", "!!!!")
                },
            )
        }
        val invalidResult = tools.prepareResult("s1", invalidEncoding)
        assertEquals("INVALID_REQUEST", importCode(invalidResult))
        assertEquals("invalid-base64", invalidResult.errorReason())
        assertTrue(manager.prepareCalls.isEmpty())

        // exactly 1 MiB decoded passes and reports decimal-string bytes + raw sha256
        val maxBytes = ByteArray(McpPackImportTools.MAX_BYTES_DECODED)
        val maxResult = tools.prepareResult("s1", prepareBytesArguments(maxBytes, fileName = "max.zip"))
        assertEquals("OK", importCode(maxResult))
        val maxDownload = importData(maxResult).obj("download")
        assertEquals("1048576", maxDownload.str("bytes"))
        assertEquals(sha256HexOf(maxBytes), maxDownload.str("sha256"))
        assertEquals(1, manager.prepareCalls.size)

        // 1 MiB + 1 decoded is rejected even though its Base64 length fits the field cap
        val over = ByteArray(McpPackImportTools.MAX_BYTES_DECODED + 1)
        val overBase64 = base64Encode(over)
        assertTrue(overBase64.length <= McpPackImportTools.MAX_BASE64_BYTES)
        val overResult = tools.prepareResult("s2", prepareBytesArguments(over, fileName = "over.zip"))
        assertTrue(overResult.isError == true)
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(overResult))
        assertEquals("BYTES_DECODED_LIMIT_EXCEEDED", overResult.errorReason())
        assertTrue(overResult.errorGuidance()?.contains("url") == true)
        assertEquals(1, manager.prepareCalls.size)
    }

    @Test
    fun prepareUrlRejectsUserinfoOversizedUrlAndUnconfirmedLanBeforeDownloader() = runBlocking {
        assertInvalidPrepare(
            prepareUrlArguments(
                "https://user:pass@example.com/demo.zip",
                allowLanDevelopment = true,
                confirmed = true,
            ),
            expectedReason = "url-userinfo-not-allowed",
        )
        assertInvalidPrepare(
            prepareUrlArguments("https://example.com/" + "a".repeat(McpPackImportTools.MAX_URL_BYTES)),
            expectedReason = "argument-too-long",
        )
        assertInvalidPrepare(
            prepareUrlArguments("http://127.0.0.1:9/demo.zip", allowLanDevelopment = true),
            expectedReason = "lan-development-confirmation-required",
        )
        assertInvalidPrepare(
            prepareUrlArguments(
                "http://127.0.0.1:9/demo.zip",
                allowLanDevelopment = true,
                confirmed = false,
            ),
            expectedReason = "lan-development-confirmation-required",
        )
        assertInvalidPrepare(prepareUrlArguments("file:///data/local/tmp/pack.zip"))
        assertInvalidPrepare(prepareUrlArguments("content://com.example.provider/pack"))
        assertInvalidPrepare(prepareUrlArguments("https://example.com/demo.zip#fragment"))
        assertInvalidPrepare(prepareUrlArguments("https://example.com/demo.zip", sha256 = "xyz"))
        assertInvalidPrepare(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/demo.zip")
                        put("fileName", "not-allowed-here.zip")
                    },
                )
            },
        )
        assertEquals(0, downloaderFactoryCalls)
        assertTrue(manager.prepareCalls.isEmpty())
        assertTrue(store.cleanupRedCards().isEmpty())
    }

    // ------------------------------------------------------------------
    // commit
    // ------------------------------------------------------------------

    @Test
    fun commitMatchesHashesConfirmationsAndBuildsGrantWithoutDefaultWriteTools() = runBlocking {
        val manifest = importTestManifest()
        manager.manifestProvider = { _, _, _ -> manifest }
        manager.contentShaProvider = { "c".repeat(64) }

        val prep = tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(1, 2, 3)))
        assertEquals("OK", importCode(prep))
        val prepData = importData(prep)
        val commit = tools.commitResult(
            "s1",
            commitArgsFromPreview(
                prepData,
                toolPermissions = mapOf("demo_read" to true),
                routePermissions = mapOf("echo" to true),
            ),
        )
        assertFalse(commit.isError == true)
        assertEquals("OK", importCode(commit))
        val data = importData(commit)
        assertEquals(setOf("schemaVersion", "info", "enabled", "contentSha256"), data.keys)
        assertEquals(1L, data.long("schemaVersion"))
        val commitInfo = importInfo(manifest, "c".repeat(64))
        assertEquals(PackJson.info(commitInfo), data.obj("info"))
        assertTrue(data.bool("enabled"))
        assertEquals("c".repeat(64), data.str("contentSha256"))

        val record = manager.commitCalls.single()
        assertEquals(manager.prepareCalls.single().preview.token, record.token)
        assertEquals(prepData.str("permissionHash"), record.grant.permissionHash)
        assertFalse(record.grant.networkOpenApproved)
        assertEquals(mapOf("demo_read" to true), record.grant.toolPermissions)
        assertFalse(record.grant.permitsTool("demo_write"))
        assertTrue(record.grant.permitsTool("demo_read"))
        assertEquals(mapOf("echo" to true), record.grant.routePermissions)
        assertTrue(record.grant.permitsRoute("echo"))
        assertTrue(record.grant.approves(manifest.permissions))

        // write tool explicitly false stays out of the grant
        val prep2 = importData(tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(4, 5, 6))))
        val commit2 = tools.commitResult(
            "s1",
            commitArgsFromPreview(
                prep2,
                confirmUpgrade = true,
                toolPermissions = mapOf("demo_read" to true, "demo_write" to false),
            ),
        )
        assertEquals("OK", importCode(commit2))
        assertEquals(mapOf("demo_read" to true), manager.commitCalls[1].grant.toolPermissions)

        // write tool explicitly checked true is the only way it enters the grant
        val prep3 = importData(tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(7, 8, 9))))
        val commit3 = tools.commitResult(
            "s1",
            commitArgsFromPreview(
                prep3,
                confirmUpgrade = true,
                toolPermissions = mapOf("demo_write" to true),
            ),
        )
        assertEquals("OK", importCode(commit3))
        assertEquals(mapOf("demo_write" to true), manager.commitCalls[2].grant.toolPermissions)
    }

    @Test
    fun commitRejectsMismatchedHashesConfirmationsAndUndeclaredSelections() = runBlocking {
        val manifest = importTestManifest()
        manager.manifestProvider = { _, _, _ -> manifest }
        manager.contentShaProvider = { "c".repeat(64) }

        val prepData = importData(tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(1, 2, 3))))
        val previewId = prepData.str("previewId")
        val contentSha = prepData.str("contentSha256")
        val permHash = prepData.str("permissionHash")
        val validArgs = commitArgsFromPreview(prepData)

        assertInvalidCommit(null)
        assertInvalidCommit(validArgs.plus("extra", JsonPrimitive(true)))
        assertInvalidCommit(validArgs.minusKey("confirmTrust"))
        assertInvalidCommit(validArgs.plus("confirmTrust", JsonPrimitive("true")))
        assertInvalidCommit(validArgs.plus("toolPermissions", JsonPrimitive("bad")))
        assertInvalidCommit(validArgs.plus("toolPermissions", buildJsonObject { put("demo_read", "yes") }))
        assertInvalidCommit(commitArguments(previewId, contentSha.uppercase(), permHash))
        assertInvalidCommit(commitArguments(previewId, contentSha, permHash + "0"))

        assertCommitMismatch("s1", commitArguments(previewId, "d".repeat(64), permHash), "IMPORT_CONTENT_MISMATCH")
        assertCommitMismatch("s1", commitArguments(previewId, contentSha, "e".repeat(64)), "IMPORT_PERMISSION_MISMATCH")
        assertCommitMismatch(
            "s1",
            commitArgsFromPreview(prepData, toolPermissions = mapOf("unknown_tool" to true)),
            "IMPORT_TOOL_SELECTION_MISMATCH",
        )
        assertCommitMismatch(
            "s1",
            commitArgsFromPreview(prepData, routePermissions = mapOf("unknown_route" to true)),
            "IMPORT_ROUTE_SELECTION_MISMATCH",
        )
        assertTrue(manager.commitCalls.isEmpty())
        assertEquals(1, store.activeCount())

        // mismatch keeps the preview retryable (same as manager grant retry semantics)
        val ok = tools.commitResult(
            "s1",
            commitArgsFromPreview(prepData, toolPermissions = mapOf("demo_read" to true)),
        )
        assertEquals("OK", importCode(ok))
        assertEquals(1, manager.commitCalls.size)

        val unknown = tools.commitResult("s1", commitArguments("f".repeat(48), contentSha, permHash))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(unknown))
        assertEquals("IMPORT_PREVIEW_EXPIRED", unknown.errorReason())
    }

    @Test
    fun commitRequiresExplicitTrustOpenNetworkAndUpgradeConfirmations() = runBlocking {
        manager.contentShaProvider = { "c".repeat(64) }

        // DEX components require explicit trust confirmation
        manager.manifestProvider = { _, _, _ -> importDexManifest() }
        val dexPrep = importData(tools.prepareResult("sTrust", prepareBytesArguments(byteArrayOf(1))))
        assertTrue(dexPrep.obj("requires").bool("trustConfirmation"))
        assertTrue(dexPrep.stringList("risks").any { it.contains("DEX") })
        val dexMismatch = tools.commitResult("sTrust", commitArgsFromPreview(dexPrep, confirmTrust = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(dexMismatch))
        assertEquals("IMPORT_TRUST_CONFIRMATION_REQUIRED", dexMismatch.errorReason())
        assertTrue(manager.commitCalls.isEmpty())
        assertEquals(
            "OK",
            importCode(tools.commitResult("sTrust", commitArgsFromPreview(dexPrep, confirmTrust = true))),
        )

        // native components require explicit trust confirmation
        manager.manifestProvider = { _, _, _ -> importNativeManifest() }
        val nativePrep = importData(tools.prepareResult("sNative", prepareBytesArguments(byteArrayOf(2))))
        assertTrue(nativePrep.obj("requires").bool("trustConfirmation"))
        assertTrue(nativePrep.stringList("risks").any { it.contains("native") })
        assertEquals(
            "OK",
            importCode(tools.commitResult("sNative", commitArgsFromPreview(nativePrep, confirmTrust = true))),
        )

        // open network requires explicit approval
        manager.manifestProvider = { _, _, _ -> importOpenNetworkManifest() }
        val openPrep = importData(tools.prepareResult("sOpen", prepareBytesArguments(byteArrayOf(3))))
        assertTrue(openPrep.obj("requires").bool("networkOpenApproval"))
        assertTrue(openPrep.stringList("risks").any { it.contains("open") })
        assertEquals("open:4:test", openPrep.obj("permissions").str("network"))
        val openMismatch = tools.commitResult("sOpen", commitArgsFromPreview(openPrep, networkOpenApproved = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(openMismatch))
        assertEquals("IMPORT_NETWORK_OPEN_APPROVAL_REQUIRED", openMismatch.errorReason())
        assertEquals(
            "OK",
            importCode(tools.commitResult("sOpen", commitArgsFromPreview(openPrep, networkOpenApproved = true))),
        )
        assertTrue(manager.commitCalls.last().grant.networkOpenApproved)

        // upgrade requires explicit confirmation and reports the old ref/predicted enabled flag
        val upgradeManifest = importSimpleManifest(id = "demo.upgrade")
        manager.manifestProvider = { _, _, _ -> upgradeManifest }
        val oldInfo = importInfo(upgradeManifest, "d".repeat(64), epoch = 3L)
        manager.infos[upgradeManifest.id] = oldInfo
        val upPrep = importData(tools.prepareResult("sUpgrade", prepareBytesArguments(byteArrayOf(4))))
        assertTrue(upPrep.obj("requires").bool("upgradeConfirmation"))
        assertTrue(upPrep.stringList("risks").any { it.contains("升级") })
        val oldPack = upPrep.obj("pack")
        assertEquals("demo.upgrade", oldPack.str("id"))
        assertEquals("d".repeat(64), oldPack.str("revision"))
        assertEquals("3", oldPack.str("epoch"))
        assertTrue(upPrep.bool("enabledOnCommit"))
        val upMismatch = tools.commitResult("sUpgrade", commitArgsFromPreview(upPrep, confirmUpgrade = false))
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(upMismatch))
        assertEquals("IMPORT_UPGRADE_CONFIRMATION_REQUIRED", upMismatch.errorReason())
        assertEquals(
            "OK",
            importCode(tools.commitResult("sUpgrade", commitArgsFromPreview(upPrep, confirmUpgrade = true))),
        )
    }

    @Test
    fun commitIsSingleUseSameSessionAndRejectsExpiredForeignAndConcurrentDuplicate() = runBlocking {
        val manifest = importTestManifest()
        manager.manifestProvider = { _, _, _ -> manifest }
        manager.contentShaProvider = { "c".repeat(64) }

        // foreign session gets the same uniform expired error and cannot consume it
        val prepA = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1))))
        val foreign = tools.commitResult("sB", commitArgsFromPreview(prepA))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(foreign))
        assertTrue(manager.commitCalls.isEmpty())
        assertEquals(1, store.activeCount())

        // expiry is measured against the prepare TTL (5 minutes)
        val prepB = importData(tools.prepareResult("sB", prepareBytesArguments(byteArrayOf(2))))
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        val expired = tools.commitResult("sB", commitArgsFromPreview(prepB))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(expired))
        assertEquals(0, store.activeCount())
        assertEquals(2, manager.discardCalls.size)
        assertTrue(manager.commitCalls.isEmpty())

        // concurrent commits: only the atomic claim winner reaches the host manager
        manager.commitEntered = CountDownLatch(1)
        manager.commitRelease = CountDownLatch(1)
        val prepC = importData(tools.prepareResult("sC", prepareBytesArguments(byteArrayOf(3))))
        val argsC = commitArgsFromPreview(prepC)
        val first = async(Dispatchers.Default) { tools.commitResult("sC", argsC) }
        assertTrue(manager.commitEntered!!.await(5, TimeUnit.SECONDS))
        val second = tools.commitResult("sC", argsC)
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(second))
        manager.commitRelease!!.countDown()
        val firstResult = first.await()
        assertEquals("OK", importCode(firstResult))
        manager.commitEntered = null
        manager.commitRelease = null
        assertEquals(1, manager.commitCalls.size)

        // consumed preview cannot be committed again
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(tools.commitResult("sC", argsC)))

        // discarded preview cannot be committed
        val prepD = importData(tools.prepareResult("sD", prepareBytesArguments(byteArrayOf(4))))
        val discarded = tools.discardResult("sD", discardArguments(prepD.str("previewId")))
        assertEquals("OK", importCode(discarded))
        assertTrue(importData(discarded).bool("discarded"))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(tools.commitResult("sD", commitArgsFromPreview(prepD))))

        // exact expiresAt boundary counts as expired
        val prepE = importData(tools.prepareResult("sE", prepareBytesArguments(byteArrayOf(5))))
        assertEquals(now + McpImportPreviewStore.DEFAULT_TTL_MS, prepE.long("expiresAtEpochMs"))
        now = prepE.long("expiresAtEpochMs")
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(tools.commitResult("sE", commitArgsFromPreview(prepE))))
        assertEquals(1, manager.commitCalls.size)

        // a failed host commit releases the preview and asks the host to drop its staging
        val prepF = importData(tools.prepareResult("sF", prepareBytesArguments(byteArrayOf(6))))
        val tokenF = manager.prepareCalls.last().preview.token
        manager.commitFailure = PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "commit failed"))
        val failedCommit = tools.commitResult("sF", commitArgsFromPreview(prepF, confirmUpgrade = true))
        assertEquals("IO_FAILED", importCode(failedCommit))
        assertTrue(manager.discardCalls.contains(tokenF))
        assertEquals(0, store.activeCount())
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(tools.commitResult("sF", commitArgsFromPreview(prepF, confirmUpgrade = true))))
        manager.commitFailure = null
        assertEquals(2, manager.commitCalls.size)
    }

    // ------------------------------------------------------------------
    // discard
    // ------------------------------------------------------------------

    @Test
    fun discardIsIdempotentPerSessionAndRejectsForeignExpiredAndUnknown() = runBlocking {
        val manifest = importTestManifest()
        manager.manifestProvider = { _, _, _ -> manifest }
        manager.contentShaProvider = { "c".repeat(64) }
        val installedManifest = importSimpleManifest(id = "installed.pack")
        val installed = importInfo(installedManifest, "d".repeat(64), epoch = 5L)
        manager.infos[installed.ref.id] = installed

        val prep = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1))))
        val previewId = prep.str("previewId")
        val token = manager.prepareCalls.single().preview.token

        val foreign = tools.discardResult("sB", discardArguments(previewId))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(foreign))
        assertEquals("IMPORT_PREVIEW_EXPIRED", foreign.errorReason())
        assertTrue(manager.discardCalls.isEmpty())
        assertEquals(1, store.activeCount())

        val discarded = tools.discardResult("sA", discardArguments(previewId))
        assertFalse(discarded.isError == true)
        assertEquals("OK", importCode(discarded))
        val data = importData(discarded)
        assertEquals(setOf("schemaVersion", "previewId", "discarded"), data.keys)
        assertEquals(previewId, data.str("previewId"))
        assertTrue(data.bool("discarded"))
        assertEquals(listOf(token), manager.discardCalls)
        assertEquals(0, store.activeCount())

        // repeated discard by the same session is idempotent false without a second host call
        val repeat = tools.discardResult("sA", discardArguments(previewId))
        assertEquals("OK", importCode(repeat))
        assertFalse(importData(repeat).bool("discarded"))
        assertEquals(1, manager.discardCalls.size)
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(tools.discardResult("sB", discardArguments(previewId))))

        // unknown preview ids are expired, never idempotent success
        assertEquals(
            "IMPORT_PREVIEW_EXPIRED",
            importCode(tools.discardResult("sA", discardArguments("0".repeat(48)))),
        )
        assertEquals(
            "IMPORT_PREVIEW_EXPIRED",
            importCode(tools.discardResult("sZ", discardArguments("0".repeat(48)))),
        )

        // expired preview: same session still gets IMPORT_PREVIEW_EXPIRED after cleanup
        val prep2 = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2))))
        val previewId2 = prep2.str("previewId")
        val token2 = manager.prepareCalls.last().preview.token
        now = prep2.long("expiresAtEpochMs")
        val expired = tools.discardResult("sA", discardArguments(previewId2))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(expired))
        assertEquals(token2, manager.discardCalls.last())
        assertEquals(2, manager.discardCalls.size)
        assertEquals(0, store.activeCount())

        // another session's active preview is never removed by discard
        val prep3 = importData(tools.prepareResult("sC", prepareBytesArguments(byteArrayOf(3))))
        val previewId3 = prep3.str("previewId")
        val token3 = manager.prepareCalls.last().preview.token
        assertEquals(
            "IMPORT_PREVIEW_EXPIRED",
            importCode(tools.discardResult("sA", discardArguments(previewId3))),
        )
        assertFalse(manager.discardCalls.contains(token3))
        assertEquals(1, store.activeCount())

        // installed pack is never touched by discard
        assertEquals(installed, manager.info(installed.ref.id))
        assertTrue(manager.uninstallCalls.isEmpty())

        val own = tools.discardResult("sC", discardArguments(previewId3))
        assertEquals("OK", importCode(own))
        assertTrue(importData(own).bool("discarded"))
    }

    @Test
    fun discardCleanupFailureReturnsIoFailedRedCardAndRecordsFailure() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        val installed = importInfo(importSimpleManifest(id = "installed.pack"), "d".repeat(64))
        manager.infos[installed.ref.id] = installed

        val prep = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1))))
        val previewId = prep.str("previewId")
        val token = manager.prepareCalls.single().preview.token
        manager.discardFailure = PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "staging delete failed"))

        val failed = tools.discardResult("sA", discardArguments(previewId))
        assertTrue(failed.isError == true)
        assertEquals("IO_FAILED", importCode(failed))
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(failed).keys)
        assertEquals("IMPORT_CLEANUP_FAILED", failed.errorReason())
        assertFalse(failed.errorGuidance().isNullOrBlank())
        assertEquals(0, store.activeCount())
        val cards = store.cleanupRedCards()
        assertEquals(1, cards.size)
        assertEquals(previewId, cards.single().previewId)
        assertFalse(cards.single().message.contains(token))
        assertEquals(1, manager.discardCalls.size)
        assertEquals(installed, manager.info(installed.ref.id))
        assertTrue(manager.uninstallCalls.isEmpty())

        // repeated discard after a failed cleanup is idempotent false (no second cleanup)
        val repeat = tools.discardResult("sA", discardArguments(previewId))
        assertEquals("OK", importCode(repeat))
        assertFalse(importData(repeat).bool("discarded"))
        assertEquals(1, manager.discardCalls.size)

        // same-session expired preview whose cleanup fails is also an IO_FAILED red card
        val prep2 = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2))))
        val previewId2 = prep2.str("previewId")
        now = prep2.long("expiresAtEpochMs")
        val expiredFailed = tools.discardResult("sA", discardArguments(previewId2))
        assertEquals("IO_FAILED", importCode(expiredFailed))
        assertEquals("IMPORT_CLEANUP_FAILED", expiredFailed.errorReason())
        assertTrue(store.cleanupRedCards().any { it.previewId == previewId2 })
        assertTrue(manager.uninstallCalls.isEmpty())

        // once cleanup recovers, discard succeeds normally
        manager.discardFailure = null
        val prep3 = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(3))))
        val ok = tools.discardResult("sA", discardArguments(prep3.str("previewId")))
        assertEquals("OK", importCode(ok))
        assertTrue(importData(ok).bool("discarded"))
    }

    // ------------------------------------------------------------------
    // preview limits / registry gate / cleanup red cards / session release
    // ------------------------------------------------------------------

    @Test
    fun prepareEnforcesPreviewLimitsPerSessionAndService() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        val p1 = tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(1)))
        val p2 = tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(2)))
        assertEquals("OK", importCode(p1))
        assertEquals("OK", importCode(p2))
        val third = tools.prepareResult("s1", prepareBytesArguments(byteArrayOf(3)))
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(third))
        assertEquals("PREVIEW_SESSION_LIMIT", third.errorReason())
        assertEquals(2, manager.prepareCalls.size)
        assertEquals(2, store.activeCount())

        listOf("s2", "s3", "s4").forEach { session ->
            assertEquals("OK", importCode(tools.prepareResult(session, prepareBytesArguments(byteArrayOf(1)))))
            assertEquals("OK", importCode(tools.prepareResult(session, prepareBytesArguments(byteArrayOf(2)))))
        }
        assertEquals(8, store.activeCount())
        val ninth = tools.prepareResult("s5", prepareBytesArguments(byteArrayOf(1)))
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(ninth))
        assertEquals("PREVIEW_SERVICE_LIMIT", ninth.errorReason())
        assertEquals(8, manager.prepareCalls.size)

        // discarding frees a slot
        val discarded = tools.discardResult("s1", discardArguments(importData(p1).str("previewId")))
        assertEquals("OK", importCode(discarded))
        assertEquals("OK", importCode(tools.prepareResult("s5", prepareBytesArguments(byteArrayOf(1)))))
        assertEquals(9, manager.prepareCalls.size)
        assertEquals(8, store.activeCount())

        // expiry is collected lazily by the next preview operation
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        val afterExpiry = tools.prepareResult("s5", prepareBytesArguments(byteArrayOf(1)))
        assertEquals("OK", importCode(afterExpiry))
        assertEquals(1, store.activeCount())
        assertEquals(9, manager.discardCalls.size)
    }

    @Test
    fun registeredDescriptorsUseControlPolicyAndCentralGateBeforeHandler() = runBlocking {
        val state = McpAuthState(McpAuthSnapshot(required = true, token = "secret", generation = 7L))
        val builtin = McpBuiltinPermissionStore(File(temp.newFolder(), "builtin.json"))
        val host = ImportRecordingToolHost()
        val registry = McpToolRegistry(
            host = host,
            authSnapshotProvider = { state.snapshot() },
            builtinPermissionsProvider = { builtin },
        )
        tools.register(registry)
        assertEquals(
            setOf("pack_import_prepare", "pack_import_commit", "pack_import_discard"),
            host.tools.keys,
        )
        listOf("pack_import_prepare", "pack_import_commit", "pack_import_discard").forEach { name ->
            val descriptor = registry.descriptorFor(name)!!
            assertEquals(McpLayerPolicy.CONTROL, descriptor.policy)
            assertEquals(McpToolOwner.HOST, descriptor.owner)
            assertEquals(false, descriptor.toolAnnotations?.readOnlyHint)
        }
        assertEquals(true, registry.descriptorFor("pack_import_prepare")!!.toolAnnotations?.openWorldHint)

        val server = newImportTestServer()
        try {
            val connection = newImportTestConnection(server)
            manager.manifestProvider = { _, _, _ -> importDexManifest() }
            manager.contentShaProvider = { "c".repeat(64) }
            val bytesArgs = prepareBytesArguments(byteArrayOf(9))

            val locked = invokeHostTool(host, connection, "pack_import_prepare", bytesArgs, null)
            assertEquals("CONTROL_LAYER_LOCKED", importCode(locked))
            assertTrue(manager.prepareCalls.isEmpty())

            val stale = invokeHostTool(host, connection, "pack_import_prepare", bytesArgs, markerMeta(6L))
            assertEquals("CONTROL_LAYER_LOCKED", importCode(stale))
            assertTrue(manager.prepareCalls.isEmpty())

            val badArgs = invokeHostTool(
                host, connection, "pack_import_prepare", buildJsonObject { }, markerMeta(7L)
            )
            assertEquals("INVALID_REQUEST", importCode(badArgs))
            assertTrue(manager.prepareCalls.isEmpty())

            val prepared = invokeHostTool(host, connection, "pack_import_prepare", bytesArgs, markerMeta(7L))
            assertEquals("OK", importCode(prepared))
            val prepData = importData(prepared)
            assertEquals(1, store.sessionActiveCount(connection.sessionId))

            // token presence cannot substitute for the explicit trust confirmation
            val mismatch = invokeHostTool(
                host,
                connection,
                "pack_import_commit",
                commitArgsFromPreview(prepData, confirmTrust = false),
                markerMeta(7L),
            )
            assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(mismatch))
            assertEquals("IMPORT_TRUST_CONFIRMATION_REQUIRED", mismatch.errorReason())
            assertTrue(manager.commitCalls.isEmpty())

            val lockedCommit = invokeHostTool(
                host,
                connection,
                "pack_import_commit",
                commitArgsFromPreview(prepData, confirmTrust = true),
                null,
            )
            assertEquals("CONTROL_LAYER_LOCKED", importCode(lockedCommit))
            assertTrue(manager.commitCalls.isEmpty())

            val committed = invokeHostTool(
                host,
                connection,
                "pack_import_commit",
                commitArgsFromPreview(prepData, confirmTrust = true),
                markerMeta(7L),
            )
            assertEquals("OK", importCode(committed))
            assertEquals(1, manager.commitCalls.size)

            val lockedDiscard = invokeHostTool(
                host, connection, "pack_import_discard", discardArguments("0".repeat(48)), null
            )
            assertEquals("CONTROL_LAYER_LOCKED", importCode(lockedDiscard))

            // protection off: central gate stays locked even with a forged/stale marker
            val offState = McpAuthState(McpAuthSnapshot(required = false, token = "secret", generation = 7L))
            val offHost = ImportRecordingToolHost()
            val offRegistry = McpToolRegistry(
                host = offHost,
                authSnapshotProvider = { offState.snapshot() },
                builtinPermissionsProvider = { builtin },
            )
            tools.register(offRegistry)
            val offConnection = newImportTestConnection(server)
            val offResult = invokeHostTool(
                offHost, offConnection, "pack_import_prepare", bytesArgs, markerMeta(7L)
            )
            assertEquals("CONTROL_LAYER_LOCKED", importCode(offResult))
            assertEquals(1, manager.prepareCalls.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun expiredPreviewCleanupFailuresAreRecordedAsRedCardsAndDoNotHideExpiry() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        // foreign session discard of an expired preview: expiry answer wins, cleanup failure recorded
        val prepA = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1))))
        val tokenA = manager.prepareCalls.last().preview.token
        now = prepA.long("expiresAtEpochMs")
        manager.discardFailure = IOException("boom")
        val foreign = tools.discardResult("sB", discardArguments(prepA.str("previewId")))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(foreign))
        assertEquals(0, store.activeCount())
        assertEquals(listOf(tokenA), manager.discardCalls)
        assertEquals(1, store.cleanupRedCards().size)
        assertEquals(prepA.str("previewId"), store.cleanupRedCards().single().previewId)

        // own-session commit of an expired preview: expiry answer wins, cleanup failure recorded
        val prepB = importData(tools.prepareResult("sC", prepareBytesArguments(byteArrayOf(2))))
        val tokenB = manager.prepareCalls.last().preview.token
        now = prepB.long("expiresAtEpochMs")
        val expiredCommit = tools.commitResult("sC", commitArgsFromPreview(prepB))
        assertEquals("IMPORT_PREVIEW_EXPIRED", importCode(expiredCommit))
        assertTrue(manager.discardCalls.contains(tokenB))
        assertTrue(store.cleanupRedCards().any { it.previewId == prepB.str("previewId") })

        // purge triggered by the next prepare records the failure but still lets the fresh prepare succeed
        manager.discardFailure = null
        val prepC = importData(tools.prepareResult("sD", prepareBytesArguments(byteArrayOf(3))))
        val tokenC = manager.prepareCalls.last().preview.token
        now = prepC.long("expiresAtEpochMs")
        manager.discardFailure = IOException("purge boom")
        val prepD = tools.prepareResult("sD", prepareBytesArguments(byteArrayOf(4)))
        assertEquals("OK", importCode(prepD))
        assertTrue(manager.discardCalls.contains(tokenC))
        assertTrue(store.cleanupRedCards().any { it.previewId == prepC.str("previewId") })
        assertEquals(1, store.activeCount())
    }

    @Test
    fun disconnectedSessionPreviewsAreReleasedLazilyAndByReleaseSession() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        val present = mutableSetOf("sA", "sB")
        sessionPresentProvider = { sessionId -> sessionId in present }

        val prepA = importData(tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1))))
        val tokenA = manager.prepareCalls.last().preview.token
        val prepB = importData(tools.prepareResult("sB", prepareBytesArguments(byteArrayOf(2))))
        val tokenB = manager.prepareCalls.last().preview.token
        val prepB2 = importData(tools.prepareResult("sB", prepareBytesArguments(byteArrayOf(3))))
        val tokenB2 = manager.prepareCalls.last().preview.token
        assertEquals(3, store.activeCount())

        present.remove("sA")
        // next preview operation lazily releases the disconnected session's preview;
        // sB already holds the per-session limit of 2 so the fresh prepare is rejected
        val rejected = tools.prepareResult("sB", prepareBytesArguments(byteArrayOf(4)))
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(rejected))
        assertEquals(listOf(tokenA), manager.discardCalls)
        assertEquals(2, store.activeCount())
        assertNull(store.findActive(prepA.str("previewId")))

        // explicit releaseSession drops every remaining preview of the session
        tools.releaseSession("sB")
        assertEquals(setOf(tokenB, tokenB2), manager.discardCalls.drop(1).toSet())
        assertEquals(0, store.activeCount())
        assertNull(store.findActive(prepB.str("previewId")))
        assertNull(store.findActive(prepB2.str("previewId")))

        val callsBefore = manager.discardCalls.size
        tools.releaseSession("sNobody")
        assertEquals(callsBefore, manager.discardCalls.size)
    }
}
