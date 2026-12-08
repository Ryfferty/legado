package io.legado.app.help.pack

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runner.Runner
import org.junit.runner.manipulation.Filter
import org.junit.runner.manipulation.Filterable
import org.junit.runner.manipulation.NoTestsRemainException
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunNotifier
import java.io.File

/**
 * Batch 6 test-only real-crash probe and verifier (C6).
 *
 * Why a custom JUnit [Runner]: AGP's manifest merger keeps exactly one
 * `<instrumentation>` entry for the app under test (the configured
 * AndroidJUnitRunner), so a second standalone instrumentation cannot be
 * declared from `androidTest`. This class therefore stays inside the normal
 * test APK, but contributes **zero test cases unless the mainline passes an
 * explicit mode argument**. The full connected suite (no `-e mode`) sees an
 * empty suite and never kills the target process.
 *
 * Probe (default entry; targetPackage io.legado.ryz):
 * ```
 * adb -P 5038 shell am instrument -w \
 *   -e class io.legado.app.help.pack.PackCrashProbeDeviceTest \
 *   -e mode probe -e probeMarker <unique-marker> \
 *   io.legado.ryz.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 * The runner writes a pre-crash pid/time record, then a controlled non-main
 * thread throws an uncaught `RuntimeException`. The production `CrashHandler`
 * (installed by `Application.onCreate`) writes the crash file to
 * externalCacheDir/crash and the default handler chain kills the process.
 * Expected: `am instrument` reports process death / `INSTRUMENTATION_FAILED`;
 * a returned test result (`process-still-alive`) is a failure.
 *
 * Verifier (fresh process, normal app start; no emulator restart):
 * ```
 * adb -P 5038 shell am instrument -w \
 *   -e class io.legado.app.help.pack.PackCrashProbeDeviceTest \
 *   -e mode verify -e probeMarker <unique-marker> \
 *   io.legado.ryz.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 * Expected: exit 0, `OK (1 test)`, and
 * `<external-cache>/batch6-pack-crash-probe/<marker>.verified` containing the
 * matched crash file, the previous pid and a different current pid.
 */
@RunWith(PackCrashProbeRunner::class)
class PackCrashProbeDeviceTest

/**
 * Runner that only materializes a case for an explicit probe/verify mode.
 * Without `-e mode` it reports an empty suite so the full connected run is
 * unaffected.
 */
class PackCrashProbeRunner(private val testClass: Class<*>) : Runner(), Filterable {

    private val arguments: Bundle? =
        runCatching { InstrumentationRegistry.getArguments() }.getOrNull()
    private val mode: String? = arguments?.getString(ARG_MODE)?.trim()?.lowercase()

    private val active: Boolean = mode == MODE_PROBE || mode == MODE_VERIFY

    override fun getDescription(): Description {
        val suite = Description.createSuiteDescription(testClass)
        if (active) {
            suite.addChild(
                Description.createTestDescription(testClass, "pack-crash-${mode ?: MODE_PROBE}"),
            )
        }
        return suite
    }

    /**
     * JUnit counts a leaf [Description] (including the empty suite returned above when
     * inactive) as one test via [Description.testCount]. AndroidJUnitRunner publishes
     * that count as `numtests`, so an inactive probe left in the full suite makes the
     * connected run schedule 390 tests while only 389 produce results, and Gradle fails
     * with `Test run failed to complete. Expected 390 tests, received 389`.
     *
     * Throwing [NoTestsRemainException] here removes this zero-test runner from the
     * already-filtered suite (`ParentRunner.filter` drops children that report this),
     * so the full connected run schedules exactly the real tests. The probe/verify
     * commands pass `-e mode`, which makes [active] true and the runner stay selected.
     */
    override fun filter(filter: Filter) {
        if (!active) throw NoTestsRemainException()
    }

    override fun run(notifier: RunNotifier) {
        val mode = this.mode ?: return
        if (mode != MODE_PROBE && mode != MODE_VERIFY) return
        val description = getDescription().children.first()
        notifier.fireTestStarted(description)
        try {
            val marker = sanitizedMarker(arguments?.getString(ARG_MARKER))
            if (mode == MODE_VERIFY) {
                verify(marker)
            } else {
                probe(marker)
            }
            notifier.fireTestFinished(description)
        } catch (failure: Throwable) {
            notifier.fireTestFailure(Failure(description, failure))
        }
    }

    private fun probe(marker: String) {
        val startedAt = System.currentTimeMillis()
        writeStartedRecord(marker, startedAt, android.os.Process.myPid())
        val crashThread = Thread(
            {
                throw RuntimeException("batch6 pack crash probe marker=$marker")
            },
            "batch6-pack-crash-probe",
        )
        crashThread.start()
        // The production handler chain must kill the process. Reaching this
        // line means it did not run, which is a test failure.
        try {
            Thread.sleep(PROBE_WAIT_MS)
        } catch (_: InterruptedException) {
        }
        throw AssertionError(
            "process-still-alive: CrashHandler/default-handler chain did not kill the process",
        )
    }

    private fun verify(marker: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val externalCache = instrumentation.targetContext.externalCacheDir
            ?: throw AssertionError("external cache directory is unavailable")
        val startedFile = File(File(externalCache, STARTED_DIR), "$marker.started")
        if (!startedFile.isFile) {
            throw AssertionError("started record is missing: ${startedFile.name}")
        }
        val started = parseStarted(startedFile.readText())
        val startedAt = started["startedAt"]?.toLongOrNull()
            ?: throw AssertionError("started record has no startedAt")
        val previousPid = started["pid"]?.toIntOrNull()
            ?: throw AssertionError("started record has no pid")
        if (started["marker"] != marker) {
            throw AssertionError("started record marker mismatch")
        }
        val currentPid = android.os.Process.myPid()
        if (currentPid == previousPid) {
            throw AssertionError(
                "verifier runs in the pre-crash process; process death was not proven",
            )
        }
        val crashDir = File(externalCache, "crash")
        val matches = crashDir.listFiles()
            ?.filter { it.isFile && it.lastModified() >= startedAt }
            ?.filter { file -> runCatching { file.readText().contains(marker) }.getOrDefault(false) }
            .orEmpty()
            .sortedBy { it.name }
        if (matches.isEmpty()) {
            throw AssertionError("no crash file with the probe marker after the recorded start")
        }
        val crashFile = matches.first()
        val crashText = crashFile.readText()
        if (!crashText.contains("java.lang.RuntimeException")) {
            throw AssertionError("crash file does not contain the RuntimeException header")
        }
        val verified = File(File(externalCache, STARTED_DIR), "$marker.verified")
        verified.writeText(
            buildString {
                appendLine("marker=$marker")
                appendLine("crashFile=${crashFile.name}")
                appendLine("previousPid=$previousPid")
                appendLine("currentPid=$currentPid")
                appendLine("startedAt=$startedAt")
            },
        )
        android.util.Log.i(
            VERIFIER_LOG_TAG,
            "verifier=OK marker=$marker crashFile=${crashFile.name} " +
                "previousPid=$previousPid currentPid=$currentPid",
        )
    }

    private fun writeStartedRecord(marker: String, startedAt: Long, pid: Int) {
        val externalCache = InstrumentationRegistry.getInstrumentation().targetContext.externalCacheDir
            ?: throw AssertionError("external cache directory is unavailable")
        val directory = File(externalCache, STARTED_DIR)
        if (!directory.exists()) directory.mkdirs()
        if (directory.isDirectory) {
            File(directory, "$marker.started").writeText(
                "marker=$marker\npid=$pid\nstartedAt=$startedAt\n",
            )
        }
    }

    private fun parseStarted(text: String): Map<String, String> =
        text.lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }
            .toMap()

    private fun sanitizedMarker(raw: String?): String {
        val candidate = raw?.trim()
        return if (candidate != null && MARKER.matches(candidate)) candidate else DEFAULT_MARKER
    }

    companion object {
        const val ARG_MARKER = "probeMarker"
        const val ARG_MODE = "mode"
        const val MODE_PROBE = "probe"
        const val MODE_VERIFY = "verify"
        const val STARTED_DIR = "batch6-pack-crash-probe"
        const val DEFAULT_MARKER = "batch6-crash-probe-default"
        private const val VERIFIER_LOG_TAG = "batch6-crash-verifier"
        private val MARKER = Regex("[A-Za-z0-9_-]{1,64}")
        private const val PROBE_WAIT_MS = 60_000L
    }
}
