package io.legado.app.model.localBook

import android.net.Uri
import cn.hutool.crypto.digest.DigestUtil
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.cacheLocalUri
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.LocalConfig
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * 恢复得到的本地书籍副本与本机书架条目的绑定关系（上游 #1514 的 fork 适配）。
 *
 * 数据安全约束：
 * - 绑定只保存在本机 LocalConfig，不随备份导出；备份包里的任何路径都不会被当作写入目标，
 *   副本只会新建在应用外部目录的书籍子目录（[LocalBookStorage.externalDir]）中。
 * - 副本文档按 SHA-256 校验后才发布，文件名带随机串且不覆盖已有文件；
 *   之后读取时摘要不一致即视为副本已更改，不静默认领同名文件。
 * - 书架条目的 [Book.bookUrl] 保持不变，阅读进度、书签等按 `bookUrl` 关联的数据不受影响。
 */
internal object RestoredLocalBooks {
    private fun id(url: String) = DigestUtil.sha256Hex(url.toByteArray())
    fun id(book: Book) = id(book.bookUrl)
    private fun key(book: Book) = "restoredBook:${id(book)}"
    private fun ownerKey(name: String) = "restoredBookOwner:$name"
    private val activeImport = ThreadLocal<Pair<String, Uri>>()

    fun hasMapping(book: Book) = book.isLocal && LocalConfig.contains(key(book))

    // An archive without the file cannot prove ownership of a retained copy. Compare the
    // current shelf metadata so a title or author edited since the last restore still works.
    fun checkMetadataRestore(book: Book) {
        if (!LocalConfig.contains(key(book))) return
        val current = appDb.bookDao.getBook(book.bookUrl)
        check(current != null && current.isLocal && book.isLocal &&
            current.originName == book.originName && current.name == book.name && current.author == book.author
        ) { "无法确认备份书籍与本机恢复的文件一致：${book.name}" }
    }

    fun selectedUri(book: Book): Uri? = activeImport.get()?.takeIf { it.first == book.bookUrl }?.second

    fun matchesMapping(book: Book, uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val file = uri.path?.let(::File) ?: return false
        return file.parentFile == LocalBookStorage.externalDir && file.isFile &&
            LocalConfig.getString(ownerKey(file.name), null) == book.bookUrl
    }

    fun verifiedFile(book: Book): File? {
        val record = LocalConfig.getString(key(book), null) ?: return null
        val (digest, name) = parseRestoredCopyRecord(record) ?: return null
        if (LocalConfig.getString(ownerKey(name), null) != book.bookUrl) return null
        val file = LocalBookStorage.externalDir?.resolve(name) ?: return null
        return runCatching {
            file.takeIf { it.isRegularBookFile() && it.digest() == digest }
        }.getOrNull()
    }

    fun owner(file: File): Book? {
        val url = LocalConfig.getString(ownerKey(file.name), null) ?: return null
        return appDb.bookDao.getBook(url)?.takeIf { it.isLocal && verifiedFile(it) == file }
    }

    private fun directlyOwned(file: File) =
        appDb.bookDao.has(file.path) || appDb.bookDao.has(Uri.fromFile(file).toString())

    // The original URL can be imported again after removal. Parse the selected file, then
    // drop the previous binding only after the new import succeeds.
    fun readImport(book: Book, uri: Uri, read: () -> Unit) {
        if (!hasMapping(book)) return read()
        LocalBook.withParserCacheInvalidated(book) {
            activeImport.set(book.bookUrl to uri)
            try {
                read()
            } finally {
                activeImport.remove()
            }
        }
    }

    @Synchronized
    fun imported(book: Book, uri: Uri) {
        val previous = LocalConfig.getString(key(book), null)
        val name = uri.lastPathSegment?.takeIf {
            uri.scheme == "file" && uri.path?.let(::File)?.parentFile == LocalBookStorage.externalDir
        }
        val priorOwner = name?.let { LocalConfig.getString(ownerKey(it), null) }
        if (previous == null && priorOwner == null) return
        val editor = LocalConfig.edit()
        if (previous != null) {
            editor.remove(key(book)).remove(ownerKey(previous.substringAfter(':')))
        }
        if (priorOwner != null && name != null && priorOwner != book.bookUrl) {
            // A retained copy is now a direct import. A later restore must allocate a new file.
            editor.remove(ownerKey(name))
            if (!appDb.bookDao.has(priorOwner)) {
                editor.remove("restoredBook:${id(priorOwner)}")
            }
        }
        check(editor.commit()) { "无法更新书籍路径" }
        invalidate(book)
        book.cacheLocalUri(uri)
    }

    @Synchronized
    fun delete(book: Book): Boolean {
        if (!hasMapping(book)) return false
        book.removeLocalUriCache()
        val file = verifiedFile(book) ?: return true
        if (!directlyOwned(file) && file.delete()) {
            LocalConfig.edit().remove(key(book)).remove(ownerKey(file.name)).apply()
        }
        return true
    }

    /**
     * 把恢复出的副本安装到应用书籍目录并登记本机映射。
     *
     * [onCreated] 在每个新副本发布后立即回调（文件与摘要），供调用方登记撤销动作；
     * 安装过程中失败时只清理本次新建的副本，不触碰其它书籍或已被改动的文件。
     */
    @Synchronized
    fun install(copies: Map<Book, File>, onCreated: ((File, String) -> Unit)? = null) {
        if (copies.isEmpty()) return
        val root = checkNotNull(LocalBookStorage.externalDir) { "书籍保存目录不可用" }
        check((root.isDirectory || root.mkdirs()) && root.isDirectChild())
        val editor = LocalConfig.edit()
        val created = mutableMapOf<File, String>()
        val replaced = mutableListOf<Book>()
        try {
            for ((book, payload) in copies) {
                val digest = payload.digest()
                val previous = LocalConfig.getString(key(book), null)
                val current = if (previous?.substringBefore(':') == digest) verifiedFile(book) else null
                if (current != null && !directlyOwned(current)) {
                    book.latestChapterTime = maxOf(book.latestChapterTime, current.lastModified())
                    continue
                }
                val file = copyVerified(root, book, payload, digest)
                created[file] = digest
                onCreated?.invoke(file, digest)
                book.latestChapterTime = maxOf(book.latestChapterTime, file.lastModified())
                if (appDb.bookDao.has(book.bookUrl)) replaced.add(book)
                previous?.let { editor.remove(ownerKey(it.substringAfter(':'))) }
                editor.putString(key(book), "$digest:${file.name}")
                    .putString(ownerKey(file.name), book.bookUrl)
            }
            if (created.isNotEmpty()) check(editor.commit()) { "无法保存书籍路径" }
        } catch (error: Throwable) {
            // Only discard files created here. Never remove another book or an edited copy.
            created.forEach { (file, digest) ->
                runCatching { if (file.isRegularBookFile() && file.digest() == digest) file.delete() }
            }
            throw error
        }
        // A replacement can have different byte offsets even if its title and URL are unchanged.
        replaced.forEach { appDb.bookChapterDao.delByBook(it.bookUrl) }
        copies.keys.forEach(::invalidate)
    }

    /** 复制并校验单个副本：先写临时文件并 fsync，摘要一致后才以唯一文件名发布，不覆盖已有文件。 */
    internal fun copyVerified(root: File, book: Book, payload: File, digest: String): File {
        val file = root.resolve(restoredCopyFileName(book.originName, UUID.randomUUID().toString()))
        val temp = File.createTempFile(".restore-", ".tmp", root)
        try {
            payload.inputStream().use { input ->
                temp.outputStream().use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(temp.digest() == digest) { "书籍副本校验失败" }
            if (book.latestChapterTime > 0) temp.setLastModified(book.latestChapterTime)
            // 不带 REPLACE_EXISTING：目标已存在时直接失败，绝不覆盖其它书籍的文件。
            Files.move(temp.toPath(), file.toPath())
            return file
        } finally {
            temp.delete()
        }
    }

    private fun invalidate(book: Book) {
        LocalBook.withParserCacheInvalidated(book) { book.removeLocalUriCache() }
        if (book.originName.endsWith(".txt", true)) synchronized(TextFile) { TextFile.clear() }
    }
}

/** 恢复副本允许保留的书籍扩展名。 */
private val restoredBookSuffixes = setOf("txt", "epub", "pdf", "mobi", "azw", "azw3", "umd")

/**
 * 本机映射记录 `摘要:文件名` 的解析。文件名必须是单个路径段：记录中一旦出现目录分隔符、
 * `.` 或 `..` 就视为无效，调用方不据此拼接任何路径。
 */
internal fun parseRestoredCopyRecord(record: String): Pair<String, String>? {
    val separator = record.indexOf(':')
    if (separator <= 0 || separator == record.length - 1) return null
    val digest = record.substring(0, separator)
    val name = record.substring(separator + 1)
    if (name != File(name).name || name in setOf("", ".", "..")) return null
    return digest to name
}

/**
 * 恢复副本的文件名：书名中的路径分隔符、Windows 保留字符与控制字符替换为下划线并截断，
 * 后缀只保留支持的书籍扩展名，再附加随机串保证不与已有文件重名。
 */
internal fun restoredCopyFileName(originName: String, token: String): String {
    val suffix = originName.substringAfterLast('.', "").takeIf { it.lowercase() in restoredBookSuffixes }
    val title = originName.substringBeforeLast('.')
        .take(44)
        .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
    return "$title ($token)" + (suffix?.let { ".$it" } ?: "")
}
