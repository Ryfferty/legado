package io.legado.app.ui.pack

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.databinding.PackActivityManageBinding
import io.legado.app.help.pack.PackDownloadInfo
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.qrcode.QrCodeResult
import io.legado.app.ui.widget.dialog.TextDialog
import io.legado.app.utils.ACache
import io.legado.app.utils.getClipText
import io.legado.app.utils.gone
import io.legado.app.utils.launch
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.splitNotBlank
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.pack.api.PackInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 扩展包管理。
 *
 * 列表/导入/启停/升级确认/卸载残留报告/自检全部通过
 * PackHost.manager 在后台协程完成, 界面只订阅 LiveData:
 * * 文件导入: ContentResolver 输入流 -> prepareImport(仅校验暂存)
 *   -> 确认对话框 -> commitImport(发布元数据), 全程不执行包代码;
 * * 深链/分享/打开入口以 ACTION_VIEW + data 启动本页, 同样只走
 *   prepareImport 预览与确认对话框, 不绕过授权; 深链下载副本的所有权随
 *   Intent extra 转交, 在 prepare 结束后删除, 且只删下载器缓存目录内的文件;
 * * 页内网络/粘贴/扫码入口把文本交给 ViewModel, 经受限下载器或本地
 *   读取后汇入同一预览与确认对话框;
 * * 页内"仅验证导入"复用同一 prepare 校验, 只展示逐项报告; 返回前
 *   管理器已丢弃暂存, 不写安装记录、不注册任何能力;
 * * 页内"开发模式: 本地文件夹直载"把所选目录交给 ViewModel 打成临时
 *   ZIP, 再汇入同一预览/确认/授权管线; 临时 ZIP 预览后即删, 不记录
 *   目录 URI, 提交后与普通包完全同管线;
 * * 自检仅由用户显式触发, 报告与 runId 一并展示;
 * * 旋转/取消不泄漏 Activity(后台任务在 ViewModel 域)。
 */
class PackManageActivity :
    VMBaseActivity<PackActivityManageBinding, PackManageViewModel>(),
    PackManageAdapter.CallBack {

    override val binding by viewBinding(PackActivityManageBinding::inflate)
    override val viewModel by viewModels<PackManageViewModel>()
    private val adapter by lazy { PackManageAdapter(this, this) }

    /** 行加载（含图标解码）任务；新通知先取消旧任务。 */
    private var rowsLoadJob: Job? = null

    /** 图标解码按刷新代次提交，旧列表晚完成时不覆盖新列表（见加载器注释）。 */
    private val rowsLoader by lazy {
        PackManageRowsLoader(publish = { rows -> adapter.setItems(rows, adapter.diffItemCallBack) })
    }

    private val importDoc = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            viewModel.prepareImport(uri)
        }
    }

    /** 仅验证导入: 同一个文件选择器，结果只生成校验报告，不安装。 */
    private val validateDoc = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            viewModel.validateImport(uri)
        }
    }

    /**
     * 开发模式: 独立的目录选择 launcher, 不用 Activity 字段记"本次是文件
     * 还是目录", 旋转/重建不会丢状态。DIR 模式同时提供系统文件夹选择器
     * (content:// 树) 与应用内文件夹选择/手动输入(file:// 目录)。
     */
    private val importDevFolder = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            viewModel.prepareDevImport(uri)
        }
    }

    /** 网络导入的地址历史与书源导入分开存放。 */
    private val importRecordKey = "packImportRecordKey"

    /** 扫码结果与网络/粘贴入口共用同一条下载 -> 确认管线。 */
    private val qrResult = registerForActivityResult(QrCodeResult()) { text ->
        text?.let { viewModel.importFromText(it) }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.recyclerView.setEdgeEffectColor(primaryColor)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.llEmpty.gone()
        initLiveData()
        // 深链/分享/打开入口把文件 URI 放进 ACTION_VIEW；首次创建时交给
        // 既有 prepareImport，由确认对话框完成授权。旋转恢复时 ViewModel
        // 与对话框状态仍在，不重复导入。
        if (savedInstanceState == null) {
            handleImportIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleImportIntent(intent)
    }

    /** 只接受显式 ACTION_VIEW + data 的导入请求；普通打开管理页不带 data。 */
    private fun handleImportIntent(intent: Intent?) {
        if (intent == null) return
        val data = intent.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        // 深链下载入口把缓存副本的所有权随 extra 转交；只有该标记存在时
        // ViewModel 才会在 prepare 结束后清理，且清理前会再次校验文件确实
        // 位于下载器的 cacheDir/pack_import、文件名符合下载器生成规则。
        val deleteDownloadedCache =
            intent.getBooleanExtra(EXTRA_DELETE_DOWNLOADED_CACHE, false)
        // 下载来源与原始字节摘要同样随 extra 转交：确认页据此展示
        // 初始/最终来源主机与下载字节 SHA-256，与内容树摘要分栏核对。
        val download = downloadInfoFrom(intent)
        viewModel.prepareImport(data, deleteDownloadedCache, download)
        // 消费一次即清掉 data 与转交字段，避免任务级重建时把同一文件
        // 重复导入或把来源信息挂到下一次无关导入上。
        intent.data = null
        intent.removeExtra(EXTRA_DELETE_DOWNLOADED_CACHE)
        intent.removeExtra(EXTRA_DOWNLOAD_SOURCE_URL)
        intent.removeExtra(EXTRA_DOWNLOAD_FINAL_URL)
        intent.removeExtra(EXTRA_DOWNLOAD_SHA256)
    }

    private fun downloadInfoFrom(intent: Intent): PackDownloadInfo? {
        val sourceUrl = intent.getStringExtra(EXTRA_DOWNLOAD_SOURCE_URL) ?: return null
        val finalUrl = intent.getStringExtra(EXTRA_DOWNLOAD_FINAL_URL) ?: return null
        val sha256 = intent.getStringExtra(EXTRA_DOWNLOAD_SHA256) ?: return null
        return PackDownloadInfo(sourceUrl = sourceUrl, finalUrl = finalUrl, sha256 = sha256)
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.pack_manage, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_pack_import_local -> importDoc.launch {
                mode = HandleFileContract.FILE
                title = getString(R.string.pack_import_select_title)
                allowExtensions = arrayOf("zip", "pack", "js")
            }
            R.id.menu_pack_import_online -> showImportUrlDialog()
            R.id.menu_pack_import_paste -> importFromClipboard()
            R.id.menu_pack_import_qr -> qrResult.launch()
            R.id.menu_pack_validate_local -> validateDoc.launch {
                mode = HandleFileContract.FILE
                title = getString(R.string.pack_validate_select_title)
                allowExtensions = arrayOf("zip", "pack", "js")
            }
            // 开发模式: pack.json 须在所选目录根下; 目录内容由暂存器打包后
            // 走同一 prepareImport/确认/授权管线。
            R.id.menu_pack_import_dev_folder -> importDevFolder.launch {
                mode = HandleFileContract.DIR
                title = getString(R.string.pack_import_dev_folder_title)
            }
        }
        return super.onCompatOptionsItemSelected(item)
    }

    /**
     * 网络导入：输入 https 地址或扩展包深链，与粘贴/扫码共用
     * ViewModel 的受限下载 -> prepareImport -> 既有确认对话框链路。
     * 地址历史沿用书源在线导入的 ACache 弹窗模式，但使用独立 key。
     */
    @SuppressLint("InflateParams")
    private fun showImportUrlDialog() {
        val aCache = ACache.get(cacheDir = false)
        val cacheUrls: MutableList<String> = aCache
            .getAsString(importRecordKey)
            ?.splitNotBlank(",")
            ?.toMutableList() ?: mutableListOf()
        alert(titleResource = R.string.pack_import_online) {
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = getString(R.string.pack_import_url_hint)
                editView.setFilterValues(cacheUrls)
                editView.delCallBack = {
                    cacheUrls.remove(it)
                    aCache.put(importRecordKey, cacheUrls.joinToString(","))
                }
            }
            customView { alertBinding.root }
            okButton {
                val text = alertBinding.editView.text?.toString().orEmpty()
                if (text.isNotBlank() && !cacheUrls.contains(text)) {
                    cacheUrls.add(0, text)
                    aCache.put(importRecordKey, cacheUrls.joinToString(","))
                }
                viewModel.importFromText(text)
            }
            cancelButton()
        }
    }

    /** 粘贴导入：读剪贴板文本，与扫码/网络入口同一链路。 */
    private fun importFromClipboard() {
        val text = getClipText()
        if (text.isNullOrBlank()) {
            toastOnUi(R.string.pack_import_clipboard_empty)
            return
        }
        viewModel.importFromText(text)
    }

    override fun onResume() {
        super.onResume()
        adapter.upResumed(true)
        viewModel.refreshPacks()
    }

    override fun onPause() {
        adapter.upResumed(false)
        super.onPause()
    }

    private fun initLiveData() {
        viewModel.packsLiveData.observe(this) { packs ->
            upEmptyView(packs)
            // 图标文件解析与显示前尺寸校验(含图像解码)在 IO 线程完成,
            // 主线程只做行绑定; 未声明图标的行渲染结果与原版一致。
            // 每次通知先取消上一次加载；加载器内再按刷新代次校验，
            // 更早开始、更晚完成的旧解码不会覆盖卸载后的新列表。
            rowsLoadJob?.cancel()
            rowsLoadJob = lifecycleScope.launch {
                rowsLoader.load(packs)
            }
        }
        viewModel.importBusyLiveData.observe(this) { busy ->
            upProgressDialog(busy, R.string.pack_import_checking)
            if (busy) {
                binding.rotateLoading.visible()
            } else {
                binding.rotateLoading.gone()
            }
        }
        // 网络/粘贴/扫码入口命中明文 HTTP 或私网/环回目标时, 下载前必须由
        // 用户显式选择「局域网开发用途」; 确认前不发起任何下载请求。
        viewModel.lanConfirmationLive.observe(this) { confirmation ->
            if (confirmation == null) return@observe
            alert(
                title = getString(R.string.pack_import_lan_title),
                message = packLanDevelopmentMessage(this, confirmation),
            ) {
                positiveButton(R.string.pack_import_lan_confirm) {
                    // 只确认当前展示的这一份目标: 若期间已被新的预检替换,
                    // 旧对话框不得替新目标启动下载。
                    if (viewModel.lanConfirmationLive.value === confirmation) {
                        viewModel.confirmLanDevelopmentDownload()
                    }
                }
                negativeButton(android.R.string.cancel) {
                    viewModel.cancelLanDevelopmentDownload()
                }
                onCancelled {
                    viewModel.cancelLanDevelopmentDownload()
                }
            }
        }
        viewModel.importUiStateLiveData.observe(this) { state ->
            val current = supportFragmentManager.findFragmentByTag(IMPORT_DIALOG_TAG)
            when {
                state == null -> (current as? PackImportConfirmDialog)?.dismissAllowingStateLoss()
                current == null -> PackImportConfirmDialog()
                    .show(supportFragmentManager, IMPORT_DIALOG_TAG)
            }
        }
        viewModel.validateBusyLiveData.observe(this) { busy ->
            upProgressDialog(busy, R.string.pack_validate_running)
        }
        viewModel.validationReportEvent.observe(this) { event ->
            event?.getIfNotHandled()?.let { report ->
                showDialogFragment(
                    TextDialog(
                        getString(R.string.pack_validate_title),
                        PackTextFormat.validationReportText(this, report),
                    )
                )
            }
        }
        viewModel.writeToolsLiveData.observe(this) { state ->
            val current = supportFragmentManager.findFragmentByTag(WRITE_TOOLS_DIALOG_TAG)
            when {
                state == null -> (current as? PackWriteToolsDialog)?.dismissAllowingStateLoss()
                current == null -> PackWriteToolsDialog()
                    .show(supportFragmentManager, WRITE_TOOLS_DIALOG_TAG)
            }
        }
        viewModel.selfTestBusyLiveData.observe(this) { busy ->
            upProgressDialog(busy, R.string.pack_self_test_running)
        }
        viewModel.uninstallBusyLiveData.observe(this) { busy ->
            upProgressDialog(busy, R.string.pack_uninstall_running)
        }
        viewModel.messageEvent.observe(this) { event ->
            event?.getIfNotHandled()?.let {
                toastOnUi(it)
            }
        }
        viewModel.selfTestReportEvent.observe(this) { event ->
            event?.getIfNotHandled()?.let { report ->
                showDialogFragment(
                    TextDialog(
                        getString(R.string.pack_self_test_title),
                        PackTextFormat.selfTestReportText(this, report),
                    )
                )
            }
        }
        viewModel.uninstallReportEvent.observe(this) { event ->
            event?.getIfNotHandled()?.let { report ->
                showDialogFragment(
                    TextDialog(
                        getString(R.string.pack_uninstall_title),
                        PackTextFormat.uninstallReportText(this, report),
                    )
                )
            }
        }
    }

    /**
     * 空态可见性以本次数据为准。`setItems(list, diffCallback)` 在可见时是
     * 异步 Diff, 应用完成前 `adapter.isEmpty()` 仍是旧列表, 若此时用适配器
     * 状态判空会把 RecyclerView 永久置为 gone(导入成功后列表不显示)。
     */
    private fun upEmptyView(packs: List<PackInfo>) {
        if (packs.isEmpty()) {
            binding.llEmpty.visible()
            binding.recyclerView.gone()
        } else {
            binding.llEmpty.gone()
            binding.recyclerView.visible()
        }
    }

    private fun upProgressDialog(busy: Boolean, messageRes: Int) {
        val current = supportFragmentManager.findFragmentByTag(PROGRESS_DIALOG_TAG)
        if (busy) {
            if (current == null) {
                PackProgressDialog().apply {
                    arguments = Bundle().apply {
                        putInt("messageRes", messageRes)
                    }
                }.show(supportFragmentManager, PROGRESS_DIALOG_TAG)
            }
        } else {
            (current as? PackProgressDialog)?.dismissAllowingStateLoss()
        }
    }

    override fun enable(enable: Boolean, item: PackInfo) {
        viewModel.setEnabled(item.ref.id, enable)
    }

    override fun showDetail(item: PackInfo) {
        showDialogFragment(
            TextDialog(
                getString(R.string.pack_detail),
                PackTextFormat.manifestDetail(this, item),
            )
        )
    }

    override fun manageWriteTools(item: PackInfo) {
        viewModel.loadWriteTools(item.ref.id)
    }

    override fun runSelfTest(item: PackInfo) {
        viewModel.runSelfTest(item.ref.id)
    }

    override fun viewSelfTest(item: PackInfo) {
        viewModel.loadSelfTestReport(item.ref.id, null)
    }

    override fun uninstall(item: PackInfo) {
        alert(titleResource = R.string.pack_uninstall) {
            setMessage(
                getString(R.string.pack_uninstall_confirm, item.manifest.name)
            )
            okButton {
                viewModel.uninstall(item.ref.id)
            }
            noButton()
        }
    }

    companion object {
        /** 深链下载入口转交缓存副本时置位；确认页在 prepare 结束后删除该副本。 */
        const val EXTRA_DELETE_DOWNLOADED_CACHE = "packImportDeleteDownloadedCache"

        /** 深链下载入口转交的初始来源地址（重定向之前）。 */
        const val EXTRA_DOWNLOAD_SOURCE_URL = "packImportDownloadSourceUrl"

        /** 深链下载入口转交的最终地址（手动跟随重定向之后）。 */
        const val EXTRA_DOWNLOAD_FINAL_URL = "packImportDownloadFinalUrl"

        /** 深链下载入口转交的原始下载字节 SHA-256（不是内容树摘要）。 */
        const val EXTRA_DOWNLOAD_SHA256 = "packImportDownloadSha256"

        private const val IMPORT_DIALOG_TAG = "packImportConfirm"
        private const val WRITE_TOOLS_DIALOG_TAG = "packWriteTools"
        private const val PROGRESS_DIALOG_TAG = "packProgressDialog"
    }
}
