package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Round-trip contract of the canonical manifest JSON for the `ui` section:
 * the importer persists `prepareImport` manifests through the codec and the
 * manager decodes the stored `current.json` through the parser, so a lost or
 * altered `ui` section would break the staged-manifest re-verification and
 * drop mounts after a restart.
 */
class ManifestJsonCodecUiTest {

    @Test
    fun `ui section round-trips through the canonical json`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn-open","title":"打开","command":"hello"}]""",
                    icons = """[{"id":"icon-main","path":"icons/main.png"}]""",
                    bars = """[{"id":"bar-find","title":"发现","command":"hello"}]""",
                    pages = """[
                        {"id":"page-form","title":"表单","command":"hello"},
                        {"id":"page-web","title":"网页","path":"page/help.html"}
                    ]""",
                ),
            ),
        )

        val encoded = ManifestJsonCodec.encode(manifest)
        val decoded = ManifestJsonCodec.decode(encoded, ManifestValidationContext())

        assertEquals(manifest, decoded)
        assertEquals(manifest.ui, decoded.ui)
        assertEquals(2, decoded.ui.pages.size)
    }

    @Test
    fun `manifest without ui encodes without a ui field`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        val encoded = ManifestJsonCodec.encode(manifest)

        // Canonical output of pre-ui packs must stay byte-compatible.
        assertFalse(encoded.contains("\"ui\""))
        assertEquals(manifest, ManifestJsonCodec.decode(encoded, ManifestValidationContext()))
    }

    @Test
    fun `an explicitly empty ui object round-trips to the empty declaration`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(capabilities = TestPacks.UI_CAPABILITIES, ui = "{}"),
        )

        val encoded = ManifestJsonCodec.encode(manifest)

        assertFalse(encoded.contains("\"ui\""))
        assertEquals(manifest, ManifestJsonCodec.decode(encoded, ManifestValidationContext()))
    }
}
