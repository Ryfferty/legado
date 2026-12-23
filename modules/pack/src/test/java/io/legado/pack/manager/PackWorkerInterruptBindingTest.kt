package io.legado.pack.manager

import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Batch 9, W3-T T4: interrupts are bound to the job they are aimed at.
 *
 * Before the fix `interruptWorker` checked "started and not done" on the job
 * monitor and then interrupted `threadRef` outside any ordering with the worker:
 * when the job completed in between, the interrupt landed on the next job or on a
 * replacement thread.
 *
 * Now the running job and its thread are bound inside the worker lock: the binding
 * is established when the job is taken off the queue and released before its
 * completion is recorded, and every interrupt consults it under that same lock.
 *
 * Each interleaving is fixed by latches and by observing thread states, never by
 * sleeping against the clock.
 */
class PackWorkerInterruptBindingTest {

    private val policy = PackExecutionPolicy(queueCapacity = 4, closeTimeoutMs = 2_000)

    /** A job that records its thread, blocks on [park] and reports whether it was interrupted. */
    private class ParkedJob {
        val thread = AtomicReference<Thread>()
        val entered = CountDownLatch(1)
        val park = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)

        /** Counted down once the job body has observed (and swallowed) a thread interrupt. */
        val interruptedNow = CountDownLatch(1)

        fun body(value: String): String {
            thread.set(Thread.currentThread())
            entered.countDown()
            try {
                park.await(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.set(true)
                interruptedNow.countDown()
            }
            return value
        }
    }

    private fun worker(name: String, timing: PackWorkerTiming = PackWorkerTiming.REAL): PackWorker =
        PackWorker(PackId.require(name), policy, timing)

    @Test(timeout = 30_000)
    fun interruptReachesTheBoundJobAndIsClearedBeforeTheNextJobStarts() {
        val worker = worker("t4-bound")
        val first = ParkedJob()
        val second = ParkedJob()
        val secondFlagAtStart = AtomicBoolean(true)
        try {
            val firstHandle = worker.submit { first.body("first") }
            assertTrue("the first job must be running", first.entered.await(5, TimeUnit.SECONDS))

            // The only worker is blocked inside the first job, so the second job is
            // deterministically still queued when the interrupt is issued.
            val secondHandle = worker.submit {
                secondFlagAtStart.set(Thread.currentThread().isInterrupted)
                second.body("second")
            }
            assertFalse(secondHandle.job.isStarted())

            firstHandle.interruptWorker()

            assertTrue("the bound job must receive the interrupt", first.interruptedNow.await(5, TimeUnit.SECONDS))
            assertEquals("first", firstHandle.get(5, TimeUnit.SECONDS))
            assertTrue("the next job must start after the bound job finished", second.entered.await(5, TimeUnit.SECONDS))
            assertFalse("the next job must not inherit the interrupt status", secondFlagAtStart.get())
            assertFalse("the worker thread must be clear while the next job runs", second.thread.get().isInterrupted)

            second.park.countDown()
            assertEquals("second", secondHandle.get(5, TimeUnit.SECONDS))
            assertFalse("the next job's blocking wait must not throw", second.interrupted.get())
            assertSame(
                "both jobs ran on the worker thread that received the interrupt",
                first.thread.get(),
                second.thread.get(),
            )

            // Future.cancel(true) goes through the same binding: it never cancels a
            // running job (it returns false) and interrupts exactly the bound thread.
            val third = ParkedJob()
            val fourthFlagAtStart = AtomicBoolean(true)
            val thirdHandle = worker.submit { third.body("third") }
            assertTrue(third.entered.await(5, TimeUnit.SECONDS))
            val fourthHandle = worker.submit { fourthFlagAtStart.set(Thread.currentThread().isInterrupted); "fourth" }
            assertFalse("cancel(true) cannot cancel a running job", thirdHandle.cancel(true))
            assertTrue("cancel(true) must interrupt the bound job", third.interruptedNow.await(5, TimeUnit.SECONDS))
            assertEquals("third", thirdHandle.get(5, TimeUnit.SECONDS))
            assertEquals("fourth", fourthHandle.get(5, TimeUnit.SECONDS))
            assertFalse("the job after the cancelled one must start clean", fourthFlagAtStart.get())
        } finally {
            first.park.countDown()
            second.park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun interruptAfterCompletionOrOnAQueuedJobIsNoOpForTheRunningJob() {
        val worker = worker("t4-noop")
        val running = ParkedJob()
        val queued = ParkedJob()
        val queuedFlagAtStart = AtomicBoolean(true)
        try {
            val completed = worker.submit<String> { "completed" }
            assertEquals("completed", completed.get(5, TimeUnit.SECONDS))

            val runningHandle = worker.submit { running.body("running") }
            assertTrue(running.entered.await(5, TimeUnit.SECONDS))
            val queuedHandle = worker.submit {
                queuedFlagAtStart.set(Thread.currentThread().isInterrupted)
                queued.body("queued")
            }

            // One interrupt aimed at a job that already completed and one aimed at a
            // queued job, while another job is the one actually bound to the thread.
            completed.interruptWorker()
            queuedHandle.interruptWorker()
            assertFalse("an interrupt for another job must not reach the running job's thread", running.thread.get().isInterrupted)

            running.park.countDown()
            assertEquals("the running job must finish without an interrupt", "running", runningHandle.get(5, TimeUnit.SECONDS))
            assertFalse(running.interrupted.get())
            assertTrue(queued.entered.await(5, TimeUnit.SECONDS))
            assertFalse("the queued job must start without an interrupt when its turn comes", queuedFlagAtStart.get())
            queued.park.countDown()
            assertEquals("queued", queuedHandle.get(5, TimeUnit.SECONDS))
            assertFalse(queued.interrupted.get())
        } finally {
            running.park.countDown()
            queued.park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun completionAndInterruptAreLinearizedUnderTheWorkerLock() {
        val timing = ScriptedTiming(realClock = true)
        val worker = worker("t4-linear", timing)
        val first = ParkedJob()
        val secondFlagAtStart = AtomicBoolean(true)
        val interruptTargets = CopyOnWriteArrayList<Thread>()
        var blockedObserved = false
        timing.onInterrupt = { target ->
            interruptTargets += target
            // This hook runs with the worker lock held. Let the first job's body return
            // now: its completion has to be recorded under the same lock, so the worker
            // thread must block on the lock until this interrupt point is left.
            first.park.countDown()
            blockedObserved = awaitThreadState(first.thread.get(), Thread.State.BLOCKED)
            target.interrupt()
            true
        }
        try {
            val firstHandle = worker.submit { first.body("first") }
            assertTrue(first.entered.await(5, TimeUnit.SECONDS))
            val secondHandle = worker.submit {
                secondFlagAtStart.set(Thread.currentThread().isInterrupted)
                "second"
            }

            firstHandle.interruptWorker()

            assertTrue(
                "completion of the target job must wait for the interrupt point to release the worker lock",
                blockedObserved,
            )
            assertEquals("first", firstHandle.get(5, TimeUnit.SECONDS))
            assertEquals("second", secondHandle.get(5, TimeUnit.SECONDS))
            assertFalse("the job after the interrupted one must start without an interrupt status", secondFlagAtStart.get())
            assertEquals("exactly one interrupt must be issued", 1, interruptTargets.size)
            assertSame("the interrupt must target the thread that ran the job", first.thread.get(), interruptTargets.single())
        } finally {
            first.park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun interruptWorkerNeverAcquiresTheJobMonitor() {
        val worker = worker("t4-monitor")
        val parked = ParkedJob()
        try {
            val handle = worker.submit { parked.body("parked") }
            assertTrue(parked.entered.await(5, TimeUnit.SECONDS))

            // The job monitor is the lock completion takes under the worker lock. An
            // interrupt that took the job monitor first would reverse the lock order
            // (worker lock -> job monitor) and could deadlock against the completion.
            val monitor = PackWorker.Job::class.java.getDeclaredField("monitor")
                .also { it.isAccessible = true }
                .get(handle.job) as Any
            val returned = CountDownLatch(1)
            val interrupter = Thread({
                handle.interruptWorker()
                returned.countDown()
            }, "t4-interrupter")
            synchronized(monitor) {
                interrupter.start()
                assertTrue(
                    "interruptWorker must complete while the job monitor is held by another thread",
                    returned.await(5, TimeUnit.SECONDS),
                )
                assertTrue(
                    "the parked job must receive the interrupt without the interrupt needing the job monitor",
                    parked.interruptedNow.await(5, TimeUnit.SECONDS),
                )
                // Recording the completion does need the job monitor, under the worker lock:
                // the worker thread is blocked on it until this synchronized block ends.
                assertTrue(
                    "completion must wait for the job monitor",
                    awaitThreadState(parked.thread.get(), Thread.State.BLOCKED),
                )
            }
            interrupter.join(5_000)
            assertEquals("parked", handle.get(5, TimeUnit.SECONDS))
            assertTrue(parked.interrupted.get())
        } finally {
            parked.park.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun idleThreadReplacementAndCloseNeverRetargetAnInterrupt() {
        val timing = ScriptedTiming()
        val worker = worker("t4-replace", timing)
        // Only the worker's own idle wait is scripted: the fake clock jumps past the
        // keep-alive so the worker thread exits; callers still wait for real on jobs.
        val workerLock = PackWorker::class.java.getDeclaredField("lock")
            .also { it.isAccessible = true }
            .get(worker) as Any
        timing.scriptedMonitorsOnly = setOf(workerLock)

        val first = ParkedJob()
        val second = ParkedJob()
        val third = ParkedJob()
        val fourthFlagAtStart = AtomicBoolean(true)
        try {
            val firstHandle = worker.submit { first.body("first") }
            assertEquals("first", firstHandle.get(5, TimeUnit.SECONDS))
            assertTrue(
                "the first worker thread must exit once the scripted clock passes the idle keep-alive",
                awaitCondition { !first.thread.get().isAlive },
            )

            val secondHandle = worker.submit { second.body("second") }
            assertTrue(second.entered.await(5, TimeUnit.SECONDS))
            val replacementThread = second.thread.get()
            assertNotSame("a replacement worker thread runs the next job", first.thread.get(), replacementThread)
            // Queued while the replacement thread is bound to the second job, so they
            // run on that same thread in order.
            val thirdHandle = worker.submit { third.body("third") }
            val fourthHandle = worker.submit {
                fourthFlagAtStart.set(Thread.currentThread().isInterrupted)
                "fourth"
            }

            // (1) An interrupt for the job of the retired thread is a no-op: it neither
            // touches the replacement thread nor leaks into the jobs it is about to run.
            firstHandle.interruptWorker()
            assertFalse(
                "an interrupt for a retired job must not reach the replacement thread",
                replacementThread.isInterrupted,
            )
            second.park.countDown()
            assertEquals("second", secondHandle.get(5, TimeUnit.SECONDS))
            assertFalse("the untargeted job must finish without an interrupt", second.interrupted.get())
            assertTrue(third.entered.await(5, TimeUnit.SECONDS))
            assertSame("queued jobs continue on the replacement thread", replacementThread, third.thread.get())
            assertFalse(third.thread.get().isInterrupted)

            // (2) An interrupt for the job bound to the replacement thread reaches it,
            // and the job queued behind it still starts clean.
            thirdHandle.interruptWorker()
            assertTrue("the bound job must receive the interrupt", third.interruptedNow.await(5, TimeUnit.SECONDS))
            assertEquals("third", thirdHandle.get(5, TimeUnit.SECONDS))
            assertEquals("fourth", fourthHandle.get(5, TimeUnit.SECONDS))
            assertFalse("the next job must not inherit the interrupt status", fourthFlagAtStart.get())

            // (3) close() stops the current worker thread; afterwards interrupts are
            // harmless and new jobs are rejected instead of starting another thread.
            assertTrue("close must stop the current worker thread", worker.shutdownBounded(5_000))
            assertTrue(awaitCondition { !replacementThread.isAlive })
            secondHandle.interruptWorker()
            thirdHandle.interruptWorker()
            assertThrows(RejectedExecutionException::class.java) {
                worker.submit<String> { "after-close" }
            }
        } finally {
            first.park.countDown()
            second.park.countDown()
            third.park.countDown()
            worker.close()
        }
    }
}
