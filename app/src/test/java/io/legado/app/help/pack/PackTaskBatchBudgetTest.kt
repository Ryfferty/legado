package io.legado.app.help.pack

import android.content.Context
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.model.AutoTaskBatch
import io.legado.app.model.AutoTaskRunner
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import io.legado.pack.api.TaskSpec
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import java.nio.file.Files

/**
 * 上游 #1498 批次框架 × 扩展包任务（fork D8 适配）的行为契约。
 *
 * 扩展包任务与普通脚本任务走同一个 [AutoTaskBatch]（单任务预算、批次预算、
 * 检查点续跑），运行状态只允许一个写入点：
 * * 定论结果（成功、红牌、包自身超时）只由 `PackTaskRunner` 在 `NonCancellable`
 *   中落库一次，批次 record 不再写；
 * * 批次预算先超时、包执行器没有定论时，只由批次 record 写一次；
 * * 调试运行（`persistPackRunState = false`）不写任务行。
 *
 * JVM 没有 Android Room `appDb`，这里用 [PackTaskRunner.installRunStateWriterForTest]
 * 统计包执行器的落库；批次 record 的落库决策与生产代码
 * `AutoTaskRunner.recordBatchResult` 使用同一个 [PackTaskRunner.hasRecordedRunState]，
 * 决策为「由批次写」时计数，不构造需要 Android 日志的超时结果。
 */
class PackTaskBatchBudgetTest {

    private data class RunState(
        val taskId: String,
        val lastRunAt: Long,
        val result: String?,
        val error: String?,
    )

    private lateinit var manager: FakePackManager

    /** `PackTaskRunner`（生产路径的落库出口）收到的写入。 */
    private val packWrites = mutableListOf<RunState>()

    /** 批次 record 决定「由批次写」的次数。 */
    private val batchWrites = mutableListOf<RunState>()

    private val context: Context = mock(Context::class.java)

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-task-batch").toFile()
        manager = FakePackManager()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        PackTaskRunner.installDiagnosticsForTest { _, _ -> }
        PackTaskRunner.installRunStateWriterForTest { task, lastRunAt, result, error, _ ->
            synchronized(packWrites) {
                packWrites += RunState(task.id, lastRunAt, result, error)
            }
        }
    }

    @After
    fun tearDown() {
        PackTaskRunner.installRunStateWriterForTest(null)
        PackTaskRunner.installDiagnosticsForTest(null)
        PackHost.resetForTest()
    }

    /** manifest 声明 hung/tail 两个任务，与下面的任务行一一对应（名称不匹配会被权限门红牌）。 */
    private fun manifest(): PackManifest = PackFixtures.manifest().copy(
        capabilities = PackFixtures.manifest().capabilities + PackCapability.SCHEDULER,
        tasks = listOf(
            TaskSpec("hung", "add", "*/15 * * * *"),
            TaskSpec("tail", "add", "*/15 * * * *"),
        ),
    )

    private fun info(state: PackState = PackState.ENABLED): PackInfo =
        PackFixtures.info(manifest = manifest(), state = state)

    private fun packTask(id: String): AutoTaskRule = AutoTaskRule(
        id = id,
        name = "Demo Pack · tick",
        cron = "* * * * *",
        script = """{"type":"pack_task"}""",
    )

    private val hung = packTask("pack_task:demo.pack:hung")
    private val tail = packTask("pack_task:demo.pack:tail")
    private val scriptTask = AutoTaskRule(
        id = "script-task",
        name = "script",
        cron = "* * * * *",
        script = "1",
    )

    /** 与生产代码 `AutoTaskRunner.recordBatchResult` 相同的落库决策。 */
    private fun recordByBatch(task: AutoTaskRule, result: AutoTaskRunner.Result?) {
        if (PackTaskRunner.hasRecordedRunState(task, result)) return
        batchWrites += RunState(task.id, NOW, result?.result, result?.error ?: TIMEOUT)
    }

    private suspend fun runBatch(
        vararg tasks: AutoTaskRule,
        taskTimeoutMs: Long = 5_000L,
        saves: MutableList<Map<String, Long>> = mutableListOf(),
    ): Boolean {
        val byId = tasks.associateBy { it.id }
        return AutoTaskBatch(
            taskTimeoutMs = taskTimeoutMs,
            batchBudgetMs = taskTimeoutMs + 100L,
            elapsedMs = { 0L },
            now = { NOW },
        ).run(
            rules = tasks.toList(),
            previous = emptyMap(),
            save = { saves += it.toMap() },
            enabled = { true },
            read = { byId[it] },
            // 调度批次的 execute：与 AutoTaskRunner.runDueTasks 相同的接线。
            execute = { AutoTaskRunner.runTask(context, it, persistPackRunState = true) },
            record = { task, result -> recordByBatch(task, result) },
        )
    }

    @Test
    fun `hasRecordedRunState only covers pack rows with a definitive result`() {
        val ok = AutoTaskRunner.Result(true, "x", log = "ok")

        assertTrue(PackTaskRunner.hasRecordedRunState(packTask("pack_task:demo.pack:tick"), ok))
        assertTrue(PackTaskRunner.hasRecordedRunState(tail, AutoTaskRunner.Result(false, error = "e", log = "l")))
        assertFalse(PackTaskRunner.hasRecordedRunState(tail, null))
        assertFalse(PackTaskRunner.hasRecordedRunState(scriptTask, ok))
        assertFalse(PackTaskRunner.hasRecordedRunState(scriptTask, null))
    }

    @Test
    fun `successful pack task in a batch is recorded once by the pack runner`() = runBlocking {
        manager.add(info())
        manager.resultFactory = { PackResult.ok("task", """{"done":true}""", 5L) }

        assertFalse(runBatch(tail))

        val write = packWrites.single()
        assertEquals(tail.id, write.taskId)
        assertEquals("""{"done":true}""", write.result)
        assertNull(write.error)
        assertTrue(batchWrites.isEmpty())
    }

    @Test
    fun `pack red card is recorded once by the pack runner and never by the batch`() = runBlocking {
        manager.add(info(state = PackState.DISABLED))

        assertFalse(runBatch(tail))

        val write = packWrites.single()
        assertEquals(tail.id, write.taskId)
        assertNull(write.result)
        assertTrue(write.error!!.contains("PACK_DISABLED"))
        assertTrue(batchWrites.isEmpty())
    }

    @Test
    fun `debug run of a pack task leaves the task row untouched`() = runBlocking {
        manager.add(info())
        manager.resultFactory = { PackResult.ok("task", """{"done":true}""", 5L) }

        val result = AutoTaskRunner.runTask(context, tail)

        assertTrue(result.success)
        assertTrue(packWrites.isEmpty())
        assertTrue(batchWrites.isEmpty())
    }

    @Test
    fun `pack task exceeding the batch budget is recorded once by the batch as a timeout`() = runBlocking {
        manager.add(info())
        var blocked = 0
        manager.resultFactory = { invocation ->
            if (invocation.expectedRef.id.value == "demo.pack" && blocked++ == 0) {
                // 模拟包命令卡住超过批次预算：invokeBlocking 是同步阻塞调用，
                // 协程取消打不断它，结果在返回时被 withContext 丢弃。
                Thread.sleep(900)
            }
            PackResult.ok("task", """{"done":true}""", 5L)
        }
        val saves = mutableListOf<Map<String, Long>>()

        val hasMore = runBatch(hung, tail, taskTimeoutMs = 200L, saves = saves)

        assertFalse(hasMore)
        // 包执行器没有拿到定论，不落库。
        assertEquals(listOf(tail.id), packWrites.map { it.taskId })
        // 超时失败只由批次记录一次。
        assertEquals(listOf(hung.id), batchWrites.map { it.taskId })
        assertNull(batchWrites.single().result)
        assertEquals(TIMEOUT, batchWrites.single().error)
        // 批次检查点：尝试前先保存「已尝试 + 未启动」（正值=已尝试，0=未启动），
        // 全部处理完后队列为空，这一批没有需要续跑的尾部。
        assertEquals(listOf(NOW, 0L), saves.first().values.toList())
        assertTrue(saves.last().isEmpty())
    }

    @Test
    fun `system stop during the pack command records nothing and keeps the attempt`() = runBlocking {
        manager.add(info())
        lateinit var job: Job
        manager.resultFactory = { invocation ->
            // 命令执行期间系统停止：外层作业被取消。
            job.cancel()
            PackResult.ok("task", """{"done":true}""", 5L)
        }
        val saves = mutableListOf<Map<String, Long>>()
        job = launch(start = CoroutineStart.LAZY) {
            runBatch(hung, tail, saves = saves)
        }

        job.start()
        job.join()

        assertTrue(job.isCancelled)
        // 取消在命令返回前到达：定论被丢弃，两个写入点都不写。
        assertTrue(packWrites.isEmpty())
        assertTrue(batchWrites.isEmpty())
        // 已尝试的记录保留（正值=已尝试，0=未启动），同一 Cron 时间点不会重放。
        assertEquals(listOf(NOW, 0L), saves.last().values.toList())
    }

    @Test
    fun `cancellation arriving while the pack runner persists does not drop the write`() = runBlocking {
        manager.add(info())
        manager.resultFactory = { PackResult.ok("task", """{"done":true}""", 5L) }
        lateinit var job: Job
        PackTaskRunner.installRunStateWriterForTest { task, lastRunAt, result, error, _ ->
            // 落库进行中外层作业被取消：NonCancellable 保证写入完成。
            job.cancel()
            synchronized(packWrites) {
                packWrites += RunState(task.id, lastRunAt, result, error)
            }
        }
        job = launch(start = CoroutineStart.LAZY) {
            runBatch(tail)
        }

        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals("""{"done":true}""", packWrites.single().result)
        assertTrue(batchWrites.isEmpty())
    }

    private companion object {
        private val NOW = 1_780_000_000_000L
        private const val TIMEOUT = "<batch timeout>"
    }
}
