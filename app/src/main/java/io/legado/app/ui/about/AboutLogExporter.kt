package io.legado.app.ui.about

import android.net.Uri
import io.legado.app.constant.AppLog
import io.legado.app.help.config.AppConfig
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackLogExport
import io.legado.app.utils.FileDoc
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.createFileIfNotExist
import io.legado.app.utils.createFolderIfNotExist
import io.legado.app.utils.delete
import io.legado.app.utils.externalCache
import io.legado.app.utils.find
import io.legado.app.utils.list
import io.legado.app.utils.openInputStream
import io.legado.app.utils.openOutputStream
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.delay
import splitties.init.appCtx
import java.io.File
import java.io.IOException

/**
 * Host implementation of the "save logs" entry.
 *
 * No-pack rule (batch 6 C3): when `PackHost.hasPackTrace()` is false the
 * original logs/crash/logcat three-source dump, zip, backup copy and temporary
 * zip deletion run unchanged. Only the extension branch stages redacted
 * copies, adds pack logs + the latest existing report and writes the staging
 * zip; the staging directory is removed in `finally` on success and failure.
 */
internal object AboutLogExporter {

    suspend fun save() {
        val backupPath = AppConfig.backupPath ?: let {
            appCtx.toastOnUi("未设置备份目录")
            return
        }
        if (!AppConfig.recordLog) {
            appCtx.toastOnUi("未开启日志记录，请去其他设置里打开记录日志")
            delay(3000)
        }
        val doc = FileDoc.fromUri(Uri.parse(backupPath), true)
        if (runCatching { PackHost.hasPackTrace() }.getOrDefault(false)) {
            copyLogsWithPackSupport(doc)
        } else {
            copyLogs(doc)
        }
        copyHeapDump(doc)
        appCtx.toastOnUi("已保存至备份目录")
    }

    /**
     * Original no-pack implementation, kept verbatim: same sources, same
     * dumpLogcat call, same zip helper, same SAF write and same temporary zip
     * deletion. Do not add redaction/staging here (C3 no exception).
     */
    private fun copyLogs(doc: FileDoc) {
        val cacheDir = appCtx.externalCache
        val logFiles = File(cacheDir, "logs")
        val crashFiles = File(cacheDir, "crash")
        val logcatFile = File(cacheDir, "logcat.txt")

        dumpLogcat(logcatFile)

        val zipFile = File(cacheDir, "logs.zip")
        ZipUtils.zipFiles(arrayListOf(logFiles, crashFiles, logcatFile), zipFile)

        doc.find("logs.zip")?.delete()

        zipFile.inputStream().use { input ->
            doc.createFileIfNotExist("logs.zip").openOutputStream().getOrNull()
                ?.use {
                    input.copyTo(it)
                }
        }
        zipFile.delete()
    }

    /**
     * Extension branch: redacted host copies + pack logs + one projected
     * latest existing self-test report per pack. Failures surface as an
     * exception so the caller never toasts "saved"; the staging directory is
     * always removed and contains only redacted content.
     */
    private fun copyLogsWithPackSupport(doc: FileDoc) {
        val cacheDir = appCtx.externalCache
        val logcatFile = File(cacheDir, "logcat.txt")
        dumpLogcat(logcatFile)

        val staging = File(cacheDir, STAGING_DIR_NAME)
        val zipFile = File(cacheDir, "logs.zip")
        try {
            val manager = PackHost.manager
            val reader = PackHost.diagnosticsReader()
                ?: throw IOException("pack diagnostics reader is unavailable")
            val inputs = manager.list().map { info ->
                val id = info.ref.id
                PackLogExport.PackExportInput(
                    packId = id.value,
                    ref = "${info.ref.revision.value}#${info.ref.epoch}",
                    memoryLogs = reader.readLogEvents(id, MEMORY_LOG_LIMIT),
                    diskLogFile = reader.readLogFile(id),
                    pointerReport = manager.selfTestReport(id, null),
                    recentReports = reader.readSelfTestReports(id, RECENT_REPORT_LIMIT),
                )
            }
            PackLogExport.stage(
                stagingRoot = staging,
                hostLogsDir = File(cacheDir, "logs"),
                hostCrashDir = File(cacheDir, "crash"),
                hostLogcatFile = logcatFile,
                packs = inputs,
            )
            if (!PackLogExport.zipStaged(staging, zipFile)) {
                throw IOException("cannot build the extension logs.zip")
            }
            doc.find("logs.zip")?.delete()
            zipFile.inputStream().use { input ->
                val output = doc.createFileIfNotExist("logs.zip").openOutputStream().getOrNull()
                    ?: throw IOException("cannot open logs.zip in the backup directory")
                output.use { target -> input.copyTo(target) }
            }
        } catch (failure: Throwable) {
            appCtx.toastOnUi("扩展日志导出失败")
            throw failure
        } finally {
            // No unredacted intermediate may survive a failed or successful
            // export; the staged files are already the redacted copies.
            staging.deleteRecursively()
            zipFile.delete()
        }
    }

    internal fun copyHeapDump(doc: FileDoc): Boolean {
        val heapFile = FileDoc.fromFile(File(appCtx.externalCache, "heapDump")).list()
            ?.firstOrNull() ?: return false
        doc.find("heapDump")?.delete()
        val heapDumpDoc = doc.createFolderIfNotExist("heapDump")
        heapFile.openInputStream().getOrNull()?.use { input ->
            heapDumpDoc.createFileIfNotExist(heapFile.name).openOutputStream().getOrNull()
                ?.use {
                    input.copyTo(it)
                }
        }
        return true
    }

    private fun dumpLogcat(file: File) {
        try {
            val process = Runtime.getRuntime().exec("logcat -d")
            file.outputStream().use {
                process.inputStream.copyTo(it)
            }
        } catch (e: Exception) {
            AppLog.put("保存Logcat失败\n$e", e)
        }
    }

    internal const val STAGING_DIR_NAME = "logs-pack-staging"
    private const val MEMORY_LOG_LIMIT = 2_000
    private const val RECENT_REPORT_LIMIT = 20
}
