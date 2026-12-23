package io.legado.app.help.update

internal sealed class UpdateSelectionResult {
    data class Available(val release: AppReleaseInfo) : UpdateSelectionResult()
    data class NoCompatibleAbi(
        val newestVersionName: String,
        val newestVersionCode: Long
    ) : UpdateSelectionResult()
    object Latest : UpdateSelectionResult()
}

/**
 * Fork candidates are selected from stable published releases only:
 * valid APK asset + compatible ABI + strictly newer version.
 *
 * The [appVariant] parameter is kept for call compatibility and deliberately
 * does not filter fork candidates anymore: an asset such as
 * `app-app-release.apk` must stay selectable regardless of its inferred
 * legacy variant label. Stable filtering (draft/prerelease) happens while
 * parsing the GitHub release list, and [Asset.isValid] checks the asset
 * contentType/state/APK filename.
 */
internal fun selectUpdateRelease(
    releases: List<AppReleaseInfo>,
    appVariant: AppVariant,
    currentVersionName: String,
    supportedAbis: List<String>,
    currentVersionCode: Long = 0L
): AppReleaseInfo? {
    return (selectUpdateReleaseResult(
        releases = releases,
        appVariant = appVariant,
        currentVersionName = currentVersionName,
        supportedAbis = supportedAbis,
        currentVersionCode = currentVersionCode
    ) as? UpdateSelectionResult.Available)?.release
}

@Suppress("UNUSED_PARAMETER")
internal fun selectUpdateReleaseResult(
    releases: List<AppReleaseInfo>,
    appVariant: AppVariant,
    currentVersionName: String,
    supportedAbis: List<String>,
    currentVersionCode: Long = 0L
): UpdateSelectionResult {
    val validReleases = releases.filter { isRecognizableApkFileName(it.name) }
    val prefersArm = supportedAbis.firstOrNull()?.isArmAbi() == true
    val newerReleases = validReleases.filter {
        it.isNewerThan(currentVersionName, currentVersionCode)
    }
    val newerCompatible = newerReleases.filter {
        prefersArm || it.isUniversalPackage()
    }
    val useVersionCode = currentVersionCode > 0L && newerCompatible.any { it.versionCode > 0L }
    val comparableCandidates = if (useVersionCode) {
        newerCompatible.filter { it.versionCode > 0L }
    } else {
        newerCompatible
    }
    val latest = comparableCandidates.maxWithOrNull(versionComparator(useVersionCode))
    if (latest != null) {
        val sameVersion = comparableCandidates
            .filter {
                if (useVersionCode) {
                    it.versionCode == latest.versionCode
                } else {
                    compareReleaseVersions(it.versionName, latest.versionName) == 0
                }
            }
            .sortedByDescending { it.createdAt }
        val selected = if (prefersArm) {
            sameVersion.firstOrNull { !it.isUniversalPackage() } ?: sameVersion.firstOrNull()
        } else {
            sameVersion.firstOrNull { it.isUniversalPackage() }
        }
        if (selected != null) return UpdateSelectionResult.Available(selected)
    }
    if (newerReleases.isNotEmpty()) {
        val useVersionCodeForNewest =
            currentVersionCode > 0L && newerReleases.any { it.versionCode > 0L }
        val newest = newerReleases.maxWithOrNull(versionComparator(useVersionCodeForNewest))
            ?: newerReleases.first()
        return UpdateSelectionResult.NoCompatibleAbi(
            newestVersionName = newest.versionName,
            newestVersionCode = newest.versionCode
        )
    }
    return UpdateSelectionResult.Latest
}

private fun versionComparator(useVersionCode: Boolean): Comparator<AppReleaseInfo> {
    return Comparator { left, right ->
        val comparison = if (useVersionCode) {
            left.versionCode.compareTo(right.versionCode)
        } else {
            compareReleaseVersions(left.versionName, right.versionName)
        }
        comparison.takeIf { it != 0 }
            ?: left.createdAt.compareTo(right.createdAt)
    }
}

internal fun AppReleaseInfo.isNewerThan(
    currentVersionName: String,
    currentVersionCode: Long = 0L
): Boolean {
    return if (versionCode > 0L && currentVersionCode > 0L) {
        versionCode > currentVersionCode
    } else {
        compareReleaseVersions(versionName, currentVersionName) > 0
    }
}

internal fun compareReleaseVersions(left: String, right: String): Int {
    val leftParts = left.toVersionParts()
    val rightParts = right.toVersionParts()
    if (leftParts.isEmpty() || rightParts.isEmpty()) {
        return left.compareTo(right)
    }
    repeat(maxOf(leftParts.size, rightParts.size)) { index ->
        val comparison = leftParts.getOrElse(index) { 0L }
            .compareTo(rightParts.getOrElse(index) { 0L })
        if (comparison != 0) return comparison
    }
    return 0
}

private fun String.toVersionParts(): List<Long> {
    return comparableVersionPattern.find(this)?.value
        ?.let(::normalizeLegadoVersionName)
        ?.split('.')
        ?.mapNotNull { it.toLongOrNull() }
        .orEmpty()
}

private val comparableVersionPattern = Regex("""\d+(?:\.\d+)+""")

private fun String.isArmAbi(): Boolean {
    return equals("arm64-v8a", ignoreCase = true) ||
        equals("armeabi-v7a", ignoreCase = true)
}

private fun AppReleaseInfo.isUniversalPackage(): Boolean {
    return isUniversalPackageName(name)
}

internal fun isUniversalPackageName(fileName: String): Boolean {
    return fileName.contains("通用") ||
        fileName.contains("universal", ignoreCase = true) ||
        fileName.contains("_._")
}

internal fun resolveAppUpdateDownloadUrl(fileName: String, githubUrl: String): String {
    return if (fileName.contains("_._")) {
        githubUrl
    } else {
        "https://cdn.mgz.la/app/$fileName"
    }
}

internal fun resolveAppUpdateMirrorUrl(fileName: String, primaryUrl: String): String? {
    if (fileName.contains("_._")) return null
    return "https://cdn.gigu.edu.kg/app/$fileName".takeUnless { it == primaryUrl }
}

internal fun resolveAppUpdateAlternateMirrorUrl(
    fileName: String,
    primaryUrl: String,
    mirrorUrl: String?
): String? {
    if (fileName.contains("_._")) return null
    return "https://cdn.mgz.edu.kg/app/$fileName".takeUnless {
        it == primaryUrl || it == mirrorUrl
    }
}

internal fun resolveAppUpdateBackupUrl(primaryUrl: String, githubUrl: String): String? =
    githubUrl.takeUnless { it == primaryUrl }

internal fun isIgnoredAppUpdate(versionName: String, ignoredVersion: String?): Boolean =
    versionName == ignoredVersion
