package io.legado.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guard for the batch-5 privacy cleanup: the host app must not carry
 * Firebase/Google Analytics wiring, generated config, or telemetry components.
 *
 * Plain JVM test: it only reads repository files and never touches build outputs,
 * the Android framework, or external processes.
 */
class PrivacyNoTelemetryContractTest {

    @Test
    fun appBuildGradleHasNoFirebaseOrGoogleServices() {
        val appBuild = readRepositoryFile("app/build.gradle")
        assertFalse(
            "app/build.gradle must not reference firebase",
            appBuild.contains("firebase", ignoreCase = true),
        )
        assertFalse(
            "app/build.gradle must not reference google-services",
            appBuild.contains("google-services", ignoreCase = true),
        )
    }

    @Test
    fun versionCatalogHasNoFirebaseOrGoogleServices() {
        val versionCatalog = readRepositoryFile("gradle/libs.versions.toml")
        assertFalse(
            "gradle/libs.versions.toml must not reference firebase",
            versionCatalog.contains("firebase", ignoreCase = true),
        )
        assertFalse(
            "gradle/libs.versions.toml must not reference google-services",
            versionCatalog.contains("google-services", ignoreCase = true),
        )
    }

    @Test
    fun googleServicesJsonIsRemoved() {
        val googleServicesConfig = File(repositoryRoot(), "app/google-services.json")
        assertFalse(
            "app/google-services.json must be removed; found ${googleServicesConfig.absolutePath}",
            googleServicesConfig.exists(),
        )
    }

    @Test
    fun sourceManifestHasNoTelemetryComponents() {
        val manifest = readRepositoryFile("app/src/main/AndroidManifest.xml")
        listOf("firebase", "measurement", "datatransport").forEach { keyword ->
            assertFalse(
                "app/src/main/AndroidManifest.xml must not reference $keyword",
                manifest.contains(keyword, ignoreCase = true),
            )
        }
    }

    @Test
    fun productionSourcesHaveNoFirebaseReferences() {
        val sourceRoot = File(repositoryRoot(), "app/src/main/java")
        assertTrue(
            "production source root is missing: ${sourceRoot.absolutePath}",
            sourceRoot.isDirectory,
        )
        val offenders = sourceRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .filter { it.readText().contains("com.google.firebase", ignoreCase = true) }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
            .toList()
        assertTrue(
            "production sources must not reference com.google.firebase: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun privacyPolicyAssetMatchesApprovedTextAndBothEntriesUseIt() {
        val policy = readRepositoryFile("app/src/main/assets/privacyPolicy.md")
            .replace("\r\n", "\n")
        assertFalse(
            "privacyPolicy.md must not mention firebase",
            policy.contains("firebase", ignoreCase = true),
        )
        assertEquals("privacyPolicy.md must match the approved text", ApprovedPrivacyPolicy, policy)
        val mainActivity = readRepositoryFile("app/src/main/java/io/legado/app/ui/main/MainActivity.kt")
        assertTrue(
            "first-run entry must read privacyPolicy.md",
            mainActivity.contains("assets.open(\"privacyPolicy.md\")"),
        )
        val aboutFragment = readRepositoryFile("app/src/main/java/io/legado/app/ui/about/AboutFragment.kt")
        assertTrue(
            "about entry must read the same privacyPolicy.md asset",
            aboutFragment.contains("showMdFile(getString(R.string.privacy_policy), \"privacyPolicy.md\")"),
        )
    }

    @Test
    fun consentReadStillGuardsFirstRunAndIsNeverResetToFalse() {
        val localConfig = readRepositoryFile("app/src/main/java/io/legado/app/help/config/LocalConfig.kt")
        assertTrue(
            "consent key must stay compatible with stored preferences",
            localConfig.contains("getBoolean(\"privacyPolicyOk\")"),
        )
        val mainActivity = readRepositoryFile("app/src/main/java/io/legado/app/ui/main/MainActivity.kt")
        assertFalse(
            "production code must not reset stored consent",
            mainActivity.contains("privacyPolicyOk = false"),
        )
        val privacyFunction = mainActivity.indexOf("private suspend fun privacyPolicy()")
        val existingConsentCheck =
            mainActivity.indexOf("if (LocalConfig.privacyPolicyOk)", privacyFunction)
        val assetRead = mainActivity.indexOf("assets.open(\"privacyPolicy.md\")", privacyFunction)
        assertTrue("privacyPolicy() must exist", privacyFunction >= 0)
        assertTrue(
            "stored consent must be checked before showing the dialog",
            existingConsentCheck > privacyFunction,
        )
        assertTrue(
            "the asset must only be read when consent is missing",
            assetRead > existingConsentCheck,
        )
    }

    private fun readRepositoryFile(relativePath: String): String {
        val file = File(repositoryRoot(), relativePath)
        assertTrue("missing repository file: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun repositoryRoot(): File {
        val userDirectory = File(
            requireNotNull(System.getProperty("user.dir")) { "user.dir is not set" }
        ).absoluteFile
        var candidate: File? = userDirectory
        repeat(8) {
            val current = candidate
            if (current != null && File(current, "gradle/libs.versions.toml").isFile) {
                return current
            }
            candidate = current?.parentFile
        }
        error("cannot locate repository root above $userDirectory")
    }

    private companion object {
        val ApprovedPrivacyPolicy = listOf(
            "* 本应用没有服务端,不收集任何用户信息.",
            "* 本应用网络同步和备份采用webDav协议,由用户自己提供同步服务.",
            "* 存储权限用来打开本地文件和本地备份恢复.",
            "* 本应用为开源软件,内置js引擎,因书源调用js发生的任何问题由用户自行承担.",
        ).joinToString("\n")
    }
}