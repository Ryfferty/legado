package io.legado.app.help.storage

import android.content.SharedPreferences
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 用 [source] 的内容替换 [target]：先把内容完整写入 [target] 同目录下的临时文件，
 * 再把临时文件重命名为 [target]（Android 内部存储上重命名直接覆盖原文件，原文件要么是旧内容、
 * 要么是新内容，不会出现被删掉或写到一半的状态）。复制或重命名失败时 [target] 保持原样，
 * 临时文件会被清理并抛出异常，调用方据此判断恢复失败。
 */
internal fun replaceFileAtomically(target: File, source: File) {
    writeAtomically(target) { output ->
        source.inputStream().use { it.copyTo(output) }
    }
}

/** 同 [replaceFileAtomically]，内容来自内存（用于回滚时写回恢复前的内容）。 */
internal fun replaceFileAtomically(target: File, content: ByteArray) {
    writeAtomically(target) { it.write(content) }
}

/** [write] 抛出异常或写入不完整时，[target] 保持原样并清理临时文件。 */
internal fun writeAtomically(target: File, write: (OutputStream) -> Unit) {
    val directory = target.absoluteFile.parentFile
        ?: throw IOException("无法确定 ${target.path} 所在目录")
    if (!directory.isDirectory && !directory.mkdirs()) {
        throw IOException("无法创建目录 ${directory.path}")
    }
    val temporary = File.createTempFile("${target.name}.", ".restore", directory)
    try {
        FileOutputStream(temporary).use { output ->
            write(output)
            output.fd.sync()
        }
        if (!temporary.renameTo(target)) {
            replaceThroughBackup(temporary, target)
        }
    } finally {
        // 替换成功后临时文件已不存在，这里只是清理失败时留下的半成品
        temporary.delete()
    }
}

/**
 * 不支持“用重命名覆盖已有文件”的文件系统上的备用替换：先把原文件移到旁边，再放入新文件，
 * 任何一步失败都把原文件换回。Android 内部存储（ext4/f2fs）支持覆盖重命名，不会走到这里。
 */
private fun replaceThroughBackup(temporary: File, target: File) {
    val backup = File(target.absoluteFile.parentFile, "${target.name}.restore-previous")
    backup.delete()
    val hadTarget = target.exists()
    if (hadTarget && !target.renameTo(backup)) {
        throw IOException("无法替换 ${target.path}")
    }
    if (!temporary.renameTo(target)) {
        if (hadTarget && !backup.renameTo(target)) {
            throw IOException("无法替换 ${target.path}，原文件保留在 ${backup.path}")
        }
        throw IOException("无法替换 ${target.path}")
    }
    backup.delete()
}

/**
 * 把 [values] 整体写回 [preferences]：先清空再逐项写回，并同步提交。
 * 任何类型的值写回失败都抛出异常，由调用方记录。
 */
internal fun restorePreferences(
    preferences: SharedPreferences,
    values: Map<String, Any?>,
) {
    val editor = preferences.edit().clear()
    values.forEach { (key, value) ->
        when (value) {
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(
                key,
                value.filterIsInstance<String>().toSet(),
            )
            null -> Unit
            else -> throw IllegalStateException("无法回滚偏好 $key（类型 ${value.javaClass.name}）")
        }
    }
    if (!editor.commit()) {
        throw IllegalStateException("偏好写回磁盘失败")
    }
}

/**
 * 恢复过程中对非数据库数据（文件、偏好、媒体目录、内存缓存）的撤销记录。
 *
 * 每一步在改动之前先登记撤销动作，[rollback] 按登记的逆序执行。
 * “重新读取到内存”这类依赖文件与偏好已经还原的动作，必须先于对应的文件、偏好改动登记，
 * 这样逆序执行时它排在最后，读到的是恢复前的内容。
 *
 * 本类只保存内存中的撤销动作，进程被结束后来不及执行的撤销会丢失；
 * 数据库本身由调用方的事务保证，不依赖这里。
 */
internal class RestoreStateSnapshot(
    private val onFailure: (String, Throwable) -> Unit,
) {

    private class Undo(val description: String, val action: () -> Unit)

    private val undos = arrayListOf<Undo>()
    private val releases = arrayListOf<() -> Unit>()
    private var finished = false

    /** 登记回滚动作，见类说明。 */
    fun onRollback(description: String, action: () -> Unit) {
        check(!finished) { "恢复快照已经结束" }
        undos.add(Undo(description, action))
    }

    /** 登记事务提交后才执行的清理，例如删除为回滚保留的媒体目录副本。 */
    fun onCommit(action: () -> Unit) {
        check(!finished) { "恢复快照已经结束" }
        releases.add(action)
    }

    /**
     * 用 [source] 原子替换 [target]。回滚时写回替换前的内容；
     * 替换前 [target] 不存在时，回滚会删除它。
     */
    fun replaceFile(target: File, source: File) {
        val original = target.takeIf { it.exists() }?.readBytes()
        onRollback(target.name) {
            if (original == null) {
                target.delete()
            } else {
                replaceFileAtomically(target, original)
            }
        }
        replaceFileAtomically(target, source)
    }

    /**
     * 改写 [preferences]：在 [edit] 中提交改动后异步落盘。
     * 回滚时把 [preferences] 整体恢复为改动前的全部键值（同步落盘）。
     */
    fun editPreferences(
        preferences: SharedPreferences,
        edit: SharedPreferences.Editor.() -> Unit,
    ) {
        val original = HashMap<String, Any?>(preferences.all)
        onRollback("偏好设置") {
            restorePreferences(preferences, original)
        }
        preferences.edit().let { editor ->
            editor.edit()
            editor.apply()
        }
    }

    /**
     * 登记一次新产生的文件 [file]：回滚时删除它。
     * [file] 的文件名已经包含在 [existingNames] 中时视为已有文件，回滚时不删除。
     */
    fun deleteOnRollback(file: File, existingNames: Set<String>?) {
        if (file.name in (existingNames ?: emptySet())) return
        onRollback(file.name) { file.delete() }
    }

    /** 回滚全部已登记的改动；单个动作失败只上报，不影响其余动作。 */
    fun rollback() {
        if (finished) return
        finished = true
        undos.asReversed().forEach { undo ->
            try {
                undo.action()
            } catch (error: Throwable) {
                onFailure("恢复失败后撤销“${undo.description}”出错", error)
            }
        }
    }

    /** 事务提交成功后执行清理；单个动作失败只上报。 */
    fun commit() {
        if (finished) return
        finished = true
        releases.forEach { release ->
            try {
                release()
            } catch (error: Throwable) {
                onFailure("恢复提交后清理回滚保留数据出错", error)
            }
        }
    }
}

/**
 * 恢复的提交顺序：
 * 1. [applyNonDatabase] 应用媒体、配置文件与偏好。它不是挂起函数，调用方被取消也不会停在两步之间；
 *    每一处改动都先登记到 [snapshot]；
 * 2. [commitDatabase] 在数据库事务内写入全部数据表。事务失败，或调用方被取消后由 [commitDatabase]
 *    收到的 `checkCancelled` 在写表之间主动中止时，数据库由事务撤销，非数据库数据由 [snapshot]
 *    恢复到恢复前的状态，然后原样抛出原因；
 * 3. 事务提交之后只执行 [afterCommit]。此时数据已经恢复完成，收尾步骤一律尽力执行：
 *    即使 [afterCommit] 抛出异常也只上报 [onAfterCommitFailure]，不再向外抛，因此不会触发调用方的回滚。
 *
 * 提交阶段与收尾都不响应取消：数据库事务一旦开始就必须完整提交或由 `checkCancelled` 中止，
 * 不会出现“事务已经提交、非数据库数据却被回滚”的情况；调用方在提交阶段被取消时，
 * 恢复仍按成功收尾，然后把取消交还给调用方。回滚同样不响应取消，调用方被取消时已改动的配置仍要还原。
 */
internal suspend fun restoreWithSnapshot(
    snapshot: RestoreStateSnapshot,
    applyNonDatabase: () -> Unit,
    commitDatabase: suspend (checkCancelled: () -> Unit) -> Unit,
    afterCommit: suspend () -> Unit,
    onAfterCommitFailure: (Throwable) -> Unit,
) {
    val callerContext = currentCoroutineContext()
    var committed = false
    try {
        applyNonDatabase()
        withContext(NonCancellable) {
            commitDatabase { callerContext.ensureActive() }
            committed = true
        }
    } catch (cause: Throwable) {
        if (!committed) {
            withContext(NonCancellable) { snapshot.rollback() }
            throw cause
        }
        // 走到这里只会是调用方在提交阶段被取消：数据库事务已经完整提交，不回滚，
        // 先完成收尾，再把取消交还给调用方。
        withContext(NonCancellable) { finishCommit(snapshot, afterCommit, onAfterCommitFailure) }
        throw cause
    }
    withContext(NonCancellable) { finishCommit(snapshot, afterCommit, onAfterCommitFailure) }
}

private suspend fun finishCommit(
    snapshot: RestoreStateSnapshot,
    afterCommit: suspend () -> Unit,
    onAfterCommitFailure: (Throwable) -> Unit,
) {
    snapshot.commit()
    try {
        afterCommit()
    } catch (error: Throwable) {
        onAfterCommitFailure(error)
    }
}
