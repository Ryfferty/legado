package io.legado.pack.api

/**
 * Narrow, read-only pack event facade (F8 / G2 diagnostics), following the
 * [PackDiagnosticsReader] / [PackMetricsReader] precedent: it never executes
 * package code, loads a runtime instance, starts workers, recovers
 * installations, writes state or holds a manager lock while doing file IO.
 *
 * [DefaultPackManager] implements it over the existing in-memory diagnostic
 * ring (global 2000 events / 500 per pack, process-memory only); the host
 * wrapper forwards it and the host exposes only an already-resolved instance
 * getter so a query never constructs or initializes the manager.
 *
 * The shape maps directly onto the host diagnostics event feed:
 * `snapshot(packId?, limit)` -> [readEvents] and `exists(packId)` -> [hasPack].
 */
interface PackEventReader {

    /**
     * Bounded process-memory diagnostic/network event snapshot, oldest first.
     * When [id] is null the global ring is read; otherwise that pack's ring.
     * [limit] is clamped to the ring bounds; a non-positive limit yields an
     * empty list. Unknown packs yield an empty list (use [hasPack] to
     * distinguish "not installed" from "no events").
     */
    fun readEvents(id: PackId?, limit: Int): List<DiagnosticEvent>

    /** True when [id] is installed in the manager (metadata check only). */
    fun hasPack(id: PackId): Boolean
}

/**
 * Batch 9 (O4 / W3-I): a read-only listener on the manager's live diagnostic
 * event stream.
 *
 * The manager invokes [onDiagnosticEvent] on the thread that recorded the
 * event (a package worker or the caller that delivered a result), *after*
 * the event was committed to the in-memory ring and after the ring lock was
 * released, with a defensive copy of the event. The listener therefore never
 * runs package code, never holds a manager/diagnostics lock and sees exactly
 * the events [PackEventReader.readEvents] returns.
 *
 * A listener must be non-blocking: it runs synchronously inside the pack
 * execution path. An exception thrown by a listener is swallowed by the
 * manager and never reaches the package or the caller.
 */
fun interface PackDiagnosticListener {

    /** One diagnostic event, already committed to the ring. */
    fun onDiagnosticEvent(event: DiagnosticEvent)
}

/**
 * Optional read-only tap over an already resolved manager (Batch 9, O4 /
 * W3-I). Like [PackEventReader] it never executes package code, loads a
 * runtime instance or touches files; it only registers or removes a
 * listener on the manager's diagnostic event store.
 *
 * [DefaultPackManager][io.legado.pack.manager.DefaultPackManager] implements
 * it; the host wrapper forwards it. A listener is identified by object
 * identity, so one owner can remove its own listener without disturbing
 * another owner's.
 */
interface PackEventTap {

    /**
     * Registers [listener]. Registering the same listener again has no
     * effect. Returns true when the listener is registered afterwards.
     */
    fun addDiagnosticListener(listener: PackDiagnosticListener): Boolean

    /**
     * Removes exactly [listener] (by identity). Returns true when this call
     * removed it; another listener is never affected.
     */
    fun removeDiagnosticListener(listener: PackDiagnosticListener): Boolean
}
