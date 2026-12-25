package io.legado.app.model

import android.content.Context
import com.script.rhino.RhinoInterruptError
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.help.pack.PackTaskRunner
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object AutoTaskRunner {

    data class Result(
        val success: Boolean,
        val result: String? = null,
        val error: String? = null,
        val log: String
    )

    /**
     * 运行一个调度批次（上游 #1498）：单任务 90 秒、批次 120 秒预算，未启动的任务
     * 留在检查点里由下一批优先续跑。返回 true 表示还有未启动的任务需要再次调度。
     *
     * 普通脚本任务与扩展包任务（`pack_task:` 行）同属一个批次、受同一预算约束；
     * 两类任务的运行状态各只有一个写入点，见 [recordBatchResult]。
     */
    internal suspend fun runDueTasks(context: Context, checkpoint: AutoTaskCheckpoint): Boolean {
        currentCoroutineContext().ensureActive()
        if (!checkpoint.enabled()) return false
        return AutoTaskDiagnostics.traceBatch { diagnostics ->
            AutoTaskBatch(diagnostics = diagnostics).run(
                rules = AutoTask.enabled(),
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = appDb.autoTaskRuleDao::getById,
                // 扩展包任务由 PackTaskRunner 在包命令得出定论后自行落库（NonCancellable）。
                execute = { runTask(context, it, persistPackRunState = true) },
                record = { task, result -> recordBatchResult(task, result) }
            )
        }
    }

    /**
     * 批次落库回调：在超时窗口之外执行，每条任务最多落库一次。
     *
     * * 普通脚本任务只在这里写入运行状态（成功、失败或 90 秒预算超时）。
     * * 扩展包任务拿到定论结果（成功、红牌或包自身超时）时，[PackTaskRunner] 已在
     *   `NonCancellable` 中落库，是该行运行状态的唯一写入点，批次不再重复写。
     * * 只有 90 秒批次预算先于包执行器得出定论（`result == null`）时，才由批次
     *   记录超时失败；若包执行器恰在超时瞬间已落库，[AutoTask.updateRunState] 的
     *   快照校验会拒绝这次回写，不会覆盖包执行器写入的结果。
     */
    internal fun recordBatchResult(task: AutoTaskRule, result: Result?) {
        if (PackTaskRunner.hasRecordedRunState(task, result)) return
        // Persist once, outside the timeout. Actions may already have had side effects.
        val outcome = result ?: failure(task, IllegalStateException("自动任务执行超过 90 秒"))
        AutoTask.updateRunState(
            task, System.currentTimeMillis(), outcome.result, outcome.error, outcome.log
        )
    }

    /**
     * 执行一条任务并返回结果，本函数不写普通任务的运行状态（调试运行不落库，
     * 调度批次由 [recordBatchResult] 统一落库）。
     *
     * [persistPackRunState] 只对扩展包任务有效：调度批次传 true，包命令得出定论后由
     * [PackTaskRunner] 在 `NonCancellable` 中落库；调试运行保持 false，不改变任务行。
     */
    suspend fun runTask(
        context: Context,
        task: AutoTaskRule,
        persistPackRunState: Boolean = false
    ): Result {
        currentCoroutineContext().ensureActive()
        // 扩展包声明的任务（保留命名空间 pack_task:）走宿主直调分支：不执行
        // 行内 script，命令与周期以当前 manifest 为准，见 PackTaskRunner。
        PackTaskRunner.run(task, persistPackRunState)?.let { return it }
        val script = AutoTask.normalizeScript(task.script)
        if (script.isBlank()) {
            return failure(task, IllegalArgumentException("Task script is empty"))
        }
        val startedAt = System.currentTimeMillis()
        val source = AutoTask.buildSource(task)
        Debug.log(source.bookSourceUrl, "Running ${task.name}")
        return try {
            val rawResult = runScriptWithContext {
                source.evalJS(script)
            }
            currentCoroutineContext().ensureActive()
            val actionLogs = mutableListOf<String>()
            val protocolSummary = AutoTaskProtocol.handle(rawResult, context, task.name) {
                actionLogs.add(it)
                Debug.log(source.bookSourceUrl, it)
            }
            currentCoroutineContext().ensureActive()
            val resultText = rawResult?.toString()?.take(500)
            currentCoroutineContext().ensureActive()
            val finishedAt = System.currentTimeMillis()
            val log = AutoTaskLogFormatter.success(
                finishedAt,
                finishedAt - startedAt,
                actionLogs,
                protocolSummary ?: resultText
            )
            AppLog.put("AutoTask[${task.id}] ${task.name} completed")
            Debug.log(source.bookSourceUrl, "Task completed", state = 1000)
            Result(true, resultText, log = log)
        } catch (error: Throwable) {
            error.autoTaskCancellation()?.let { throw it }
            currentCoroutineContext().ensureActive()
            failure(task, error)
        }
    }

    private fun failure(task: AutoTaskRule, error: Throwable): Result {
        val finishedAt = System.currentTimeMillis()
        val message = AutoTaskLogFormatter.trimError(error.localizedMessage ?: error.toString())
        val log = AutoTaskLogFormatter.failure(finishedAt, message, error.stackTraceStr)
        AppLog.put("AutoTask[${task.id}] ${task.name} failed: $message", error)
        Debug.log("${AutoTask.SOURCE_KEY}:${task.id}", message, state = -1)
        return Result(false, error = message, log = log)
    }
}

object AutoTaskLogFormatter {

    const val MAX_LENGTH = 4_000
    const val MAX_ERROR_LENGTH = 1_000
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun success(runAt: Long, elapsedMs: Long, actions: List<String>, detail: String?): String {
        return trim(buildString {
            append("[OK] ").append(formatTime(runAt))
            append('\n').append("Elapsed: ").append(elapsedMs).append("ms")
            actions.forEach { append('\n').append("- ").append(it) }
            if (!detail.isNullOrBlank() && detail != actions.joinToString(" | ")) {
                append('\n').append("Result: ").append(detail)
            }
        })
    }

    fun failure(runAt: Long, message: String, stackTrace: String?): String {
        return trim(buildString {
            append("[ERROR] ").append(formatTime(runAt))
            append('\n').append(message)
            if (!stackTrace.isNullOrBlank()) append('\n').append(stackTrace)
        })
    }

    fun trim(text: String): String = text.take(MAX_LENGTH)

    fun trimError(text: String): String = text.take(MAX_ERROR_LENGTH)

    private fun formatTime(epochMs: Long): String {
        return timeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
    }
}

internal fun Throwable.autoTaskCancellation(): CancellationException? {
    return when (this) {
        is CancellationException -> this
        is RhinoInterruptError -> cause as? CancellationException
        else -> null
    }
}
