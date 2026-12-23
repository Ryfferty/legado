package io.legado.pack.manager

import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** submit 的类型化拒绝原因；manager 按类型计数，不解析 message 文本。 */
internal class PackWorkerRejectedException(
    val reason: Reason,
    message: String,
) : RejectedExecutionException(message) {
    enum class Reason { CLOSED, QUEUE_FULL }
}

/**
 * Clock / wait / interrupt seam of [PackWorker] (batch 9, W3-T T3 and T4).
 *
 * Production always uses [REAL]: `System.nanoTime()`, `Object.wait(millis, nanos)`
 * and `Thread.interrupt()`. Tests inject a controllable implementation so that the
 * nanosecond deadline / remainder wait (T3) and the linearization of the interrupt
 * point against job completion (T4) can be proven with deterministic interleavings
 * instead of sleeping against the wall clock. The seam only replaces these three
 * primitives; it is not a second wait mechanism.
 */
internal interface PackWorkerTiming {
    /** Monotonic clock with the same contract as `System.nanoTime()` (relative, may be negative). */
    fun nanoTime(): Long

    /**
     * One bounded wait on a monitor the caller already holds. The arguments are the
     * `Object.wait` split (whole milliseconds and the nanosecond remainder); the
     * caller guarantees they are never both zero, which would mean "wait forever".
     */
    fun waitNanos(monitor: Any, timeoutMillis: Long, timeoutNanos: Int)

    /** Interrupts [thread]. Called while holding the worker lock; [thread] is the thread bound to the target job. */
    fun interrupt(thread: Thread)

    object REAL : PackWorkerTiming {
        override fun nanoTime(): Long = System.nanoTime()

        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        override fun waitNanos(monitor: Any, timeoutMillis: Long, timeoutNanos: Int) {
            (monitor as Object).wait(timeoutMillis, timeoutNanos)
        }

        override fun interrupt(thread: Thread) = thread.interrupt()
    }
}

/** Overflow-safe arithmetic for nanosecond deadlines; visible to this file only. */
private object NanoDeadline {
    /** `now + nanos` for `nanos >= 0`, pinned to [Long.MAX_VALUE] instead of wrapping. */
    fun add(now: Long, nanos: Long): Long {
        val sum = now + nanos
        return if (now > 0L && sum < 0L) Long.MAX_VALUE else sum
    }

    /** `deadline - now` for `deadline >= now`, pinned to [Long.MAX_VALUE] when the true difference overflows. */
    fun remaining(deadline: Long, now: Long): Long {
        val value = deadline - now
        return if (deadline > 0L && now < 0L && value < 0L) Long.MAX_VALUE else value
    }
}

/**
 * Exactly one daemon worker per pack with a bounded queue.
 *
 * Unlike FutureTask cancellation, this worker distinguishes "still queued" from
 * "already running": a timed-out queued call can be removed without leaking a
 * pending count, while a running call is only declared stopped when its
 * invocation actually returned. That distinction decides between TIMEOUT and
 * the NEEDS_RESTART quarantine.
 *
 * T4: the job that is currently running and the thread that runs it are bound
 * inside the worker lock. The binding is established when the job is taken off
 * the queue, released when its completion is recorded, and consulted by every
 * interrupt ([JobHandle.interruptWorker], [JobHandle.cancel]) while holding the
 * same lock. An interrupt therefore only ever reaches the thread that is bound
 * to the target job at that instant: it can neither slip past the completion of
 * that job onto the next one nor land on a replacement thread.
 */
internal class PackWorker(
    private val packId: PackId,
    private val policy: PackExecutionPolicy,
) : AutoCloseable {

    /** Clock / wait / interrupt seam. The primary constructor always uses [PackWorkerTiming.REAL]. */
    @Volatile
    private var timing: PackWorkerTiming = PackWorkerTiming.REAL

    /** Additive seam-injecting constructor for tests; the primary constructor descriptor is unchanged. */
    internal constructor(packId: PackId, policy: PackExecutionPolicy, timing: PackWorkerTiming) :
        this(packId, policy) {
        this.timing = timing
    }

    private val lock = Object()
    private val queue = java.util.ArrayDeque<Job>()
    private var pending = 0
    private var closed = false
    private val threadRef = AtomicReference<Thread?>()
    private val threadName = "pack-worker-${packId.value}"
    private var lastActivityNanos = 0L

    /**
     * T4 binding guarded by [lock]: the job taken off the queue and the worker
     * thread that is executing it. Set in [takeJob], cleared in [runLoop] right
     * before the completion is recorded, read by [interruptBoundLocked].
     */
    private var boundJob: Job? = null
    private var boundThread: Thread? = null

    fun <T> submit(task: () -> T): JobHandle<T> {
        val handle = JobHandle<T>(task)
        synchronized(lock) {
            if (closed) throw PackWorkerRejectedException(
                PackWorkerRejectedException.Reason.CLOSED,
                "pack worker is closed",
            )
            if (queue.size >= policy.queueCapacity) {
                throw PackWorkerRejectedException(
                    PackWorkerRejectedException.Reason.QUEUE_FULL,
                    "pack worker queue is full",
                )
            }
            queue.addLast(handle.job)
            pending++
            ensureThreadLocked()
            lock.notifyAll()
        }
        return handle
    }

    fun isWorkerThread(): Boolean = Thread.currentThread().name == threadName

    fun hasPendingCalls(): Boolean = synchronized(lock) { pending > 0 }

    /** 只读一致队列状态；worker 自身锁内成对取值，绝不与 manager stateLock 嵌套。 */
    internal fun queueStats(): QueueSnapshot {
        synchronized(lock) {
            val depth = queue.size
            return QueueSnapshot(queueDepth = depth, running = pending - depth > 0)
        }
    }

    internal class QueueSnapshot(val queueDepth: Int, val running: Boolean)

    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = NanoDeadline.add(timing.nanoTime(), TimeUnit.MILLISECONDS.toNanos(timeoutMs))
        synchronized(lock) {
            while (pending > 0) {
                val remaining = NanoDeadline.remaining(deadline, timing.nanoTime())
                if (remaining <= 0L) return pending == 0
                timing.waitNanos(lock, remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
            }
            return true
        }
    }

    fun shutdownBounded(timeoutMs: Long): Boolean {
        var thread: Thread? = null
        synchronized(lock) {
            if (closed) {
                thread = threadRef.get()
            } else {
                closed = true
                thread = threadRef.get()
                val iterator = queue.iterator()
                while (iterator.hasNext()) {
                    val job = iterator.next()
                    iterator.remove()
                    job.cancelFromQueue()
                    pending--
                }
                lock.notifyAll()
            }
        }
        val workerThread = thread
        if (workerThread != null) timing.interrupt(workerThread)
        if (workerThread == null) return true
        return try {
            workerThread.join(timeoutMs)
            !workerThread.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    override fun close() {
        shutdownBounded(policy.closeTimeoutMs)
    }

    private fun ensureThreadLocked() {
        val existing = threadRef.get()
        if (existing != null && existing.isAlive) return
        val thread = Thread({ runLoop() }, threadName).apply {
            isDaemon = true
            threadRef.set(this)
        }
        lastActivityNanos = timing.nanoTime()
        thread.start()
    }

    private fun takeJob(): Job? {
        synchronized(lock) {
            while (true) {
                val next = queue.pollFirst()
                if (next != null) {
                    next.started = true
                    // T4: the binding is established under the same lock that took the job
                    // off the queue, before this thread starts executing it.
                    boundJob = next
                    boundThread = Thread.currentThread()
                    lastActivityNanos = timing.nanoTime()
                    return next
                }
                val idleNanos = timing.nanoTime() - lastActivityNanos
                val keepAliveNanos = TimeUnit.SECONDS.toNanos(IdleKeepAliveSeconds)
                if (closed || idleNanos >= keepAliveNanos) {
                    threadRef.compareAndSet(Thread.currentThread(), null)
                    return null
                }
                val waitNanos = keepAliveNanos - idleNanos
                try {
                    timing.waitNanos(lock, waitNanos / 1_000_000L, (waitNanos % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                    Thread.interrupted()
                    if (closed) {
                        threadRef.compareAndSet(Thread.currentThread(), null)
                        return null
                    }
                }
            }
        }
    }

    private fun runLoop() {
        while (true) {
            val running = takeJob() ?: return
            try {
                val value = running.execute()
                synchronized(lock) {
                    // T4: release the binding before the completion becomes visible.
                    // Every interrupt consults the binding under this same lock, so an
                    // interrupt aimed at this job is issued strictly before this point
                    // and is cleared below before the next job can be taken.
                    unbindLocked(running)
                    running.complete(value)
                    pending--
                    lastActivityNanos = timing.nanoTime()
                    lock.notifyAll()
                }
            } catch (t: Throwable) {
                synchronized(lock) {
                    unbindLocked(running)
                    running.fail(t)
                    pending--
                    lastActivityNanos = timing.nanoTime()
                    lock.notifyAll()
                }
            }
            if (Thread.interrupted()) {
                // An interrupt delivered to this job's task may have gone unobserved by
                // the task; consume it here so the next job starts without a stale status.
                synchronized(lock) {
                    if (closed && queue.isEmpty()) {
                        threadRef.compareAndSet(Thread.currentThread(), null)
                        return
                    }
                }
            }
        }
    }

    /** Must be called while holding [lock]. */
    private fun unbindLocked(job: Job) {
        if (boundJob === job) {
            boundJob = null
            boundThread = null
        }
    }

    /**
     * Must be called while holding [lock]. Interrupts the thread only when [job] is
     * the job currently bound to this worker (i.e. it was taken off the queue and its
     * completion has not been recorded yet); queued, completed and foreign jobs are a
     * no-op. Lock order stays worker `lock` -> job `monitor`: this path never takes
     * the job monitor.
     */
    private fun interruptBoundLocked(job: Job) {
        if (boundJob !== job) return
        val thread = boundThread ?: return
        timing.interrupt(thread)
    }

    internal class Job(val task: () -> Any?) {
        @Volatile
        var started = false
        private var done = false
        private var cancelled = false
        private var result: Any? = null
        private var failure: Throwable? = null
        private val monitor = Object()

        fun execute(): Any? = task()

        fun complete(value: Any?) {
            synchronized(monitor) {
                if (cancelled) return
                result = value
                done = true
                monitor.notifyAll()
            }
        }

        fun fail(error: Throwable) {
            synchronized(monitor) {
                if (cancelled) return
                failure = error
                done = true
                monitor.notifyAll()
            }
        }

        fun cancelFromQueue() {
            synchronized(monitor) {
                cancelled = true
                done = true
                monitor.notifyAll()
            }
        }

        fun isStarted(): Boolean = synchronized(monitor) { started }

        fun isDone(): Boolean = synchronized(monitor) { done }

        /** Old public shape (descriptor kept): millisecond budget on the real clock. */
        fun awaitDone(timeoutMs: Long): Boolean =
            awaitDoneNanos(TimeUnit.MILLISECONDS.toNanos(timeoutMs), PackWorkerTiming.REAL)

        /**
         * T3: waits against a nanosecond deadline, spending the budget as whole
         * milliseconds plus the nanosecond remainder instead of truncating it to whole
         * milliseconds. A budget `<= 0` never waits; a budget that overflows saturates
         * at [Long.MAX_VALUE] nanoseconds instead of wrapping into an immediate timeout.
         * Returns `true` once the job is done.
         */
        fun awaitDoneNanos(timeoutNanos: Long, timing: PackWorkerTiming): Boolean {
            synchronized(monitor) {
                if (done || timeoutNanos <= 0L) return done
                val deadline = NanoDeadline.add(timing.nanoTime(), timeoutNanos)
                while (!done) {
                    val remaining = NanoDeadline.remaining(deadline, timing.nanoTime())
                    if (remaining <= 0L) return done
                    timing.waitNanos(monitor, remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
                }
                return true
            }
        }

        fun getResult(): Any? {
            synchronized(monitor) {
                if (cancelled) throw CancellationException("pack job was cancelled")
                if (!done) throw IllegalStateException("pack job is not done")
                failure?.let { throw ExecutionException(it) }
                return result
            }
        }
    }

    inner class JobHandle<T>(task: () -> T) : Future<T> {
        internal val job = Job { task() }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            var removed: Job? = null
            synchronized(lock) {
                if (queue.remove(job)) {
                    pending--
                    lock.notifyAll()
                    removed = job
                } else if (mayInterruptIfRunning) {
                    // The job was taken off the queue (it is running): only the thread
                    // bound to this very job may be interrupted (T4).
                    interruptBoundLocked(job)
                }
            }
            val queued = removed
            if (queued != null) {
                queued.cancelFromQueue()
                return true
            }
            return false
        }

        override fun isCancelled(): Boolean =
            job.isDone() &&
                (runCatching { job.getResult() }.exceptionOrNull() is CancellationException)

        override fun isDone(): Boolean = job.isDone()

        override fun get(): T = getResultTyped()

        override fun get(timeout: Long, unit: TimeUnit): T {
            // T3: wait the nanosecond budget (TimeUnit.toNanos saturates a positive
            // overflow at Long.MAX_VALUE) instead of truncating it with toMillis, so a
            // sub-millisecond budget is a real bounded wait and not an immediate timeout.
            if (!job.awaitDoneNanos(unit.toNanos(timeout), timing)) {
                throw TimeoutException("pack job did not finish in time")
            }
            return getResultTyped()
        }

        @Suppress("UNCHECKED_CAST")
        private fun getResultTyped(): T = job.getResult() as T

        /**
         * Removes the job if it is still queued. Returns true when it never
         * started, so the caller can report TIMEOUT without quarantine.
         */
        fun cancelIfQueued(): Boolean = cancel(false)

        /** Old public shape (descriptor kept): millisecond budget. */
        fun awaitStopped(timeoutMs: Long): Boolean =
            awaitStoppedNanos(TimeUnit.MILLISECONDS.toNanos(timeoutMs))

        /** Bounded wait (nanosecond budget) for this job to actually finish. */
        fun awaitStoppedNanos(timeoutNanos: Long): Boolean = job.awaitDoneNanos(timeoutNanos, timing)

        /**
         * T4: interrupts the worker thread only if this job is the one currently
         * running, decided under the worker lock and ordered against the job's
         * completion and against taking the next job. A queued, completed or foreign
         * job is a no-op.
         */
        fun interruptWorker() {
            synchronized(lock) { interruptBoundLocked(job) }
        }
    }

    companion object {
        private const val IdleKeepAliveSeconds = 30L
    }
}