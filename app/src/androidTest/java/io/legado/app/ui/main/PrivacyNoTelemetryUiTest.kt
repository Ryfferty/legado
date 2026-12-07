package io.legado.app.ui.main

import android.content.pm.PackageManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.help.config.LocalConfig
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-level guard for the batch-5 privacy cleanup.
 *
 * Verifies on a real installed APK that no Firebase/Measurement/DataTransport
 * component is registered, that the packaged privacy policy asset carries the
 * approved telemetry-free text, and that the first-run privacy dialog still
 * enforces the existing agree/refuse contract without silently granting consent.
 */
@RunWith(AndroidJUnit4::class)
class PrivacyNoTelemetryUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private val savedPrivacy = LocalConfig.all["privacyPolicyOk"]
    private val savedVersionCode = LocalConfig.all["appVersionCode"]
    private val savedPassword = LocalConfig.all["password"]

    @After
    fun restorePreferences() {
        LocalConfig.edit().apply {
            when (val value = savedPrivacy) {
                is Boolean -> putBoolean("privacyPolicyOk", value)
                else -> remove("privacyPolicyOk")
            }
            when (val value = savedVersionCode) {
                is Long -> putLong("appVersionCode", value)
                else -> remove("appVersionCode")
            }
            when (val value = savedPassword) {
                is String -> putString("password", value)
                else -> remove("password")
            }
        }.commit()
    }

    @Test
    fun packageRegistersNoTelemetryComponents() {
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
                PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS,
        )
        val componentNames = buildList {
            packageInfo.activities?.forEach { add(it.name) }
            packageInfo.services?.forEach { add(it.name) }
            packageInfo.receivers?.forEach { add(it.name) }
            packageInfo.providers?.forEach { add(it.name) }
        }
        assertTrue("no components enumerated for ${context.packageName}", componentNames.isNotEmpty())
        val telemetryComponents = componentNames.filter { name ->
            TelemetryComponentPrefixes.any(name::contains)
        }
        assertTrue(
            "telemetry components registered in ${context.packageName}: $telemetryComponents",
            telemetryComponents.isEmpty(),
        )
    }

    @Test
    fun installedPrivacyPolicyAssetHasNoTelemetryText() {
        val policy = context.assets.open("privacyPolicy.md")
            .bufferedReader()
            .use { it.readText() }
        assertFalse(
            "installed privacyPolicy.md must not mention firebase",
            policy.contains("firebase", ignoreCase = true),
        )
        assertTrue(
            "installed privacyPolicy.md must carry the approved first line",
            policy.contains("本应用没有服务端,不收集任何用户信息."),
        )
        assertTrue(
            "installed privacyPolicy.md must keep the WebDAV statement",
            policy.contains("webDav", ignoreCase = true),
        )
        assertTrue(
            "installed privacyPolicy.md must keep the storage statement",
            policy.contains("存储权限"),
        )
        assertTrue(
            "installed privacyPolicy.md must keep the js risk statement",
            policy.contains("内置js引擎"),
        )
    }

    @Test
    fun firstRunPrivacyDialogShowsApprovedPolicyAndRefusalKeepsConsentUnset() {
        LocalConfig.edit().putBoolean("privacyPolicyOk", false).commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withText(R.string.agree)).check(matches(isDisplayed()))
            onView(withText(R.string.refuse)).check(matches(isDisplayed()))
            onView(withText(containsString("本应用没有服务端,不收集任何用户信息.")))
                .check(matches(isDisplayed()))
            onView(withText(R.string.refuse)).perform(click())
        }
        assertFalse(
            "refusing the privacy policy must not persist consent",
            LocalConfig.privacyPolicyOk,
        )
    }

    @Test
    fun firstRunPrivacyAgreementRecordsConsent() {
        // Normalize the remaining first-run chain so only the privacy dialog is shown.
        LocalConfig.edit()
            .putBoolean("privacyPolicyOk", false)
            .putString("password", "")
            .putLong("appVersionCode", AppConst.appInfo.versionCode)
            .commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withText(R.string.agree)).check(matches(isDisplayed()))
            onView(withText(containsString("本应用没有服务端,不收集任何用户信息.")))
                .check(matches(isDisplayed()))
            onView(withText(R.string.agree)).perform(click())
        }
        assertTrue(
            "accepting the privacy policy must persist consent",
            LocalConfig.privacyPolicyOk,
        )
    }

    private companion object {
        val TelemetryComponentPrefixes = listOf(
            "com.google.firebase",
            "com.google.android.gms.measurement",
            "com.google.android.datatransport",
        )
    }
}