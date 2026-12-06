package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.api.PackDeviceProfile
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Canonical persistence of the `deviceProfile` section: presence (not
 * emptiness) must survive the encode/decode round trip so a restart re-loads
 * the same device surface, while packs without the section keep a
 * byte-identical encoding.
 */
class ManifestJsonCodecDeviceProfileTest {

    private val context = ManifestValidationContext()

    private fun encodeWith(section: String?): String =
        ManifestJsonCodec.encode(
            TestPacks.parseValid(TestPacks.manifestJson(extra = section?.let { "\"deviceProfile\":$it" })),
        )

    @Test
    fun `full section round trips through the canonical encoding`() {
        val original = TestPacks.parseValid(
            TestPacks.manifestJson(
                extra = """
                    "deviceProfile":{"packageName":"io.fake.profile","filesDir":"/f","dataDir":"/d",
                    "properties":{"ro.product.model":"FakeModel","ro.build.version.sdk":"33"}}
                """.trimIndent(),
            ),
        )
        val decoded = ManifestJsonCodec.decode(ManifestJsonCodec.encode(original), context)
        assertEquals(original, decoded)
        assertEquals(original.deviceProfile, decoded.deviceProfile)
        assertEquals("io.fake.profile", decoded.deviceProfile!!.packageName)
        assertEquals("/f", decoded.deviceProfile!!.filesDir)
        assertEquals("/d", decoded.deviceProfile!!.dataDir)
        assertEquals("FakeModel", decoded.deviceProfile!!.properties["ro.product.model"])
        assertEquals("33", decoded.deviceProfile!!.properties["ro.build.version.sdk"])
    }

    @Test
    fun `empty declared section survives the round trip`() {
        val original = TestPacks.parseValid(
            TestPacks.manifestJson(extra = "\"deviceProfile\":{}"),
        )
        assertEquals(PackDeviceProfile.EMPTY, original.deviceProfile)
        val encoded = ManifestJsonCodec.encode(original)
        assertTrue(encoded.contains("\"deviceProfile\":{}"))
        val decoded = ManifestJsonCodec.decode(encoded, context)
        assertEquals(original, decoded)
        assertEquals(PackDeviceProfile.EMPTY, decoded.deviceProfile)
    }

    @Test
    fun `partial declaration round trips`() {
        val original = TestPacks.parseValid(
            TestPacks.manifestJson(extra = "\"deviceProfile\":{\"dataDir\":\"/only-data\"}"),
        )
        val decoded = ManifestJsonCodec.decode(ManifestJsonCodec.encode(original), context)
        assertEquals(original, decoded)
        assertNull(decoded.deviceProfile!!.packageName)
        assertNull(decoded.deviceProfile!!.filesDir)
        assertEquals("/only-data", decoded.deviceProfile!!.dataDir)
    }

    @Test
    fun `manifests without the section encode without any deviceProfile bytes`() {
        val encoded = encodeWith(null)
        assertFalse(encoded.contains("deviceProfile"))
        assertNull(ManifestJsonCodec.decode(encoded, context).deviceProfile)
    }

    @Test
    fun `property map encoding is canonical regardless of insertion order`() {
        val first = TestPacks.parseValid(
            TestPacks.manifestJson(
                extra = "\"deviceProfile\":{\"properties\":{\"ro.product.model\":\"m\",\"ro.build.version.sdk\":\"s\"}}",
            ),
        )
        val second = TestPacks.parseValid(
            TestPacks.manifestJson(
                extra = "\"deviceProfile\":{\"properties\":{\"ro.build.version.sdk\":\"s\",\"ro.product.model\":\"m\"}}",
            ),
        )
        assertEquals(
            ManifestJsonCodec.encode(first),
            ManifestJsonCodec.encode(second),
        )
    }
}
