package io.legado.app.help.storage

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.model.localBook.digest
import io.legado.app.model.localBook.isRegularBookFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** 备份包中存放本地书籍原文件副本的目录名。 */
internal const val localBookBackupDirectory = "localBooks"

/**
 * 备份包内某个书架条目的副本路径。文件名只由 `bookUrl` 的 SHA-256 决定，
 * 书架记录中的路径、文件名都不会进入备份包的条目名，因此不存在路径穿越。
 */
internal fun File.payload(book: Book) = resolve("${RestoredLocalBooks.id(book)}.bin")

// Device-local only. An older shelf-only import may never have had a file here.
private const val backedUpBookIds = "backedUpLocalBookIds"

internal fun rememberLocalBookBackup(ids: Set<String>) {
    LocalConfig.edit().putStringSet(backedUpBookIds, ids).apply()
}

/**
 * 把书架中本地书籍的原文件复制到备份工作目录。
 *
 * 只有应用管理目录（内部 `files/books` 与应用外部目录下的 `books`）中、文件名与书架记录一致的
 * 在架本地书才会被收录；其它目录（包括扩展包目录、缓存目录、用户自选目录）中的文件一律不读取。
 * 任一文件缺失、为空或复制不完整都会抛出异常使本次备份失败，上一份已发布的备份不受影响。
 */
internal suspend fun stageLocalBookBackup(books: List<Book>, root: File): Set<String> {
    val previous = LocalConfig.getStringSet(backedUpBookIds, null).orEmpty()
    val copies = books.asSequence().filter { it.isLocal && !it.isNotShelf }.mapNotNull { book ->
        val file = LocalBookStorage.managedCopy(book)
        check(file != null || RestoredLocalBooks.id(book) !in previous) {
            "上次备份的本地书籍文件缺失，请检查保存目录：${book.name}"
        }
        file?.let { book to it }
    }.toList()
    if (copies.isEmpty()) return emptySet()
    val bytes = copies.fold(0L) { total, (_, file) -> Math.addExact(total, file.length()) }
    require(root.usableSpace >= Math.addExact(Math.multiplyExact(bytes, 2L), MIN_FREE_SPACE_BYTES)) {
        "本地书籍备份空间不足"
    }
    val directory = root.resolve(localBookBackupDirectory)
    check(directory.mkdir())
    for ((book, file) in copies) {
        currentCoroutineContext().ensureActive()
        val copy = directory.payload(book)
        val length = file.length()
        check(
            length > 0 && file.isRegularBookFile() &&
                file.copyTo(copy).length() == length && file.length() == length
        ) {
            "本地书籍复制失败"
        }
    }
    return copies.mapTo(hashSetOf()) { (book, _) -> RestoredLocalBooks.id(book) }
}

/** 恢复本地书籍副本所需的额外空间；本机忽略本地书时不占用。 */
internal fun localBookRestoreBytes(root: File): Long {
    if (BackupConfig.ignoreLocalBook) return 0
    val files = root.resolve(localBookBackupDirectory).listFiles() ?: return 0
    return files.fold(0L) { total, file -> Math.addExact(total, file.length()) }
}

/**
 * 校验并安装备份中的本地书籍副本。
 *
 * 所有校验都在改动书架与文件之前完成：副本不是普通文件、为空、与书架中已有条目冲突
 * （同路径但书名或作者不同、同名同作者的其它书籍）时抛出异常，本次恢复整体失败，
 * 不覆盖任何已有文件。
 *
 * [snapshot] 由恢复流程传入：本机映射与本次新建的副本先登记撤销动作，
 * 数据库事务提交之前失败或被取消时，映射还原、新建副本被删除。
 */
internal fun restoreLocalBooks(
    books: List<Book>,
    root: File,
    snapshot: RestoreStateSnapshot? = null,
) {
    val directory = root.resolve(localBookBackupDirectory).takeIf { it.isDirectory }
    val copies = linkedMapOf<Book, File>()
    for (book in books) {
        if (book.bookUrl.isBlank()) continue
        val payload = if (book.isLocal && !book.isNotShelf) directory?.payload(book) else null
        if (payload == null || !payload.exists()) {
            RestoredLocalBooks.checkMetadataRestore(book)
            continue
        }
        check(payload.isRegularBookFile() && payload.length() > 0) { "备份书籍文件无效" }
        // The same path on two devices can refer to different books.
        val existing = appDb.bookDao.getBook(book.bookUrl)
        if (existing == null) {
            check(!appDb.bookDao.has(book.name, book.author)) {
                "书架中已存在同名同作者的其他书籍：${book.name}"
            }
        } else {
            check(existing.isLocal && existing.name == book.name && existing.author == book.author) {
                "书架中已有其他书籍使用此路径：${book.name}"
            }
        }
        copies[book] = payload
    }
    if (copies.isEmpty()) return
    val identities = copies.keys.map { it.name to it.author }.toSet()
    check(identities.size == copies.size && books.count {
        (it.name to it.author) in identities || it in copies
    } == copies.size) { "备份书籍存在书架冲突" }
    snapshot?.let {
        // 本机映射保存在 LocalConfig：改动前先登记，回滚时整体还原为恢复前的映射。
        it.editPreferences(LocalConfig) { }
    }
    RestoredLocalBooks.install(copies) { file, digest ->
        snapshot?.onRollback("恢复的本地书籍副本") {
            // 只删除本次恢复新建、且内容未被改动的副本。
            runCatching {
                if (file.isRegularBookFile() && file.digest() == digest) file.delete()
            }
        }
    }
}
