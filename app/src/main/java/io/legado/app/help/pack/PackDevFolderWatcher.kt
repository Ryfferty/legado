package io.legado.app.help.pack

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.RevisionId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * 开发模式目录的内容指纹。
 *
 * 只在用户显式完成一次开发模式导入后、由 PackManageViewModel 启动的
 * [PackDevFolderWatcher] 调用; 未被启动时不读取目录、不注册线程或后台任务。
 * 指纹覆盖与 [PackDevFolderStager] 相同的被包含文件集（忽略任意层级以 `.`
 * 开头与 `__MACOSX` 的条目), 并读取文件真实字节, 因此文件内容、相对路径
 * 或增删都会变化; 符号链接或 canonical 解析失败按暂存器同一规则 fail-closed。
 */
internal object PackDevFolderFingerprint {

    private const val FINGERPRINT_PREFIX = "pack-dev-fingerprint/v1\n"
    private const val BUFFER_SIZE = 16 * 1024

    fun ofUri(
        context: Context,
        uri: Uri,
        limits: PackResourceLimits = PackResourceLimits(),
    ): String =
        when (uri.scheme?.lowercase(Locale.ROOT)) {
            "file" -> {
                val path = uri.path ?: throw unsupported("无法解析开发目录路径")
                ofFileTree(File(path), limits)
            }

            "content" -> ofDocumentTree(context, uri, limits)
            else -> throw unsupported("开发模式只支持本地文件夹 (file/content URI)")
        }

    /**
     * [canonicalPath] 与 [PackDevFolderStager.stageDirectory] 的注入点同义:
     * 默认使用平台 canonical 解析, 单测可注入以在 canonical 不解析符号链接的
     * 宿主（Windows JVM）上模拟 Android/Linux 的解析结果; 生产调用用默认值。
     */
    fun ofFileTree(
        root: File,
        limits: PackResourceLimits = PackResourceLimits(),
        canonicalPath: (File) -> String = { it.canonicalPath },
    ): String {
        if (!root.isDirectory) {
            throw unsupported("所选路径不是文件夹: ${root.path}")
        }
        val digest = newDigest()
        walkFileTree(root, "", digest, Budget(limits), canonicalPath)
        return digest.hex()
    }

    private fun walkFileTree(
        directory: File,
        prefix: String,
        outer: MessageDigest,
        budget: Budget,
        canonicalPath: (File) -> String,
    ) {
        val children = directory.listFiles()
            ?: throw ioFailure("无法读取开发目录: ${directory.path}")
        children.sortedBy { it.name }.forEach { child ->
            val name = child.name
            if (PackDevFolderStager.isIgnoredDevEntry(name)) return@forEach
            val relative = if (prefix.isEmpty()) name else "$prefix/$name"
            PackDevFolderStager.ensureNotSymbolicLink(child, relative, canonicalPath)
            when {
                child.isDirectory -> walkFileTree(child, relative, outer, budget, canonicalPath)
                child.isFile -> {
                    budget.addFile(relative)
                    budget.checkSingleFile(relative, child.length())
                    outer.updateFile(relative, budget) {
                        try {
                            FileInputStream(child)
                        } catch (e: IOException) {
                            throw ioFailure("无法读取文件: $relative", e)
                        }
                    }
                }

                else -> throw unsupported("无法识别的目录项类型: $relative")
            }
        }
    }

    fun ofDocumentTree(
        context: Context,
        treeUri: Uri,
        limits: PackResourceLimits = PackResourceLimits(),
    ): String {
        val root = try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (e: Exception) {
            throw ioFailure("无法打开所选文件夹: ${e.message}", e)
        } ?: throw unsupported("选择器没有返回可读取的文件夹")
        if (!root.isDirectory) {
            throw unsupported("所选项不是文件夹")
        }
        val digest = newDigest()
        walkDocumentTree(context.contentResolver, root, "", digest, Budget(limits))
        return digest.hex()
    }

    private fun walkDocumentTree(
        resolver: ContentResolver,
        directory: DocumentFile,
        prefix: String,
        outer: MessageDigest,
        budget: Budget,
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
            if (PackDevFolderStager.isIgnoredDevEntry(name)) return@forEach
            val relative = if (prefix.isEmpty()) name else "$prefix/$name"
            when {
                child.isDirectory -> {
                    walkDocumentTree(resolver, child, relative, outer, budget)
                }

                child.isFile -> {
                    budget.addFile(relative)
                    budget.checkSingleFile(relative, child.length())
                    outer.updateFile(relative, budget) {
                        try {
                            resolver.openInputStream(child.uri)
                                ?: throw ioFailure("无法读取文件: $relative")
                        } catch (e: PackException) {
                            throw e
                        } catch (e: Exception) {
                            throw ioFailure("无法读取文件: $relative", e)
                        }
                    }
                }

                else -> throw unsupported("无法识别的文件夹项类型: $relative")
            }
        }
    }

    private fun newDigest(): MessageDigest =
        MessageDigest.getInstance("SHA-256").apply {
            update(FINGERPRINT_PREFIX.toByteArray(Charsets.UTF_8))
        }

    private fun MessageDigest.updateFile(
        relative: String,
        budget: Budget,
        open: () -> InputStream,
    ) {
        val fileDigest = MessageDigest.getInstance("SHA-256")
        var fileBytes = 0L
        try {
            open().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    fileBytes += read
                    if (fileBytes > budget.limits.maxSingleFileBytes) {
                        throw devFolderLimitFailure(
                            "文件超过 ${budget.limits.maxSingleFileBytes} 字节上限",
                            relative,
                        )
                    }
                    budget.addBytes(relative, read.toLong())
                    fileDigest.update(buffer, 0, read)
                }
            }
        } catch (e: PackException) {
            throw e
        } catch (e: IOException) {
            throw ioFailure("读取开发目录文件失败: $relative", e)
        }
        update(relative.toByteArray(Charsets.UTF_8))
        update(0.toByte())
        update(fileDigest.digest())
        update(0.toByte())
    }

    /** 与暂存器相同的导入限额; 轮询指纹也不能先于限额读取超大文件。 */
    private class Budget(val limits: PackResourceLimits) {
        private var files = 0
        private var bytes = 0L

        fun addFile(relative: String) {
            if (files >= limits.maxFileCount) {
                throw devFolderLimitFailure("开发目录文件数超过 ${limits.maxFileCount} 个上限", relative)
            }
            files++
        }

        fun checkSingleFile(relative: String, declaredLength: Long) {
            if (declaredLength > limits.maxSingleFileBytes) {
                throw devFolderLimitFailure("文件超过 ${limits.maxSingleFileBytes} 字节上限", relative)
            }
        }

        fun addBytes(relative: String, count: Long) {
            bytes += count
            if (bytes > limits.maxUncompressedBytes) {
                throw devFolderLimitFailure(
                    "开发目录内容超过 ${limits.maxUncompressedBytes} 字节上限",
                    relative,
                )
            }
        }
    }

    private fun MessageDigest.hex(): String =
        digest().joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }

    private fun unsupported(message: String, cause: Throwable? = null): PackException =
        PackException(
            PackDiagnostic(code = PackErrorCode.UNSUPPORTED, message = message),
            cause,
        )

    private fun ioFailure(message: String, cause: Throwable? = null): PackException =
        PackException(
            PackDiagnostic(code = PackErrorCode.IO_FAILED, message = message),
            cause,
        )
}

/** 指纹轮询与暂存器共用同一导入限额; 不能先于限额读取超大文件。 */
private fun devFolderLimitFailure(message: String, path: String): PackException =
    PackException(
        PackDiagnostic(
            code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
            message = message,
            path = path,
        )
    )

/**
 * 开发模式目录的进程内变更监听。
 *
 * 只有用户显式完成一次开发模式导入提交后才由管理页 ViewModel 启动; 关闭
 * 页面/进程结束/卸载该包即停止, 不落盘目录 URI, 不注册开机或系统级周期
 * 任务; 会话存续期间只有一个进程内轮询线程。默认轮询 1.5 秒; 连续两次
 * 读到同一个新指纹、且接收方([canAcceptChange])可接受时才触发回调并推进
 * baseline; 接收方忙碌时变化保持待处理, 空闲后自动重试, 避免编辑器写入
 * 中途重载或导入期间的变化被吞掉。指纹读取失败只回调 [onError]（同一错误
 * 去重), 不执行任何重载。
 */
internal class PackDevFolderWatcher(
    private val fingerprint: () -> String,
    private val onChanged: () -> Unit,
    private val onError: (Throwable) -> Unit = {},
    /**
     * 稳定变化是否已被接收方接受。返回 false 时不推进 baseline, 保留待处理
     * 指纹, 等接收方空闲后的下一轮轮询重新触发; 这样导入/确认期间出现的
     * 目录变化不会被一次“已跳过”永久吞掉。
     */
    private val canAcceptChange: () -> Boolean = { true },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) : AutoCloseable {

    private val lock = Any()
    private var baseline: String? = null
    private var pending: String? = null
    private var thread: Thread? = null
    @Volatile
    private var closed = false
    private var lastErrorText: String? = null

    init {
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive" }
    }

    /** 以 [baseline] 为暂存时的目录指纹启动监听; 每个实例只能启动一次。 */
    fun start(baseline: String) {
        synchronized(lock) {
            check(thread == null) { "watcher already started" }
            this.baseline = baseline
            pending = null
            thread = Thread({
                while (!closed) {
                    try {
                        Thread.sleep(pollIntervalMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (closed) break
                    // 连续两次稳定后 pollOnce 自身触发 onChanged; 回调异常
                    // 已在 pollOnce 内转为 onError, 不会终止监听线程。
                    pollOnce()
                }
            }, "pack-dev-folder-watch").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * 读取一次指纹; 连续两次读到同一个新指纹才认为变更稳定（避免编辑器
     * 写入中途触发）。稳定变化时在锁外调用 [onChanged] 并返回 true;
     * 测试可直接驱动。
     */
    internal fun pollOnce(): Boolean {
        if (closed) return false
        val next = try {
            fingerprint()
        } catch (error: Throwable) {
            reportError(error)
            return false
        }
        val stable = synchronized(lock) {
            lastErrorText = null
            when {
                next == baseline -> {
                    pending = null
                    false
                }

                next == pending -> true

                else -> {
                    pending = next
                    false
                }
            }
        }
        if (!stable) return false
        if (closed) return false
        // 接收方忙碌时不推进 baseline: 变化保持待处理, 空闲后的下一次
        // 轮询会再次触发; 只在接收方接受后才确认新 baseline。
        val acceptable = try {
            canAcceptChange()
        } catch (error: Throwable) {
            reportError(error)
            false
        }
        if (!acceptable) return false
        val fire = synchronized(lock) {
            if (next == pending) {
                baseline = next
                pending = null
                true
            } else {
                false
            }
        }
        if (!fire || closed) return false
        try {
            onChanged()
        } catch (error: Throwable) {
            reportError(error)
        }
        return true
    }

    override fun close() {
        closed = true
        val current = synchronized(lock) {
            thread.also { thread = null }
        }
        current?.interrupt()
    }

    private fun reportError(error: Throwable) {
        val text = error.message?.trim().orEmpty().ifEmpty { error.javaClass.name }
        synchronized(lock) {
            if (text == lastErrorText) return
            lastErrorText = text
        }
        onError(error)
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS: Long = 1_500L
    }
}

/**
 * 开发模式自动重载的提交策略（纯逻辑, JVM 可测）。
 *
 * * 包 id 与权限哈希都不变: 沿用上次授权的 [previousGrant] 覆盖提交, 不弹
 *   二次确认, 也不执行包代码; 这是方案要求的“改文件即生效”。grant 的
 *   permissionHash 与读工具授权沿用会话快照, 写工具授权则由注入的
 *   [commit]（生产为 [PackHost.commitDevReloadImport]）在提交时于写授权
 *   存储的临界区内按宿主当前状态原子迁移, 不使用早先的快照;
 * * 内容未变: 丢弃预览, 返回 [Result.Unchanged]（指纹误报或只 touch 文件）；
 * * 权限变化: 保留 preview token, 由调用方走既有确认对话框重新授权, 绝不
 *   自动扩权;
 * * 当前安装已被替换: 本会话只对“自己最后一次提交的那次安装”有效。普通
 *   导入/其它入口重新安装同 id 包后, 安装 ref 的 revision 或 epoch 已变,
 *   旧 grant 与旧内容哈希都不再代表当前安装, 必须拒绝并让调用方停止监听;
 * * 包 id 变化或已卸载: 丢弃预览并拒绝, 由调用方停止监听。
 */
internal object PackDevFolderReloader {

    sealed class Result {
        data class Unchanged(val revision: RevisionId) : Result()
        data class Reloaded(val info: PackInfo) : Result()
        data class RequiresConfirmation(val preview: ImportPreview) : Result()
        data class Rejected(val reason: Reason) : Result()
    }

    enum class Reason {
        PACK_ID_CHANGED,
        PACK_UNINSTALLED,

        /**
         * 当前安装已不是本开发会话最后提交的那次安装（revision 或 epoch
         * 变化）。普通导入/其它入口重装同 id 包后，旧会话的 grant 不再
         * 对应任何已确认的授权对象，必须停止而不是自动覆盖新安装。
         */
        INSTALL_CHANGED,
    }

    suspend fun reload(
        manager: PackManager,
        stagedArchive: File,
        expectedRef: PackRef,
        previousGrant: PackGrant,
        /**
         * 自动重载的提交入口。默认走 [PackManager.commitImport]（测试替身/
         * 普通管理器路径）; 生产调用方传入 [PackHost.commitDevReloadImport]:
         * 它在安装后不按 [previousGrant] 的写工具快照重新播种, 而是在
         * 写授权存储与手动开关共用的同一临界区内按宿主当前状态原子迁移
         * （见 [PackHost.commitDevReloadImport]）——prepare 期间被用户关闭
         * 的写工具不会随提交复活。回调收到提交前校验过的当前安装
         * ([PackInfo]), 迁移以它为旧安装身份。
         */
        commit: suspend (
            previewToken: String,
            grant: PackGrant,
            currentInstall: PackInfo,
        ) -> PackInfo = { previewToken, grant, _ ->
            manager.commitImport(previewToken, grant)
        },
    ): Result {
        val expectedPackId = expectedRef.id
        // prepare 可能恰好在页面销毁(viewModelScope 取消)期间完成; 若不用
        // NonCancellable, withContext 的取消检查会在返回调用方时丢弃结果,
        // 已发布的 `.staging/<token>` 就只能等 TTL/容量淘汰。
        //
        // 清理责任在拿到 token 的第一时间、仍在 NonCancellable 块内登记到
        // [tokenOwnership]; 外层 try/finally 在取消或任意异常时统一丢弃。
        // 这样即使 withContext 的返回值被取消传播丢弃(下面的 preview 变量
        // 根本不会被赋值), token 仍有明确的回收人。正常路径只在 token 已
        // 交付调用方(RequiresConfirmation)或提交成功(管理器消费)后解除登记。
        val tokenOwnership = AtomicReference<String?>(null)
        try {
            val preview = withContext(NonCancellable + Dispatchers.IO) {
                FileInputStream(stagedArchive).use { input ->
                    manager.prepareImport(input).also { prepared ->
                        // 必须先于 `use` 关闭流/withContext 返回: 关闭或返回
                        // 途中被取消时, finally 仍能据此回收暂存。
                        tokenOwnership.set(prepared.token)
                    }
                }
            }
            if (preview.manifest.id != expectedPackId) {
                return Result.Rejected(Reason.PACK_ID_CHANGED)
            }
            val installed = manager.info(expectedPackId)
            if (installed == null) {
                return Result.Rejected(Reason.PACK_UNINSTALLED)
            }
            // 安装身份是 (id, revision, epoch)。prepareImport 会把本次提交的
            // 并发基线绑定到“此刻的当前安装”, 因此仅靠 commit 时的基线校验
            // 无法发现“旧会话在新安装之后才发起重载”。这里在提交前确认当前
            // 安装仍是本会话最后提交的那次安装; 必须先于“内容未变”判断,
            // 否则同内容普通重装会被误报为 Unchanged 而让旧会话继续存活。
            if (installed.ref != expectedRef) {
                return Result.Rejected(Reason.INSTALL_CHANGED)
            }
            if (preview.contentSha256 == expectedRef.revision) {
                return Result.Unchanged(expectedRef.revision)
            }
            if (preview.permissionHash != previousGrant.permissionHash) {
                // 预览连同 token 交付调用方, 由管理页登记页面生命周期所有权;
                // 解除本方法的回收责任, finally 不得再丢弃。
                tokenOwnership.compareAndSet(preview.token, null)
                return Result.RequiresConfirmation(preview)
            }
            // 提交走注入的 [commit]: 生产路径在写授权存储的同一临界区内
            // 按宿主当前状态迁移, 不按本方法早先收到的 grant 快照播种。
            val committed = commit(preview.token, previousGrant, installed)
            // 提交成功: 管理器已消费 token, 解除登记。提交抛异常/被取消时
            // 保留登记, 由 finally 统一丢弃(管理器对已消费 token 幂等)。
            tokenOwnership.compareAndSet(preview.token, null)
            return Result.Reloaded(committed)
        } finally {
            tokenOwnership.getAndSet(null)?.let { token ->
                // 调用方协程可能已取消; discardPreview 内部使用 NonCancellable。
                discardPreview(manager, token)
            }
        }
    }

    /**
     * 调用方协程可能已被取消; 预览暂存的丢弃仍必须执行, 因此使用
     * NonCancellable。丢弃失败不能覆盖原始异常, 只作为静默清理失败处理:
     * 管理器自身会为失败写入诊断红牌。
     */
    private suspend fun discardPreview(manager: PackManager, previewToken: String) {
        withContext(NonCancellable) {
            runCatching { manager.discardImport(previewToken) }
        }
    }
}

/**
 * 自动重载沿用上次 grant, 但只沿用当前安装仍然声明的工具:
 *
 * * 当前安装没有任何 MCP 工具: 旧 grant 的工具许可整体作废。不能把上一份
 *   清单（例如开发会话最初授权的写工具）带进一个未声明工具的安装, 否则
 *   一次自动重载会借旧 grant 让写授权复活;
 * * 当前安装声明的写工具以宿主当前开关为准（用户在管理页后续开启/关闭的
 *   写工具不能被一次自动重载静默重置或继承）; 读工具维持上次确认结果;
 * * 旧 grant 中已不再声明、或已从清单移除的工具不会出现在返回的 grant 里。
 *
 * permissionHash / routePermissions 不变: 该函数只调整工具级授权, 权限
 * 哈希仍由 [PackDevFolderReloader] 与目录 manifest 对比。
 *
 * 注意: 本函数在重载开始时计算, 结果只是 grant 的“读工具 + 权限哈希”部分
 * 与防御性快照; 写工具的最终授权不由它决定——提交时 reload 的 `commit`
 * 回调（[PackHost.commitDevReloadImport] → 写授权存储的原子迁移）在同一
 * 临界区内重读宿主当前状态, 否则 prepare 期间用户关闭的写工具会被这次
 * 快照复活。
 */
internal fun mergeReloadGrant(
    previousGrant: PackGrant,
    declaredTools: List<PackHost.PackToolStatus>,
): PackGrant {
    if (declaredTools.isEmpty()) {
        return previousGrant.copy(toolPermissions = emptyMap())
    }
    return previousGrant.copy(
        toolPermissions = declaredTools.associate { status ->
            status.tool.name to if (status.tool.isWrite) {
                status.writeEnabled
            } else {
                previousGrant.permitsTool(status.tool.name)
            }
        }
    )
}