package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Round-trip contract of the canonical manifest JSON for the `hooks` section:
 * the importer persists `prepareImport` manifests through the codec and the
 * manager decodes the stored `current.json` through the parser, so a lost
 * `hooks` section would silently drop content hooks after a restart.
 */
class ManifestJsonCodecHooksTest {

    @Test
    fun `hooks section round-trips through the canonical json`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[
                    {"name":"purify","command":"hello","description":"正文净化"},
                    {"name":"dedupe","command":"hello"}
                ]""",
            ),
        )

        val encoded = ManifestJsonCodec.encode(manifest)
        val decoded = ManifestJsonCodec.decode(encoded, ManifestValidationContext())

        assertEquals(manifest, decoded)
        assertEquals(manifest.hooks, decoded.hooks)
        assertEquals(2, decoded.hooks.size)
        assertEquals("", decoded.hooks[1].description)
        assertEquals(setOf("purify:hello", "dedupe:hello"), decoded.permissions.contentHooks)
    }

    @Test
    fun `manifest without hooks encodes without a hooks field`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        val encoded = ManifestJsonCodec.encode(manifest)

        // Canonical output of pre-hooks packs must stay byte-compatible.
        assertFalse(encoded.contains("\"hooks\""))
        assertEquals(manifest, ManifestJsonCodec.decode(encoded, ManifestValidationContext()))
    }
}
