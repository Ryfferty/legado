package io.legado.app.model.localBook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1504 默认书籍目录迁移的界面与源码契约（上游同步修复计划 v2 D10）。
 *
 * JVM 单测不能弹出真实的确认对话框，这里钉住接线：迁移只由「其它设置」入口在用户
 * 点击确定后触发，取消只是关闭对话框；迁移源是旧私有书籍目录并显式排除扩展包目录；
 * 书架条目的 `bookUrl` 不因迁移改写；B 批的扩展包内容探测仍先于本地书导入。
 * 运行期行为由 [LocalBookStorageTest] 与 [LocalBookMigrationSafetyTest] 覆盖，
 * 对话框交互与设备上的迁移流程需要设备测试（本提交未运行）。
 */
class LocalBookMigrationContractTest {

    @Test
    fun `legacy books move only after the user confirms and the confirmation can be cancelled`() {
        val fragment = projectFile(
            "src/main/java/io/legado/app/ui/config/OtherConfigFragment.kt"
        )
        val click = fragment
            .substringAfter("findPreference<Preference>(KEY_MOVE_LEGACY_BOOKS)")
            .substringBefore("upPreferenceSummary(PreferKey.checkSource")
        // 旧目录没有文件时不显示入口。
        assertTrue(
            click.contains("isVisible = LocalBookStorage.legacyDir.list()?.isNotEmpty() == true")
        )
        // 点击入口先显示包含目标路径的确认对话框。
        val confirm = click.substringAfter("alert(").substringBefore("okButton")
        assertTrue(confirm.contains("R.string.move_legacy_books_confirm"))
        assertTrue(confirm.contains("destination.path"))
        // 迁移只在确认框的确定按钮里触发；取消按钮与外部点击只关闭对话框。
        assertTrue(click.contains("okButton { viewModel.moveLegacyBooks() }"))
        assertTrue(click.contains("cancelButton()"))
        assertEquals(1, Regex("moveLegacyBooks\\(\\)").findAll(fragment).count())
    }

    @Test
    fun `nothing else triggers the migration automatically`() {
        val main = sequenceOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull(File::isDirectory) ?: error("Missing app/src/main/java")
        // 启动、导入、备份、恢复、MCP/Web 都不得调用迁移：真正执行迁移的
        // LocalBookStorage.moveLegacyBooks() 只允许出现在设置页模型中。
        val references = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { "LocalBookStorage.moveLegacyBooks(" in it.readText() }
            .map { it.relativeTo(main).path.replace(File.separatorChar, '/') }
            .toList()
        assertEquals(listOf("io/legado/app/ui/config/ConfigViewModel.kt"), references.sorted())
        // 设置页对该方法的引用也只有确认框的确定按钮这一处。
        val callers = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { "viewModel.moveLegacyBooks()" in it.readText() }
            .map { it.relativeTo(main).path.replace(File.separatorChar, '/') }
            .toList()
        assertEquals(listOf("io/legado/app/ui/config/OtherConfigFragment.kt"), callers.sorted())
        val viewModel = projectFile("src/main/java/io/legado/app/ui/config/ConfigViewModel.kt")
        assertTrue(viewModel.contains("LocalBookStorage.moveLegacyBooks()"))
        // 结果提示同时报告已迁移与保留在旧目录的数量。
        assertTrue(viewModel.contains("R.string.move_legacy_books_result"))
        assertTrue(viewModel.contains("R.string.move_legacy_books_unavailable"))
    }

    @Test
    fun `the migration source is the legacy book folder and excludes the pack folder`() {
        val storage = projectFile(
            "src/main/java/io/legado/app/model/localBook/LocalBookStorage.kt"
        )
        assertTrue(storage.contains("File(appCtx.filesDir, BOOKS_DIR_NAME)"))
        assertTrue(
            storage.contains("PackStorageLayout.fromHostFilesDir(appCtx.filesDir).packsRoot")
        )
        assertTrue(storage.contains("excludedRoot = packsRoot"))
        assertTrue(storage.contains("isLegacyBookMigrationSource(source, legacyDir, excludedRoot)"))
        // 只复制普通文件；目标已存在时不覆盖，不使用 REPLACE_EXISTING。
        assertTrue(storage.contains("if (!destination.isDirectChild() || target.exists()) return false"))
        assertFalse(storage.contains("StandardCopyOption.REPLACE_EXISTING"))
        // 旧文件在副本校验、映射提交和旧文件未变化检查之后才删除。
        val move = storage.substringAfter("internal fun movePrivateBook(")
        assertTrue(move.contains("if (!record(digest)"))
        assertTrue(move.indexOf("record(digest)") < move.indexOf("source.delete()"))
        assertTrue(move.contains("Files.move(temp.toPath(), target.toPath())"))
    }

    @Test
    fun `reading or reopening a moved legacy book keeps its bookUrl`() {
        val extensions = projectFile(
            "src/main/java/io/legado/app/help/book/BookExtensions.kt"
        )
        val localUri = extensions
            .substringAfter("fun Book.getLocalUri(): Uri")
            .substringBefore("fun Book.getArchiveUri(): Uri?")
        assertTrue(localUri.contains("LocalBookStorage.legacyFile(this)?.let { source ->"))
        assertTrue(localUri.contains("if (LocalBookStorage.wasMoved(source))"))
        assertTrue(localUri.contains("LocalBookStorage.resolveMovedFile(source) ?: return uri"))
        // 只更新运行时 URI 缓存，不改写 bookUrl。
        assertFalse(localUri.contains("bookUrl ="))
        val archiveUri = extensions
            .substringAfter("fun Book.getArchiveUri(): Uri?")
            .substringBefore("fun Book.cacheLocalUri(uri: Uri)")
        assertTrue(archiveUri.contains("LocalBookStorage.legacyFile(this) != null"))
        assertTrue(archiveUri.contains("LocalBookStorage.resolveMovedFile(source)?.let(Uri::fromFile)"))

        val localBook = projectFile("src/main/java/io/legado/app/model/localBook/LocalBook.kt")
        val importFile = localBook
            .substringAfter("fun importFile(uri: Uri, preview: Book? = null): Book")
            .substringBefore("fun previewImportFile(uri: Uri): Book")
        // 打开已迁移的副本时返回既有书架条目，而不是按新路径重复导入。
        assertTrue(importFile.contains("LocalBookStorage.movedBookAt(bookUrl)?.let { return it }"))
        assertTrue(
            importFile.indexOf("LocalBookStorage.movedBookAt(bookUrl)") <
                    importFile.indexOf("preview?.copy(bookUrl = bookUrl")
        )
        val deleteBook = localBook
            .substringAfter("fun deleteBook(book: Book, deleteOriginal: Boolean)")
            .substringBefore("suspend fun saveBookFile(")
        // 旧目录中的书只删除其自身（或已校验的副本），不按文件名到其它目录里查找删除。
        assertTrue(deleteBook.contains("if (LocalBookStorage.handleLegacyDeletion(book)) return"))
        assertTrue(deleteBook.indexOf("handleLegacyDeletion(book)") <
                deleteBook.indexOf("FileDoc.fromUri(book.getLocalUri(), false).delete()"))

        val activity = projectFile(
            "src/main/java/io/legado/app/ui/book/import/local/ImportBookActivity.kt"
        )
        val startRead = activity.substringAfter("override fun startRead(fileDoc: FileDoc)")
        assertTrue(startRead.contains("?: LocalBookStorage.movedBookAt(filePath)"))
        // 旧目录中的书与恢复得到的副本都不按文件名认领（后者见 LocalBookBackupSafetyTest）。
        assertTrue(
            startRead.contains(
                "?.takeUnless { LocalBookStorage.legacyFile(it) != null || RestoredLocalBooks.hasMapping(it) }"
            )
        )
    }

    @Test
    fun `pack content probing still runs before local book import`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/association/FileAssociationViewModel.kt"
        )
        val dispatch = viewModel
            .substringAfter("private suspend fun dispatchFile(")
            .substringBefore("fun importData(")
        assertTrue(dispatch.contains("if (isPackContent(fileDoc))"))
        assertTrue(dispatch.contains("packImportLive.postValue(fileDoc.uri)"))
        assertTrue(
            dispatch.indexOf("if (isPackContent(fileDoc))") <
                    dispatch.indexOf("prepareLocalBooks(listOf(fileDoc.uri), false)")
        )
        assertTrue(viewModel.contains("packImportLive.postValue(packDocs.single().uri)"))
        // 迁移副本的认领位于分享导入内部，不影响扩展包路由。
        val import = viewModel
            .substringAfter("fun importLocalBooks(directory: Uri?)")
            .substringBefore("private fun reportSharedImportError(")
        assertTrue(import.contains("appDb.bookDao.getBook(path) ?: LocalBookStorage.movedBookAt(path)"))
        assertFalse(dispatch.contains("LocalBookStorage"))
    }

    @Test
    fun `the app default folder choice stores a folder token instead of a fixed private path`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/book/import/BookSaveFolderDialog.kt"
        )
        assertTrue(dialog.contains("AppConfig.defaultBookTreeUri = LocalBookStorage.APP_FOLDER"))
        assertTrue(dialog.contains("onDefaultOrCancel(LocalBookStorage.defaultUri)"))
        assertFalse(dialog.contains("File(filesDir, \"books\")"))

        val appConfig = projectFile("src/main/java/io/legado/app/help/config/AppConfig.kt")
        assertTrue(
            appConfig.contains(
                "get() = LocalBookStorage.resolveFolder(" +
                        "appCtx.getPrefString(PreferKey.defaultBookTreeUri))"
            )
        )
    }

    @Test
    fun `migration strings and the settings entry exist`() {
        val preference = projectFile("src/main/res/xml/pref_config_other.xml")
        assertTrue(preference.contains("android:key=\"moveLegacyBooks\""))
        assertTrue(preference.contains("@string/move_legacy_books"))
        for (locale in listOf("values", "values-zh")) {
            val strings = projectFile("src/main/res/$locale/shared_local_books.xml")
            for (name in listOf(
                "move_legacy_books",
                "move_legacy_books_confirm",
                "move_legacy_books_result",
                "move_legacy_books_unavailable",
            )) {
                assertTrue("$locale/$name", Regex("name=\"$name\"").containsMatchIn(strings))
            }
        }
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("Missing project file: $pathInApp")
}
