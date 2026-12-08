package io.legado.app.help.pack

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.about.AboutLogExporter
import io.legado.app.utils.externalCache
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.diagnostics.PackLogStore
import io.legado.pack.diagnostics.PackSupportSnapshotPublisher
import io.legado.pack.diagnostics.PackSupportState
import io.legado.pack.diagnostics.SelfTestReportStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Batch 6 device acceptance for the extension branch of `logs.zip` (contracts
 * C1/C2/C3). It exercises the real production entry
 * ([AboutLogExporter.save], the body of the About page "save logs" action)
 * with an actually imported sample pack, real calls, two real self-tests and
 * a synthetic "latest existing" report saved through the real report store.
 *
 * The final backup zip is opened as a real archive; every entry (name and
 * decompressed bytes) is scanned for six synthetic sentinel categories. Safe
 * markers and the selected report runId must be present so an empty zip
 * cannot pass. Pack KV/cookies/code trees must not appear in any entry.
 */
@RunWith(AndroidJUnit4::class)
class PackSupportExportDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val packId = PackId.require("demo-device-profile")

    private val sentinelKey = "BATCH6-KEY-" + UUID.randomUUID()
    private val sentinelToken = "BATCH6-TOKEN-" + UUID.randomUUID()
    private val sentinelCookie = "BATCH6-COOKIE-" + UUID.randomUUID()
    private val sentinelBearer = "BATCH6-BEARER-" + UUID.randomUUID()
    private val sentinelPem = "BATCH6-PEM-" + UUID.randomUUID()
    private val sentinelUrl = "BATCH6-URL-" + UUID.randomUUID()
    private val allSentinels = listOf(
        sentinelKey,
        sentinelToken,
        sentinelCookie,
        sentinelBearer,
        sentinelPem,
        sentinelUrl,
    )

    private var originalBackupPath: String? = null
    private var originalRecordLog = false
    private var backupRoot: File = File(context.externalCache, "batch6-export-backup")

    @Before
    fun setUp() {
        originalBackupPath = AppConfig.backupPath
        originalRecordLog = AppConfig.recordLog
        AppConfig.recordLog = true
        cleanPackAndArtifacts()
    }

    @After
    fun tearDown() {
        try {
            runCatching { uninstallPack() }
            backupRoot.deleteRecursively()
            sentinelHostLog().delete()
            sentinelHostCrash().delete()
        } finally {
            AppConfig.backupPath = originalBackupPath
            AppConfig.recordLog = originalRecordLog
        }
    }

    @Test(timeout = 240_000)
    fun activePackLogsAndLatestExistingReportReachTheSavedZipWithoutSentinelLeak() {
        val info = importSamplePack()
        // A real call makes the pack active (C1) and writes a completed event.
        val probe = invokeJson("probe")
        assertTrue("demo pack probe result is missing", probe.has("overrides") || probe.has("passthrough"))

        val firstReport = runBlocking { PackHost.manager.selfTest(packId) }
        val secondReport = runBlocking { PackHost.manager.selfTest(packId) }
        assertTrue(firstReport.passed)
        assertTrue(secondReport.passed)

        val layout = PackStorageLayout(PackHost.packsRoot)
        val reportStore = SelfTestReportStore(layout)
        val fakeRunId = "batch6latest" + System.currentTimeMillis().toString(16)
        val fakeReport = SelfTestReport(
            runId = fakeRunId,
            packRef = info.ref,
            startedAtEpochMs = System.currentTimeMillis() - 1_000,
            finishedAtEpochMs = System.currentTimeMillis(),
            cases = listOf(
                SelfTestCaseResult(
                    name = "case-safe",
                    status = SelfTestStatus.PASS,
                    message = "Authorization: Bearer $sentinelBearer",
                    dataJson = """{"token":"$sentinelToken","visible":"report-marker"}""",
                    elapsedMs = 1,
                ),
            ),
            metrics = PackMetrics(elapsedMs = 1),
        )
        assertTrue(reportStore.save(fakeReport) == null)
        assertEquals(fakeRunId, PackHost.manager.selfTestReport(packId, null)?.runId)

        // Sentinel injection into pack sinks that must never be exported raw.
        val packLogStore = PackLogStore(layout, PackResourceLimits())
        packLogStore.log(packId, PackLogLevel.INFO, "BATCH6-PACK-LOG-MARKER")
        packLogStore.log(packId, PackLogLevel.INFO, "Authorization: Bearer $sentinelBearer")
        packLogStore.log(packId, PackLogLevel.INFO, "cookie=$sentinelCookie apiKey=$sentinelKey")
        val kvDir = File(layout.packDir(packId), "kv")
        kvDir.mkdirs()
        File(kvDir, "batch6-sentinel.txt").writeText(
            "key=$sentinelKey\ntoken=$sentinelToken\ncookie=$sentinelCookie\n",
        )
        val cookieDir = File(layout.packDir(packId), "cookies")
        cookieDir.mkdirs()
        File(cookieDir, "batch6-cookies.json").writeText(
            """{"cookie":"$sentinelCookie","token":"$sentinelToken"}""",
        )

        // Host three-source sentinels: staged copies must be redacted while the
        // originals stay untouched.
        val hostLogFile = sentinelHostLog()
        hostLogFile.parentFile?.mkdirs()
        hostLogFile.writeText(
            buildString {
                appendLine("BATCH6-HOST-LOG-MARKER")
                appendLine("Authorization: Bearer $sentinelBearer")
                appendLine("Cookie: sid=$sentinelCookie")
                appendLine("apiKey=$sentinelKey")
                appendLine("https://user:pass@example.invalid/path?token=$sentinelUrl")
                appendLine("-----BEGIN PRIVATE KEY-----")
                appendLine(sentinelPem)
                appendLine("-----END PRIVATE KEY-----")
            },
        )
        val hostCrashFile = sentinelHostCrash()
        hostCrashFile.parentFile?.mkdirs()
        hostCrashFile.writeText(
            "BATCH6-HOST-CRASH-MARKER\nCookie: sid=$sentinelCookie\nsecret=$sentinelToken\n",
        )
        android.util.Log.e(
            "batch6-export",
            "BATCH6-LOGCAT-MARKER Bearer $sentinelBearer cookie=$sentinelCookie url=https://example.invalid/?q=$sentinelUrl",
        )
        SystemClock.sleep(500)

        backupRoot = File(context.externalCache, "batch6-export-backup")
        backupRoot.deleteRecursively()
        backupRoot.mkdirs()
        AppConfig.backupPath = Uri.fromFile(backupRoot).toString()

        val runIdsBefore = selfTestRunIds(layout)
        runBlocking { AboutLogExporter.save() }
        val runIdsAfter = selfTestRunIds(layout)
        assertEquals(
            "export must not execute a new self-test",
            runIdsBefore,
            runIdsAfter,
        )

        val zipFile = File(backupRoot, "logs.zip")
        assertTrue("logs.zip was not written to the backup directory", zipFile.isFile)
        val entryNames = ZipFile(zipFile).use { zip ->
            Collections.list(zip.entries()).map { it.name }
        }
        assertTrue(entryNames.contains("logs/${hostLogFile.name}"))
        assertTrue(entryNames.contains("crash/${hostCrashFile.name}"))
        assertTrue(entryNames.contains("logcat.txt"))
        assertTrue(entryNames.any { it.startsWith("pack-logs/${packId.value}/") })
        assertTrue(
            "selected latest report must be the pointer report",
            entryNames.contains("pack-reports/${packId.value}/$fakeRunId.json"),
        )
        assertTrue(entryNames.contains(PackLogExportFileName))
        assertTrue(
            "pack private trees must never be copied",
            entryNames.none {
                it.contains("/kv/") || it.contains("/cookies/") || it.contains("/code/")
            },
        )
        assertEquals("duplicate entries are not allowed", entryNames.size, entryNames.toSet().size)
        assertTrue(entryNames.none { it.startsWith("/") || it.contains("..") })

        val allText = ZipFile(zipFile).use { zip ->
            buildString {
                Collections.list(zip.entries()).forEach { entry ->
                    zip.getInputStream(entry).bufferedReader().use { append(it.readText()) }
                }
            }
        }
        allSentinels.forEach { sentinel ->
            assertFalse(
                "sentinel category must not appear in the final backup zip",
                allText.contains(sentinel),
            )
        }
        assertTrue("host log safe marker missing", allText.contains("BATCH6-HOST-LOG-MARKER"))
        assertTrue("host crash safe marker missing", allText.contains("BATCH6-HOST-CRASH-MARKER"))
        assertTrue("pack log safe marker missing", allText.contains("BATCH6-PACK-LOG-MARKER"))
        assertTrue("report safe marker missing", allText.contains("report-marker"))
        assertTrue("selected report runId missing", allText.contains(fakeRunId))
        assertTrue("staged URL host should stay visible", allText.contains("https://example.invalid"))

        // The host originals stay unchanged (only staged copies are redacted).
        assertTrue(hostLogFile.readText().contains(sentinelBearer))
        assertTrue(hostCrashFile.readText().contains(sentinelCookie))

        // C1: the completed self-test event is visible and is not left ACTIVE.
        val entry = PackSupportSnapshotPublisher.current()?.entries
            ?.firstOrNull { it.packId == packId.value }
        assertNotNull("active pack entry missing after real self-tests", entry)
        assertTrue(
            "last event should be the completed self-test",
            entry!!.lastEventType == io.legado.pack.diagnostics.PackSupportEventType.SELF_TEST &&
                entry.state == PackSupportState.COMPLETED,
        )

        uninstallPack()
        assertTrue(
            "uninstalled pack must leave the active snapshot",
            PackSupportSnapshotPublisher.current()?.entries
                ?.none { it.packId == packId.value } != false,
        )
        val remainingDirs = PackHost.packsRoot.listFiles { file ->
            file.isDirectory && !file.name.startsWith(".")
        }.orEmpty()
        if (remainingDirs.isEmpty()) {
            assertFalse("an empty packs root must not count as an extension trace", PackHost.hasPackTrace())
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun importSamplePack(): PackInfo {
        val bytes = instrumentation.context.assets
            .open("demo-device-profile/demo-device-profile.zip")
            .use { it.readBytes() }
        return runBlocking {
            val preview = PackHost.manager.prepareImport(
                ByteArrayInputStream(bytes),
                PackImportHint(fileName = "demo-device-profile.zip"),
            )
            PackHost.manager.commitImport(
                preview.token,
                PackGrant(permissionHash = preview.permissionHash),
            )
        }
    }

    private fun invokeJson(command: String, arg: JSONObject? = null): JSONObject {
        val result: PackResult = runBlocking {
            PackHost.manager.invoke(
                packId,
                command,
                arg?.toString() ?: "",
                PackCaller.Host,
                timeoutMs = 20_000,
            )
        }
        if (result.isError) {
            throw AssertionError(
                "pack command $command failed: ${result.code} ${result.message}",
            )
        }
        return JSONObject(result.dataJson ?: "{}")
    }

    private fun selfTestRunIds(layout: PackStorageLayout): List<String> =
        layout.selfTestDir(packId)
            .listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()

    private fun sentinelHostLog(): File =
        File(File(context.externalCache, "logs"), "batch6-sentinel.log")

    private fun sentinelHostCrash(): File =
        File(File(context.externalCache, "crash"), "batch6-sentinel-crash.log")

    private fun uninstallPack() {
        runBlocking { PackHost.manager.uninstall(packId) }
    }

    private fun cleanPackAndArtifacts() {
        runCatching { uninstallPack() }
        sentinelHostLog().delete()
        sentinelHostCrash().delete()
        runCatching {
            backupRoot = File(context.externalCache, "batch6-export-backup")
            backupRoot.deleteRecursively()
        }
    }

    private companion object {
        const val PackLogExportFileName = PackLogExport.SUMMARY_FILE_NAME
    }
}
