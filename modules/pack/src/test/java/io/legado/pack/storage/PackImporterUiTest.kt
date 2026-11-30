package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Import-time validation of declared UI assets: icons and WebView pages are
 * pack-relative files, so only the importer (which reads the staged ZIP) can
 * check existence, containment and the icon byte cap — the manifest parser is
 * a pure function and cannot.
 */
class PackImporterUiTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun importer(root: File): PackImporter = PackImporter(
        PackStorageLayout(root),
        PackResourceLimits(),
        ManifestValidationContext(),
    )

    private fun zip(manifestJson: String, files: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            archive.putNextEntry(ZipEntry("pack.json"))
            archive.write(manifestJson.toByteArray(Charsets.UTF_8))
            archive.closeEntry()
            files.forEach { (name, content) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(content)
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun manifest(
        icons: String? = """[{"id":"icon-main","path":"icons/main.png"}]""",
        pages: String? = """[{"id":"page-help","title":"帮助","path":"page/help.html"}]""",
    ): String = TestPacks.manifestJson(
        capabilities = TestPacks.UI_CAPABILITIES,
        ui = TestPacks.uiJson(icons = icons, pages = pages),
    )

    private fun prepare(root: File, content: ByteArray): PreparedPack =
        importer(root).prepare(
            input = ByteArrayInputStream(content),
            hint = PackImportHint(),
            baseRevision = null,
            baseEpoch = null,
        )

    @Test
    fun `declared ui assets pass import preparation`() {
        val root = temp.newFolder("packs")
        val content = zip(
            manifest(),
            mapOf(
                "main.js" to "function hello() {}".toByteArray(Charsets.UTF_8),
                "icons/main.png" to ByteArray(64),
                "page/help.html" to "<html></html>".toByteArray(Charsets.UTF_8),
            ),
        )

        val prepared = prepare(root, content)

        assertEquals(1, prepared.preview.manifest.ui.icons.size)
        assertEquals(1, prepared.preview.manifest.ui.pages.size)
    }

    @Test
    fun `missing icon file is a red card`() {
        val root = temp.newFolder("packs")
        val content = zip(
            manifest(),
            mapOf(
                "main.js" to "function hello() {}".toByteArray(Charsets.UTF_8),
                "page/help.html" to "<html></html>".toByteArray(Charsets.UTF_8),
            ),
        )

        val failure = assertThrows(PackException::class.java) {
            prepare(root, content)
            Unit
        }
        assertEquals(PackErrorCode.COMPONENT_MISSING, failure.diagnostic.code)
        assertEquals("icons/main.png", failure.diagnostic.path)
        assertTrue(failure.diagnostic.message.contains("icon-main"))
    }

    @Test
    fun `oversized icon file is a red card`() {
        val root = temp.newFolder("packs")
        val content = zip(
            manifest(),
            mapOf(
                "main.js" to "function hello() {}".toByteArray(Charsets.UTF_8),
                // One byte beyond PackArchiveSpec.MAX_ICON_FILE_BYTES.
                "icons/main.png" to ByteArray(524_289),
                "page/help.html" to "<html></html>".toByteArray(Charsets.UTF_8),
            ),
        )

        val failure = assertThrows(PackException::class.java) {
            prepare(root, content)
            Unit
        }
        assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
        assertEquals("icons/main.png", failure.diagnostic.path)
    }

    @Test
    fun `missing page file is a red card`() {
        val root = temp.newFolder("packs")
        val content = zip(
            manifest(),
            mapOf(
                "main.js" to "function hello() {}".toByteArray(Charsets.UTF_8),
                "icons/main.png" to ByteArray(64),
            ),
        )

        val failure = assertThrows(PackException::class.java) {
            prepare(root, content)
            Unit
        }
        assertEquals(PackErrorCode.COMPONENT_MISSING, failure.diagnostic.code)
        assertEquals("page/help.html", failure.diagnostic.path)
        assertTrue(failure.diagnostic.message.contains("page-help"))
    }
}
