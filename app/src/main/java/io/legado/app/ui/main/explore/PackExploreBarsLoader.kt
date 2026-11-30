package io.legado.app.ui.main.explore

import io.legado.app.help.pack.PackUiBarParse
import io.legado.pack.registry.PackUiEntry
import java.util.concurrent.atomic.AtomicLong

/**
 * 发现页扩展栏位加载器：快照变化时先同步撤下失效栏，再异步为仍有效的栏
 * 调用包命令取数（批一终局复核问题2）。
 *
 * 时序约束：
 * * [withdrawStale] 不 suspend、不调用包代码：卸载/停用/升级的栏在收到已
 *   发布快照的同一主线程回调里立即撤下，不等待任何其他栏的命令返回，
 *   多个慢栏也不会累计挡住旧栏的撤销；
 * * [loadAndRender] 只提交仍是最新代次的结果：旧刷新即使更晚完成，也不能
 *   把已撤下的栏重新写回；View 销毁由调用方取消协程，结果同样不会落回。
 *
 * 调用方须在主线程按通知顺序调用 [withdrawStale]，并在 View 生命周期协程
 * 里调用 [loadAndRender]。
 */
internal class PackExploreBarsLoader(
    private val loadEntries: suspend (PackUiEntry) -> PackUiBarParse,
    private val withdraw: (List<PackUiEntry>) -> Unit,
    private val render: (List<Pair<PackUiEntry, PackUiBarParse>>) -> Unit,
) {

    private val generation = AtomicLong(0L)
    private var rendered: List<PackUiEntry> = emptyList()

    /**
     * 同步撤下已渲染但不在 [currentBars] 中的栏，并作废进行中的旧刷新。
     * 返回本次刷新代次，供 [loadAndRender] 提交时校验。
     */
    fun withdrawStale(currentBars: List<PackUiEntry>): Long {
        val token = generation.incrementAndGet()
        val current = currentBars.toHashSet()
        val stale = rendered.filterNot { it in current }
        if (stale.isNotEmpty()) {
            withdraw(stale)
            rendered = rendered.filter { it in current }
        }
        return token
    }

    /**
     * 为 [currentBars] 取数并渲染；代次已被更新时丢弃结果并返回 false，
     * 由最新一次刷新负责渲染，绝不把旧列表写回。
     */
    suspend fun loadAndRender(currentBars: List<PackUiEntry>, token: Long): Boolean {
        val loaded = currentBars.map { bar -> bar to loadEntries(bar) }
        if (generation.get() != token) return false
        rendered = currentBars
        render(loaded)
        return true
    }

    /** View 销毁/重建时调用：作废进行中的刷新并清空已渲染记录。 */
    fun reset() {
        generation.incrementAndGet()
        rendered = emptyList()
    }
}