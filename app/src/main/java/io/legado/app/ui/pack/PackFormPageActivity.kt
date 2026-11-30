package io.legado.app.ui.pack

import android.os.Bundle
import android.text.InputType
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.databinding.PackActivityPageFormBinding
import io.legado.app.databinding.PackItemFormSwitchBinding
import io.legado.app.databinding.PackItemFormTextBinding
import io.legado.app.help.pack.PackUiFormParse
import io.legado.app.help.pack.PackUiFormField
import io.legado.app.help.pack.PackUiFormFieldType
import io.legado.app.help.pack.PackUiFormSchema
import io.legado.app.help.pack.PackUiMountObserver
import io.legado.app.help.pack.PackUiMounts
import io.legado.app.help.pack.parsePackUiFormSchema
import io.legado.app.utils.gone
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 扩展页面·表单模板: manifest 只声明 command, 字段表由包命令按
 * `{"action":"schema"}` 返回自描述 schema, 宿主渲染; 提交以
 * `{"action":"submit","values":{...}}` 调同一命令, 结果红牌/提示均以
 * toast 呈现, 不静默吞掉。
 *
 * 按访问构建——进入页面才发起 schema 调用; 冷进程恢复先等注册表恢复完成
 * 再判定缺失; 停用/卸载/升级经注册快照监听即时撤销(onResume 亦兜底),
 * 陈旧渲染 ref 不重定向到新注册。
 */
class PackFormPageActivity : BaseActivity<PackActivityPageFormBinding>() {

    override val binding by viewBinding(PackActivityPageFormBinding::inflate)

    /** 渲染时的挂载 PackRef 编码: 提交前校验仍是同一修订, 陈旧页面不重定向。 */
    private var mountRef: String? = null

    /** 挂载查询完成(含冷进程注册恢复)后才启用生命周期/监听校验。 */
    private var mountLookupDone = false
    private var schema: PackUiFormSchema? = null
    private var renderedFields: List<RenderedField> = emptyList()

    /** 注册快照即时撤销: 后台停用/卸载/升级不经过 onResume 也要撤下页面。 */
    private val mountsChangedListener = {
        if (mountLookupDone && mountRef != null &&
            mountRef?.let { PackUiMounts.resolveRenderedMount(it) } == null
        ) {
            finish()
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        mountRef = intent.getStringExtra(PackPagesActivity.EXTRA_MOUNT_REF)
        binding.tvSubmit.setOnClickListener { submit() }
        // 冷进程直接恢复顶层扩展页面时, 注册表要等首次 manager 访问才从
        // 磁盘恢复; 先等待仅元数据恢复完成再判断缺失, 避免把已安装且启用
        // 的页面误判为缺失关闭(PackUiMounts.awaitSnapshot 在 IO 线程触发恢复)
        lifecycleScope.launch {
            PackUiMounts.awaitSnapshot()
            mountLookupDone = true
            val entry = mountRef?.let { PackUiMounts.resolveRenderedMount(it) }
            val spec = entry?.spec as? PackUiSpec.Page
            if (isDestroyed || isFinishing) return@launch
            if (entry == null || spec == null) {
                finishMissing()
                return@launch
            }
            binding.titleBar.title = spec.title
            loadSchema(entry, spec)
        }
    }

    override fun onResume() {
        super.onResume()
        PackUiMountObserver.addListener(mountsChangedListener)
        // 卸载/升级即撤: 注册恢复完成后的渲染 ref 已不在当前快照(缺失或被
        // 新修订替换)时结束页面; 恢复完成前的判定由创建流程负责
        if (mountLookupDone && mountRef != null &&
            mountRef?.let { PackUiMounts.resolveRenderedMount(it) } == null
        ) {
            finish()
        }
    }

    override fun onPause() {
        PackUiMountObserver.removeListener(mountsChangedListener)
        super.onPause()
    }

    private fun findEntry(): PackUiEntry? {
        return mountRef?.let { PackUiMounts.resolveRenderedMount(it) }
    }

    private fun loadSchema(entry: PackUiEntry, spec: PackUiSpec.Page) {
        val command = spec.command ?: run {
            showError(getString(R.string.pack_page_form_without_command))
            return
        }
        binding.rotateLoading.visible()
        lifecycleScope.launch {
            val result = PackUiMounts.invokeHostCommand(
                entry, command, """{"action":"schema"}"""
            )
            binding.rotateLoading.gone()
            if (result.isError) {
                showError("[${result.code}] ${result.message ?: spec.title}")
                return@launch
            }
            when (val parsed = parsePackUiFormSchema(result.dataJson)) {
                is PackUiFormParse.Schema -> renderSchema(parsed.schema)
                is PackUiFormParse.Invalid -> showError(parsed.message)
            }
        }
    }

    private fun renderSchema(schema: PackUiFormSchema) {
        this.schema = schema
        binding.llFields.removeAllViews()
        renderedFields = schema.fields.map(::addField)
        binding.scrollView.visible()
        binding.tvSubmit.visible()
        binding.tvSubmit.text = schema.submitLabel ?: getString(R.string.pack_page_submit)
    }

    private fun addField(field: PackUiFormField): RenderedField {
        if (field.type == PackUiFormFieldType.SWITCH) {
            val fieldBinding = PackItemFormSwitchBinding.inflate(
                layoutInflater, binding.llFields, true
            )
            fieldBinding.tvLabel.text = field.label
            fieldBinding.switchField.isChecked = field.valueChecked
            return RenderedField(field, switchBinding = fieldBinding)
        }
        val fieldBinding = PackItemFormTextBinding.inflate(
            layoutInflater, binding.llFields, true
        )
        fieldBinding.tilField.hint = field.label
        fieldBinding.etField.setText(field.valueText)
        if (field.type == PackUiFormFieldType.NUMBER) {
            fieldBinding.etField.inputType =
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        return RenderedField(field, textBinding = fieldBinding)
    }

    private fun submit() {
        val entry = findEntry() ?: run {
            toastOnUi(R.string.pack_ui_mount_missing)
            return
        }
        val command = (entry.spec as? PackUiSpec.Page)?.command ?: return
        // 必填缺失时就地标错并返回, 不发起提交
        val values = buildValuesJson() ?: return
        val argJson = buildJsonObject {
            put("action", "submit")
            put("values", values)
        }.toString()
        binding.tvSubmit.isEnabled = false
        lifecycleScope.launch {
            val result = PackUiMounts.invokeHostCommand(entry, command, argJson)
            binding.tvSubmit.isEnabled = true
            PackUiMounts.resultToastText(result)?.let(::toastOnUi)
        }
    }

    /** 汇总当前字段值; 必填缺失时逐项就地标错并返回 null。 */
    private fun buildValuesJson(): JsonObject? {
        var valid = true
        val values = buildJsonObject {
            renderedFields.forEach { rendered ->
                val field = rendered.field
                val textBinding = rendered.textBinding
                if (textBinding != null) {
                    val text = textBinding.etField.text?.toString()?.trim().orEmpty()
                    if (field.required && text.isEmpty()) {
                        textBinding.tilField.error =
                            getString(R.string.pack_page_field_required, field.label)
                        valid = false
                    } else {
                        textBinding.tilField.error = null
                        put(field.name, text)
                    }
                } else {
                    put(field.name, rendered.switchBinding?.switchField?.isChecked == true)
                }
            }
        }
        return values.takeIf { valid }
    }

    /** 表单页加载失败的红牌: 停止加载态并展示诊断文本, 不留半成品表单。 */
    private fun showError(message: String) {
        binding.rotateLoading.gone()
        binding.scrollView.gone()
        binding.tvSubmit.gone()
        binding.tvError.text = message
        binding.tvError.visible()
    }

    private fun finishMissing() {
        toastOnUi(R.string.pack_ui_mount_missing)
        finish()
    }

    private data class RenderedField(
        val field: PackUiFormField,
        val textBinding: PackItemFormTextBinding? = null,
        val switchBinding: PackItemFormSwitchBinding? = null,
    )
}
