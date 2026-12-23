package io.legado.app.help.pack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 18 的接线契约（源码级）：包任务只允许接进既有调度/执行路径。
 *
 * * `AutoTaskScheduler.refresh` 在总开关判断之前同步投影（关闭时设置里也可见）；
 * * 执行分支在脚本执行之前，非包任务仍走原 `evalJS`；
 * * 包生命周期四个提交点都会通知调度重算，App 启动注册监听器；
 * * 不新增 job id / Service / 开机广播（既有双槽与 persisted 语义原样）。
 */
class PackTaskWiringContractTest {

    private val root = repositoryRoot()

    private fun file(path: String) = File(root, path)

    @Test
    fun `scheduler syncs pack projections before the master switch gate`() {
        val scheduler = file("app/src/main/java/io/legado/app/service/AutoTaskScheduler.kt").readText()
        val sync = scheduler.indexOf("PackTaskSync.sync()")
        val gate = scheduler.indexOf("getPrefBoolean(PreferKey.autoTaskService)")

        assertTrue(sync >= 0)
        assertTrue(gate > sync)
        assertTrue(scheduler.contains("JOB_ID_FIRST"))
        assertTrue(scheduler.contains("JOB_ID_SECOND"))
        assertTrue(!scheduler.contains("JOB_ID_THIRD"))
        assertTrue(scheduler.contains("setPersisted(true)"))
    }

    @Test
    fun `runner branches to pack tasks before evalJS and keeps the script path`() {
        val runner = file("app/src/main/java/io/legado/app/model/AutoTaskRunner.kt").readText()
        val branch = runner.indexOf("PackTaskRunner.run(task, persistPackRunState)")
        val eval = runner.indexOf("runScriptWithContext {")

        assertTrue(branch >= 0)
        assertTrue(eval > branch)
        assertTrue(runner.contains("error.autoTaskCancellation()?.let { throw it }"))
    }

    /**
     * 上游 #1498 批次框架与扩展包任务的边界（fork D8 适配）：
     * * 扩展包任务与普通任务走同一个批次、同一预算（execute 统一经 runTask）；
     * * 定论结果只由 PackTaskRunner 在 NonCancellable 中落库一次，批次 record
     *   对这类结果不再写（record 的落库决策必须先经过 hasRecordedRunState）；
     * * 普通脚本任务的 runTask 不落库，只由批次 record 落库；
     * * 包权限门、包自身超时（FakePackManager/真实 manager）仍在 PackTaskRunner 内。
     */
    @Test
    fun `pack tasks share the batch budget and keep a single run state writer`() {
        val runner = file("app/src/main/java/io/legado/app/model/AutoTaskRunner.kt").readText()
        val packRunner =
            file("app/src/main/java/io/legado/app/help/pack/PackTaskRunner.kt").readText()
        val batch = file("app/src/main/java/io/legado/app/model/AutoTaskBatch.kt").readText()

        assertTrue(runner.contains("execute = { runTask(context, it, persistPackRunState = true) }"))
        assertTrue(runner.contains("record = { task, result -> recordBatchResult(task, result) }"))
        assertTrue(batch.contains("private val taskTimeoutMs: Long = 90_000"))
        assertTrue(batch.contains("private val batchBudgetMs: Long = 120_000"))
        assertTrue(batch.contains("withTimeoutOrNull(taskTimeoutMs)"))
        // 批次 record：先判断是否由包执行器落库，再决定写入。
        val record = runner.substringAfter("internal fun recordBatchResult(")
            .substringBefore("suspend fun runTask(")
        val skip = record.indexOf("PackTaskRunner.hasRecordedRunState(task, result)")
        val write = record.indexOf("AutoTask.updateRunState(")
        assertTrue(skip >= 0)
        assertTrue(write > skip)
        // 普通脚本路径不落库。
        assertFalse(runner.substringAfter("suspend fun runTask(").contains("AutoTask.updateRunState("))
        // 包执行器是扩展包任务运行状态的唯一写入点：NonCancellable + 快照校验。
        val persist = packRunner.substringAfter("private suspend fun persistCompletedRunState(")
            .substringBefore("private suspend fun execute(")
        assertTrue(persist.contains("withContext(NonCancellable)"))
        assertTrue(
            persist.contains(
                "AutoTask.updateRunState(task, finishedAt, resultText, lastError, log)"
            )
        )
        assertEquals(1, Regex("AutoTask\\.updateRunState\\(").findAll(packRunner).count())
        // hasRecordedRunState 的判定：保留命名空间 + 定论结果。
        val decision = packRunner.substringAfter("internal fun hasRecordedRunState(")
            .substringBefore("suspend fun run(")
        assertTrue(decision.contains("result != null && PackTaskId.parse(task.id) != null"))
    }

    @Test
    fun `pack lifecycle commits notify scheduling without adding services`() {
        val host = file("app/src/main/java/io/legado/app/help/pack/PackHost.kt").readText()
        val app = file("app/src/main/java/io/legado/app/App.kt").readText()
        val manifest = file("app/src/main/AndroidManifest.xml").readText()

        assertTrue(host.contains("internal fun notifyLifecycleChanged()"))
        assertTrue(
            Regex("PackHost\\.notifyLifecycleChanged\\(\\)")
                .findAll(host)
                .count() >= 4,
        )
        assertTrue(app.contains("PackHost.installLifecycleListener"))
        assertTrue(app.contains("Coroutine.async { AutoTaskScheduler.refresh(appCtx) }"))
        // 不新增开机广播接收器/服务；既有 AutoTaskJobService 声明保持不变。
        assertTrue(manifest.contains(".service.AutoTaskJobService"))
        assertTrue(!manifest.contains("PackTaskJobService"))
    }

    @Test
    fun `settings rows for pack tasks stay visible and stoppable but not editable`() {
        val activity = file(
            "app/src/main/java/io/legado/app/ui/autoTask/AutoTaskActivity.kt",
        ).readText()
        val edit = activity.substringAfter("override fun edit(")
            .substringBefore("override fun debug(")
        val toggle = activity.substringAfter("override fun toggle(")
            .substringBefore("override fun move(")
        val delete = activity.substringAfter("override fun delete(")
            .substringBefore("override fun upCountView(")
        val batchDelete = activity.substringAfter("private fun deleteSelection(")
            .substringBefore("override fun onCompatCreateOptionsMenu(")

        assertTrue(edit.contains("PackTaskId.isPackTaskId(task.id)"))
        assertTrue(edit.contains("toastOnUi(R.string.auto_task_pack_task_managed)"))
        assertTrue(toggle.contains("PackTaskId.isPackTaskId(task.id)"))
        assertTrue(toggle.contains("AutoTask.updateEnabled(listOf(task.id), enabled"))
        assertTrue(delete.contains("PackTaskId.isPackTaskId(task.id)"))
        assertTrue(batchDelete.contains("filterNot { PackTaskId.isPackTaskId(it) }"))
        assertTrue(batchDelete.contains("toastOnUi(R.string.auto_task_pack_task_managed)"))
    }

    @Test
    fun `import confirmation lists tasks and their scheduling impact`() {
        val text = file("app/src/main/java/io/legado/app/ui/pack/PackTextFormat.kt").readText()
        val summary = text.substringAfter("fun importSummary(")
            .substringBefore("private fun sourceHost(")

        assertTrue(summary.contains("R.string.pack_tasks_import_warning"))
        assertTrue(summary.contains("preview.manifest.tasks.size"))
        assertTrue(text.contains("manifest.tasks.forEach"))
        assertTrue(text.contains("task.cron"))
    }

    private fun repositoryRoot(): File {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        return generateSequence(userDirectory) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
    }
}