package io.legado.app.ui.about

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.help.update.AppUpdateChecker
import io.legado.app.help.update.FORK_RELEASES_URL
import io.legado.app.help.update.UpdateCheckCache
import io.legado.app.help.update.UpdateCheckState
import io.legado.app.help.update.UpdateHttpResponse
import io.legado.app.help.update.UpdateReleaseHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * G3 fork update discovery device test.
 *
 * Injects a local mock release API (never touches real GitHub), clicks the stable
 * "check update" preference in AboutActivity and verifies the UpdateDialog shows
 * the discovered candidate, while older/same-version releases report latest
 * without a dialog. The mock client records every requested URL so the test can
 * assert the removed beta endpoint (`releases/tags/beta`) is never requested.
 */
@RunWith(AndroidJUnit4::class)
class ForkUpdateDiscoveryDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.applicationContext
    private val installed = AppConst.appInfo
    private lateinit var client: RecordingReleaseClient
    private var previousClient: UpdateReleaseHttpClient? = null
    private var scenario: ActivityScenario<AboutActivity>? = null

    @Before
    fun setUp() {
        AppUpdateChecker.clearLastCheckForTesting()
        client = RecordingReleaseClient()
        previousClient = AppUpdateChecker.setReleaseHttpClientForTesting(client)
        scenario = ActivityScenario.launch(AboutActivity::class.java)
        awaitAboutFragment()
    }

    @After
    fun tearDown() {
        scenario?.close()
        AppUpdateChecker.setReleaseHttpClientForTesting(previousClient)
        AppUpdateChecker.clearLastCheckForTesting()
    }

    @Test(timeout = 60_000)
    fun mockReleaseShowsNewerCandidateInUpdateDialog() {
        val candidateVersion = "3.99999999"
        val candidateFile = "app-app-universal-release.apk"
        client.responseBody = releasesJson(
            releaseJson(
                tag = candidateVersion,
                assets = listOf(assetJson(candidateFile)),
                body = "Fork update notes"
            )
        )

        clickCheckUpdate()
        val cache = awaitCache { it?.state == UpdateCheckState.AVAILABLE }
        assertEquals(candidateVersion, cache.versionName)
        assertNull(cache.versionCode)
        assertNull(cache.code)

        val dialog = requireNotNull(awaitUpdateDialog()) {
            "UpdateDialog must display the discovered candidate"
        }
        assertEquals(candidateVersion, dialog.arguments?.getString("newVersion"))
        assertEquals(candidateFile, dialog.arguments?.getString("name"))
        assertEquals(0L, requireNotNull(dialog.arguments).getLong("versionCode"))
        instrumentation.runOnMainSync {
            assertEquals(candidateVersion, dialog.binding.toolBar.title?.toString())
        }
        onView(withText(candidateVersion)).inRoot(isDialog()).check(matches(isDisplayed()))
        assertStableEndpointOnly()
    }

    @Test(timeout = 60_000)
    fun sameVersionReleaseReportsLatestWithoutDialog() {
        val sameCode = installed.versionCode
        assertTrue("installed version code must be readable", sameCode > 0L)
        client.responseBody = releasesJson(
            releaseJson(
                tag = installed.versionName,
                assets = listOf(assetJson("app-app-universal-release-vc$sameCode.apk"))
            )
        )

        clickCheckUpdate()
        val cache = awaitCache { it?.state == UpdateCheckState.LATEST }
        assertEquals(UpdateCheckState.LATEST, cache.state)
        assertNull(cache.versionName)
        assertNull(cache.versionCode)
        assertNull(cache.code)
        assertNoUpdateDialog()
        assertStableEndpointOnly()
    }

    @Test(timeout = 60_000)
    fun olderReleaseReportsLatestWithoutDialog() {
        val olderCode = (installed.versionCode - 1L).coerceAtLeast(1L)
        client.responseBody = releasesJson(
            releaseJson(
                tag = "3.00000001",
                assets = listOf(assetJson("app-app-universal-release-vc$olderCode.apk"))
            )
        )

        clickCheckUpdate()
        val cache = awaitCache { it?.state == UpdateCheckState.LATEST }
        assertEquals(UpdateCheckState.LATEST, cache.state)
        assertNoUpdateDialog()
        assertStableEndpointOnly()
    }

    @Test(timeout = 60_000)
    fun stableCheckRequestsOnlyForkReleasesEndpoint() {
        client.responseBody = "[]"

        clickCheckUpdate()
        val cache = awaitCache { it?.state == UpdateCheckState.LATEST }
        assertEquals(UpdateCheckState.LATEST, cache.state)
        assertEquals(listOf(FORK_RELEASES_URL), client.requestedUrls.toList())
        assertTrue(client.requestedUrls.none { it.contains("tags/beta") })
        assertTrue(client.requestedUrls.none { it.contains("/tags/") })
        assertNoUpdateDialog()
    }

    private fun assertStableEndpointOnly() {
        assertTrue(client.requestedUrls.isNotEmpty())
        assertTrue(client.requestedUrls.all { it == FORK_RELEASES_URL })
        assertTrue(client.requestedUrls.none { it.contains("tags/beta") })
        assertTrue(client.requestedUrls.none { it.contains("/tags/") })
    }

    private fun awaitAboutFragment() {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario?.onActivity { activity ->
                ready = activity.supportFragmentManager
                    .findFragmentByTag("aboutFragment") is AboutFragment
            }
            if (ready) return
            SystemClock.sleep(30)
        }
        fail("AboutFragment did not start")
    }

    private fun clickCheckUpdate() {
        instrumentation.waitForIdleSync()
        onView(withText(context.getString(R.string.check_update))).perform(click())
    }

    private fun awaitCache(
        predicate: (UpdateCheckCache?) -> Boolean
    ): UpdateCheckCache {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val cache = AppUpdateChecker.lastCheck()
            if (predicate(cache)) return cache!!
            SystemClock.sleep(30)
        }
        fail("update check did not reach expected cache state")
        throw AssertionError("update check did not reach expected cache state")
    }

    private fun awaitUpdateDialog(): UpdateDialog? {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            var found: UpdateDialog? = null
            scenario?.onActivity { activity ->
                val about = activity.supportFragmentManager
                    .findFragmentByTag("aboutFragment") as? AboutFragment
                found = about?.childFragmentManager?.fragments
                    ?.filterIsInstance<UpdateDialog>()
                    ?.firstOrNull { it.view != null }
            }
            val current = found
            if (current != null) return current
            SystemClock.sleep(30)
        }
        return null
    }

    private fun assertNoUpdateDialog() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(200)
        scenario!!.onActivity { activity ->
            val about = activity.supportFragmentManager
                .findFragmentByTag("aboutFragment") as? AboutFragment
            val dialog = about?.childFragmentManager?.fragments
                ?.filterIsInstance<UpdateDialog>()
                ?.firstOrNull()
            assertNull("latest check must not show UpdateDialog", dialog)
        }
    }

    private class RecordingReleaseClient : UpdateReleaseHttpClient {
        val requestedUrls = CopyOnWriteArrayList<String>()

        @Volatile
        var responseCode: Int = 200

        @Volatile
        var responseBody: String = "[]"

        override suspend fun get(url: String): UpdateHttpResponse {
            requestedUrls += url
            return if (url == FORK_RELEASES_URL) {
                UpdateHttpResponse(responseCode, responseBody)
            } else {
                UpdateHttpResponse(404, "")
            }
        }
    }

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
}
