package io.legado.app.help.pack

import android.graphics.BitmapFactory
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.RelativePath
import io.legado.pack.registry.PackUiEntry
import io.legado.pack.registry.PackUiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * 界面侧挂载协议：扩展包 ui 段只提供声明式挂载点，宿主渲染与点击派发都
 * 以 [PackUiRegistry][io.legado.pack.registry.PackUiRegistry] 的只读快照为准。
 *
 * 点击一律走带挂载条目 [io.legado.pack.api.PackRef] 的
 * `PackEntryPoint.DirectCommand` + `PackCaller.Host` 调用（与朗读引擎同款准入），
 * 禁用/升级/卸载后的陈旧引用在准入阶段失败，绝不按名字重定向。
 *
 * 命令协议（详见 docs/pack-api.md §11）：
 * * 按钮：`{}` 调用，成功可返回 `{"message": "..."}` 提示文本；
 * * 发现页栏：`{}` 调用，返回 `{"entries": [{"title": "...", "page": "..."}]}`，
 *   `page` 必须是同包 ui 段声明的页面 id；
 * * 表单页：`{"action": "schema"}` 返回自描述字段表，
 *   `{"action": "submit", "values": {...}}` 提交并返回 `{"message": "..."}`。
 */
object PackUiMounts {

    /** 表单页字段数上限，与 manifest 每类挂载上限保持同一量级。 */
    const val MAX_FORM_FIELDS: Int = 16

    /** 单个字段 label / 标题字符上限。 */
    const val MAX_LABEL_CHARS: Int = 256

    /** 发现页栏返回条目数上限，超出按该栏红牌处理而不是静默截断。 */
    const val MAX_BAR_ENTRIES: Int = 32

    /**
     * 图标显示前的像素尺寸上限（导入期只限字节数, 像素校验由渲染层
     * 在显示前完成, 见 docs/pack-spec.md §12）。任一边超过即红牌拒绝,
     * 不渲染、不静默缩放。
     */
    const val MAX_ICON_DIMENSION_PX: Int = 512

    /**
     * 首访快照：磁盘上可能有包时先触发一次仅元数据的 manager 恢复（参照
     * McpToolServer 先例），再读内存快照；无包快速路径（磁盘上没有包目录）
     * 跳过 manager 构造与目录扫描，未装扩展的界面路径与原版一致。
     */
    suspend fun awaitSnapshot(): PackUiSnapshot = withContext(Dispatchers.IO) {
        if (PackHost.mayHaveInstalledPacks()) {
            PackHost.manager.list()
        }
        PackHost.uiRegistry.snapshot()
    }

    /** 内存快照直读：只在确信 manager 已初始化的进程内使用。 */
    fun snapshot(): PackUiSnapshot = PackHost.uiRegistry.snapshot()

    /** 以宿主身份执行挂载条目声明的命令；只在 IO 调度上调用。 */
    suspend fun invokeHostCommand(
        entry: PackUiEntry,
        command: String,
        argJson: String,
    ): PackResult = withContext(Dispatchers.IO) {
        PackHost.manager.invokeBlocking(
            PackInvocation(
                expectedRef = entry.ref,
                entry = PackEntryPoint.DirectCommand(command),
                argJson = argJson,
                caller = PackCaller.Host,
            )
        )
    }

    /**
     * 可展示的调用结果文本：错误返回 `[code] message` 红牌文本；成功仅在
     * 返回 `{"message": "..."}` 且非空时给出文本，否则返回 null（无可提示内容）。
     */
    fun resultToastText(result: PackResult): String? {
        if (result.isError) {
            return "[${result.code}] ${result.message ?: result.code}"
        }
        return messageOf(result.dataJson)
    }

    /** 解析成功载荷里的 `message` 字符串；结构非法时按原文返回，不静默吞掉。 */
    private fun messageOf(dataJson: String?): String? {
        val raw = dataJson?.takeIf { it.isNotBlank() } ?: return null
        val element = runCatching { Json.parseToJsonElement(raw) }.getOrElse {
            return raw.take(200)
        }
        val message = (element as? JsonObject)?.get("message") as? JsonPrimitive ?: return null
        return message.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /**
     * 解析包内相对路径到当前修订的 code 目录（导入期已校验包含性，此处
     * 以 canonical 路径再做一次防御检查）。仅 IO 线程调用。
     */
    fun resolvePackFile(entry: PackUiEntry, path: RelativePath): File? {
        val layout = PackStorageLayout(PackHost.packsRoot)
        return try {
            layout.resolveInRevision(entry.ref.id, entry.ref.revision, path)
                .takeIf { it.isFile }
        } catch (_: IllegalArgumentException) {
            // 路径逃逸按缺失处理，界面展示红牌而不是加载
            null
        }
    }

    /**
     * 挂载条目所属修订的 code 根目录: WebView 页与子资源的 file 访问
     * 只允许落在这个目录内。
     */
    fun revisionRoot(entry: PackUiEntry): File =
        PackStorageLayout(PackHost.packsRoot)
            .revisionDir(entry.ref.id, entry.ref.revision)

    /**
     * 页面渲染所需的网络策略: 只认管理器里与挂载条目同一 [io.legado.pack.api.PackRef]
     * 的 manifest; 包不在管理器或 ref 不一致(升级/卸载竞态)时 fail-closed
     * 返回 [NetworkPolicy.None], 绝不按包 id 猜一个新修订的声明。
     * 仅内存读, 不执行包代码; 调用前须已完成 [awaitSnapshot] 的元数据恢复。
     */
    fun networkPolicy(entry: PackUiEntry): NetworkPolicy {
        val info = PackHost.manager.info(entry.packId) ?: return NetworkPolicy.None
        return if (info.ref == entry.ref) info.manifest.network else NetworkPolicy.None
    }

    /** 按 (packId, uiId) 查找当前快照中的挂载条目。 */
    fun findMount(packIdValue: String, uiId: String): PackUiEntry? {
        val packId = PackId.parse(packIdValue) ?: return null
        return snapshot().find(packId, uiId)
    }

    /**
     * 渲染期挂载条目的稳定编码 `packId|uiId|revision|epoch`。packId、uiId 与
     * revision 值的字符集（DNS 标签 / id 正则 / 64 位小写十六进制）都不含
     * `|`，四段切分无歧义。
     *
     * 界面展示时保存该编码；交互（点击/提交/跳转）时用
     * [resolveRenderedMount] 校验当前快照——条目缺失或 ref 变化（升级/卸载
     * 重装产生新 revision 或 epoch）都视为陈旧引用拒绝交互，绝不重定向到
     * 新注册的同 id 条目（docs/pack-spec.md §12 挂载语义）。
     */
    fun encodeMountRef(entry: PackUiEntry): String =
        "${entry.ref.id.value}|${entry.id}|${entry.ref.revision.value}|${entry.ref.epoch}"

    /** 交互期校验: 见 [encodeMountRef]。返回 null 表示渲染时的挂载已失效。 */
    fun resolveRenderedMount(encoded: String): PackUiEntry? {
        val parts = encoded.split('|')
        if (parts.size != 4) return null
        val packIdValue = parts[0]
        val uiId = parts[1]
        val revisionValue = parts[2]
        val epoch = parts[3].toLongOrNull() ?: return null
        val entry = findMount(packIdValue, uiId) ?: return null
        if (entry.ref.revision.value != revisionValue || entry.ref.epoch != epoch) {
            return null
        }
        return entry
    }

    /** 阅读菜单动态区按钮（仅声明了才出现）。 */
    fun readerButtons(): List<PackUiEntry> = snapshot().byKind(PackUiKind.BUTTON)

    /** 发现页栏挂载（仅声明了才出现）。 */
    fun exploreBars(): List<PackUiEntry> = snapshot().byKind(PackUiKind.BAR)

    /** 扩展页面挂载（仅声明了才出现）。 */
    fun pages(): List<PackUiEntry> = snapshot().byKind(PackUiKind.PAGE)

    /** 图标挂载（仅声明了才出现; 当前渲染面为扩展包管理列表）。 */
    fun icons(): List<PackUiEntry> = snapshot().byKind(PackUiKind.ICON)

    /** 显示前的像素尺寸判定（纯函数, 供 JVM 测试与渲染层共用）。 */
    fun iconDimensionWithinLimit(width: Int, height: Int): Boolean =
        width in 1..MAX_ICON_DIMENSION_PX && height in 1..MAX_ICON_DIMENSION_PX

    /**
     * 解析包声明的第一个图标供管理列表渲染。显示前完成像素尺寸校验:
     * 超限、文件缺失或不可解码都以 [PackUiIconOutcome.Rejected] 红牌返回,
     * 不渲染也不静默降级。文件读与图像解码都在 IO 线程调用方完成,
     * 此函数本身只做同步解码, 不得在主线程调用。
     */
    fun resolveIcon(info: PackInfo): PackUiIconOutcome {
        val spec = info.manifest.ui.icons.firstOrNull()
            ?: return PackUiIconOutcome.None
        val entry = PackUiEntry(info.ref, spec)
        val file = resolvePackFile(entry, spec.path)
            ?: return PackUiIconOutcome.Rejected(
                "[COMPONENT_MISSING] ${spec.path.value}"
            )
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return PackUiIconOutcome.Rejected("[IMPORT_INVALID] ${spec.path.value}")
        }
        if (!iconDimensionWithinLimit(bounds.outWidth, bounds.outHeight)) {
            return PackUiIconOutcome.Rejected(
                "[IMPORT_LIMIT_EXCEEDED] ${bounds.outWidth}x${bounds.outHeight}"
            )
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: return PackUiIconOutcome.Rejected("[IMPORT_INVALID] ${spec.path.value}")
        return PackUiIconOutcome.Ready(bitmap)
    }
}

/** 管理列表渲染包图标的结果；[Rejected] 携带红牌文本，绝不静默降级。 */
sealed interface PackUiIconOutcome {
    data class Ready(val bitmap: android.graphics.Bitmap) : PackUiIconOutcome

    /** 包未声明图标，行内不显示图标位（与原版布局一致）。 */
    object None : PackUiIconOutcome

    data class Rejected(val message: String) : PackUiIconOutcome
}

/** 表单字段类型；未列出的类型按整页红牌处理。 */
enum class PackUiFormFieldType(val wire: String) {
    TEXT("text"),
    NUMBER("number"),
    SWITCH("switch");

    companion object {
        fun parse(raw: String): PackUiFormFieldType? =
            entries.firstOrNull { it.wire == raw }
    }
}

/** 自描述表单的一个字段。text/number 以字符串承载，switch 以布尔承载。 */
data class PackUiFormField(
    val name: String,
    val label: String,
    val type: PackUiFormFieldType,
    val valueText: String,
    val valueChecked: Boolean,
    val required: Boolean,
) {
    init {
        require(name.isNotBlank()) { "form field name must not be blank" }
        require(label.length <= PackUiMounts.MAX_LABEL_CHARS) { "form field label is too long" }
    }
}

/** 表单页 schema：manifest 声明字段 → 框架渲染 → 提交调包命令。 */
data class PackUiFormSchema(
    val fields: List<PackUiFormField>,
    val submitLabel: String?,
) {
    init {
        require(fields.size <= PackUiMounts.MAX_FORM_FIELDS) { "too many form fields" }
    }
}

/** 发现页栏的一个条目；[page] 为同包声明的页面 id，非法条目以 [valid]=false 呈现。 */
data class PackUiBarEntry(
    val title: String,
    val page: String?,
    val valid: Boolean,
)

/** 表单 schema 解析结果：失败携带用户可见的红牌文本。 */
sealed interface PackUiFormParse {
    data class Schema(val schema: PackUiFormSchema) : PackUiFormParse
    data class Invalid(val message: String) : PackUiFormParse
}

/** 发现页栏条目解析结果：失败携带用户可见的红牌文本。 */
sealed interface PackUiBarParse {
    data class Entries(val entries: List<PackUiBarEntry>) : PackUiBarParse
    data class Invalid(val message: String) : PackUiBarParse
}

/** 解析表单页 `{"action":"schema"}` 的返回载荷。 */
fun parsePackUiFormSchema(dataJson: String?): PackUiFormParse {
    val raw = dataJson?.takeIf { it.isNotBlank() }
        ?: return PackUiFormParse.Invalid("表单页命令未返回 schema 数据")
    val element = runCatching { Json.parseToJsonElement(raw) }.getOrElse {
        return PackUiFormParse.Invalid("表单页返回的不是合法 JSON")
    }
    val obj = element as? JsonObject
        ?: return PackUiFormParse.Invalid("表单 schema 必须是 JSON 对象")
    val fieldsArray = obj["fields"] as? JsonArray
        ?: return PackUiFormParse.Invalid("表单 schema 缺少 fields 数组")
    if (fieldsArray.size > PackUiMounts.MAX_FORM_FIELDS) {
        return PackUiFormParse.Invalid("表单字段数超过 ${PackUiMounts.MAX_FORM_FIELDS} 上限")
    }
    val fields = mutableListOf<PackUiFormField>()
    for ((index, item) in fieldsArray.withIndex()) {
        val field = item as? JsonObject
            ?: return PackUiFormParse.Invalid("第 ${index + 1} 个字段不是对象")
        val name = (field["name"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: return PackUiFormParse.Invalid("第 ${index + 1} 个字段缺少 name")
        val label = (field["label"] as? JsonPrimitive)?.contentOrNull
            ?: return PackUiFormParse.Invalid("字段 $name 缺少 label")
        if (label.length > PackUiMounts.MAX_LABEL_CHARS) {
            return PackUiFormParse.Invalid("字段 $name 的 label 超过 ${PackUiMounts.MAX_LABEL_CHARS} 字符")
        }
        val typeWire = (field["type"] as? JsonPrimitive)?.contentOrNull
            ?: return PackUiFormParse.Invalid("字段 $name 缺少 type")
        val type = PackUiFormFieldType.parse(typeWire)
            ?: return PackUiFormParse.Invalid("字段 $name 的类型 '$typeWire' 不受支持")
        val valueElement = field["value"]
        val required = (field["required"] as? JsonPrimitive)?.booleanOrNull == true
        fields += if (type == PackUiFormFieldType.SWITCH) {
            PackUiFormField(
                name = name,
                label = label,
                type = type,
                valueText = "",
                valueChecked = (valueElement as? JsonPrimitive)?.booleanOrNull ?: false,
                required = required,
            )
        } else {
            PackUiFormField(
                name = name,
                label = label,
                type = type,
                valueText = (valueElement as? JsonPrimitive)?.contentOrNull ?: "",
                valueChecked = false,
                required = required,
            )
        }
    }
    val submitLabel = (obj["submitLabel"] as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it.isNotBlank() && it.length <= PackUiMounts.MAX_LABEL_CHARS }
    return PackUiFormParse.Schema(PackUiFormSchema(fields, submitLabel))
}

/** 解析发现页栏命令的返回载荷。 */
fun parsePackUiBarEntries(dataJson: String?): PackUiBarParse {
    val raw = dataJson?.takeIf { it.isNotBlank() }
        ?: return PackUiBarParse.Invalid("栏命令未返回条目数据")
    val element = runCatching { Json.parseToJsonElement(raw) }.getOrElse {
        return PackUiBarParse.Invalid("栏命令返回的不是合法 JSON")
    }
    val obj = element as? JsonObject
        ?: return PackUiBarParse.Invalid("栏返回必须是 JSON 对象")
    val entriesArray = obj["entries"] as? JsonArray
        ?: return PackUiBarParse.Invalid("栏返回缺少 entries 数组")
    if (entriesArray.size > PackUiMounts.MAX_BAR_ENTRIES) {
        return PackUiBarParse.Invalid("栏条目数超过 ${PackUiMounts.MAX_BAR_ENTRIES} 上限")
    }
    val entries = entriesArray.mapIndexed { index, item ->
        val entry = item as? JsonObject
        val title = (entry?.get("title") as? JsonPrimitive)?.contentOrNull
        val page = (entry?.get("page") as? JsonPrimitive)?.contentOrNull
        val titleOk = !title.isNullOrBlank() && title.length <= PackUiMounts.MAX_LABEL_CHARS
        val pageOk = !page.isNullOrBlank()
        PackUiBarEntry(
            title = when {
                titleOk -> title
                else -> "第 ${index + 1} 个栏条目无效"
            },
            page = if (titleOk && pageOk) page else null,
            valid = titleOk && pageOk,
        )
    }
    return PackUiBarParse.Entries(entries)
}
