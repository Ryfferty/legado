package io.legado.app.web.mcp

import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.RelativePath
import io.legado.pack.api.PackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/**
 * W4-A independent counterexample suite for the three-step MCP import session
 * (方案 §3.5 导入管理器 / G1):
 *
 * - strict whitelist/type/name validation before the manager is touched;
 * - Base64 validity, field length cap and decoded 1 MiB boundary;
 * - URL userinfo/fragment/scheme/length/unconfirmed LAN before downloader;
 * - expired/foreign/unknown/consumed previews uniformly `IMPORT_PREVIEW_EXPIRED`;
 * - single-use commit across sessions, in-flight duplicate and replay;
 * - hash/manifest/risk/tool/route mismatch matrix without consuming preview;
 * - discard idempotency, cleanup-failure red card, installed pack untouched;
 * - per-session 2 / service 8 limits with lazy expiry release;
 * - disconnected-session reclamation and releaseSession red card;
 * - expired cleanup failure recorded without masking expiry;
 * - failure envelopes and toString never leak the prepare token.
 */
class McpPackImportSessionCounterexampleTest {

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
                io.legado.app.help.pack.PackImportDownloader(
                    cacheDir = dir,
                    allowLanDevelopment = allowLan,
                )
            },
            sessionPresent = { sessionId -> sessionPresentProvider(sessionId) },
        )
    }

    // ------------------------------------------------------------------
    // 1. Prepare whitelist / nested / types / file names
    // ------------------------------------------------------------------

    @Test
    fun prepareWhitelistRejectsUnknownNestedWrongTypesAndFileNameViolationsBeforeManager() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        suspend fun invalid(args: JsonObject?, expectedReason: String? = null) {
            val result = tools.prepareResult("sBad", args)
            assertTrue("expected invalid for $args", result.isError == true)
            assertEquals("args=$args", "INVALID_REQUEST", importCode(result))
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
            if (expectedReason != null) {
                assertEquals("args=$args", expectedReason, result.errorReason())
            }
        }

        invalid(null)
        invalid(buildJsonObject { })
        invalid(buildJsonObject { put("source", JsonNull) })
        invalid(buildJsonObject { put("source", JsonPrimitive("bytes")) })
        invalid(buildJsonObject { put("source", buildJsonArray { }) })
        invalid(
            buildJsonObject {
                put("source", buildJsonObject { put("kind", "bytes") })
            },
        )
        // Cross-kind nested keys are rejected for both source kinds.
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/a.zip")
                        put("fileName", "a.zip")
                    },
                )
            },
        )
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/a.zip")
                        put("base64", "AAAA")
                    },
                )
            },
        )
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", "AAAA")
                        put("url", "https://example.com/a.zip")
                    },
                )
            },
        )
        invalid(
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
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/a.zip")
                    },
                )
                put("allowLanDevelopmentConfirmed", true)
                put("extra", 1)
            },
        )
        // Wrong kinds / type confusion.
        invalid(buildJsonObject { put("source", buildJsonObject { put("kind", 1) }) })
        invalid(buildJsonObject { put("source", buildJsonObject { put("kind", "URL"); put("url", "https://example.com/a.zip") }) })
        invalid(buildJsonObject { put("source", buildJsonObject { put("kind", "file"); put("url", "file:///tmp/a.zip") }) })
        invalid(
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
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", JsonNull)
                        put("base64", "AAAA")
                    },
                )
            },
        )
        invalid(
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
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", "a.zip")
                        put("base64", buildJsonArray { })
                    },
                )
            },
        )
        invalid(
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
        // File name violations: empty, separators, control chars, >255 UTF-8 bytes.
        listOf(
            "",
            "a/b.zip",
            "a\\b.zip",
            "bad\u0001.zip",
            "bad\n.zip",
            "a".repeat(256),
            "a".repeat(252) + ".zip",
            "汉".repeat(86),
        ).forEach { badName ->
            invalid(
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
        assertTrue("no invalid prepare may reach the manager", manager.prepareCalls.isEmpty())
        assertEquals(0, store.activeCount())
        assertEquals(0, downloaderFactoryCalls)

        // Exactly 255 UTF-8 bytes is accepted (boundary just inside the limit).
        val maxName = "a".repeat(251) + ".zip"
        assertEquals(255, maxName.toByteArray(Charsets.UTF_8).size)
        val ok = tools.prepareResult(
            "sOk",
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "bytes")
                        put("fileName", maxName)
                        put("base64", "AAAA")
                    },
                )
            },
        )
        assertEquals("OK", importCode(ok))
        assertEquals(1, manager.prepareCalls.size)
        assertEquals(maxName, manager.prepareCalls.single().hint.fileName)
    }

    // ------------------------------------------------------------------
    // 2. Commit / discard whitelist rejects malformed shapes before manager
    // ------------------------------------------------------------------

    @Test
    fun commitAndDiscardWhitelistRejectMalformedShapesBeforeManager() = runBlocking {
        val sha = "a".repeat(64)
        val permission = "b".repeat(64)
        val baseCommit = buildJsonObject {
            put("previewId", "p".repeat(48))
            put("contentSha256", sha)
            put("permissionHash", permission)
            put("confirmTrust", false)
            put("confirmUpgrade", false)
            put("networkOpenApproved", false)
            put("toolPermissions", buildJsonObject { })
            put("routePermissions", buildJsonObject { })
        }
        fun commitWith(key: String, value: kotlinx.serialization.json.JsonElement): JsonObject =
            JsonObject(baseCommit + (key to value))
        fun commitWithout(key: String): JsonObject = JsonObject(baseCommit - key)

        val badCommits = mutableListOf<JsonObject?>()
        badCommits += null
        badCommits += buildJsonObject { }
        badCommits += commitWith("extra", JsonPrimitive(1))
        listOf(
            "previewId",
            "contentSha256",
            "permissionHash",
            "confirmTrust",
            "confirmUpgrade",
            "networkOpenApproved",
            "toolPermissions",
            "routePermissions",
        ).forEach { key ->
            badCommits += commitWithout(key)
            badCommits += commitWith(key, JsonNull)
        }
        badCommits += commitWith("previewId", JsonPrimitive(1))
        badCommits += commitWith("previewId", JsonPrimitive(""))
        badCommits += commitWith("previewId", JsonPrimitive("a".repeat(65)))
        badCommits += commitWith("contentSha256", JsonPrimitive("A".repeat(64)))
        badCommits += commitWith("contentSha256", JsonPrimitive("a".repeat(63)))
        badCommits += commitWith("contentSha256", JsonPrimitive("a".repeat(65)))
        badCommits += commitWith("contentSha256", JsonPrimitive("g".repeat(64)))
        badCommits += commitWith("contentSha256", JsonPrimitive(1))
        badCommits += commitWith("permissionHash", JsonPrimitive("B".repeat(64)))
        badCommits += commitWith("permissionHash", JsonPrimitive("b".repeat(63)))
        badCommits += commitWith("permissionHash", JsonPrimitive("b".repeat(65)))
        badCommits += commitWith("permissionHash", JsonPrimitive("z".repeat(64)))
        badCommits += commitWith("confirmTrust", JsonPrimitive("true"))
        badCommits += commitWith("confirmTrust", JsonPrimitive(1))
        badCommits += commitWith("confirmUpgrade", JsonPrimitive("false"))
        badCommits += commitWith("networkOpenApproved", JsonPrimitive(0))
        badCommits += commitWith("toolPermissions", JsonPrimitive("x"))
        badCommits += commitWith("toolPermissions", buildJsonArray { })
        badCommits += commitWith("toolPermissions", buildJsonObject { put("a", JsonPrimitive("true")) })
        badCommits += commitWith("toolPermissions", buildJsonObject { put("a", JsonPrimitive(1)) })
        badCommits += commitWith("toolPermissions", buildJsonObject { put("a", JsonNull) })
        badCommits += commitWith("toolPermissions", buildJsonObject { put("", true) })
        badCommits += commitWith("toolPermissions", buildJsonObject { put("k".repeat(129), true) })
        badCommits += commitWith("routePermissions", JsonPrimitive("x"))
        badCommits += commitWith("routePermissions", buildJsonObject { put("r", JsonPrimitive("yes")) })

        badCommits.forEachIndexed { index, args ->
            val result = tools.commitResult("sBad", args)
            assertTrue("commit case $index: $args", result.isError == true)
            assertEquals("commit case $index: $args", "INVALID_REQUEST", importCode(result))
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
            assertTrue((result.structuredContent!!["message"] as JsonPrimitive).content.isNotBlank())
        }

        val badDiscards = listOf<JsonObject?>(
            null,
            buildJsonObject { },
            buildJsonObject { put("other", "x") },
            buildJsonObject { put("previewId", "") },
            buildJsonObject { put("previewId", 1) },
            buildJsonObject { put("previewId", JsonNull) },
            buildJsonObject { put("previewId", "a".repeat(65)) },
            buildJsonObject {
                put("previewId", "p".repeat(48))
                put("extra", true)
            },
        )
        badDiscards.forEachIndexed { index, args ->
            val result = tools.discardResult("sBad", args)
            assertTrue("discard case $index: $args", result.isError == true)
            assertEquals("discard case $index: $args", "INVALID_REQUEST", importCode(result))
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
        }
        assertTrue("malformed commit/discard must not touch the manager", manager.commitCalls.isEmpty())
        assertTrue(manager.discardCalls.isEmpty())
        assertEquals(0, store.activeCount())
    }

    // ------------------------------------------------------------------
    // 3. Base64 / decoded 1 MiB boundaries
    // ------------------------------------------------------------------

    @Test
    fun bytesBase64ValidityLengthAndDecoded1MiBBoundaries() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        suspend fun prepareBytes(session: String, bytes: ByteArray, name: String = "pack.zip") =
            tools.prepareResult(session, prepareBytesArguments(bytes, fileName = name))

        // Invalid Base64 must fail with invalid-base64 and never reach the manager.
        listOf("!!!!", "@@@@", "AA@A", "A", "****").forEach { raw ->
            val result = tools.prepareResult(
                "sBadBase64",
                buildJsonObject {
                    put(
                        "source",
                        buildJsonObject {
                            put("kind", "bytes")
                            put("fileName", "bad.zip")
                            put("base64", raw)
                        },
                    )
                },
            )
            assertEquals("raw=$raw", "INVALID_REQUEST", importCode(result))
            assertEquals("raw=$raw", "invalid-base64", result.errorReason())
        }
        assertTrue(manager.prepareCalls.isEmpty())

        val maxBase64 = base64Encode(ByteArray(McpPackImportTools.MAX_BYTES_DECODED))
        assertEquals(McpPackImportTools.MAX_BASE64_BYTES, maxBase64.length)
        val overField = buildJsonObject {
            put(
                "source",
                buildJsonObject {
                    put("kind", "bytes")
                    put("fileName", "over-field.zip")
                    put("base64", "A".repeat(McpPackImportTools.MAX_BASE64_BYTES + 1))
                },
            )
        }
        val overFieldResult = tools.prepareResult("sOverField", overField)
        assertEquals("INVALID_REQUEST", importCode(overFieldResult))
        assertEquals("argument-too-long", overFieldResult.errorReason())
        assertTrue(manager.prepareCalls.isEmpty())

        // Exactly 1 MiB decoded is accepted; a 1 MiB + 1 payload is rejected
        // and does not consume session capacity or call the manager.
        val overBytes = ByteArray(McpPackImportTools.MAX_BYTES_DECODED + 1)
        val overBase64 = base64Encode(overBytes)
        assertTrue(overBase64.length <= McpPackImportTools.MAX_BASE64_BYTES)
        val overResult = prepareBytes("sLimit", overBytes, "over.zip")
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(overResult))
        assertEquals("BYTES_DECODED_LIMIT_EXCEEDED", overResult.errorReason())
        assertTrue(manager.prepareCalls.isEmpty())
        assertEquals(0, store.sessionActiveCount("sLimit"))

        val exact = prepareBytes("sLimit", ByteArray(McpPackImportTools.MAX_BYTES_DECODED), "max.zip")
        assertEquals("OK", importCode(exact))
        assertEquals("1048576", importData(exact).obj("download").str("bytes"))
        assertEquals(McpPackImportTools.MAX_BYTES_DECODED, manager.prepareCalls.single().input.size)

        // A small payload right after at the per-session boundary.
        val small = prepareBytes("sLimit", byteArrayOf(1, 2, 3), "small.zip")
        assertEquals("OK", importCode(small))
        assertEquals("3", importData(small).obj("download").str("bytes"))
        assertEquals("2", store.sessionActiveCount("sLimit").toString())

        // Third uncommitted preview in the same session hits the session limit.
        val third = prepareBytes("sLimit", byteArrayOf(4), "third.zip")
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(third))
        assertEquals(McpImportPreviewStore.REASON_SESSION_LIMIT, third.errorReason())
        assertFalse(third.errorGuidance() == null)
        assertEquals(2, manager.prepareCalls.size)
    }

    // ------------------------------------------------------------------
    // 4. URL validation boundaries before the downloader
    // ------------------------------------------------------------------

    @Test
    fun urlUserinfoOversizedFragmentSchemeAndUnconfirmedLanRejectedBeforeDownloader() = runBlocking {
        val allowLanCalls = mutableListOf<Boolean>()
        val localTools = McpPackImportTools(
            managerProvider = { manager },
            store = store,
            cacheDirProvider = { cacheDir },
            downloaderFactory = { _, allowLan ->
                downloaderFactoryCalls += 1
                allowLanCalls += allowLan
                throw IllegalStateException("probe: downloader must not be used by this test")
            },
            sessionPresent = { sessionPresentProvider(it) },
        )
        suspend fun invalid(args: JsonObject, reason: String? = null) {
            val before = downloaderFactoryCalls
            val result = localTools.prepareResult("sUrlBad", args)
            assertEquals("args=$args", "INVALID_REQUEST", importCode(result))
            assertTrue(result.isError == true)
            if (reason != null) {
                assertEquals("args=$args", reason, result.errorReason())
            }
            assertEquals("args=$args must fail before downloader", before, downloaderFactoryCalls)
        }

        invalid(
            prepareUrlArguments("https://user@example.com/demo.zip", allowLanDevelopment = true, confirmed = true),
            "url-userinfo-not-allowed",
        )
        invalid(
            prepareUrlArguments("https://:pass@example.com/demo.zip", allowLanDevelopment = true, confirmed = true),
            "url-userinfo-not-allowed",
        )
        invalid(
            prepareUrlArguments("https://user:pass@example.com/demo.zip", allowLanDevelopment = true, confirmed = true),
            "url-userinfo-not-allowed",
        )
        invalid(prepareUrlArguments("https://example.com/demo.zip#fragment"), "invalid-argument")
        listOf(
            "ftp://example.com/demo.zip",
            "file:///tmp/demo.zip",
            "javascript:alert(1)",
            "//example.com/demo.zip",
            "example.com/demo.zip",
            "/relative/demo.zip",
            "",
        ).forEach { badUrl ->
            invalid(prepareUrlArguments(badUrl))
        }
        val overlong = "https://example.com/" + "a".repeat(
            McpPackImportTools.MAX_URL_BYTES - "https://example.com/".length + 1,
        )
        assertEquals(McpPackImportTools.MAX_URL_BYTES + 1, overlong.toByteArray(Charsets.UTF_8).size)
        invalid(prepareUrlArguments(overlong), "argument-too-long")

        listOf("a".repeat(63), "a".repeat(65), "g".repeat(64), "A".repeat(64) + " ").forEach { badSha ->
            invalid(prepareUrlArguments("https://example.com/demo.zip", sha256 = badSha))
        }
        // Unconfirmed / malformed LAN development flags.
        invalid(
            prepareUrlArguments("http://127.0.0.1:9/demo.zip", allowLanDevelopment = true),
            "lan-development-confirmation-required",
        )
        invalid(
            prepareUrlArguments("http://127.0.0.1:9/demo.zip", allowLanDevelopment = true, confirmed = false),
            "lan-development-confirmation-required",
        )
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "https://example.com/demo.zip")
                        put("allowLanDevelopment", "true")
                    },
                )
            },
        )
        invalid(
            buildJsonObject {
                put(
                    "source",
                    buildJsonObject {
                        put("kind", "url")
                        put("url", "http://127.0.0.1:9/demo.zip")
                        put("allowLanDevelopment", true)
                    },
                )
                put("allowLanDevelopmentConfirmed", "true")
            },
        )

        // Exactly 16384 UTF-8 bytes passes structure validation and reaches
        // the (probe-failing) downloader factory.
        val maxUrl = "https://example.com/" + "a".repeat(
            McpPackImportTools.MAX_URL_BYTES - "https://example.com/".length,
        )
        assertEquals(McpPackImportTools.MAX_URL_BYTES, maxUrl.toByteArray(Charsets.UTF_8).size)
        val beforeBoundary = downloaderFactoryCalls
        val boundaryResult = localTools.prepareResult(
            "sUrlBoundary",
            prepareUrlArguments(maxUrl, sha256 = "A".repeat(64)),
        )
        assertEquals("INTERNAL", importCode(boundaryResult))
        assertEquals(beforeBoundary + 1, downloaderFactoryCalls)
        assertTrue(manager.prepareCalls.isEmpty())
        assertTrue(store.activeCount() == 0)

        // Confirmed LAN development flag is passed through to the downloader factory.
        val lanResult = localTools.prepareResult(
            "sUrlLan",
            prepareUrlArguments("http://127.0.0.1:9/demo.zip", allowLanDevelopment = true, confirmed = true),
        )
        assertEquals("INTERNAL", importCode(lanResult))
        assertEquals(true, allowLanCalls.last())
    }

    // ------------------------------------------------------------------
    // 5. Uniform IMPORT_PREVIEW_EXPIRED (no ownership leak)
    // ------------------------------------------------------------------

    @Test
    fun expiredForeignUnknownAndConsumedPreviewsShareImportPreviewExpired() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        val prepared = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "a.zip"))
        assertEquals("OK", importCode(prepared))
        val preview = importData(prepared)
        val previewId = preview.str("previewId")
        val args = commitArguments(
            previewId = previewId,
            contentSha256 = preview.str("contentSha256"),
            permissionHash = preview.str("permissionHash"),
        )

        fun assertExpired(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): String {
            assertTrue(result.isError == true)
            assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(result))
            assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, result.errorReason())
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
            assertTrue(result.errorGuidance()!!.isNotBlank())
            val rendered = result.structuredContent!!.toString()
            assertFalse(rendered.contains("tok-"))
            return (result.structuredContent!!["message"] as JsonPrimitive).content
        }

        // Foreign session vs unknown id: identical error (no ownership leak).
        val foreign = assertExpired(tools.commitResult("sB", args))
        val unknown = assertExpired(
            tools.commitResult("sA", withPreviewId("f".repeat(48), args)),
        )
        assertEquals("foreign and unknown commit must look identical", unknown, foreign)
        assertEquals("foreign attempt must not remove the preview", 1, store.activeCount())

        // Foreign discard vs unknown discard: identical too.
        val foreignDiscard = assertExpired(tools.discardResult("sB", discardArguments(previewId)))
        val unknownDiscard = assertExpired(tools.discardResult("sB", discardArguments("e".repeat(48))))
        assertEquals("foreign and unknown discard must look identical", unknownDiscard, foreignDiscard)
        assertEquals(1, store.activeCount())

        // Expired preview -> same code/reason; retryable cleanup staged.
        now = 1_000_000L + McpImportPreviewStore.DEFAULT_TTL_MS
        val expired = assertExpired(tools.commitResult("sA", args))
        assertTrue(expired.contains("过期"))
        assertEquals(0, store.activeCount())
        assertEquals(1, manager.discardCalls.size)

        // Consumed preview after a successful commit -> IMPORT_PREVIEW_EXPIRED.
        now += 1_000L
        val second = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2), "b.zip"))
        assertEquals("OK", importCode(second))
        val secondData = importData(second)
        val secondId = secondData.str("previewId")
        val secondArgs = commitArguments(
            previewId = secondId,
            contentSha256 = secondData.str("contentSha256"),
            permissionHash = secondData.str("permissionHash"),
        )
        assertEquals("OK", importCode(tools.commitResult("sA", secondArgs)))
        assertExpired(tools.commitResult("sA", secondArgs))
        assertEquals(1, manager.commitCalls.size)
        assertExpired(tools.discardResult("sA", discardArguments(secondId)))

        // Discarded preview: repeat discard is idempotent false, commit is expired.
        val third = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(3), "c.zip"))
        val thirdId = importData(third).str("previewId")
        val discarded = tools.discardResult("sA", discardArguments(thirdId))
        assertEquals("OK", importCode(discarded))
        assertTrue(importData(discarded).bool("discarded"))
        val repeated = tools.discardResult("sA", discardArguments(thirdId))
        assertEquals("OK", importCode(repeated))
        assertFalse(importData(repeated).bool("discarded"))
        val consumedCommit = assertExpired(
            tools.commitResult(
                "sA",
                commitArguments(
                    previewId = thirdId,
                    contentSha256 = importData(third).str("contentSha256"),
                    permissionHash = importData(third).str("permissionHash"),
                ),
            ),
        )
        assertTrue(consumedCommit.contains("消费"))
    }

    private fun withPreviewId(previewId: String, args: JsonObject): JsonObject =
        JsonObject(args + ("previewId" to JsonPrimitive(previewId)))

    // ------------------------------------------------------------------
    // 6. Single-use commit across sessions / in-flight duplicate / replay
    // ------------------------------------------------------------------

    @Test
    fun commitSingleUseAcrossSessionsInFlightDuplicateAndReplay() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        val prepared = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "a.zip"))
        val preview = importData(prepared)
        val args = commitArguments(
            previewId = preview.str("previewId"),
            contentSha256 = preview.str("contentSha256"),
            permissionHash = preview.str("permissionHash"),
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.commitEntered = entered
        manager.commitRelease = release

        val first = async(Dispatchers.Default) { tools.commitResult("sA", args) }
        assertTrue("first commit must enter manager", entered.await(3, TimeUnit.SECONDS))
        // Same-session duplicate while the first commit is in flight.
        val duplicate = tools.commitResult("sA", args)
        assertTrue(duplicate.isError == true)
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(duplicate))
        // Foreign session while the first commit is in flight.
        val foreign = tools.commitResult("sB", args)
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(foreign))
        release.countDown()
        val firstResult = first.await()
        assertEquals("OK", importCode(firstResult))
        assertTrue(importData(firstResult).bool("enabled"))
        assertEquals(preview.str("contentSha256"), importData(firstResult).str("contentSha256"))
        assertEquals(1, manager.commitCalls.size)
        assertEquals("demo.simple", importData(firstResult).obj("info").str("id"))

        // Replay after success is expired and does not invoke the manager again.
        val replay = tools.commitResult("sA", args)
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(replay))
        assertEquals(1, manager.commitCalls.size)
        // Discard after a successful commit reports the same expired contract.
        val discardAfterCommit = tools.discardResult("sA", discardArguments(preview.str("previewId")))
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(discardAfterCommit))

        manager.commitEntered = null
        manager.commitRelease = null
        val other = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2), "b.zip"))
        val otherData = importData(other)
        assertEquals(
            "OK",
            importCode(
                tools.commitResult(
                    "sA",
                    commitArguments(
                        previewId = otherData.str("previewId"),
                        contentSha256 = otherData.str("contentSha256"),
                        permissionHash = otherData.str("permissionHash"),
                        confirmUpgrade = true,
                    ),
                ),
            ),
        )
        assertEquals(2, manager.commitCalls.size)
    }

    // ------------------------------------------------------------------
    // 7. Confirmation / hash / selection mismatch matrix
    // ------------------------------------------------------------------

    @Test
    fun commitConfirmationMismatchMatrixDoesNotConsumePreview() = runBlocking {
        val comboManifest = importTestManifest(
            id = "demo.combo",
            components = listOf(
                ComponentSpec.Dex("main", RelativePath.require("classes.dex"), "com.example.Main"),
            ),
            commands = listOf(
                CommandSpec("echo", "main", sourceExported = true),
                CommandSpec("route_echo", "main"),
            ),
            capabilities = setOf(
                PackCapability.SOURCE_COMMANDS,
                PackCapability.MCP_TOOLS,
                PackCapability.API_ROUTES,
                PackCapability.HTTP,
            ),
            network = NetworkPolicy.Open("test"),
        )
        val oldInfo = importInfo(comboManifest, "b".repeat(64), epoch = 1L, state = PackState.ENABLED)
        manager.infos[comboManifest.id] = oldInfo
        manager.manifestProvider = { _, _, _ -> comboManifest }
        manager.contentShaProvider = { "c".repeat(64) }

        val prepared = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "combo.zip"))
        assertEquals("OK", importCode(prepared))
        val preview = importData(prepared)
        val previewId = preview.str("previewId")
        val requires = preview.obj("requires")
        assertEquals(true, requires.bool("trustConfirmation"))
        assertEquals(true, requires.bool("networkOpenApproval"))
        assertEquals(true, requires.bool("upgradeConfirmation"))
        assertNotNull(preview["pack"])
        assertFalse(preview["pack"] is JsonNull)
        assertEquals(true, preview.bool("enabledOnCommit"))

        fun commit(
            contentSha256: String = preview.str("contentSha256"),
            permissionHash: String = preview.str("permissionHash"),
            confirmTrust: Boolean = true,
            confirmUpgrade: Boolean = true,
            networkOpenApproved: Boolean = true,
            toolPermissions: Map<String, Boolean> = mapOf("demo_read" to true, "demo_write" to false),
            routePermissions: Map<String, Boolean> = mapOf("echo" to true),
        ): JsonObject = commitArguments(
            previewId = previewId,
            contentSha256 = contentSha256,
            permissionHash = permissionHash,
            confirmTrust = confirmTrust,
            confirmUpgrade = confirmUpgrade,
            networkOpenApproved = networkOpenApproved,
            toolPermissions = toolPermissions,
            routePermissions = routePermissions,
        )

        suspend fun assertMismatch(args: JsonObject, reason: String) {
            val result = tools.commitResult("sA", args)
            assertTrue(result.isError == true)
            assertEquals("reason=$reason", "IMPORT_CONFIRMATION_MISMATCH", importCode(result))
            assertEquals("reason=$reason", reason, result.errorReason())
            assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(result).keys)
            assertTrue((result.structuredContent!!["message"] as JsonPrimitive).content.isNotBlank())
            assertEquals("mismatch must keep the preview retryable", 1, store.activeCount())
            assertTrue(manager.commitCalls.isEmpty())
        }

        assertMismatch(commit(contentSha256 = "d".repeat(64)), "IMPORT_CONTENT_MISMATCH")
        assertMismatch(commit(permissionHash = "e".repeat(64)), "IMPORT_PERMISSION_MISMATCH")
        assertMismatch(
            commit(toolPermissions = mapOf("demo_read" to true, "undeclared_tool" to true)),
            "IMPORT_TOOL_SELECTION_MISMATCH",
        )
        assertMismatch(
            commit(routePermissions = mapOf("echo" to true, "undeclared_route" to true)),
            "IMPORT_ROUTE_SELECTION_MISMATCH",
        )
        assertMismatch(commit(confirmTrust = false), "IMPORT_TRUST_CONFIRMATION_REQUIRED")
        assertMismatch(commit(networkOpenApproved = false), "IMPORT_NETWORK_OPEN_APPROVAL_REQUIRED")
        assertMismatch(commit(confirmUpgrade = false), "IMPORT_UPGRADE_CONFIRMATION_REQUIRED")

        // Malformed hash shapes are INVALID_REQUEST, not confirmation mismatch.
        assertEquals("INVALID_REQUEST", importCode(tools.commitResult("sA", commit(contentSha256 = "D".repeat(64)))))
        assertEquals(1, store.activeCount())

        // The untouched preview still commits with explicit confirmations and
        // only the explicitly true tool is granted.
        val ok = tools.commitResult("sA", commit())
        assertEquals("OK", importCode(ok))
        assertTrue(importData(ok).bool("enabled"))
        val grant = manager.commitCalls.single().grant
        assertEquals(mapOf("demo_read" to true), grant.toolPermissions)
        assertFalse("write alias must not be granted implicitly", grant.permitsTool("demo_write"))
        assertEquals(mapOf("echo" to true), grant.routePermissions)
        assertEquals(true, grant.networkOpenApproved)
        assertEquals(preview.str("permissionHash"), grant.permissionHash)
    }

    // ------------------------------------------------------------------
    // 8. Discard idempotency / cleanup failure red card / installed intact
    // ------------------------------------------------------------------

    @Test
    fun discardIdempotencyCleanupFailureRedCardAndInstalledPackUntouched() = runBlocking {
        val installedManifest = importSimpleManifest(id = "installed.pack")
        val installedInfo = importInfo(installedManifest, "d".repeat(64))
        manager.infos[installedInfo.ref.id] = installedInfo
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        val first = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "a.zip"))
        val firstData = importData(first)
        val firstToken = manager.prepareCalls.single().preview.token
        val discarded = tools.discardResult("sA", discardArguments(firstData.str("previewId")))
        assertEquals("OK", importCode(discarded))
        assertTrue(importData(discarded).bool("discarded"))
        assertEquals(listOf(firstToken), manager.discardCalls)
        assertEquals(0, store.activeCount())
        val repeated = tools.discardResult("sA", discardArguments(firstData.str("previewId")))
        assertEquals("OK", importCode(repeated))
        assertFalse(importData(repeated).bool("discarded"))
        assertEquals("idempotent repeat must not call cleanup again", 1, manager.discardCalls.size)
        assertNotNull(manager.info(installedInfo.ref.id))

        val second = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2), "b.zip"))
        val secondData = importData(second)
        repositoryCleanupFailure(manager, "token=SECRET-CLEANUP-TEXT")
        val failed = tools.discardResult("sA", discardArguments(secondData.str("previewId")))
        assertTrue(failed.isError == true)
        assertEquals("IO_FAILED", importCode(failed))
        assertEquals("IMPORT_CLEANUP_FAILED", failed.errorReason())
        assertTrue(failed.errorGuidance()!!.isNotBlank())
        assertEquals(setOf("schemaVersion", "reason", "guidance"), importData(failed).keys)
        val rendered = failed.structuredContent!!.toString()
        assertFalse("cleanup failure must not leak manager message", rendered.contains("SECRET-CLEANUP-TEXT"))
        assertFalse("cleanup failure must not leak build token", rendered.contains("tok-"))
        val cards = store.cleanupRedCards()
        assertTrue(cards.any { it.previewId == secondData.str("previewId") })
        assertTrue(cards.none { it.message.contains("SECRET-CLEANUP-TEXT") || it.message.contains("tok-") })
        assertEquals("installed pack must not be deleted by discard", installedInfo, manager.info(installedInfo.ref.id))
        assertTrue(manager.uninstallCalls.isEmpty())
    }

    private fun repositoryCleanupFailure(manager: RecordingImportManager, message: String) {
        manager.discardFailure = PackException(PackDiagnostic(PackErrorCode.IO_FAILED, message))
    }

    // ------------------------------------------------------------------
    // 9. Per-session 2 / service 8 with lazy expiry release
    // ------------------------------------------------------------------

    @Test
    fun previewLimitsPerSession2AndService8WithLazyExpiryRelease() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        suspend fun prepare(session: String): io.modelcontextprotocol.kotlin.sdk.types.CallToolResult =
            tools.prepareResult(session, prepareBytesArguments(byteArrayOf(1), "p.zip"))

        // sB previews expire first (created 200 s earlier).
        assertEquals("OK", importCode(prepare("sB")))
        assertEquals("OK", importCode(prepare("sB")))
        now += 200_000L
        assertEquals("OK", importCode(prepare("sA")))
        assertEquals("OK", importCode(prepare("sA")))
        val sessionThird = prepare("sA")
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(sessionThird))
        assertEquals(McpImportPreviewStore.REASON_SESSION_LIMIT, sessionThird.errorReason())
        assertFalse(sessionThird.errorGuidance().isNullOrBlank())
        assertEquals("session limit rejects before manager prepare", 4, manager.prepareCalls.size)

        listOf("sC", "sD").forEach { session ->
            assertEquals("OK", importCode(prepare(session)))
            assertEquals("OK", importCode(prepare(session)))
        }
        assertEquals(8, store.activeCount())
        val serviceFull = prepare("sE")
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(serviceFull))
        assertEquals(McpImportPreviewStore.REASON_SERVICE_LIMIT, serviceFull.errorReason())
        assertFalse(serviceFull.errorGuidance().isNullOrBlank())
        assertEquals("service limit rejects before manager prepare", 8, manager.prepareCalls.size)

        // Advance to sB's expiry (others still valid): the next prepare lazily
        // removes the expired previews, cleans their staging, and succeeds.
        now = 1_000_000L + McpImportPreviewStore.DEFAULT_TTL_MS
        val afterExpiry = prepare("sE")
        assertEquals("OK", importCode(afterExpiry))
        assertEquals("expired staging cleaned lazily", 2, manager.discardCalls.size)
        assertEquals(7, store.activeCount())
        assertEquals(0, store.sessionActiveCount("sB"))
        assertTrue(store.cleanupRedCards().isEmpty())

        // Discarding one preview frees exactly one slot in that session.
        val aPreviews = store.cleanupRedCards()
        assertTrue(aPreviews.isEmpty())
        assertEquals(McpImportPreviewStore.REASON_SESSION_LIMIT, prepare("sA").errorReason())
    }

    // ------------------------------------------------------------------
    // 10. Disconnected session reclamation + releaseSession red card
    // ------------------------------------------------------------------

    @Test
    fun disconnectedSessionPreviewsReclaimedLazilyAndReleaseSessionRedCard() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        suspend fun prepare(session: String): io.modelcontextprotocol.kotlin.sdk.types.CallToolResult =
            tools.prepareResult(session, prepareBytesArguments(byteArrayOf(1), "p.zip"))

        val gone = importData(prepare("sGone"))
        val goneId = gone.str("previewId")
        val goneToken = manager.prepareCalls.last().preview.token
        val keep1 = importData(prepare("sKeep"))
        val keep1Id = keep1.str("previewId")
        sessionPresentProvider = { it == "sKeep" }
        // Next operation lazily purges the disconnected session preview.
        val keep2 = importData(prepare("sKeep"))
        assertEquals(2, store.activeCount())
        assertEquals(listOf(goneToken), manager.discardCalls)
        assertNull(store.findActive(goneId))
        assertNotNull(store.findActive(keep1Id))
        assertNotNull(store.findActive(keep2.str("previewId")))

        // Prepare a preview in a session the presence witness does not know,
        // then make its cleanup fail while another operation triggers the purge.
        // (prepare itself sees the session as absent but has no previews yet.)
        sessionPresentProvider = { it == "sKeep" }
        val gone2 = importData(prepare("sGone2"))
        val gone2Id = gone2.str("previewId")
        assertEquals(3, store.activeCount())
        repositoryCleanupFailure(manager, "gone cleanup fails token=SECRET-GONE2")
        // sKeep already has 2 active previews: prepareResult purges first, then
        // hits the per-session limit. Cleanup failure is a red card, never masks
        // the surrounding operation result.
        val limited = prepare("sKeep")
        assertEquals("IMPORT_LIMIT_EXCEEDED", importCode(limited))
        assertEquals(McpImportPreviewStore.REASON_SESSION_LIMIT, limited.errorReason())
        assertTrue(store.cleanupRedCards().any { it.previewId == gone2Id })
        assertTrue(store.cleanupRedCards().none { it.message.contains("SECRET-GONE2") })
        assertNull(store.findActive(gone2Id))
        manager.discardFailure = null

        // releaseSession removes all same-session previews and cleans staging.
        tools.discardResult("sKeep", discardArguments(keep1Id)).let {
            assertEquals("OK", importCode(it))
        }
        val keep2Token = manager.prepareCalls[2].preview.token
        val drop = importData(prepare("sKeep"))
        val dropId = drop.str("previewId")
        val dropToken = manager.prepareCalls[4].preview.token
        val releaseBefore = manager.discardCalls.size
        tools.releaseSession("sKeep")
        assertTrue(manager.discardCalls.containsAll(listOf(keep2Token, dropToken)))
        assertEquals(releaseBefore + 2, manager.discardCalls.size)
        assertNull(store.findActive(keep2.str("previewId")))
        assertNull(store.findActive(dropId))
        assertEquals(0, store.sessionActiveCount("sKeep"))

        // Manager unavailable during releaseSession -> red card recorded, no
        // throw, previews dropped from the store.
        val down = importData(prepare("sDown"))
        val downId = down.str("previewId")
        val unavailableTools = McpPackImportTools(
            managerProvider = { throw IllegalStateException("manager down") },
            store = store,
            cacheDirProvider = { cacheDir },
            sessionPresent = { sessionPresentProvider(it) },
        )
        unavailableTools.releaseSession("sDown")
        assertNull(store.findActive(downId))
        assertEquals(0, store.sessionActiveCount("sDown"))
        assertTrue(
            store.cleanupRedCards().any {
                it.previewId == downId && it.message.contains("manager unavailable")
            },
        )
    }

    // ------------------------------------------------------------------
    // 11. Expired cleanup failure recorded without masking expiry
    // ------------------------------------------------------------------

    @Test
    fun expiredPreviewCleanupFailureRecordsRedCardWithoutMaskingExpiry() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }

        // (a) commit on an expired preview whose cleanup fails:
        //     still IMPORT_PREVIEW_EXPIRED + red card recorded.
        val prepared = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "a.zip"))
        val data = importData(prepared)
        val previewId = data.str("previewId")
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        repositoryCleanupFailure(manager, "cleanup failed token=SECRET-EXPIRED-A")
        val commit = tools.commitResult(
            "sA",
            commitArguments(
                previewId = previewId,
                contentSha256 = data.str("contentSha256"),
                permissionHash = data.str("permissionHash"),
            ),
        )
        assertEquals("expiry must not be masked by cleanup failure", McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(commit))
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, commit.errorReason())
        assertTrue(store.cleanupRedCards().any { it.previewId == previewId })
        assertTrue(store.cleanupRedCards().none { it.message.contains("SECRET-EXPIRED-A") })
        assertEquals(0, store.activeCount())
        assertFalse(commit.structuredContent!!.toString().contains("tok-"))

        // (b) same-session discard on an expired preview with failing cleanup:
        //     IO_FAILED red card (IMPORT_CLEANUP_FAILED), preview removed.
        now += 1_000L
        val second = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2), "b.zip"))
        val secondId = importData(second).str("previewId")
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        repositoryCleanupFailure(manager, "cleanup failed token=SECRET-EXPIRED-B")
        val discardSame = tools.discardResult("sA", discardArguments(secondId))
        assertEquals("IO_FAILED", importCode(discardSame))
        assertEquals("IMPORT_CLEANUP_FAILED", discardSame.errorReason())
        assertTrue(store.cleanupRedCards().any { it.previewId == secondId })
        assertTrue(store.cleanupRedCards().none { it.message.contains("SECRET-EXPIRED-B") })
        assertEquals(0, store.activeCount())

        // (c) foreign-session discard on an expired preview with failing cleanup:
        //     foreign caller sees the uniform IMPORT_PREVIEW_EXPIRED, red card recorded.
        now += 1_000L
        val third = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(3), "c.zip"))
        val thirdId = importData(third).str("previewId")
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        repositoryCleanupFailure(manager, "cleanup failed token=SECRET-EXPIRED-C")
        val discardForeign = tools.discardResult("sB", discardArguments(thirdId))
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(discardForeign))
        assertTrue(store.cleanupRedCards().any { it.previewId == thirdId })
        assertTrue(store.cleanupRedCards().none { it.message.contains("SECRET-EXPIRED-C") })
        assertEquals(0, store.activeCount())
        manager.discardFailure = null
    }

    // ------------------------------------------------------------------
    // 12. Failure envelopes / toString never leak prepare token
    // ------------------------------------------------------------------

    @Test
    fun failureResponsesAndToStringNeverLeakPrepareToken() = runBlocking {
        manager.manifestProvider = { _, _, _ -> importSimpleManifest() }
        manager.contentShaProvider = { "c".repeat(64) }
        val prepared = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(1), "a.zip"))
        assertEquals("OK", importCode(prepared))
        val data = importData(prepared)
        val previewId = data.str("previewId")
        val token = manager.prepareCalls.single().preview.token
        assertTrue(token.isNotEmpty())
        assertFalse(prepared.structuredContent!!.toString().contains(token))
        assertFalse(prepared.content.first().toString().contains(token))

        val entry = store.findActive(previewId)
        assertNotNull(entry)
        assertEquals(token, entry!!.previewToken)
        assertFalse("entry.toString must not leak the prepare token", entry.toString().contains(token))
        assertFalse(entry.toString().contains("tok-"))

        val mismatch = tools.commitResult(
            "sA",
            commitArguments(
                previewId = previewId,
                contentSha256 = "d".repeat(64),
                permissionHash = data.str("permissionHash"),
            ),
        )
        assertEquals("IMPORT_CONFIRMATION_MISMATCH", importCode(mismatch))
        assertFalse(mismatch.structuredContent!!.toString().contains(token))
        assertFalse(mismatch.content.first().toString().contains(token))

        // Failed host commit consumes the preview, cleans its token, and never
        // renders the token in the error envelope.
        manager.commitFailure = PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "commit failed"))
        val okCommitArgs = commitArguments(
            previewId = previewId,
            contentSha256 = data.str("contentSha256"),
            permissionHash = data.str("permissionHash"),
        )
        val failedCommit = tools.commitResult("sA", okCommitArgs)
        assertEquals("IO_FAILED", importCode(failedCommit))
        assertEquals("IO_FAILED", failedCommit.errorReason())
        assertTrue(importData(failedCommit)["guidance"] is JsonNull)
        assertFalse(failedCommit.structuredContent!!.toString().contains(token))
        assertTrue("failed commit must clean the claimed staging token", manager.discardCalls.contains(token))
        assertEquals(0, store.activeCount())
        val retry = tools.commitResult("sA", okCommitArgs)
        assertEquals(McpPackImportTools.CODE_IMPORT_PREVIEW_EXPIRED, importCode(retry))
        manager.commitFailure = null

        val discardFailure = tools.prepareResult("sA", prepareBytesArguments(byteArrayOf(2), "b.zip"))
        val discardData = importData(discardFailure)
        val secondToken = manager.prepareCalls.last().preview.token
        manager.discardFailure = IOException("token=$secondToken leaked-text")
        val failedDiscard = tools.discardResult("sA", discardArguments(discardData.str("previewId")))
        assertEquals("IO_FAILED", importCode(failedDiscard))
        assertEquals("IMPORT_CLEANUP_FAILED", failedDiscard.errorReason())
        val rendered = failedDiscard.structuredContent!!.toString()
        assertFalse(rendered.contains(secondToken))
        assertFalse(rendered.contains("leaked-text"))
        assertTrue(store.cleanupRedCards().none { it.message.contains(secondToken) || it.message.contains("leaked-text") })
        manager.discardFailure = null
    }
}
