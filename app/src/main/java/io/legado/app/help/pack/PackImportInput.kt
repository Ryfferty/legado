package io.legado.app.help.pack

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 扩展包管理页「网络导入 / 粘贴导入 / 扫码导入」三个文本入口的纯解析器。
 *
 * 只做分类，不访问网络、不依赖 `android.net.Uri`，因此可在 JVM 单测中直接
 * 断言分流结果：
 *
 * * 绝对 `http(s)` 地址 -> [Download]，由 [PackImportDownloader] 执行协议/
 *   主机策略、时限、大小与可选哈希校验；
 * * 扩展包深链（`legado://import/pack?src=...&sha256=...`，兼容 `yuedu://`
 *   与本 fork 的 `legado-ryz://`）-> 取出 `src`/`sha256` 后按同样规则分流；
 *   路径必须是 `/pack`，与 `OnLineImportActivity` 的深链分派一致；
 * * `content://`/`file://` -> [LocalUri]，直接交给既有 `prepareImport`；
 * * 其余文本 -> [Invalid]，由界面显式报错，不静默回落。
 *
 * 明文 HTTP 与私网/环回目标是否放行不在这里判断：下载器默认只允许公网
 * HTTPS，明文与内部地址目标需界面先经用户显式选择「局域网开发用途」，
 * 否则在下载前以 `PERMISSION_DENIED` 拒绝。
 */
internal sealed class PackImportInput {

    /** 需要受限下载器获取的远程地址；[sha256] 来自深链，可空。 */
    data class Download(val url: String, val sha256: String? = null) : PackImportInput()

    /** 本地 content/file URI，由既有导入管线读取。 */
    data class LocalUri(val uri: String) : PackImportInput()

    /** 无法作为扩展包来源的文本。 */
    data class Invalid(val reason: Reason) : PackImportInput()

    enum class Reason {
        EMPTY,
        UNSUPPORTED_LINK,
        MISSING_SRC,
    }

    companion object {

        /** 深链 scheme；与 Manifest 中 `OnLineImportActivity` 的匹配面保持一致。 */
        private val PACK_LINK_SCHEMES = setOf("legado", "legado-ryz", "yuedu")
        private const val PACK_LINK_PATH = "/pack"

        /** 剪贴板/扫码文本的防御上限；正常下载地址远小于此。 */
        private const val MAX_TEXT_CHARS = 16_384

        fun parse(raw: String): PackImportInput {
            val text = raw.trim()
            if (text.isEmpty()) return Invalid(Reason.EMPTY)
            if (text.length > MAX_TEXT_CHARS) return Invalid(Reason.UNSUPPORTED_LINK)
            if (text.isHttpUrl()) return Download(text)
            val uri = runCatching { URI(text) }.getOrNull()
                ?: return Invalid(Reason.UNSUPPORTED_LINK)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: return Invalid(Reason.UNSUPPORTED_LINK)
            return when (scheme) {
                "content", "file" -> LocalUri(text)
                in PACK_LINK_SCHEMES -> parsePackLink(uri)
                else -> Invalid(Reason.UNSUPPORTED_LINK)
            }
        }

        private fun parsePackLink(uri: URI): PackImportInput {
            if (uri.path != PACK_LINK_PATH) return Invalid(Reason.UNSUPPORTED_LINK)
            val params = parseQuery(uri.rawQuery)
            val src = params["src"]?.trim().orEmpty()
            if (src.isEmpty()) return Invalid(Reason.MISSING_SRC)
            val sha256 = params["sha256"]?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                src.isHttpUrl() -> Download(src, sha256)
                src.startsWith("content://", ignoreCase = true) ||
                    src.startsWith("file://", ignoreCase = true) -> LocalUri(src)
                else -> Invalid(Reason.UNSUPPORTED_LINK)
            }
        }

        /** 与 `Uri.getQueryParameter` 一致：取第一个同名参数，值做百分号解码。 */
        private fun parseQuery(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrEmpty()) return emptyMap()
            val params = LinkedHashMap<String, String>()
            rawQuery.split('&').forEach { pair ->
                if (pair.isEmpty()) return@forEach
                val separator = pair.indexOf('=')
                val key = decode(if (separator < 0) pair else pair.substring(0, separator))
                if (params.containsKey(key)) return@forEach
                val value = if (separator < 0) "" else pair.substring(separator + 1)
                params[key] = decode(value)
            }
            return params
        }

        private fun decode(value: String): String =
            runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }
                .getOrDefault(value)

        private fun String.isHttpUrl(): Boolean =
            startsWith("http://", ignoreCase = true) ||
                startsWith("https://", ignoreCase = true)
    }
}