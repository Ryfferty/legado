package io.legado.app.constant

import io.legado.app.help.update.AppVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BetaUpdateCompatibilityTest {

    private val betaSignature =
        "E2400519DF26F329EFC3FA1288DB46E8A23C6AEEB14B5378AD80CA9F8136C146"

    @Test
    fun betaSignatureReturnsBetaReleaseVariant() {
        // Single-keystore fork: any package with the beta signature → BETA_RELEASE.
        assertEquals(
            AppVariant.BETA_RELEASE,
            resolveBetaUpdateVariant("io.legado.ryz", listOf(betaSignature))
        )
    }

    @Test
    fun incompatibleSignaturesAndPackagesAreRejected() {
        assertNull(
            resolveBetaUpdateVariant("io.legado.ryz", listOf("different"))
        )
        assertNull(
            resolveBetaUpdateVariant("io.legado.ryz", listOf("differentSignatureHex"))
        )
        assertNull(resolveBetaUpdateVariant("io.legado.ryz", emptyList()))
        assertNull(
            resolveBetaUpdateVariant(
                "io.legado.ryz",
                listOf(betaSignature, betaSignature)
            )
        )
    }

    @Test
    fun betaSignatureMatchingIsCaseInsensitive() {
        assertEquals(
            AppVariant.BETA_RELEASE,
            resolveBetaUpdateVariant("io.legado.ryz", listOf(betaSignature.lowercase()))
        )
    }

    @Test
    fun forkCertificateDoesNotUnlockTheBetaChannel() {
        // 公开证书摘要（C6 旧件验签基准），非私钥材料；用于记录单 keystore fork
        // 无法通过 beta 签名的现状，避免把任意证书误判为 beta 通道。
        val forkCertificateSha256 =
            "5C2FFB306D3C636796A2919F20B34593573F62FB29C923E7895E527CCD6391EB"

        assertNull(
            resolveBetaUpdateVariant("io.legado.ryz", listOf(forkCertificateSha256))
        )
    }
}
