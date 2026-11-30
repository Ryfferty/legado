package io.legado.app.ui.pack

import io.legado.app.help.pack.PackUiIconOutcome
import io.legado.app.help.pack.PackUiMounts
import io.legado.pack.api.PackInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * 管理列表行加载器：每次列表刷新递增“刷新代次”，图标解码（含显示前
 * 像素校验）在 IO 线程完成后只有最新代次允许提交。
 *
 * 竞争场景：包含已卸载包的旧列表仍在解码，卸载后的刷新先完成；旧任务
 * 即使更晚结束也不能把已卸载包/旧启停状态写回列表。RecyclerAdapter 的
 * Diff 代次只能约束 setItems 之后的顺序，识别不了“更晚到达的旧数据”，
 * 所以提交前的代次比较必须在加载器内完成。
 *
 * 调用方仍需按列表通知顺序串行调用 [load]（Activity 主线程的 LiveData
 * 观察器），并用协程取消尽早终止被取代的解码；代次用 [AtomicLong] 保证
 * 跨 IO 线程可见。
 */
internal class PackManageRowsLoader(
    private val decodeIcon: (PackInfo) -> PackUiIconOutcome = PackUiMounts::resolveIcon,
    private val publish: (List<PackManageRow>) -> Unit,
) {

    private val generation = AtomicLong(0L)

    suspend fun load(packs: List<PackInfo>) {
        val token = generation.incrementAndGet()
        val rows = withContext(Dispatchers.IO) {
            packs.map { info -> PackManageRow(info, decodeIcon(info)) }
        }
        // 提交前比较代次：旧解码晚于卸载刷新完成时直接丢弃，不覆盖新列表
        if (generation.get() == token) {
            publish(rows)
        }
    }
}