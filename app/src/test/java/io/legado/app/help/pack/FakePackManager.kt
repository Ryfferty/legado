package io.legado.app.help.pack

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.UninstallReport
import java.io.InputStream

/**
 * Test double that mirrors the manager's epoch admission rules: an invocation
 * carrying an old [io.legado.pack.api.PackRef] is rejected instead of being
 * redirected to the current revision, with the same
 * [PackErrorCode.INVALID_REQUEST] diagnostic `DefaultPackManager.admit`
 * produces for a stale reference.
 */
class FakePackManager(initial: List<PackInfo> = emptyList()) : PackManager {

    val infos = LinkedHashMap<PackId, PackInfo>()
    val reports = LinkedHashMap<String, SelfTestReport>()
    val latestReports = LinkedHashMap<PackId, SelfTestReport>()

    var selfTestCount: Int = 0
        private set
    var lastInvocation: PackInvocation? = null
        private set
    var lastBlockingInvocation: PackInvocation? = null
        private set

    /** 无包快速路径断言用：list() 的实际访问次数。 */
    var listCalls: Int = 0
        private set

    var resultFactory: (PackInvocation) -> PackResult = { invocation ->
        PackResult.ok(invocation.expectedRef.id.value, "{\"ok\":true}", 1L)
    }

    private val importQueue = ArrayDeque<PackInfo>()

    init {
        initial.forEach { info ->
            infos[info.ref.id] = info
        }
    }

    fun add(info: PackInfo) {
        infos[info.ref.id] = info
    }

    fun putReport(report: SelfTestReport) {
        reports[report.packRef.id.value + ":" + report.runId] = report
        latestReports[report.packRef.id] = report
    }

    /** Queues the [PackInfo] the next [commitImport] returns, like a completed preview. */
    fun enqueueImport(info: PackInfo) {
        importQueue.addLast(info)
    }

    override suspend fun prepareImport(
        input: InputStream,
        hint: PackImportHint,
    ): ImportPreview = throw UnsupportedOperationException("not used in this test")

    override suspend fun validateImport(
        input: InputStream,
        hint: PackImportHint,
    ): PackValidationReport = throw UnsupportedOperationException("not used in this test")

    override suspend fun discardImport(previewToken: String) = Unit

    override suspend fun commitImport(
        previewToken: String,
        grant: PackGrant,
    ): PackInfo {
        val info = importQueue.removeFirstOrNull()
            ?: throw UnsupportedOperationException("no enqueued import for token '$previewToken'")
        infos[info.ref.id] = info
        return info
    }

    override suspend fun setEnabled(id: PackId, enabled: Boolean): PackResult {
        val current = infos[id] ?: return failure(PackErrorCode.PACK_NOT_FOUND, "missing pack")
        infos[id] = current.copy(
            state = if (enabled) PackState.ENABLED else PackState.DISABLED,
        )
        return PackResult.ok("set-enabled", null, 0L)
    }

    override suspend fun uninstall(id: PackId): UninstallReport {
        val existed = infos.remove(id) != null
        reports.keys.removeAll { it.startsWith(id.value + ":") }
        latestReports.remove(id)
        return UninstallReport(
            packId = id,
            registrationRevoked = existed,
            residualPaths = emptyList(),
            loadedCodeStillResident = false,
            needsRestart = false,
        )
    }

    override suspend fun invoke(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult = invokeBlocking(id, command, argJson, caller, timeoutMs, cancellation)

    override fun invokeBlocking(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult {
        val info = infos[id] ?: return failure(PackErrorCode.PACK_NOT_FOUND, "missing pack")
        info.state.admissionDiagnostic()?.let { return failure(it.code, it.message) }
        return PackResult.ok("direct", "{\"id\":\"${id.value}\"}", 1L)
    }

    override suspend fun invoke(invocation: PackInvocation): PackResult =
        invokeBlocking(invocation)

    override fun invokeBlocking(invocation: PackInvocation): PackResult {
        lastInvocation = invocation
        lastBlockingInvocation = invocation
        val info = infos[invocation.expectedRef.id]
            ?: return PackResult.failure(
                invocation.expectedRef.id.value,
                PackDiagnostic(
                    code = PackErrorCode.PACK_NOT_FOUND,
                    message = "missing pack",
                ),
                0L,
            )
        if (info.ref != invocation.expectedRef) {
            return PackResult.failure(
                invocation.expectedRef.id.value,
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "stale pack reference; entry belongs to another revision or epoch",
                ),
                0L,
            )
        }
        info.state.admissionDiagnostic()?.let {
            return PackResult.failure(invocation.expectedRef.id.value, it, 0L)
        }
        return resultFactory(invocation)
    }

    override suspend fun selfTest(id: PackId): SelfTestReport {
        selfTestCount++
        return latestReports[id] ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.PACK_NOT_FOUND,
                message = "no report",
            )
        )
    }

    override fun selfTestReport(id: PackId, runId: String?): SelfTestReport? =
        if (runId == null) {
            latestReports[id]
        } else {
            reports[id.value + ":" + runId]
        }

    override fun info(id: PackId): PackInfo? = infos[id]

    override fun list(): List<PackInfo> {
        listCalls++
        return infos.values.toList()
    }

    // Mirrors DefaultPackManager.admit: BROKEN packs are admitted so a
    // successful call can self-heal (markHealthy); only DISABLED and
    // NEEDS_RESTART are rejected before dispatch.
    private fun PackState.admissionDiagnostic(): PackDiagnostic? = when (this) {
        PackState.DISABLED -> PackDiagnostic(PackErrorCode.PACK_DISABLED, "disabled pack")
        PackState.NEEDS_RESTART -> PackDiagnostic(PackErrorCode.NEEDS_RESTART, "restart required")
        PackState.BROKEN, PackState.ENABLED -> null
    }

    private fun failure(code: PackErrorCode, message: String): PackResult =
        PackResult.failure(
            "fake",
            PackDiagnostic(code = code, message = message),
            0L,
        )
}

/**
 * 提交发布窗口注入器: [commitImport] 在被包裹的管理器完成提交（新安装身份
 * 已发布, `info()` 从此可读到新 ref）之后、宿主 [HostPackManager] 的写授权
 * 迁移之前触发 [onPublished] —— 正是批三终态复核指出的交错窗口。
 *
 * 回调在提交协程上同步执行, 不需要真实并发即可确定性复现“用户开关恰好
 * 落在发布与迁移之间”; 类型为挂起函数, 允许在回调内驱动下一次提交。
 * 不设置回调时行为与被包裹者完全一致。
 */
class PublicationWindowManager(
    private val delegate: PackManager,
) : PackManager by delegate {

    /** 设置后在下一次 commitImport 返回前（发布后、迁移前）触发; null 关闭。 */
    var onPublished: (suspend (PackInfo) -> Unit)? = null

    override suspend fun commitImport(previewToken: String, grant: PackGrant): PackInfo {
        val info = delegate.commitImport(previewToken, grant)
        onPublished?.invoke(info)
        return info
    }
}