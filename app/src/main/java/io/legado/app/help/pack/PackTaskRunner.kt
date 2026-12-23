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
 *
 * 与调度批次（上游 #1498 的 `AutoTaskBatch`，fork D8 适配）的边界：扩展包任务与
 * 普通脚本任务同属一个批次，同样受单任务 90 秒/批次 120 秒预算与检查点续跑约束；
 * 包自身超时先于批次预算生效时，结果照常是定论。两者各保留自己的职责：
 * * 权限门、包自身超时、红牌结果都在这里判定，批次不重复校验；
 * * 定论结果的运行状态只由本类的 [persistCompletedRunState] 在 `NonCancellable`
 *   中写入一次，批次回调 [AutoTaskRunner.recordBatchResult] 对这类结果不再落库
 *   （见 [hasRecordedRunState]）；只有批次预算先超时、包执行器没有定论时，才由
 *   批次记录超时失败。
 */
object PackTaskRunner {

    /**
     * JVM 测试注入的诊断出口：测试环境没有 Android `Log`/`AppLog`，
     * 生产路径保持 AppLog + Debug 不变。
     */
    @Volatile
    private var diagnosticsForTest: ((String, Throwable?) -> Unit)? = null

    /**
     * JVM 测试注入的运行状态落库出口：测试环境没有 Android Room `appDb`；生产路径
     * 固定为 [AutoTask.updateRunState]（快照校验），并由 [persistCompletedRunState]
     * 保证在 `NonCancellable` 中执行。
     */
    @Volatile
    private var runStateWriterForTest: ((AutoTaskRule, Long, String?, String?, String) -> Unit)? =
        null

    internal fun installDiagnosticsForTest(sink: ((String, Throwable?) -> Unit)?) {
        diagnosticsForTest = sink
    }

    internal fun installRunStateWriterForTest(
        writer: ((AutoTaskRule, Long, String?, String?, String) -> Unit)?
    ) {
        runStateWriterForTest = writer
    }

    /**
     * 扩展包任务本次运行的状态是否已由 [run] 自行落库。
     *
     * 返回 true 的条件是「保留命名空间的任务行 + 批次拿到的定论结果」：[run] 对
     * 定论结果（成功、红牌、包自身超时）已在 `NonCancellable` 中写库，是这类任务
     * 运行状态的唯一写入点，批次回调不得重复写。`result == null` 表示批次预算先
     * 于包执行器超时，[run] 没有得出定论、也没有落库，由批次记录超时失败；若包
     * 执行器恰在超时瞬间已落库，[AutoTask.updateRunState] 的快照校验会拒绝该回写。
     */
    internal fun hasRecordedRunState(task: AutoTaskRule, result: AutoTaskRunner.Result?): Boolean =
        result != null && PackTaskId.parse(task.id) != null

    /**
     * [persist] 为 true 时（调度批次），包命令得出定论后在本类的 `NonCancellable`
     * 中落库；为 false 时（调试运行）只返回结果，不改变任务行。
     * 返回 null 表示不是包声明任务，调用方必须继续原有脚本执行路径。
     */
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
     * （内存 runningJobIds 集合滞后于 JobScheduler 的 START），或批次预算/系统
     * 停止在 invoke 返回的同一瞬间到期。旧实现在此处直接抛取消，
     * `lastRunAt`/`lastResult`/`lastError` 永不写入——效果已发生而任务行显示
     * “从未运行”。用 NonCancellable 保证已完成执行的记录不被取消打断，落库之后
     * 再让取消照常传播。
     *
     * 这是扩展包任务运行状态的唯一写入点（批次回调不再重复写）；传入的 [task]
     * 是执行前读到的任务行，[AutoTask.updateRunState] 只对仍是同一版本的行生效。
     */
    private suspend fun persistCompletedRunState(
        task: AutoTaskRule,
        finishedAt: Long,
        resultText: String?,
        lastError: String?,
        log: String,
    ) = withContext(NonCancellable) {
        val writerForTest = runStateWriterForTest
        if (writerForTest != null) {
            writerForTest(task, finishedAt, resultText, lastError, log)
        } else {
            AutoTask.updateRunState(task, finishedAt, resultText, lastError, log)
        }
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
