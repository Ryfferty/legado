package io.legado.app.ui.pack

import io.legado.pack.api.PackUiKind
import io.legado.pack.registry.PackUiEntry
import io.legado.pack.registry.PackUiSnapshot
import java.util.concurrent.atomic.AtomicLong

/**
 * 扩展页面列表刷新（批一终局复核问题3）：每次通知递增刷新代次并取消旧
 * 任务；取到 IO 快照后还要同时通过代次与“快照仍是当前已发布版本”校验
 * 才允许提交。
 *
 * 竞争场景：旧刷新取得含已卸载包 A 的快照后暂停，新刷新取得卸载后的
 * 快照并先提交；旧任务随后恢复，若无代次/版本校验会把 A 行写回，且之后
 * 没有新通知使其消失。RecyclerAdapter 的 Diff 只约束 setItems 之后的
 * 顺序，识别不了“更晚到达的旧数据”，所以提交前校验必须在这里完成。
 */
internal class PackPagesListLoader(
    private val loadSnapshot: suspend () -> PackUiSnapshot,
    private val latestVersion: () -> Long,
    private val publish: (List<PackUiEntry>) -> Unit,
) {

    private val generation = AtomicLong(0L)

    /** 开始一次刷新：作废进行中的旧刷新并返回本次代次。 */
    fun beginRefresh(): Long = generation.incrementAndGet()

    /**
     * 取快照并提交；代次已被更新，或取得的快照版本已不是当前发布版本
     * （发布更新但通知尚未到达时）都丢弃结果并返回 false，不覆盖新列表。
     */
    suspend fun loadAndPublish(token: Long): Boolean {
        val snapshot = loadSnapshot()
        val entries = snapshot.byKind(PackUiKind.PAGE)
        if (generation.get() != token) return false
        if (latestVersion() != snapshot.version) return false
        publish(entries)
        return true
    }
}