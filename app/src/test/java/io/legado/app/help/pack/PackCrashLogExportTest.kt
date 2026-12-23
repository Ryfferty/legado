package io.legado.app.help.pack

import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.diagnostics.PackLogEntry
import io.legado.pack.diagnostics.PackSupportEntry
import io.legado.pack.diagnostics.PackSupportEventType
import io.legado.pack.diagnostics.PackSupportSnapshot
import io.legado.pack.diagnostics.PackSupportState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.zip.ZipFile

/**
 * Batch 6 JVM coverage for the crash-file pack section and the extension
 * branch of logs.zip. The tests are pure JVM: they exercise the same builders
 * the Android entry points call, plus source-level order/ownership contracts
 * for the crash handler and the About save path.
 */
class PackCrashLogExportTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val revision = "a".repeat(64)
    private val sentinel = "BATCH6-SENTINEL-EXPORT-5d1a"

    // --------------------------------------------------------- crash section

    @Test
    fun noPackCrashTextIsByteIdenticalAndNeverReadsTheSnapshot() {
        val original = "MANUFACTURER=Google\njava.lang.IllegalStateException: boom\n\tat Foo.bar(Foo.kt:1)\n"
        var read = false
        val enriched = PackCrashLogSections.enrichCrashLog(
            original = original,
            hasPackTrace = false,
            readSnapshot = {
                read = true
                error("snapshot must not be read without a pack trace")
            },
        )
        assertEquals(original, enriched)
        assertFalse("no-pack branch must not read the snapshot", read)
    }

    @Test
    fun extensionCrashSectionHasOnlyTheClosedFiveFields() {
        val snapshot = PackSupportSnapshot(
            listOf(
                PackSupportEntry(
                    packId = "pack-a",
                    revision = revision,
                    epoch = 7L,
                    state = PackSupportState.COMPLETED,
                    lastEventType = PackSupportEventType.CALL,
                    lastEventTimeMillis = 1_700_000_000_123L,
                ),
            ),
            generatedAtEpochMillis = 1_700_000_000_124L,
        )
        val enriched = PackCrashLogSections.enrichCrashLog(
            original = "java.lang.RuntimeException: boom\n",
            hasPackTrace = true,
            readSnapshot = { snapshot },
        )
        assertTrue(enriched.contains(PackCrashLogSections.SECTION_HEADER))
        assertTrue(enriched.contains("columns=${PackSupportSnapshot.COLUMNS}"))
        val entryLine = "pack-a,$revision#7,completed,call,1700000000123"
        assertTrue(enriched.contains(entryLine))
        // The line has exactly the five comma-separated whitelist fields.
        assertEquals(5, entryLine.split(',').size)
        assertFalse(enriched.contains("installedAt"))
        assertFalse(enriched.contains("manifest"))
        assertFalse(enriched.contains("message"))
    }

    @Test
    fun extensionCrashRedactsSecretsButKeepsStackFrames() {
        val original = buildString {
            appendLine("MANUFACTURER=Google")
            appendLine("java.lang.IllegalStateException: boom")
            appendLine("\tat io.legado.app.Foo.bar(Foo.kt:41)")
            appendLine("Authorization: Bearer $sentinel")
            appendLine("secret=$sentinel")
            appendLine("https://user:pass@example.invalid/path?token=$sentinel")
            appendLine("-----BEGIN RSA PRIVATE KEY-----")
            appendLine(sentinel)
            appendLine("-----END RSA PRIVATE KEY-----")
        }
        val enriched = PackCrashLogSections.enrichCrashLog(
            original = original,
            hasPackTrace = true,
            readSnapshot = { PackSupportSnapshot(emptyList(), generatedAtEpochMillis = 1L) },
        )
        assertFalse("extension branch must redact crash text secrets", enriched.contains(sentinel))
        assertTrue(enriched.contains("java.lang.IllegalStateException: boom"))
        assertTrue(enriched.contains("\tat io.legado.app.Foo.bar(Foo.kt:41)"))
        assertTrue(enriched.contains("[redacted-pem]"))
        assertTrue(enriched.contains("https://example.invalid"))
    }

    @Test
    fun unavailableSnapshotPrintsOnlyTheLimitedSafeStatusLine() {
        val enriched = PackCrashLogSections.enrichCrashLog(
            original = "java.lang.RuntimeException: boom\n",
            hasPackTrace = true,
            readSnapshot = { error("concurrent read failure") },
        )
        assertTrue(enriched.contains(PackCrashLogSections.UNAVAILABLE_MARKER))
        assertTrue(enriched.contains("java.lang.RuntimeException: boom"))
        assertFalse(enriched.contains(",call,"))
    }

    @Test
    fun emptySnapshotPrintsEmptyMarkerWithoutPlaceholderIds() {
        val enriched = PackCrashLogSections.enrichCrashLog(
            original = "java.lang.RuntimeException: boom\n",
            hasPackTrace = true,
            readSnapshot = { null },
        )
        assertTrue(enriched.contains(PackCrashLogSections.EMPTY_MARKER))
        assertTrue(enriched.contains("columns=${PackSupportSnapshot.COLUMNS}"))
        assertFalse(enriched.contains("unknown-pack"))
        assertFalse(enriched.contains("packId="))
    }

    @Test
    fun crashSectionStaysWithinTheSnapshotBounds() {
        val entries = (0 until PackSupportSnapshot.MAX_ENTRIES).map {
            PackSupportEntry(
                packId = "a".repeat(64),
                revision = revision,
                epoch = Long.MAX_VALUE,
                state = PackSupportState.ACTIVE,
                lastEventType = PackSupportEventType.TASK,
                lastEventTimeMillis = Long.MAX_VALUE,
            )
        }
        val section = PackCrashLogSections.buildActivitySection {
            PackSupportSnapshot(entries, generatedAtEpochMillis = Long.MAX_VALUE)
        }
        assertTrue(section.toByteArray(Charsets.UTF_8).size <=
            PackSupportSnapshot.MAX_TOTAL_BYTES + 256)
        val lines = section.trim().lines()
        assertEquals(PackSupportSnapshot.MAX_ENTRIES + 2, lines.size)
        lines.drop(2).forEach { line ->
            assertTrue(line.toByteArray(Charsets.UTF_8).size <= PackSupportEntry.MAX_ENTRY_BYTES)
        }
    }

    // --------------------------------------------------------- extension zip

    private fun packRef(id: String = "pack-a"): PackRef =
        PackRef(PackId.require(id), RevisionId.require(revision), 7L)

    private fun report(
        runId: String,
        finishedAt: Long,
        message: String? = null,
    ): SelfTestReport = SelfTestReport(
        runId = runId,
        packRef = packRef(),
        startedAtEpochMs = finishedAt - 10,
        finishedAtEpochMs = finishedAt,
        cases = listOf(
            SelfTestCaseResult("case-a", SelfTestStatus.PASS, message = message, elapsedMs = 3),
        ),
        metrics = PackMetrics(elapsedMs = 3),
        diagnostics = emptyList(),
    )

    private fun hostSources(): Triple<File, File, File> {
        val logs = temp.newFolder("host-logs")
        File(logs, "app.log").writeText(
            buildString {
                appendLine("HOST-LOG-MARKER")
                appendLine("Authorization: Bearer $sentinel")
                appendLine("-----BEGIN PRIVATE KEY-----")
                appendLine(sentinel)
                appendLine("-----END PRIVATE KEY-----")
                appendLine("https://user:pass@example.invalid/path?token=$sentinel")
            },
        )
        val crash = temp.newFolder("host-crash")
        File(crash, "crash-1.log").writeText(
            "CRASH-SAFE-MARKER\nCookie: sid=$sentinel\n",
        )
        val logcat = File(temp.newFolder("host-root"), "logcat.txt")
        logcat.writeText("LOGCAT-SAFE-MARKER token=$sentinel\n")
        return Triple(logs, crash, logcat)
    }

    @Test
    fun extensionStagingContainsHostSourcesPackLogsAndOneLatestReport() {
        val (logs, crash, logcat) = hostSources()
        val diskLog = File(temp.newFolder("pack-disk"), "pack.log")
        diskLog.writeText("DISK-SAFE-MARKER\tINFO\tline\n")
        val pointer = report("run-pointer-1", finishedAt = 200L, message = "token=$sentinel")
        val newerRecent = report("run-newer-2", finishedAt = 300L, message = "token=$sentinel")
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = logs,
            hostCrashDir = crash,
            hostLogcatFile = logcat,
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-a",
                    ref = "$revision#7",
                    memoryLogs = listOf(
                        PackLogEntry(1L, PackLogLevel.INFO, "MEMORY-SAFE-MARKER"),
                    ),
                    diskLogFile = diskLog,
                    pointerReport = pointer,
                    recentReports = listOf(newerRecent, pointer),
                ),
            ),
        )
        assertEquals(1, summary.packCount)
        assertEquals(1, summary.hostLogFiles)
        assertEquals(1, summary.hostCrashFiles)
        assertTrue(summary.logcatIncluded)
        assertEquals(1, summary.reportCount)
        assertEquals("run-pointer-1", summary.perPack.single().reportRunId)
        assertTrue(summary.packLogBytes > 0)

        val zipFile = File(temp.newFolder("zip-root"), "logs.zip")
        assertTrue(PackLogExport.zipStaged(staging, zipFile))
        val entries = ZipFile(zipFile).use { zip ->
            Collections.list(zip.entries()).map { it.name }
        }
        assertTrue(entries.contains("logs/app.log"))
        assertTrue(entries.contains("crash/crash-1.log"))
        assertTrue(entries.contains("logcat.txt"))
        assertTrue(entries.contains("pack-logs/pack-a/memory.log"))
        assertTrue(entries.contains("pack-logs/pack-a/disk-tail.log"))
        assertTrue(entries.contains("pack-reports/pack-a/run-pointer-1.json"))
        assertTrue(entries.contains(PackLogExport.SUMMARY_FILE_NAME))
        assertEquals("duplicate zip entries are not allowed", entries.size, entries.toSet().size)
        assertTrue(entries.none { it.startsWith("/") || it.contains("..") })

        val allText = ZipFile(zipFile).use { zip ->
            buildString {
                Collections.list(zip.entries()).forEach { entry ->
                    zip.getInputStream(entry).bufferedReader().use { append(it.readText()) }
                }
            }
        }
        assertFalse("no synthetic secret may survive the extension zip", allText.contains(sentinel))
        assertTrue(allText.contains("HOST-LOG-MARKER"))
        assertTrue(allText.contains("CRASH-SAFE-MARKER"))
        assertTrue(allText.contains("LOGCAT-SAFE-MARKER"))
        assertTrue(allText.contains("MEMORY-SAFE-MARKER"))
        assertTrue(allText.contains("DISK-SAFE-MARKER"))
        assertTrue(allText.contains("run-pointer-1"))
        assertTrue(allText.contains("https://example.invalid"))
    }

    @Test
    fun hostOriginalsAreNeverModifiedByTheRedactingStage() {
        val (logs, crash, logcat) = hostSources()
        val originalLog = File(logs, "app.log").readText()
        val originalCrash = File(crash, "crash-1.log").readText()
        val originalLogcat = logcat.readText()
        val staging = File(temp.newFolder("staging-root"), "staging")
        PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = logs,
            hostCrashDir = crash,
            hostLogcatFile = logcat,
            packs = emptyList(),
        )
        assertEquals(originalLog, File(logs, "app.log").readText())
        assertEquals(originalCrash, File(crash, "crash-1.log").readText())
        assertEquals(originalLogcat, logcat.readText())
        assertTrue(File(logs, "app.log").readText().contains(sentinel))
        // The staged copies are redacted.
        assertFalse(File(staging, "logs/app.log").readText().contains(sentinel))
        assertFalse(File(staging, "crash/crash-1.log").readText().contains(sentinel))
        assertFalse(File(staging, "logcat.txt").readText().contains(sentinel))
    }

    @Test
    fun diskTailIsBoundedPerPackAndMarkedTruncated() {
        val diskLog = File(temp.newFolder("big-disk"), "pack.log")
        val filler = "filler line without secrets\n"
        val body = buildString {
            while (length < 400 * 1024) append(filler)
            append("TAIL-MARKER\n")
        }
        diskLog.writeText(body)
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = null,
            hostCrashDir = null,
            hostLogcatFile = null,
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-a",
                    ref = "$revision#7",
                    memoryLogs = emptyList(),
                    diskLogFile = diskLog,
                    pointerReport = null,
                    recentReports = emptyList(),
                ),
            ),
        )
        val tail = File(staging, "pack-logs/pack-a/disk-tail.log")
        assertTrue(tail.isFile)
        assertTrue(tail.length() <= PackLogExport.MAX_LOG_BYTES_PER_PACK)
        assertTrue(tail.readText().contains("TAIL-MARKER"))
        assertTrue(summary.perPack.single().truncated)
        assertEquals("truncated", summary.perPack.single().diskState)
        assertTrue(summary.warnings.any { it.contains("pack-log-truncated") })
    }

    @Test
    fun unterminatedLastLineBelowTheByteCapIsMarkedTruncated() {
        // A concurrent writer or a killed process can leave the last line
        // without its terminating newline even when the file is far below the
        // 256 KB window. It is a partial line and must not be labelled
        // complete (C2).
        val diskLog = File(temp.newFolder("partial-disk"), "pack.log")
        diskLog.writeText(
            "COMPLETE-LINE\tINFO\tvisible\n" + "HALF-WRITTEN-LINE\tINFO\tpartial",
        )
        assertEquals(true, diskLog.length() < PackLogExport.MAX_LOG_BYTES_PER_PACK)
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = null,
            hostCrashDir = null,
            hostLogcatFile = null,
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-partial",
                    ref = "$revision#7",
                    memoryLogs = emptyList(),
                    diskLogFile = diskLog,
                    pointerReport = null,
                    recentReports = emptyList(),
                ),
            ),
        )
        assertTrue(summary.perPack.single().truncated)
        assertEquals("truncated", summary.perPack.single().diskState)
        assertTrue(summary.warnings.any { it.contains("pack-log-truncated") })
        val tail = File(staging, "pack-logs/pack-partial/disk-tail.log")
        assertTrue(tail.isFile)
        // Complete lines are exported; the partial fragment may be present but
        // is explicitly covered by the truncated flag.
        assertTrue(tail.readText().contains("COMPLETE-LINE"))
    }

    @Test
    fun totalPackLogBudgetIsBoundedAcrossPacks() {
        val root = temp.newFolder("many-logs")
        val inputs = (0 until 10).map { index ->
            val file = File(root, "pack-$index.log")
            file.writeText(buildString {
                while (length < 300 * 1024) append("x".repeat(80)).append('\n')
                append("TAIL-$index\n")
            })
            PackLogExport.PackExportInput(
                packId = "pack-$index",
                ref = "$revision#7",
                memoryLogs = emptyList(),
                diskLogFile = file,
                pointerReport = null,
                recentReports = emptyList(),
            )
        }
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = null,
            hostCrashDir = null,
            hostLogcatFile = null,
            packs = inputs,
        )
        assertTrue(summary.packLogBytes <= PackLogExport.MAX_LOG_BYTES_TOTAL)
        val totalOnDisk = File(staging, "pack-logs").walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
        assertTrue(totalOnDisk <= PackLogExport.MAX_LOG_BYTES_TOTAL.toLong())
        assertTrue(summary.warnings.any { it.contains("pack-log-truncated") })
    }

    @Test
    fun missingSourcesAndReportsAreIsolatedInsteadOfFailingTheExport() {
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = File(temp.root, "does-not-exist-logs"),
            hostCrashDir = File(temp.root, "does-not-exist-crash"),
            hostLogcatFile = File(temp.root, "does-not-exist-logcat.txt"),
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-empty",
                    ref = "$revision#1",
                    memoryLogs = emptyList(),
                    diskLogFile = File(temp.root, "missing.log"),
                    pointerReport = null,
                    recentReports = emptyList(),
                ),
            ),
        )
        assertEquals(0, summary.hostLogFiles)
        assertEquals(0, summary.hostCrashFiles)
        assertFalse(summary.logcatIncluded)
        assertEquals(0, summary.reportCount)
        assertEquals("absent", summary.perPack.single().diskState)
        assertNotNull(File(staging, PackLogExport.SUMMARY_FILE_NAME))
    }

    @Test
    fun reportProjectionInTheZipCarriesNoFreeTextSecrets() {
        val staging = File(temp.newFolder("staging-root"), "staging")
        val report = SelfTestReport(
            runId = "run-secret-1",
            packRef = packRef(),
            startedAtEpochMs = 10,
            finishedAtEpochMs = 20,
            cases = listOf(
                SelfTestCaseResult(
                    "case",
                    SelfTestStatus.PASS,
                    message = "Authorization: Bearer $sentinel",
                    dataJson = """{"token":"$sentinel","visible":"ok"}""",
                ),
                SelfTestCaseResult(
                    "case-json-message",
                    SelfTestStatus.PASS,
                    // C3: a free-text message that is itself JSON must still
                    // lose its sensitive key/value pairs before the zip write.
                    message = """{"token":"$sentinel","safe":"json-message-marker"}""",
                ),
            ),
        )
        PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = null,
            hostCrashDir = null,
            hostLogcatFile = null,
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-a",
                    ref = "$revision#7",
                    memoryLogs = emptyList(),
                    diskLogFile = null,
                    pointerReport = report,
                    recentReports = emptyList(),
                ),
            ),
        )
        val projected = File(staging, "pack-reports/pack-a/run-secret-1.json").readText()
        assertFalse(projected.contains(sentinel))
        assertTrue(projected.contains("\"runId\":\"run-secret-1\""))
        assertTrue(projected.contains("visible"))
        assertTrue(projected.contains("ok"))
        assertTrue(projected.contains("json-message-marker"))
    }

    @Test
    fun jsonEncodedReportValuesDoNotLeakThroughTheFinalZip() {
        // C3 residual regression: a sensitive pair may be one JSON string
        // encoding deeper (JSON.stringify payload under a non-sensitive key).
        // The projection writes the report and zipStaged packs it verbatim, so
        // the sentinel must be gone from every zip entry.
        val encodedSentinel = "B6_R1_RECHECK_ENCODED_ZIP_SYNTHETIC"
        val encodedField =
            """{"payload":"{\"token\":\"$encodedSentinel\",\"safe\":\"inner-marker\"}","safe":"outer-marker"}"""
        val report = SelfTestReport(
            runId = "run-encoded-1",
            packRef = packRef(),
            startedAtEpochMs = 10,
            finishedAtEpochMs = 20,
            cases = listOf(
                SelfTestCaseResult(
                    "case-encoded",
                    SelfTestStatus.PASS,
                    message = encodedField,
                    // A JSON string literal wrapping the same encoded document.
                    dataJson = "\"{\\\"token\\\":\\\"$encodedSentinel\\\",\\\"data-json-marker\\\":\\\"kept\\\"}\"",
                ),
                SelfTestCaseResult(
                    "case-encoded-visible",
                    SelfTestStatus.PASS,
                    dataJson = """{"visible":"ok"}""",
                ),
            ),
            metrics = PackMetrics(elapsedMs = 1, notes = listOf(encodedField)),
            diagnostics = emptyList(),
        )
        val staging = File(temp.newFolder("staging-root"), "staging")
        val summary = PackLogExport.stage(
            stagingRoot = staging,
            hostLogsDir = null,
            hostCrashDir = null,
            hostLogcatFile = null,
            packs = listOf(
                PackLogExport.PackExportInput(
                    packId = "pack-encoded",
                    ref = "$revision#7",
                    memoryLogs = emptyList(),
                    diskLogFile = null,
                    pointerReport = report,
                    recentReports = emptyList(),
                ),
            ),
        )
        assertEquals(1, summary.reportCount)
        assertEquals("run-encoded-1", summary.perPack.single().reportRunId)
        val projected =
            File(staging, "pack-reports/pack-encoded/run-encoded-1.json").readText()
        assertFalse("encoded sentinel must not reach the projected report", projected.contains(encodedSentinel))
        // The JSON-string-literal dataJson was decoded and sanitized, not
        // silently omitted as unparsable content.
        assertTrue(projected.contains("data-json-marker"))

        val zipFile = File(temp.newFolder("zip-root"), "logs.zip")
        assertTrue(PackLogExport.zipStaged(staging, zipFile))
        val allText = ZipFile(zipFile).use { zip ->
            buildString {
                Collections.list(zip.entries()).forEach { entry ->
                    zip.getInputStream(entry).bufferedReader().use { append(it.readText()) }
                }
            }
        }
        assertFalse("encoded JSON sentinel must not survive the final zip", allText.contains(encodedSentinel))
        assertFalse(allText.contains("\"token\""))
        assertTrue(allText.contains("run-encoded-1"))
        assertTrue(allText.contains("outer-marker"))
        assertTrue(allText.contains("inner-marker"))
    }

    // ------------------------------------------------------- source contracts

    @Test
    fun crashHandlerUsesOneCrashLogForBothWritePathsAndNeverTouchesTheManager() {
        val source = projectFile("app/src/main/java/io/legado/app/help/CrashHandler.kt")
        assertEquals(1, Regex("val crashLog =").findAll(source).count())
        assertEquals(2, Regex("writeText\\(crashLog\\)").findAll(source).count())
        assertTrue(source.contains("PackCrashLogSections.enrichCrashLog("))
        assertTrue(source.contains("PackHost.hasPackTrace()"))
        assertTrue(
            source.indexOf("AppConfig.backupPath") < source.indexOf("externalCacheDir"),
        )
        assertFalse("crash path must not construct the pack manager", source.contains("PackHost.manager"))
        assertFalse("crash path must not run self-tests", source.contains("selfTest("))
    }

    @Test
    fun aboutExporterKeepsTheOriginalNoPackPathAndCleansTheStagingDirectory() {
        val source = projectFile(
            "app/src/main/java/io/legado/app/ui/about/AboutLogExporter.kt"
        )
        val branch = source.indexOf("if (runCatching { PackHost.hasPackTrace() }.getOrDefault(false))")
        val noPack = source.indexOf("copyLogs(doc)", branch)
        val extension = source.indexOf("copyLogsWithPackSupport(doc)", branch)
        assertTrue(branch >= 0)
        assertTrue(noPack > branch)
        assertTrue(extension > branch)
        // The original no-pack implementation keeps the original three sources
        // and the original zip/dump helper, without manager access.
        val originalCopy = source.substring(
            source.indexOf("private fun copyLogs("),
            source.indexOf("private fun copyLogsWithPackSupport("),
        )
        assertTrue(originalCopy.contains("File(cacheDir, \"logs\")"))
        assertTrue(originalCopy.contains("File(cacheDir, \"crash\")"))
        assertTrue(originalCopy.contains("File(cacheDir, \"logcat.txt\")"))
        assertTrue(originalCopy.contains("dumpLogcat(logcatFile)"))
        assertTrue(originalCopy.contains("ZipUtils.zipFiles("))
        assertFalse(originalCopy.contains("PackHost"))
        assertFalse(originalCopy.contains("logs-pack-staging"))
        assertFalse(originalCopy.contains("PackLogExport"))
        // The extension branch cleans its staging directory in finally and
        // never toasts success from the failure path.
        val extensionStart = source.indexOf("private fun copyLogsWithPackSupport(")
        val extensionBody = source.substring(extensionStart)
        assertTrue(extensionBody.contains("finally {"))
        assertTrue(extensionBody.contains("staging.deleteRecursively()"))
        assertTrue(extensionBody.indexOf("finally {") < extensionBody.indexOf("staging.deleteRecursively()"))
        assertFalse(
            extensionBody.substring(
                extensionBody.indexOf("catch (failure: Throwable)"),
                extensionBody.indexOf("finally {"),
            ).contains("已保存至备份目录"),
        )
        assertTrue(source.indexOf("copyLogsWithPackSupport(doc)") <
            source.indexOf("appCtx.toastOnUi(\"已保存至备份目录\")"))
    }

    @Test
    fun crashGateAndSnapshotReaderArePureReads() {
        val source = projectFile("app/src/main/java/io/legado/app/help/pack/PackHost.kt")
        val gateStart = source.indexOf("fun hasPackTrace(): Boolean")
        val gateEnd = source.indexOf("fun publishedPackSupportSnapshot()")
        assertTrue(gateStart >= 0)
        assertTrue(gateEnd > gateStart)
        val gate = source.substring(gateStart, gateEnd)
        assertFalse("gate must not construct the manager", gate.contains("managerInstance ?: HostPackManager"))
        assertFalse(gate.contains("recoverFromDisk"))
        assertFalse(
            "gate must not wait on the manager-initialization monitor",
            gate.contains("synchronized"),
        )
        assertTrue(gate.contains("appCtx.filesDir"))
        assertTrue(gate.contains("PackStorageLayout.PACKS_DIR_NAME"))
        assertTrue(
            source.contains(
                "fun publishedPackSupportSnapshot(): PackSupportSnapshot? =\n" +
                    "        PackSupportSnapshotPublisher.current()",
            ),
        )
    }

    private fun projectFile(path: String): String {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            // A fresh checkout may store the sources with CRLF (`core.autocrlf=true`
            // on Windows) while the assertions compare LF line literals.
            if (candidate.exists()) return candidate.readText().replace("\r\n", "\n")
            root = root.parentFile ?: error("project root not found for $path")
        }
        error("project file not found: $path")
    }
}
