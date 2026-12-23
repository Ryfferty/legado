package io.legado.app.help.update

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class AppUpdateCheckerTest {

    private var previousClient: UpdateReleaseHttpClient? = null

    @Before
    fun resetCache() {
        AppUpdateChecker.clearLastCheckForTesting()
    }

    @After
    fun restoreState() {
        AppUpdateChecker.setReleaseHttpClientForTesting(previousClient)
        AppUpdateChecker.clearLastCheckForTesting()
    }

    @Test
    fun selectorPolicyIsBoundedAndDescribesStableForkSelection() {
        val policy = AppUpdateChecker.selectorPolicy()
        assertEquals(AppUpdateChecker.SELECTOR_POLICY, policy)
        assertTrue(policy.isNotBlank())
        assertTrue("selectorPolicy must be <= 128 chars, was ${policy.length}", policy.length <= 128)
        assertTrue(policy.contains("no-variant-filter"))
        assertTrue(policy.contains("stable+apk+abi+newer"))
    }

    @Test
    fun injectedDeviceSnapshotDrivesNoArgCheck() = runBlocking {
        val previousDevice = AppUpdateChecker.setDeviceSnapshotForTesting(
            UpdateDeviceSnapshot(
                versionName = "3.26071312",
                versionCode = 38193L,
                supportedAbis = listOf("x86_64", "x86"),
                appVariant = AppVariant.OFFICIAL
            )
        )
        try {
            install {
                ok(
                    releasesJson(
                        releaseJson(
                            "3.26071313",
                            listOf(assetJson("app-app-universal-release-vc38194.apk"))
                        )
                    )
                )
            }
            val outcome = AppUpdateChecker.checkNow(checkedAtEpochMs = 1_700_000_000_999L)
            assertTrue(outcome is UpdateCheckOutcome.Available)
            val candidate = (outcome as UpdateCheckOutcome.Available).candidate
            assertEquals("app-app-universal-release-vc38194.apk", candidate.name)
            val cache = AppUpdateChecker.lastCheck()!!
            assertEquals(1_700_000_000_999L, cache.atEpochMs)
            assertEquals(UpdateCheckState.AVAILABLE, cache.state)
            assertEquals("3.26071313", cache.versionName)
            assertEquals(38194L, cache.versionCode)
        } finally {
            AppUpdateChecker.setDeviceSnapshotForTesting(previousDevice)
        }
    }

    @Test
    fun lastCheckIsNullBeforeAnyCheckAndCacheReadsDoNotTouchNetwork() {
        val client = install { error("cache read must not trigger HTTP") }
        assertNull(AppUpdateChecker.lastCheck())
        assertTrue(client.requestedUrls.isEmpty())
        // Reading repeatedly stays offline and null before the first check.
        assertNull(AppUpdateChecker.lastCheck())
        assertTrue(client.requestedUrls.isEmpty())
    }

    @Test
    fun mockForkReleaseJsonSelectsUpdateUnderOfficialVariant() = runBlocking {
        val client = install {
            ok(releasesJson(releaseJson("3.26071313", listOf(assetJson("app-app-release.apk")))))
        }
        val outcome = check(appVariant = AppVariant.OFFICIAL, checkedAtEpochMs = 1_700_000_000_123L)
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val candidate = (outcome as UpdateCheckOutcome.Available).candidate
        assertEquals("app-app-release.apk", candidate.name)
        assertEquals("3.26071313", candidate.versionName)
        assertEquals(
            "https://github.com/Ryfferty/legado/releases/download/v/app-app-release.apk",
            candidate.downloadUrl
        )
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(1_700_000_000_123L, cache.atEpochMs)
        assertEquals(UpdateCheckState.AVAILABLE, cache.state)
        assertEquals("available", cache.state.wireValue)
        assertEquals("3.26071313", cache.versionName)
        assertNull(cache.versionCode)
        assertNull(cache.code)
        assertEquals(listOf(FORK_RELEASES_URL), client.requestedUrls.toList())
    }

    @Test
    fun sameVersionArmAndUniversalPackagesFollowDeviceAbi() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071313",
                        listOf(
                            assetJson("app-app-release.apk"),
                            assetJson("app-app-universal-release.apk")
                        )
                    )
                )
            )
        }
        val armOutcome = check(supportedAbis = listOf("arm64-v8a", "armeabi-v7a"))
        assertTrue(armOutcome is UpdateCheckOutcome.Available)
        assertEquals(
            "app-app-release.apk",
            (armOutcome as UpdateCheckOutcome.Available).candidate.name
        )

        val x86Outcome = check(supportedAbis = listOf("x86_64", "x86"))
        assertTrue(x86Outcome is UpdateCheckOutcome.Available)
        assertEquals(
            "app-app-universal-release.apk",
            (x86Outcome as UpdateCheckOutcome.Available).candidate.name
        )
    }

    @Test
    fun draftAndPrereleaseReleasesAreIgnored() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071315",
                        listOf(assetJson("app-app-release-vc38199.apk")),
                        draft = true
                    ),
                    releaseJson(
                        "3.26071314",
                        listOf(assetJson("app-app-release-vc38198.apk")),
                        prerelease = true
                    ),
                    releaseJson(
                        "3.26071313",
                        listOf(assetJson("app-app-release-vc38194.apk"))
                    )
                )
            )
        }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val candidate = (outcome as UpdateCheckOutcome.Available).candidate
        assertEquals("app-app-release-vc38194.apk", candidate.name)
        assertEquals(38194L, candidate.versionCode)
        assertEquals(38194L, AppUpdateChecker.lastCheck()!!.versionCode)
    }

    @Test
    fun onlyDraftOrPrereleaseReleasesReportLatest() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071315",
                        listOf(assetJson("app-app-release-vc38199.apk")),
                        draft = true
                    ),
                    releaseJson(
                        "3.26071314",
                        listOf(assetJson("app-app-release-vc38198.apk")),
                        prerelease = true
                    )
                )
            )
        }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Latest)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.LATEST, cache.state)
        assertNull(cache.versionName)
        assertNull(cache.versionCode)
        assertNull(cache.code)
    }

    @Test
    fun olderReleaseReportsLatest() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071312",
                        listOf(assetJson("app-app-release-vc38192.apk"))
                    )
                )
            )
        }
        val outcome = check(
            currentVersionName = "3.26071313",
            currentVersionCode = 38193L
        )
        assertTrue(outcome is UpdateCheckOutcome.Latest)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.LATEST, cache.state)
        assertNull(cache.versionName)
        assertNull(cache.versionCode)
    }

    @Test
    fun missingVersionCodeFallsBackToVersionNameComparison() = runBlocking {
        install {
            ok(releasesJson(releaseJson("3.26071313", listOf(assetJson("app-app-release.apk")))))
        }
        val outcome = check(currentVersionName = "3.26071312", currentVersionCode = 38193L)
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val candidate = (outcome as UpdateCheckOutcome.Available).candidate
        assertEquals("app-app-release.apk", candidate.name)
        assertEquals("3.26071313", candidate.versionName)
        assertEquals(0L, candidate.versionCode)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.AVAILABLE, cache.state)
        assertEquals("3.26071313", cache.versionName)
        assertNull(cache.versionCode)
    }

    @Test
    fun sameVersionNameWithoutVersionCodeIsNotNewer() = runBlocking {
        install {
            ok(releasesJson(releaseJson("3.26071313", listOf(assetJson("app-app-release.apk")))))
        }
        val outcome = check(currentVersionName = "3.26071313", currentVersionCode = 38193L)
        assertTrue(outcome is UpdateCheckOutcome.Latest)
        assertEquals(UpdateCheckState.LATEST, AppUpdateChecker.lastCheck()!!.state)
    }

    @Test
    fun versionCodeAssetWinsOverConflictingMissingCodeAsset() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071314",
                        listOf(assetJson("app-app-release.apk"))
                    ),
                    releaseJson(
                        "3.26071313",
                        listOf(assetJson("app-app-release-vc38195.apk"))
                    )
                )
            )
        }
        val outcome = check(currentVersionName = "3.26071312", currentVersionCode = 38193L)
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val candidate = (outcome as UpdateCheckOutcome.Available).candidate
        assertEquals("app-app-release-vc38195.apk", candidate.name)
        assertEquals(38195L, candidate.versionCode)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals("3.26071313", cache.versionName)
        assertEquals(38195L, cache.versionCode)
    }

    @Test
    fun badAssetFilesAndUploadStatesAreIgnored() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071313",
                        listOf(
                            assetJson("app-app-release.txt"),
                            assetJson("app-app-release.apk", contentType = "text/plain"),
                            assetJson("app-app-release.apk", state = "starter")
                        )
                    )
                )
            )
        }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Latest)
        assertEquals(UpdateCheckState.LATEST, AppUpdateChecker.lastCheck()!!.state)
    }

    @Test
    fun malformedJsonFailsWithInvalidResponse() = runBlocking {
        install { ok("not a json array") }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        assertEquals(UpdateCheckCode.INVALID_RESPONSE, (outcome as UpdateCheckOutcome.Failed).code)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.FAILED, cache.state)
        assertEquals(UpdateCheckCode.INVALID_RESPONSE, cache.code)
        assertNull(cache.versionName)
        assertNull(cache.versionCode)
    }

    @Test
    fun httpErrorIsClassifiedAndCached() = runBlocking {
        install { UpdateHttpResponse(500, "") }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        val failure = outcome as UpdateCheckOutcome.Failed
        assertEquals(UpdateCheckCode.HTTP_ERROR, failure.code)
        assertTrue(failure.message.contains("(500)"))
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.FAILED, cache.state)
        assertEquals(UpdateCheckCode.HTTP_ERROR, cache.code)
    }

    @Test
    fun blankBodyFailsWithInvalidResponse() = runBlocking {
        install { UpdateHttpResponse(200, "   ") }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        assertEquals(UpdateCheckCode.INVALID_RESPONSE, (outcome as UpdateCheckOutcome.Failed).code)
        assertEquals(UpdateCheckCode.INVALID_RESPONSE, AppUpdateChecker.lastCheck()!!.code)
    }

    @Test
    fun networkFailureIsClassifiedAndCached() = runBlocking {
        install { throw IOException("offline") }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        assertEquals(UpdateCheckCode.NETWORK_ERROR, (outcome as UpdateCheckOutcome.Failed).code)
        assertEquals(UpdateCheckState.FAILED, AppUpdateChecker.lastCheck()!!.state)
        assertEquals(UpdateCheckCode.NETWORK_ERROR, AppUpdateChecker.lastCheck()!!.code)
    }

    @Test
    fun timeoutIsClassifiedAndCached() = runBlocking {
        install {
            delay(5_000)
            ok("[]")
        }
        val outcome = withTimeout(2_000) {
            check(timeoutMs = 50L)
        }
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        assertEquals(UpdateCheckCode.TIMEOUT, (outcome as UpdateCheckOutcome.Failed).code)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.FAILED, cache.state)
        assertEquals(UpdateCheckCode.TIMEOUT, cache.code)
    }

    @Test
    fun newerIncompatibleAbiReportsNoCompatibleAbiNotLatest() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071313",
                        listOf(assetJson("app-app-release-vc38194.apk"))
                    )
                )
            )
        }
        val outcome = check(
            currentVersionName = "3.26071312",
            currentVersionCode = 38193L,
            supportedAbis = listOf("x86_64", "x86")
        )
        assertTrue(outcome is UpdateCheckOutcome.Failed)
        val failure = outcome as UpdateCheckOutcome.Failed
        assertEquals(UpdateCheckCode.NO_COMPATIBLE_ABI, failure.code)
        assertEquals("3.26071313", failure.newerVersionName)
        assertEquals(38194L, failure.newerVersionCode)
        val cache = AppUpdateChecker.lastCheck()!!
        assertEquals(UpdateCheckState.FAILED, cache.state)
        assertEquals(UpdateCheckCode.NO_COMPATIBLE_ABI, cache.code)
        assertEquals("3.26071313", cache.versionName)
        assertEquals(38194L, cache.versionCode)
        assertNotNull(cache.code)
    }

    @Test
    fun compatibleOlderPackageWinsOverIncompatibleNewerPackage() = runBlocking {
        install {
            ok(
                releasesJson(
                    releaseJson(
                        "3.26071314",
                        listOf(assetJson("app-app-release-vc38196.apk"))
                    ),
                    releaseJson(
                        "3.26071313",
                        listOf(assetJson("app-app-universal-release-vc38194.apk"))
                    )
                )
            )
        }
        val outcome = check(
            currentVersionName = "3.26071312",
            currentVersionCode = 38193L,
            supportedAbis = listOf("x86_64")
        )
        assertTrue(outcome is UpdateCheckOutcome.Available)
        val candidate = (outcome as UpdateCheckOutcome.Available).candidate
        assertEquals("app-app-universal-release-vc38194.apk", candidate.name)
        assertEquals(38194L, candidate.versionCode)
    }

    @Test
    fun stableCheckRequestsOnlyForkReleasesEndpoint() = runBlocking {
        val client = install { ok("[]") }
        val outcome = check()
        assertTrue(outcome is UpdateCheckOutcome.Latest)
        assertEquals(listOf(FORK_RELEASES_URL), client.requestedUrls.toList())
        assertEquals(
            "https://api.github.com/repos/Ryfferty/legado/releases?per_page=30",
            client.requestedUrls.single()
        )
        assertFalse(client.requestedUrls.any { it.contains("tags/beta") })
        assertFalse(client.requestedUrls.any { it.contains("/tags/") })
    }

    private fun install(
        handler: suspend (String) -> UpdateHttpResponse
    ): RecordingReleaseClient {
        val client = RecordingReleaseClient(handler)
        previousClient = AppUpdateChecker.setReleaseHttpClientForTesting(client)
        return client
    }

    private suspend fun check(
        currentVersionName: String = "3.26071312",
        currentVersionCode: Long = 38193L,
        supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
        appVariant: AppVariant = AppVariant.OFFICIAL,
        timeoutMs: Long = UPDATE_CHECK_TIMEOUT_MS,
        checkedAtEpochMs: Long = 1_700_000_000_000L
    ): UpdateCheckOutcome {
        return AppUpdateChecker.checkNow(
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            supportedAbis = supportedAbis,
            appVariant = appVariant,
            timeoutMs = timeoutMs,
            checkedAtEpochMs = checkedAtEpochMs
        )
    }

    private fun ok(body: String) = UpdateHttpResponse(200, body)

    private fun releasesJson(vararg releases: String): String =
        "[${releases.joinToString(",")}]"

    private fun releaseJson(
        tag: String,
        assets: List<String>,
        prerelease: Boolean = false,
        draft: Boolean = false,
        body: String = "release notes"
    ): String {
        return """{"tag_name":"$tag","name":"$tag","prerelease":$prerelease,""" +
            """"draft":$draft,"body":"$body","assets":[${assets.joinToString(",")}]}"""
    }

    private fun assetJson(
        name: String,
        contentType: String = "application/vnd.android.package-archive",
        state: String = "uploaded",
        size: Long = 12_345_678L,
        createdAt: String = "2026-08-09T18:12:00Z"
    ): String {
        return """{"url":"https://api.github.com/repos/Ryfferty/legado/releases/assets/1",""" +
            """"id":1,"name":"$name","content_type":"$contentType","state":"$state",""" +
            """"size":$size,"download_count":0,"created_at":"$createdAt",""" +
            """"browser_download_url":"https://github.com/Ryfferty/legado/releases/download/v/$name"}"""
    }

    private class RecordingReleaseClient(
        private val handler: suspend (String) -> UpdateHttpResponse
    ) : UpdateReleaseHttpClient {
        val requestedUrls = CopyOnWriteArrayList<String>()

        override suspend fun get(url: String): UpdateHttpResponse {
            requestedUrls += url
            return handler(url)
        }
    }
}
