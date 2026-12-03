package io.legado.app.help.pack

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.RelativePath
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 开发模式: 本地文件夹直载的暂存器。
 *
 * 只做一件事: 把作者选中的目录按导入协议写成一个临时 ZIP, 再交给
 * `PackManager.prepareImport` 的既有校验/确认/授权管线。目录直载与普通
 * ZIP 导入共用同一套暂存、revision 计算与覆盖提交逻辑, 不另开管线:
 *
 * * 包内文件集 = 所选目录中的普通文件; `pack.json` 必须在所选目录根下;
 * * 任意层级以 `.` 开头的条目与 `__MACOSX` 被忽略(编辑器/系统元数据),
 *   其余不能作为 [RelativePath] 的路径、符号链接、大小写歧义重复直接
 *   红牌报错, 不静默丢文件;
 * * 条目按相对路径排序写入; 解包后的 staging 文件集与目录一致, 因此预览
 *   和安装记录里的内容 SHA-256 就是"目录被包含文件集"的包内容哈希:
 *   内容不变则 revision 不变, 任一文件字节或相对路径变化都会产生新
 *   revision (覆盖 `pack.json` 与全部组件文件);
 * * 空目录不进入包, 也不影响 revision (框架哈希只覆盖文件)。
 *
 * 临时 ZIP 由调用方在预览结束后删除; 本类不注册后台任务、不监听目录、
 * 不持久化所选 URI。开发模式的进程内自动重载由 PackDevFolderWatcher 在
 * 用户显式导入提交后启动, 本类只负责一次性暂存。未被调用时零副作用。
 */
internal object PackDevFolderStager {

    /** 应用缓存目录下的开发模式暂存子目录, 与 PackImportDownloader 的 pack_import 并列。 */
    const val CACHE_DIR_NAME = "pack_dev_import"

    private const val TEMP_FILE_PREFIX = "pack_dev_"
    private const val TEMP_FILE_SUFFIX = ".zip"
    private const val ROOT_MANIFEST_ENTRY = "pack.json"
    private const val IGNORED_MACOS_DIR = "__MACOSX"
    private const val BUFFER_SIZE = 16 * 1024

    data class StagedFolder(
        val archive: File,
        val fileCount: Int,
        val totalBytes: Long,
        /** 被忽略的目录项数量; 被忽略目录的整棵子树只计一次。 */
        val ignoredEntries: Int,
    )

    /**
     * 入口: 把选择器返回的目录写成缓存中的临时 ZIP。
     *
     * 支持系统文件夹选择器的 `content://` 树与应用内选择器/手动输入返回的
     * `file://` 目录; 其他 scheme 直接红牌拒绝。系统选择器返回的应用自身
     * external files 目录已在 `HandleFileContract` 的守卫处被拒绝, 这里
     * 不再放宽。
     */
    fun stage(
        context: Context,
        uri: Uri,
        limits: PackResourceLimits = PackResourceLimits(),
    ): StagedFolder {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)
        if (!cacheDir.isDirectory && !cacheDir.mkdirs() && !cacheDir.isDirectory) {
            throw ioFailure("无法创建开发模式暂存目录: ${cacheDir.path}")
        }
        val target = try {
            File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, cacheDir)
        } catch (e: IOException) {
            throw ioFailure("无法创建开发模式临时 ZIP: ${e.message}", e)
        }
        try {
            return when (uri.scheme?.lowercase(Locale.ROOT)) {
                "file" -> {
                    val path = uri.path ?: throw unsupported("无法解析所选文件夹路径")
                    stageDirectory(File(path), target, limits)
                }

                "content" -> stageDocumentTree(context, uri, target, limits)
                else -> throw unsupported("开发模式只支持本地文件夹 (file/content URI)")
            }
        } catch (e: Exception) {
            if (!target.delete() && target.exists()) {
                e.addSuppressed(IOException("删除开发模式临时 ZIP 失败: ${target.name}"))
            }
            throw e
        }
    }

    /**
     * 纯 JVM 核心: 把 [root] 目录写成 [target] ZIP。供 [stage] 与 JVM 单测使用。
     *
     * 目录遍历只读普通文件; 不跟随符号链接, 不进入被忽略的条目。
     *
     * [canonicalPath] 是符号链接判定所用的 canonical 解析入口, 默认即
     * [File.getCanonicalPath]。Android/Linux 的 canonical 会解析符号链接;
     * Windows JVM 的 canonical 不解析 reparse point（JDK 21 实测仍返回链接
     * 自身路径）, 真实链接在该宿主上无法触发判定分支。单测可注入该入口来
     * 模拟 Android/Linux 的解析结果, 使 fail-closed 断言与宿主平台权限无关;
     * 生产调用一律使用默认值。
     */
    fun stageDirectory(
        root: File,
        target: File,
        limits: PackResourceLimits = PackResourceLimits(),
        canonicalPath: (File) -> String = { it.canonicalPath },
    ): StagedFolder {
        if (!root.isDirectory) {
            throw unsupported("所选路径不是文件夹: ${root.path}")
        }
        val collector = Collector(limits)
        collectFileTree(root, "", collector, canonicalPath)
        return writeArchive(collector, target, limits)
    }

    /** 开发模式暂存 ZIP 的删除结果; 调用方据此记录失败诊断, 不再静默忽略。 */
    enum class ArchiveDeleteResult {
        DELETED,
        ALREADY_MISSING,
        NOT_MANAGED,
        FAILED,
    }

    /**
     * 文件是否由 [stage] 在 [cacheDir] 中创建: 只认带暂存前缀/后缀且父目录
     * canonical 正好是开发模式缓存目录的文件。调用方不得据此删除任意用户文件。
     */
    fun isManagedArchive(archive: File, cacheDir: File): Boolean {
        if (!archive.isFile) return false
        if (!archive.name.startsWith(TEMP_FILE_PREFIX) ||
            !archive.name.endsWith(TEMP_FILE_SUFFIX)
        ) {
            return false
        }
        return runCatching {
            archive.canonicalFile.parentFile == cacheDir.canonicalFile
        }.getOrDefault(false)
    }

    /**
     * 删除 [stage] 生成的临时 ZIP, 把“删不掉/不是本类文件/已经不存在”分开
     * 报告。返回值只用于诊断, 是否继续导入由调用方决定。
     */
    fun deleteArchive(archive: File, cacheDir: File): ArchiveDeleteResult {
        if (!archive.exists()) return ArchiveDeleteResult.ALREADY_MISSING
        if (!isManagedArchive(archive, cacheDir)) return ArchiveDeleteResult.NOT_MANAGED
        return if (archive.delete() || !archive.exists()) {
            ArchiveDeleteResult.DELETED
        } else {
            ArchiveDeleteResult.FAILED
        }
    }

    private class Entry(
        val relative: String,
        val open: () -> InputStream,
    )

    /** 收集并预校验条目: 路径合法性、重复、文件数、单文件与总量上限。 */
    private class Collector(private val limits: PackResourceLimits) {
        val entries = ArrayList<Entry>()
        private val seen = HashSet<String>()
        private var declaredBytes = 0L
        var ignoredEntries = 0
            private set

        fun skipIgnored() {
            ignoredEntries++
        }

        fun add(relative: String, declaredLength: Long, open: () -> InputStream) {
            val parsed = RelativePath.parse(relative)
                ?: throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.MANIFEST_INVALID,
                        message = "开发目录中的路径不能作为扩展包相对路径: $relative",
                        path = relative,
                    )
                )
            if (!seen.add(parsed.value.lowercase(Locale.ROOT))) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.MANIFEST_INVALID,
                        message = "开发目录中存在大小写不明确的重复路径: $relative",
                        path = relative,
                    )
                )
            }
            if (entries.size >= limits.maxFileCount) {
                throw limitFailure("开发目录文件数超过 ${limits.maxFileCount} 个上限", relative)
            }
            if (declaredLength > limits.maxSingleFileBytes) {
                throw limitFailure("文件超过 ${limits.maxSingleFileBytes} 字节上限", relative)
            }
            if (declaredLength > 0L) {
                declaredBytes += declaredLength
                if (declaredBytes > limits.maxUncompressedBytes) {
                    throw limitFailure(
                        "开发目录内容超过 ${limits.maxUncompressedBytes} 字节上限",
                        relative,
                    )
                }
            }
            entries += Entry(parsed.value, open)
        }
    }

    private fun collectFileTree(
        directory: File,
        prefix: String,
        collector: Collector,
        canonicalPath: (File) -> String,
    ) {
        val children = directory.listFiles()
            ?: throw ioFailure("无法读取开发目录: ${directory.path}")
        children.sortedBy { it.name }.forEach { child ->
            val name = child.name
            if (isIgnoredDevEntry(name)) {
                collector.skipIgnored()
                return@forEach
            }
            val relative = if (prefix.isEmpty()) name else "$prefix/$name"
            ensureNotSymbolicLink(child, relative, canonicalPath)
            when {
                child.isDirectory -> collectFileTree(child, relative, collector, canonicalPath)
                child.isFile -> collector.add(relative, child.length()) {
                    try {
                        FileInputStream(child)
                    } catch (e: IOException) {
                        throw ioFailure("无法读取文件: $relative", e)
                    }
                }

                else -> throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.UNSUPPORTED,
                        message = "无法识别的目录项类型: $relative",
                        path = relative,
                    )
                )
            }
        }
    }

    private fun stageDocumentTree(
        context: Context,
        treeUri: Uri,
        target: File,
        limits: PackResourceLimits,
    ): StagedFolder {
        val root = try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (e: Exception) {
            throw ioFailure("无法打开所选文件夹: ${e.message}", e)
        } ?: throw unsupported("选择器没有返回可读取的文件夹")
        if (!root.isDirectory) {
            throw unsupported("所选项不是文件夹")
        }
        val collector = Collector(limits)
        collectDocumentTree(context.contentResolver, root, "", collector)
        return writeArchive(collector, target, limits)
    }

    private fun collectDocumentTree(
        resolver: ContentResolver,
        directory: DocumentFile,
        prefix: String,
        collector: Collector,
    ) {
        val children = try {
            directory.listFiles()
        } catch (e: Exception) {
            throw ioFailure("无法读取所选文件夹: ${e.message}", e)
        }
        children.sortedBy { it.name.orEmpty() }.forEach { child ->
            val name = child.name?.takeIf { it.isNotBlank() }
                ?: throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.MANIFEST_INVALID,
                        message = "无法读取文件夹项名称",
                        path = prefix.ifEmpty { "dev-folder" },
                    )
                )
            if (isIgnoredDevEntry(name)) {
                collector.skipIgnored()
                return@forEach
            }
            val relative = if (prefix.isEmpty()) name else "$prefix/$name"
            when {
                child.isDirectory -> collectDocumentTree(resolver, child, relative, collector)
                child.isFile -> collector.add(relative, child.length()) {
                    try {
                        resolver.openInputStream(child.uri)
                            ?: throw ioFailure("无法读取文件: $relative")
                    } catch (e: PackException) {
                        throw e
                    } catch (e: Exception) {
                        throw ioFailure("无法读取文件: $relative", e)
                    }
                }

                else -> throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.UNSUPPORTED,
                        message = "无法识别的文件夹项类型: $relative",
                        path = relative,
                    )
                )
            }
        }
    }

    private fun writeArchive(
        collector: Collector,
        target: File,
        limits: PackResourceLimits,
    ): StagedFolder {
        val entries = collector.entries
        if (entries.none { it.relative == ROOT_MANIFEST_ENTRY }) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.MANIFEST_INVALID,
                    message = "所选文件夹根目录缺少 pack.json; 请选择扩展包根目录",
                    path = ROOT_MANIFEST_ENTRY,
                )
            )
        }
        target.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw ioFailure("无法创建开发模式暂存目录: ${parent.path}")
            }
        }
        var totalBytes = 0L
        try {
            FileOutputStream(target).use { output ->
                ZipOutputStream(output).use { zip ->
                    entries.sortedBy { it.relative }.forEach { entry ->
                        zip.putNextEntry(ZipEntry(entry.relative))
                        entry.open().use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            var written = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                written += read
                                totalBytes += read
                                if (written > limits.maxSingleFileBytes) {
                                    throw limitFailure(
                                        "文件超过 ${limits.maxSingleFileBytes} 字节上限",
                                        entry.relative,
                                    )
                                }
                                if (totalBytes > limits.maxUncompressedBytes) {
                                    throw limitFailure(
                                        "开发目录内容超过 ${limits.maxUncompressedBytes} 字节上限",
                                        entry.relative,
                                    )
                                }
                                zip.write(buffer, 0, read)
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
            val archiveBytes = target.length()
            if (archiveBytes > limits.maxPackBytes) {
                throw limitFailure(
                    "打包后的 ZIP 超过 ${limits.maxPackBytes} 字节上限",
                    target.name,
                )
            }
        } catch (e: Exception) {
            if (!target.delete() && target.exists()) {
                e.addSuppressed(IOException("删除开发模式临时 ZIP 失败: ${target.name}"))
            }
            throw e
        }
        return StagedFolder(
            archive = target,
            fileCount = entries.size,
            totalBytes = totalBytes,
            ignoredEntries = collector.ignoredEntries,
        )
    }

    /** 开发目录的忽略规则: 任意层级以 `.` 开头, 以及 macOS 资源目录。 */
    internal fun isIgnoredDevEntry(name: String): Boolean =
        name.startsWith('.') || name == IGNORED_MACOS_DIR

    /**
     * fail-closed 的符号链接判定: 父目录取 canonical, 再拼文件名与 canonical
     * 路径比较; 这样 Android 应用数据目录这类祖先本身是链接时, 普通文件不会
     * 被误判为符号链接。
     *
     * 任意一次 canonical 解析失败都直接红牌, 不再返回“非链接”后继续按普通
     * 文件/目录遍历——否则无法证明安全的条目会被静默跟随。测试可注入
     * [canonicalPath] 覆盖解析失败分支。
     *
     * 平台差异: Android/Linux 的 canonical 会把符号链接解析到目标, 判定因此
     * 生效; Windows JVM 的 [File.getCanonicalPath] 不解析 reparse point
     * （JDK 21 对文件/目录符号链接与 junction 均返回链接自身路径）, 真实
     * 链接在该宿主上不会走到本判定的红牌分支。JVM 单测通过注入模拟
     * Android/Linux 的解析结果来断言 fail-closed, 不改变生产默认行为。
     */
    internal fun ensureNotSymbolicLink(
        file: File,
        relative: String,
        canonicalPath: (File) -> String = { it.canonicalPath },
    ) {
        val parent = file.parentFile
        if (parent == null) {
            throw unsupported("无法解析开发目录项: $relative")
        }
        val expected = try {
            File(canonicalPath(parent), file.name).path
        } catch (e: IOException) {
            throw unsupported("无法确认开发目录项是否为符号链接: $relative", e)
        }
        val canonical = try {
            canonicalPath(file)
        } catch (e: IOException) {
            throw unsupported("无法确认开发目录项是否为符号链接: $relative", e)
        }
        val symbolic = if (File.separatorChar == '\\') {
            !expected.equals(canonical, ignoreCase = true)
        } else {
            expected != canonical
        }
        if (symbolic) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.UNSUPPORTED,
                    message = "开发目录不支持符号链接: $relative",
                    path = relative,
                )
            )
        }
    }

    private fun limitFailure(message: String, path: String): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                message = message,
                path = path,
            )
        )

    private fun unsupported(message: String, cause: Throwable? = null): PackException =
        PackException(
            PackDiagnostic(code = PackErrorCode.UNSUPPORTED, message = message),
            cause,
        )

    private fun ioFailure(message: String, cause: Throwable? = null): PackException =
        PackException(PackDiagnostic(code = PackErrorCode.IO_FAILED, message = message), cause)
}