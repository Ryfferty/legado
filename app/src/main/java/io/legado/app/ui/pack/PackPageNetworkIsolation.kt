package io.legado.app.ui.pack

import io.legado.pack.api.NetworkPolicy
import java.util.Locale

/**
 * 扩展包 WebView 页的网络隔离机制(纯函数, 供 JVM 单测与 `PackWebPageActivity` 共用)。
 *
 * 页面网络按包 manifest 的 `network` 声明分三档, 与包运行时网络原语共用同一
 * 策略对象, 但页面只获得"声明域上的 connect 类(WebSocket 等)"这一项能力:
 *
 * * `none`(缺省): `WebSettings.blockNetworkLoads = true` 在网络层阻断全部
 *   http/https/ws/wss。WebSocket 不经过 `shouldInterceptRequest`/
 *   `shouldOverrideUrlLoading`, Chromium 只在 BlockNetworkLoads 生效时经
 *   `WillInterceptWebSocket` 丢弃握手(`android_webview/browser/
 *   aw_content_browser_client.cc`; 特性 `kWebViewBlockNetworkLoadsForWebSockets`
 *   默认开启), 因此网络层开关是未声明 network 的页面拦 WS 的关键防线; 宿主
 *   另注入 `connect-src 'none'` CSP 作渲染器侧兜底(Blink 在 WS 建连前校验)。
 * * `patterns`: 白名单页面必须能建 WS, 网络层不能全禁, 于是
 *   `blockNetworkLoads = false`, WS 由宿主下发的 CSP `connect-src` 约束:
 *   每个 `DomainPattern` 展开 http/https/ws/wss 四个显式 scheme(通配端口),
 *   白名单外 host 在渲染器内即被拒并触发 `securitypolicyviolation`。CSP 从
 *   **响应头**与 HTML meta 两处下发: 响应头覆盖文档首字节(含 `<head>` 之前
 *   的早期脚本)、meta 作字节级兜底(见 [injectCspMeta])。`frame-src`/
 *   `object-src 'none'` 关闭嵌套文档, 防止 `data:`/`blob:` 子文档不继承
 *   connect-src 而逃逸。
 * * `open`: 导入/启用时已要求显式确认任意网络(`PackGrant.networkOpenApproved`),
 *   页面同样只放开 connect 类, 用 `ws: wss: http: https:` 四个 scheme 源
 *   (不用 `*`, 避免不同 WebView 版本对 "`*` 是否匹配 ws" 的分歧)。
 *
 * 为什么显式 scheme: CSP host-source 省略 scheme 时, 匹配继承文档自身 scheme
 * (`services/network/public/cpp/content_security_policy/csp_source.cc` 的
 * `SourceAllowScheme`); 包页面是 `file:` 文档, 省略 scheme 的域源不会命中
 * wss/http。ws 源命中 wss 属于 CSP 的升级匹配(`MatchScheme`: ws→wss),
 * 这里仍同时列出 ws/wss, 不依赖版本行为。
 *
 * 注入是**字节级**的: 只在文档字节流中插入 ASCII meta, 原始字节(含非法 UTF-8
 * 或 GBK 等本地编码字节)逐字节保留, 编码探测(BOM/`<meta charset>`)行为与
 * file 加载一致——不做解码再编码, 避免破坏非 UTF-8 页面。UTF-16 文档(BOM
 * 识别)按其字节序对齐插入, 不产生半字移位。
 */
internal object PackPageNetworkIsolation {

    /** CSP 指令: connect 类(fetch/XHR/EventSource/sendBeacon/WebSocket)全部拒绝。 */
    const val CSP_CONNECT_SRC_NONE = "connect-src 'none'"

    /** 宿主下发的 CSP 响应头名; `WebResourceResponse` 的响应头会进入文档策略。 */
    const val CSP_HEADER_NAME = "Content-Security-Policy"

    /** `network` 声明页面的本地资源白名单: 不含任何网络 scheme。 */
    private const val LOCAL_SOURCES = "'self' file: data: blob:"

    /** connect 类里的本地源(blob/data 不发起网络请求), 保持包内生成物可用。 */
    private const val LOCAL_CONNECT_SOURCES = " blob: data:"

    /** 声明页面的 connect 类 scheme(带端口通配), 提示包作者 ws/wss 均被显式允许。 */
    private val PAGE_NETWORK_SCHEMES = listOf("http", "https", "ws", "wss")

    /** `<head>`/`<!doctype>` 内查找闭尖括号的窗口, 超窗回落到文档头注入。 */
    private const val TAG_CLOSE_WINDOW_CHARS = 512

    private const val HEAD_TAG = "<head"
    private const val DOCTYPE_TAG = "<!doctype"

    /**
     * 按包 `network` 声明生成页面 CSP: 未声明一律 `connect-src 'none'`;
     * 白名单只放行声明域(含 ws/wss), 开放网络放行全部网络 scheme。
     * 非 none 档同时锁死子资源/嵌套文档到包内本地资源。
     */
    fun cspFor(policy: NetworkPolicy): String = when (policy) {
        NetworkPolicy.None -> CSP_CONNECT_SRC_NONE
        is NetworkPolicy.Allowlist ->
            documentCsp(allowlistConnectSources(policy) + LOCAL_CONNECT_SOURCES)
        is NetworkPolicy.Open -> documentCsp("ws: wss: http: https:$LOCAL_CONNECT_SOURCES")
    }

    /**
     * 非 none 档的完整 CSP: `connect-src` 只按声明展开; 其余 fetch 指令与
     * `default-src` 只允许包内 file 与内联(页面素材/样式), 网络子资源一律
     * 拒绝(与宿主 `shouldInterceptRequest` 的空响应互为兜底)。`frame-src`/
     * `object-src 'none'` 阻止嵌套文档(含 `data:`/`blob:` 无策略继承的子文档)。
     */
    private fun documentCsp(connectSources: String): String = buildString {
        append("default-src ").append(LOCAL_SOURCES).append("; ")
        append("script-src 'self' 'unsafe-inline' 'unsafe-eval' file: blob:; ")
        append("style-src 'self' 'unsafe-inline' file: data:; ")
        append("img-src ").append(LOCAL_SOURCES).append("; ")
        append("font-src 'self' file: data:; ")
        append("media-src ").append(LOCAL_SOURCES).append("; ")
        append("worker-src 'self' file: blob:; ")
        append("connect-src ").append(connectSources).append("; ")
        // 表单提交是导航而非 connect 类; POST 导航不保证经过 shouldOverrideUrlLoading,
        // 直接禁用, 页面网络只保留声明域上的 connect 类能力
        append("form-action 'none'; frame-src 'none'; object-src 'none'")
    }

    /**
     * 白名单域展开: `DomainPattern` 已规范化(小写、无 scheme/端口/路径,
     * 通配仅 `*.` 前缀), 直接作为 CSP host-source；`:*` 与包的 host 级
     * 策略一致(运行时 HTTP 白名单不区分子域之外的端口)。
     */
    private fun allowlistConnectSources(policy: NetworkPolicy.Allowlist): String =
        buildString {
            policy.patterns.forEach { pattern ->
                PAGE_NETWORK_SCHEMES.forEach { scheme ->
                    append(scheme).append("://").append(pattern.value).append(":* ")
                }
            }
        }.trimEnd()

    /** 指定策略的 meta 标签原文(纯 ASCII; 策略由受校验的域模式拼成, 无引号/尖括号)。 */
    fun metaTag(csp: String): String =
        """<meta http-equiv="Content-Security-Policy" content="$csp">"""

    /** 注入的 meta 标签原文(未声明 network 的默认策略)。 */
    val cspMetaTag: String = metaTag(CSP_CONNECT_SRC_NONE)

    /**
     * 是否按 HTML 文档注入: 只有 `text/html` 解析的文档才会执行页面脚本,
     * 注入才有意义。其他扩展名不注入 meta: `.xhtml` 走 XML 解析, 插入未
     * 自闭合的 meta 会破坏良构性; 声明了 network 的包由宿主把非 HTML 主文档
     * 按 `text/plain` 提供(响应头 CSP 仍覆盖), 未声明时交回 file 加载
     * (网络层防线覆盖其 WS)。
     */
    fun isHtmlDocument(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        return lower.endsWith(".html") || lower.endsWith(".htm")
    }

    /**
     * 在文档字节流的 `<head>` 开标签之后(无 head 时 `<!doctype>` 之后, 再无则
     * 文档最前)插入 CSP meta, 返回新字节流。开标签匹配大小写不敏感, 且要求
     * 后随空白/`>`/`/`, 排除 `<header`; 闭尖括号扫描跳过引号内的 `>`。回退到
     * 文档最前只发生在既无 head 又无 doctype 的文档上(此时不存在置于 doctype
     * 之前触发怪异模式的问题); 回退注入若未生效, 响应头 CSP 与(未声明
     * network 时的)网络层防线仍覆盖。
     */
    fun injectCspMeta(bytes: ByteArray, csp: String = CSP_CONNECT_SRC_NONE): ByteArray {
        val doc = EncodedDocument.of(bytes)
        val insertAt = findInsertionIndex(doc) ?: doc.bodyStart
        val payload = doc.encode(metaTag(csp))
        return bytes.copyOf(insertAt) + payload +
            bytes.copyOfRange(insertAt, bytes.size)
    }

    private fun findInsertionIndex(doc: EncodedDocument): Int? =
        tagEndIndex(doc, HEAD_TAG) ?: tagEndIndex(doc, DOCTYPE_TAG)

    /** 命中开标签时返回其闭尖括号之后的位置; 未命中/超窗返回 null。 */
    private fun tagEndIndex(doc: EncodedDocument, tag: String): Int? {
        val tagLength = tag.length
        var index = doc.bodyStart
        while (index + tagLength * doc.unit <= doc.end) {
            if (matchesAt(doc, index, tag)) {
                val afterTag = index + tagLength * doc.unit
                if (!isNameContinuation(doc.charAtOrNull(afterTag))) {
                    return tagCloseIndex(doc, afterTag)?.let { it + doc.unit }
                }
            }
            index += doc.unit
        }
        return null
    }

    /** 引号感知的 `>` 扫描: 属性值引号内的 `>` 不算标签结束。 */
    private fun tagCloseIndex(doc: EncodedDocument, from: Int): Int? {
        var inSingle = false
        var inDouble = false
        var scanned = 0
        var index = from
        while (index + doc.unit <= doc.end && scanned < TAG_CLOSE_WINDOW_CHARS) {
            when (doc.charAt(index)) {
                '"'.code -> if (!inSingle) inDouble = !inDouble
                '\''.code -> if (!inDouble) inSingle = !inSingle
                '>'.code -> if (!inSingle && !inDouble) return index
            }
            index += doc.unit
            scanned++
        }
        return null
    }

    /** 大小写不敏感的开标签匹配(ASCII 字母折叠, 其余字符精确)。 */
    private fun matchesAt(doc: EncodedDocument, index: Int, tag: String): Boolean {
        for (offset in tag.indices) {
            val expected = tag[offset].code
            val actual = doc.charAtOrNull(index + offset * doc.unit) ?: return false
            if (actual == expected) continue
            if (expected in 'a'.code..'z'.code && actual == (expected xor 0x20)) continue
            return false
        }
        return true
    }

    /** `<head` 后随字母/数字说明是别的标签名(如 `<header`), 不能当作 head 开标签。 */
    private fun isNameContinuation(char: Int?): Boolean {
        if (char == null) return false
        return char in 'a'.code..'z'.code || char in 'A'.code..'Z'.code ||
            char in '0'.code..'9'.code
    }

    /**
     * 以"字符单元"读取的编码文档: 无 BOM/UTF-8 BOM 时按 8 位编码逐字节读
     * (ASCII 字节与所有本地编码共享), UTF-16 BOM 时按对应字节序两字节读。
     * 所有位置都对齐到字符单元, 插入不会产生半字移位。
     */
    private class EncodedDocument(
        val bytes: ByteArray,
        val bodyStart: Int,
        val unit: Int,
        private val bigEndian: Boolean,
    ) {

        val end: Int = bytes.size

        fun charAt(index: Int): Int = charAtOrNull(index)
            ?: throw IndexOutOfBoundsException("index=$index unit=$unit")

        fun charAtOrNull(index: Int): Int? {
            if (index < bodyStart || index + unit > end) return null
            if (unit == 1) {
                return bytes[index].toInt() and 0xFF
            }
            val first = bytes[index].toInt() and 0xFF
            val second = bytes[index + 1].toInt() and 0xFF
            return if (bigEndian) (first shl 8) or second else (second shl 8) or first
        }

        /** 按文档编码生成 ASCII 文本的字节(UTF-16 时含对应字节序, 不加 BOM)。 */
        fun encode(text: String): ByteArray {
            if (unit == 1) {
                val out = ByteArray(text.length)
                for (index in text.indices) out[index] = text[index].code.toByte()
                return out
            }
            val out = ByteArray(text.length * 2)
            for (index in text.indices) {
                val char = text[index].code
                if (bigEndian) {
                    out[index * 2] = (char ushr 8).toByte()
                    out[index * 2 + 1] = char.toByte()
                } else {
                    out[index * 2] = char.toByte()
                    out[index * 2 + 1] = (char ushr 8).toByte()
                }
            }
            return out
        }

        companion object {

            /** BOM 识别: 只认 UTF-8/UTF-16LE/UTF-16BE 三种, 其余按 8 位编码。 */
            fun of(bytes: ByteArray): EncodedDocument {
                return when {
                    bytes.size >= 3 &&
                        (bytes[0].toInt() and 0xFF) == 0xEF &&
                        (bytes[1].toInt() and 0xFF) == 0xBB &&
                        (bytes[2].toInt() and 0xFF) == 0xBF ->
                        EncodedDocument(bytes, bodyStart = 3, unit = 1, bigEndian = false)

                    bytes.size >= 2 &&
                        (bytes[0].toInt() and 0xFF) == 0xFF &&
                        (bytes[1].toInt() and 0xFF) == 0xFE ->
                        EncodedDocument(bytes, bodyStart = 2, unit = 2, bigEndian = false)

                    bytes.size >= 2 &&
                        (bytes[0].toInt() and 0xFF) == 0xFE &&
                        (bytes[1].toInt() and 0xFF) == 0xFF ->
                        EncodedDocument(bytes, bodyStart = 2, unit = 2, bigEndian = true)

                    else -> EncodedDocument(bytes, bodyStart = 0, unit = 1, bigEndian = false)
                }
            }
        }
    }
}
