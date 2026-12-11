package io.legado.pack.api

import io.legado.pack.primitives.PackCryptoImpl
import io.legado.pack.primitives.PackEpochGuard
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.lang.invoke.MethodType
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

/**
 * Binary-compatibility contract for the batch-7 `PackCrypto.decipher` addition.
 *
 * Fixture provenance (reproducible evidence in
 * `.zcode/batch7-crypto-tests/abi-fixture/`):
 * - `PackCrypto` was re-declared exactly as the pre-batch-7 interface
 *   (git HEAD 527fb70, `api/PackPrimitives.kt`: `digest`, `hmac`, `cipher`,
 *   all abstract, no `decipher`) and compiled with javac 21.
 * - `OldConsumer`/`OldImplementor` were compiled with that stub on the
 *   classpath only; `javap -p -s` output and SHA-256 are recorded there.
 * - The two fixture `.class` files are embedded below (Base64) and their
 *   SHA-256 is asserted before loading, so the loaded bytes are exactly the
 *   pre-batch-7-compiled artifacts. They are written to a temp dir and loaded
 *   by a child classloader whose parent is the test classpath: their symbolic
 *   references to `io/legado/pack/api/PackCrypto` resolve to the **new host**
 *   interface, which is the actual old-consumer/new-host binary scenario.
 *   Compiling against the current sources would defeat the oracle.
 *
 * `javax.tools` is deliberately not used: the Android unit-test Kotlin
 * compilation runs without the JDK module graph, and no Gradle/Kotlin
 * compilation mode is changed for this test.
 */
class PackCryptoBinaryCompatibilityTest {

    @Test
    fun oldThreeMethodDescriptorsAreStillAbstractAndUnchanged() {
        val crypto = PackCrypto::class.java
        val digest = crypto.getMethod("digest", String::class.java, ByteArray::class.java)
        assertFalse("digest must stay abstract", digest.isDefault)
        assertTrue(Modifier.isAbstract(digest.modifiers))
        assertEquals(ByteArray::class.java, digest.returnType)
        assertEquals(
            "(Ljava/lang/String;[B)[B",
            MethodType.methodType(ByteArray::class.java, String::class.java, ByteArray::class.java).toMethodDescriptorString(),
        )

        val hmac = crypto.getMethod("hmac", String::class.java, ByteArray::class.java, ByteArray::class.java)
        assertFalse("hmac must stay abstract", hmac.isDefault)
        assertTrue(Modifier.isAbstract(hmac.modifiers))
        assertEquals(
            "(Ljava/lang/String;[B[B)[B",
            MethodType.methodType(
                ByteArray::class.java,
                String::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
            ).toMethodDescriptorString(),
        )

        val cipher = crypto.getMethod(
            "cipher",
            String::class.java,
            ByteArray::class.java,
            ByteArray::class.java,
            ByteArray::class.java,
        )
        assertFalse("cipher must stay abstract", cipher.isDefault)
        assertTrue(Modifier.isAbstract(cipher.modifiers))
        assertEquals(
            "(Ljava/lang/String;[B[B[B)[B",
            MethodType.methodType(
                ByteArray::class.java,
                String::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
            ).toMethodDescriptorString(),
        )

        // The new method is a real JVM default method (not only a Kotlin
        // DefaultImpls artifact), which is what keeps old implementors loading.
        val decipher = crypto.getMethod(
            "decipher",
            String::class.java,
            ByteArray::class.java,
            ByteArray::class.java,
            ByteArray::class.java,
        )
        assertTrue("decipher must be a JVM default method", decipher.isDefault)
        assertEquals(
            "(Ljava/lang/String;[B[B[B)[B",
            MethodType.methodType(
                ByteArray::class.java,
                String::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
            ).toMethodDescriptorString(),
        )
    }

    @Test
    fun fixtureWasCompiledAgainstThePreBatch7SurfaceOnly() {
        val consumer = String(fixture.consumerBytes, Charsets.ISO_8859_1)
        val implementor = String(fixture.implementorBytes, Charsets.ISO_8859_1)
        for ((label, pool) in listOf("OldConsumer" to consumer, "OldImplementor" to implementor)) {
            assertTrue("$label must reference the host PackCrypto", pool.contains("io/legado/pack/api/PackCrypto"))
            // Exact pre-batch-7 descriptors from `javap -p -s` (evidence dir).
            assertTrue("$label must carry digest descriptor", pool.contains("(Ljava/lang/String;[B)[B"))
            assertTrue("$label must carry hmac descriptor", pool.contains("(Ljava/lang/String;[B[B)[B"))
            assertTrue("$label must carry cipher descriptor", pool.contains("(Ljava/lang/String;[B[B[B)[B"))
            // An old-API compile product cannot mention the new method at all.
            assertFalse("$label must not reference decipher", pool.contains("decipher"))
        }
    }

    @Test
    fun oldConsumerCallsAllThreeOldMethodsOnTheNewHost() {
        val crypto = PackCryptoImpl(PackEpochGuard { true })

        // Old four-parameter AES/CBC/NoPadding vector (NIST SP 800-38A F.2.1).
        val key = parseHex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = parseHex("000102030405060708090a0b0c0d0e0f")
        val plain = parseHex("6bc1bee22e409f96e93d7e117393172a")
        val encrypted = invokeConsumer(
            "cipher",
            arrayOf(
                PackCrypto::class.java,
                String::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
            ),
            crypto,
            "AES/CBC/NoPadding",
            key,
            iv,
            plain,
        ) as ByteArray
        assertEquals("7649abac8119b246cee98e9b12e9197d", hex(encrypted))

        // Explicit null IV through the old four-parameter call stays valid.
        val ecb = invokeConsumer(
            "cipher",
            arrayOf(
                PackCrypto::class.java,
                String::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
                ByteArray::class.java,
            ),
            crypto,
            "AES/ECB/PKCS5Padding",
            ByteArray(16) { it.toByte() },
            null,
            "old-null-iv".toByteArray(Charsets.UTF_8),
        ) as ByteArray
        assertTrue(ecb.isNotEmpty())

        val digest = invokeConsumer(
            "digest",
            arrayOf(PackCrypto::class.java, String::class.java, ByteArray::class.java),
            crypto,
            "SHA-256",
            "abc".toByteArray(Charsets.US_ASCII),
        ) as ByteArray
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(digest))

        val hmac = invokeConsumer(
            "hmac",
            arrayOf(PackCrypto::class.java, String::class.java, ByteArray::class.java, ByteArray::class.java),
            crypto,
            "HmacSHA256",
            "key".toByteArray(Charsets.US_ASCII),
            "The quick brown fox jumps over the lazy dog".toByteArray(Charsets.US_ASCII),
        ) as ByteArray
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", hex(hmac))
    }

    @Test
    fun oldConsumerErrorCodesAreUnchanged() {
        val crypto = PackCryptoImpl(PackEpochGuard { true })
        val failure = assertThrows(PackException::class.java) {
            invokeConsumer(
                "cipher",
                arrayOf(
                    PackCrypto::class.java,
                    String::class.java,
                    ByteArray::class.java,
                    ByteArray::class.java,
                    ByteArray::class.java,
                ),
                crypto,
                "definitely-not-a-cipher",
                ByteArray(16),
                ByteArray(16),
                ByteArray(16),
            )
        }
        assertEquals(PackErrorCode.CRYPTO_UNSUPPORTED, failure.diagnostic.code)
        assertEquals("crypto.cipher", failure.diagnostic.path)
    }

    @Test
    fun oldImplementorLoadsAndInheritsTheExplicitDefaultDecipher() {
        val instance = fixture.implementorClass.getDeclaredConstructor().newInstance()
        assertTrue("old implementor must still be a PackCrypto", instance is PackCrypto)
        val crypto = instance as PackCrypto

        // No AbstractMethodError: the three old methods were implemented by the
        // old fixture and still dispatch through the new host interface.
        val data = byteArrayOf(1, 2, 3)
        assertArrayEquals(data, crypto.digest("SHA-256", data))
        assertArrayEquals(data, crypto.hmac("HmacSHA256", byteArrayOf(4), data))
        assertArrayEquals(data, crypto.cipher("AES/ECB/PKCS5Padding", ByteArray(16), null, data))

        // The old implementor does not override decipher: the interface default
        // body must fail explicitly with CRYPTO_UNSUPPORTED instead of
        // silently encrypting (it never delegates to cipher).
        val failure = assertThrows(PackException::class.java) {
            crypto.decipher("AES/ECB/PKCS5Padding", ByteArray(16), null, data)
        }
        assertEquals(PackErrorCode.CRYPTO_UNSUPPORTED, failure.diagnostic.code)
        assertEquals("crypto.decipher", failure.diagnostic.path)
        assertTrue(failure.diagnostic.message.contains("does not provide decipher"))

        val declared = fixture.implementorClass.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf("digest", "hmac", "cipher"), declared)
    }

    // --- fixture plumbing ---------------------------------------------------

    private fun invokeConsumer(method: String, parameterTypes: Array<Class<*>>, vararg args: Any?): Any? {
        val target: Method = fixture.consumerClass.getMethod(method, *parameterTypes)
        return try {
            target.invoke(null, *args)
        } catch (e: InvocationTargetException) {
            // Surface the real failure so a linkage error (NoSuchMethodError /
            // AbstractMethodError) can never be mistaken for a typed PackException.
            throw e.targetException
        }
    }

    private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

    private fun parseHex(text: String): ByteArray = HexFormat.of().parseHex(text)

    private class Fixture(
        val root: File,
        val loader: URLClassLoader,
        val consumerClass: Class<*>,
        val implementorClass: Class<*>,
        val consumerBytes: ByteArray,
        val implementorBytes: ByteArray,
    ) {
        fun close() {
            runCatching { loader.close() }
            root.deleteRecursively()
        }

        companion object {
            fun build(): Fixture {
                val root = Files.createTempDirectory("pack-crypto-abi-").toFile()
                val fixtureDir = File(root, "fixture-classes")
                val consumerBytes = Base64.getDecoder().decode(OLD_CONSUMER_CLASS_B64)
                val implementorBytes = Base64.getDecoder().decode(OLD_IMPLEMENTOR_CLASS_B64)
                // Bind the embedded artifacts to the javap/sha256 evidence.
                assertEquals("OldConsumer fixture sha256", OLD_CONSUMER_SHA256, sha256(consumerBytes))
                assertEquals("OldImplementor fixture sha256", OLD_IMPLEMENTOR_SHA256, sha256(implementorBytes))
                write(File(fixtureDir, "io/legado/pack/abi/OldConsumer.class"), consumerBytes)
                write(File(fixtureDir, "io/legado/pack/abi/OldImplementor.class"), implementorBytes)
                val loader = URLClassLoader(
                    arrayOf(fixtureDir.toURI().toURL()),
                    PackCryptoBinaryCompatibilityTest::class.java.classLoader,
                )
                return Fixture(
                    root = root,
                    loader = loader,
                    consumerClass = loader.loadClass("io.legado.pack.abi.OldConsumer"),
                    implementorClass = loader.loadClass("io.legado.pack.abi.OldImplementor"),
                    consumerBytes = consumerBytes,
                    implementorBytes = implementorBytes,
                )
            }

            private fun write(file: File, bytes: ByteArray) {
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
            }

            private fun sha256(bytes: ByteArray): String =
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    companion object {
        private lateinit var fixture: Fixture

        @JvmStatic
        @BeforeClass
        fun buildFixture() {
            fixture = Fixture.build()
        }

        @JvmStatic
        @AfterClass
        fun cleanFixture() {
            if (::fixture.isInitialized) fixture.close()
        }

        // OldConsumer.class, compiled against the pre-batch-7 PackCrypto stub.
        private const val OLD_CONSUMER_SHA256 = "8c0777eef72d555c1ec1f661be8a2f39a30d4a2d282e6c78517f6e2069b20407"
        private const val OLD_CONSUMER_CLASS_B64 =
            "yv66vgAAAEEAHgoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWCwAIAAkHAAoMAAsADAEAHWlvL2xlZ2Fkby9wYWNrL2FwaS9QYWNrQ3J5cHRvAQAGZGlnZXN0AQAYKExqYXZhL2xhbmcvU3RyaW5nO1tCKVtCCwAIAA4MAA8AEAEABGhtYWMBABooTGphdmEvbGFuZy9TdHJpbmc7W0JbQilbQgsACAASDAATABQBAAZjaXBoZXIBABwoTGphdmEvbGFuZy9TdHJpbmc7W0JbQltCKVtCBwAWAQAeaW8vbGVnYWRvL3BhY2svYWJpL09sZENvbnN1bWVyAQAEQ29kZQEAD0xpbmVOdW1iZXJUYWJsZQEANyhMaW8vbGVnYWRvL3BhY2svYXBpL1BhY2tDcnlwdG87TGphdmEvbGFuZy9TdHJpbmc7W0IpW0IBADkoTGlvL2xlZ2Fkby9wYWNrL2FwaS9QYWNrQ3J5cHRvO0xqYXZhL2xhbmcvU3RyaW5nO1tCW0IpW0IBADsoTGlvL2xlZ2Fkby9wYWNrL2FwaS9QYWNrQ3J5cHRvO0xqYXZhL2xhbmcvU3RyaW5nO1tCW0JbQilbQgEAClNvdXJjZUZpbGUBABBPbGRDb25zdW1lci5qYXZhADEAFQACAAAAAAAEAAEABQAGAAEAFwAAAB0AAQABAAAABSq3AAGxAAAAAQAYAAAABgABAAAABgAJAAsAGQABABcAAAAhAAMAAwAAAAkqKyy5AAcDALAAAAABABgAAAAGAAEAAAAIAAkADwAaAAEAFwAAACIABAAEAAAACiorLC25AA0EALAAAAABABgAAAAGAAEAAAAMAAkAEwAbAAEAFwAAACQABQAFAAAADCorLC0ZBLkAEQUAsAAAAAEAGAAAAAYAAQAAABAAAQAcAAAAAgAd"

        // OldImplementor.class, compiled against the pre-batch-7 PackCrypto stub.
        private const val OLD_IMPLEMENTOR_SHA256 = "9b5088d236b1b6526105443741142874463bed4ed2df4dbdd0456ab03cc6f3b0"
        private const val OLD_IMPLEMENTOR_CLASS_B64 =
            "yv66vgAAAEEAFQoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQAhaW8vbGVnYWRvL3BhY2svYWJpL09sZEltcGxlbWVudG9yBwAKAQAdaW8vbGVnYWRvL3BhY2svYXBpL1BhY2tDcnlwdG8BAARDb2RlAQAPTGluZU51bWJlclRhYmxlAQAGZGlnZXN0AQAYKExqYXZhL2xhbmcvU3RyaW5nO1tCKVtCAQAEaG1hYwEAGihMamF2YS9sYW5nL1N0cmluZztbQltCKVtCAQAGY2lwaGVyAQAcKExqYXZhL2xhbmcvU3RyaW5nO1tCW0JbQilbQgEAClNvdXJjZUZpbGUBABNPbGRJbXBsZW1lbnRvci5qYXZhACEABwACAAEACQAAAAQAAQAFAAYAAQALAAAAHQABAAEAAAAFKrcAAbEAAAABAAwAAAAGAAEAAAAGAAEADQAOAAEACwAAABoAAQADAAAAAiywAAAAAQAMAAAABgABAAAACQABAA8AEAABAAsAAAAaAAEABAAAAAItsAAAAAEADAAAAAYAAQAAAA4AAQARABIAAQALAAAAGwABAAUAAAADGQSwAAAAAQAMAAAABgABAAAAEwABABMAAAACABQ="
    }
}