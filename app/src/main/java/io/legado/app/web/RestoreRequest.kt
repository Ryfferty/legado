package io.legado.app.web

import androidx.annotation.Keep
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import java.net.URLDecoder

/**
 * `/restoreBackupFromUrl` 的请求体解析与恢复参数判定。
 *
 * 同时接受两种写法：
 * - 原始 JSON：`{"url":"http://.../backup.zip","restart":true}`
 * - 表单编码：`postData=%7B%22url%22...%7D`
 *
 * 移植自上游 f1b17afa0（#1465）。fork 适配见 [restartSkipReason] 与 [rollbackUsesLan]：
 * 重启保持显式可选，但进程内 MCP 服务在线时不再结束进程；恢复出错后用恢复前备份自动回滚。
 */
internal object RestoreRequest {

    @Keep
    data class Payload(
        val url: String?,
        val restart: Boolean? = null,
        val mode: String? = null,
    )

    fun parse(postData: String?): Payload? {
        val raw = postData?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val json = when {
            raw.startsWith("{") -> raw
            raw.startsWith("postData=") -> runCatching {
                URLDecoder.decode(raw.removePrefix("postData="), "UTF-8")
            }.getOrDefault("")
            else -> raw
        }
        return GSON.fromJsonObject<Payload>(json)
            .getOrNull()
            ?.takeIf { !it.url.isNullOrBlank() }
    }

    fun isTrueFlag(value: String?): Boolean =
        value == "1" || value.equals("true", ignoreCase = true)

    /** mode=lan（默认，与 /backup 产出一致）/ full（完整备份，可能需要备份密码） */
    fun isLanTransfer(mode: String?): Boolean = when (mode?.lowercase()) {
        null, "", "lan" -> true
        "full" -> false
        else -> throw IllegalArgumentException("mode 只支持 lan 或 full")
    }

    /**
     * fork 适配：重启只在调用方显式要求（restart=1/true）时才尝试。
     * 返回 null 表示可以调度重启；否则返回跳过原因，原样放进响应的 `restartSkipped`。
     * - 应用不在前台：拉不起界面，不结束进程（与上游一致）；
     * - MCP 服务正在运行：结束进程会切断全部 SSE/JSON-RPC 会话并丢弃扩展包运行态，
     *   fork 选择跳过，由调用方在方便时手动重启应用。
     */
    fun restartSkipReason(
        requested: Boolean,
        appForeground: Boolean,
        mcpServiceRunning: Boolean,
    ): String? = when {
        !requested -> null
        !appForeground -> "app_in_background"
        mcpServiceRunning -> "mcp_service_running"
        else -> null
    }

    /**
     * fork 适配（v2 D3）：恢复执行出错后用恢复前备份自动回滚时，应按哪种语义恢复。
     *
     * 恢复前备份的 `preRestoreMode` 为 `full` 时按完整备份语义回滚；为 `lan`，或完整备份
     * 失败后回退生成的 `lan_fallback` 时，按局域网语义回滚——这类备份不含 Cookie、服务器设置、
     * 源/书籍变量，不能按完整备份语义恢复。未知取值按更保守的局域网语义处理。
     */
    fun rollbackUsesLan(preRestoreMode: String?): Boolean = preRestoreMode != "full"
}
