package io.legado.app.help.storage

import io.legado.app.help.book.isLegacyPersistedCoverPath
import java.io.File

internal val backupMediaDirectoryNames = listOf("covers", "bg", readRecordCoverDirectory)

internal fun requiredRestoreMediaBytes(
    backupRoot: File,
    externalFilesRoot: File,
    directoryNames: Collection<String>,
): Long = directoryNames.fold(0L) { total, name ->
    require(name in backupMediaDirectoryNames)
    val source = File(backupRoot, name)
    if (!source.hasFiles()) {
        total
    } else {
        Math.addExact(
            total,
            Math.addExact(source.directoryBytes(), File(externalFilesRoot, name).directoryBytes()),
        )
    }
}

internal fun remapRestoredCoverPath(
    path: String,
    backupRoot: File,
    externalFilesRoot: File,
): String? {
    val source = File(path)
    if (!source.isAbsolute || source.parentFile?.name != "covers") return path
    val target = File(externalFilesRoot, "covers/${source.name}")
    return target.absolutePath.takeIf {
        File(backupRoot, "covers/${source.name}").isFile || target.isFile
    }
}

internal fun prepareBackupMediaDirectories(
    externalFilesRoot: File,
    backupRoot: File,
    referencedBackgroundPaths: Collection<String>,
    includePersistedCovers: Boolean = true,
    includeOtherCovers: Boolean = true,
    includeBackgrounds: Boolean = true,
): List<File> {
    val directories = arrayListOf<File>()
    val coverRoot = File(externalFilesRoot, "covers").canonicalFile
    val stagedCoverRoot = File(backupRoot, "covers")
    stagedCoverRoot.deleteRecursively()
    if (includePersistedCovers && includeOtherCovers) {
        coverRoot.takeIf { it.hasFiles() }?.let(directories::add)
    } else if (includePersistedCovers || includeOtherCovers) {
        coverRoot.takeIf { it.isDirectory }?.walkTopDown()
            ?.filter { it.isFile }
            ?.filter { source ->
                val persisted = isLegacyPersistedCoverPath(source.absolutePath)
                if (persisted) includePersistedCovers else includeOtherCovers
            }
            ?.forEach { source ->
                val target = File(stagedCoverRoot, source.relativeTo(coverRoot).path)
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
            }
        stagedCoverRoot.takeIf { it.hasFiles() }?.let(directories::add)
    }

    val backgroundRoot = File(externalFilesRoot, "bg").canonicalFile
    val backgroundRootPrefix = backgroundRoot.path.trimEnd(File.separatorChar) + File.separator
    val stagedBackgroundRoot = File(backupRoot, "bg")
    stagedBackgroundRoot.deleteRecursively()
    if (includeBackgrounds) {
        referencedBackgroundPaths.asSequence()
            .map { path ->
                if (path.contains(File.separator)) File(path) else File(backgroundRoot, path)
            }
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .filter { it.isFile && it.path.startsWith(backgroundRootPrefix) }
            .distinctBy { it.path }
            .forEach { source ->
                val target = File(stagedBackgroundRoot, source.relativeTo(backgroundRoot).path)
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
            }
        stagedBackgroundRoot.takeIf { it.hasFiles() }?.let(directories::add)
    }
    return directories
}

private fun File.hasFiles(): Boolean {
    return isDirectory && runCatching {
        walkTopDown().any { it.isFile }
    }.getOrDefault(false)
}

private fun File.directoryBytes(): Long {
    if (!isDirectory) return 0L
    return walkTopDown().filter(File::isFile).fold(0L) { total, file ->
        Math.addExact(total, file.length())
    }
}

/**
 * Merges a restored media directory only after it has been copied completely.
 * Staging and rollback directories live beside the target so renames stay on one volume.
 *
 * [keepPrevious] 为 true 时保留保存着合并前内容的 `.<directoryName>.previous` 目录，
 * 供 [undoRetainedMediaRestore] 在随后的恢复步骤失败时撤销这次合并；
 * 调用方在恢复成功后必须调用 [discardRetainedMediaRestore] 删除它。
 */
internal fun restoreBackupMediaDirectory(
    backupRoot: File,
    externalFilesRoot: File,
    directoryName: String,
    keepPrevious: Boolean = false,
): Result<Boolean> {
    require(directoryName in backupMediaDirectoryNames)
    externalFilesRoot.mkdirs()
    val source = File(backupRoot, directoryName)
    val target = File(externalFilesRoot, directoryName)
    val staging = File(externalFilesRoot, ".$directoryName.restore")
    val previous = File(externalFilesRoot, ".$directoryName.previous")
    staging.deleteRecursively()
    // 上次撤销合并在移开合并结果之后被中断时留下的副本
    File(externalFilesRoot, ".$directoryName.undo").deleteRecursively()
    if (!target.exists() && previous.exists()) {
        if (!previous.renameTo(target)) {
            return Result.failure(
                IllegalStateException("Unable to recover current $directoryName")
            )
        }
    }
    val hasBackupFiles = source.isDirectory && runCatching {
        source.walkTopDown().any { it.isFile }
    }.getOrDefault(false)
    if (!hasBackupFiles && !previous.exists()) return Result.success(false)

    var rollbackReady = false
    return runCatching {
        if (previous.exists() && target.exists()) {
            check(target.copyRecursively(previous, overwrite = true)) {
                "Unable to update previous $directoryName"
            }
        }
        (previous.takeIf { it.exists() } ?: target.takeIf { it.exists() })?.let { baseline ->
            check(baseline.copyRecursively(staging, overwrite = true)) {
                "Unable to stage current $directoryName"
            }
        }
        if (hasBackupFiles) {
            check(source.copyRecursively(staging, overwrite = true)) {
                "Unable to stage $directoryName"
            }
        }
        if (target.exists()) {
            if (previous.exists()) {
                rollbackReady = true
                check(target.deleteRecursively()) {
                    "Unable to replace current $directoryName"
                }
            } else {
                check(target.renameTo(previous)) {
                    "Unable to preserve current $directoryName"
                }
                rollbackReady = true
            }
        }
        if (!staging.renameTo(target)) {
            error("Unable to activate restored $directoryName")
        }
        if (!keepPrevious) previous.deleteRecursively()
        true
    }.onFailure {
        staging.deleteRecursively()
        if (rollbackReady && previous.exists()) {
            target.deleteRecursively()
            previous.renameTo(target)
        }
    }
}

/**
 * 撤销 [restoreBackupMediaDirectory] 以 `keepPrevious = true` 完成的合并。
 *
 * 合并前的原目录被保留时，把它换回去并删除合并结果：先把合并结果移开、再换回原目录、最后才删除，
 * 任何一步失败时原目录仍保留在 `.<directoryName>.previous`，不会被删除。
 * [existedBefore] 为 false 表示该目录原本不存在、由这次恢复新建，此时直接删除它。
 * 原目录没有被保留（合并前的目录就是合并结果，例如中断后的重试）时不做任何事。
 */
internal fun undoRetainedMediaRestore(
    externalFilesRoot: File,
    directoryName: String,
    existedBefore: Boolean,
) {
    require(directoryName in backupMediaDirectoryNames)
    val target = File(externalFilesRoot, directoryName)
    val previous = File(externalFilesRoot, ".$directoryName.previous")
    val discarded = File(externalFilesRoot, ".$directoryName.undo")
    if (!previous.exists()) {
        if (!existedBefore) target.deleteRecursively()
        return
    }
    discarded.deleteRecursively()
    if (target.exists()) {
        if (!target.renameTo(discarded)) {
            throw IllegalStateException("Unable to set aside restored $directoryName")
        }
        if (!previous.renameTo(target)) {
            discarded.renameTo(target)
            throw IllegalStateException("Unable to recover current $directoryName")
        }
    } else if (!previous.renameTo(target)) {
        throw IllegalStateException("Unable to recover current $directoryName")
    }
    discarded.deleteRecursively()
}

/** 恢复成功后删除为回滚保留的原目录副本；没有保留时不做任何事。 */
internal fun discardRetainedMediaRestore(externalFilesRoot: File, directoryName: String) {
    require(directoryName in backupMediaDirectoryNames)
    File(externalFilesRoot, ".$directoryName.previous").deleteRecursively()
}
