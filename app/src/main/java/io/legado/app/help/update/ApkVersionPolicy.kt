package io.legado.app.help.update

/**
 * C4 升/等/降安装策略（纯 Kotlin，可在 JVM 单测直接验证）。
 *
 * 比较依据只允许是候选 APK 的 PackageManager PackageInfo（包名 + longVersionCode）
 * 与当前实装版本的 PackageManager 值；发布元数据（release tag / 资产文件名中的
 * vc）不得替代实际值。
 */
enum class ApkInstallAction {
    /** 候选高于当前：直接交系统安装器（现状不变）。 */
    INSTALL,

    /** 候选等于当前：确认对话框（相同版本重新安装）。 */
    CONFIRM_SAME_VERSION,

    /** 候选低于当前：确认对话框（降级安装，告知系统可能拒绝）。 */
    CONFIRM_DOWNGRADE,

    /** 候选 APK 无效、读取失败或缺少有效 versionCode。 */
    REJECT_UNREADABLE_APK,

    /** 当前实装版本无法读取（PackageManager 异常/无 code），不能安全比较。 */
    REJECT_CURRENT_VERSION_UNKNOWN,

    /** 候选包名与当前应用不一致。 */
    REJECT_FOREIGN_PACKAGE
}

data class ApkVersionInfo(
    val packageName: String,
    val versionCode: Long
)

internal fun decideApkInstallAction(
    candidate: ApkVersionInfo?,
    currentPackageName: String,
    currentVersionCode: Long
): ApkInstallAction {
    if (candidate == null ||
        candidate.packageName.isBlank() ||
        candidate.versionCode <= 0L
    ) {
        return ApkInstallAction.REJECT_UNREADABLE_APK
    }
    if (currentPackageName.isBlank() || currentVersionCode <= 0L) {
        return ApkInstallAction.REJECT_CURRENT_VERSION_UNKNOWN
    }
    if (candidate.packageName != currentPackageName) {
        return ApkInstallAction.REJECT_FOREIGN_PACKAGE
    }
    return when {
        candidate.versionCode > currentVersionCode -> ApkInstallAction.INSTALL
        candidate.versionCode == currentVersionCode -> ApkInstallAction.CONFIRM_SAME_VERSION
        else -> ApkInstallAction.CONFIRM_DOWNGRADE
    }
}