package io.legado.app.model.localBook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * 迁移单个副本的文件级数据安全性质（上游 #1504 的 LocalBookStorageTest 原样移植）。
 * 只有副本校验一致且映射提交成功之后才会删除旧文件；冲突、映射失败、复制期间文件
 * 被改动、符号链接与目录都不会替换或删除任一方的文件。
 */
class LocalBookStorageTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun verifiedCopyIsPublishedAndRecordedBeforeRemovingThePrivateCopy() {
        val source = temp.newFolder("private").resolve("书 #1.epub").apply {
            writeText("book".repeat(9000))
            setLastModified(1_700_000_000_000L)
        }
        val destination = temp.root.resolve("external")
        val target = destination.resolve(source.name)
        var recorded = false
        assertTrue(movePrivateBook(source, destination) { digest ->
            assertEquals(64, digest.length)
            assertEquals(source.readText(), target.readText())
            assertEquals(source.lastModified(), target.lastModified())
            recorded = true
            true
        })
        assertTrue(recorded)
        assertFalse(source.exists())
        assertEquals(listOf(target), destination.listFiles()!!.toList())
    }

    @Test fun conflictsAndUnavailableStorageNeverReplaceEitherFile() {
        val source = temp.newFile("book.txt").apply { writeText("private") }
        val destination = temp.newFolder("external")
        val target = destination.resolve(source.name).apply { writeText("external") }
        for (folder in listOf(destination, target, temp.root)) {
            assertFalse(movePrivateBook(source, folder) { error("should not publish") })
        }
        assertEquals("external", target.readText())
        assertEquals("private", source.readText())
    }

    @Test fun failedMappingAndChangesDuringPublishingKeepTheOriginal() {
        val source = temp.newFile("book.txt").apply { writeText("original") }
        val target = temp.newFolder("external")
        assertFalse(movePrivateBook(source, target) { false })
        assertEquals("original", source.readText())
        assertFalse(movePrivateBook(source, temp.newFolder("changed-source")) {
            source.writeText("modified")
            true
        })
        assertEquals("modified", source.readText())
        val changedTarget = temp.newFolder("changed-target")
        assertFalse(movePrivateBook(source, changedTarget) {
            changedTarget.resolve(source.name).writeText("replaced")
            true
        })
        assertEquals("modified", source.readText())
        assertEquals("replaced", changedTarget.resolve(source.name).readText())
    }

    @Test fun symbolicLinksAndDirectoriesAreLeftAlone() {
        val outside = temp.newFile("outside").apply { writeText("private") }
        val link = temp.root.resolve("book.txt")
        val dir = temp.newFolder("private")
        val destination = temp.newFolder("external")
        assertFalse(movePrivateBook(dir, destination) { error("directory") })
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        // The rejection relies on File.canonicalFile following symbolic links,
        // which Linux and Android JVMs do; Windows host JVMs keep the link's own
        // path, so the premise of this rejection cannot be expressed there.
        assumeTrue(
            "Canonical paths do not follow symbolic links on this host",
            link.canonicalFile == outside.canonicalFile
        )
        assertFalse(movePrivateBook(link, destination) { error("symlink") })
        assertTrue(link.exists())
        assertEquals("private", outside.readText())
        assertTrue(destination.listFiles()!!.isEmpty())
    }
}
