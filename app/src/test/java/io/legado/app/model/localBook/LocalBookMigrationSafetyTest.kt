package io.legado.app.model.localBook

import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.pack.api.PackStorageLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * #1504 默认书籍目录迁移的数据安全门禁（上游同步修复计划 v2 D10）。
 *
 * 迁移的判定流程在 [LegacyBookMigration] 中，不依赖 Android Context、数据库或
 * SharedPreferences，这里用临时目录和内存映射验证：
 * - 书籍身份（`bookUrl`）与阅读进度不因迁移改变，旧路径仍能解析到内容一致的副本；
 * - 映射提交失败、同名冲突时旧文件保留，且不影响其它文件；
 * - 旧路径出现新文件时不覆盖已有映射；
 * - 重复迁移是幂等的；
 * - 扩展包目录 `files/packs` 不属于书籍目录，迁移不会进入或改动它。
 *
 * 「必须确认、可取消」是界面接线约束，由 [LocalBookMigrationContractTest] 钉住；
 * 确认对话框本身的交互需要设备测试，不在 JVM 单测范围内。
 */
class LocalBookMigrationSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var legacyDir: File
    private lateinit var externalDir: File
    private lateinit var packsRoot: File

    @Before
    fun setUp() {
        filesDir = temp.newFolder("files")
        legacyDir = File(filesDir, LocalBookStorage.BOOKS_DIR_NAME).apply { mkdirs() }
        externalDir = File(File(temp.newFolder("android-data"), "files"), LocalBookStorage.BOOKS_DIR_NAME)
            .apply { mkdirs() }
        packsRoot = PackStorageLayout.fromHostFilesDir(filesDir).packsRoot
    }

    /** 以内存映射代替 LocalConfig；[failing] 中的文件名模拟映射提交失败。 */
    private class Mapping(private val failing: Set<String> = emptySet()) {
        val digests = mutableMapOf<String, String>()

        fun wasMoved(source: File) = LocalBookStorage.key(source) in digests

        fun record(source: File, digest: String): Boolean {
            if (source.name in failing) return false
            digests[LocalBookStorage.key(source)] = digest
            return true
        }

        fun digestOf(source: File): String? = digests[LocalBookStorage.key(source)]
    }

    private fun migration(
        mapping: Mapping = Mapping(),
        books: Map<File, Book> = emptyMap(),
        excludedRoot: File? = packsRoot,
    ) = LegacyBookMigration(
        legacyDir = legacyDir,
        destination = externalDir,
        owner = { books[it] },
        wasMoved = mapping::wasMoved,
        record = mapping::record,
        excludedRoot = excludedRoot,
    )

    private fun legacyBook(source: File): Book = Book(
        bookUrl = source.path,
        origin = BookType.localTag,
        type = BookType.text or BookType.local,
        originName = source.name,
        name = source.nameWithoutExtension,
        durChapterIndex = 12,
        durChapterPos = 345,
    )

    private fun legacyFile(name: String, content: String) =
        File(legacyDir, name).apply { writeText(content) }

    @Test
    fun `moving a legacy copy keeps book identity and reading progress and the old path still resolves`() {
        val content = "第一行\n第二行\n".repeat(500)
        val source = legacyFile("进度书.txt", content)
        val book = legacyBook(source)
        val before = book.copy()
        val mapping = Mapping()

        assertEquals(1 to 0, migration(mapping, mapOf(source to book)).move(legacyDir.listFiles()!!.asList()))

        // 书架条目仍以旧路径为 bookUrl，阅读进度等字段未被迁移改写。
        assertEquals(before, book)
        assertEquals(source.path, book.bookUrl)
        assertEquals(12, book.durChapterIndex)
        assertEquals(345, book.durChapterPos)
        assertTrue(mapping.wasMoved(source))
        // 旧文件已删除，旧路径通过映射解析到内容一致的副本。
        assertFalse(source.exists())
        val moved = findMovedBookCopy(source, externalDir, mapping.digestOf(source))
        assertEquals(externalDir.resolve(source.name), moved)
        assertEquals(content, moved!!.readText())
    }

    @Test
    fun `a failed mapping keeps the old file and does not block the other files`() {
        val good = legacyFile("good.txt", "good".repeat(2000))
        val bad = legacyFile("bad.txt", "bad".repeat(2000))
        val mapping = Mapping(failing = setOf("bad.txt"))

        assertEquals(
            1 to 1,
            migration(mapping, mapOf(good to legacyBook(good))).move(legacyDir.listFiles()!!.asList())
        )
        assertFalse(good.exists())
        assertEquals("good".repeat(2000), externalDir.resolve(good.name).readText())
        assertTrue(mapping.wasMoved(good))
        // 映射提交失败：旧文件必须原样保留，且不会被登记为已迁移。
        assertEquals("bad".repeat(2000), bad.readText())
        assertTrue(bad.isFile)
        assertFalse(mapping.wasMoved(bad))
    }

    @Test
    fun `a name conflict at the destination keeps both files`() {
        val mapping = Mapping()
        // 目标目录已有同名文件（不属于书架）：不覆盖，旧文件保留。
        val first = legacyFile("a.txt", "private a")
        val existing = externalDir.resolve("a.txt").apply { writeText("external a") }
        assertEquals(0 to 1, migration(mapping).move(listOf(first)))
        assertEquals("private a", first.readText())
        assertEquals("external a", existing.readText())
        assertFalse(mapping.wasMoved(first))
        // 目标路径上已有书架条目（文件可能尚未落盘）：同样保留旧文件，不抢占用户新导入的副本。
        val second = legacyFile("b.txt", "private b")
        val owned = externalDir.resolve("b.txt")
        val externalBook = legacyBook(owned)
        assertEquals(
            0 to 1,
            migration(mapping, mapOf(second to legacyBook(second), owned to externalBook))
                .move(listOf(second))
        )
        assertEquals("private b", second.readText())
        assertFalse(owned.exists())
        assertTrue(externalDir.listFiles()!!.map { it.name }.toSet() == setOf("a.txt"))
    }

    @Test
    fun `a new file at the old path never replaces an existing mapping`() {
        val source = legacyFile("book.txt", "original")
        val mapping = Mapping()
        val engine = migration(mapping, mapOf(source to legacyBook(source)))

        assertEquals(1 to 0, engine.move(listOf(source)))
        val movedDigest = mapping.digestOf(source)

        source.writeText("new private file")
        assertEquals(0 to 1, engine.move(listOf(source)))
        assertEquals("new private file", source.readText())
        assertEquals(movedDigest, mapping.digestOf(source))
        assertEquals(1, mapping.digests.size)
        // 书架条目仍然解析到原来的副本，不会被旧路径上的新文件顶替。
        assertEquals("original", externalDir.resolve(source.name).readText())
        assertEquals(
            externalDir.resolve(source.name),
            findMovedBookCopy(source, externalDir, movedDigest)
        )
    }

    @Test
    fun `repeating the migration changes nothing`() {
        val source = legacyFile("book.txt", "original")
        val mapping = Mapping()
        val engine = migration(mapping)

        assertEquals(1 to 0, engine.move(legacyDir.listFiles()!!.asList()))
        val digest = mapping.digestOf(source)
        assertEquals(1, mapping.digests.size)

        // 旧目录已空：再次迁移不产生任何改动。
        assertEquals(0 to 0, engine.move(legacyDir.listFiles()!!.asList()))
        // 即使调用方传入过期的文件列表，也只计为保留，不会重复复制或改动映射。
        assertEquals(0 to 1, engine.move(listOf(source)))
        assertEquals(listOf("book.txt"), externalDir.listFiles()!!.map { it.name })
        assertEquals("original", externalDir.resolve(source.name).readText())
        assertEquals(digest, mapping.digestOf(source))
        assertEquals(1, mapping.digests.size)
    }

    @Test
    fun `migration never enters or changes the pack directory`() {
        val packDir = File(packsRoot, "demo-pack").apply { mkdirs() }
        val packFile = File(packDir, "current.json").apply { writeText("{\"pack\":\"demo\"}") }
        val packData = File(packDir, "data").apply { mkdirs() }
            .resolve("kv.json").apply { writeText("k=v") }
        val source = legacyFile("book.txt", "book".repeat(1000))
        val mapping = Mapping()

        // 把扩展包目录及其文件混进候选列表：只迁移书籍，包路径一律不动。
        assertEquals(1 to 3, migration(mapping).move(listOf(packDir, packFile, packData, source)))

        assertEquals("{\"pack\":\"demo\"}", packFile.readText())
        assertEquals("k=v", packData.readText())
        assertTrue(packFile.isFile && packData.isFile)
        assertEquals(listOf("book.txt"), externalDir.listFiles()!!.map { it.name })
        assertEquals("book".repeat(1000), externalDir.resolve(source.name).readText())
        assertEquals(setOf(LocalBookStorage.key(source)), mapping.digests.keys)

        // 书籍目录与扩展包目录是 filesDir 下的两个兄弟目录，且迁移显式排除扩展包目录。
        assertEquals(File(filesDir, "packs"), packsRoot)
        assertEquals(File(filesDir, "books"), legacyDir)
        assertNotEquals(packsRoot, legacyDir)
        assertNotEquals(PackStorageLayout.PACKS_DIR_NAME, LocalBookStorage.BOOKS_DIR_NAME)
        assertFalse(isLegacyBookMigrationSource(packFile, legacyDir, packsRoot))
        assertFalse(isLegacyBookMigrationSource(packDir, legacyDir, packsRoot))
        assertFalse(isLegacyBookMigrationSource(packData, legacyDir, packsRoot))
        assertTrue(isLegacyBookMigrationSource(source, legacyDir, packsRoot))
    }

    @Test
    fun `only direct children of the legacy book folder are candidates`() {
        val notes = File(legacyDir, "notes").apply { mkdirs() }
        val inner = File(notes, "inner.txt").apply { writeText("inner") }
        val outside = temp.newFile("outside.txt").apply { writeText("outside") }
        val source = legacyFile("book.txt", "book".repeat(1000))

        assertFalse(isLegacyBookMigrationSource(inner, legacyDir))
        assertFalse(isLegacyBookMigrationSource(outside, legacyDir))
        assertFalse(isLegacyBookMigrationSource(File(legacyDir, "."), legacyDir))
        assertFalse(isLegacyBookMigrationSource(File(legacyDir, ".."), legacyDir))
        // 子目录是直接子项，但不是普通文件，不会被复制。
        assertTrue(isLegacyBookMigrationSource(notes, legacyDir))

        assertEquals(1 to 3, migration().move(listOf(inner, notes, outside, source)))
        assertEquals("inner", inner.readText())
        assertTrue(notes.isDirectory)
        assertEquals("outside", outside.readText())
        assertFalse(source.exists())
        assertEquals(listOf("book.txt"), externalDir.listFiles()!!.map { it.name })
    }

    @Test
    fun `a link from the book folder into the pack folder is refused`() {
        val packFile = File(packsRoot, "demo-pack").apply { mkdirs() }
            .resolve("current.json").apply { writeText("{\"pack\":\"demo\"}") }
        val link = File(legacyDir, "linked.txt")
        try {
            Files.createSymbolicLink(link.toPath(), packFile.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        // 排除判定依赖 File.canonicalFile 跟随符号链接（Linux/Android 成立）；
        // Windows 宿主 JVM 保留链接自身路径，这一前提无法表达，按 fork 既有惯例跳过。
        assumeTrue(
            "Canonical paths do not follow symbolic links on this host",
            link.canonicalFile == packFile.canonicalFile
        )

        // 仅按路径看它是书籍目录的直接子项；排除扩展包目录后不再作为候选。
        assertTrue(isLegacyBookMigrationSource(link, legacyDir, null))
        assertFalse(isLegacyBookMigrationSource(link, legacyDir, packsRoot))
        assertEquals(0 to 1, migration().move(listOf(link)))
        assertEquals("{\"pack\":\"demo\"}", packFile.readText())
        assertTrue(link.exists())
        assertTrue(externalDir.listFiles()!!.isEmpty())
    }

    @Test
    fun `save folder setting resolves the app folder and the old private folder to the current default`() {
        val default = "file:///storage/emulated/0/Android/data/io.legato.ryz/files/books"
        val legacyPath = "/data/user/0/io.legato.ryz/files/books"
        val legacyUri = "file:///data/user/0/io.legato.ryz/files/books"

        // 未设置保持未设置；哨兵值与旧版本写入的私有目录都跟随当前默认目录。
        assertNull(resolveBookFolder(null, legacyPath, legacyUri, default))
        assertEquals(default, resolveBookFolder(LocalBookStorage.APP_FOLDER, legacyPath, legacyUri, default))
        assertEquals(default, resolveBookFolder(legacyPath, legacyPath, legacyUri, default))
        assertEquals(default, resolveBookFolder(legacyUri, legacyPath, legacyUri, default))
        // 用户自选的目录原样保留，不被迁移逻辑改写。
        val custom = "content://com.android.externalstorage.documents/tree/primary%3ABooks"
        assertEquals(custom, resolveBookFolder(custom, legacyPath, legacyUri, default))
        // 子目录不是书籍目录本身，不能被当成旧私有目录重定向。
        assertEquals(
            "$legacyPath/sub",
            resolveBookFolder("$legacyPath/sub", legacyPath, legacyUri, default)
        )
    }

    @Test
    fun `default folder falls back to the private folder when external storage is unavailable`() {
        assertEquals(externalDir, defaultBookDirectory(legacyDir, externalDir))
        // 目标目录尚未创建但父目录可写：仍选外部目录，迁移时再创建。
        val notCreated = File(externalDir.parentFile, "not-created")
        assertEquals(notCreated, defaultBookDirectory(legacyDir, notCreated))
        // 外部存储不可用，或目标位置被同名文件占用：回退到旧的私有目录。
        assertEquals(legacyDir, defaultBookDirectory(legacyDir, null))
        val occupied = File(externalDir.parentFile, "occupied").apply { writeText("file") }
        assertEquals(legacyDir, defaultBookDirectory(legacyDir, occupied))
    }

    @Test
    fun `the old path only resolves to a copy that matches the recorded digest`() {
        val source = legacyFile("book.txt", "original")
        val destination = temp.newFolder("destination")
        var recorded: String? = null
        assertTrue(movePrivateBook(source, destination) { recorded = it; true })

        val moved = destination.resolve(source.name)
        assertEquals(moved, findMovedBookCopy(source, destination, recorded))
        // 没有映射、目标缺失或副本被改动时都不认领同名文件。
        assertNull(findMovedBookCopy(source, destination, null))
        assertNull(findMovedBookCopy(source, destination, "0".repeat(64)))
        assertNull(findMovedBookCopy(source, null, recorded))
        moved.writeText("replaced")
        assertNull(findMovedBookCopy(source, destination, recorded))
    }
}
