package io.legado.pack.manager

import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Batch 9, W3-T T3: `JobHandle.get(timeout, unit)` spends its budget against a
 * nanosecond deadline.
 *
 * Before the fix the budget was converted with `toMillis`, so `get(500,
 * MICROSECONDS)` waited 0 ms and timed out at once, any sub-millisecond remainder
 * of the manager's deadline was dropped (up to one millisecond early, which can
 * wrongly report TIMEOUT and mark the pack broken), and an overflowing budget
 * wrapped into a negative deadline (an immediate timeout instead of a long wait).
 *
 * The budget arithmetic is verified through the [ScriptedTiming] seam, which
 * records every `Object.wait(millis, nanos)` split the handle requests and moves a
 * fake clock: no sleeping against the wall clock is involved. One test runs the
 * real timing to pin the lower bound of a real sub-millisecond wait.
 */
class PackWorkerWaitPrecisionTest {

    private val packId = PackId.require("t3-precision")
    private val policy = PackExecutionPolicy(queueCapacity = 4, closeTimeoutMs = 2_000)

    /** A job that blocks on [park] until the test releases it, so it is never done by itself. */
    private fun blockedJob(worker: PackWorker, park: CountDownLatch): PackWorker.JobHandle<String> =
        worker.submit {
            park.await(10, TimeUnit.SECONDS)
            "late"
        }

    private fun awaitStarted(handle: PackWorker.JobHandle<*>) {
        assertTrue("the worker must take the job", awaitCondition { handle.job.isStarted() })
    }

    @Test(timeout = 30_000)
    fun subMillisecondBudgetIsWaitedToItsNanosecondDeadlineInsteadOfBeingTruncatedToZero() {
        val timing = ScriptedTiming(realWaits = false)
        val worker = PackWorker(packId, policy, timing)
        val park = CountDownLatch(1)
        try {
            val handle = blockedJob(worker, park)
            awaitStarted(handle)
            val before = timing.now

            assertThrows(TimeoutException::class.java) {
                handle.get(500, TimeUnit.MICROSECONDS)
            }

            // The whole 500 000 ns budget is requested as one bounded wait of
            // wait(0 ms, 500 000 ns) and consumed: toMillis(500 µs) == 0 would have
            // produced no wait at all and an immediate timeout.
            assertEquals(listOf(0L to 500_000), timing.waits.toList())
            assertEquals(before + 500_000L, timing.now)
        } finally {
            park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun remainderNanosAreWaitedAfterTheWholeMillisecondPart() {
        val timing = ScriptedTiming(realWaits = false)
        var advances = 0
        // The first wait leaves exactly one nanosecond on the clock, so the loop must
        // come back for the remainder instead of treating the budget as whole milliseconds.
        timing.advanceOverride = { requested -> if (advances++ == 0) requested - 1L else requested }
        val worker = PackWorker(packId, policy, timing)
        val park = CountDownLatch(1)
        try {
            val handle = blockedJob(worker, park)
            awaitStarted(handle)

            assertThrows(TimeoutException::class.java) {
                handle.get(2_500_250L, TimeUnit.NANOSECONDS)
            }

            // wait(2 ms, 500 250 ns) then wait(0 ms, 1 ns): the nanosecond remainder is
            // kept, and no wait is ever requested as (0 ms, 0 ns), which would wait forever.
            assertEquals(listOf(2L to 500_250, 0L to 1), timing.waits.toList())
        } finally {
            park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun zeroOrNegativeTimeoutNeverWaitsAndTimesOutWhenNotDone() {
        val timing = ScriptedTiming()
        val worker = PackWorker(packId, policy, timing)
        val park = CountDownLatch(1)
        try {
            val handle = blockedJob(worker, park)
            awaitStarted(handle)
            val before = timing.now

            val budgets = listOf(
                0L to TimeUnit.NANOSECONDS,
                0L to TimeUnit.MILLISECONDS,
                0L to TimeUnit.DAYS,
                -1L to TimeUnit.NANOSECONDS,
                -1L to TimeUnit.MILLISECONDS,
                -1L to TimeUnit.DAYS,
                Long.MIN_VALUE to TimeUnit.DAYS,
            )
            for ((timeout, unit) in budgets) {
                assertThrows(
                    "a budget of $timeout ${unit.name} must time out when the job is not done",
                    TimeoutException::class.java,
                ) {
                    handle.get(timeout, unit)
                }
            }

            assertTrue("no wait may be requested for a non-positive budget", timing.waits.isEmpty())
            assertEquals("the clock must not move for a non-positive budget", before, timing.now)
        } finally {
            park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun zeroOrNegativeTimeoutReturnsAnAlreadyCompletedResultWithoutWaiting() {
        val timing = ScriptedTiming(realClock = true)
        val worker = PackWorker(packId, policy, timing)
        try {
            val handle = worker.submit { "done" }
            assertEquals("done", handle.get(10, TimeUnit.SECONDS))
            val waitsSoFar = timing.waits.size

            assertEquals("done", handle.get(0, TimeUnit.NANOSECONDS))
            assertEquals("done", handle.get(0, TimeUnit.MILLISECONDS))
            assertEquals("done", handle.get(-1, TimeUnit.SECONDS))
            assertEquals("done", handle.get(Long.MIN_VALUE, TimeUnit.DAYS))

            // Only waits requested by callers count: the worker's own idle keep-alive
            // wait (recorded separately by the seam) is not part of `get`.
            assertEquals(
                "a finished job must be returned without any wait",
                waitsSoFar,
                timing.waits.size,
            )
        } finally {
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun overflowingTimeoutSaturatesInsteadOfTimingOutImmediately() {
        // Both signs of the clock origin are covered: System.nanoTime() may be negative.
        for (origin in listOf(1_000_000_000_000L, -5_000_000_000_000L)) {
            val timing = ScriptedTiming(now = origin, realWaits = false)
            // The saturated wait "elapses" up to the end of the clock range.
            timing.advanceOverride = { Long.MAX_VALUE - timing.now }
            val worker = PackWorker(packId, policy, timing)
            val park = CountDownLatch(1)
            try {
                val handle = blockedJob(worker, park)
                awaitStarted(handle)

                assertThrows(TimeoutException::class.java) {
                    handle.get(Long.MAX_VALUE, TimeUnit.DAYS)
                }

                // The overflowing budget saturates instead of wrapping into a negative
                // "already expired" deadline: the whole range that is still ahead of the
                // clock is requested as one wait. With a positive origin the deadline is
                // pinned at Long.MAX_VALUE, with a negative origin the addition is exact.
                val expectedRemaining = if (origin > 0L) Long.MAX_VALUE - origin else Long.MAX_VALUE
                val only = timing.waits.single()
                assertEquals(expectedRemaining / 1_000_000L, only.first)
                assertEquals((expectedRemaining % 1_000_000L).toInt(), only.second)
                assertEquals(
                    "no nanosecond of the saturated budget is lost",
                    expectedRemaining,
                    only.first * 1_000_000L + only.second,
                )

                // The job is still parked here. Put the scripted clock back before the
                // job is released, so the worker's own idle wait can move the clock
                // past the keep-alive and the worker thread exits instead of spinning.
                timing.advanceOverride = null
                timing.now = origin
            } finally {
                park.countDown()
                worker.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun completedFailedAndCancelledJobsKeepFutureSemantics() {
        val timing = ScriptedTiming(realClock = true)
        val worker = PackWorker(packId, policy, timing)
        val park = CountDownLatch(1)
        try {
            assertEquals("value", worker.submit { "value" }.get(10, TimeUnit.SECONDS))

            val failed = worker.submit<String> { throw IllegalStateException("boom") }
            val wrapped = assertThrows(ExecutionException::class.java) {
                failed.get(10, TimeUnit.SECONDS)
            }
            assertTrue("the task failure must be wrapped as the cause", wrapped.cause is IllegalStateException)
            assertTrue(failed.isDone)
            assertFalse(failed.isCancelled)

            val running = blockedJob(worker, park)
            awaitStarted(running)
            assertFalse("a running job cannot be cancelled", running.cancel(false))

            val queued = worker.submit<String> { "queued" }
            assertTrue("a queued job is removed by cancel", queued.cancel(false))
            assertTrue(queued.isCancelled)
            assertTrue(queued.isDone)
            assertThrows(CancellationException::class.java) {
                queued.get(1, TimeUnit.MILLISECONDS)
            }

            park.countDown()
            assertEquals("late", running.get(10, TimeUnit.SECONDS))
        } finally {
            park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun interruptedCallerGetsInterruptedExceptionAndClearedFlag() {
        val timing = ScriptedTiming(realClock = true)
        val worker = PackWorker(packId, policy, timing)
        val park = CountDownLatch(1)
        try {
            val handle = blockedJob(worker, park)
            awaitStarted(handle)

            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) {
                handle.get(1, TimeUnit.SECONDS)
            }
            assertFalse(
                "the exception consumes the interrupt status (Future contract)",
                Thread.currentThread().isInterrupted,
            )
        } finally {
            Thread.interrupted()
            park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun realTimingWaitsTheRequestedSubMillisecondBudget() {
        val worker = PackWorker(packId, policy)
        val park = CountDownLatch(1)
        try {
            val handle = blockedJob(worker, park)
            awaitStarted(handle)

            val started = System.nanoTime()
            assertThrows(TimeoutException::class.java) {
                handle.get(400, TimeUnit.MICROSECONDS)
            }
            val waited = System.nanoTime() - started

            // Lower bound only: Object.wait may overshoot the request but the deadline
            // loop never returns before the budget has fully elapsed on the clock.
            assertTrue("a 400 µs budget must really be waited, waited $waited ns", waited >= 400_000L)
        } finally {
            park.countDown()
            worker.close()
        }
    }
}
