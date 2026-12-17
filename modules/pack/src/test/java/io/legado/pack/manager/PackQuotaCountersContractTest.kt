package io.legado.pack.manager

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackWorkerCpuClock
import io.legado.pack.diagnostics.PackMetricsTracker
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * X3 队列拒绝/超时/CPU 计数契约：
 * 队列满恰一次（关闭不计）、超时四源每 requestId 恰一次、CPU 确定性 clock
 * 累计/失败 null/嵌套不双算、record 换代生命周期与饱和溢出。
 */
class PackQuotaCountersContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private var manager: DefaultPackManager? = null

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
    }

    @After
    fun tearDown() {
        manager?.close()
        registry.close()
    }

    private fun newManager(
        provider: FakeRuntimeProvider,
        clock: PackWorkerCpuClock? = null,
        queueCapacity: Int = 2,
        defaultTimeoutMs: Long = 1_000,
        hardTimeoutMs: Long = 10_000,
        closeTimeoutMs: Long = 500,
    ): DefaultPackManager {
        val created = DefaultPackManager(
            FakeEnvironment(root, mapOf(ComponentKind.JS to provider), workerCpuClock = clock),
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = defaultTimeoutMs,
                hardTimeoutMs = hardTimeoutMs,
                queueCapacity = queueCapacity,
                closeTimeoutMs = closeTimeoutMs,
            ),
        )
        manager = created
        return created
    }

    private fun counters(manager: DefaultPackManager, id: PackId): PackMetricsSnapshot =
        manager.readMetrics(id) ?: error("missing metrics snapshot for ${id.value}")

    private fun recordOf(manager: DefaultPackManager, id: PackId): PackRecord {
        val field = DefaultPackManager::class.java.getDeclaredField("records")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val records = field.get(manager) as LinkedHashMap<PackId, PackRecord>
        return records[id] ?: error("no record for ${id.value}")
    }

    private fun blockedProvider(
        entered: CountDownLatch,
        release: CountDownLatch,
    ): FakeRuntimeProvider = FakeRuntimeProvider(
        loader = { ref, component, _, _ ->
            FakeInstance(
                ref = ref,
                componentId = component.id,
                invoker = { _, _, _ ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    "{}"
                },
            )
        },
    )

    @Test(timeout = 60_000)
    fun queueFullCountsExactlyOnceAndKeepsWireCode() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = newManager(blockedProvider(entered, release), queueCapacity = 1)
        val id = PackId.require("queue-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val first = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000)
        }
        Thread.sleep(150)
        val rejected = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000)

        assertEquals(PackCallStatus.ERROR, rejected.status)
        assertEquals("INVALID_REQUEST", rejected.code)
        assertTrue(rejected.message?.contains("queue") == true)
        val snapshot = counters(created, id)
        assertEquals(1L, snapshot.counters.queueRejectedCount)
        assertEquals(0L, snapshot.counters.timeoutCount)
        assertEquals(1, snapshot.worker.queueDepth)
        assertEquals(1, snapshot.worker.queueCapacity)
        assertTrue(snapshot.worker.running)

        release.countDown()
        first.await()
        second.await()
    }

    @Test(timeout = 60_000)
    fun closedWorkerRejectionIsNotCounted() = runBlocking<Unit> {
        val created = newManager(FakeRuntimeProvider(), queueCapacity = 1)
        val id = PackId.require("closed-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val warmUp = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000)
        assertEquals(PackCallStatus.OK, warmUp.status)

        val worker = recordOf(created, id).worker ?: error("worker must exist after a call")
        assertTrue(worker.shutdownBounded(200))
        val rejected = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000)

        assertEquals("INVALID_REQUEST", rejected.code)
        assertTrue(rejected.message?.contains("queue is full or closed") == true)
        assertEquals(0L, counters(created, id).counters.queueRejectedCount)
        assertEquals(0L, counters(created, id).counters.timeoutCount)
    }

    @Test(timeout = 60_000)
    fun queuedTimeoutCountsOnce() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = newManager(blockedProvider(entered, release), queueCapacity = 2)
        val id = PackId.require("queued-timeout")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val first = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val timedOut = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 100)

        assertEquals(PackCallStatus.TIMEOUT, timedOut.status)
        assertTrue(timedOut.message?.contains("before it started") == true)
        assertEquals(1L, counters(created, id).counters.timeoutCount)

        release.countDown()
        first.await()
    }

    @Test(timeout = 60_000)
    fun cooperativeTimeoutCountsOnce() = runBlocking<Unit> {
        val slow = AtomicBoolean(true)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, call ->
                        while (slow.get()) {
                            call.checkActive()
                            Thread.sleep(5)
                        }
                        "{}"
                    },
                )
            },
        )
        val created = newManager(provider)
        val id = PackId.require("coop-timeout")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val timedOut = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 100)
        assertEquals(PackCallStatus.TIMEOUT, timedOut.status)
        assertEquals(1L, counters(created, id).counters.timeoutCount)
        slow.set(false)
    }

    @Test(timeout = 60_000)
    fun nonCooperativeTimeoutCountsOnceAndMarksCpuIncomplete() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, _ ->
                        while (release.count > 0L) {
                            try {
                                Thread.sleep(10)
                            } catch (_: InterruptedException) {
                                // Deliberately non-cooperative.
                            }
                        }
                        "{}"
                    },
                )
            },
        )
        val clock = FakeWorkerCpuClock(ConcurrentLinkedQueue(listOf(100L, 50_000_100L)))
        val created = newManager(provider, clock = clock, closeTimeoutMs = 120)
        val id = PackId.require("stuck-metrics")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val timedOut = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 100)
        assertEquals(PackCallStatus.NEEDS_RESTART, timedOut.status)
        val during = counters(created, id)
        assertEquals(1L, during.counters.timeoutCount)
        assertTrue("still-running worker must mark the CPU observation incomplete", during.notes.contains("cpuIncomplete"))

        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var after = during
        while (System.nanoTime() < deadline) {
            after = counters(created, id)
            if (after.counters.workerCpuMs != null) break
            Thread.sleep(10)
        }
        assertEquals(50L, after.counters.workerCpuMs)
        assertEquals(1L, after.counters.timeoutCount)
        assertFalse("closed observation must drop the cpuIncomplete note", after.notes.contains("cpuIncomplete"))
    }

    @Test(timeout = 60_000)
    fun lateResultCountsOnceAndDoesNotDoubleCount() = runBlocking<Unit> {
        val created = newManager(FakeRuntimeProvider())
        val id = PackId.require("late-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000)

        fun plan(requestId: String, deadlineNanos: Long): DefaultPackManager.InvocationPlan {
            val info = created.info(id)!!
            return DefaultPackManager.InvocationPlan(
                packId = id,
                ref = info.ref,
                manifest = info.manifest,
                command = "hello",
                componentId = "main",
                argJson = "{}",
                caller = PackCaller.Host,
                requestId = requestId,
                timeoutMs = 1,
                deadlineNanos = deadlineNanos,
                cancellation = CancellationSignal(),
                network = PackRuntimeNetwork.Direct,
                worker = recordOf(created, id).worker ?: error("worker missing"),
                startNanos = System.nanoTime() - 1_000_000L,
            )
        }

        val latePlan = plan("late-1", System.nanoTime() - 1_000_000L)
        val firstLate = created.deliver(latePlan, TaskOutcome.Success("{}"))
        assertEquals(PackCallStatus.TIMEOUT, firstLate.status)
        val secondLate = created.deliver(latePlan, TaskOutcome.Success("{}"))
        assertEquals(PackCallStatus.TIMEOUT, secondLate.status)
        assertEquals(1L, counters(created, id).counters.timeoutCount)

        // handleTimeout 已记账的 plan 再交付：闩保证仍为 1 次，且交付被取消。
        val gate = CountDownLatch(1)
        val worker = recordOf(created, id).worker ?: error("worker missing")
        val running = worker.submit {
            gate.await(5, TimeUnit.SECONDS)
            TaskOutcome.Success("{}")
        }
        val startedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!running.job.isStarted() && System.nanoTime() < startedDeadline) Thread.sleep(5)
        assertTrue(running.job.isStarted())
        val queued: PackWorker.JobHandle<TaskOutcome> = worker.submit { TaskOutcome.Success("{}") }
        val queuedPlan = plan("late-2", System.nanoTime() - 1_000_000L)
        val timed = created.handleTimeout(queuedPlan, queued)
        assertEquals(PackCallStatus.TIMEOUT, timed.status)
        val afterTimeoutDelivery = created.deliver(queuedPlan, TaskOutcome.Success("{}"))
        assertEquals(PackCallStatus.CANCELLED, afterTimeoutDelivery.status)
        assertEquals(2L, counters(created, id).counters.timeoutCount)
        gate.countDown()
    }

    @Test(timeout = 60_000)
    fun cancellationDoesNotCountAsTimeout() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, call ->
                        entered.countDown()
                        while (true) {
                            call.checkActive()
                            Thread.sleep(5)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        "{}"
                    },
                )
            },
        )
        val created = newManager(provider)
        val id = PackId.require("cancel-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val signal = CancellationSignal()
        val call = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000, cancellation = signal)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        signal.cancel("test cancellation")
        val result = call.await()

        assertEquals(PackCallStatus.CANCELLED, result.status)
        assertEquals(0L, counters(created, id).counters.timeoutCount)
    }

    @Test(timeout = 60_000)
    fun workerCpuAccumulatesNanosAndConvertsToMillis() = runBlocking<Unit> {
        val clock = FakeWorkerCpuClock(
            ConcurrentLinkedQueue(
                listOf(
                    100L, 450L,
                    100L, 450L,
                    100L, 450L,
                    1_000_000_000L, 1_450_000_000L,
                )
            )
        )
        val created = newManager(FakeRuntimeProvider(), clock = clock)
        val id = PackId.require("cpu-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        repeat(4) {
            assertEquals(
                PackCallStatus.OK,
                created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000).status,
            )
        }

        val snapshot = counters(created, id)
        assertEquals(450L, snapshot.counters.workerCpuMs)
        assertEquals(1_050L + 450_000_000L, recordOf(created, id).metrics.workerCpuNanosForTest())
        assertEquals(8, clock.readCount.get())
    }

    @Test(timeout = 60_000)
    fun workerCpuSampleFailureYieldsNullWithReason() = runBlocking<Unit> {
        val clock = FakeWorkerCpuClock(ConcurrentLinkedQueue(listOf(100L, -5L)))
        val created = newManager(FakeRuntimeProvider(), clock = clock)
        val id = PackId.require("cpu-fail")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val result = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000)

        assertEquals(PackCallStatus.OK, result.status)
        val snapshot = counters(created, id)
        assertNull(snapshot.counters.workerCpuMs)
        assertEquals("cpu-sample-failed", snapshot.counters.workerCpuReason)
        assertTrue(snapshot.notes.contains("cpu-sample-failed"))
    }

    @Test(timeout = 60_000)
    fun workerCpuMissingClockYieldsNullWithReason() = runBlocking<Unit> {
        val created = newManager(FakeRuntimeProvider(), clock = null)
        val id = PackId.require("cpu-noclock")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        assertEquals(
            PackCallStatus.OK,
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000).status,
        )
        val snapshot = counters(created, id)
        assertNull(snapshot.counters.workerCpuMs)
        assertEquals("cpu-clock-unavailable", snapshot.counters.workerCpuReason)
        assertTrue(snapshot.notes.contains("cpu-clock-unavailable"))
    }

    @Test(timeout = 60_000)
    fun workerCpuSampledOnPackWorkerThreadExactlyOncePerTopLevelCall() = runBlocking<Unit> {
        val clock = FakeWorkerCpuClock(ConcurrentLinkedQueue(listOf(100L, 450L)))
        val nested = AtomicBoolean(false)
        val nestedFailure = java.util.concurrent.atomic.AtomicReference<String>()
        val provider = FakeRuntimeProvider(
            loader = { ref, component, context, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, call ->
                        if (nested.compareAndSet(false, true)) {
                            // 同一 worker 线程上的组件子调用：不建新 plan、不再进 runPlan。
                            try {
                                context.components.invoke(component.id, "hello", "{}", call)
                            } catch (t: Throwable) {
                                nestedFailure.set(t.stackTraceToString().take(4000))
                                throw t
                            }
                        }
                        "{}"
                    },
                )
            },
        )
        val created = newManager(provider, clock = clock)
        val id = PackId.require("nested-pack")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val result = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000)
        assertEquals(
            "nested component call failed: ${result.code} ${result.message}\n${nestedFailure.get()}",
            PackCallStatus.OK,
            result.status,
        )
        assertEquals("one start/end pair per top-level call", 2, clock.readCount.get())
        assertEquals(
            listOf("pack-worker-${id.value}", "pack-worker-${id.value}"),
            clock.readThreads.toList(),
        )
        assertEquals(350L, recordOf(created, id).metrics.workerCpuNanosForTest())
    }

@Test(timeout = 90_000)
    fun lateCpuCreditAfterRefChangeDoesNotPolluteRecord() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, _ ->
                        entered.countDown()
                        while (release.count > 0L) {
                            try {
                                Thread.sleep(10)
                            } catch (_: InterruptedException) {
                                // Deliberately non-cooperative.
                            }
                        }
                        "{}"
                    },
                )
            },
        )
        val clock = FakeWorkerCpuClock(ConcurrentLinkedQueue(listOf(100L, 200_000_100L)))
        val created = newManager(provider, clock = clock, closeTimeoutMs = 120)
        val id = PackId.require("ref-change-cpu")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val generationBefore = counters(created, id).recordGeneration

        val call = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 5_000)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        // Disable advances the admission epoch (new ref) while the old worker is
        // still executing; the late finally must not credit the replaced ref.
        val disabled = created.setEnabled(id, false)
        assertEquals(PackCallStatus.NEEDS_RESTART, disabled.status)
        assertEquals("the disabled record keeps its counter lifetime", generationBefore, counters(created, id).recordGeneration)

        release.countDown()
        assertEquals(PackCallStatus.CANCELLED, call.await().status)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (clock.readCount.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("the late runPlan finally must still sample its end value", clock.readCount.get() >= 2)

        val snapshot = counters(created, id)
        assertNull("late CPU from the old ref must not credit the record", snapshot.counters.workerCpuMs)
        assertEquals("cpu-not-sampled", snapshot.counters.workerCpuReason)
        assertEquals(0L, snapshot.counters.timeoutCount)
    }

    @Test(timeout = 90_000)
    fun generationBumpsAndCountersResetOnReimportWhileDisableEnablePreservesCounters() = runBlocking<Unit> {
        val slow = AtomicBoolean(true)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, call ->
                        while (slow.get()) {
                            call.checkActive()
                            Thread.sleep(5)
                        }
                        "{}"
                    },
                )
            },
        )
        val created = newManager(provider)
        val id = PackId.require("lifecycle-metrics")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val timedOut = created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 100)
        assertEquals(PackCallStatus.TIMEOUT, timedOut.status)
        slow.set(false)

        val first = counters(created, id)
        assertEquals(1L, first.counters.timeoutCount)
        val generation = first.recordGeneration

        assertEquals(PackCallStatus.OK, created.setEnabled(id, false).status)
        val disabled = counters(created, id)
        assertEquals("disable/enable must preserve counters", 1L, disabled.counters.timeoutCount)
        assertEquals(generation, disabled.recordGeneration)

        assertEquals(PackCallStatus.OK, created.setEnabled(id, true).status)
        val reenabled = counters(created, id)
        assertEquals(1L, reenabled.counters.timeoutCount)
        assertEquals(generation, reenabled.recordGeneration)

        PackFixtures.install(
            created,
            PackFixtures.userscript(id = id.value, versionCode = 2L, name = "Lifecycle v2"),
        )
        val replaced = counters(created, id)
        assertTrue("reimport must advance record generation", replaced.recordGeneration > generation)
        assertEquals("reimport starts a new counter lifetime", 0L, replaced.counters.timeoutCount)
    }

    @Test(timeout = 60_000)
    fun selfTestDeltaUsesSameTrackerAndFlagsEpochChange() = runBlocking<Unit> {
        val clock = FakeWorkerCpuClock(
            ConcurrentLinkedQueue(
                listOf(
                    100L, 100_000_100L,          // top-level invoke: 100 ms
                    100_000_100L, 300_000_100L,  // self-test case: +200 ms
                )
            )
        )
        val created = newManager(FakeRuntimeProvider(), clock = clock)
        val id = PackId.require("delta-pack")
        PackFixtures.install(
            created,
            PackFixtures.userscript(
                id = id.value,
                capabilities = listOf("SOURCE_COMMANDS", "SELF_TEST"),
                selfTests = listOf("smoke hello 1000"),
            ),
        )
        assertEquals(
            PackCallStatus.OK,
            created.invokeBlocking(id, "hello", "{}", PackCaller.Host, timeoutMs = 2_000).status,
        )

        val report = created.selfTest(id)
        assertEquals("same measurementEpoch delta must subtract before from after", 200L, report.metrics.workerCpuMs)

        val delta = PackMetricsTracker.delta(
            before = io.legado.pack.api.PackMetrics(workerCpuMs = 10L),
            after = io.legado.pack.api.PackMetrics(workerCpuMs = 30L),
            workerCpuDeltaValid = false,
        )
        assertNull(delta.workerCpuMs)
        assertTrue(delta.notes.contains("workerCpuMs unavailable: measurement epoch changed"))
    }

    @Test(timeout = 30_000)
    fun counterSaturationSetsOverflowNote() {
        val tracker = PackMetricsTracker()
        val field = PackMetricsTracker::class.java.getDeclaredField("elapsedMs")
        field.isAccessible = true
        (field.get(tracker) as AtomicLong).set(Long.MAX_VALUE - 5L)

        tracker.addElapsed(10L)

        val snapshot = tracker.snapshot()
        assertEquals(Long.MAX_VALUE, snapshot.elapsedMs)
        assertTrue(snapshot.notes.contains("counter-overflow"))
        assertTrue(tracker.liveCounters().overflow)
        assertNotNull(tracker.statusNotes())
    }
}