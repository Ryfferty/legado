package io.legado.pack.diagnostics

import io.legado.pack.api.PackId
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import java.util.LinkedHashMap

/**
 * One published, immutable "pack activity" entry for the crash-diagnostics
 * snapshot (batch 6, contract C1).
 *
 * The field set is closed: packId, ref (revision#epoch), state, lastEventType
 * and lastEventTimeMillis. No free text is ever carried here, so the entry is
 * safe to append to a crash file even when the crash itself happened inside
 * pack code.
 */
data class PackSupportEntry(
    val packId: String,
    val revision: String,
    val epoch: Long,
    val state: PackSupportState,
    val lastEventType: PackSupportEventType,
    val lastEventTimeMillis: Long,
) {
    init {
        require(PackId.parse(packId) != null) { "invalid pack id in support entry" }
        require(RevisionId.parse(revision) != null) { "invalid revision in support entry" }
        require(epoch >= 0L) { "epoch must be >= 0" }
        require(lastEventTimeMillis > 0L) { "lastEventTimeMillis must be positive" }
    }

    /** Compact version reference: immutable revision plus its admission epoch. */
    val ref: String get() = "$revision#$epoch"

    /**
     * Wire form used in the crash file and the export summary:
     * `packId,ref,state,lastEventType,lastEventTimeMillis`. All components are
     * validated ASCII (pack id / revision / enum wire names / digits), so the
     * line contains no commas, newlines or free text from package authors.
     */
    fun wireLine(): String =
        "$packId,$ref,${state.wire},${lastEventType.wire},$lastEventTimeMillis"

    fun wireBytes(): Int = wireLine().toByteArray(Charsets.UTF_8).size

    companion object {
        /**
         * Maximum serialized bytes of one entry, newline included. The closed
         * field set keeps the theoretical maximum (64-char pack id, 64-char
         * revision, 19-digit epoch and wall clock) below this value.
         */
        const val MAX_ENTRY_BYTES: Int = 200
    }
}

/** State of the most recent active event of a pack (C1: active/completed/failed). */
enum class PackSupportState(val wire: String) {
    ACTIVE("active"),
    COMPLETED("completed"),
    FAILED("failed"),
}

/** Admission kind of the most recent active event (C1: call/selftest/task). */
enum class PackSupportEventType(val wire: String) {
    CALL("call"),
    SELF_TEST("selftest"),
    TASK("task"),
}

/**
 * Immutable snapshot of the packs that are currently in flight or that had a
 * real code-execution admission during this process (C1). Entries are ordered
 * most recent first. The snapshot is bounded: at most [MAX_ENTRIES] entries,
 * each entry at most [PackSupportEntry.MAX_ENTRY_BYTES] and the whole
 * serialized list at most [MAX_TOTAL_BYTES].
 */
class PackSupportSnapshot(
    entries: List<PackSupportEntry>,
    val generatedAtEpochMillis: Long,
) {
    val entries: List<PackSupportEntry> = entries.toList()

    init {
        require(generatedAtEpochMillis > 0L) { "generatedAtEpochMillis must be positive" }
        require(this.entries.size <= MAX_ENTRIES) {
            "pack support snapshot exceeds $MAX_ENTRIES entries"
        }
        this.entries.forEach { entry ->
            require(entry.wireBytes() <= PackSupportEntry.MAX_ENTRY_BYTES) {
                "pack support entry exceeds ${PackSupportEntry.MAX_ENTRY_BYTES} bytes"
            }
        }
        require(serializedBytes() <= MAX_TOTAL_BYTES) {
            "pack support snapshot exceeds $MAX_TOTAL_BYTES bytes"
        }
    }

    fun renderLines(): List<String> = entries.map { it.wireLine() }

    /** Serialized size of all entry lines, each followed by a newline. */
    fun serializedBytes(): Int = entries.sumOf { it.wireBytes() + 1 }

    companion object {
        const val MAX_ENTRIES: Int = 32
        const val MAX_TOTAL_BYTES: Int = 8 * 1024

        /** Column header for the crash-file section; not a data field. */
        const val COLUMNS: String = "packId,ref,state,lastEventType,lastEventTimeMillis"
    }
}

/**
 * Process-wide carrier of the last published support snapshot. The crash
 * handler reads only this volatile reference; it never constructs the pack
 * manager, takes a manager lock, recovers from disk or executes package code.
 *
 * Publication is atomic because the value is an immutable snapshot built on
 * the normal caller thread (admission/completion/lifecycle transition), not
 * lazily on the crash path.
 */
object PackSupportSnapshotPublisher {

    @Volatile
    private var published: PackSupportSnapshot? = null

    fun publish(snapshot: PackSupportSnapshot) {
        published = snapshot
    }

    /** Clears the published value (manager close and tests). */
    fun clear() {
        published = null
    }

    fun current(): PackSupportSnapshot? = published
}

/**
 * Thread-local hint set only by the host's scheduled-task runner around the
 * synchronous invocation. Admission reads it to label a real call admission
 * as `task` (C1) without changing the public PackInvocation/PackManager
 * contracts. If the runner never sets it, the call is `call` as usual.
 */
object PackScheduledTaskContext {

    private val scheduledTask = ThreadLocal<Boolean>()

    fun <T> asScheduledTask(block: () -> T): T {
        val previous = scheduledTask.get()
        scheduledTask.set(true)
        try {
            return block()
        } finally {
            if (previous == null) scheduledTask.remove() else scheduledTask.set(previous)
        }
    }

    fun isScheduledTask(): Boolean = scheduledTask.get() == true
}

/**
 * Bounded, process-lifetime activity tracker backing C1.
 *
 * * A pack enters the list only when package code is actually admitted
 *   (invoke / self-test / scheduled task), never on import/enable/disable.
 * * In-flight calls keep the entry in [PackSupportState.ACTIVE]; the entry
 *   moves to COMPLETED/FAILED when the last admitted call returns.
 * * Disable, uninstall and revision/epoch replacement remove the entry so a
 *   stale identity is never reported.
 * * The list is bounded FIFO by 32 entries, most recent event first; the
 *   process lifetime is the only retention window (no disk persistence).
 */
internal class PackSupportActivityTracker(
    private val clock: () -> Long = System::currentTimeMillis,
    private val publish: (PackSupportSnapshot) -> Unit = PackSupportSnapshotPublisher::publish,
) {

    private val lock = Any()

    /** Insertion order is oldest -> newest; output is reversed. */
    private val entries = LinkedHashMap<PackId, PackSupportEntry>()

    /**
     * In-flight admission count per full identity (id + revision + epoch), not
     * per pack id. An old revision/epoch completion must not consume the
     * in-flight slot of the current identity: with an id-keyed counter, an old
     * completion arriving after a removal/replacement decrements the new
     * identity and the next new completion reports COMPLETED while another
     * call is still running.
     */
    private val inFlight = HashMap<PackRef, Int>()

    fun onAdmission(id: PackId, ref: PackRef, eventType: PackSupportEventType) {
        synchronized(lock) {
            val now = clock()
            inFlight[ref] = (inFlight[ref] ?: 0) + 1
            entries.remove(id)
            entries[id] = PackSupportEntry(
                packId = id.value,
                revision = ref.revision.value,
                epoch = ref.epoch,
                state = PackSupportState.ACTIVE,
                lastEventType = eventType,
                lastEventTimeMillis = now,
            )
            while (entries.size > PackSupportSnapshot.MAX_ENTRIES) {
                val oldest = entries.keys.first()
                entries.remove(oldest)
            }
            publishLocked(now)
        }
    }

    fun onCompletion(id: PackId, ref: PackRef, succeeded: Boolean) {
        synchronized(lock) {
            // Counters are keyed by the admitted identity; a completion that
            // has no matching admission (removed/replaced identity) is ignored
            // and can neither relabel the current identity nor resurrect the
            // entry.
            val current = inFlight[ref] ?: return
            val remaining = current - 1
            if (remaining == 0) {
                inFlight.remove(ref)
            } else {
                inFlight[ref] = remaining
            }
            val entry = entries[id] ?: return
            // A stale completion (disable/uninstall/revision replacement) must
            // not resurrect or relabel the current identity.
            if (entry.revision != ref.revision.value || entry.epoch != ref.epoch) return
            val now = clock()
            val state = when {
                remaining > 0 -> PackSupportState.ACTIVE
                succeeded -> PackSupportState.COMPLETED
                else -> PackSupportState.FAILED
            }
            entries.remove(id)
            entries[id] = entry.copy(state = state, lastEventTimeMillis = now)
            publishLocked(now)
        }
    }

    fun onRemoved(id: PackId) {
        synchronized(lock) {
            val hadEntry = entries.remove(id) != null
            inFlight.keys.removeAll { it.id == id }
            if (hadEntry) publishLocked(clock())
        }
    }

    fun clear() {
        synchronized(lock) {
            val hadEntries = entries.isNotEmpty()
            entries.clear()
            inFlight.clear()
            if (hadEntries) publishLocked(clock())
        }
    }

    fun current(): PackSupportSnapshot = synchronized(lock) {
        snapshotLocked(clock())
    }

    private fun publishLocked(now: Long) {
        publish(snapshotLocked(now))
    }

    private fun snapshotLocked(now: Long): PackSupportSnapshot =
        PackSupportSnapshot(entries.values.reversed(), now)
}
