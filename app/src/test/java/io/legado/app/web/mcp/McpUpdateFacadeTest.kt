package io.legado.app.web.mcp

import io.legado.app.help.update.AppReleaseInfo
import io.legado.app.help.update.AppUpdateChecker
import io.legado.app.help.update.AppVariant
import io.legado.app.help.update.FORK_RELEASES_URL
import io.legado.app.help.update.UpdateCheckCode
import io.legado.app.help.update.UpdateCheckOutcome
import io.legado.app.help.update.UpdateCheckState
import io.legado.app.help.update.UpdateDeviceSnapshot
import io.legado.app.help.update.UpdateHttpResponse
import io.legado.app.help.update.UpdateReleaseHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpUpdateFacadeTest {

    private class RecordingReleaseClient(
        private val handler: suspend (String) -> UpdateHttpResponse,
    ) : UpdateReleaseHttpClient {
        val requestedUrls = mutableListOf<String>()

        override suspend fun get(url: String): UpdateHttpResponse {
            requestedUrls += url
            return handler(url)
        }
    }

    private suspend fun <T> withReleaseFixture(
        client: UpdateReleaseHttpClient,
        device: UpdateDeviceSnapshot = UpdateDeviceSnapshot(
            versionName = "3.26071312",
            versionCode = 38193L,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            appVariant = AppVariant.OFFICIAL,
        ),
        block: suspend () -> T,
    ): T {
        val previousClient = AppUpdateChecker.setReleaseHttpClientForTesting(client)
        val previousDevice = AppUpdateChecker.setDeviceSnapshotForTesting(device)
        AppUpdateChecker.clearLastCheckForTesting()
        try {
            return block()
        } finally {
            AppUpdateChecker.setReleaseHttpClientForTesting(previousClient)
            AppUpdateChecker.setDeviceSnapshotForTesting(previousDevice)
            AppUpdateChecker.clearLastCheckForTesting()
        }
    }

    private fun facade(clock: Long = 1_700_000_000_123L): McpUpdateFacade =
        McpUpdateFacade(
            currentInfo = { McpUpdateCurrentInfo("3.26071312", 38193L) },
            clock = { clock },
        )

    private fun ok(body: String) = UpdateHttpResponse(200, body)

    private fun releasesJson(vararg releases: String): String =
        "[${releases.joinToString(",")}]"

    private fun releaseJson(
        tag: String,
        assets: List<String>,
        prerelease: Boolean = false,
        draft: Boolean = false,
    ): String = """{"tag_name":"$tag","name":"$tag","prerelease":$prerelease,""" +
        """"draft":$draft,"body":"release notes","assets":[${assets.joinToString(",")}]}"""

    private fun assetJson(
        name: String,
        size: Long = 12_345_678L,
        contentType: String = "application/vnd.android.package-archive",
        state: String = "uploaded",
    ): String = """{"url":"https://api.github.com/repos/Ryfferty/legado/releases/assets/1",""" +
        """"id":1,"name":"$name","content_type":"$contentType","state":"$state",""" +
        """"size":$size,"download_count":0,"created_at":"2026-08-09T18:12:00Z",""" +
        """"browser_download_url":"https://github.com/Ryfferty/legado/releases/download/v/$name"}"""

    @Test
    fun availableCheckReturnsCandidateFromSharedForkSelectorFacade() = runBlocking {
        val client = RecordingReleaseClient {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071313",
                        listOf(assetJson("app-app-release.apk")),
                    ),
                ),
            )
        }
        withReleaseFixture(client) {
            val outcome = facade().check()
            assertTrue(outcome is McpUpdateCheckOutcome.Success)
            val success = (outcome as McpUpdateCheckOutcome.Success).result
            assertEquals(1_700_000_000_123L, success.checkedAtEpochMs)
            assertEquals("available", success.status)
            assertEquals("3.26071312", success.current.versionName)
            assertEquals(38193L, success.current.versionCode)
            assertEquals(AppUpdateChecker.selectorPolicy(), success.selectorPolicy)
            assertTrue(success.selectorPolicy.length <= 128)
            assertTrue(success.selectorPolicy.contains("no-variant-filter"))

            val candidate = success.candidate
            assertNotNull(candidate)
            candidate!!
            // app-app-release.apk is selectable under the fork-stable selector
            // regardless of the legacy "release" variant label (G3 counterexample).
            assertEquals("3.26071313", candidate.versionName)
            assertNull(candidate.versionCode)
            assertEquals("app-app-release.apk", candidate.fileName)
            assertEquals(
                "https://github.com/Ryfferty/legado/releases/download/v/app-app-release.apk",
                candidate.downloadUrl,
            )
            assertEquals(
                "https://api.github.com/repos/Ryfferty/legado/releases/assets/1",
                candidate.assetUrl,
            )
            assertEquals("12345678", candidate.size)

            // Same facade/cache as UI and get_update_state.
            val cache = AppUpdateChecker.lastCheck()!!
            assertEquals(UpdateCheckState.AVAILABLE, cache.state)
            assertEquals(1_700_000_000_123L, cache.atEpochMs)
            assertEquals("3.26071313", cache.versionName)
            assertNull(cache.code)
            assertEquals(listOf(FORK_RELEASES_URL), client.requestedUrls.toList())

            val data = success.toJson()
            assertEquals(
                setOf(
                    "schemaVersion",
                    "checkedAtEpochMs",
                    "status",
                    "current",
                    "candidate",
                    "selectorPolicy",
                ),
                data.keys,
            )
            assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
            assertEquals("3.26071312", data.getValue("current").jsonObject.getValue("versionName").jsonPrimitive.content)
            assertEquals(38193L, data.getValue("current").jsonObject.getValue("versionCode").jsonPrimitive.long)
            assertEquals("available", data.getValue("status").jsonPrimitive.content)
        }
    }

    @Test
    fun latestCheckReturnsNullCandidateAndSharesCache() = runBlocking {
        val client = RecordingReleaseClient {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071312",
                        listOf(assetJson("app-app-release-vc38192.apk")),
                    ),
                ),
            )
        }
        withReleaseFixture(client) {
            val outcome = facade().check()
            assertTrue(outcome is McpUpdateCheckOutcome.Success)
            val success = (outcome as McpUpdateCheckOutcome.Success).result
            assertEquals("latest", success.status)
            assertNull(success.candidate)
            assertEquals(1_700_000_000_123L, success.checkedAtEpochMs)
            assertEquals("3.26071312", success.current.versionName)
            assertEquals(38193L, success.current.versionCode)
            assertEquals(AppUpdateChecker.selectorPolicy(), success.selectorPolicy)

            val cache = AppUpdateChecker.lastCheck()!!
            assertEquals(UpdateCheckState.LATEST, cache.state)
            assertEquals("latest", cache.state.wireValue)
            assertNull(cache.versionName)
            assertNull(cache.versionCode)
            assertNull(cache.code)

            val data = success.toJson()
            assertTrue(data.getValue("candidate") is JsonNull)
            assertEquals("latest", data.getValue("status").jsonPrimitive.content)
            assertEquals(
                setOf(
                    "schemaVersion",
                    "checkedAtEpochMs",
                    "status",
                    "current",
                    "candidate",
                    "selectorPolicy",
                ),
                data.keys,
            )
        }
    }

    @Test
    fun httpAndMalformedResponsesReportTypedServiceUnavailableFailures() = runBlocking {
        val httpClient = RecordingReleaseClient { UpdateHttpResponse(500, "") }
        withReleaseFixture(httpClient) {
            val outcome = facade().check()
            assertTrue(outcome is McpUpdateCheckOutcome.Failure)
            val failure = (outcome as McpUpdateCheckOutcome.Failure).failure
            assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, failure.code)
            assertEquals(UpdateCheckCode.HTTP_ERROR, failure.reason)
            assertTrue(failure.message.contains("(500)"))
            assertNull(failure.guidance)
            val cache = AppUpdateChecker.lastCheck()!!
            assertEquals(UpdateCheckState.FAILED, cache.state)
            assertEquals(UpdateCheckCode.HTTP_ERROR, cache.code)

            val toolResult = McpControlTools(
                updateFacade = facade(),
                ioDispatcher = Dispatchers.Unconfined,
            ).checkAppUpdateResult(buildJsonObject { })
            assertTrue(toolResult.isError == true)
            assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, toolResult.codeName())
            val data = toolResult.dataJson()
            assertEquals(
                setOf("schemaVersion", "reason", "guidance"),
                data.keys,
            )
            assertEquals(UpdateCheckCode.HTTP_ERROR, data.getValue("reason").jsonPrimitive.content)
            assertTrue(data.getValue("guidance") is JsonNull)
        }

        val malformedClient = RecordingReleaseClient { ok("not a json array") }
        withReleaseFixture(malformedClient) {
            val outcome = facade().check()
            assertTrue(outcome is McpUpdateCheckOutcome.Failure)
            val failure = (outcome as McpUpdateCheckOutcome.Failure).failure
            assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, failure.code)
            assertEquals(UpdateCheckCode.INVALID_RESPONSE, failure.reason)
            assertEquals(UpdateCheckCode.INVALID_RESPONSE, AppUpdateChecker.lastCheck()!!.code)
        }
    }

    @Test
    fun timeoutAndNoCompatibleAbiKeepOriginalTypedReasons() = runBlocking {
        data class Case(
            val outcome: UpdateCheckOutcome.Failed,
            val expectedCode: String,
            val expectedReason: String,
        )

        val cases = listOf(
            Case(
                UpdateCheckOutcome.Failed(10L, UpdateCheckCode.TIMEOUT, "检查更新超时"),
                McpControlCodes.TIMEOUT,
                UpdateCheckCode.TIMEOUT,
            ),
            Case(
                UpdateCheckOutcome.Failed(
                    11L,
                    UpdateCheckCode.NO_COMPATIBLE_ABI,
                    "发现新版本，但没有适用于当前设备的安装包",
                    newerVersionName = "3.26071313",
                    newerVersionCode = 38194L,
                ),
                McpControlCodes.UNSUPPORTED,
                UpdateCheckCode.NO_COMPATIBLE_ABI,
            ),
            Case(
                UpdateCheckOutcome.Failed(12L, UpdateCheckCode.NETWORK_ERROR, "offline"),
                McpControlCodes.SERVICE_UNAVAILABLE,
                UpdateCheckCode.NETWORK_ERROR,
            ),
            Case(
                UpdateCheckOutcome.Failed(13L, UpdateCheckCode.UNEXPECTED_ERROR, "boom"),
                McpControlCodes.INTERNAL,
                UpdateCheckCode.UNEXPECTED_ERROR,
            ),
        )
        cases.forEach { case ->
            val failingFacade = McpUpdateFacade(
                checkNow = { _, _ -> case.outcome },
                currentInfo = { McpUpdateCurrentInfo("3.26071312", 38193L) },
                clock = { 1_700_000_000_000L },
            )
            val result = McpControlTools(
                updateFacade = failingFacade,
                ioDispatcher = Dispatchers.Unconfined,
            ).checkAppUpdateResult(buildJsonObject { })
            assertTrue(result.isError == true)
            assertEquals(case.expectedCode, result.codeName())
            val data = result.dataJson()
            assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
            assertEquals(case.expectedReason, data.getValue("reason").jsonPrimitive.content)
            val guidance = data.getValue("guidance")
            if (case.expectedReason == UpdateCheckCode.NO_COMPATIBLE_ABI) {
                assertTrue(guidance.jsonPrimitive.content.contains("兼容"))
            } else {
                assertTrue(guidance is JsonNull)
            }
        }
    }

    @Test
    fun checkAppUpdateToolEnforcesTenSecondBudgetAndOutputSchema() = runBlocking {
        var capturedTimeoutMs = -1L
        var capturedCheckedAt = -1L
        val facade = McpUpdateFacade(
            checkNow = { timeoutMs, checkedAtEpochMs ->
                capturedTimeoutMs = timeoutMs
                capturedCheckedAt = checkedAtEpochMs
                UpdateCheckOutcome.Available(
                    atEpochMs = checkedAtEpochMs,
                    candidate = AppReleaseInfo(
                        appVariant = AppVariant.OFFICIAL,
                        createdAt = 10L,
                        note = "notes",
                        name = "app-app-release-vc38194.apk",
                        downloadUrl = "https://github.com/Ryfferty/legado/releases/download/v/app-app-release-vc38194.apk",
                        assetUrl = "https://api.github.com/repos/Ryfferty/legado/releases/assets/9",
                        versionName = "3.26071313",
                        size = 12_345_678L,
                        versionCode = 38194L,
                    ),
                )
            },
            currentInfo = { McpUpdateCurrentInfo("3.26071312", 38193L) },
            clock = { 1_700_000_000_555L },
        )
        val tools = McpControlTools(
            updateFacade = facade,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val result = tools.checkAppUpdateResult(buildJsonObject { })
        assertEquals("OK", result.codeName())
        assertFalse(result.isError == true)
        assertEquals(10_000L, capturedTimeoutMs)
        assertEquals(1_700_000_000_555L, capturedCheckedAt)

        val data = result.dataJson()
        assertEquals(
            setOf(
                "schemaVersion",
                "checkedAtEpochMs",
                "status",
                "current",
                "candidate",
                "selectorPolicy",
            ),
            data.keys,
        )
        assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals(1_700_000_000_555L, data.getValue("checkedAtEpochMs").jsonPrimitive.long)
        assertEquals("available", data.getValue("status").jsonPrimitive.content)
        val current = data.getValue("current").jsonObject
        assertEquals("3.26071312", current.getValue("versionName").jsonPrimitive.content)
        assertEquals(38193L, current.getValue("versionCode").jsonPrimitive.long)
        val candidate = data.getValue("candidate").jsonObject
        assertEquals("3.26071313", candidate.getValue("versionName").jsonPrimitive.content)
        assertEquals(38194L, candidate.getValue("versionCode").jsonPrimitive.long)
        assertEquals("app-app-release-vc38194.apk", candidate.getValue("fileName").jsonPrimitive.content)
        assertEquals(
            "https://github.com/Ryfferty/legado/releases/download/v/app-app-release-vc38194.apk",
            candidate.getValue("downloadUrl").jsonPrimitive.content,
        )
        assertEquals(
            "https://api.github.com/repos/Ryfferty/legado/releases/assets/9",
            candidate.getValue("assetUrl").jsonPrimitive.content,
        )
        assertEquals("12345678", candidate.getValue("size").jsonPrimitive.content)
        assertEquals(
            AppUpdateChecker.selectorPolicy(),
            data.getValue("selectorPolicy").jsonPrimitive.content,
        )
        assertTrue(data.getValue("selectorPolicy").jsonPrimitive.content.length <= 128)

        // Unknown top-level keys are rejected strictly.
        val invalid = tools.checkAppUpdateResult(buildJsonObject { put("force", true) })
        assertEquals(McpControlCodes.INVALID_REQUEST, invalid.codeName())
        assertTrue(invalid.isError == true)
        val invalidData = invalid.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), invalidData.keys)
        assertEquals("unknown-argument", invalidData.getValue("reason").jsonPrimitive.content)
    }
}
