package io.legado.pack.diagnostics

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.storage.PackJsonText

/**
 * Safe projection of an existing self-test report for the batch 6 log export
 * (contract C2/C3).
 *
 * The projection never executes a self-test. It keeps only the closed
 * whitelist (runId, ref, status, startedAt, finishedAt, numeric metrics,
 * summary.kind) plus case/diagnostic entries whose free-text fields pass the
 * C3 text rules (4 KB cap, nested-JSON key omission, URL/PEM handling). If the
 * full projection would exceed [MAX_PROJECTED_BYTES] the case and diagnostic
 * detail is omitted conservatively; the identifying header is always kept.
 */
object SelfTestReportProjector {

    /** C2 per-pack projected report cap. */
    const val MAX_PROJECTED_BYTES: Int = 128 * 1024

    /**
     * Selects the one report exported per pack.
     *
     * The manager's `selfTestReport(id, null)` result (latest pointer first,
     * filename-descending fallback) is authoritative when present. Without a
     * pointer, existing candidates are ordered by their own finishedAt
     * (runId as the stable tie-breaker), never by side effects.
     */
    fun selectLatest(
        pointerReport: SelfTestReport?,
        recentReports: List<SelfTestReport>,
    ): SelfTestReport? {
        if (pointerReport != null) return pointerReport
        return recentReports.maxWithOrNull(
            compareBy<SelfTestReport> { it.finishedAtEpochMs }.thenBy { it.runId },
        )
    }

    fun project(report: SelfTestReport): String {
        val full = build(report, includeDetails = true, includeNotes = true)
        if (full.toByteArray(Charsets.UTF_8).size <= MAX_PROJECTED_BYTES) return full
        // Conservative omission: the identifying header and metrics stay, the
        // free-text-heavy detail is dropped rather than truncated into an
        // unreadable half-JSON document.
        val withoutDetail = build(report, includeDetails = false, includeNotes = true)
        if (withoutDetail.toByteArray(Charsets.UTF_8).size <= MAX_PROJECTED_BYTES) {
            return withoutDetail
        }
        return build(report, includeDetails = false, includeNotes = false)
    }

    private fun build(
        report: SelfTestReport,
        includeDetails: Boolean,
        includeNotes: Boolean,
    ): String {
        val cases = if (includeDetails) report.cases.map { caseJson(it) } else emptyList()
        val diagnostics =
            if (includeDetails) report.diagnostics.map { diagnosticJson(it) } else emptyList()
        return buildString(1024) {
            append('{')
            append("\"runId\":").append(PackJsonText.quote(report.runId))
            append(",\"ref\":{")
            append("\"id\":").append(PackJsonText.quote(report.packRef.id.value))
            append(",\"revision\":").append(PackJsonText.quote(report.packRef.revision.value))
            append(",\"epoch\":").append(report.packRef.epoch)
            append('}')
            append(",\"status\":")
                .append(PackJsonText.quote(if (report.passed) "passed" else "failed"))
            append(",\"startedAt\":").append(report.startedAtEpochMs)
            append(",\"finishedAt\":").append(report.finishedAtEpochMs)
            append(",\"metrics\":{")
            append("\"elapsedMs\":").append(report.metrics.elapsedMs)
            append(",\"workerCpuMs\":")
            report.metrics.workerCpuMs?.let { append(it) } ?: append("null")
            append(",\"networkBytesIn\":").append(report.metrics.networkBytesIn)
            append(",\"networkBytesOut\":").append(report.metrics.networkBytesOut)
            append(",\"logBytes\":").append(report.metrics.logBytes)
            append(",\"notes\":[")
            if (includeNotes) {
                var firstNote = true
                report.metrics.notes.forEach { note ->
                    val safeNote = PackDiagnosticsRedaction.redactJsonOrText(note)
                        ?: return@forEach
                    if (!firstNote) append(',')
                    firstNote = false
                    append(PackJsonText.quote(safeNote))
                }
            }
            append("]}")
            append(",\"summary\":{\"kind\":\"self_test\"}")
            append(",\"cases\":[")
            cases.forEachIndexed { index, json ->
                if (index > 0) append(',')
                append(json)
            }
            append(']')
            append(",\"diagnostics\":[")
            diagnostics.forEachIndexed { index, json ->
                if (index > 0) append(',')
                append(json)
            }
            append(']')
            append('}')
        }
    }

    private fun caseJson(case: SelfTestCaseResult): String = buildString(256) {
        append('{')
        append("\"name\":")
        appendFreeTextField(case.name)
        append(",\"status\":").append(PackJsonText.quote(case.status.name))
        append(",\"elapsedMs\":").append(case.elapsedMs)
        append(",\"message\":")
        appendFreeTextField(case.message)
        append(",\"dataJson\":")
        val dataJson = case.dataJson
        val safeData = dataJson?.let { PackDiagnosticsRedaction.redactJsonOrText(it) }
        if (safeData == null) {
            append("null")
        } else {
            append(PackJsonText.quote(safeData))
        }
        append('}')
    }

    private fun diagnosticJson(diagnostic: PackDiagnostic): String = buildString(256) {
        append('{')
        append("\"code\":").append(PackJsonText.quote(diagnostic.code.wire))
        append(",\"message\":")
        appendFreeTextField(diagnostic.message)
        append(",\"path\":")
        appendFreeTextField(diagnostic.path)
        append(",\"details\":{")
        var first = true
        diagnostic.details.entries.sortedBy { it.key }.forEach { (key, value) ->
            if (PackDiagnosticsRedaction.isSensitiveKey(key)) return@forEach
            val safeValue = PackDiagnosticsRedaction.redactJsonOrText(value) ?: return@forEach
            if (!first) append(',')
            first = false
            append(PackJsonText.quote(key)).append(':')
                .append(PackJsonText.quote(safeValue))
        }
        append("}}")
    }

    /**
     * C3 free-text field: nested JSON is parsed and its sensitive key/value
     * pairs are omitted as a whole; plain text gets the text-level rules.
     * `null` is the conservative omission for unparsable JSON-looking input.
     */
    private fun StringBuilder.appendFreeTextField(value: String?) {
        val safe = value?.let { PackDiagnosticsRedaction.redactJsonOrText(it) }
        if (safe == null) {
            append("null")
        } else {
            append(PackJsonText.quote(safe))
        }
    }
}
