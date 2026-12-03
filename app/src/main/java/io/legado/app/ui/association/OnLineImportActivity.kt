package io.legado.app.ui.association

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.viewModels
import androidx.fragment.app.DialogFragment
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.databinding.ActivityTranslucenceBinding
import io.legado.app.lib.dialogs.alert
import io.legado.app.ui.autoTask.ImportAutoTaskDialog
import io.legado.app.ui.pack.PackManageActivity
import io.legado.app.ui.pack.packLanDevelopmentMessage
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding

/**
 * 网络一键导入
 * 格式: legado://import/{path}?src={url}
 */
class OnLineImportActivity :
    VMBaseActivity<ActivityTranslucenceBinding, OnLineImportViewModel>() {

    override val binding by viewBinding(ActivityTranslucenceBinding::inflate)
    override val viewModel by viewModels<OnLineImportViewModel>()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        viewModel.successLive.observe(this) {
            if (supportFragmentManager.fragments.any { fragment -> fragment is DialogFragment }) {
                return@observe
            }
            when (it.first) {
                "bookSource" -> showDialogFragment(
                    ImportBookSourceDialog(it.second, true)
                )
                "rssSource" -> showDialogFragment(
                    ImportRssSourceDialog(it.second, true)
                )
                "replaceRule" -> showDialogFragment(
                    ImportReplaceRuleDialog(it.second, true)
                )
                "highlightRule" -> showImportHighlightRuleDialog(it.second, true)
                "httpTts" -> showDialogFragment(
                    ImportHttpTtsDialog(it.second, true)
                )
                "theme" -> showDialogFragment(
                    ImportThemeDialog(it.second, true)
                )
                "txtRule" -> showDialogFragment(
                    ImportTxtTocRuleDialog(it.second, true)
                )
                "dictRule" -> showDialogFragment(
                    ImportDictRuleDialog(it.second, true)
                )
                "autoTask" -> showDialogFragment(
                    ImportAutoTaskDialog(it.second, true)
                )
                "bookshelf" -> {
                    startActivity(Intent(this, FileAssociationActivity::class.java)
                        .setAction(Intent.ACTION_VIEW).setData(Uri.parse(it.second)))
                    finish()
                }
                "readConfig" -> finallyDialog(getString(R.string.success), it.second)
            }
        }
        viewModel.readConfigLive.observe(this) {
            if (it != null) {
                confirmReadConfigImport()
            }
        }
        // 深链目标为明文 HTTP 或解析到私网/环回地址时，先由用户显式选择
        // 「局域网开发用途」，确认前不会发起任何下载请求；取消则结束本次
        // 深链导入。
        viewModel.lanConfirmationLive.observe(this) { confirmation ->
            if (confirmation == null) return@observe
            binding.rotateLoading.gone()
            alert(
                title = getString(R.string.pack_import_lan_title),
                message = packLanDevelopmentMessage(this, confirmation),
            ) {
                positiveButton(R.string.pack_import_lan_confirm) {
                    // 只确认当前展示的这一份目标: 若期间已被新的预检替换,
                    // 旧对话框不得替新目标启动下载。
                    if (viewModel.lanConfirmationLive.value === confirmation) {
                        binding.rotateLoading.visible()
                        viewModel.confirmLanDevelopmentDownload()
                    }
                }
                negativeButton(android.R.string.cancel) {
                    viewModel.cancelLanDevelopmentDownload()
                    finish()
                }
                onCancelled {
                    viewModel.cancelLanDevelopmentDownload()
                    finish()
                }
            }
        }
        viewModel.packImportLive.observe(this) { source ->
            binding.rotateLoading.gone()
            if (source == null) return@observe
            val uri = source.uri
            // 下载/读取只得到本地副本；确认与授权统一交给扩展包管理页的
            // 既有 prepareImport -> PackImportConfirmDialog 流程。下载副本
            // 的所有权随 extra 转交，由确认页在 prepare 结束后删除。
            try {
                startActivity<PackManageActivity> {
                    action = Intent.ACTION_VIEW
                    data = uri
                    if (source.downloadedCacheFile != null) {
                        putExtra(PackManageActivity.EXTRA_DELETE_DOWNLOADED_CACHE, true)
                    }
                    // 下载来源与原始字节摘要随 Intent 转交；确认页据此展示
                    // 初始/最终来源主机与下载字节 SHA-256（内容树摘要仍来自
                    // 预览的 contentSha256，两者口径不同、分栏展示）。
                    source.download?.let { download ->
                        putExtra(PackManageActivity.EXTRA_DOWNLOAD_SOURCE_URL, download.sourceUrl)
                        putExtra(PackManageActivity.EXTRA_DOWNLOAD_FINAL_URL, download.finalUrl)
                        putExtra(PackManageActivity.EXTRA_DOWNLOAD_SHA256, download.sha256)
                    }
                    // src 为 content:// 时把读授权续给确认页；下载得到的
                    // file:// 缓存副本不需要授权。
                    if (uri.isContentScheme()) {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        clipData = ClipData.newRawUri("pack", uri)
                    }
                }
            } catch (error: Exception) {
                // Intent 未发出: 接收页没有接手副本, 仍由本页回收。
                viewModel.onPackImportHandoffFailed(source)
                finallyDialog(
                    getString(R.string.error),
                    error.localizedMessage ?: getString(R.string.unknown_error),
                )
                return@observe
            }
            // 只有 startActivity 成功才视为交付完成; 此时才释放缓存副本的
            // 所有权, 避免接收页尚未读取时被本页误删。
            viewModel.onPackImportHandedOff(source)
            finish()
        }
        viewModel.errorLive.observe(this) {
            binding.rotateLoading.gone()
            finallyDialog(getString(R.string.error), it)
        }
        if (viewModel.intentHandled) return
        viewModel.intentHandled = true
        intent.data?.let {
            val url = it.getQueryParameter("src")
            if (url.isNullOrEmpty()) {
                finish()
                return
            }
            when (it.path) {
                "/bookSource" -> showDialogFragment(
                    ImportBookSourceDialog(url, true)
                )

                "/rssSource" -> showDialogFragment(
                    ImportRssSourceDialog(url, true)
                )

                "/replaceRule" -> showDialogFragment(
                    ImportReplaceRuleDialog(url, true)
                )
                "/textTocRule" -> showDialogFragment(
                    ImportTxtTocRuleDialog(url, true)
                )
                "/httpTTS" -> showDialogFragment(
                    ImportHttpTtsDialog(url, true)
                )
                "/dictRule" -> showDialogFragment(
                    ImportDictRuleDialog(url, true)
                )
                "/theme" -> showDialogFragment(
                    ImportThemeDialog(url, true)
                )
                "/autoTask" -> showDialogFragment(
                    ImportAutoTaskDialog(url, true)
                )
                "/pack" -> {
                    binding.rotateLoading.visible()
                    viewModel.importPack(url, it.getQueryParameter("sha256"))
                }
                "/auto" -> viewModel.determineType(url)
                "/readConfig" -> viewModel.getReadConfig(url)
                "/addToBookshelf" -> showDialogFragment(
                    AddToBookshelfDialog(url, true)
                )
                "/importonline" -> when (it.host) {
                    "booksource" -> showDialogFragment(
                        ImportBookSourceDialog(url, true)
                    )
                    "rsssource" -> showDialogFragment(
                        ImportRssSourceDialog(url, true)
                    )
                    "replace" -> showDialogFragment(
                        ImportReplaceRuleDialog(url, true)
                    )
                    else -> {
                        viewModel.determineType(url)
                    }
                }
                else -> viewModel.determineType(url)
            }
        }
    }

    private fun confirmReadConfigImport() {
        alert(
            titleResource = R.string.import_str,
            messageResource = R.string.confirm_read_config_import
        ) {
            yesButton {
                viewModel.importReadConfig()
            }
            noButton {
                viewModel.cancelReadConfigImport()
                finish()
            }
            onCancelled {
                viewModel.cancelReadConfigImport()
                finish()
            }
        }
    }

    private fun finallyDialog(title: String, msg: String) {
        alert(title, msg) {
            okButton()
            onDismiss {
                finish()
            }
        }
    }

}
