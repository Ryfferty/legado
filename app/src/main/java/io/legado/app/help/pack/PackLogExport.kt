package io.legado.app.help.pack

import io.legado.pack.api.SelfTestReport
import io.legado.pack.diagnostics.PackDiagnosticsRedaction
import io.legado.pack.diagnostics.PackLogEntry
import io.legado.pack.diagnostics.SelfTestReportProjector
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure, JVM-testable staging for the extension branch of `logs.zip`
 * (batch 6, contracts C2/C3).
 *
 * The no-pack branch never calls this object: `AboutFragment`/`AboutLogExporter`
 * keeps the original logs/crash/logcat zip path untouched when
 * `PackHost.hasPackTrace()` is false.
 *
 * Extension branch layout under the staging root:
 * ```
 * logs/...                  host log files, staged copies with C3 text rules
 * crash/...                 host crash files, staged copies with C3 text rules
 * logcat.txt                host logcat copy with C3 text rules
 * pack-logs/<id>/memory.log       current-process ring snapshot (already redacted)
 * pack-logs/<id>/disk-tail.log    bounded tail of the persisted pack log
 * pack-reports/<id>/<runId>.json  one existing latest report, projected
 * export-summary.txt              closed-field truncation/report accounting
 * ```
 *
 * Original host files are never modified. Every per-source failure is
 * isolated and reported in the summary instead of aborting the whole export;
 * only staging-root creation/zip write are fatal.
 */
object PackLogExport {

    /** C2 disk-read per-pack bound. */
    const val MAX_LOG_BYTES_PER_PACK: Int = 256 * 1024

    /** C2 all-packs pack-log export bound. */
    const val MAX_LOG_BYTES_TOTAL: Int = 2 * 1024 * 1024

    /** C2 per-pack projected report bound. */
    const val MAX_REPORT_BYTES_PER_PACK: Int = SelfTestReportProjector.MAX_PROJECTED_BYTES

    const val SUMMARY_FILE_NAME: String = "export-summary.txt"

    data class PackExportInput(
        val packId: String,
        val ref: String,
        val memoryLogs: List<PackLogEntry>,
        val diskLogFile: File?,
        val pointerReport: SelfTestReport?,
        val recentReports: List<SelfTestReport>,
    )

    data class PackLine(
        val packId: String,
        val ref: String,
        val memoryEntries: Int,
        val diskState: String,
        val truncated: Boolean,
        val reportRunId: String?,
    )

    data class ExportSummary(
        val packCount: Int,
        val packLogBytes: Int,
        val reportCount: Int,
        val hostLogFiles: Int,
        val hostCrashFiles: Int,
        val logcatIncluded: Boolean,
        val warnings: List<String>,
        val perPack: List<PackLine>,
    )

    /**
     * Builds the staging tree. [hostLogsDir]/[hostCrashDir]/[hostLogcatFile]
     * are the existing external-cache sources; the caller normally dumps
     * logcat before calling this so the copy sees the current buffer.
     */
    fun stage(
        stagingRoot: File,
        hostLogsDir: File?,
        hostCrashDir: File?,
        hostLogcatFile: File?,
        packs: List<PackExportInput>,
    ): ExportSummary {
        if (stagingRoot.exists() && !stagingRoot.deleteRecursively()) {
            throw IOException("cannot clear the previous export staging directory")
        }
        if (!stagingRoot.exists() && !stagingRoot.mkdirs() && !stagingRoot.isDirectory) {
            throw IOException("cannot create the export staging directory")
        }

        val warnings = ArrayList<String>()
        val hostLogFiles = copyRedactedTree(hostLogsDir, File(stagingRoot, "logs"), warnings)
        val hostCrashFiles = copyRedactedTree(hostCrashDir, File(stagingRoot, "crash"), warnings)
        val logcatIncluded = hostLogcatFile?.takeIf { it.isFile }?.let { logcat ->
            val target = File(stagingRoot, "logcat.txt")
            runCatching { copyRedactedFile(logcat, target) }
                .onFailure { warnings += "host-file-skipped:logcat.txt:${it.javaClass.simpleName}" }
                .isSuccess && target.isFile
        } ?: false

        var packLogBytes = 0
        var reportCount = 0
        val perPack = ArrayList<PackLine>()
        packs.sortedBy { it.packId }.forEach { input ->
            var memoryEntries = 0
            var diskState = "absent"
            var truncated = false

            val memoryText = renderMemoryLog(input)
            if (memoryText.isNotEmpty()) {
                val remainingTotal = (MAX_LOG_BYTES_TOTAL - packLogBytes).coerceAtLeast(0)
                val allowance = minOf(MAX_LOG_BYTES_PER_PACK, remainingTotal)
                val bytes = utf8(memoryText)
                val writeText = if (bytes.size <= allowance) {
                    memoryText
                } else {
                    truncated = true
                    warnings += "pack-log-truncated:${safeToken(input.packId)}:memory"
                    takeUtf8Prefix(memoryText, allowance)
                }
                if (writeText.isNotEmpty()) {
                    writeString(File(File(stagingRoot, "pack-logs"), input.packId), "memory.log", writeText)
                    packLogBytes += utf8(writeText).size
                    memoryEntries = input.memoryLogs.size
                }
            }

            val diskFile = input.diskLogFile
            if (diskFile != null && diskFile.isFile) {
                val remainingTotal = (MAX_LOG_BYTES_TOTAL - packLogBytes).coerceAtLeast(0)
                val allowance = minOf(MAX_LOG_BYTES_PER_PACK, remainingTotal)
                try {
                    val tail = readTail(diskFile, allowance)
                    if (tail.first.isEmpty() && tail.second) {
                        // The whole file is a single huge line or the read
                        // started mid-line; there is no safe complete line to
                        // export in the remaining budget.
                        diskState = "truncated"
                        truncated = true
                        warnings += "pack-log-truncated:${safeToken(input.packId)}:disk"
                    } else {
                        if (tail.second) {
                            diskState = "truncated"
                            truncated = true
                            warnings += "pack-log-truncated:${safeToken(input.packId)}:disk"
                        } else {
                            diskState = "complete"
                        }
                        if (tail.first.isNotEmpty()) {
                            writeString(
                                File(File(stagingRoot, "pack-logs"), input.packId),
                                "disk-tail.log",
                                tail.first,
                            )
                            packLogBytes += utf8(tail.first).size
                        }
                    }
                } catch (e: Exception) {
                    diskState = "failed"
                    truncated = true
                    warnings += "pack-log-read-failed:${safeToken(input.packId)}:${e.javaClass.simpleName}"
                }
            }

            val report = SelfTestReportProjector.selectLatest(
                pointerReport = input.pointerReport,
                recentReports = input.recentReports,
            )
            var reportRunId: String? = null
            if (report != null) {
                try {
                    val projected = SelfTestReportProjector.project(report)
                    val reportBytes = utf8(projected).size
                    if (reportBytes <= MAX_REPORT_BYTES_PER_PACK) {
                        writeString(
                            File(File(stagingRoot, "pack-reports"), input.packId),
                            "${report.runId}.json",
                            projected,
                        )
                        reportCount++
                        reportRunId = report.runId
                    } else {
                        warnings += "pack-report-skipped:${safeToken(input.packId)}:over-budget"
                    }
                } catch (e: Exception) {
                    warnings += "pack-report-skipped:${safeToken(input.packId)}:${e.javaClass.simpleName}"
                }
            }
            perPack += PackLine(
                packId = input.packId,
                ref = input.ref,
                memoryEntries = memoryEntries,
                diskState = diskState,
                truncated = truncated,
                reportRunId = reportRunId,
            )
        }

        val summary = ExportSummary(
            packCount = packs.size,
            packLogBytes = packLogBytes,
            reportCount = reportCount,
            hostLogFiles = hostLogFiles,
            hostCrashFiles = hostCrashFiles,
            logcatIncluded = logcatIncluded,
            warnings = warnings.toList(),
            perPack = perPack.toList(),
        )
        writeString(stagingRoot, SUMMARY_FILE_NAME, renderSummary(summary))
        return summary
    }

    /** Zips every file below [stagingRoot] with relative `/`-separated paths. */
    fun zipStaged(stagingRoot: File, zipFile: File): Boolean {
        if (!stagingRoot.isDirectory) return false
        val rootPath = stagingRoot.canonicalFile.toPath()
        val seen = HashSet<String>()
        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            stagingRoot.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.path }
                .forEach { file ->
                    val canonical = file.canonicalFile
                    if (!canonical.toPath().startsWith(rootPath)) return@forEach
                    val relative = rootPath.relativize(canonical.toPath())
                        .toString()
                        .replace(File.separatorChar, '/')
                        // A Linux host filename may legally contain '\'; never
                        // let it become a path separator inside the zip.
                        .replace('\\', '_')
                    if (relative.isEmpty() ||
                        relative.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                        !seen.add(relative)
                    ) {
                        return@forEach
                    }
                    zip.putNextEntry(ZipEntry(relative))
                    canonical.inputStream().use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
        }
        return true
    }

    /**
     * Stage copy of one text source with C3 text rules. PEM blocks that span
     * lines are removed as a whole; other lines are redacted individually.
     */
    fun copyRedactedFile(source: File, target: File): Boolean {
        target.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("cannot create staging directory for ${target.name}")
            }
        }
        var insidePem = false
        var pemMarkerWritten = false
        target.bufferedWriter(Charsets.UTF_8).use { output ->
            source.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (insidePem) {
                        if (line.contains(PEM_END)) {
                            insidePem = false
                            if (!pemMarkerWritten) {
                                output.write(PEM_MARKER)
                                output.newLine()
                                pemMarkerWritten = true
                            }
                        }
                        return@forEach
                    }
                    if (line.contains(PEM_BEGIN)) {
                        insidePem = true
                        pemMarkerWritten = false
                        return@forEach
                    }
                    output.write(PackDiagnosticsRedaction.redactText(line))
                    output.newLine()
                }
            }
            if (insidePem && !pemMarkerWritten) {
                output.write(PEM_MARKER)
                output.newLine()
            }
        }
        return true
    }

    private fun copyRedactedTree(sourceDir: File?, targetDir: File, warnings: MutableList<String>): Int {
        if (sourceDir == null || !sourceDir.isDirectory) return 0
        var copied = 0
        sourceDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val relative = file.relativeTo(sourceDir).path.replace(File.separatorChar, '/')
            val target = File(targetDir, relative)
            try {
                copyRedactedFile(file, target)
                copied++
            } catch (e: Exception) {
                warnings += "host-file-skipped:${safeToken(relative)}:${e.javaClass.simpleName}"
            }
        }
        return copied
    }

    private fun renderMemoryLog(input: PackExportInput): String {
        if (input.memoryLogs.isEmpty()) return ""
        return buildString {
            append("# pack=").append(input.packId)
            append(" ref=").append(input.ref)
            append(" source=memory entries=").append(input.memoryLogs.size).append('\n')
            input.memoryLogs.forEach { entry ->
                append(entry.timestampEpochMs).append('\t')
                append(entry.level.name).append('\t')
                append(entry.message.replace('\n', ' ').replace('\r', ' '))
                if (entry.details.isNotEmpty()) {
                    append('\t')
                    entry.details.entries.sortedBy { it.key }.forEachIndexed { index, (key, value) ->
                        if (index > 0) append('&')
                        append(key.replace('\t', ' ')).append('=')
                            .append(value.replace('\n', ' ').replace('\r', ' '))
                    }
                }
                append('\n')
            }
        }
    }

    /**
     * Reads at most [maxBytes] from the end of [file] and reports whether the
     * returned text is a full-file, complete-lines tail.
     *
     * `truncated` is true when the read window starts mid-file (the partial
     * first line is dropped) **or** when the file does not end with a newline.
     * Pack log lines are always written with a terminating newline, so an
     * unterminated last line is a partial line from a concurrent write or an
     * interrupted process; it is exported as-is but reported as truncated per
     * C2 instead of being mislabelled `complete`.
     */
    private fun readTail(file: File, maxBytes: Int): Pair<String, Boolean> {
        if (maxBytes <= 0) return "" to true
        val length = file.length()
        if (length <= 0L) return "" to false
        val start = maxOf(0L, length - maxBytes)
        val size = (length - start).toInt()
        val buffer = ByteArray(size)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(buffer)
        }
        var text = String(buffer, Charsets.UTF_8)
        var truncated = start > 0L
        if (truncated) {
            val newline = text.indexOf('\n')
            text = if (newline >= 0) text.substring(newline + 1) else ""
        }
        // PackLogStore always terminates a persisted line with '\n'. A file
        // whose last byte is not '\n' therefore ends with a partially written
        // line: export it, but never label the tail complete.
        if (text.isNotEmpty() && !text.endsWith('\n')) {
            truncated = true
        }
        return text to truncated
    }

    private fun renderSummary(summary: ExportSummary): String = buildString {
        append("pack-support-export v1\n")
        append("packs=").append(summary.packCount).append('\n')
        append("pack-log-bytes=").append(summary.packLogBytes).append('\n')
        append("reports=").append(summary.reportCount).append('\n')
        append("host-logs=").append(summary.hostLogFiles).append('\n')
        append("host-crash=").append(summary.hostCrashFiles).append('\n')
        append("logcat=").append(if (summary.logcatIncluded) "present" else "absent").append('\n')
        summary.perPack.forEach { line ->
            append("pack=").append(line.packId)
            append(" ref=").append(line.ref)
            append(" memory=").append(line.memoryEntries)
            append(" disk=").append(line.diskState)
            append(" truncated=").append(line.truncated)
            append(" report=").append(line.reportRunId ?: "none")
            append('\n')
        }
        summary.warnings.forEach { warning ->
            append("warning=").append(PackDiagnosticsRedaction.redactField(warning)).append('\n')
        }
    }

    private fun writeString(directory: File, name: String, text: String) {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("cannot create staging directory ${directory.name}")
        }
        File(directory, name).writeText(text, Charsets.UTF_8)
    }

    private fun safeToken(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').take(120)

    private fun utf8(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    private fun takeUtf8Prefix(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = utf8(value)
        if (bytes.size <= maxBytes) return value
        var end = maxBytes
        // Do not split a UTF-8 multi-byte sequence.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private const val PEM_BEGIN = "-----BEGIN"
    private const val PEM_END = "-----END"
    private const val PEM_MARKER = "[redacted-pem]"
}
