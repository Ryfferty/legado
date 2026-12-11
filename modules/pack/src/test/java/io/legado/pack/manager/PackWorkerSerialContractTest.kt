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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Locks the single-worker serial-execution contract of [PackWorker]:
 * deterministic FIFO order, maximum parallelism of one, one live worker thread
 * object per pack (daemon, named `pack-worker-<id>`), and the bounded queue /
 * closed-worker rejection messages.
 *
 * Ordering is proven with latches/barriers only: while the worker is blocked
 * inside a job body it cannot pick up queued work, so "job N has not started"
 * is a deterministic fact, not a timing guess. The test never sleeps to win a
 * race and always releases/breaks its barriers and closes the worker in
 * `finally` so no thread is left behind for later suites.
 */
class PackWorkerSerialContractTest {

    @Test(timeout = 30_000)
    fun jobsRunSeriallyInFifoOrderOnOneDaemonWorkerThread() {
        val packId = PackId.require("serial-pack")
        val worker = PackWorker(packId, PackExecutionPolicy(queueCapacity = 4, closeTimeoutMs = 2_000))
        val firstEntered = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val barrier = CyclicBarrier(2)
        val completionOrder = CopyOnWriteArrayList<String>()
        val jobThreads = CopyOnWriteArrayList<Thread>()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()

        fun enterJob() {
            jobThreads += Thread.currentThread()
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { left, right -> maxOf(left, right) }
        }

        fun leaveJob() {
            active.decrementAndGet()
        }

        try {
            val first = worker.submit {
                enterJob()
                try {
                    firstEntered.countDown()
                    barrier.await(10, TimeUnit.SECONDS)
                    completionOrder += "first"
                } finally {
                    leaveJob()
                }
            }
            assertTrue("job one must start on the worker", firstEntered.await(5, TimeUnit.SECONDS))
            assertTrue("the running job must be marked started", first.job.isStarted())

            val second = worker.submit {
                enterJob()
                try {
                    secondEntered.countDown()
                    releaseSecond.await(10, TimeUnit.SECONDS)
                    completionOrder += "second"
                } finally {
                    leaveJob()
                }
            }
            val third = worker.submit {
                enterJob()
                try {
                    completionOrder += "third"
                } finally {
                    leaveJob()
                }
            }

            // The only worker is blocked inside job one; queued jobs cannot start.
            assertFalse("job two must stay queued while the only worker is blocked", second.job.isStarted())
            assertFalse("job three must stay queued while the only worker is blocked", third.job.isStarted())

            barrier.await(10, TimeUnit.SECONDS) // let job one finish
            assertTrue("job two must run after job one", secondEntered.await(5, TimeUnit.SECONDS))
            assertFalse("job three must not start before job two completes", third.job.isStarted())

            releaseSecond.countDown()
            third.get(10, TimeUnit.SECONDS)
            second.get(10, TimeUnit.SECONDS)
            first.get(10, TimeUnit.SECONDS)

            assertEquals("jobs must complete in FIFO submission order", listOf("first", "second", "third"), completionOrder.toList())
            assertEquals("no more than one job may be active at a time", 1, maxActive.get())

            assertEquals(3, jobThreads.size)
            val workerThread = jobThreads[0]
            assertNotSame("jobs must not run on the submitting test thread", Thread.currentThread(), workerThread)
            assertSame("every job must run on the same live worker thread object", workerThread, jobThreads[1])
            assertSame("every job must run on the same live worker thread object", workerThread, jobThreads[2])
            assertEquals("pack-worker-${packId.value}", workerThread.name)
            assertTrue("the pack worker thread must be a daemon", workerThread.isDaemon)
        } finally {
            barrier.reset()
            releaseSecond.countDown()
            worker.close()
        }
    }

    @Test(timeout = 30_000)
    fun boundedQueueRejectsOverflowAndAClosedWorkerRejectsNewJobs() {
        val worker = PackWorker(
            PackId.require("queue-pack"),
            PackExecutionPolicy(queueCapacity = 1, closeTimeoutMs = 2_000),
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val running = worker.submit<Unit> {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val queued = worker.submit { }
            val overflow = assertThrows(RejectedExecutionException::class.java) {
                worker.submit { }
                Unit
            }
            assertEquals("pack worker queue is full", overflow.message)

            release.countDown()
            queued.get(10, TimeUnit.SECONDS)
            running.get(10, TimeUnit.SECONDS)

            worker.close()
            val closed = assertThrows(RejectedExecutionException::class.java) {
                worker.submit { }
                Unit
            }
            assertEquals("pack worker is closed", closed.message)
        } finally {
            release.countDown()
            worker.close()
        }
    }
}