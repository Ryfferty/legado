package io.legado.app.service

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig

/**
 * 冷启动后进入前台时，按本机开关尝试自动开启 Web / MCP 服务（上游 #1479）。
 *
 * fork 适配（上游同步决策 v2 D7）：
 * - 两个开关默认关闭，授权只保存在本机的独立偏好文件，不随备份、系统备份或设备迁移；
 * - 只在进程冷启动后的首个前台 Activity 尝试一次，手动开启、磁贴等用户操作会先消费对应机会；
 * - 必须已同意隐私政策；
 * - MCP 还要求「访问令牌保护关闭」或「用户已配置访问令牌」，这里只读取令牌是否已配置，
 *   绝不生成、轮换或写入令牌；不满足时直接跳过，不发起服务启动；
 * - 不引入开机广播；服务空闲停止后不会在本进程内被再次自动拉起。
 */
internal class ServiceAutoStart {
    companion object {
        val process = ServiceAutoStart()

        // 仅保存在本机，不从应用备份、系统备份或设备迁移中获取授权。
        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("service_auto_start", Context.MODE_PRIVATE)

        /**
         * MCP 自动开启的放行条件：本机开关已开、已同意隐私政策，且访问令牌保护关闭
         * 或访问令牌已由用户配置。
         */
        fun mcpAutoStartAllowed(
            switchOn: Boolean,
            consent: Boolean,
            tokenRequired: Boolean,
            tokenConfigured: Boolean
        ): Boolean = switchOn && consent && (!tokenRequired || tokenConfigured)
    }

    val web = ServiceStartupGate()
    val mcp = ServiceStartupGate()

    @MainThread
    fun onForeground(context: Context) {
        if (!web.pending && !mcp.pending) return
        val prefs = preferences(context)
        val consent = LocalConfig.privacyPolicyOk

        fun failed(@StringRes title: Int, error: RuntimeException) {
            val message = context.getString(
                R.string.service_auto_start_failed, context.getString(title)
            )
            AppLog.put(message, error, toast = true)
        }

        web.attempt(
            enabled = consent && prefs.getBoolean(PreferKey.webServiceAutoStart, false),
            running = WebService.isRun,
            start = { WebService.start(context) },
            onFailure = { failed(R.string.web_service, it) }
        )
        // 只读取 {required, token 是否已配置}；不输出令牌内容，也不写入令牌。
        val auth = AppConfig.mcpAuthSnapshot()
        mcp.attempt(
            enabled = mcpAutoStartAllowed(
                switchOn = prefs.getBoolean(PreferKey.mcpServiceAutoStart, false),
                consent = consent,
                tokenRequired = auth.required,
                tokenConfigured = auth.tokenConfigured
            ),
            running = McpService.isRun,
            start = { McpService.start(context) },
            onFailure = { failed(R.string.mcp_service, it) }
        )
    }
}

internal class ServiceStartupGate {
    var pending = true
        private set

    @MainThread
    fun skip() {
        pending = false
    }

    @MainThread
    fun attempt(
        enabled: Boolean,
        running: Boolean,
        start: () -> Unit,
        onFailure: (RuntimeException) -> Unit
    ) {
        if (!pending) return
        // 在发出异步启动指令前消费机会，避免重入、失败或本次手动关闭后重试。
        pending = false
        if (!enabled || running) return
        try {
            start()
        } catch (error: IllegalStateException) {
            onFailure(error)
        } catch (error: SecurityException) {
            onFailure(error)
        }
    }
}
