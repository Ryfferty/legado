package io.legado.pack.primitives

import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Contract tests for [PackCryptoImpl.decipher] (batch-7 addition).
 *
 * Vector provenance:
 * - AES-CBC and AES-CTR: NIST SP 800-38A, Appendix F.2.1 (CBC-AES128) and
 *   F.5.1 (CTR-AES128) published known-answer vectors.
 * - DES-ECB: public teaching vector key=133457799BBCDFF1,
 *   plaintext=0123456789ABCDEF, ciphertext=85E813540F0AB405 (widely published
 *   DES worked example).
 * - RC4: public 48-bit-key vector key=ASCII "Secret",
 *   plaintext=ASCII "Attack at dawn",
 *   ciphertext=45A01F645FC35B383552544B9BF5 (40-1024 bit key requirement of
 *   JCE ARCFOUR makes the classic 3-byte "Key" vector unusable).
 * - SM4: GB/T 32907-2016 standard vector
 *   key=plaintext=0123456789ABCDEFFEDCBA9876543210,
 *   ciphertext=681EDF34D206965E86B3E94F536E4246; only used when a real JCA
 *   provider implements SM4, otherwise both directions must fail explicitly.
 * - RSA: runtime KeyPairGenerator, semantic assertions only (PKCS#1 padding is
 *   randomized, so ciphertext bytes are never required to repeat).
 *
 * Every direction is asserted independently against a raw javax.crypto.Cipher
 * reference so a round trip through the same implementation cannot hide a
 * symmetric bug.
 */
class PackDecipherContractTest {

    private val crypto = PackCryptoImpl(PackEpochGuard { true })

    @Test
    fun aesCbcNoPaddingNistF21VectorBothDirectionsWithJcaCrossCheck() {
        val key = parseHex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = parseHex("000102030405060708090a0b0c0d0e0f")
        val plain = parseHex("6bc1bee22e409f96e93d7e117393172a")
        val cipher = parseHex("7649abac8119b246cee98e9b12e9197d")

        // Decryption direction: fixed ciphertext must yield the published plaintext.
        assertArrayEquals(plain, crypto.decipher("AES/CBC/NoPadding", key, iv, cipher))
        // Encryption direction on the same vector is asserted independently too.
        assertArrayEquals(cipher, crypto.cipher("AES/CBC/NoPadding", key, iv, plain))

        // Independent JCA reference: a bug shared by cipher+decipher cannot pass.
        assertArrayEquals(plain, jcaDecrypt("AES/CBC/NoPadding", "AES", key, iv, cipher))
        assertArrayEquals(cipher, jcaEncrypt("AES/CBC/NoPadding", "AES", key, iv, plain))
    }

    @Test
    fun aesCtrNoPaddingNistF51VectorBothDirectionsWithJcaCrossCheck() {
        val key = parseHex("2b7e151628aed2a6abf7158809cf4f3c")
        val counter = parseHex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val plain = parseHex("6bc1bee22e409f96e93d7e117393172a")
        val cipher = parseHex("874d6191b620e3261bef6864990db6ce")

        assertArrayEquals(plain, crypto.decipher("AES/CTR/NoPadding", key, counter, cipher))
        assertArrayEquals(cipher, crypto.cipher("AES/CTR/NoPadding", key, counter, plain))
        assertArrayEquals(plain, jcaDecrypt("AES/CTR/NoPadding", "AES", key, counter, cipher))
        assertArrayEquals(cipher, jcaEncrypt("AES/CTR/NoPadding", "AES", key, counter, plain))
    }

    @Test
    fun desEcbNoPaddingPublicVectorBothDirectionsWithJcaCrossCheck() {
        val key = parseHex("133457799bbcdff1")
        val plain = parseHex("0123456789abcdef")
        val cipher = parseHex("85e813540f0ab405")

        assertArrayEquals(plain, crypto.decipher("DES/ECB/NoPadding", key, null, cipher))
        assertArrayEquals(cipher, crypto.cipher("DES/ECB/NoPadding", key, null, plain))
        assertArrayEquals(plain, jcaDecrypt("DES/ECB/NoPadding", "DES", key, null, cipher))
        assertArrayEquals(cipher, jcaEncrypt("DES/ECB/NoPadding", "DES", key, null, plain))
    }

    @Test
    fun rc4PublicVectorBothDirectionsWithJcaCrossCheck() {
        val key = "Secret".toByteArray(Charsets.US_ASCII)
        val plain = "Attack at dawn".toByteArray(Charsets.US_ASCII)
        val cipher = parseHex("45a01f645fc35b383552544b9bf5")

        // Both directions are asserted independently on the public vector.
        assertArrayEquals(cipher, crypto.cipher("RC4", key, null, plain))
        assertArrayEquals(plain, crypto.decipher("RC4", key, null, cipher))
        assertArrayEquals(cipher, jcaEncrypt("ARCFOUR", "ARCFOUR", key, null, plain))
        assertArrayEquals(plain, jcaDecrypt("ARCFOUR", "ARCFOUR", key, null, cipher))
        // ARCFOUR is an RC4 alias accepted on both operations.
        assertArrayEquals(plain, crypto.decipher("ARCFOUR", key, null, cipher))
    }

    @Test
    fun aesPkcs5AndCtrDecryptionIsBinarySafe() {
        val key = ByteArray(16) { (it * 7 + 3).toByte() }
        val iv = ByteArray(16) { (it * 5 + 1).toByte() }
        // NUL bytes, invalid UTF-8 sequences, 0x7F, 0x80 and 0xFF must survive.
        val plain = byteArrayOf(
            0x00, 0x01, 0x7f, 0x80.toByte(), 0xff.toByte(), 0xc3.toByte(), 0x28,
            0x00, 0x00, 0x41, 0xfe.toByte(), 0x80.toByte(),
        )
        for (spec in listOf("AES/CBC/PKCS5Padding", "AES/CTR/NoPadding")) {
            val encrypted = crypto.cipher(spec, key, iv, plain)
            assertArrayEquals("round trip $spec", plain, crypto.decipher(spec, key, iv, encrypted))
            assertArrayEquals("JCA cross check $spec", plain, jcaDecrypt(spec, "AES", key, iv, encrypted))
        }
        // Empty input is an allowed boundary: no text decoding is involved.
        assertArrayEquals(
            ByteArray(0),
            crypto.decipher("AES/CBC/PKCS5Padding", key, iv, crypto.cipher("AES/CBC/PKCS5Padding", key, iv, ByteArray(0))),
        )
        assertArrayEquals(ByteArray(0), crypto.decipher("AES/CTR/NoPadding", key, iv, ByteArray(0)))
    }

    @Test
    fun tripleDesAliasesDecryptExactlyLikeDesede() {
        val key = ByteArray(24) { (it + 1).toByte() }
        val plain = "triple-des-alias".toByteArray(Charsets.UTF_8)
        // ECB is deterministic: the JCA reference ciphertext is the expected fixed output.
        val encrypted = jcaEncrypt("DESede/ECB/PKCS5Padding", "DESede", key, null, plain)
        assertArrayEquals(encrypted, crypto.cipher("3DES/ECB/PKCS5Padding", key, null, plain))
        for (spec in listOf(
            "DESEDE/ECB/PKCS5Padding",
            "DESede/ECB/PKCS5Padding",
            "3DES/ECB/PKCS5Padding",
            "TRIPLEDES/ECB/PKCS5Padding",
            "TRIPLE-DES/ECB/PKCS5Padding",
            "desede/ecb/pkcs5padding",
        )) {
            assertArrayEquals("alias $spec", plain, crypto.decipher(spec, key, null, encrypted))
        }
    }

    @Test
    fun rsaPublicEncryptPrivateDecryptAndReverseVerifyStyle() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val plain = "rsa payload \u00fc\u00f1\u00ee".toByteArray(Charsets.UTF_8)

        // Standard direction: public key encrypts, PKCS#8 private key decrypts.
        val encrypted = crypto.cipher("RSA/ECB/PKCS1Padding", pair.public.encoded, null, plain)
        assertArrayEquals(plain, crypto.decipher("RSA/ECB/PKCS1Padding", pair.private.encoded, null, encrypted))
        assertArrayEquals(plain, jcaRsaDecrypt(pair.private, encrypted))

        // Old cipher's private-key fallback stays usable: private-key encrypt,
        // X.509 public-key decipher (verify-style/reverse operation, documented).
        val reverse = crypto.cipher("RSA/ECB/PKCS1Padding", pair.private.encoded, null, plain)
        assertArrayEquals(plain, crypto.decipher("RSA/ECB/PKCS1Padding", pair.public.encoded, null, reverse))
        assertArrayEquals(plain, jcaRsaDecrypt(pair.public, reverse))

        // PKCS#1 padding is randomized: only semantic decryptability is asserted
        // for every fresh ciphertext, never byte equality between encryptions.
        val fresh = crypto.cipher("RSA/ECB/PKCS1Padding", pair.public.encoded, null, plain)
        assertArrayEquals(plain, crypto.decipher("RSA/ECB/PKCS1Padding", pair.private.encoded, null, fresh))
    }

    @Test
    fun digestAndHmacAliasesRemainUnchanged() {
        val abc = "abc".toByteArray(Charsets.US_ASCII)
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(sha256, hex(crypto.digest("SHA-256", abc)))
        assertEquals(sha256, hex(crypto.digest("SHA256", abc)))
        assertEquals(sha256, hex(crypto.digest("sha-256", abc)))
        assertEquals(sha256, hex(crypto.digest("sha_256", abc)))

        val key = "key".toByteArray(Charsets.US_ASCII)
        val fox = "The quick brown fox jumps over the lazy dog".toByteArray(Charsets.US_ASCII)
        val hmac = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8"
        assertEquals(hmac, hex(crypto.hmac("HmacSHA256", key, fox)))
        assertEquals(hmac, hex(crypto.hmac("HMACSHA256", key, fox)))
        assertEquals(hmac, hex(crypto.hmac("SHA256", key, fox)))
    }

    @Test
    fun sm4UsesRealProviderOrFailsExplicitlyInBothDirections() {
        val key = parseHex("0123456789abcdeffedcba9876543210")
        val plain = parseHex("0123456789abcdeffedcba9876543210")
        // GB/T 32907-2016 single-block SM4 known-answer vector.
        val expected = parseHex("681edf34d206965e86b3e94f536e4246")
        val available = runCatching { Cipher.getInstance("SM4/ECB/NoPadding") }.isSuccess
        if (available) {
            assertArrayEquals(expected, crypto.cipher("SM4/ECB/NoPadding", key, null, plain))
            assertArrayEquals(plain, crypto.decipher("SM4/ECB/NoPadding", key, null, expected))
            assertArrayEquals(plain, jcaDecrypt("SM4/ECB/NoPadding", "SM4", key, null, expected))
        } else {
            // No provider means both operations fail explicitly; a skipped test
            // must never be reported as "supported".
            val encryptFailure = assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.cipher") {
                crypto.cipher("SM4/CBC/PKCS5Padding", key, ByteArray(16), plain)
            }
            assertTrue(encryptFailure.diagnostic.message.contains("SM4"))
            assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.decipher") {
                crypto.decipher("SM4/CBC/PKCS5Padding", key, ByteArray(16), expected)
            }
        }
    }

    @Test
    fun decipherErrorTaxonomyIsExplicitPerContract() {
        val aesKey = parseHex("2b7e151628aed2a6abf7158809cf4f3c")
        val aesIv = parseHex("000102030405060708090a0b0c0d0e0f")
        val block = ByteArray(16)

        // Unknown algorithm / unknown transformation: CRYPTO_UNSUPPORTED.
        assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.decipher") {
            crypto.decipher("definitely-not-a-cipher", aesKey, aesIv, block)
        }
        assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.decipher") {
            crypto.decipher("AES/NOPE/NoPadding", aesKey, aesIv, block)
        }
        assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.decipher") {
            crypto.decipher("AES/ECB/NOSUCHPADDING", aesKey, null, block)
        }
        // The encryption path keeps its own path/alias mapping.
        assertDiagnostic(PackErrorCode.CRYPTO_UNSUPPORTED, "crypto.cipher") {
            crypto.cipher("definitely-not-a-cipher", aesKey, aesIv, block)
        }

        // Bad spec shapes: four segments, blank segments, empty/blank spec.
        for (spec in listOf("AES/CBC/NoPadding/EXTRA", "AES//NoPadding", "/CBC/NoPadding", "", "   ")) {
            assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
                crypto.decipher(spec, aesKey, aesIv, block)
            }
        }

        // RSA and RC4 forbid a non-null IV; an empty array is a provided IV too.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RSA/ECB/PKCS1Padding", aesKey, ByteArray(0), block)
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RSA/ECB/PKCS1Padding", aesKey, byteArrayOf(1), block)
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RC4", aesKey, ByteArray(0), block)
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("ARCFOUR", aesKey, byteArrayOf(1), block)
        }
        // RC4 also rejects a mode/padding part.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RC4/ECB", aesKey, null, block)
        }

        // CBC decryption never invents a random IV: null and empty IV are
        // both rejected as INVALID_REQUEST (JCA InvalidKeyException /
        // InvalidAlgorithmParameterException respectively).
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/CBC/NoPadding", aesKey, null, block)
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/CBC/NoPadding", aesKey, ByteArray(0), block)
        }

        // Empty or wrong-length keys.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/ECB/NoPadding", ByteArray(0), null, block)
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/ECB/NoPadding", ByteArray(7), null, block)
        }

        // NoPadding: ciphertext length must be a multiple of the block size.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/CBC/NoPadding", aesKey, aesIv, ByteArray(15))
        }
        // PKCS5: a final block of zero bytes is bad padding.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/CBC/PKCS5Padding", aesKey, aesIv, ByteArray(16))
        }

        // RSA: malformed DER and PEM text are INVALID_REQUEST, not INTERNAL.
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RSA/ECB/PKCS1Padding", byteArrayOf(1, 2, 3), null, ByteArray(256))
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher(
                "RSA/ECB/PKCS1Padding",
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----".toByteArray(Charsets.US_ASCII),
                null,
                ByteArray(256),
            )
        }
        assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("RSA/ECB/PKCS1Padding", ByteArray(0), null, ByteArray(256))
        }

        // Failure messages never echo key, IV or data material.
        val failure = assertDiagnostic(PackErrorCode.INVALID_REQUEST, "crypto.decipher") {
            crypto.decipher("AES/CBC/PKCS5Padding", aesKey, aesIv, ByteArray(16))
        }
        assertFalse(failure.diagnostic.message.contains(hex(aesKey)))
        assertFalse(failure.diagnostic.message.contains(hex(aesIv)))
        assertFalse(failure.diagnostic.message.contains("0000000000000000"))
    }

    @Test
    fun staleEpochDecipherKeepsOriginalCancelledType() {
        val active = AtomicBoolean(true)
        val guarded = PackCryptoImpl(PackEpochGuard { active.get() })
        val key = ByteArray(16)
        val iv = ByteArray(16)
        // Active epoch: the same zero-block input decrypts (16-byte block, NoPadding).
        assertEquals(16, guarded.decipher("AES/CBC/NoPadding", key, iv, ByteArray(16)).size)

        active.set(false)
        for (spec in listOf("AES/CBC/NoPadding", "not a spec")) {
            try {
                guarded.decipher(spec, key, iv, ByteArray(16))
                fail("expected PackCancelledException for $spec")
            } catch (e: Throwable) {
                // The epoch guard runs before spec parsing, so even a nonsense
                // spec keeps the original cancellation type (not INTERNAL and
                // not INVALID_REQUEST).
                assertTrue("unexpected type ${e.javaClass.name}", e is PackCancelledException)
                assertFalse(e is PackException)
            }
        }
    }

    // --- helpers -----------------------------------------------------------

    private fun assertDiagnostic(
        code: PackErrorCode,
        path: String,
        block: () -> Unit,
    ): PackException {
        val failure = try {
            block()
            fail("expected PackException with $code")
            throw AssertionError("unreachable")
        } catch (e: PackException) {
            e
        }
        assertEquals("code for ${failure.diagnostic.message}", code, failure.diagnostic.code)
        assertEquals("path for ${failure.diagnostic.message}", path, failure.diagnostic.path)
        return failure
    }

    private fun jcaEncrypt(
        transformation: String,
        keyAlgorithm: String,
        key: ByteArray,
        iv: ByteArray?,
        data: ByteArray,
    ): ByteArray = jca(Cipher.ENCRYPT_MODE, transformation, keyAlgorithm, key, iv, data)

    private fun jcaDecrypt(
        transformation: String,
        keyAlgorithm: String,
        key: ByteArray,
        iv: ByteArray?,
        data: ByteArray,
    ): ByteArray = jca(Cipher.DECRYPT_MODE, transformation, keyAlgorithm, key, iv, data)

    private fun jca(
        mode: Int,
        transformation: String,
        keyAlgorithm: String,
        key: ByteArray,
        iv: ByteArray?,
        data: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(transformation)
        val keySpec = SecretKeySpec(key, keyAlgorithm)
        if (iv != null) cipher.init(mode, keySpec, IvParameterSpec(iv)) else cipher.init(mode, keySpec)
        return cipher.doFinal(data)
    }

    private fun jcaRsaDecrypt(key: java.security.Key, data: ByteArray): ByteArray =
        Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.DECRYPT_MODE, key)
            doFinal(data)
        }

    private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

    private fun parseHex(text: String): ByteArray = HexFormat.of().parseHex(text)
}