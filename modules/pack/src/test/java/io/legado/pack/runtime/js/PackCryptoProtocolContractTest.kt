package io.legado.pack.runtime.js

import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackCrypto
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackInstance
import io.legado.pack.primitives.PackCryptoImpl
import io.legado.pack.primitives.PackEpochGuard
import io.legado.pack.runtime.RuntimeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end JS protocol contract for `__packApi.cryptoDecipher`.
 *
 * Unlike [JsPackRuntimeProviderTest], which uses the canned crypto of
 * [RuntimeTestContext], this class mounts the real [PackCryptoImpl] (JCA) under
 * the real [ContextPrimitives] facade and drives it through a real Rhino
 * script, so the wiring `__packApi -> ContextPrimitives -> PackCryptoImpl ->
 * JCA` is exercised as a whole.
 *
 * Vector provenance: AES-CBC NoPadding is the NIST SP 800-38A F.2.1 vector
 * (key=2b7e151628aed2a6abf7158809cf4f3c, IV=000102...0f,
 * plaintext=6bc1bee22e409f96e93d7e117393172a,
 * ciphertext=7649abac8119b246cee98e9b12e9197d); other round trips use a runtime
 * javax.crypto.Cipher reference so a shared implementation bug cannot pass.
 */
class PackCryptoProtocolContractTest {

    private val provider = JsPackRuntimeProvider()

    // --- 1. cipher -> decipher round trip through real JCA -----------------

    @Test
    fun cryptoCipherThenDecipherRoundTripThroughRealJca() {
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (it + 16).toByte() }
        // NUL, invalid UTF-8 and high bytes: the bridge is byte-transparent.
        val plain = byteArrayOf(
            0x00, 0x01, 0x7f, 0x80.toByte(), 0xff.toByte(), 0xc3.toByte(), 0x28, 0x00, 0x41,
        )
        val plainB64 = b64(plain)
        val expectedEnc = b64(jca(Cipher.ENCRYPT_MODE, "AES/CBC/PKCS5Padding", "AES", key, iv, plain))
        val source = """
            globalThis.__packExports = { hello: function() {
                var spec = 'AES/CBC/PKCS5Padding';
                var key = '${b64(key)}';
                var iv = '${b64(iv)}';
                var plain = '$plainB64';
                var enc = __packApi.cryptoCipher(spec, key, iv, plain);
                var dec = __packApi.cryptoDecipher(spec, key, iv, enc);
                return [enc, dec, dec === plain];
            } };
        """
        withInstance(source) { instance, base ->
            assertEquals(
                "[\"$expectedEnc\",\"$plainB64\",true]",
                instance.invoke("hello", "null", base.call(60_000)),
            )
        }
    }

    // --- 2. fixed public ciphertext decrypts to fixed plaintext ------------

    @Test
    fun fixedNistCiphertextDecryptsToFixedPlaintext() {
        val key = parseHex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = parseHex("000102030405060708090a0b0c0d0e0f")
        val plainB64 = b64(parseHex("6bc1bee22e409f96e93d7e117393172a"))
        val cipherB64 = b64(parseHex("7649abac8119b246cee98e9b12e9197d"))
        val source = """
            globalThis.__packExports = { hello: function() {
                return __packApi.cryptoDecipher(
                    'AES/CBC/NoPadding',
                    '${b64(key)}',
                    '${b64(iv)}',
                    '$cipherB64');
            } };
        """
        withInstance(source) { instance, base ->
            assertEquals("\"$plainB64\"", instance.invoke("hello", "null", base.call()))
        }
    }

    // --- 3. IV position: null, undefined, fixed data position ----------------

    @Test
    fun ivNullUndefinedAndNonStringValuesFollowTheFixedFourPositions() {
        val key = ByteArray(16) { it.toByte() }
        val plain = "ecb-no-iv".toByteArray(Charsets.UTF_8)
        val plainB64 = b64(plain)
        val cipherB64 = b64(jca(Cipher.ENCRYPT_MODE, "AES/ECB/PKCS5Padding", "AES", key, null, plain))
        val keyB64 = b64(key)
        val source = """
            globalThis.__packExports = { hello: function(a) {
                var k = '$keyB64';
                var data = '$cipherB64';
                if (a === 'null') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, null, data);
                if (a === 'undefined') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, undefined, data);
                if (a === 'shifted') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, data);
                if (a === 'number') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, 123, data);
                if (a === 'object') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, {}, data);
                if (a === 'boolean') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', k, false, data);
                if (a === 'cipher-undefined') return __packApi.cryptoCipher('AES/ECB/PKCS5Padding', k, undefined, '$plainB64');
                return null;
            } };
        """
        withInstance(source) { instance, base ->
            // null and undefined are both "no IV"; the data position never shifts.
            assertEquals("\"$plainB64\"", instance.invoke("hello", "\"null\"", base.call()))
            assertEquals("\"$plainB64\"", instance.invoke("hello", "\"undefined\"", base.call()))
            // The old cryptoCipher undefined-IV behavior is retained under real crypto.
            assertEquals("\"$cipherB64\"", instance.invoke("hello", "\"cipher-undefined\"", base.call()))
            // Data moved to the third position and non-string third values fail.
            for (arg in listOf("shifted", "number", "object", "boolean")) {
                val failure = assertThrows(PackException::class.java) {
                    instance.invoke("hello", "\"$arg\"", base.call())
                }
                assertEquals("case $arg", PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
            }
        }
    }

    // --- 4. strict RFC 4648 padded Base64 ------------------------------------

    @Test
    fun invalidBase64IsRejectedInEveryPosition() {
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (it + 16).toByte() }
        val block = b64(ByteArray(16))
        val source = """
            globalThis.__packExports = { hello: function(a) {
                if (a === 'data-length') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', '${b64(key)}', null, 'abc');
                if (a === 'data-char') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', '${b64(key)}', null, 'YW${'$'}j');
                if (a === 'data-urlsafe') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', '${b64(key)}', null, '_-_=');
                if (a === 'data-space') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', '${b64(key)}', null, 'YW Jj');
                if (a === 'key-length') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', 'abc', null, '$block');
                if (a === 'padding-bits') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', 'ZR==', null, '$block');
                if (a === 'iv') return __packApi.cryptoDecipher('AES/CBC/PKCS5Padding', '${b64(key)}', 'abc', '$block');
                return null;
            } };
        """
        withInstance(source) { instance, base ->
            for (case in listOf(
                "data-length", "data-char", "data-urlsafe", "data-space",
                "key-length", "padding-bits", "iv",
            )) {
                val failure = assertThrows(PackException::class.java) {
                    instance.invoke("hello", "\"$case\"", base.call())
                }
                assertEquals("case $case", PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
            }
        }
    }

    // --- 5. undeclared CRYPTO capability wins over codec errors --------------

    @Test
    fun undeclaredCryptoCapabilityFailsBeforeAnyCodecWork() {
        val source = """
            globalThis.__packExports = { hello: function(a) {
                if (a === 'decipher') return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', 'bad', 'bad', 'bad');
                return __packApi.cryptoCipher('AES/ECB/PKCS5Padding', 'bad', null, 'bad');
            } };
        """
        withInstance(source, capabilities = emptySet()) { instance, base ->
            val decipher = assertThrows(PackException::class.java) {
                instance.invoke("hello", "\"decipher\"", base.call())
            }
            assertEquals(PackErrorCode.PERMISSION_DENIED, decipher.diagnostic.code)
            val cipher = assertThrows(PackException::class.java) {
                instance.invoke("hello", "\"cipher\"", base.call())
            }
            assertEquals(PackErrorCode.PERMISSION_DENIED, cipher.diagnostic.code)
        }
    }

    // --- 6. result bound -----------------------------------------------------

    /**
     * Pushing a real JCA encryption over the 1,048,576-character result bound:
     * a JS-built 1,048,576-char Base64 plaintext decodes to 786,432 bytes and
     * CBC/PKCS5 padding grows the ciphertext to 786,448 bytes, whose Base64 is
     * 1,048,600 characters, so the shared `boundedResult` guard must fail with
     * IMPORT_LIMIT_EXCEEDED.
     */
    @Test
    fun cipherResultOverJsonLimitFailsWithImportLimitExceeded() {
        val source = """
            globalThis.__packExports = { hello: function() {
                var data = new Array(1048577).join('A');
                return __packApi.cryptoCipher(
                    'AES/CBC/PKCS5Padding',
                    'AAECAwQFBgcICQoLDA0ODw==',
                    'EBESExQVFhcYGRobHB0eHw==',
                    data);
            } };
        """
        withInstance(source) { instance, base ->
            val failure = assertThrows(PackException::class.java) {
                instance.invoke("hello", "null", base.call(60_000))
            }
            assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
        }
    }

    /**
     * Decryption boundary with real JCA: NoPadding ciphertext of 786,432 bytes
     * is exactly 1,048,576 Base64 characters, which the bridge accepts both as
     * the fourth argument (length == limit is allowed) and as the returned
     * plaintext, so the exact bound round-trips without a false positive.
     */
    @Test
    fun decipherResultAtExactJsonLimitSucceeds() {
        val source = """
            globalThis.__packExports = { hello: function() {
                var spec = 'AES/CBC/NoPadding';
                var key = 'AAECAwQFBgcICQoLDA0ODw==';
                var iv = 'EBESExQVFhcYGRobHB0eHw==';
                var data = new Array(1048577).join('A');
                var enc = __packApi.cryptoCipher(spec, key, iv, data);
                var dec = __packApi.cryptoDecipher(spec, key, iv, enc);
                return [enc.length, dec.length, dec === data];
            } };
        """
        withInstance(source) { instance, base ->
            assertEquals(
                "[1048576,1048576,true]",
                instance.invoke("hello", "null", base.call(120_000)),
            )
        }
    }

    /**
     * Bridge result-bound mechanics for `cryptoDecipher` itself. A real JCA
     * decryption can never return more bytes than its ciphertext (and the
     * fourth argument is itself bounded to MAX_JSON_CHARS), so a real-JCA call
     * cannot reach the over-limit branch; the exact-limit test above covers the
     * real boundary. This delegating wrapper (real implementation for every
     * normal spec, one sentinel that returns 786,433 bytes) only proves the
     * `boundedResult` guard is applied to the cryptoDecipher bridge.
     */
    @Test
    fun decipherResultOverJsonLimitIsRejectedByTheBridge() {
        val real = PackCryptoImpl(PackEpochGuard { true })
        val inflated = object : PackCrypto by real {
            override fun decipher(spec: String, key: ByteArray, iv: ByteArray?, data: ByteArray): ByteArray =
                if (spec == "OVERSIZE") ByteArray(786_433) else real.decipher(spec, key, iv, data)
        }
        val source = """
            globalThis.__packExports = { hello: function() {
                return __packApi.cryptoDecipher('OVERSIZE', 'AAAA', null, 'AAAA');
            } };
        """
        withInstance(source, cryptoImpl = inflated) { instance, base ->
            val failure = assertThrows(PackException::class.java) {
                instance.invoke("hello", "null", base.call())
            }
            assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
        }
    }

    // --- 7. SandboxAbort cannot be swallowed by JS try/catch -----------------

    @Test
    fun sandboxAbortCannotBeSwallowedByJsTryCatch() {
        val source = """
            globalThis.__packExports = { hello: function(a) {
                var swallowed = false;
                try {
                    if (a === 'padding') {
                        __packApi.cryptoDecipher(
                            'AES/CBC/PKCS5Padding',
                            'AAECAwQFBgcICQoLDA0ODw==',
                            'EBESExQVFhcYGRobHB0eHw==',
                            'AAAAAAAAAAAAAAAAAAAAAA==');
                    } else {
                        __packApi.cryptoDecipher('AES/CBC/NoPadding', 'bad', 'bad', 'bad');
                    }
                } catch (e) {
                    swallowed = true;
                }
                return { swallowed: swallowed };
            } };
        """
        withInstance(source) { instance, base ->
            for (case in listOf("base64", "padding")) {
                val failure = assertThrows(PackException::class.java) {
                    instance.invoke("hello", "\"$case\"", base.call())
                }
                assertEquals("case $case", PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
            }
        }
    }

    // --- 8. no Java object leaks across the bridge ---------------------------

    @Test
    fun decipherResultIsAPlainJsStringWithoutJavaObjects() {
        val key = ByteArray(16) { it.toByte() }
        val plain = "plain-js-string".toByteArray(Charsets.UTF_8)
        val cipherB64 = b64(jca(Cipher.ENCRYPT_MODE, "AES/ECB/PKCS5Padding", "AES", key, null, plain))
        val source = """
            globalThis.__packExports = { hello: function() {
                var r = __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', '${b64(key)}', null, '$cipherB64');
                return [
                    typeof r,
                    typeof r.getClass,
                    r instanceof Object,
                    typeof __packApi.cryptoDecipher
                ];
            } };
        """
        withInstance(source) { instance, base ->
            assertEquals(
                "[\"string\",\"undefined\",false,\"function\"]",
                instance.invoke("hello", "null", base.call()),
            )
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun <T> withInstance(
        source: String,
        capabilities: Set<PackCapability> = setOf(PackCapability.CRYPTO),
        cryptoImpl: PackCrypto = PackCryptoImpl(PackEpochGuard { true }),
        block: (PackInstance, RuntimeTestContext) -> T,
    ): T {
        val base = RuntimeTestContext(source.trimIndent(), capabilities)
        // Real facade context: only the crypto primitive is overridden; the
        // facade itself is the production ContextPrimitives the provider builds.
        val context = object : PackContext by base {
            override val crypto: PackCrypto = cryptoImpl
        }
        val instance = provider.load(base.ref, base.manifest.components.single(), context, base.call())
        return try {
            block(instance, base)
        } finally {
            instance.close()
        }
    }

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

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun parseHex(text: String): ByteArray = HexFormat.of().parseHex(text)
}