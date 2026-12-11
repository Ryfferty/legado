package io.legado.pack.runtime.js

import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.NoSuchAlgorithmException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.NoSuchPaddingException
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Device full-chain test for `__packApi.cryptoCipher` / `__packApi.cryptoDecipher`
 * (batch-7 plan §4.2 "Android JS 全链").
 *
 * Every test imports a minimal CRYPTO JS demo pack (manifest + main.js built
 * here in test-private bytes) through the real [DefaultPackManager] into a
 * private pack root, invokes it on the pack worker, and the demo script calls
 * only the public `__packApi` facade. The manager builds a real
 * `PackCryptoImpl` (javax.crypto/JCA) into the runtime context, so the chain
 * under test is
 * `manager -> JsPackRuntimeProvider -> __packApi -> ContextPrimitives -> PackCryptoImpl -> real JCA`.
 * No canned "return the arguments" crypto stands in for the real codec.
 *
 * Vector provenance: the fixed AES-128/CBC/NoPadding vector is NIST SP 800-38A
 * F.2.1 (key 2b7e151628aed2a6abf7158809cf4f3c,
 * IV 000102030405060708090a0b0c0d0e0f,
 * plaintext 6bc1bee22e409f96e93d7e117393172a,
 * ciphertext 7649abac8119b246cee98e9b12e9197d). Round trips and provider probes
 * are cross-checked against a test-side `javax.crypto.Cipher` reference so a
 * shared implementation bug cannot pass, and the Android provider supply for
 * SM4/DES/DESede/RC4 is asserted in whichever direction the platform really
 * provides (supported => real round trip; missing => typed CRYPTO_UNSUPPORTED).
 *
 * Only this test's private root under the instrumentation target's filesDir is
 * written; every test deletes it in a finally block and asserts the removal.
 */
@RunWith(AndroidJUnit4::class)
class PackCryptoProtocolDeviceTest {

    @Test(timeout = 120_000)
    fun fixedNistCiphertextDecryptsToFixedPlaintextThroughManagerChain() {
        withHarness { harness ->
            val id = install(harness.manager, DEMO_ID, demoManifest(DEMO_ID), DEMO_JS)
            val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
            val iv = hex("000102030405060708090a0b0c0d0e0f")
            val plain = hex("6bc1bee22e409f96e93d7e117393172a")
            val ciphertext = hex("7649abac8119b246cee98e9b12e9197d")
            val result = call(
                harness.manager, id, "decipher",
                arg(
                    "spec" to "AES/CBC/NoPadding",
                    "key" to b64(key),
                    "iv" to b64(iv),
                    "data" to b64(ciphertext),
                ),
            )
            assertEquals(
                "NIST SP 800-38A F.2.1 fixed ciphertext must decrypt to the fixed plaintext",
                "\"${b64(plain)}\"",
                assertOk("NIST fixed vector", result),
            )
        }
    }

    @Test(timeout = 120_000)
    fun cryptoCipherThenDecipherRoundTripThroughRealJcaOnDevice() {
        withHarness { harness ->
            val id = install(harness.manager, DEMO_ID, demoManifest(DEMO_ID), DEMO_JS)
            val key = ByteArray(16) { it.toByte() }
            val iv = ByteArray(16) { (it + 16).toByte() }
            // NUL, invalid UTF-8 and high bytes: the bridge is byte-transparent.
            val plain = byteArrayOf(
                0x00, 0x01, 0x7f, 0x80.toByte(), 0xff.toByte(), 0xc3.toByte(), 0x28, 0x00, 0x41,
            )
            val expected = b64(jca(Cipher.ENCRYPT_MODE, "AES/CBC/PKCS5Padding", "AES", key, iv, plain))
            val result = call(
                harness.manager, id, "roundtrip",
                arg(
                    "spec" to "AES/CBC/PKCS5Padding",
                    "key" to b64(key),
                    "iv" to b64(iv),
                    "data" to b64(plain),
                ),
            )
            assertEquals(
                "cipher output must equal the independent JCA reference and decipher must restore the binary plaintext",
                "[\"$expected\",\"${b64(plain)}\",true]",
                assertOk("cipher->decipher round trip", result),
            )
        }
    }

    @Test(timeout = 120_000)
    fun undeclaredCryptoCapabilityIsRejectedBeforeAnyCodecWork() {
        withHarness { harness ->
            val id = install(
                harness.manager, NO_CRYPTO_ID,
                noCryptoManifest(NO_CRYPTO_ID), NO_CRYPTO_JS,
            )
            // Deliberately invalid Base64 everywhere: PERMISSION_DENIED must win
            // before any Base64/spec work, on both crypto directions.
            val decipher = call(harness.manager, id, "decipher", "{}")
            assertCode("undeclared decipher", PackErrorCode.PERMISSION_DENIED, decipher)
            val cipher = call(harness.manager, id, "cipher", "{}")
            assertCode("undeclared cipher", PackErrorCode.PERMISSION_DENIED, cipher)
        }
    }

    @Test(timeout = 180_000)
    fun ivNullUndefinedAndStrictBase64AreEnforcedAcrossTheBridge() {
        withHarness { harness ->
            val id = install(harness.manager, DEMO_ID, demoManifest(DEMO_ID), DEMO_JS)
            val key = ByteArray(16) { it.toByte() }
            val keyB64 = b64(key)
            val plain = "ecb-no-iv".toByteArray(Charsets.UTF_8)
            val plainB64 = b64(plain)
            val cipherB64 = b64(jca(Cipher.ENCRYPT_MODE, "AES/ECB/PKCS5Padding", "AES", key, null, plain))

            fun ivCase(variant: String, spec: String, data: String): PackResult = call(
                harness.manager, id, "iv-case",
                arg("variant" to variant, "spec" to spec, "key" to keyB64, "iv" to null, "data" to data),
            )

            // null and undefined are both "no IV"; the data position never shifts.
            assertEquals(
                "explicit null IV must decrypt with the data in the fourth position",
                "\"$plainB64\"",
                assertOk("null IV", ivCase("null", "AES/ECB/PKCS5Padding", cipherB64)),
            )
            assertEquals(
                "explicit undefined IV must decrypt with the data in the fourth position",
                "\"$plainB64\"",
                assertOk("undefined IV", ivCase("undefined", "AES/ECB/PKCS5Padding", cipherB64)),
            )
            // The old cryptoCipher undefined-IV behavior is retained under real crypto.
            val oldCipher = ivCase("cipher-undefined", "AES/ECB/PKCS5Padding", plainB64)
            assertEquals(
                "cryptoCipher must treat an explicit undefined IV as absent, as before",
                "\"$cipherB64\"",
                assertOk("cipher undefined IV", oldCipher),
            )
            // A data string moved into the third position, and non-string thirds, fail.
            for (variant in listOf("shifted", "number", "object")) {
                assertCode(
                    "third-position $variant",
                    PackErrorCode.INVALID_REQUEST,
                    ivCase(variant, "AES/ECB/PKCS5Padding", cipherB64),
                )
            }

            val block = b64(ByteArray(16))
            val invalidBase64 = listOf(
                Triple("data-length", "AES/ECB/PKCS5Padding", "abc"),
                Triple("data-char", "AES/ECB/PKCS5Padding", "YW\$j"),
                Triple("data-urlsafe", "AES/ECB/PKCS5Padding", "_-_="),
                Triple("data-space", "AES/ECB/PKCS5Padding", "YW Jj"),
                Triple("padding-bits", "AES/ECB/PKCS5Padding", "ZR=="),
                Triple("iv-length", "AES/CBC/PKCS5Padding", block),
            )
            for ((case, spec, data) in invalidBase64) {
                val iv = if (case == "iv-length") "abc" else null
                val result = call(
                    harness.manager, id, "decipher",
                    arg("spec" to spec, "key" to keyB64, "iv" to iv, "data" to data),
                )
                assertCode("bad Base64 $case", PackErrorCode.INVALID_REQUEST, result)
            }
            // A malformed Base64 key is rejected before any cipher work.
            val badKey = call(
                harness.manager, id, "decipher",
                arg("spec" to "AES/ECB/PKCS5Padding", "key" to "abc", "iv" to null, "data" to block),
            )
            assertCode("bad Base64 key", PackErrorCode.INVALID_REQUEST, badKey)
        }
    }

    /**
     * Android provider differences, measured instead of assumed: for SM4, DES,
     * a 3DES alias and RC4 the test first attempts the same transformation with
     * its own `javax.crypto.Cipher`. When the platform lacks it, the pack must
     * fail with the typed CRYPTO_UNSUPPORTED path; when the platform provides
     * it, the pack must execute a real cipher->decipher round trip. Outcomes
     * are written to logcat under [TAG] and collected from the device after
     * the run.
     */
    @Test(timeout = 180_000)
    fun androidProviderSupportForSm4DesDesedeAndRc4IsFaithful() {
        withHarness { harness ->
            val id = install(harness.manager, DEMO_ID, demoManifest(DEMO_ID), DEMO_JS)
            Log.i(TAG, "JCA providers: " + java.security.Security.getProviders().joinToString(", ") { it.name })
            val probes = listOf(
                ProviderProbe(
                    name = "SM4",
                    spec = "SM4/ECB/PKCS5Padding",
                    transformation = "SM4/ECB/PKCS5PADDING",
                    keyAlgorithm = "SM4",
                    key = hex("0123456789abcdeffedcba9876543210"),
                    iv = null,
                    plain = "SM4 provider probe".toByteArray(Charsets.UTF_8),
                ),
                ProviderProbe(
                    name = "DES",
                    spec = "DES/ECB/NoPadding",
                    transformation = "DES/ECB/NOPADDING",
                    keyAlgorithm = "DES",
                    key = hex("133457799bbcdff1"),
                    iv = null,
                    plain = hex("0123456789abcdef"),
                ),
                ProviderProbe(
                    name = "3DES(TRIPLE-DES alias)",
                    spec = "TRIPLE-DES/ECB/NoPadding",
                    transformation = "DESede/ECB/NOPADDING",
                    keyAlgorithm = "DESede",
                    key = hex("0123456789abcdeffedcba98765432100011223344556677"),
                    iv = null,
                    plain = hex("0123456789abcdef"),
                ),
                ProviderProbe(
                    name = "RC4",
                    spec = "RC4",
                    transformation = "ARCFOUR",
                    keyAlgorithm = "ARCFOUR",
                    key = "Secret".toByteArray(Charsets.UTF_8),
                    iv = null,
                    plain = "Attack at dawn".toByteArray(Charsets.UTF_8),
                ),
            )
            for (probe in probes) {
                val reference = referenceOutcome(probe)
                val result = call(
                    harness.manager, id, "probe",
                    arg(
                        "spec" to probe.spec,
                        "key" to b64(probe.key),
                        "iv" to probe.iv?.let(::b64),
                        "data" to b64(probe.plain),
                    ),
                )
                when (reference) {
                    is ReferenceOutcome.Missing -> {
                        assertCode("${probe.name} unsupported", PackErrorCode.CRYPTO_UNSUPPORTED, result)
                        Log.i(
                            TAG,
                            "PROVIDER-DIFF ${probe.name}: platform JCA lacks '${probe.transformation}' " +
                                "(${reference.reason}); pack -> CRYPTO_UNSUPPORTED",
                        )
                    }

                    is ReferenceOutcome.Available -> {
                        assertEquals(
                            "${probe.name}: platform JCA provides the transformation, " +
                                "so the pack must round-trip (${result.message})",
                            "true",
                            assertOk("${probe.name} round trip", result),
                        )
                        Log.i(
                            TAG,
                            "PROVIDER-DIFF ${probe.name}: served by '${reference.provider}'; " +
                                "pack cipher->decipher roundtrip=true",
                        )
                    }
                }
            }
        }
    }

    // --- harness -----------------------------------------------------------

    private class Harness(
        val root: File,
        private val registry: PackRegistry,
        val manager: DefaultPackManager,
    ) : AutoCloseable {
        override fun close() {
            runCatching { manager.close() }
            runCatching { registry.close() }
            // The pack store stages code revisions as read-only directories
            // (owner r-x, files r--), so a plain deleteRecursively() cannot
            // unlink the staged files. Restore owner write on this private
            // root first; it only contains this test's own bytes.
            root.walkTopDown().forEach { runCatching { it.setWritable(true) } }
            root.deleteRecursively()
        }
    }

    private class DeviceEnvironment(
        override val packsRoot: File,
        override val platform: PackPlatform,
    ) : PackHostEnvironment {
        override val frameworkPackLibVersion: PackLibVersion = PackLibVersion(1, 0, 0)
        override val defaultNativeLoadMode: NativeLoadMode = NativeLoadMode.FILE
        private val js = JsPackRuntimeProvider()
        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? =
            if (kind == ComponentKind.JS) js else null
    }

    private fun withHarness(block: (Harness) -> Unit) {
        val harness = newHarness()
        var completed = false
        try {
            block(harness)
            completed = true
        } finally {
            harness.close()
            if (completed) {
                assertFalse(
                    "the test-private pack root must be removed after the test: ${harness.root}",
                    harness.root.exists(),
                )
            }
        }
    }

    private fun newHarness(): Harness {
        val root = File(
            InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
            "pack-crypto-device-${UUID.randomUUID()}",
        ).also { check(it.mkdirs()) }
        val platform = PackPlatform(
            Build.VERSION.SDK_INT,
            Build.SUPPORTED_ABIS.mapNotNull(NativeAbi::parse).toSet(),
            Os.sysconf(OsConstants._SC_PAGESIZE).toInt(),
        )
        val registry = PackRegistry()
        return Harness(root, registry, DefaultPackManager(DeviceEnvironment(root, platform), registry))
    }

    private fun install(
        manager: DefaultPackManager,
        id: String,
        manifest: String,
        js: String,
    ): PackId = runBlocking {
        val zip = zipOf(
            mapOf(
                "pack.json" to manifest.toByteArray(Charsets.UTF_8),
                "main.js" to js.toByteArray(Charsets.UTF_8),
            ),
        )
        val preview = manager.prepareImport(
            ByteArrayInputStream(zip),
            PackImportHint(fileName = "$id.zip"),
        )
        manager.commitImport(preview.token, PackGrant(permissionHash = preview.permissionHash))
        PackId.require(id)
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun call(
        manager: DefaultPackManager,
        id: PackId,
        command: String,
        argJson: String,
    ): PackResult = manager.invokeBlocking(id, command, argJson, PackCaller.Host)

    private fun assertOk(what: String, result: PackResult): String {
        assertEquals("$what failed: ${result.message}", PackCallStatus.OK, result.status)
        return requireNotNull(result.dataJson) { "$what produced no dataJson" }
    }

    private fun assertCode(what: String, expected: PackErrorCode, result: PackResult) {
        assertNotEquals(
            "$what unexpectedly succeeded with ${result.dataJson}",
            PackCallStatus.OK,
            result.status,
        )
        assertEquals("$what returned the wrong code (${result.message})", expected, result.error?.code)
    }

    // --- JCA reference and vectors -----------------------------------------

    private class ProviderProbe(
        val name: String,
        val spec: String,
        val transformation: String,
        val keyAlgorithm: String,
        val key: ByteArray,
        val iv: ByteArray?,
        val plain: ByteArray,
    )

    private sealed class ReferenceOutcome {
        class Available(val provider: String) : ReferenceOutcome()
        class Missing(val reason: String) : ReferenceOutcome()
    }

    /**
     * Attempts the exact transformation with the test process's own JCA stack.
     * Only NoSuchAlgorithmException/NoSuchPaddingException mean "the platform
     * provider does not supply this"; any other failure would be a fixture bug.
     */
    private fun referenceOutcome(probe: ProviderProbe): ReferenceOutcome = try {
        val cipher = Cipher.getInstance(probe.transformation)
        val keySpec = SecretKeySpec(probe.key, probe.keyAlgorithm)
        if (probe.iv != null) {
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(probe.iv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, keySpec)
        }
        cipher.doFinal(probe.plain)
        ReferenceOutcome.Available(cipher.provider?.name ?: "unknown")
    } catch (e: NoSuchAlgorithmException) {
        ReferenceOutcome.Missing("NoSuchAlgorithmException: ${e.message}")
    } catch (e: NoSuchPaddingException) {
        ReferenceOutcome.Missing("NoSuchPaddingException: ${e.message}")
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

    private fun arg(vararg fields: Pair<String, String?>): String =
        fields.joinToString(",", "{", "}") { (name, value) ->
            "\"$name\":" + if (value == null) "null" else "\"$value\""
        }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { index ->
            text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

    private companion object {
        const val TAG = "PackCryptoDeviceTest"

        const val DEMO_ID = "crypto-device-demo"
        const val NO_CRYPTO_ID = "crypto-device-no-capability"

        /** Minimal CRYPTO demo pack: only the public `__packApi` surface. */
        val DEMO_JS = """
            // Minimal CRYPTO JS demo pack for the batch-7 device full-chain test.
            // The four positions of cryptoDecipher(spec, keyBase64, ivBase64,
            // dataBase64) are fixed: null/undefined IV never shifts data.
            globalThis.__packExports = {
                decipher: function (arg) {
                    return __packApi.cryptoDecipher(arg.spec, arg.key, arg.iv, arg.data);
                },
                roundtrip: function (arg) {
                    var enc = __packApi.cryptoCipher(arg.spec, arg.key, arg.iv, arg.data);
                    var dec = __packApi.cryptoDecipher(arg.spec, arg.key, arg.iv, enc);
                    return [enc, dec, dec === arg.data];
                },
                "iv-case": function (arg) {
                    if (arg.variant === "null") return __packApi.cryptoDecipher(arg.spec, arg.key, null, arg.data);
                    if (arg.variant === "undefined") return __packApi.cryptoDecipher(arg.spec, arg.key, undefined, arg.data);
                    if (arg.variant === "shifted") return __packApi.cryptoDecipher(arg.spec, arg.key, arg.data);
                    if (arg.variant === "number") return __packApi.cryptoDecipher(arg.spec, arg.key, 123, arg.data);
                    if (arg.variant === "object") return __packApi.cryptoDecipher(arg.spec, arg.key, {}, arg.data);
                    if (arg.variant === "cipher-undefined") return __packApi.cryptoCipher(arg.spec, arg.key, undefined, arg.data);
                    throw new Error("unknown iv-case variant");
                },
                probe: function (arg) {
                    var enc = __packApi.cryptoCipher(arg.spec, arg.key, arg.iv, arg.data);
                    var dec = __packApi.cryptoDecipher(arg.spec, arg.key, arg.iv, enc);
                    return dec === arg.data;
                }
            };
        """.trimIndent()

        /** Same demo shape without the CRYPTO capability declaration. */
        val NO_CRYPTO_JS = """
            globalThis.__packExports = {
                cipher: function () {
                    return __packApi.cryptoCipher('AES/ECB/PKCS5Padding', 'bad', null, 'bad');
                },
                decipher: function () {
                    return __packApi.cryptoDecipher('AES/ECB/PKCS5Padding', 'bad', 'bad', 'bad');
                }
            };
        """.trimIndent()

        fun demoManifest(id: String): String = """
            {"schemaVersion":1,"id":"$id","name":"Crypto device demo","version":"1.0.0","versionCode":1,
             "packLib":">=1.0.0 <2.0.0","capabilities":["CRYPTO"],
             "components":[{"id":"main","type":"js","entry":"main.js"}],
             "commands":[
               {"name":"decipher","component":"main"},
               {"name":"roundtrip","component":"main"},
               {"name":"iv-case","component":"main"},
               {"name":"probe","component":"main"}
             ]}
        """.trimIndent()

        fun noCryptoManifest(id: String): String = """
            {"schemaVersion":1,"id":"$id","name":"Crypto device demo (no CRYPTO)","version":"1.0.0","versionCode":1,
             "packLib":">=1.0.0 <2.0.0","capabilities":[],
             "components":[{"id":"main","type":"js","entry":"main.js"}],
             "commands":[
               {"name":"cipher","component":"main"},
               {"name":"decipher","component":"main"}
             ]}
        """.trimIndent()
    }
}