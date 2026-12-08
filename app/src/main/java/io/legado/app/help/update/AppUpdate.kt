package io.legado.app.help.update

import io.legado.app.help.coroutine.Coroutine
import kotlinx.coroutines.CoroutineScope

object AppUpdate {

    val gitHubUpdate: AppUpdateInterface by lazy {
        AppUpdateGitHub
    }

    fun checkBeta(scope: CoroutineScope): Coroutine<UpdateInfo> =
        AppUpdateGitHub.checkBeta(scope)

    data class UpdateInfo(
        val tagName: String,
        val updateLog: String,
        val downloadUrl: String,
        val fileName: String,
        val backupDownloadUrl: String? = null,
        val mirrorDownloadUrl: String? = null,
        val alternateMirrorDownloadUrl: String? = null,
        val size: Long = 0L,
        val createdAt: Long = 0L,
        val isBeta: Boolean = false,
        /**
         * 发布资产标注的 versionCode（可能为 0）。只用于展示/日志对照，
         * 安装边界决策以下载 APK 的实际 PackageInfo 为准。
         */
        val versionCode: Long = 0L
    )

    interface AppUpdateInterface {

        fun check(scope: CoroutineScope): Coroutine<UpdateInfo>

    }

}
