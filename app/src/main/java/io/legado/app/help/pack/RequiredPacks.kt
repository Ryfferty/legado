package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackState

/**
 * 书源 requiredPacks 声明的依赖可用性。
 *
 * 只用于导入提示和 engineCall 的错误指引，不参与包调用准入：
 * BROKEN 与 ENABLED 一样可由调用自愈（见 [RequiredPackAvailability.READY]）。
 */
internal enum class RequiredPackAvailability {
    READY,
    MISSING,
    DISABLED,
    NEEDS_RESTART,
    INVALID_ID,
    UNKNOWN,
}

internal data class RequiredPackIssue(
    val packId: String,
    val availability: RequiredPackAvailability,
)

/** 读取并规范化书源声明的扩展包 id；非法值保留原文本，以便导入提示标出格式问题。 */
internal fun BookSource.requiredPackIds(): List<String> =
    requiredPacks.orEmpty()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/**
 * 按已安装包快照解析每个声明的可用性，只返回需要提示的问题（READY 被过滤）。
 * [statusUnavailable] 表示包管理器列表读取失败，此时统一报 UNKNOWN 而不是误报缺失。
 */
internal fun resolveRequiredPackIssues(
    declaredPackIds: List<String>,
    installedPacks: Map<String, PackInfo>,
    statusUnavailable: Boolean = false,
): List<RequiredPackIssue> = declaredPackIds.mapNotNull { rawId ->
    val availability = when {
        PackId.parse(rawId) == null -> RequiredPackAvailability.INVALID_ID
        statusUnavailable -> RequiredPackAvailability.UNKNOWN
        else -> when (installedPacks[rawId]?.state) {
            null -> RequiredPackAvailability.MISSING
            PackState.DISABLED -> RequiredPackAvailability.DISABLED
            PackState.NEEDS_RESTART -> RequiredPackAvailability.NEEDS_RESTART
            PackState.ENABLED, PackState.BROKEN -> RequiredPackAvailability.READY
        }
    }
    if (availability == RequiredPackAvailability.READY) null
    else RequiredPackIssue(rawId, availability)
}

/** engineCall 报 PACK_NOT_FOUND 且该包被当前书源声明依赖时追加的安装指引。 */
internal const val REQUIRED_PACK_INSTALL_HINT =
    "；当前书源已在 requiredPacks 中声明该包，请到「设置 → 扩展包管理」安装后重试"

/**
 * 仅当当前源是 [BookSource] 且在 requiredPacks 中声明了 [packId] 时返回安装指引。
 * 订阅源/朗读源没有 requiredPacks 字段，保持原有错误文本不变。
 */
internal fun BaseSource.requiredPackHint(packId: String): String {
    val bookSource = this as? BookSource ?: return ""
    return if (bookSource.requiredPackIds().contains(packId)) {
        REQUIRED_PACK_INSTALL_HINT
    } else {
        ""
    }
}