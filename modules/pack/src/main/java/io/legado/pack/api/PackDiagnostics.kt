package io.legado.pack.api

import io.legado.pack.diagnostics.PackLogEntry
import java.io.File

/**
 * Narrow, read-only diagnostics facade used by the host's active log export
 * (batch 6, contract C2). It exposes only bounded, already-redacted data that
 * the manager keeps in memory or on disk; none of the calls execute package
 * code, load a runtime instance, recover installations, start workers or run
 * self-tests.
 *
 * The interface is implemented by the production manager and delegated by the
 * host wrapper so callers never downcast to an internal manager class.
 */
interface PackDiagnosticsReader {

    /**
     * Current-process in-memory ring snapshot for one pack, newest entries
     * last. The limit is clamped by the store's own per-pack bound.
     */
    fun readLogEvents(id: PackId, limit: Int): List<PackLogEntry>

    /** Persisted disk bytes of one pack's log file; read-only accounting. */
    fun readLogBytes(id: PackId): Long

    /** The process-local log file (may not exist); no recovery is performed. */
    fun readLogFile(id: PackId): File

    /**
     * Existing persisted self-test reports for one pack, newest filename
     * first, at most [limit]. Reports are decoded, never executed.
     */
    fun readSelfTestReports(id: PackId, limit: Int): List<SelfTestReport>
}
