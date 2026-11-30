package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestJsonCodecTest {

    @Test
    fun `tts engines survive canonical encode and decode`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{
                    "name":"local",
                    "command":"hello",
                    "description":"Local synthesis"
                }]""",
            ),
        )

        val encoded = ManifestJsonCodec.encode(manifest)
        assertTrue(encoded.contains("\"ttsEngines\""))

        val decoded = ManifestJsonCodec.decode(encoded, ManifestValidationContext())
        assertEquals(manifest, decoded)
        assertEquals(manifest.ttsEngines, decoded.ttsEngines)
    }

    @Test
    fun `manifest without tts engines omits the field`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        val encoded = ManifestJsonCodec.encode(manifest)

        assertTrue(!encoded.contains("\"ttsEngines\""))
        assertEquals(manifest, ManifestJsonCodec.decode(encoded, ManifestValidationContext()))
    }
}