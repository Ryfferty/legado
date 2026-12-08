package io.legado.app.help.pack

import io.legado.pack.diagnostics.PackDiagnosticsRedaction
import io.legado.pack.diagnostics.PackSupportSnapshot

/**
 * Pure (JVM-testable) builder for the crash-file pack section (batch 6,
 * contracts C1/C3).
 *
 * No-pack rule (C3, no exception): when [enrichCrashLog] receives
 * `hasPackTrace = false`, it returns the original crash text untouched and
 * never evaluates [readSnapshot]. The caller's params map, exception stack and
 * both write destinations stay byte-for-byte identical to the pre-batch
 * behavior.
 *
 * Extension branch: the existing crash text (headers + stack) is first passed
 * through the shared C3 text rules (headers/Bearer/Basic/secret assignments,
 * PEM blocks, URL userinfo/query) while stack frames stay intact; then one
 * bounded section is appended with only the C1 fields. Any failure in reading
 * or formatting returns the original text, so diagnostics can never replace
 * the original crash.
 */
object PackCrashLogSections {

    const val SECTION_HEADER: String = "\n[PackSupport]\n"
    const val UNAVAILABLE_MARKER: String = "pack-activity: unavailable"
    const val EMPTY_MARKER: String = "pack-activity: (empty)"

    fun enrichCrashLog(
        original: String,
        hasPackTrace: Boolean,
        readSnapshot: () -> PackSupportSnapshot?,
    ): String {
        if (!hasPackTrace) return original
        return try {
            PackDiagnosticsRedaction.redactText(original) + buildActivitySection(readSnapshot)
        } catch (_: Throwable) {
            // Crash-path safety: never let new diagnostics overwrite the
            // original crash report or throw out of the handler.
            original
        }
    }

    fun buildActivitySection(readSnapshot: () -> PackSupportSnapshot?): String {
        val snapshotResult = runCatching(readSnapshot)
        return buildString(256) {
            append(SECTION_HEADER)
            append("pack-activity: columns=").append(PackSupportSnapshot.COLUMNS).append('\n')
            if (snapshotResult.isFailure) {
                append(UNAVAILABLE_MARKER).append('\n')
                return@buildString
            }
            val lines = snapshotResult.getOrNull()?.renderLines().orEmpty()
            if (lines.isEmpty()) {
                // Gate true but nothing is active in this process: the honest
                // answer is an empty list, never a placeholder pack id.
                append(EMPTY_MARKER).append('\n')
            } else {
                lines.forEach { line ->
                    append(line).append('\n')
                }
            }
        }
    }
}
