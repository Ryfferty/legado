package io.legado.pack.manager

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackState
import io.legado.pack.api.PackWorkerCpuClock
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Batch 9, W3-T T5: a caller thread that is interrupted while waiting for a pack call.
 *
 * Before the fix the manager cancelled the signal and returned CANCELLED at once:
 * a still-queued job executed later anyway, and a non-cooperative job kept the
 * only worker thread of the pack without any isolation.
 *
 * Now the interrupt goes through the same bounded stop mechanism as a timeout
 * (cancel signal -> remove from queue -> interrupt the bound worker thread ->
 * wait at most closeTimeoutMs for the job to really finish). The three branches
 * are covered for the blocking entry `invokeRuntimeBlocking`, for the suspend
 * entry `invokeRuntime` and for the legacy blocking entry `invokeBlocking`:
 *
 * * still queued: the job is removed and never executes -> CANCELLED;
 * * running and cooperative: the job stops within the bound -> CANCELLED;
 * * running and non-cooperative: after the bounded wait -> NEEDS_RESTART, later
 *   calls are rejected, and the late result never reaches a new epoch.
 *
 * The caller's interrupt status is restored, a cancellation never counts as a
 * timeout, never marks the pack broken and worker CPU is credited exactly once.
 * Interleavings are fixed with latches and thread states; no sleep is used to
 * guess timing.
 */
class DefaultPackManagerCallerInterruptTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private lateinit var provider: FakeRuntimeProvider
    private var manager: DefaultPackManager? = null

    /** What the fake package code observed. */
    private class Probe {
        /** The `argJson` of every call that actually executed. */
        val executed = CopyOnWriteArrayList<String>()
        val blockEntered = CountDownLatch(1)
        val blockRelease = CountDownLatch(1)
        val runningEntered = CountDownLatch(1)
        val cancelReason = AtomicReference<String>()
        val workerInterrupts = AtomicInteger()
    }

    private val probe = Probe()

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
    }

    @After
    fun tearDown() {
        probe.blockRelease.countDown()
        runCatching { manager?.close() }
        runCatching { registry.close() }
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    /** Occupies the worker until [Probe.blockRelease]; `argJson` containing "block" parks the call. */
    private fun blockingInvoker(): (String, String, PackCallContext) -> String = { _, arg, _ ->
        probe.executed += arg
        if (arg.contains("block")) {
            probe.blockEntered.countDown()
            probe.blockRelease.await(10, TimeUnit.SECONDS)
        }
        "{\"echo\":$arg}"
    }

    /**
     * Cooperative: polls the cancellation signal and sleeps interruptibly; records the
     * reason it observed. Only calls whose `argJson` contains "coop" park this way,
     * every other call returns at once.
     */
    private fun cooperativeInvoker(): (String, String, PackCallContext) -> String = { _, arg, call ->
        probe.executed += arg
        if (arg.contains("coop")) {
            probe.runningEntered.countDown()
            while (true) {
                try {
                    call.checkActive()
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    probe.workerInterrupts.incrementAndGet()
                } catch (e: PackCancelledException) {
                    probe.cancelReason.set(e.reason)
                    throw e
                }
            }
            @Suppress("UNREACHABLE_CODE")
            "{}"
        } else {
            "{\"echo\":$arg}"
        }
    }

    /**
     * Non-cooperative: swallows thread interrupts and runs until [Probe.blockRelease].
     * Only calls whose `argJson` contains "noncoop" park this way; their late value is
     * the marker `{"late":true}`.
     */
    private fun nonCooperativeInvoker(): (String, String, PackCallContext) -> String = { _, arg, _ ->
        probe.executed += arg
        if (arg.contains("noncoop")) {
            probe.runningEntered.countDown()
            while (probe.blockRelease.count > 0L) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    // Deliberately non-cooperative: only the manager's bounded isolation can handle it.
                    probe.workerInterrupts.incrementAndGet()
                }
            }
            "{\"late\":true}"
        } else {
            "{\"echo\":$arg}"
        }
    }

    private fun newManager(
        invoker: (String, String, PackCallContext) -> String,
        clock: PackWorkerCpuClock? = null,
        closeTimeoutMs: Long = 300L,
    ): DefaultPackManager {
        provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ -> FakeInstance(ref, component.id, invoker = invoker) },
        )
        val created = DefaultPackManager(
            FakeEnvironment(root, mapOf(ComponentKind.JS to provider), workerCpuClock = clock),
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 5_000,
                hardTimeoutMs = 5_000,
                queueCapacity = 2,
                closeTimeoutMs = closeTimeoutMs,
            ),
        )
        manager = created
        return created
    }

    private fun install(manager: DefaultPackManager, id: PackId) = runBlocking<Unit> {
        PackFixtures.install(manager, PackFixtures.userscript(id = id.value))
    }

    private fun arg(tag: String): String = "{\"tag\":\"$tag\"}"

    private fun runtimeCall(ref: PackRef, tag: String, timeoutMs: Long = 5_000L): PackRuntimeInvocation =
        PackRuntimeInvocation(
            PackInvocation(
                expectedRef = ref,
                entry = io.legado.pack.api.PackEntryPoint.DirectCommand("hello"),
                argJson = arg(tag),
                caller = PackCaller.Host,
                timeoutMs = timeoutMs,
            ),
            PackRuntimeNetwork.Direct,
        )

    private fun counters(manager: DefaultPackManager, id: PackId) =
        manager.readMetrics(id) ?: error("missing metrics snapshot for ${id.value}")

    private fun recordOf(manager: DefaultPackManager, id: PackId): PackRecord {
        val field = DefaultPackManager::class.java.getDeclaredField("records")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val records = field.get(manager) as LinkedHashMap<PackId, PackRecord>
        return records[id] ?: error("no record for ${id.value}")
    }

    /** A plain caller thread running one blocking manager call on its own thread. */
    private class CallerThread(
        name: String,
        private val probeLiveFlag: Boolean = false,
        private val call: () -> PackResult,
    ) : Thread(name) {
        @Volatile
        var result: PackResult? = null

        @Volatile
        var thrown: Throwable? = null

        @Volatile
        var interruptFlagAfter = false

        /** True when an interruptible block right after the call threw because of the restored status. */
        @Volatile
        var blockingAfterCallThrew = false

        override fun run() {
            try {
                result = call()
            } catch (t: Throwable) {
                thrown = t
            } finally {
                interruptFlagAfter = Thread.currentThread().isInterrupted
                if (probeLiveFlag) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        blockingAfterCallThrew = true
                    }
                }
                Thread.interrupted()
            }
        }
    }

    private fun awaitResult(thread: CallerThread): PackResult {
        thread.join(15_000)
        assertFalse("caller ${thread.name} must return", thread.isAlive)
        assertNull("caller ${thread.name} must not throw: ${thread.thrown}", thread.thrown)
        return thread.result ?: error("caller ${thread.name} returned no result")
    }

    /**
     * A coroutine on [Dispatchers.IO] running one suspend manager call. The manager's
     * `withContext(Dispatchers.IO)` stays on the dispatcher's own worker, so the thread
     * that waits inside the call is the thread recorded here, and the interrupt status
     * restored by the manager is observed right after the call on that same thread.
     */
    private class SuspendCaller(private val call: suspend () -> PackResult) {
        val result = AtomicReference<PackResult>()
        val thrown = AtomicReference<Throwable>()
        val thread = AtomicReference<Thread>()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val interruptFlagAfter = AtomicBoolean()

        suspend fun run() {
            thread.set(Thread.currentThread())
            started.countDown()
            try {
                result.set(call())
            } catch (t: Throwable) {
                thrown.set(t)
            }
            interruptFlagAfter.set(Thread.currentThread().isInterrupted)
            // Do not leak the restored status into the shared dispatcher pool.
            Thread.interrupted()
            finished.countDown()
        }
    }

    private fun CoroutineScope.launchSuspendCaller(caller: SuspendCaller): Job =
        launch(Dispatchers.IO) { caller.run() }

    private fun awaitResult(caller: SuspendCaller): PackResult {
        assertTrue("the suspend caller must finish", caller.finished.await(15, TimeUnit.SECONDS))
        assertNull("the suspend entry must not throw: ${caller.thrown.get()}", caller.thrown.get())
        return caller.result.get() ?: error("the suspend entry returned no result")
    }

    // ------------------------------------------------------------------
    // blocking entry: invokeRuntimeBlocking
    // ------------------------------------------------------------------

    @Test(timeout = 60_000)
    fun queuedCallInterruptedBeforeStartIsRemovedAndNeverExecutes() {
        val manager = newManager(blockingInvoker())
        val id = PackId.require("t5-queued")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val running = CallerThread("t5-running") { manager.invokeRuntimeBlocking(runtimeCall(ref, "block")) }
        running.start()
        assertTrue("the running call must occupy the only worker", probe.blockEntered.await(5, TimeUnit.SECONDS))

        val queued = CallerThread("t5-queued") { manager.invokeRuntimeBlocking(runtimeCall(ref, "queued")) }
        queued.start()
        assertTrue(
            "the queued caller must be blocked waiting for its job",
            awaitThreadState(queued, *WAITING_ON_JOB),
        )
        assertEquals("one call is queued behind the running one", 1, counters(manager, id).worker.queueDepth)

        queued.interrupt()
        val cancelled = awaitResult(queued)

        assertEquals(PackCallStatus.CANCELLED, cancelled.status)
        assertEquals(PackErrorCode.CANCELLED.wire, cancelled.code)
        assertEquals("pack call was interrupted", cancelled.message)
        assertTrue("the caller's interrupt status must be restored", queued.interruptFlagAfter)
        assertEquals("the queued job must be removed from the queue", 0, counters(manager, id).worker.queueDepth)

        probe.blockRelease.countDown()
        assertEquals(PackCallStatus.OK, awaitResult(running).status)

        // FIFO: a call submitted now would have run after the queued one had it stayed
        // queued, so the executed list proves the queued call never executed.
        val after = manager.invokeRuntimeBlocking(runtimeCall(ref, "after"))
        assertEquals(PackCallStatus.OK, after.status)
        assertEquals(listOf(arg("block"), arg("after")), probe.executed.toList())

        assertEquals(PackState.ENABLED, manager.info(id)!!.state)
        assertEquals("a cancellation must not count as a timeout", 0L, counters(manager, id).counters.timeoutCount)
        assertEquals(0L, counters(manager, id).counters.queueRejectedCount)
    }

    @Test(timeout = 60_000)
    fun runningCooperativeCallStopsWithinTheBoundAndReturnsCancelled() {
        val clock = FakeWorkerCpuClock(
            ConcurrentLinkedQueue(listOf(1_000_000L, 3_000_000L, 10_000_000L, 12_000_000L)),
        )
        val manager = newManager(cooperativeInvoker(), clock)
        val id = PackId.require("t5-coop")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = CallerThread("t5-coop") { manager.invokeRuntimeBlocking(runtimeCall(ref, "coop")) }
        caller.start()
        assertTrue("the call must be running on the worker", probe.runningEntered.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(caller, *WAITING_ON_JOB))

        caller.interrupt()
        val cancelled = awaitResult(caller)

        assertEquals(PackCallStatus.CANCELLED, cancelled.status)
        assertEquals(PackErrorCode.CANCELLED.wire, cancelled.code)
        assertEquals("pack call was interrupted", cancelled.message)
        assertTrue("the caller's interrupt status must be restored", caller.interruptFlagAfter)
        assertEquals(
            "the cooperative job must observe the cancellation signal",
            "caller interrupted",
            probe.cancelReason.get(),
        )
        assertEquals(1, probe.executed.size)

        // The pack stays usable.
        val next = manager.invokeRuntimeBlocking(runtimeCall(ref, "next"))
        assertEquals(PackCallStatus.OK, next.status)
        assertEquals("""{"echo":{"tag":"next"}}""", next.dataJson)
        assertEquals(PackState.ENABLED, manager.info(id)!!.state)

        val snapshot = counters(manager, id)
        assertEquals("a cancellation must not count as a timeout", 0L, snapshot.counters.timeoutCount)
        assertEquals(0L, snapshot.counters.queueRejectedCount)
        assertFalse("a stopped job leaves no open CPU observation", snapshot.notes.contains("cpuIncomplete"))
        assertEquals(
            "worker CPU is credited exactly once for the cancelled call (2 ms) plus the next call (2 ms)",
            4_000_000L,
            recordOf(manager, id).metrics.workerCpuNanosForTest(),
        )
        assertEquals(4, clock.readCount.get())
    }

    @Test(timeout = 90_000)
    fun runningNonCooperativeCallIsQuarantinedAfterBoundedWaitAndLateResultIsNotDelivered() {
        // Read order: stuck job start, new-epoch call start, new-epoch call end, stuck job end.
        val clock = FakeWorkerCpuClock(
            ConcurrentLinkedQueue(listOf(5_000_000L, 10_000_000L, 13_000_000L, 95_000_000L)),
        )
        val closeTimeoutMs = 300L
        val manager = newManager(nonCooperativeInvoker(), clock, closeTimeoutMs = closeTimeoutMs)
        val id = PackId.require("t5-noncoop")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = CallerThread("t5-noncoop") { manager.invokeRuntimeBlocking(runtimeCall(ref, "noncoop")) }
        caller.start()
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(caller, *WAITING_ON_JOB))

        caller.interrupt()
        val result = awaitResult(caller)

        assertEquals(PackCallStatus.NEEDS_RESTART, result.status)
        assertEquals(PackErrorCode.NEEDS_RESTART.wire, result.code)
        assertTrue(
            "unexpected message: ${result.message}",
            result.message!!.contains("interrupted and did not stop within $closeTimeoutMs ms"),
        )
        assertTrue(
            "the stop wait is bounded by the close budget, elapsed ${result.elapsedMs} ms",
            result.elapsedMs >= closeTimeoutMs - 1L,
        )
        assertTrue("the caller's interrupt status must be restored", caller.interruptFlagAfter)
        assertTrue(
            "the job that did not stop must have received the interrupt",
            probe.workerInterrupts.get() >= 1,
        )
        assertEquals(PackState.NEEDS_RESTART, manager.info(id)!!.state)

        // Later calls are rejected at admission: no package code, no extra instance.
        val rejected = manager.invokeRuntimeBlocking(runtimeCall(ref, "after-quarantine"))
        assertEquals(PackCallStatus.NEEDS_RESTART, rejected.status)
        assertEquals(1, probe.executed.size)
        assertEquals(1, provider.loadCount.get())

        // A cancellation is not a timeout; the CPU observation of the still-running job stays open.
        val during = counters(manager, id)
        assertEquals(0L, during.counters.timeoutCount)
        assertEquals(0L, during.counters.queueRejectedCount)
        assertTrue(during.worker.quarantined)
        assertNull(during.counters.workerCpuMs)
        assertTrue(during.notes.contains("cpuIncomplete"))

        // A new epoch is created while the old job is still running (uninstall reports the
        // resident code, the reinstall starts a fresh record and worker).
        val uninstall = runBlocking { manager.uninstall(id) }
        assertTrue(uninstall.loadedCodeStillResident)
        assertTrue(uninstall.needsRestart)
        install(manager, id)
        val freshRef = manager.info(id)!!.ref
        assertTrue(freshRef.epoch > ref.epoch)
        assertEquals(PackState.ENABLED, manager.info(id)!!.state)
        val fresh = manager.invokeRuntimeBlocking(runtimeCall(freshRef, "fresh-epoch"))
        assertEquals(PackCallStatus.OK, fresh.status)
        assertEquals("""{"echo":{"tag":"fresh-epoch"}}""", fresh.dataJson)

        // Now the late result of the interrupted call arrives. Nothing of it may reach the
        // new epoch: its state, its counters and its own call results stay untouched.
        probe.blockRelease.countDown()
        assertTrue("the late job must eventually sample its CPU end", awaitCondition { clock.readCount.get() >= 4 })
        assertEquals(PackState.ENABLED, manager.info(id)!!.state)
        val late = counters(manager, id)
        assertEquals(0L, late.counters.timeoutCount)
        assertEquals(
            "CPU of the late job belongs to the old epoch and must not be credited to the new record",
            3_000_000L,
            recordOf(manager, id).metrics.workerCpuNanosForTest(),
        )
        assertFalse(late.notes.contains("cpuIncomplete"))
        assertEquals(listOf(arg("noncoop"), arg("fresh-epoch")), probe.executed.toList())
        assertEquals("""{"echo":{"tag":"fresh-epoch"}}""", fresh.dataJson)
        assertEquals("the new epoch keeps serving calls", PackCallStatus.OK, manager.invokeRuntimeBlocking(runtimeCall(freshRef, "again")).status)
    }

    @Test(timeout = 60_000)
    fun callerThreadInterruptFlagIsRestoredAfterTheBoundedStop() {
        val manager = newManager(cooperativeInvoker())
        val id = PackId.require("t5-flag")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val running = CallerThread("t5-flag-running", probeLiveFlag = true) {
            manager.invokeRuntimeBlocking(runtimeCall(ref, "coop"))
        }
        running.start()
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))

        val queued = CallerThread("t5-flag-queued", probeLiveFlag = true) {
            manager.invokeRuntimeBlocking(runtimeCall(ref, "queued"))
        }
        queued.start()
        assertTrue(awaitThreadState(queued, *WAITING_ON_JOB))

        queued.interrupt()
        assertEquals("the removed queued call is cancelled", PackCallStatus.CANCELLED, awaitResult(queued).status)
        running.interrupt()
        assertEquals("the cooperative running call is cancelled", PackCallStatus.CANCELLED, awaitResult(running).status)

        for (caller in listOf(queued, running)) {
            assertTrue("${caller.name}: the interrupt status must be restored", caller.interruptFlagAfter)
            assertTrue(
                "${caller.name}: a blocking call right after the manager call must see the restored status",
                caller.blockingAfterCallThrew,
            )
        }
    }

    @Test(timeout = 60_000)
    fun interruptDuringTimeoutStopCheckStillQuarantinesAndRestoresFlag() {
        // The same bounded stop wait is used when a call timed out. An interrupt that
        // reaches the caller during that wait must not abandon the stop check either.
        val manager = newManager(nonCooperativeInvoker(), closeTimeoutMs = 2_000L)
        val id = PackId.require("t5-timeout")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = CallerThread("t5-timeout") {
            manager.invokeRuntimeBlocking(runtimeCall(ref, "noncoop", timeoutMs = 200L))
        }
        caller.start()
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))
        // The timeout's stop sequence interrupts the worker thread; from that moment the
        // caller is inside its bounded stop check (2 s here).
        assertTrue(
            "the timeout stop sequence must interrupt the worker",
            awaitCondition { probe.workerInterrupts.get() >= 1 },
        )

        caller.interrupt()
        val result = awaitResult(caller)

        assertEquals(PackCallStatus.NEEDS_RESTART, result.status)
        assertTrue(
            "the timed-out call must still be isolated: ${result.message}",
            result.message!!.contains("timed out and did not stop within 2000 ms"),
        )
        assertTrue("the interrupt that arrived during the stop check must be restored", caller.interruptFlagAfter)
        assertEquals("this call really timed out, so it counts as exactly one timeout", 1L, counters(manager, id).counters.timeoutCount)
        assertEquals(PackState.NEEDS_RESTART, manager.info(id)!!.state)
    }

    // ------------------------------------------------------------------
    // suspend entry: invokeRuntime
    // ------------------------------------------------------------------

    @Test(timeout = 60_000)
    fun suspendEntryQueuedInterruptRemovesTheQueuedCallWithoutExecuting() = runBlocking<Unit> {
        val manager = newManager(blockingInvoker())
        val id = PackId.require("t5-suspend-queued")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val running = CallerThread("t5-suspend-running") { manager.invokeRuntimeBlocking(runtimeCall(ref, "block")) }
        running.start()
        assertTrue(probe.blockEntered.await(5, TimeUnit.SECONDS))

        val queued = SuspendCaller { manager.invokeRuntime(runtimeCall(ref, "queued")) }
        val job = launchSuspendCaller(queued)
        assertTrue(queued.started.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(queued.thread.get(), *WAITING_ON_JOB))
        assertEquals(1, counters(manager, id).worker.queueDepth)

        queued.thread.get().interrupt()
        val cancelled = awaitResult(queued)
        job.join()

        assertEquals(PackCallStatus.CANCELLED, cancelled.status)
        assertEquals("pack call was interrupted", cancelled.message)
        assertTrue("the calling thread's interrupt status must be restored", queued.interruptFlagAfter.get())
        assertEquals(0, counters(manager, id).worker.queueDepth)

        probe.blockRelease.countDown()
        assertEquals(PackCallStatus.OK, awaitResult(running).status)
        assertEquals(PackCallStatus.OK, manager.invokeRuntimeBlocking(runtimeCall(ref, "after")).status)
        assertEquals(listOf(arg("block"), arg("after")), probe.executed.toList())
        assertEquals(0L, counters(manager, id).counters.timeoutCount)
    }

    @Test(timeout = 60_000)
    fun suspendEntryCooperativeInterruptReturnsCancelledAndKeepsThePackUsable() = runBlocking<Unit> {
        val manager = newManager(cooperativeInvoker())
        val id = PackId.require("t5-suspend-coop")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = SuspendCaller { manager.invokeRuntime(runtimeCall(ref, "coop")) }
        val job = launchSuspendCaller(caller)
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(caller.thread.get(), *WAITING_ON_JOB))

        caller.thread.get().interrupt()
        val cancelled = awaitResult(caller)
        job.join()

        assertEquals(PackCallStatus.CANCELLED, cancelled.status)
        assertEquals("pack call was interrupted", cancelled.message)
        assertTrue(caller.interruptFlagAfter.get())
        assertEquals("caller interrupted", probe.cancelReason.get())

        assertEquals(PackState.ENABLED, manager.info(id)!!.state)
        assertEquals(PackCallStatus.OK, manager.invokeRuntimeBlocking(runtimeCall(ref, "next")).status)
        assertEquals(0L, counters(manager, id).counters.timeoutCount)
    }

    @Test(timeout = 60_000)
    fun suspendEntryNonCooperativeInterruptQuarantinesAndLaterCallsAreRejected() = runBlocking<Unit> {
        val manager = newManager(nonCooperativeInvoker())
        val id = PackId.require("t5-suspend-noncoop")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = SuspendCaller { manager.invokeRuntime(runtimeCall(ref, "noncoop")) }
        val job = launchSuspendCaller(caller)
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(caller.thread.get(), *WAITING_ON_JOB))

        caller.thread.get().interrupt()
        val result = awaitResult(caller)
        job.join()

        assertEquals(PackCallStatus.NEEDS_RESTART, result.status)
        assertTrue(result.message!!.contains("interrupted and did not stop within 300 ms"))
        assertTrue(caller.interruptFlagAfter.get())
        assertEquals(PackState.NEEDS_RESTART, manager.info(id)!!.state)
        assertEquals(
            "later calls are rejected without executing package code",
            PackCallStatus.NEEDS_RESTART,
            manager.invokeRuntimeBlocking(runtimeCall(ref, "after-quarantine")).status,
        )
        assertEquals(1, probe.executed.size)
        assertEquals(0L, counters(manager, id).counters.timeoutCount)
    }

    // ------------------------------------------------------------------
    // legacy blocking entry: invokeBlocking(PackInvocation)
    // ------------------------------------------------------------------

    @Test(timeout = 60_000)
    fun legacyBlockingEntryInterruptUsesTheSameBoundedStop() {
        val manager = newManager(cooperativeInvoker())
        val id = PackId.require("t5-legacy")
        install(manager, id)
        val ref = manager.info(id)!!.ref

        val caller = CallerThread("t5-legacy") {
            manager.invokeBlocking(
                PackInvocation(
                    expectedRef = ref,
                    entry = io.legado.pack.api.PackEntryPoint.DirectCommand("hello"),
                    argJson = arg("legacy-coop"),
                    caller = PackCaller.Host,
                    timeoutMs = 5_000L,
                ),
            )
        }
        caller.start()
        assertTrue(probe.runningEntered.await(5, TimeUnit.SECONDS))
        assertTrue(awaitThreadState(caller, *WAITING_ON_JOB))

        caller.interrupt()
        val cancelled = awaitResult(caller)

        assertEquals(PackCallStatus.CANCELLED, cancelled.status)
        assertEquals("pack call was interrupted", cancelled.message)
        assertTrue(caller.interruptFlagAfter)
        assertEquals("caller interrupted", probe.cancelReason.get())
        assertEquals(PackState.ENABLED, manager.info(id)!!.state)
        assertEquals(PackCallStatus.OK, manager.invokeRuntimeBlocking(runtimeCall(ref, "next")).status)
        assertEquals(0L, counters(manager, id).counters.timeoutCount)
    }
}
