package io.legado.app.help.update

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkVersionPolicyTest {

    private val currentPackage = "io.legado.ryz"

    @Test
    fun higherCandidateInstallsDirectly() {
        assertEquals(
            ApkInstallAction.INSTALL,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 38_540L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_533L
            )
        )
    }

    @Test
    fun sameVersionRequiresReinstallConfirmation() {
        assertEquals(
            ApkInstallAction.CONFIRM_SAME_VERSION,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 38_540L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun lowerVersionRequiresDowngradeConfirmation() {
        assertEquals(
            ApkInstallAction.CONFIRM_DOWNGRADE,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 38_533L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun missingArchiveInfoIsRejected() {
        assertEquals(
            ApkInstallAction.REJECT_UNREADABLE_APK,
            decideApkInstallAction(
                candidate = null,
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun blankPackageNameOrMissingVersionCodeIsRejected() {
        assertEquals(
            ApkInstallAction.REJECT_UNREADABLE_APK,
            decideApkInstallAction(
                candidate = ApkVersionInfo("", 38_540L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
        assertEquals(
            ApkInstallAction.REJECT_UNREADABLE_APK,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 0L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
        assertEquals(
            ApkInstallAction.REJECT_UNREADABLE_APK,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, -1L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun foreignPackageIsRejectedEvenWithHigherVersionCode() {
        assertEquals(
            ApkInstallAction.REJECT_FOREIGN_PACKAGE,
            decideApkInstallAction(
                candidate = ApkVersionInfo("com.example.other", 99_999L),
                currentPackageName = currentPackage,
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun unknownInstalledVersionIsRejectedInsteadOfGuessing() {
        assertEquals(
            ApkInstallAction.REJECT_CURRENT_VERSION_UNKNOWN,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 38_540L),
                currentPackageName = currentPackage,
                currentVersionCode = 0L
            )
        )
        assertEquals(
            ApkInstallAction.REJECT_CURRENT_VERSION_UNKNOWN,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, 38_540L),
                currentPackageName = "",
                currentVersionCode = 38_540L
            )
        )
    }

    @Test
    fun longBoundaryComparisonStaysMonotonic() {
        assertEquals(
            ApkInstallAction.INSTALL,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, Long.MAX_VALUE),
                currentPackageName = currentPackage,
                currentVersionCode = Long.MAX_VALUE - 1
            )
        )
        assertEquals(
            ApkInstallAction.CONFIRM_SAME_VERSION,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, Long.MAX_VALUE),
                currentPackageName = currentPackage,
                currentVersionCode = Long.MAX_VALUE
            )
        )
        assertEquals(
            ApkInstallAction.CONFIRM_DOWNGRADE,
            decideApkInstallAction(
                candidate = ApkVersionInfo(currentPackage, Long.MAX_VALUE - 1),
                currentPackageName = currentPackage,
                currentVersionCode = Long.MAX_VALUE
            )
        )
    }
}