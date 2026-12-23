package io.legado.app.help.update

import android.os.Build
import androidx.annotation.Keep
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.Coroutine
import kotlinx.coroutines.CoroutineScope
import splitties.init.appCtx

@Keep
@Suppress("unused")
object AppUpdateGitHub : AppUpdate.AppUpdateInterface {

    override fun check(
        scope: CoroutineScope,
    ): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            val outcome = AppUpdateChecker.checkNow(
                currentVersionName = AppConst.appInfo.versionName,
                currentVersionCode = AppConst.appInfo.versionCode,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                appVariant = AppConst.appInfo.appVariant
            )
            when (outcome) {
                is UpdateCheckOutcome.Available -> outcome.candidate.toUpdateInfo()
                is UpdateCheckOutcome.Latest -> throw NoStackTraceException("已是最新版本")
                is UpdateCheckOutcome.Failed -> throw NoStackTraceException(
                    when (outcome.code) {
                        UpdateCheckCode.NO_COMPATIBLE_ABI ->
                            appCtx.getString(R.string.update_no_compatible_apk)
                        UpdateCheckCode.TIMEOUT ->
                            appCtx.getString(R.string.update_check_timeout)
                        else -> outcome.message
                    }
                )
            }
        }.timeout(10000)
    }
}

internal fun AppReleaseInfo.toUpdateInfo(isBeta: Boolean = false): AppUpdate.UpdateInfo {
    // Fork releases: use GitHub asset URLs directly. No CDN mirrors.
    return AppUpdate.UpdateInfo(
        tagName = versionName,
        updateLog = note,
        downloadUrl = downloadUrl,
        fileName = name,
        backupDownloadUrl = null,
        mirrorDownloadUrl = null,
        alternateMirrorDownloadUrl = null,
        size = size,
        createdAt = createdAt,
        isBeta = isBeta,
        versionCode = versionCode
    )
}
