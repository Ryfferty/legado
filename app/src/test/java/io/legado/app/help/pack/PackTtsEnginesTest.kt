package io.legado.app.help.pack

import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackState
import io.legado.pack.api.TtsEngineSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PackTtsEnginesTest {

    private fun ttsManifest(packName: String = "Demo Pack"): PackManifest {
        val base = PackFixtures.manifest()
        return base.copy(
            name = packName,
            capabilities = base.capabilities + PackCapability.TTS,
            ttsEngines = listOf(TtsEngineSpec("local", "add", "Local synthesis")),
        )
    }

    @Test
    fun `selection values round trip and reject malformed input`() {
        val selection = parsePackTtsSelection("pack:demo.pack:local")

        assertEquals("demo.pack", selection?.packId)
        assertEquals("local", selection?.engineName)
        assertEquals("pack:demo.pack:local", selection?.value)

        assertNull(parsePackTtsSelection(null))
        assertNull(parsePackTtsSelection(""))
        assertNull(parsePackTtsSelection("demo.pack:local"))
        assertNull(parsePackTtsSelection("42"))
        assertNull(parsePackTtsSelection("pack:demo.pack"))
        assertNull(parsePackTtsSelection("pack::local"))
        assertNull(parsePackTtsSelection("pack:demo.pack:local:extra"))
        assertNull(parsePackTtsSelection("pack:Demo.Pack:local"))
        assertNull(parsePackTtsSelection("pack:demo.pack:Local"))
    }

    @Test
    fun `only enabled packs that declare tts engines are offered`() {
        val enabled = PackFixtures.info(manifest = ttsManifest("Zeta Pack"), state = PackState.ENABLED)
        val disabled = PackFixtures.info(manifest = ttsManifest("Alpha Pack"), state = PackState.DISABLED)
        val withoutTts = PackFixtures.info(manifest = PackFixtures.manifest(), state = PackState.ENABLED)

        val options = packTtsEngineOptions(listOf(enabled, disabled, withoutTts))

        assertEquals(1, options.size)
        assertEquals("pack:demo.pack:local", options.single().selection)
        assertEquals("Zeta Pack · local", options.single().displayName)
    }

    @Test
    fun `engine resolution reports every unavailable state explicitly`() {
        val selection = PackTtsSelection("demo.pack", "local")
        val enabled = PackFixtures.info(manifest = ttsManifest())

        assertTrue(resolvePackTtsEngine(listOf(enabled), selection) is PackTtsResolution.Ready)
        assertEquals(
            PackTtsUnavailableReason.NOT_INSTALLED,
            (resolvePackTtsEngine(emptyList(), selection) as PackTtsResolution.Unavailable).reason,
        )
        assertEquals(
            PackTtsUnavailableReason.DISABLED,
            (
                resolvePackTtsEngine(
                    listOf(PackFixtures.info(ttsManifest(), state = PackState.DISABLED)),
                    selection,
                ) as PackTtsResolution.Unavailable
                ).reason,
        )
        assertEquals(
            PackTtsUnavailableReason.NEEDS_RESTART,
            (
                resolvePackTtsEngine(
                    listOf(PackFixtures.info(ttsManifest(), state = PackState.NEEDS_RESTART)),
                    selection,
                ) as PackTtsResolution.Unavailable
                ).reason,
        )
        assertEquals(
            PackTtsUnavailableReason.ENGINE_MISSING,
            (
                resolvePackTtsEngine(
                    listOf(enabled),
                    PackTtsSelection("demo.pack", "ghost"),
                ) as PackTtsResolution.Unavailable
                ).reason,
        )
    }

    @Test
    fun `broken packs stay callable so a successful call can heal them`() {
        val broken = PackFixtures.info(manifest = ttsManifest(), state = PackState.BROKEN)

        assertTrue(
            resolvePackTtsEngine(listOf(broken), PackTtsSelection("demo.pack", "local"))
                is PackTtsResolution.Ready,
        )
    }

    @Test
    fun `audio payload accepts base64 or pack data file, never both`() {
        val base64 = parsePackTtsAudioPayload("""{"audioBase64":"AQID"}""")
        assertTrue(base64 is PackTtsAudioPayload.Base64)
        assertEquals("AQID", (base64 as PackTtsAudioPayload.Base64).data)
        assertEquals(PACK_TTS_DEFAULT_FORMAT, base64.format)

        val dataUri = parsePackTtsAudioPayload(
            """{"audioBase64":"data:audio/wav;base64,AQID","format":"wav"}""",
        ) as PackTtsAudioPayload.Base64
        assertEquals("AQID", dataUri.data)
        assertEquals("wav", dataUri.format)

        val file = parsePackTtsAudioPayload(
            """{"file":"tts/1.wav","format":"wav"}""",
        ) as PackTtsAudioPayload.DataFile
        assertEquals("tts/1.wav", file.relativePath)
        assertEquals("wav", file.format)
    }

    @Test
    fun `ambiguous or malformed audio payloads are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("[]")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("""{}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("""{"audioBase64":"AQID","file":"tts/1.wav"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("""{"audioBase64":1}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("""{"audioBase64":" "}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePackTtsAudioPayload("""{"file":"tts/1.wav","format":"../x"}""")
        }
    }

    @Test
    fun `pack relative audio paths cannot escape the pack data directory`() {
        val root = Files.createTempDirectory("pack-tts-root").toFile()
        try {
            val resolved = packTtsDataFile(root, "demo.pack", "tts/1.wav")
            assertEquals(
                File(File(File(root, "demo.pack"), "data"), "tts/1.wav").canonicalPath,
                resolved.canonicalPath,
            )
            assertThrows(IllegalArgumentException::class.java) {
                packTtsDataFile(root, "demo.pack", "../escape.wav")
            }
            assertThrows(IllegalArgumentException::class.java) {
                packTtsDataFile(root, "Demo.Pack", "tts/1.wav")
            }
        } finally {
            root.deleteRecursively()
        }
    }
}