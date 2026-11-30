package io.legado.app.ui.pack

import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.databinding.PackActivityPagesBinding
import io.legado.app.databinding.PackItemPageBinding
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackUiMountObserver
import io.legado.app.help.pack.PackUiMounts
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.gone
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 扩展页面列表: 只读 UI 注册表快照里声明了 ui.pages 的已启用包才会出现。
 *
 * 按访问构建——进入与注册快照变化时从快照重建列表(仅元数据, 不执行包代码),
 * 停用/卸载的包随注册快照原子消失; 未安装任何扩展包时空态提示, 无包时入口
 * 列表为空。行点击携带渲染时 PackRef 编码, 陈旧行不重定向到新注册。
 */
class PackPagesActivity : BaseActivity<PackActivityPagesBinding>() {

    override val binding by viewBinding(PackActivityPagesBinding::inflate)
    private val adapter by lazy { PageAdapter(this) }

    /** 列表刷新任务；新通知先取消旧任务，加载器内再按代次/快照版本决定是否提交。 */
    private var reloadJob: Job? = null

    private val pagesLoader by lazy {
        PackPagesListLoader(
            loadSnapshot = { PackUiMounts.awaitSnapshot() },
            latestVersion = { PackUiMounts.snapshot().version },
            publish = ::applyPageEntries,
        )
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.recyclerView.setEdgeEffectColor(primaryColor)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.llEmpty.gone()
    }

    /** 注册快照即时刷新: 停用/卸载不经过 onResume 也要撤下列表条目。 */
    private val mountsChangedListener = { reloadPages() }

    override fun onResume() {
        super.onResume()
        PackUiMountObserver.addListener(mountsChangedListener)
        reloadPages()
    }

    override fun onPause() {
        PackUiMountObserver.removeListener(mountsChangedListener)
        super.onPause()
    }

    /**
     * 快照驱动重建: 卸载/停用后当前快照中声明的页面即撤下对应条目。
     * 每次通知先取消旧刷新；更早开始、更晚完成的旧快照不能覆盖新列表
     * （代次与快照版本校验在 [PackPagesListLoader] 内完成）。
     */
    private fun reloadPages() {
        val token = pagesLoader.beginRefresh()
        reloadJob?.cancel()
        reloadJob = lifecycleScope.launch {
            pagesLoader.loadAndPublish(token)
        }
    }

    private fun applyPageEntries(entries: List<PackUiEntry>) {
        adapter.setItems(entries.map(::toRow))
        if (entries.isEmpty()) {
            binding.llEmpty.visible()
            binding.recyclerView.gone()
        } else {
            binding.llEmpty.gone()
            binding.recyclerView.visible()
        }
    }

    private fun toRow(entry: PackUiEntry): PageRow {
        val spec = entry.spec as PackUiSpec.Page
        val packName = PackHost.manager.info(entry.ref.id)?.manifest?.name
            ?: entry.ref.id.value
        return PageRow(
            // 渲染时保存 PackRef 编码: 点击时校验仍是同一修订, 陈旧行不重定向
            mountRef = PackUiMounts.encodeMountRef(entry),
            packIdValue = entry.ref.id.value,
            spec = spec,
            packName = packName,
        )
    }

    private data class PageRow(
        val mountRef: String,
        val packIdValue: String,
        val spec: PackUiSpec.Page,
        val packName: String,
    )

    private inner class PageAdapter(context: Context) :
        RecyclerAdapter<PageRow, PackItemPageBinding>(context) {

        override fun getViewBinding(parent: ViewGroup): PackItemPageBinding {
            return PackItemPageBinding.inflate(inflater, parent, false)
        }

        override fun convert(
            holder: ItemViewHolder,
            binding: PackItemPageBinding,
            item: PageRow,
            payloads: MutableList<Any>,
        ) {
            binding.run {
                root.setBackgroundColor(ColorUtils.withAlpha(context.backgroundColor, 0.5f))
                tvName.text = item.spec.title
                val kindText = if (item.spec.path != null) {
                    context.getString(R.string.pack_page_kind_web)
                } else {
                    context.getString(R.string.pack_page_kind_form)
                }
                tvStatus.text = "${item.packName} · ${item.packIdValue} · $kindText"
            }
        }

        override fun registerListener(holder: ItemViewHolder, binding: PackItemPageBinding) {
            binding.root.setOnClickListener {
                getItem(holder.layoutPosition)?.let { row ->
                    open(this@PackPagesActivity, row.mountRef)
                }
            }
        }
    }

    companion object {

        const val EXTRA_MOUNT_REF = "mountRef"

        /**
         * 按渲染时的 PackRef 编码打开扩展页面: 模板由 manifest 声明决定——
         * `command` 走宿主表单渲染, `path` 走包内 WebView 页。编码中的挂载
         * 已不在当前快照或 ref 已变化(升级/卸载重装)时红牌提示,
         * 不重定向到新注册的同 id 条目。
         */
        fun open(context: Context, mountRef: String) {
            val entry = PackUiMounts.resolveRenderedMount(mountRef)
            val spec = entry?.spec as? PackUiSpec.Page
            if (entry == null || spec == null) {
                context.toastOnUi(R.string.pack_ui_mount_missing)
                return
            }
            when {
                spec.command != null -> context.startActivity<PackFormPageActivity> {
                    putExtra(EXTRA_MOUNT_REF, mountRef)
                }

                spec.path != null -> context.startActivity<PackWebPageActivity> {
                    putExtra(EXTRA_MOUNT_REF, mountRef)
                }

                else -> context.toastOnUi(R.string.pack_ui_mount_missing)
            }
        }

        /**
         * 发现页栏条目的目标页面挂载编码: 以渲染栏时的 PackRef 校验目标页面
         * 仍属同一注册修订(同包同 ref), 解析成功返回挂载编码, 点击时经
         * [open] 的 resolveRenderedMount 再校验一次; 页面缺失或包已升级/
         * 重装(ref 变化)返回 null, 由调用方红牌提示, 不重定向到新注册。
         */
        fun barTargetMountRef(barEntry: PackUiEntry, pageId: String): String? {
            val entry = PackUiMounts.findMount(barEntry.ref.id.value, pageId)
                ?.takeIf { it.ref == barEntry.ref }
            val spec = entry?.spec as? PackUiSpec.Page
            if (entry == null || spec == null) return null
            return PackUiMounts.encodeMountRef(entry)
        }
    }
}
