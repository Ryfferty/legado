package io.legado.app.utils.compress

import io.legado.app.utils.isSameOrDescendantOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchivePathUtilsTest {

    @Test
    fun `backup extraction counts bytes across files and enforces the entry limit`() =
        withTempDirectory { root ->
            val data = ByteArrayOutputStream().use { output ->
                ZipOutputStream(output).use { zip ->
                    for (name in listOf("bookshelf.json", "localBooks/one.bin")) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write("12345".toByteArray())
                        zip.closeEntry()
                    }
                }
                output.toByteArray()
            }
            assertThrows(IllegalArgumentException::class.java) {
                ZipUtils.unZipBackup(data.inputStream(), root.resolve("small"), 9L, 2) { true }
            }
            assertThrows(IllegalArgumentException::class.java) {
                ZipUtils.unZipBackup(data.inputStream(), root.resolve("few"), 10L, 1) { true }
            }
            ZipUtils.unZipBackup(data.inputStream(), root.resolve("all"), 10L, 2) { true }
            assertEquals("12345", root.resolve("all/localBooks/one.bin").readText())
            ZipUtils.unZipBackup(data.inputStream(), root.resolve("skip"), 5L, 2) {
                !it.startsWith("localBooks/")
            }
            assertFalse(root.resolve("skip/localBooks/one.bin").exists())
        }

    @Test
    fun `backup extraction rejects entries that escape the destination`() = withTempDirectory { root ->
        val outside = root.resolve("escape.bin")
        fun archive(vararg names: String): ByteArray = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                names.forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write("payload".toByteArray())
                    zip.closeEntry()
                }
            }
            output.toByteArray()
        }

        for (name in listOf("../escape.bin", "localBooks/../../escape.bin", "/tmp/escape.bin")) {
            val data = archive(name)
            assertThrows(SecurityException::class.java) {
                ZipUtils.unZipBackup(data.inputStream(), root.resolve("restore"), 1024L, 10) { true }
            }
            assertFalse(outside.exists())
        }
        // 过滤器不接受的条目既不解压也不计入解压上限。
        ZipUtils.unZipBackup(archive("localBooks/one.bin", "bookshelf.json").inputStream(),
            root.resolve("filtered"), 8L, 10) { it == "bookshelf.json" }
        assertEquals("payload", root.resolve("filtered/bookshelf.json").readText())
        assertFalse(root.resolve("filtered/localBooks").exists())
    }

    @Test
    fun `same-prefix sibling is outside destination`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }
        val siblingName = "${destDir.name}-sibling"

        assertThrows(SecurityException::class.java) {
            resolveArchiveEntryFile(destDir, "../$siblingName/payload.txt")
        }
        assertFalse(
            root.resolve(siblingName).canonicalFile.isSameOrDescendantOf(
                destDir.canonicalFile
            )
        )
    }

    @Test
    fun `zip extraction cannot write to same-prefix sibling`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }
        val siblingName = "${destDir.name}-sibling"
        val zipBytes = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("../$siblingName/payload.txt"))
                zip.write("payload".toByteArray())
                zip.closeEntry()
            }
            output.toByteArray()
        }

        assertThrows(SecurityException::class.java) {
            ZipUtils.unZipToPath(ByteArrayInputStream(zipBytes), destDir)
        }
        assertFalse(root.resolve("$siblingName/payload.txt").exists())
    }

    @Test
    fun `absolute archive entries are rejected`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }

        listOf(
            "/archive-outside/payload.txt",
            "\\archive-outside\\payload.txt",
            "C:\\archive-outside\\payload.txt",
        ).forEach { entryName ->
            assertThrows(entryName, SecurityException::class.java) {
                resolveArchiveEntryFile(destDir, entryName)
            }
        }
    }

    @Test
    fun `normal child path remains inside destination`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }
        val entryFile = resolveArchiveEntryFile(destDir, "nested/../payload.txt")

        assertEquals(destDir.resolve("payload.txt").canonicalFile, entryFile)
        assertTrue(
            entryFile.canonicalFile.isSameOrDescendantOf(destDir.canonicalFile)
        )
    }

    @Test
    fun `shared preparation creates only entries inside destination`() =
        withTempDirectory { root ->
            val destDir = root.resolve("extract").apply { mkdirs() }
            val directory = prepareArchiveEntryFile(
                destDir,
                "nested/content",
                isDirectory = true,
            )
            val entryFile = prepareArchiveEntryFile(
                destDir,
                "nested/content/payload.txt",
                isDirectory = false,
            )

            entryFile.writeText("payload")

            assertTrue(directory.isDirectory)
            assertEquals("payload", entryFile.readText())
            assertTrue(
                entryFile.canonicalFile.isSameOrDescendantOf(destDir.canonicalFile)
            )
        }

    @Test
    fun `symlink to outside destination is rejected`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }
        val outsideDir = root.resolve("outside").apply { mkdirs() }
        val link = destDir.resolve("linked")
        try {
            Files.createSymbolicLink(link.toPath(), outsideDir.toPath())
        } catch (error: Exception) {
            assumeNoException("Symbolic links are unavailable", error)
        }
        // The containment check relies on File.canonicalFile following symbolic
        // links, which Linux and Android JVMs do; Windows host JVMs keep the
        // link's own path, so the premise of this rejection cannot be expressed.
        assumeTrue(
            "Canonical paths do not follow symbolic links on this host",
            link.canonicalFile == outsideDir.canonicalFile,
        )

        assertThrows(SecurityException::class.java) {
            prepareArchiveEntryFile(destDir, "linked/payload.txt", isDirectory = false)
        }
    }

    @Test
    fun `destination itself and directory entries are allowed`() = withTempDirectory { root ->
        val destDir = root.resolve("extract").apply { mkdirs() }

        assertEquals(destDir.canonicalFile, resolveArchiveEntryFile(destDir, "").canonicalFile)
        assertEquals(destDir.canonicalFile, resolveArchiveEntryFile(destDir, ".").canonicalFile)
        assertEquals(
            destDir.resolve("nested").canonicalFile,
            resolveArchiveEntryFile(destDir, "nested/").canonicalFile,
        )
        assertTrue(
            destDir.canonicalFile.isSameOrDescendantOf(destDir.canonicalFile)
        )
    }

    private fun withTempDirectory(block: (File) -> Unit) {
        val root = Files.createTempDirectory("archive-path-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
