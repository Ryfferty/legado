package io.legado.pack.diagnostics

import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackMetricsSnapshot
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-pack counters for metrics mediated by framework primitives.
 *
 * These are lower bounds: trusted DEX/native code can open files/sockets
 * directly. The manager adds that caveat to reports for such packs.
 *
 * All counters are monotonic and saturate at [Long.MAX_VALUE] (setting the
 * overflow flag) instead of wrapping negative. The CPU accounting is filled
 * only when the host injected a [io.legado.pack.api.PackWorkerCpuClock] and a
 * start/end pair was sampled successfully; otherwise the snapshot reports
 * null plus a reason, never a fabricated 0.
 */
public class PackMetricsTracker {

    private val elapsedMs = AtomicLong()
    private val networkBytesIn = AtomicLong()
    private val networkBytesOut = AtomicLong()
    private val logBytes = AtomicLong()
    private val queueRejectedCount = AtomicLong()
    private val timeoutCount = AtomicLong()

    private val workerCpuNanos = AtomicLong()
    private val cpuSamples = AtomicLong()
    private val cpuSampleFailures = AtomicLong()
    private val cpuPending = AtomicInteger()

    @Volatile
    private var cpuClockUnavailable = false

    @Volatile
    private var overflowed = false

    fun addElapsed(ms: Long) {
        if (ms > 0L) addSaturating(elapsedMs, ms)
    }

    fun addNetworkIn(bytes: Long) {
        if (bytes > 0L) addSaturating(networkBytesIn, bytes)
    }

    fun addNetworkOut(bytes: Long) {
        if (bytes > 0L) addSaturating(networkBytesOut, bytes)
    }

    fun addLogBytes(bytes: Long) {
        if (bytes > 0L) addSaturating(logBytes, bytes)
    }

    fun addQueueRejected() {
        addSaturating(queueRejectedCount, 1L)
    }

    fun addTimeout() {
        addSaturating(timeoutCount, 1L)
    }

    fun addWorkerCpuNanos(nanos: Long) {
        if (nanos <= 0L) return
        addSaturating(workerCpuNanos, nanos)
        cpuSamples.incrementAndGet()
    }

    fun markCpuSampleFailed() {
        cpuSampleFailures.incrementAndGet()
    }

    fun markCpuClockUnavailable() {
        cpuClockUnavailable = true
    }

    fun markCpuObservationIncomplete() {
        cpuPending.incrementAndGet()
    }

    fun cpuObservationClosed() {
        cpuPending.updateAndGet { maxOf(it - 1, 0) }
    }

    fun snapshot(notes: List<String> = emptyList()): PackMetrics = PackMetrics(
        elapsedMs = elapsedMs.get().coerceAtLeast(0L),
        workerCpuMs = liveWorkerCpuMs(),
        networkBytesIn = networkBytesIn.get().coerceAtLeast(0L),
        networkBytesOut = networkBytesOut.get().coerceAtLeast(0L),
        logBytes = logBytes.get().coerceAtLeast(0L),
        notes = notes + statusNotes(),
    )

    /** live 读数据形状（X3 readMetrics）：直接复用公开快照的 Counters 类型。 */
    internal fun liveCounters(): PackMetricsSnapshot.Counters = PackMetricsSnapshot.Counters(
        elapsedMs = elapsedMs.get().coerceAtLeast(0L),
        workerCpuMs = liveWorkerCpuMs(),
        workerCpuReason = liveWorkerCpuReason(),
        networkBytesIn = networkBytesIn.get().coerceAtLeast(0L),
        networkBytesOut = networkBytesOut.get().coerceAtLeast(0L),
        logBytes = logBytes.get().coerceAtLeast(0L),
        queueRejectedCount = queueRejectedCount.get().coerceAtLeast(0L),
        timeoutCount = timeoutCount.get().coerceAtLeast(0L),
        overflow = overflowed,
    )

    /** 供 manager 快照 notes 使用的状态说明（与 [PackMetrics.notes] 同款口径）。 */
    internal fun statusNotes(): List<String> {
        val notes = ArrayList<String>()
        if (cpuClockUnavailable) {
            notes += "cpu-clock-unavailable"
        } else if (cpuSamples.get() == 0L && cpuSampleFailures.get() == 0L) {
            notes += "cpu-not-sampled"
        }
        if (cpuSampleFailures.get() > 0L) notes += "cpu-sample-failed"
        if (cpuPending.get() > 0) notes += "cpuIncomplete"
        if (overflowed) notes += "counter-overflow"
        return notes
    }

    /** 成功配对采样累计的纳秒数；测试用于断言“内部累计 ns、读出才换算 ms”。 */
    internal fun workerCpuNanosForTest(): Long = workerCpuNanos.get()

    private fun liveWorkerCpuMs(): Long? = when {
        cpuClockUnavailable || cpuSamples.get() == 0L -> null
        cpuSampleFailures.get() > 0L -> null
        else -> workerCpuNanos.get() / 1_000_000L    // 可能是 0，合法
    }

    private fun liveWorkerCpuReason(): String? = when {
        liveWorkerCpuMs() != null -> null
        cpuClockUnavailable -> "cpu-clock-unavailable"
        cpuSampleFailures.get() > 0L -> "cpu-sample-failed"
        else -> "cpu-not-sampled"
    }

    /** 单调饱和累加：溢出钉在 Long.MAX_VALUE 并置 overflow 标记，不回负。 */
    private fun addSaturating(counter: AtomicLong, delta: Long) {
        counter.updateAndGet { current ->
            if (delta < 0L) {
                current
            } else if (current > Long.MAX_VALUE - delta) {
                overflowed = true
                Long.MAX_VALUE
            } else {
                current + delta
            }
        }
    }

    companion object {
        fun delta(before: PackMetrics, after: PackMetrics): PackMetrics =
            delta(before, after, workerCpuDeltaValid = true)

        internal fun delta(
            before: PackMetrics,
            after: PackMetrics,
            workerCpuDeltaValid: Boolean,
        ): PackMetrics = PackMetrics(
            elapsedMs = (after.elapsedMs - before.elapsedMs).coerceAtLeast(0L),
            workerCpuMs = if (workerCpuDeltaValid &&
                before.workerCpuMs != null &&
                after.workerCpuMs != null
            ) {
                (after.workerCpuMs - before.workerCpuMs).coerceAtLeast(0L)
            } else {
                null
            },
            networkBytesIn = (after.networkBytesIn - before.networkBytesIn).coerceAtLeast(0L),
            networkBytesOut = (after.networkBytesOut - before.networkBytesOut).coerceAtLeast(0L),
            logBytes = (after.logBytes - before.logBytes).coerceAtLeast(0L),
            notes = after.notes + if (!workerCpuDeltaValid) {
                listOf("workerCpuMs unavailable: measurement epoch changed")
            } else {
                emptyList()
            },
        )
    }
}