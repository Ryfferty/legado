package io.legado.app.ui.pack

import android.content.Context
import io.legado.app.R
import io.legado.app.help.pack.PackLanDevelopmentConfirmation

/**
 * 深链、网络导入、粘贴导入、扫码导入四个下载入口共用的「局域网开发用途」
 * 确认文案。
 *
 * 确认框在执行任何下载请求之前展示解析后真实地址；明文 HTTP 追加告警，
 * 防止用户把局域网调试选择误当成普通 HTTPS 下载。
 */
internal fun packLanDevelopmentMessage(
    context: Context,
    confirmation: PackLanDevelopmentConfirmation,
): String {
    val addresses = confirmation.addresses.ifEmpty {
        listOf(context.getString(R.string.pack_import_lan_address_unknown))
    }
    val base = context.getString(
        R.string.pack_import_lan_message,
        confirmation.host,
        addresses.joinToString("\n"),
    )
    return if (confirmation.cleartext) {
        base + "\n\n" + context.getString(R.string.pack_import_lan_cleartext_warning)
    } else {
        base
    }
}