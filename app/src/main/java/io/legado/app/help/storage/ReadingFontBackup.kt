package io.legado.app.help.storage

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import io.legado.app.ui.font.fontFileNameRegex
import io.legado.app.ui.font.installFontFile
import io.legado.app.ui.font.isValidFont
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.fromJsonArray
import java.io.File

internal const val readingFontManifest = "readingFonts.json"

private fun fontDirectory(root: File): File {
    val directory = File(root.canonicalFile, "font")
    require(directory.canonicalFile == directory) { "Invalid font directory" }
    return directory
}

private fun fontFiles(root: File): List<File> =
    fontDirectory(root).listFiles().orEmpty().filter { file ->
        val name = file.name
        name.matches(fontFileNameRegex) && name == name.trim() && !name.startsWith('.') &&
            name.none { it == '\\' || it == ':' || it.isISOControl() } &&
            file.isFile && file.canonicalFile == file
    }

internal fun requiredReadingFontBytes(backupRoot: File): Long =
    if (File(backupRoot, readingFontManifest).isFile) fontFiles(backupRoot).sumOf { it.length() } else 0L

internal fun prepareReadingFonts(
    externalFilesRoot: File,
    backupRoot: File,
    isValid: (File) -> Boolean = ::isValidFont,
): File? {
    val staged = fontDirectory(backupRoot)
    check(!staged.exists()) { "Font staging directory already exists" }
    val fonts = fontFiles(externalFilesRoot).filter(isValid).sortedBy { it.name }
    if (fonts.isNotEmpty()) check(staged.mkdirs() || staged.isDirectory) {
        "Unable to create font staging directory"
    }
    fonts.forEach { it.copyTo(File(staged, it.name)) }
    val originals = fonts.map { File(externalFilesRoot, "font/${it.name}").absolutePath }
    check(backupRoot.mkdirs() || backupRoot.isDirectory) { "Unable to create font backup directory" }
    File(backupRoot, readingFontManifest).writeText(GSON.toJson(originals))
    return staged.takeIf { fonts.isNotEmpty() }
}

internal fun restoreReadingFonts(
    backupRoot: File,
    externalFilesRoot: File,
    isValid: (File) -> Boolean = ::isValidFont,
): Map<String, String> {
    val manifest = File(backupRoot, readingFontManifest)
    if (!manifest.isFile) return emptyMap()
    // Archived paths are lookup keys only. Read files exclusively from the extracted font directory.
    val originals = GSONStrict.fromJsonArray<String>(manifest.readText()).getOrThrow()
        .map { File(it) }
        .filter { it.isAbsolute && it.parentFile?.name == "font" }
        .associate { it.name to it.path }
    val target = fontDirectory(externalFilesRoot)
    return buildMap {
        for (file in fontFiles(backupRoot)) {
            val original = originals[file.name] ?: continue
            val installed = file.inputStream().use {
                installFontFile(it, file.name, target, isValid)
            }
            if (original != installed.absolutePath) put(original, installed.absolutePath)
        }
    }
}

/**
 * 恢复阅读字体并登记回滚：恢复失败时删除本次新安装的字体文件（以及本次新建的空字体目录）。
 * 已存在的字体文件不会被覆盖，也不会在回滚时删除。
 */
internal fun restoreReadingFontsWithSnapshot(
    snapshot: RestoreStateSnapshot,
    backupRoot: File,
    externalFilesRoot: File,
    isValid: (File) -> Boolean = ::isValidFont,
): Map<String, String> {
    val directory = fontDirectory(externalFilesRoot)
    val existedBefore = directory.exists()
    val existingNames = directory.list()?.toSet().orEmpty()
    if (!existedBefore) {
        snapshot.onRollback("阅读字体目录") {
            directory.list()?.takeIf { it.isEmpty() }?.let { directory.delete() }
        }
    }
    try {
        return restoreReadingFonts(backupRoot, externalFilesRoot, isValid)
    } finally {
        directory.listFiles().orEmpty()
            .filter { it.name !in existingNames }
            .forEach { file -> snapshot.deleteOnRollback(file, emptySet()) }
    }
}

internal fun remapReadingFonts(json: String, paths: Map<String, String>): String {
    if (paths.isEmpty()) return json
    val root = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return json
    val styles: Iterable<JsonElement> = if (root.isJsonArray) root.asJsonArray else listOf(root)
    var changed = false
    for (style in styles) {
        if (!style.isJsonObject) continue
        for (key in listOf("textFont", "titleFont", "fontPath")) {
            val path = style.asJsonObject.get(key) ?: continue
            if (!path.isJsonPrimitive || !path.asJsonPrimitive.isString) continue
            val replacement = paths[path.asString] ?: continue
            style.asJsonObject.addProperty(key, replacement)
            changed = true
        }
    }
    return if (changed) root.toString() else json
}

/** 把备份解压目录中的阅读配置文件按当前安装的字体路径改写；只改提取副本，不改原配置。 */
internal fun remapReadingFontFile(file: File, paths: Map<String, String>) {
    if (paths.isEmpty()) return
    val json = file.readText()
    val remapped = remapReadingFonts(json, paths)
    if (remapped != json) file.writeText(remapped)
}
