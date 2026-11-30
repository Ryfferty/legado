package io.legado.app.ui.pack

import io.legado.app.help.pack.PackHost
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * 扩展包设备测试的状态清理夹具(只被 androidTest 使用, 不触碰生产码)。
 *
 * 设备测试在同一个 app 进程里顺序执行, 任何遗留的包目录都会让
 * [PackHost.mayHaveInstalledPacks] 继续把后续无关测试带进包管理器路径。
 * 2026-11-30 基线判别实证: 先跑批一 pack 设备测试 4 类(21 例全绿)后,
 * 设备遗留 `files/packs/uitest.tools`, 紧跟的存量 3 类 44 例挂 1
 * (`.zcode/批一-基线判别-2026-11-30.log` 污染链段)。
 *
 * 为什么逐个 id 调 uninstall, 而不是只卸载 `list()` 里的已注册包:
 * 导入确认对话框未确认/提交失败时, 管理器只丢弃预览对象, 暂存骨架
 * `packs/<id>/.staging/<token>/` 会按 TTL(1 小时)保留
 * (PackImporter.createStagingDir 建在 packDir 下; DefaultPackManager 的
 * PendingPreviewTtlMs = 1h, MaxPendingPreviews = 16)。这个 id 没有注册
 * 记录, `list()` 看不到它, 只按列表清理会把它留在 files/packs 里。
 * 而 DefaultPackManager.uninstall 对「无注册记录但目录存在」的 id 走
 * orphan 分支删除目录(DefaultPackManager.kt:740-792), 所以对本测试
 * 自己声明过的 id 无条件 uninstall 即可同时覆盖已装包与失败导入骨架,
 * 无需测试直接删产品目录。
 *
 * 只允许传入本测试类自己声明的 mock 包 id; 设备上手工安装的真实包不在
 * 此列。清理结果按零遗留契约校验: 残留路径、代码驻留都不允许, 让 teardown
 * 失败而不是悄悄把脏状态留给后续测试。
 */
internal object PackTestState {

    fun uninstall(vararg packIds: String) = runBlocking {
        packIds.forEach { value ->
            val packId = PackId.require(value)
            val report = PackHost.manager.uninstall(packId)
            // PACK_NOT_FOUND 表示该 id 既无注册记录也无目录: 本来就干净。
            val failure = report.failure
            check(failure == null || failure.code == PackErrorCode.PACK_NOT_FOUND) {
                "扩展包测试清理失败($value): ${failure?.code} ${failure?.message}"
            }
            check(report.residualPaths.isEmpty()) {
                "扩展包测试清理后仍残留($value): ${report.residualPaths}"
            }
            check(!report.loadedCodeStillResident && !report.needsRestart) {
                "扩展包测试清理后代码仍驻留($value): needsRestart=${report.needsRestart}"
            }
            // 最后以文件系统为准: uninstall 的成功报告不算数, 目录真的不在才算零遗留。
            check(!File(PackHost.packsRoot, value).exists()) {
                "扩展包测试清理后目录仍存在: files/packs/$value"
            }
            // 卸载必须与注册快照同一原子步撤下 UI 挂载(阅读菜单按钮/发现页栏/
            // 扩展页面); 若这里仍有条目, 说明卸载后的挂载会泄漏到后续测试的界面。
            val remainingMounts = PackHost.uiRegistry.snapshot().byPack(packId)
            check(remainingMounts.isEmpty()) {
                "扩展包测试清理后 UI 挂载未撤销($value): ${remainingMounts.map { it.id }}"
            }
        }
    }
}