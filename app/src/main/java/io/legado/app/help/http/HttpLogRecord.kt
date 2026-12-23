package io.legado.app.help.http

import io.legado.app.constant.AppLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class HttpLogRecord(
    val id: Long,
    val time: Long,
    val method: String,
    val path: String,
    val url: String,
    val statusCode: Int,
    val duration: Long,
    val requestHeaders: String,
    val requestBody: String,
    val responseHeaders: String,
    val responseBody: String,
    val error: String?,
) {

    val summary: String
        get() = buildString {
            append("[HTTP#$id] $method ${path.ifBlank { "/" }} -> $statusCode ${duration}ms")
            if (!error.isNullOrBlank()) append(" | $error")
        }

    val detail: String
        get() = buildString {
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            appendLine("HTTP request")
            appendLine("Time: ${dateFormat.format(Date(time))}")
            appendLine("Duration: ${duration}ms")
            appendLine()
            appendLine("Request")
            appendLine("$method $url")
            if (requestHeaders.isNotBlank()) appendLine(requestHeaders)
            if (requestBody.isNotBlank()) {
                appendLine()
                appendLine(requestBody)
            }
            appendLine()
            appendLine("Response")
            appendLine("Status: $statusCode")
            if (responseHeaders.isNotBlank()) appendLine(responseHeaders)
            if (responseBody.isNotBlank()) {
                appendLine()
                appendLine(responseBody)
            }
            if (!error.isNullOrBlank()) {
                appendLine()
                appendLine("Error")
                appendLine(error)
            }
        }

    companion object {
        private val idPattern = Regex("^\\[HTTP#(\\d+)]")

        fun parseId(message: String): Long? {
            return idPattern.find(message)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }
    }
}

/**
 * Optional observer of newly recorded global OkHttp log entries. Invoked
 * outside the HttpLogStore monitor after the legacy in-memory ring update;
 * implementations must copy/bound values themselves and must never throw
 * into the logging path.
 */
fun interface HttpLogRecordListener {
    fun onHttpRecord(record: HttpLogRecord)
}

/**
 * Extracts only the host part of an HTTP URL for the observation payload.
 * Userinfo, path, query and fragment are always dropped; unparsable input
 * yields the non-empty placeholder `unknown` rather than leaking the raw URL.
 */
internal fun httpHostFromUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "unknown"
    val schemeIndex = trimmed.indexOf("://")
    val start = if (schemeIndex >= 0) schemeIndex + 3 else 0
    if (start >= trimmed.length) return "unknown"
    var end = trimmed.length
    for (index in start until trimmed.length) {
        val ch = trimmed[index]
        if (ch == '/' || ch == '?' || ch == '#') {
            end = index
            break
        }
    }
    var authority = if (end > start) trimmed.substring(start, end) else ""
    val at = authority.lastIndexOf('@')
    if (at >= 0) authority = authority.substring(at + 1)
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        authority = if (close > 0) authority.substring(0, close + 1) else ""
    } else {
        val colon = authority.indexOf(':')
        if (colon >= 0) authority = authority.substring(0, colon)
    }
    val host = authority.trim().filter { it.code in 0x21..0x7e }
    if (host.isEmpty()) return "unknown"
    return host.take(253)
}

object HttpLogStore {

    internal const val MAX_RECORDS = 50
    private val idGenerator = AtomicLong()
    private val records = ArrayDeque<HttpLogRecord>(MAX_RECORDS)

    /**
     * Observer used by the MCP event broker while at least one subscription
     * is active. Null means no subscription work is attached.
     */
    @Volatile
    var recordListener: HttpLogRecordListener? = null

    fun nextId(): Long = idGenerator.incrementAndGet()

    fun add(record: HttpLogRecord) {
        val listener: HttpLogRecordListener?
        synchronized(this) {
            records.addFirst(record)
            while (records.size > MAX_RECORDS) {
                records.removeLast()
            }
            AppLog.put(record.summary)
            listener = recordListener
        }
        if (listener != null) {
            runCatching { listener.onHttpRecord(record) }
        }
    }

    @Synchronized
    fun get(id: Long): HttpLogRecord? {
        return records.firstOrNull { it.id == id }
    }

    @Synchronized
    fun latest(limit: Int): List<HttpLogRecord> {
        return records.take(limit.coerceIn(1, MAX_RECORDS))
    }

    @Synchronized
    fun clear() {
        records.clear()
    }
}
