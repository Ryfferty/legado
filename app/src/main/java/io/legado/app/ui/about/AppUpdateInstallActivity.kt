package io.legado.app.ui.about

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import io.legado.app.R
import io.legado.app.lib.dialogs.alert
import io.legado.app.utils.IntentType
import io.legado.app.utils.openFileUri

/**
 * 安装器转发的可测试接缝：默认真实调用现有 [openFileUri]（同一 ACTION_VIEW +
 * content URI + 系统安装器形态），设备测试可替换为记录器以断言“确认/取消”边界。
 */
internal object AppUpdateInstallDispatcher {

    @Volatile
    internal var launcher: (Context, Uri, String?) -> Unit = { context, uri, fileName ->
        context.openFileUri(uri, IntentType.from(fileName))
    }

    fun launch(context: Context, uri: Uri, fileName: String?) {
        launcher(context, uri, fileName)
    }
}

/**
 * C4 同版/降级安装确认对话框宿主。
 *
 * 只承载确认 UI：比较结果与候选/当前 versionCode 由 DownloadService 在打开路径
 * 读取真实 PackageInfo 后经 extra 传入，本 Activity 不做二次比较、不做网络或磁盘
 * 扫描。取消/关闭绝不发安装 Intent；确认后经 [AppUpdateInstallDispatcher] 交系统
 * 安装器裁决（不引入自制 PackageInstaller、不绕过平台降级限制）。
 */
class AppUpdateInstallActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_APK_URI = "io.legado.app.extra.update.apkUri"
        private const val EXTRA_APK_FILE_NAME = "io.legado.app.extra.update.apkFileName"
        private const val EXTRA_DECISION = "io.legado.app.extra.update.decision"
        private const val EXTRA_CANDIDATE_VERSION_CODE =
            "io.legado.app.extra.update.candidateVersionCode"
        private const val EXTRA_CURRENT_VERSION_CODE =
            "io.legado.app.extra.update.currentVersionCode"

        private const val DECISION_SAME_VERSION = "sameVersion"
        private const val DECISION_DOWNGRADE = "downgrade"

        fun sameVersionIntent(
            context: Context,
            apkUri: Uri,
            fileName: String?,
            candidateVersionCode: Long,
            currentVersionCode: Long
        ): Intent {
            return intent(
                context,
                apkUri,
                fileName,
                DECISION_SAME_VERSION,
                candidateVersionCode,
                currentVersionCode
            )
        }

        fun downgradeIntent(
            context: Context,
            apkUri: Uri,
            fileName: String?,
            candidateVersionCode: Long,
            currentVersionCode: Long
        ): Intent {
            return intent(
                context,
                apkUri,
                fileName,
                DECISION_DOWNGRADE,
                candidateVersionCode,
                currentVersionCode
            )
        }

        private fun intent(
            context: Context,
            apkUri: Uri,
            fileName: String?,
            decision: String,
            candidateVersionCode: Long,
            currentVersionCode: Long
        ) = Intent(context, AppUpdateInstallActivity::class.java).apply {
            putExtra(EXTRA_APK_URI, apkUri.toString())
            putExtra(EXTRA_APK_FILE_NAME, fileName)
            putExtra(EXTRA_DECISION, decision)
            putExtra(EXTRA_CANDIDATE_VERSION_CODE, candidateVersionCode)
            putExtra(EXTRA_CURRENT_VERSION_CODE, currentVersionCode)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val apkUri = intent.getStringExtra(EXTRA_APK_URI)?.toUri()
        val decision = intent.getStringExtra(EXTRA_DECISION)
        val candidateVersionCode = intent.getLongExtra(EXTRA_CANDIDATE_VERSION_CODE, 0L)
        val currentVersionCode = intent.getLongExtra(EXTRA_CURRENT_VERSION_CODE, 0L)
        if (apkUri == null ||
            candidateVersionCode <= 0L ||
            currentVersionCode <= 0L ||
            !decision.isOneOf(DECISION_SAME_VERSION, DECISION_DOWNGRADE)
        ) {
            finish()
            return
        }
        showConfirmation(
            apkUri = apkUri,
            fileName = intent.getStringExtra(EXTRA_APK_FILE_NAME),
            sameVersion = decision == DECISION_SAME_VERSION,
            candidateVersionCode = candidateVersionCode,
            currentVersionCode = currentVersionCode
        )
    }

    private fun showConfirmation(
        apkUri: Uri,
        fileName: String?,
        sameVersion: Boolean,
        candidateVersionCode: Long,
        currentVersionCode: Long
    ) {
        alert(
            title = getString(
                if (sameVersion) {
                    R.string.app_update_same_version_title
                } else {
                    R.string.app_update_downgrade_title
                }
            ),
            message = if (sameVersion) {
                getString(R.string.app_update_same_version_message, candidateVersionCode)
            } else {
                getString(
                    R.string.app_update_downgrade_message,
                    candidateVersionCode,
                    currentVersionCode
                )
            },
            init = {
                positiveButton(R.string.app_update_install) {
                    AppUpdateInstallDispatcher.launch(
                        this@AppUpdateInstallActivity,
                        apkUri,
                        fileName
                    )
                    finish()
                }
                negativeButton(R.string.cancel) {
                    finish()
                }
                onCancelled {
                    finish()
                }
            }
        )
    }
}

private fun String?.isOneOf(vararg candidates: String): Boolean {
    return this != null && candidates.any { it == this }
}