package io.legado.app.web.mcp

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream

/** One bounded, already-redacted crash report value (pure data). */
internal data class CrashReportValue(
    val id: String,
    val atEpochMs: Long?,
    val summary: String,
    val content: String?,
    val truncated: Boolean,
)

internal data class CrashListResult(
    val reports: List<CrashReportValue>,
    val limitations: List<String>,
)

internal sealed interface CrashSingleResult {
    data class Found(
        val report: CrashReportValue,
        val limitations: List<String>,
    ) : CrashSingleResult

    data class InvalidId(val reason: String) : CrashSingleResult
    data class SymlinkRejected(val reason: String) : CrashSingleResult
    data class NotFound(val reason: String) : CrashSingleResult
}

/** Pure replay item used when the first crash-topic subscription runs. */
internal data class CrashReplayItem(
    val id: String,
    val atEpochMs: Long?,
    val summary: String,
    val truncated: Boolean,
)

internal fun isValidCrashId(id: String): Boolean {
    if (id.length !in 1..McpCrashReader.MAX_ID_LENGTH) return false
    if (id == "." || id == ".." || id.contains("..")) return false
    return CRASH_ID_PATTERN.matches(id)
}

private val CRASH_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
private val CRASH_TIMESTAMP_PATTERN = Regex("-([0-9]{10,})\\.log$")
private val CRASH_HEADER_PATTERN = Regex("[A-Za-z0-9_]+=.*")

/**
 * Bounded reader of existing local crash files.
 *
 * Fixed local crash directory only (the app's external-cache `crash`
 * directory). It never creates files/directories, never follows symlinks,
 * never reads remote backups and never accepts paths/URIs as ids. Each file
 * is read up to 64 KiB; one call reads at most 256 KiB total; every output
 * field is redacted before the UTF-8 byte budget is applied.
 */
internal class McpCrashReader(
    private val crashDirProvider: () -> File? = { AndroidMcpDiagnosticsDefaults.crashDir() },
    private val isSymlink: (File) -> Boolean = ::isSymlinkFile,
) {

    fun list(limit: Int): CrashListResult {
        val limitations = ArrayList<String>()
        limitations += BASE_LIMITATION
        val root = resolveRoot(limitations) ?: return CrashListResult(emptyList(), limitations)
        val entries = try {
            root.listFiles()
        } catch (_: Throwable) {
            null
        }
        if (entries == null) {
            limitations += "崩溃目录不可读"
            return CrashListResult(emptyList(), limitations)
        }
        var symlinkSkipped = false
        val candidates = ArrayList<File>()
        for (entry in entries) {
            if (!isValidCrashId(entry.name)) continue
            if (isSymlink(entry)) {
                symlinkSkipped = true
                continue
            }
            if (!entry.isFile) continue
            candidates.add(entry)
        }
        val sorted = candidates.sortedWith(
            compareByDescending<File> { crashTime(it) ?: Long.MIN_VALUE }
                .thenByDescending { it.name },
        )
        val reports = ArrayList<CrashReportValue>()
        var totalReadBytes = 0
        var budgetExhausted = false
        var readFailure = false
        for (file in sorted) {
            if (reports.size >= limit.coerceAtLeast(0)) break
            val remaining = TOTAL_BYTES - totalReadBytes
            if (remaining <= 0) {
                budgetExhausted = true
                break
            }
            val prefixBudget = minOf(SUMMARY_PREFIX_BYTES, remaining)
            val prefix = readPrefix(file, prefixBudget)
            if (prefix == null) {
                readFailure = true
                continue
            }
            totalReadBytes += prefix.size
            val rawText = decodeUtf8Safe(prefix, prefix.size)
            reports.add(
                CrashReportValue(
                    id = file.name,
                    atEpochMs = crashTime(file),
                    summary = summarize(rawText),
                    content = null,
                    truncated = false,
                ),
            )
        }
        if (symlinkSkipped) limitations += "已跳过符号链接文件，未跟随"
        if (budgetExhausted) limitations += "读取预算（256 KiB）耗尽，列表已截断"
        if (readFailure) limitations += "部分崩溃文件不可读，已跳过"
        return CrashListResult(reports, limitations)
    }

    fun read(id: String): CrashSingleResult {
        if (!isValidCrashId(id)) {
            return CrashSingleResult.InvalidId(
                "崩溃报告 id 非法：只接受宿主不透明句柄，不接受路径或 URI",
            )
        }
        val limitations = ArrayList<String>()
        limitations += BASE_LIMITATION
        val root = resolveRoot(limitations)
            ?: return CrashSingleResult.NotFound("未找到崩溃报告：$id")
        val file = File(root, id)
        val parent = try {
            file.parentFile?.canonicalFile
        } catch (_: Throwable) {
            null
        }
        if (parent == null || parent.path != root.path) {
            return CrashSingleResult.InvalidId("崩溃报告 id 越出固定目录，已拒绝")
        }
        if (isSymlink(file)) {
            return CrashSingleResult.SymlinkRejected("拒绝读取符号链接崩溃报告")
        }
        if (!file.exists() || !file.isFile) {
            return CrashSingleResult.NotFound("未找到崩溃报告：$id")
        }
        val bounded = readBounded(file, SINGLE_FILE_BYTES)
            ?: return CrashSingleResult.NotFound("崩溃报告不可读：$id")
        val rawText = decodeUtf8Safe(bounded.first, bounded.first.size)
        val summary = summarize(rawText.take(SUMMARY_PREFIX_BYTES))
        val redacted = McpDiagnosticRedaction.redactText(rawText)
        val (content, cut) = McpDiagnosticRedaction.truncateUtf8(redacted, SINGLE_FILE_BYTES)
        val truncated = bounded.second || cut
        if (truncated) limitations += "内容已按单件 64 KiB 预算截断"
        return CrashSingleResult.Found(
            report = CrashReportValue(
                id = id,
                atEpochMs = crashTime(file),
                summary = summary,
                content = content,
                truncated = truncated,
            ),
            limitations = limitations,
        )
    }

    private fun resolveRoot(limitations: MutableList<String>): File? {
        val raw = try {
            crashDirProvider()
        } catch (_: Throwable) {
            null
        }
        if (raw == null) {
            limitations += "崩溃目录不可用"
            return null
        }
        if (isSymlink(raw)) {
            limitations += "崩溃目录为符号链接，已拒绝读取"
            return null
        }
        val root = try {
            raw.canonicalFile
        } catch (_: Throwable) {
            limitations += "崩溃目录不可解析"
            return null
        }
        if (!root.exists()) {
            limitations += "崩溃目录不存在"
            return null
        }
        if (!root.isDirectory) {
            limitations += "崩溃路径不是目录"
            return null
        }
        return root
    }

    private fun crashTime(file: File): Long? {
        val fromName = CRASH_TIMESTAMP_PATTERN.find(file.name)?.groupValues?.getOrNull(1)?.toLongOrNull()
        if (fromName != null && fromName > 0L) return fromName
        val modified = try {
            file.lastModified()
        } catch (_: Throwable) {
            0L
        }
        return modified.takeIf { it > 0L }
    }

    private fun summarize(rawPrefix: String): String {
        val redacted = McpDiagnosticRedaction.redactText(rawPrefix)
        val lines = redacted.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val chosen = lines.firstOrNull { !CRASH_HEADER_PATTERN.matches(it) }
            ?: lines.firstOrNull()
            ?: "crash report"
        val (bounded, _) = McpDiagnosticRedaction.truncateUtf8(chosen, SUMMARY_BYTES)
        return bounded.ifBlank { "crash report" }
    }

    private fun readPrefix(file: File, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return ByteArray(0)
        return try {
            FileInputStream(file).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(2048)
                var remaining = maxBytes
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Returns (bytes up to maxBytes, whether the file had more bytes) or null on failure. */
    private fun readBounded(file: File, maxBytes: Int): Pair<ByteArray, Boolean>? {
        return try {
            FileInputStream(file).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                var exceeded = false
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (total + read > maxBytes) {
                        val keep = maxBytes - total
                        if (keep > 0) out.write(buffer, 0, keep)
                        total = maxBytes
                        exceeded = true
                        break
                    }
                    out.write(buffer, 0, read)
                    total += read
                }
                out.toByteArray() to exceeded
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Decodes UTF-8 while dropping an incomplete trailing multi-byte sequence
     * (possible when a raw byte budget cuts a file mid-character).
     */
    private fun decodeUtf8Safe(bytes: ByteArray, length: Int): String {
        if (length <= 0) return ""
        var end = length
        var back = 0
        while (back < 4 && end - 1 - back >= 0 && (bytes[end - 1 - back].toInt() and 0xC0) == 0x80) {
            back++
        }
        if (end - 1 - back >= 0) {
            val lead = bytes[end - 1 - back].toInt() and 0xFF
            val expected = when {
                lead and 0x80 == 0 -> 1
                lead and 0xE0 == 0xC0 -> 2
                lead and 0xF0 == 0xE0 -> 3
                lead and 0xF8 == 0xF0 -> 4
                else -> 1
            }
            val have = back + 1
            if (expected > have) end -= have
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    companion object {
        const val MAX_ID_LENGTH = 128
        const val SINGLE_FILE_BYTES = 64 * 1024
        const val TOTAL_BYTES = 256 * 1024
        private const val BASE_LIMITATION =
            "仅读取本机既有 crash 文件，不读取远端备份、不创建文件或目录"
        private const val SUMMARY_PREFIX_BYTES = 4096
        private const val SUMMARY_BYTES = 512
    }
}
