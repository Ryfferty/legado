package io.legado.pack.manifest

import io.legado.pack.TestPacks
import io.legado.pack.api.PackDeviceProfile
import io.legado.pack.api.PackErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parser contract for the manifest `deviceProfile` section. */
class PackManifestParserDeviceProfileTest {

    private fun json(section: String?): String =
        TestPacks.manifestJson(extra = section?.let { "\"deviceProfile\":$it" })

    @Test
    fun `full section parses with overrides readable`() {
        val manifest = TestPacks.parseValid(
            json(
                """
                {"packageName":"io.fake.profile","filesDir":"/override/files","dataDir":"/override/data",
                 "properties":{"ro.product.model":"FakeModel","ro.build.version.sdk":"33"}}
                """.trimIndent(),
            ),
        )
        val profile = manifest.deviceProfile!!
        assertEquals("io.fake.profile", profile.packageName)
        assertEquals("/override/files", profile.filesDir)
        assertEquals("/override/data", profile.dataDir)
        assertEquals("FakeModel", profile.properties["ro.product.model"])
        assertEquals("33", profile.properties["ro.build.version.sdk"])
        assertEquals(false, profile.isEmpty)
    }

    @Test
    fun `missing section keeps null and old manifests unchanged`() {
        val manifest = TestPacks.parseValid(json(null))
        assertNull(manifest.deviceProfile)
    }

    @Test
    fun `empty object is a valid declared section`() {
        val manifest = TestPacks.parseValid(json("{}"))
        val profile = manifest.deviceProfile!!
        assertNull(profile.packageName)
        assertNull(profile.filesDir)
        assertNull(profile.dataDir)
        assertTrue(profile.properties.isEmpty())
        assertTrue(profile.isEmpty)
    }

    @Test
    fun `unknown field in the section is a red card`() {
        val diagnostics = TestPacks.parseInvalid(json("""{"packageName":"a","imei":"123"}"""))
        assertTrue(diagnostics.any { it.code == PackErrorCode.MANIFEST_INVALID && it.path == "$.deviceProfile.imei" })
    }

    @Test
    fun `property key outside the closed allowlist is a red card`() {
        val diagnostics = TestPacks.parseInvalid(
            json("""{"properties":{"ro.product.device":"x"}}"""),
        )
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile.properties" &&
                    it.message.contains("allowlist")
            },
        )
    }

    @Test
    fun `blank value is rejected`() {
        val diagnostics = TestPacks.parseInvalid(json("""{"packageName":"   "}"""))
        assertTrue(diagnostics.any { it.code == PackErrorCode.MANIFEST_INVALID && it.path == "$.deviceProfile.packageName" })
    }

    @Test
    fun `oversized value is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            json("""{"packageName":"${"a".repeat(PackDeviceProfile.MAX_VALUE_CHARS + 1)}"}"""),
        )
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile.packageName" &&
                    it.message.contains("characters")
            },
        )
    }

    @Test
    fun `control character in value is rejected`() {
        val diagnostics = TestPacks.parseInvalid(json("""{"packageName":"a\u0007b"}"""))
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile.packageName" &&
                    it.message.contains("control")
            },
        )
    }

    @Test
    fun `non-object section is rejected`() {
        val diagnostics = TestPacks.parseInvalid(json("[\"packageName\"]"))
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile" &&
                    it.message.contains("object")
            },
        )
    }

    @Test
    fun `non-string property value is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            json("""{"properties":{"ro.product.model":42}}"""),
        )
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile.properties.ro.product.model"
            },
        )
    }

    @Test
    fun `properties must be an object`() {
        val diagnostics = TestPacks.parseInvalid(json("""{"properties":["ro.product.model"]}"""))
        assertTrue(
            diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.path == "$.deviceProfile.properties" &&
                    it.message.contains("object")
            },
        )
    }

    @Test
    fun `single-file userscript header has no deviceProfile key`() {
        // Single-file packs cannot declare deviceProfile (same precedent as
        // `ui`); the header parser must reject the key as unknown.
        val result = PackManifestParser().parseUserScript(
            """
            // ==Pack==
            // @id hello-js
            // @name Hello
            // @version 1.0.0
            // @versionCode 1
            // @packLib >=1.0.0 <2.0.0
            // @command hello
            // @deviceProfile packageName=io.fake
            // ==/Pack==
            globalThis.__packExports = { hello: function() { return {}; } };
            """.trimIndent(),
        ) as ManifestParseResult.Invalid
        assertTrue(
            result.diagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID &&
                    it.message.contains("deviceProfile")
            },
        )
    }
}
