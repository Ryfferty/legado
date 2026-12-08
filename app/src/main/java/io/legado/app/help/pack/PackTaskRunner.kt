package io.legado.app.help.pack

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.model.AutoTask
import io.legado.app.model.AutoTaskLogFormatter
import io.legado.app.model.AutoTaskRunner
import io.legado.app.model.Debug
import io.legado.app.model.autoTaskCancellation
import io.legado.app.utils.stackTraceStr
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import io.legado.pack.api.TaskSpec
import io.legado.pack.diagnostics.PackScheduledTaskContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 扩展包声明任务的执行器：`AutoTaskRunner.runTask` 对保留命名空间
 * `pack_task:<packId>:<taskName>` 的行走这里，不再进入书源 `evalJS`。
 *
 * 执行门（批复口径的第三重）在这里落实：包必须仍然安装、状态为
 * ENABLED/BROKEN、声明了 `SCHEDULER` 能力，且当前 manifest 仍声明同名任务；
 * 任何一项不满足都是显式红牌结果（写入既有 lastError/lastLog），绝不静默
 * 跳过，也绝不执行用户行内可能被改写的 script。
 *
 * 调用经既有包机制：`PackManager.invokeBlocking` + `PackCaller.Host` +
 * `DirectCommand`，复用包 worker 的串行队列、默认 10s 超时/30s 硬上限、
 * 红牌诊断与日志；首次执行才加载组件（导入/启用只登记元数据）。
 */
object PackTaskRunner {

    /**
     * JVM 测试注入的诊断出口：测试环境没有 Android `Log`/`AppLog`，
     * 生产路径保持 AppLog + Debug 不变。
     */
    @Volatile
    private var diagnosticsForTest: ((String, Throwable?) -> Unit)? = null

    internal fun installDiagnosticsForTest(sink: ((String, Throwable?) -> Unit)?) {
        diagnosticsForTest = sink
    }

    /** 返回 null 表示不是包声明任务，调用方必须继续原有脚本执行路径。 */
    suspend fun run(
        task: AutoTaskRule,
        persist: Boolean,
    ): AutoTaskRunner.Result? {
        val identity = PackTaskId.parse(task.id) ?: return null
        currentCoroutineContext().ensureActive()
        val startedAt = System.currentTimeMillis()
        val outcome = try {
            execute(identity)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            error.autoTaskCancellation()?.let { throw it }
            failure(
                PackErrorCode.INTERNAL,
                error.localizedMessage ?: error.toString(),
                error,
            )
        }
        val finishedAt = System.currentTimeMillis()
        return if (outcome.success) {
            val resultText = outcome.text?.take(MAX_RESULT_CHARS)
            val log = AutoTaskLogFormatter.success(
                finishedAt,
                finishedAt - startedAt,
                emptyList(),
                resultText,
            )
            if (persist) {
                persistCompletedRunState(task, finishedAt, resultText, null, log)
            }
            currentCoroutineContext().ensureActive()
            report("AutoTask[${task.id}] ${task.name} completed", null)
            trace(task, "Task completed", 1000)
            AutoTaskRunner.Result(true, resultText, log = log)
        } else {
            val message = AutoTaskLogFormatter.trimError(
                outcome.message ?: "扩展包任务执行失败",
            )
            val log = AutoTaskLogFormatter.failure(
                finishedAt,
                message,
                outcome.cause?.stackTraceStr,
            )
            if (persist) {
                persistCompletedRunState(task, finishedAt, null, message, log)
            }
            currentCoroutineContext().ensureActive()
            report("AutoTask[${task.id}] ${task.name} failed: $message", outcome.cause)
            trace(task, message, -1)
            AutoTaskRunner.Result(false, error = message, log = log)
        }
    }

    /**
     * 命令已经执行完成（包侧效果已发生）后，运行状态必须落库。执行协程可能在
     * invoke 返回之后被取消：`AutoTaskScheduler.refresh` 会取消「已在
     * JobScheduler 侧启动、但 `markRunning` 尚未在主线程落地」的同 id 作业
     * （内存 runningJobIds 集合滞后于 JobScheduler 的 START），旧实现在此处
     * 直接抛取消，`lastRunAt`/`lastResult`/`lastError` 永不写入——效果已发生
     * 而任务行显示“从未运行”，下一轮到期还会按 FIRST_RUN_GRACE 立即重算造成
     * 同周期重复执行。用 NonCancellable 保证已完成执行的记录不被取消打断，
     * 落库之后再让取消照常传播。
     */
    private suspend fun persistCompletedRunState(
        task: AutoTaskRule,
        finishedAt: Long,
        resultText: String?,
        lastError: String?,
        log: String,
    ) = withContext(NonCancellable) {
        AutoTask.updateRunState(task.id, finishedAt, resultText, lastError, log)
    }

    private suspend fun execute(identity: PackTaskIdentity): Outcome {
        val installed = try {
            PackHost.mayHaveInstalledPacks()
        } catch (error: Throwable) {
            return failure(
                PackErrorCode.INTERNAL,
                "读取扩展包状态失败: ${error.localizedMessage}",
                error,
            )
        }
        if (!installed) {
            return failure(
                PackErrorCode.PACK_NOT_FOUND,
                "扩展包 ${identity.packId.value} 未安装，任务未执行",
                null,
            )
        }
        val info: PackInfo = try {
            PackHost.manager.info(identity.packId)
        } catch (error: Throwable) {
            return failure(
                PackErrorCode.INTERNAL,
                "读取扩展包信息失败: ${error.localizedMessage}",
                error,
            )
        } ?: return failure(
            PackErrorCode.PACK_NOT_FOUND,
            "扩展包 ${identity.packId.value} 未安装，任务未执行",
            null,
        )
        when (info.state) {
            PackState.DISABLED -> return failure(
                PackErrorCode.PACK_DISABLED,
                "扩展包 ${identity.packId.value} 已停用，任务未执行",
                null,
            )

            PackState.NEEDS_RESTART -> return failure(
                PackErrorCode.NEEDS_RESTART,
                "扩展包 ${identity.packId.value} 需要重启应用后才能执行任务",
                null,
            )

            PackState.ENABLED, PackState.BROKEN -> Unit
        }
        if (PackCapability.SCHEDULER !in info.manifest.capabilities) {
            return failure(
                PackErrorCode.PERMISSION_DENIED,
                "扩展包 ${identity.packId.value} 未声明 SCHEDULER 能力",
                null,
            )
        }
        val spec: TaskSpec = info.manifest.tasks.firstOrNull { it.name == identity.taskName }
            ?: return failure(
                PackErrorCode.COMMAND_NOT_FOUND,
                "扩展包 ${identity.packId.value} 不再声明任务 ${identity.taskName}",
                null,
            )
        val command = info.manifest.commandByName(spec.command)
            ?: return failure(
                PackErrorCode.COMMAND_NOT_FOUND,
                "扩展包 ${identity.packId.value} 任务 ${spec.name} 引用的命令 ${spec.command} 不存在",
                null,
            )
        val result: PackResult = withContext(Dispatchers.IO) {
            // Admission labels this real call as `task` for the C1 active
            // snapshot. The hint only spans the synchronous invocation, so a
            // rejected/unrelated call elsewhere still reports `call`.
            PackScheduledTaskContext.asScheduledTask {
                PackHost.manager.invokeBlocking(
                    PackInvocation(
                        expectedRef = info.ref,
                        entry = PackEntryPoint.DirectCommand(command.name),
                        argJson = "",
                        caller = PackCaller.Host,
                    ),
                )
            }
        }
        return if (result.isError) {
            val diagnostic = result.error
            failure(
                diagnostic?.code ?: PackErrorCode.INTERNAL,
                diagnostic?.message ?: result.message ?: "扩展包任务执行失败",
                null,
            )
        } else {
            Outcome(
                success = true,
                text = result.dataJson,
                message = null,
                cause = null,
            )
        }
    }

    private fun failure(
        code: PackErrorCode,
        message: String,
        cause: Throwable?,
    ): Outcome = Outcome(
        success = false,
        text = null,
        message = "[${code.wire}] $message",
        cause = cause,
    )

    private fun report(message: String, error: Throwable?) {
        val sink = diagnosticsForTest
        if (sink != null) {
            sink(message, error)
        } else {
            AppLog.put(message, error)
        }
    }

    private fun trace(task: AutoTaskRule, message: String, state: Int) {
        if (diagnosticsForTest != null) return
        Debug.log("${AutoTask.SOURCE_KEY}:${task.id}", message, state = state)
    }

    private data class Outcome(
        val success: Boolean,
        val text: String?,
        val message: String?,
        val cause: Throwable?,
    )

    private const val MAX_RESULT_CHARS = 500
}
