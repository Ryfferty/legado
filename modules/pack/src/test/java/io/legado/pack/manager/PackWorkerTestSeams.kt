package io.legado.pack.manager

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Test-only controllable clock / wait / interrupt seam for [PackWorker] (batch 9,
 * W3-T T3 and T4). Production always uses [PackWorkerTiming.REAL].
 *
 * The scripted wait records every `(millis, nanos)` split the worker requests. By
 * default a scripted wait does not really block: it advances the fake clock by the
 * requested budget, as if the wait had fully elapsed. Tests that need real
 * blocking (a caller waiting for a job that finishes, or an interruptible caller)
 * keep real waits on the `monitor.wait` primitive.
 */
internal class ScriptedTiming(
    @Volatile var now: Long = 1_000_000_000_000L,
    /** When true [nanoTime] reads the real monotonic clock instead of [now]. */
    @Volatile var realClock: Boolean = false,
    /**
     * true (default): waits use the real `Object.wait`. false: waits only advance the
     * fake clock by the requested budget, as if the wait had fully elapsed.
     */
    @Volatile var realWaits: Boolean = true,
) : PackWorkerTiming {

    /**
     * Every wait request as `(whole milliseconds, nanosecond remainder)`, in order,
     * requested by a thread other than the pack worker itself (i.e. by callers of
     * `get` / `awaitStopped` / `awaitIdle`).
     */
    val waits = CopyOnWriteArrayList<Pair<Long, Int>>()

    /** Waits requested by the pack worker thread's own idle loop, kept apart from [waits]. */
    val workerWaits = CopyOnWriteArrayList<Pair<Long, Int>>()

    /** Every thread handed to the interrupt seam, in order. */
    val interrupted = CopyOnWriteArrayList<Thread>()

    /**
     * When non-null only waits on a monitor in this set are scripted; every other
     * monitor keeps a real wait. Used to script the worker's own idle wait while
     * callers still block for real on job monitors.
     */
    @Volatile var scriptedMonitorsOnly: Set<Any>? = null

    /** Custom clock advance for a scripted wait: receives the requested nanos, returns the nanos to add. */
    @Volatile var advanceOverride: ((Long) -> Long)? = null

    /**
     * Hook invoked by the interrupt seam while the worker lock is held. It observes
     * the target thread and may perform the interrupt itself; returning true means
     * the seam must not interrupt again.
     */
    @Volatile var onInterrupt: ((Thread) -> Boolean)? = null

    override fun nanoTime(): Long = if (realClock) System.nanoTime() else now

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    override fun waitNanos(monitor: Any, timeoutMillis: Long, timeoutNanos: Int) {
        val requested = timeoutMillis * 1_000_000L + timeoutNanos
        if (Thread.currentThread().name.startsWith("pack-worker-")) {
            workerWaits += timeoutMillis to timeoutNanos
        } else {
            waits += timeoutMillis to timeoutNanos
        }
        val scripted = when (val only = scriptedMonitorsOnly) {
            null -> !realWaits
            else -> monitor in only
        }
        if (scripted) {
            now += advanceOverride?.invoke(requested) ?: requested
        } else {
            (monitor as Object).wait(timeoutMillis, timeoutNanos)
        }
    }

    override fun interrupt(thread: Thread) {
        interrupted += thread
        if (onInterrupt?.invoke(thread) != true) thread.interrupt()
    }
}
