package io.legado.app.help.storage

import cn.hutool.crypto.digest.DigestUtil
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.model.localBook.digest
import io.legado.app.model.localBook.isManagedBookFile
import io.legado.app.model.localBook.parseRestoredCopyRecord
import io.legado.app.model.localBook.restoredCopyFileName
import io.legado.pack.api.PackStorageLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #1514 本地书籍原文件备份与恢复的数据安全门禁（上游同步修复计划 v2 D10、v1 I-12）。
 *
 * 这里只验证不依赖 Android Context、数据库与 SharedPreferences 的部分：
 * - 备份只收录应用管理的书籍目录中、文件名与书架记录一致的文件，扩展包目录与其它目录不在白名单内；
 * - 备份包内的副本路径只由 `bookUrl` 的摘要决定，书架记录中的路径不会进入包内条目名；
 * - 本机映射记录中的文件名必须是单个路径段；
 * - 恢复副本的文件名不含路径字符，副本经 SHA-256 校验后才发布且不覆盖已有文件。
 *
 * 是否勾选、何时写入备份包、恢复事务与快照回滚的接线由 [LocalBookBackupContractTest] 钉住；
 * 设备上的完整备份/恢复流程需要设备测试，不在 JVM 单测范围内。
 */
class LocalBookBackupSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun legacyBook(originName: String, latestChapterTime: Long = 1_700_000_000_000L) = Book(
        bookUrl = "/data/user/0/io.legato.ryz/files/books/$originName",
        origin = BookType.localTag,
        type = BookType.text or BookType.local,
        originName = originName,
        name = originName.substringBeforeLast('.'),
        latestChapterTime = latestChapterTime,
    )

    @Test
    fun `only shelf files directly inside the managed book folders are eligible`() {
        val filesDir = temp.newFolder("files")
        val legacyDir = File(filesDir, "books").apply { mkdirs() }
        val externalDir = File(File(temp.newFolder("android-data"), "files"), "books").apply { mkdirs() }
        fun eligible(file: File, originName: String = file.name) =
            isManagedBookFile(file, originName, legacyDir, externalDir)

        // 应用管理的两个书籍目录中的直接子文件。
        assertTrue(eligible(File(legacyDir, "book.txt")))
        assertTrue(eligible(File(externalDir, "book.epub")))
        // 扩展包目录、应用内的其它私有目录、缓存目录与用户自选目录都不在白名单内。
        val packsRoot = PackStorageLayout.fromHostFilesDir(filesDir).packsRoot
        assertFalse(eligible(File(packsRoot.resolve("demo-pack"), "current.json")))
        assertFalse(eligible(File(packsRoot, "pack.js")))
        assertFalse(eligible(File(filesDir, "restoreIgnore.json")))
        assertFalse(eligible(File(filesDir, "backup").resolve("bookshelf.json")))
        assertFalse(eligible(File(temp.newFolder("cache"), "book.txt")))
        assertFalse(eligible(File(temp.newFolder("Documents"), "book.txt")))
        // 文件名与书架记录不一致、或位于书籍目录的子目录中时不收录。
        assertFalse(eligible(File(legacyDir, "renamed.txt"), originName = "book.txt"))
        assertFalse(eligible(File(externalDir, "renamed.txt"), originName = "book.txt"))
        assertFalse(eligible(File(legacyDir, "sub").resolve("book.txt")))
        assertFalse(eligible(File(legacyDir, "book.txt"), originName = ""))
        // 应用外部目录不可用时只剩内部目录。
        assertTrue(isManagedBookFile(File(legacyDir, "book.txt"), "book.txt", legacyDir, null))
        assertFalse(isManagedBookFile(File(externalDir, "book.epub"), "book.epub", legacyDir, null))
        // 书籍目录与扩展包目录是两个不同的目录。
        assertNotEquals(legacyDir, packsRoot)
        assertNotEquals(File(filesDir, "books"), packsRoot)
    }

    @Test
    fun `backup payload names never carry paths from the shelf`() {
        val root = temp.newFolder("backup")
        val book = legacyBook("书 #1.txt").let {
            it.copy(bookUrl = "/data/user/0/app/files/../../../other/x/${it.originName}")
        }

        val payload = root.payload(book)

        assertEquals(root, payload.parentFile)
        assertEquals(DigestUtil.sha256Hex(book.bookUrl.toByteArray()), RestoredLocalBooks.id(book))
        assertEquals("${RestoredLocalBooks.id(book)}.bin", payload.name)
        assertTrue(payload.name.matches(Regex("[0-9a-f]{64}\\.bin")))
        // 只由 bookUrl 决定：改名不影响，换路径即不同。
        assertEquals(payload, root.payload(book.copy(name = "renamed", author = "someone")))
        assertNotEquals(payload, root.payload(book.copy(bookUrl = book.bookUrl + " ")))
    }

    @Test
    fun `restored copy records must name a single path segment`() {
        assertEquals("abc" to "book (1).txt", parseRestoredCopyRecord("abc:book (1).txt"))

        for (record in listOf(
            "abc:../book.txt",
            "abc:sub/book.txt",
            "abc:..",
            "abc:.",
            "abc:",
            ":book.txt",
            "nocolon",
        )) {
            assertNull(record, parseRestoredCopyRecord(record))
        }
    }

    @Test
    fun `restored copy names drop path characters and keep only book suffixes`() {
        assertEquals("book (t1).txt", restoredCopyFileName("book.txt", "t1"))
        assertEquals("a_b_c (t1).epub", restoredCopyFileName("a/b\\c.epub", "t1"))
        assertEquals(".._x (t1).mobi", restoredCopyFileName("../x.mobi", "t1"))
        assertEquals("a_b_ (t1).pdf", restoredCopyFileName("a:b?.pdf", "t1"))
        assertEquals("noext (t1)", restoredCopyFileName("noext", "t1"))
        // 不支持的扩展名不保留，避免恢复出可执行或压缩文件。
        assertEquals("archive (t1)", restoredCopyFileName("archive.zip", "t1"))
        assertEquals("script (t1)", restoredCopyFileName("script.js", "t1"))
        // 过长的书名截断。
        val long = "长".repeat(100)
        assertEquals(44, restoredCopyFileName("$long.txt", "t1").substringBefore(" (t1)").length)

        for (name in listOf("../evil.txt", "a/b/c", ".txt", "", "con.txt", "书\t名.txt")) {
            val result = restoredCopyFileName(name, "t1")
            // 结果始终是一个普通文件名，不是目录、也不是 `.`/`..`。
            assertTrue(name, result == File(result).name)
            assertFalse(name, result == "." || result == "..")
            assertFalse(name, result.contains('/') || result.contains('\\'))
        }
    }

    @Test
    fun `restored copies are verified before publishing and never overwrite existing files`() {
        val root = temp.newFolder("books")
        val book = legacyBook("书 (1).txt")
        val payload = temp.newFile("payload.bin").apply { writeText("book body\n".repeat(2000)) }
        val digest = payload.digest()

        val copy = RestoredLocalBooks.copyVerified(root, book, payload, digest)

        assertEquals("book body\n".repeat(2000), copy.readText())
        assertEquals(digest, copy.digest())
        assertEquals(root, copy.parentFile)
        assertTrue(copy.name.startsWith("书 (1) (") && copy.name.endsWith(").txt"))
        assertEquals(digest, copy.digest())
        // 修改时间取备份中的书籍更新时间，避免恢复后被当成已修改。
        assertTrue(Math.abs(copy.lastModified() - book.latestChapterTime) < 2_000)
        // 目录中只有发布后的副本，没有临时文件。
        assertEquals(listOf(copy.name), root.listFiles()!!.map { it.name })

        // 摘要不一致时不发布任何文件，临时文件被清理。
        val failure = assertThrows(IllegalStateException::class.java) {
            RestoredLocalBooks.copyVerified(root, book, payload, "0".repeat(64))
        }
        assertEquals("书籍副本校验失败", failure.message)
        assertEquals(listOf(copy.name), root.listFiles()!!.map { it.name })

        // 再次恢复使用新的文件名，已有副本内容不被改动。
        val again = RestoredLocalBooks.copyVerified(root, book, payload, digest)
        assertNotEquals(copy, again)
        assertEquals(2, root.listFiles()!!.size)
        assertEquals("book body\n".repeat(2000), copy.readText())
        assertEquals(digest, again.digest())
    }

    @Test
    fun `a changed restored copy no longer matches its recorded digest`() {
        val root = temp.newFolder("books")
        val book = legacyBook("book.txt")
        val payload = temp.newFile("payload.bin").apply { writeText("original") }
        val digest = payload.digest()

        val copy = RestoredLocalBooks.copyVerified(root, book, payload, digest)
        assertEquals(digest, copy.digest())

        // 副本被改动后摘要与记录不一致，读取时会被判定为“已更改”而不是继续使用。
        copy.appendText("edited")
        assertNotEquals(digest, copy.digest())
        assertEquals("original", payload.readText())
    }
}
