package io.legado.app.help.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1514 本地书籍原文件备份/恢复的源码契约（上游同步修复计划 v2 D10、v1 I-12）。
 *
 * 钉住与 fork 既有契约的接线：本地书籍备份默认关闭且只在本机开启；备份只读取应用管理目录中的
 * 在架文件；恢复在数据库事务内、写入书架之前完成校验，新建副本与本机映射登记到恢复快照；
 * 备份与恢复都不接触扩展包目录、令牌与危险操作开关。运行期性质见 [LocalBookBackupSafetyTest]，
 * 解包限额见 `ArchivePathUtilsTest`，事务与快照本身见 `RestoreSnapshotTest`。
 */
class LocalBookBackupContractTest {

    @Test
    fun `local book backup is opt in and only enabled on this device`() {
        val config = projectFile("src/main/java/io/legado/app/help/storage/BackupConfig.kt")
        assertTrue(config.contains("internal const val localBookContentKey = \"backupLocalBooks\""))
        // 出现在备份内容列表中，且与标题列表一一对应。
        assertTrue(
            config.contains("bookshelfContentKey,\n        localBookContentKey,\n        annotationContentKey,")
        )
        assertTrue(
            config.contains(
                "appCtx.getString(R.string.backup_content_bookshelf),\n" +
                    "        appCtx.getString(R.string.backup_content_local_books),"
            )
        )
        // 勾选状态不随备份导出、也不随恢复改写：只能由用户在本机开启。
        val selection = config
            .substringAfter("internal val contentSelectionPrefKeys = contentKeys")
            .substringBefore("val contentTitles")
        assertTrue(
            selection.contains(
                "it == readingFontContentKey || it == localBookContentKey }"
            )
        )
        // 默认关闭：只有本机显式设为 false 才视为启用。
        val enabled = config.substringAfter("internal fun contentIsEnabled(key: String): Boolean {")
        assertTrue(
            enabled.contains(
                "if (key == readRecordCoverContentKey || key == readingFontContentKey || " +
                    "key == localBookContentKey) {\n            return ignoreConfig[key] == false"
            )
        )
    }

    @Test
    fun `backup only stages local books after the user opted in and records them after publishing`() {
        val backup = projectFile("src/main/java/io/legado/app/help/storage/Backup.kt")
        val body = backup.substringAfter("private suspend fun backup(")
        // 书架与本地书籍都已勾选且都启用时才收录。
        assertTrue(
            body.contains(
                "val includeLocalBooks = BackupConfig.localBookContentKey in selectedContentKeys &&\n" +
                    "            BackupConfig.localBookContentKey in enabledContentKeys &&\n" +
                    "            BackupConfig.bookshelfContentKey in selectedContentKeys &&\n" +
                    "            BackupConfig.bookshelfContentKey in enabledContentKeys"
            )
        )
        val stage = body.indexOf("val bookIds = if (includeLocalBooks) stageLocalBookBackup(books, File(backupPath)) else null")
        assertTrue(stage >= 0)
        // 副本在打包之前写入工作目录；备份失败时上一份已发布的备份不被替换。
        assertTrue(stage < body.indexOf("if (!ZipUtils.zipFiles(paths, workingZipFile.absolutePath)) return false"))
        assertTrue(stage < body.indexOf("copyBackup(workingZipFile, context.externalFiles, backupFileName)"))
        // 只有备份成功发布后才记录“上次备份包含哪些书籍文件”。
        val remember = body.indexOf("if (bookIds != null && !lanTransfer) rememberLocalBookBackup(bookIds)")
        assertTrue(remember > body.lastIndexOf("copyBackup(workingZipFile, File(path), backupFileName)"))
        assertTrue(remember < body.indexOf("if (uploadWebDav) {"))
        // 备份流程不接触扩展包目录、令牌与危险操作开关。
        for (text in listOf(backup, projectFile("src/main/java/io/legado/app/help/storage/Restore.kt"))) {
            assertFalse(text.contains("PACKS_DIR_NAME"))
            assertFalse(text.contains("\"packs\""))
            assertFalse(text.contains("jsSourceApiToken"))
            assertFalse(text.contains("webDangerousOps"))
        }
    }

    @Test
    fun `staging reads only managed shelf files and fails loudly on missing or broken files`() {
        val staging = projectFile("src/main/java/io/legado/app/help/storage/LocalBookBackup.kt")
        assertTrue(staging.contains("LocalBookStorage.managedCopy(book)"))
        assertTrue(staging.contains("filter { it.isLocal && !it.isNotShelf }"))
        // 上次备份含有的书籍文件这次缺失时直接失败，不发布缺文件的备份。
        assertTrue(
            staging.contains(
                "check(file != null || RestoredLocalBooks.id(book) !in previous) {\n" +
                    "            \"上次备份的本地书籍文件缺失，请检查保存目录：\${book.name}\""
            )
        )
        // 空文件、非普通文件或复制不完整都失败。
        assertTrue(
            staging.contains(
                "length > 0 && file.isRegularBookFile() &&\n" +
                    "                file.copyTo(copy).length() == length && file.length() == length"
            )
        )
        assertTrue(staging.contains("\"本地书籍复制失败\""))
        // 副本路径只由书架条目的摘要决定。
        assertTrue(staging.contains("resolve(\"\${RestoredLocalBooks.id(book)}.bin\")"))
        assertFalse(staging.contains("originName).bin"))
        for (text in listOf(staging, projectFile("src/main/java/io/legado/app/model/localBook/RestoredLocalBooks.kt"))) {
            assertFalse(text.contains("PACKS_DIR_NAME"))
            assertFalse(text.contains("\"packs\""))
            assertFalse(text.contains("jsSourceApiToken"))
            assertFalse(text.contains("webDangerousOps"))
            assertFalse(text.contains("builtin-tool-permissions"))
        }
    }

    @Test
    fun `managed copies come from the app book folders only`() {
        val storage = projectFile("src/main/java/io/legado/app/model/localBook/LocalBookStorage.kt")
        val managed = storage.substringAfter("fun managedCopy(book: Book): File?")
            .substringBefore("// Deletion cannot trust the reader's URI cache")
        // 自选目录（content://）与其它路径不读取。
        assertTrue(managed.contains("if (uri.scheme != \"file\") return null"))
        assertTrue(managed.contains("isManagedBookFile(file, book.originName, legacyDir, externalDir)"))
        // 已迁移的旧目录书籍按摘要校验后的副本收录。
        assertTrue(managed.contains("if (file.parentFile == legacyDir && wasMoved(file)) {"))
        assertTrue(managed.contains("checkNotNull(movedFile(file))"))
        // 恢复得到的副本必须与记录的摘要一致。
        assertTrue(managed.contains("checkNotNull(RestoredLocalBooks.verifiedFile(book))"))
        // 文件无效或无法读取时明确失败。
        assertTrue(
            managed.contains(
                "check(file.isRegularBookFile() && file.canRead() && file.length() > 0) {\n" +
                    "            \"本地书籍文件无效或无法读取：\${book.originName}\""
            )
        )
    }

    @Test
    fun `restore validates book copies inside the transaction before writing the bookshelf`() {
        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt")
        val database = restore
            .substringAfter("private suspend fun restoreDatabase(")
            .substringBefore("private inline fun <reified T> fileToListT(")
        val install = database.indexOf("if (!ignoreLocalBook) restoreLocalBooks(it, backupRoot, snapshot)")
        assertTrue(install >= 0)
        // 在事务内、进入恢复的取消检查之后，并且早于书架的任何写入。
        assertTrue(install > database.indexOf("val restoredBookUrls = hashSetOf<String>()\n        checkCancelled()"))
        assertTrue(install > database.indexOf("val ignoreLocalBook = BackupConfig.ignoreLocalBook"))
        assertTrue(install < database.indexOf("appDb.bookDao.upsertPreservingVariable(book)"))
        assertTrue(install < database.indexOf("appDb.bookDao.insert(*newBooks.toTypedArray())"))
        assertTrue(database.contains("checkCancelled: () -> Unit,\n        snapshot: RestoreStateSnapshot,"))
        // 事务体内不切换调度器。
        assertFalse(database.contains("withContext"))

        val localBooks = projectFile("src/main/java/io/legado/app/help/storage/LocalBookBackup.kt")
        val restoreBooks = localBooks.substringAfter("internal fun restoreLocalBooks(")
        // 校验全部在安装副本之前完成。
        val installCall = restoreBooks.indexOf("RestoredLocalBooks.install(copies)")
        assertTrue(installCall >= 0)
        assertTrue(restoreBooks.indexOf("check(payload.isRegularBookFile() && payload.length() > 0) { \"备份书籍文件无效\" }") < installCall)
        assertTrue(
            restoreBooks.indexOf("check(!appDb.bookDao.has(book.name, book.author)) {") < installCall
        )
        assertTrue(
            restoreBooks.indexOf(
                "check(existing.isLocal && existing.name == book.name && existing.author == book.author) {"
            ) < installCall
        )
        assertTrue(restoreBooks.indexOf(") { \"备份书籍存在书架冲突\" }") < installCall)
        // 没有副本时只核对书架元数据，不认领其它书籍的恢复副本。
        assertTrue(restoreBooks.contains("RestoredLocalBooks.checkMetadataRestore(book)"))
        // 本机映射先登记回滚，再安装副本；新建的副本逐个登记为回滚时删除。
        assertTrue(restoreBooks.indexOf("it.editPreferences(LocalConfig) { }") < installCall)
        assertTrue(
            restoreBooks.contains(
                "snapshot?.onRollback(\"恢复的本地书籍副本\") {\n" +
                    "            // 只删除本次恢复新建、且内容未被改动的副本。\n" +
                    "            runCatching {\n" +
                    "                if (file.isRegularBookFile() && file.digest() == digest) file.delete()\n" +
                    "            }\n" +
                    "        }"
            )
        )
    }

    @Test
    fun `restored copies are written to new files only and cleaned up when installation fails`() {
        val restored = projectFile("src/main/java/io/legado/app/model/localBook/RestoredLocalBooks.kt")
        val copy = restored.substringAfter("internal fun copyVerified(")
            .substringBefore("private fun invalidate(")
        // 目标文件名带随机串；移动时不使用覆盖选项，目标已存在即失败。
        assertTrue(copy.contains("restoredCopyFileName(book.originName, UUID.randomUUID().toString())"))
        assertTrue(copy.contains("Files.move(temp.toPath(), file.toPath())"))
        assertFalse(restored.contains("StandardCopyOption.REPLACE_EXISTING"))
        assertFalse(restored.contains("overwrite = true"))
        // 写入后校验摘要，失败时删除临时文件。
        assertTrue(copy.indexOf("output.fd.sync()") < copy.indexOf("check(temp.digest() == digest) { \"书籍副本校验失败\" }"))
        assertTrue(copy.indexOf("check(temp.digest() == digest)") < copy.indexOf("Files.move(temp.toPath(), file.toPath())"))
        assertTrue(copy.trimEnd().endsWith("} finally {\n            temp.delete()\n        }\n    }"))
        // 安装失败只清理本次新建且未被改动的副本。
        val install = restored.substringAfter("fun install(copies: Map<Book, File>, onCreated")
        assertTrue(install.contains("if (file.isRegularBookFile() && file.digest() == digest) file.delete()"))
        assertTrue(install.indexOf("onCreated?.invoke(file, digest)") < install.indexOf("check(editor.commit()) { \"无法保存书籍路径\" }"))
        // 映射记录中的文件名必须是单个路径段。
        assertTrue(restored.contains("parseRestoredCopyRecord(record) ?: return null"))
        assertTrue(restored.contains("val file = LocalBookStorage.externalDir?.resolve(name) ?: return null"))
    }

    @Test
    fun `restore unpacking is bounded and skips book copies the device does not restore`() {
        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt")
        val extract = restore.substringAfter("private fun extractBackup(")
            .substringBefore("suspend fun restoreLocked(")
        assertTrue(extract.contains("ZipUtils.unZipBackup("))
        assertTrue(extract.contains("val available = directory.usableSpace - MIN_FREE_SPACE_BYTES"))
        assertTrue(extract.contains("require(available > 0) { \"恢复空间不足\" }"))
        assertTrue(
            extract.contains(
                "if (lanTransfer) minOf(available, LAN_BACKUP_MAX_UNCOMPRESSED_BYTES) else available"
            )
        )
        assertTrue(extract.contains("if (lanTransfer) LAN_BACKUP_MAX_ENTRIES else Int.MAX_VALUE"))
        assertTrue(
            extract.contains(
                "{ entry -> !ignoreBooks || !entry.startsWith(\"\$localBookBackupDirectory/\") }"
            )
        )
        // 解包目录在恢复结束后清理，不留书籍副本；应用内恢复保持可取消。
        val unpacked = restore.substringAfter("private suspend fun restoreUnpacked(")
            .substringBefore("private suspend fun restore(")
        assertTrue(unpacked.indexOf("currentCoroutineContext().ensureActive()") >= 0)
        assertTrue(
            unpacked.indexOf("currentCoroutineContext().ensureActive()") <
                    unpacked.indexOf("val bookBytes = localBookRestoreBytes(root)")
        )
        assertTrue(unpacked.contains("includeBackgrounds = !BackupConfig.ignoreReadConfig, extraBytes = bookBytes"))
        assertTrue(restore.contains("finally {\n            FileUtils.delete(restorePath)"))
        val inApp = restore.substringAfter("suspend fun restore(context: Context, uri: Uri)")
            .substringBefore("suspend fun restoreOrThrow(")
        assertTrue(inApp.contains("restoreUnpacked(Backup.backupPath)"))
        assertTrue(inApp.contains("extractBackup(context, uri, Backup.backupPath, lanTransfer = false)"))
        assertEquals(2, Regex("if \\(it is CancellationException\\) throw it").findAll(inApp).count())
        assertTrue(inApp.contains("FileUtils.delete(Backup.backupPath)"))
    }

    @Test
    fun `reading a restored book keeps its bookUrl and never claims an archive by name`() {
        val extensions = projectFile("src/main/java/io/legado/app/help/book/BookExtensions.kt")
        val localUri = extensions.substringAfter("fun Book.getLocalUri(): Uri")
            .substringBefore("fun Book.getArchiveUri(): Uri?")
        assertTrue(localUri.contains("if (RestoredLocalBooks.hasMapping(this)) {"))
        assertTrue(localUri.contains("RestoredLocalBooks.verifiedFile(this)"))
        assertFalse(localUri.contains("bookUrl ="))
        val archiveUri = extensions.substringAfter("fun Book.getArchiveUri(): Uri?")
        assertTrue(archiveUri.contains("if (RestoredLocalBooks.hasMapping(this)) return null"))

        val localBook = projectFile("src/main/java/io/legado/app/model/localBook/LocalBook.kt")
        val deleteBook = localBook.substringAfter("fun deleteBook(book: Book, deleteOriginal: Boolean)")
            .substringBefore("suspend fun saveBookFile(")
        // 恢复得到的副本只按校验结果删除，不回退到按文件名查找。
        assertTrue(deleteBook.contains("if (RestoredLocalBooks.delete(book)) return"))
        assertTrue(deleteBook.indexOf("RestoredLocalBooks.delete(book)") < deleteBook.indexOf("handleLegacyDeletion(book)"))
        assertTrue(localBook.contains("RestoredLocalBooks.imported(book, uri)"))
    }

    @Test
    fun `local book backup strings exist`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = projectFile("src/main/res/$locale/backup_options.xml")
            assertTrue(strings.contains("name=\"backup_content_local_books\""))
            assertTrue(strings.contains("name=\"restored_local_book_unavailable\""))
        }
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("Missing project file: $pathInApp")
}
