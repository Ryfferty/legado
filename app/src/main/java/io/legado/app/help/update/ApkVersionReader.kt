package io.legado.app.help.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.io.File

/**
 * 读取当前实装应用的 PackageManager 版本（C4 比较的“当前”侧）。
 *
 * 只读 PackageManager，不读 LocalConfig.versionCode：后者只记录已打开版本，
 * 不是可信的实装版本来源。
 */
internal fun PackageManager.readInstalledApkVersion(packageName: String): ApkVersionInfo? {
    return runCatching {
        val packageInfo = getPackageInfo(packageName, 0)
        ApkVersionInfo(packageName, packageInfo.longVersionCodeCompat())
    }.getOrNull()
}

/**
 * 读取已下载 APK 自身的 PackageInfo（C4 比较的“候选”侧）。
 *
 * DownloadManager 返回的是 content:// URI，PackageManager.getPackageArchiveInfo
 * 只接受文件路径，因此先有界复制到应用 cache 再读取；临时文件在 finally 删除，
 * 不做任何解包/安装动作。读取失败返回 null，由策略层拒绝并报错。
 */
internal fun readDownloadedApkVersion(context: Context, uri: Uri): ApkVersionInfo? {
    uri.path?.takeIf { uri.scheme == "file" }?.let { path ->
        return runCatching {
            context.packageManager.getPackageArchiveInfo(path, 0)?.toApkVersionInfo()
        }.getOrNull()
    }
    val tempFile = File(context.cacheDir, "app-update-inspect-${System.nanoTime()}.apk")
    return try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        context.packageManager.getPackageArchiveInfo(tempFile.absolutePath, 0)
            ?.toApkVersionInfo()
    } catch (_: Exception) {
        null
    } finally {
        tempFile.delete()
    }
}

private fun PackageInfo.toApkVersionInfo(): ApkVersionInfo? {
    val packageName = packageName ?: return null
    return ApkVersionInfo(packageName, longVersionCodeCompat())
}

@Suppress("DEPRECATION")
internal fun PackageInfo.longVersionCodeCompat(): Long {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        longVersionCode
    } else {
        versionCode.toLong()
    }
}