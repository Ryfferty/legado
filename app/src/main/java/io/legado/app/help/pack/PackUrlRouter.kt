package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.help.config.AppConfig
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.PackId
import io.legado.pack.api.PackRuntimeNetwork
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * pack:// 路由（一期仅文本响应）。
 *
 * 语法：`pack://<包id>/<命令>?arg=<URL编码的JSON>`。解析是纯字符串操作，
 * 不使用 android.net.Uri，可在 JVM 单测中直接验证；执行统一走
 * [PackSourceBridge] 的挂起入口，与 `java.engineCall` 共用同一准入链。
 *
 * 约束：
 * * 总开关默认关闭（[AppConfig.packUrlRouteEnabled]），关闭时
 *   [io.legado.app.model.analyzeRule.AnalyzeUrl] 走原解析路径，行为与未引入
 *   该 scheme 前一致；
 * * 识别只登记路由，不执行包代码，首次调用才运行包代码；
 * * 不自动执行包，不为 pack:// 注册外部 Intent 入口；
 * * 不向包传递书源 Cookie/请求头，调用身份仍是宿主计算的
 *   `PackCaller.Source`。
 */
object PackUrlRouter {

    private const val SCHEME_PREFIX = "pack://"
    private const val ARG_PARAM = "arg"

    /** 总开关读取入口；JVM 测试可注入替换，生产环境读 AppConfig（默认关）。 */
    @Volatile
    private var switchProviderForTest: (() -> Boolean)? = null

    fun isRouteEnabled(): Boolean =
        switchProviderForTest?.invoke() ?: AppConfig.packUrlRouteEnabled

    internal fun installSwitchForTest(provider: (() -> Boolean)?) {
        switchProviderForTest = provider
    }

    /**
     * 解析 pack:// 路由 URL。纯字符串操作，不执行包代码、不访问包管理器；
     * 解析失败返回 [PackRoute.Invalid]，分派时转为红牌异常。
     *
     * @param rawUrl 待解析的 URL（调用方传入切掉 UrlOption 后缀后的部分）
     * @param hasUrlOptionSuffix 原始规则串是否带 `,{...}` 选项后缀；pack://
     *   不支持 UrlOption，带后缀直接判非法
     */
    fun parse(rawUrl: String, hasUrlOptionSuffix: Boolean = false): PackRoute {
        val url = rawUrl.trim()
        if (!url.startsWith(SCHEME_PREFIX, ignoreCase = true)) {
            return PackRoute.Invalid("pack:// 路由 URL 必须以 pack:// 开头")
        }
        if (hasUrlOptionSuffix) {
            return PackRoute.Invalid(
                "pack:// 路由不支持 ,{...} URL 选项后缀；arg 中的 JSON 未做 URL 编码也会触发此错误"
            )
        }
        return try {
            parseChecked(url)
        } catch (error: PackUrlFormatException) {
            PackRoute.Invalid(error.message ?: "pack:// 路由 URL 无效")
        }
    }

    /**
     * 路由分派：检查总开关后经 [PackSourceBridge] 准入并调用包命令，返回包
     * 命令的 JSON 结果文本。任何失败都以显式红牌异常抛出，不静默降级。
     *
     * [network] 是 AnalyzeUrl 已求值快照（proxy/dnsIp）的宿主网络旁载；
     * null 时桥在准入后按无快照入口求值。代理只改变传输，目标 host 仍走包
     * network 白名单逐跳检查。
     */
    suspend fun dispatch(
        route: PackRoute,
        source: BaseSource?,
        network: PackRuntimeNetwork? = null,
    ): String? {
        if (!isRouteEnabled()) {
            throw IllegalStateException("[PACK_ROUTE_DISABLED] pack:// 路由未在设置中开启")
        }
        return when (route) {
            is PackRoute.Invalid ->
                throw IllegalStateException("[PACK_ROUTE_INVALID] ${route.message}")

            is PackRoute.Command -> PackSourceBridge.invokeSourceCommand(
                packId = route.packId,
                command = route.command,
                argJson = route.argJson,
                source = source,
                network = network,
            )
        }
    }

    private fun parseChecked(url: String): PackRoute {
        val rest = url.substring(SCHEME_PREFIX.length)
        if (rest.contains('#')) {
            throw PackUrlFormatException("pack:// 路由不支持 fragment")
        }
        val queryStart = rest.indexOf('?')
        val pathPart = if (queryStart == -1) rest else rest.substring(0, queryStart)
        val segments = pathPart.split('/')
        if (segments.size != 2) {
            throw PackUrlFormatException("pack:// 路径必须为 <包id>/<命令> 形式")
        }
        val packId = PackId.parse(segments[0])
            ?: throw PackUrlFormatException("无效的扩展包 id: ${segments[0]}")
        val command = segments[1]
        if (!CommandSpec.isValidName(command)) {
            throw PackUrlFormatException("无效的命令名: $command")
        }
        val argJson = if (queryStart == -1) {
            ""
        } else {
            decodeArgQuery(rest.substring(queryStart + 1))
        }
        return PackRoute.Command(packId, command, argJson)
    }

    /**
     * 查询串只允许出现一次 `arg=`；值按 RFC 3986 百分号编码解码，
     * `+` 不解释为空格（JSON 中的加号无需编码）。
     */
    private fun decodeArgQuery(query: String): String {
        if (query.isEmpty()) return ""
        var argValue: String? = null
        query.split('&').forEach { pair ->
            if (!pair.contains('=')) {
                throw PackUrlFormatException("查询参数必须是 arg=<URL编码的JSON> 形式")
            }
            val name = pair.substringBefore('=')
            if (name != ARG_PARAM) {
                throw PackUrlFormatException("pack:// 查询仅支持 arg 参数，发现 '$name'")
            }
            if (argValue != null) {
                throw PackUrlFormatException("arg 参数最多出现一次")
            }
            argValue = pair.substringAfter('=')
        }
        return percentDecode(argValue!!)
    }

    /**
     * 严格百分号解码：非法 %XX 序列与非法 UTF-8 字节序列都报红牌，
     * 不做替换字符式的静默修复。
     */
    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '%' -> {
                    if (index + 2 >= value.length) {
                        throw PackUrlFormatException("arg 的百分号编码不完整")
                    }
                    val high = hexValue(value[index + 1])
                    val low = hexValue(value[index + 2])
                    if (high == null || low == null) {
                        throw PackUrlFormatException("arg 含非法的百分号编码")
                    }
                    bytes.write((high shl 4) or low)
                    index += 3
                }

                char.code < 0x80 -> {
                    bytes.write(char.code)
                    index++
                }

                else -> {
                    val codePoint = value.codePointAt(index)
                    bytes.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
                    index += Character.charCount(codePoint)
                }
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (error: CharacterCodingException) {
            throw PackUrlFormatException("arg 含非法的 UTF-8 序列")
        }
    }

    private fun hexValue(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> null
    }

    private class PackUrlFormatException(message: String) : Exception(message)
}

/**
 * pack:// 路由的解析结果。[PackRoute.Command] 携带已解码的 arg JSON 文本；
 * [PackRoute.Invalid] 携带红牌原因，分派时抛出。
 */
sealed interface PackRoute {

    data class Command(val packId: PackId, val command: String, val argJson: String) : PackRoute

    data class Invalid(val message: String) : PackRoute
}
