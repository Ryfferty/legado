package io.legado.app.model.localBook

import android.net.Uri
import cn.hutool.crypto.digest.DigestUtil
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.LocalConfig
import io.legado.app.utils.parseToUri
import io.legado.pack.api.PackStorageLayout
import splitties.init.appCtx
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * 本地书籍的默认保存目录与旧私有目录迁移（上游 #1504 的 fork 适配）。
 *
 * 数据安全约束：
 * - 迁移只能由用户在「其它设置」中确认后触发；[moveLegacyBooks] 不在启动、导入、
 *   备份或恢复时被自动调用。
 * - 旧文件只在副本校验一致、映射提交成功且旧文件没有变化之后才删除；取消、同名冲突
 *   或任一步失败都保留旧文件。
 * - 书架条目的 [Book.bookUrl]（旧路径）保持不变，阅读进度、书签、段评等按 `bookUrl`
 *   关联的数据因此不受影响；阅读时通过 [resolveMovedFile] 找到已迁移的副本。
 * - 迁移只处理 `files/books` 的直接子文件。扩展包目录 `files/packs`
 *   （[PackStorageLayout.PACKS_DIR_NAME]）不是书籍目录，不参与迁移，也不会被读取或改动。
 */
internal object LocalBookStorage {
    // A choice of the app folder should follow the currently mounted app volume.
    const val APP_FOLDER = "legado:books"

    /** 旧版应用私有目录 `files/books`；新的默认位置是应用外部目录下的同名子目录。 */
    const val BOOKS_DIR_NAME = "books"

    /** 已迁移副本在 LocalConfig（本机配置，不随备份导出）中的映射键前缀，按旧文件名记录。 */
    const val MOVED_BOOK_KEY_PREFIX = "movedLocalBook:"

    val legacyDir get() = File(appCtx.filesDir, BOOKS_DIR_NAME)
    val externalDir get() = appCtx.getExternalFilesDir(null)?.resolve(BOOKS_DIR_NAME)
    val defaultUri: Uri get() = Uri.fromFile(defaultBookDirectory(legacyDir, externalDir))

    fun resolveFolder(value: String?): String? = resolveBookFolder(
        value = value,
        legacyPath = legacyDir.path,
        legacyUri = Uri.fromFile(legacyDir).toString(),
        defaultUri = defaultUri.toString(),
    )

    fun legacyFile(book: Book): File? {
        if (!book.isLocal) return null
        val uri = book.bookUrl.parseToUri()
        if (uri.scheme != "file") return null
        return uri.path?.let(::File)?.takeIf { it.parentFile == legacyDir }
    }

    // Backup must never invoke the reader's cross-directory or remote recovery paths.
    fun managedCopy(book: Book): File? {
        if (!book.isLocal || book.bookUrl.isBlank()) return null
        if (RestoredLocalBooks.hasMapping(book)) {
            return checkNotNull(RestoredLocalBooks.verifiedFile(book)) {
                appCtx.getString(R.string.restored_local_book_unavailable)
            }
        }
        val uri = book.bookUrl.parseToUri()
        if (uri.scheme != "file") return null
        val file = uri.path?.let(::File) ?: return null
        if (file.parentFile == legacyDir && wasMoved(file)) {
            return checkNotNull(movedFile(file)) { "迁移后的文件缺失或已更改：${book.originName}" }
        }
        if (!isManagedBookFile(file, book.originName, legacyDir, externalDir)) return null
        // Older bookshelf-only backups may refer to a path absent on this device.
        if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        check(file.isRegularBookFile() && file.canRead() && file.length() > 0) {
            "本地书籍文件无效或无法读取：${book.originName}"
        }
        return file
    }

    // Deletion cannot trust the reader's URI cache or its cross-device filename search.
    fun handleLegacyDeletion(book: Book): Boolean {
        val source = legacyFile(book) ?: return false
        book.removeLocalUriCache()
        if (wasMoved(source)) {
            movedFile(source)?.delete()
        } else if (source.isRegularBookFile()) {
            source.delete()
        }
        return true
    }

    internal fun key(file: File) = "$MOVED_BOOK_KEY_PREFIX${file.name}"
    fun wasMoved(source: File) = LocalConfig.contains(key(source))

    // A missing old path alone is never proof that a same-named file belongs to this book.
    private fun movedFile(source: File): File? =
        findMovedBookCopy(source, externalDir, LocalConfig.getString(key(source), null))

    fun resolveMovedFile(source: File): File? {
        movedFile(source)?.let { return it }
        if (externalDir == null) throw NoStackTraceException("书籍保存目录不可用")
        if (source.exists() || externalDir?.resolve(source.name)?.exists() == true) {
            throw NoStackTraceException("迁移后的文件已更改，请重新选择书籍文件")
        }
        return null
    }

    private fun owner(source: File): Book? = appDb.bookDao.getBook(source.path)
        ?: appDb.bookDao.getBook(Uri.fromFile(source).toString())

    fun movedBookAt(path: String): Book? {
        val file = File(path)
        if (!file.isAbsolute || file.parentFile != externalDir) return null
        RestoredLocalBooks.owner(file)?.let { return it }
        val source = legacyDir.resolve(file.name)
        return owner(source)?.takeIf { movedFile(source) == file }
    }

    // Only called after explicit confirmation. Include private copies already removed from the shelf.
    @Synchronized
    fun moveLegacyBooks(sources: Array<File> = checkNotNull(legacyDir.listFiles())): Pair<Int, Int> {
        val destination = checkNotNull(externalDir)
        // 扩展包目录与书籍目录是 filesDir 下的两个兄弟目录；显式排除，保证包文件永不参与迁移。
        val packsRoot = PackStorageLayout.fromHostFilesDir(appCtx.filesDir).packsRoot
        return LegacyBookMigration(
            legacyDir = legacyDir,
            destination = destination,
            owner = ::owner,
            wasMoved = ::wasMoved,
            record = { source, digest ->
                LocalConfig.edit().putString(key(source), digest).commit()
            },
            onMoved = { book ->
                LocalBook.withParserCacheInvalidated(book) { book.removeLocalUriCache() }
            },
            onError = { AppLog.put("迁移旧书籍失败", it) },
            excludedRoot = packsRoot,
        ).move(sources.asList())
    }
}

/** 默认书籍目录：应用外部目录可用且可写时使用它，否则回退到旧的私有目录。 */
internal fun defaultBookDirectory(legacyDir: File, externalDir: File?): File =
    externalDir?.takeIf {
        if (it.exists()) it.isDirectory && it.canWrite() else it.parentFile?.canWrite() == true
    } ?: legacyDir

/**
 * 把保存位置设置解析为实际目录。
 *
 * 未设置时保持未设置；[LocalBookStorage.APP_FOLDER] 哨兵值以及旧版本写入的私有目录
 * （路径或 `file://` 形式）都解析为当前默认目录，其余自定义目录原样返回。
 */
internal fun resolveBookFolder(
    value: String?,
    legacyPath: String,
    legacyUri: String,
    defaultUri: String,
): String? = when (value) {
    null -> null
    LocalBookStorage.APP_FOLDER, legacyPath, legacyUri -> defaultUri
    else -> value
}

/**
 * 已迁移副本必须位于目标目录、是普通文件且摘要与迁移时记录的一致，否则视为不存在。
 */
internal fun findMovedBookCopy(source: File, externalDir: File?, digest: String?): File? {
    if (digest == null || externalDir == null) return null
    val file = externalDir.resolve(source.name)
    return runCatching {
        file.takeIf { it.isRegularBookFile() && it.digest() == digest }
    }.getOrNull()
}

/**
 * 迁移候选必须是 [legacyDir] 的直接子文件；落在 [excludedRoot]（扩展包目录）内的路径一律拒绝。
 */
internal fun isLegacyBookMigrationSource(
    source: File,
    legacyDir: File,
    excludedRoot: File? = null,
): Boolean {
    val name = source.name
    if (name == "." || name == "..") return false
    if (source.parentFile != legacyDir) return false
    if (excludedRoot != null) {
        val root = runCatching { excludedRoot.canonicalFile }.getOrNull() ?: return false
        val candidate = runCatching { source.canonicalFile }.getOrNull() ?: return false
        if (candidate.toPath().startsWith(root.toPath())) return false
    }
    return true
}

/**
 * 旧私有目录迁移的纯文件系统流程，不依赖 Android Context、数据库和 SharedPreferences，
 * 数据安全性质可在 JVM 单测中验证。
 *
 * 对每个候选文件依次判定：必须是旧书籍目录的直接子文件且不在 [excludedRoot] 之内；
 * 目标路径不能已被其它书籍占用；旧路径上已有书籍且登记过迁移时不重复迁移。
 * 复制、校验与删除顺序见 [movePrivateBook]：只有副本发布、校验、映射提交全部成功后
 * 才删除旧文件。任一文件失败只影响该文件，旧文件保留，已成功的其它文件不回滚。
 */
internal class LegacyBookMigration(
    private val legacyDir: File,
    private val destination: File,
    private val owner: (File) -> Book?,
    private val wasMoved: (File) -> Boolean,
    private val record: (File, String) -> Boolean,
    private val onMoved: (Book) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val excludedRoot: File? = null,
) {
    /** 返回「已迁移的文件数」与「保留在旧目录的文件数」。 */
    fun move(sources: Collection<File>): Pair<Int, Int> {
        val moved = sources.count { source ->
            runCatching {
                if (!isLegacyBookMigrationSource(source, legacyDir, excludedRoot)) {
                    return@runCatching false
                }
                val target = destination.resolve(source.name)
                // A book already stored at the destination keeps its own file.
                if (owner(target) != null) return@runCatching false
                val book = owner(source)
                // A new file at the old path must not replace an existing book mapping.
                if (book != null && wasMoved(source)) return@runCatching false
                val success = movePrivateBook(source, destination) { digest ->
                    record(source, digest)
                }
                if (success && book != null) onMoved(book)
                success
            }.onFailure(onError).getOrDefault(false)
        }
        return moved to (sources.size - moved)
    }
}

/**
 * 备份只收录应用管理的书籍目录中的本地书文件：内部 `files/books` 或应用外部目录下的 `books`，
 * 且文件名必须与书架记录的原始文件名一致。其它目录（扩展包目录、缓存、用户自选目录等）一律不收录。
 */
internal fun isManagedBookFile(
    file: File,
    originName: String,
    legacyDir: File,
    externalDir: File?,
): Boolean {
    if (originName.isBlank() || file.name != originName) return false
    val parent = file.parentFile ?: return false
    return parent == legacyDir || (externalDir != null && parent == externalDir)
}

internal fun File.digest() = inputStream().use { DigestUtil.digester("SHA-256").digestHex(it) }

internal fun File.isDirectChild() = canonicalFile == File(parentFile!!.canonicalFile, name)

internal fun File.isRegularBookFile() = isFile && isDirectChild() && parentFile!!.isDirectChild()

internal fun movePrivateBook(source: File, destination: File, record: (String) -> Boolean): Boolean {
    if (!source.isRegularBookFile() || source.length() == 0L) return false
    if (!destination.isDirectory && !destination.mkdirs()) return false
    val target = destination.resolve(source.name)
    if (!destination.isDirectChild() || target.exists()) return false
    val temp = File.createTempFile(".moving-", ".tmp", destination)
    try {
        source.inputStream().use { input ->
            temp.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        temp.setLastModified(source.lastModified())
        val digest = source.digest()
        // Never request REPLACE_EXISTING. An interrupted move must leave the old file readable.
        Files.move(temp.toPath(), target.toPath())
        if (!target.isRegularBookFile() || target.digest() != digest) return false
        if (!record(digest) || !source.isRegularBookFile() || source.digest() != digest) return false
        return target.isRegularBookFile() && target.digest() == digest && source.delete()
    } finally {
        temp.delete()
    }
}
