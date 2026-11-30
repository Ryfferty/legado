package io.legado.app.ui.pack

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import io.legado.app.R
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.databinding.PackItemPackBinding
import io.legado.app.help.pack.PackUiIconOutcome
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.ui.widget.popupActionMenu
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.gone
import io.legado.app.utils.visible
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackState

/** 管理列表行: 包信息 + 显示前完成校验的图标渲染结果。 */
data class PackManageRow(
    val info: PackInfo,
    val icon: PackUiIconOutcome,
)

class PackManageAdapter(context: Context, val callBack: CallBack) :
    RecyclerAdapter<PackManageRow, PackItemPackBinding>(context) {

    val diffItemCallBack = object : DiffUtil.ItemCallback<PackManageRow>() {

        override fun areItemsTheSame(oldItem: PackManageRow, newItem: PackManageRow): Boolean {
            return oldItem.info.ref.id == newItem.info.ref.id
        }

        override fun areContentsTheSame(oldItem: PackManageRow, newItem: PackManageRow): Boolean {
            return oldItem == newItem
        }
    }

    override fun getViewBinding(parent: ViewGroup): PackItemPackBinding {
        return PackItemPackBinding.inflate(inflater, parent, false)
    }

    override fun convert(
        holder: ItemViewHolder,
        binding: PackItemPackBinding,
        item: PackManageRow,
        payloads: MutableList<Any>,
    ) {
        binding.run {
            root.setBackgroundColor(ColorUtils.withAlpha(context.backgroundColor, 0.5f))
            tvName.text = item.info.manifest.name
            val stateText = PackTextFormat.stateText(context, item.info.state)
            val networkText = when (item.info.manifest.network) {
                is NetworkPolicy.Open -> context.getString(R.string.pack_network_open_short)
                is NetworkPolicy.Allowlist ->
                    context.getString(R.string.pack_network_allowlist_short)
                else -> ""
            }
            val statusLine = buildString {
                append(item.info.manifest.id.value)
                append(" · ").append(stateText)
                if (networkText.isNotEmpty()) {
                    append(" · ").append(networkText)
                }
            }
            // 图标: 显示前已通过像素尺寸校验的声明图标才渲染; 拒绝以
            // 状态行红牌文本呈现, 不静默降级; 未声明时图标位保持隐藏
            when (val icon = item.icon) {
                is PackUiIconOutcome.Ready -> {
                    ivPackIcon.visible()
                    ivPackIcon.setImageBitmap(icon.bitmap)
                    tvStatus.text = statusLine
                }

                is PackUiIconOutcome.Rejected -> {
                    ivPackIcon.gone()
                    tvStatus.text = statusLine + "\n" +
                        context.getString(R.string.pack_icon_invalid, icon.message)
                }

                PackUiIconOutcome.None -> {
                    ivPackIcon.gone()
                    tvStatus.text = statusLine
                }
            }
            if (item.info.state == PackState.BROKEN) {
                tvStatus.setTextColor(context.getColor(R.color.error))
            } else {
                tvStatus.setTextColor(context.getColor(R.color.secondaryText))
            }
            swtEnabled.isEnabled = true
            swtEnabled.isChecked = item.info.state == PackState.ENABLED
        }
    }

    override fun registerListener(holder: ItemViewHolder, binding: PackItemPackBinding) {
        binding.apply {
            root.setOnClickListener {
                getItem(holder.layoutPosition)?.let {
                    callBack.showDetail(it.info)
                }
            }
            swtEnabled.setOnUserCheckedChangeListener { isChecked ->
                getItem(holder.layoutPosition)?.let {
                    callBack.enable(isChecked, it.info)
                }
            }
            ivMenuMore.setOnClickListener {
                showMenu(ivMenuMore, holder.layoutPosition)
            }
        }
    }

    private fun showMenu(view: View, position: Int) {
        val row = getItem(position) ?: return
        val item = row.info
        val hasWriteTools = item.manifest.mcpTools.any { it.isWrite }
        popupActionMenu(context) {
            item(context.getString(R.string.pack_detail), "detail")
            item(context.getString(R.string.pack_write_tools_menu), "writeTools", hasWriteTools)
            item(context.getString(R.string.pack_run_self_test), "selfTest")
            item(context.getString(R.string.pack_view_self_test), "viewSelfTest")
            danger("uninstall")
            item(context.getString(R.string.pack_uninstall), "uninstall")
        }.show(view) { action ->
            when (action) {
                "detail" -> callBack.showDetail(item)
                "writeTools" -> callBack.manageWriteTools(item)
                "selfTest" -> callBack.runSelfTest(item)
                "viewSelfTest" -> callBack.viewSelfTest(item)
                "uninstall" -> callBack.uninstall(item)
            }
        }
    }

    interface CallBack {

        fun enable(enable: Boolean, item: PackInfo)

        fun showDetail(item: PackInfo)

        fun manageWriteTools(item: PackInfo)

        fun runSelfTest(item: PackInfo)

        fun viewSelfTest(item: PackInfo)

        fun uninstall(item: PackInfo)
    }
}
