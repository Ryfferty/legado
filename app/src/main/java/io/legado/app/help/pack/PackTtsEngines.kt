package io.legado.app.help.pack

import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackState
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.api.TtsEngineSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 扩展包朗读引擎在 `AppConfig.ttsEngine`/`Book.ReadConfig.ttsEngine` 中的选择值：
 * `pack:<packId>:<engineName>`。
 *
 * 复用既有字符串持久化（无需数据库迁移）：pack id 与引擎名都禁止冒号，
 * 按第一个冒号拆分无歧义。选择项以 `SelectItem<String>` JSON 保存显示名，
 * 因此标题展示路径不变；本文件负责选择值的编解码（含持久化包装的解包）与
 * 引擎枚举，服务分派与目标解析都必须基于 [unwrapPackTtsSelection] 的结果。
 */
const val PACK_TTS_SELECTION_PREFIX = "pack:"

/** 默认音频容器；扩展包可用响应里的 `format` 覆盖。 */
const val PACK_TTS_DEFAULT_FORMAT = "mp3"

private val PACK_TTS_FORMAT = Regex("[A-Za-z0-9]{1,10}")

data class PackTtsSelection(
    val packId: String,
    val engineName: String,
) {
    val value: String get() = packTtsSelectionValue(packId, engineName)
}

fun packTtsSelectionValue(packId: String, engineName: String): String =
    "$PACK_TTS_SELECTION_PREFIX$packId:$engineName"

fun isPackTtsSelection(value: String?): Boolean =
    value != null && value.startsWith(PACK_TTS_SELECTION_PREFIX)

/**
 * 统一解包持久化的 ttsEngine 值：选择界面保存的是 `SelectItem<String>` JSON
 * （`{"title":显示名,"value":"pack:..."}`），历史/手工写入可能是裸 `pack:` 值。
 * 返回解包后的 `pack:` 选择值；系统引擎 JSON、数字 id、空值与任何非扩展包
 * 值都返回 null。分派（ReadAloud.getReadAloudClass）与目标解析
 * （PackReadAloudService.resolveTarget）必须使用本函数的返回值，否则
 * JSON 包装的选择值会被错分派到系统 TTS 而无法朗读。
 */
fun unwrapPackTtsSelection(persisted: String?): String? {
    if (persisted == null) return null
    if (isPackTtsSelection(persisted)) return persisted
    val stored = GSON.fromJsonObject<SelectItem<String>>(persisted).getOrNull() ?: return null
    return stored.value.takeIf { isPackTtsSelection(it) }
}

/** 持久化值是否应分派给扩展包朗读服务（含 SelectItem JSON 包装）。 */
fun isPackReadAloudEngine(persisted: String?): Boolean =
    unwrapPackTtsSelection(persisted) != null

/**
 * 严格解析选择值。非 `pack:` 前缀、非法 pack id、非法引擎名或缺少任一段都返回 null，
 * 调用方必须把它当作显式错误，而不是回落系统 TTS。
 */
fun parsePackTtsSelection(value: String?): PackTtsSelection? {
    if (!isPackTtsSelection(value)) return null
    val rest = value!!.removePrefix(PACK_TTS_SELECTION_PREFIX)
    val separator = rest.indexOf(':')
    if (separator <= 0 || separator >= rest.length - 1) return null
    val packId = rest.substring(0, separator)
    val engineName = rest.substring(separator + 1)
    if (PackId.parse(packId) == null) return null
    if (!CommandSpec.isValidName(engineName)) return null
    return PackTtsSelection(packId, engineName)
}

/** 已启用且声明了 ttsEngines 的包才会出现在朗读引擎选择列表中。 */
data class PackTtsEngineOption(
    val packId: String,
    val packName: String,
    val engine: TtsEngineSpec,
) {
    val selection: String get() = packTtsSelectionValue(packId, engine.name)

    val displayName: String get() = "$packName · ${engine.name}"
}

fun packTtsEngineOptions(infos: List<PackInfo>): List<PackTtsEngineOption> =
    infos.asSequence()
        .filter { it.state == PackState.ENABLED }
        .flatMap { info ->
            info.manifest.ttsEngines.asSequence().map { engine ->
                PackTtsEngineOption(info.ref.id.value, info.manifest.name, engine)
            }
        }
        .sortedWith(
            // compareBy 的 T 只出现在返回值里，需从 sortedWith 的 Comparator<in T> 反推，
            // K2 推断不出会导致 lambda 的 it 类型未知（it.packName 报 Unresolved），故显式标注。
            compareBy<PackTtsEngineOption, String>(String.CASE_INSENSITIVE_ORDER) { it.packName }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.engine.name },
        )
        .toList()

enum class PackTtsUnavailableReason {
    NOT_INSTALLED,
    DISABLED,
    NEEDS_RESTART,
    ENGINE_MISSING,
}

sealed interface PackTtsResolution {
    data class Ready(val info: PackInfo, val engine: TtsEngineSpec) : PackTtsResolution

    data class Unavailable(val reason: PackTtsUnavailableReason) : PackTtsResolution
}

/**
 * 把持久化的选择值解析成可调用的引擎。BROKEN 与 `java.engineCall` 保持一致：
 * 不在准入门槛上拒绝，首次调用成功可自愈；其余状态显式失败，绝不回落系统 TTS。
 */
fun resolvePackTtsEngine(
    infos: List<PackInfo>,
    selection: PackTtsSelection,
): PackTtsResolution {
    val info = infos.firstOrNull { it.ref.id.value == selection.packId }
        ?: return PackTtsResolution.Unavailable(PackTtsUnavailableReason.NOT_INSTALLED)
    when (info.state) {
        PackState.DISABLED ->
            return PackTtsResolution.Unavailable(PackTtsUnavailableReason.DISABLED)

        PackState.NEEDS_RESTART ->
            return PackTtsResolution.Unavailable(PackTtsUnavailableReason.NEEDS_RESTART)

        PackState.BROKEN, PackState.ENABLED -> Unit
    }
    val engine = info.manifest.ttsEngines.firstOrNull { it.name == selection.engineName }
        ?: return PackTtsResolution.Unavailable(PackTtsUnavailableReason.ENGINE_MISSING)
    return PackTtsResolution.Ready(info, engine)
}

/**
 * 合成命令返回的音频通道。
 *
 * * [Base64]：所有运行时都可用；受 1,048,576 字符 JSON 上限约束（约 786 KiB 音频），
 *   适合按句/短段切分。
 * * [DataFile]：仅 DEX/native 等能写包的 `data/` 目录的运行时可用；路径必须是
 *   包内 `data/` 下的相对路径，宿主按存储布局校验包含关系。
 */
sealed interface PackTtsAudioPayload {
    data class Base64(val data: String, val format: String) : PackTtsAudioPayload

    data class DataFile(val relativePath: String, val format: String) : PackTtsAudioPayload
}

/**
 * 解析合成命令的 `dataJson`。格式固定为：
 *
 * ```json
 * {"audioBase64": "...", "format": "mp3"}
 * {"file": "tts/1.wav", "format": "wav"}
 * ```
 *
 * 必须且只能出现一个音频字段；任何歧义（两个都给、都不是字符串、非法 format）
 * 都是显式错误，不会猜测或降级。
 */
fun parsePackTtsAudioPayload(dataJson: String?): PackTtsAudioPayload {
    if (dataJson.isNullOrBlank()) {
        throw IllegalArgumentException("扩展包朗读命令返回为空")
    }
    val root = try {
        Json.parseToJsonElement(dataJson)
    } catch (error: Exception) {
        throw IllegalArgumentException("扩展包朗读命令返回值不是合法 JSON", error)
    }
    val obj = root as? JsonObject
        ?: throw IllegalArgumentException("扩展包朗读命令返回值必须是 JSON 对象")
    val base64 = obj.stringField("audioBase64")?.let(::stripBase64DataUri)
    val file = obj.stringField("file")
    if ((base64 == null) == (file == null)) {
        throw IllegalArgumentException("扩展包朗读命令必须且只能返回 audioBase64 或 file")
    }
    if (base64 != null && base64.isBlank()) {
        throw IllegalArgumentException("扩展包朗读命令返回的 audioBase64 为空")
    }
    val format = obj.stringField("format")
        ?.takeIf { it.isNotBlank() }
        ?.also {
            require(PACK_TTS_FORMAT.matches(it)) { "扩展包朗读命令返回了非法 format: $it" }
        }
        ?: PACK_TTS_DEFAULT_FORMAT
    return if (base64 != null) {
        PackTtsAudioPayload.Base64(base64, format)
    } else {
        PackTtsAudioPayload.DataFile(file!!, format)
    }
}

/** 把包内 `data/` 相对路径解析成受包含校验保护的 File，越界路径直接失败。 */
fun packTtsDataFile(packsRoot: File, packId: String, relativePath: String): File {
    val id = PackId.parse(packId)
        ?: throw IllegalArgumentException("非法扩展包 id: $packId")
    val relative = RelativePath.parse(relativePath)
        ?: throw IllegalArgumentException("扩展包朗读命令返回了非法文件路径: $relativePath")
    return PackStorageLayout(packsRoot).resolveInData(id, relative)
}

private fun JsonObject.stringField(name: String): String? {
    val value = this[name] ?: return null
    if (value is JsonPrimitive && value.isString) return value.content
    throw IllegalArgumentException("扩展包朗读命令字段 $name 必须是字符串")
}

private fun stripBase64DataUri(value: String): String {
    if (!value.startsWith("data:", ignoreCase = true)) return value
    val marker = value.indexOf(";base64,")
    if (marker < 0) return value
    return value.substring(marker + ";base64,".length)
}