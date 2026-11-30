package io.legado.app.web.mcp

import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.request.httpMethod

/**
 * 记录 MCP 请求活动，供服务空闲计时使用。
 *
 * 时钟使用单调纳秒时间，避免系统时间调整影响计时。只统计通过鉴权的请求：
 * 活动拦截器必须安装在 [configureMcp] 之后，未通过令牌校验的请求会被鉴权拦截器
 * 提前结束。非 GET 请求返回前一直计入活动请求，长任务不会被空闲计时提前停止；
 * GET 是服务端事件流长连接，只刷新活动时间，不阻止空闲停止。
 * [reset] 开启新代次；旧引擎请求迟到的结束携带旧代次，不会影响新引擎的计数。
 */
class McpIdleTracker(
    private val clock: () -> Long = System::nanoTime,
) {

    private var generation = 0L
    private var lastActivityAt: Long? = null
    private var activeRequests = 0

    /**
     * 开始新一代计时，并返回新的代次。
     *
     * 引擎重启时旧引擎的请求可能仍在收尾；[reset] 后这些旧请求
     * 必须被视为上一代，不能影响新引擎的活动计数和空闲时间。
     */
    @Synchronized
    fun reset(): Long {
        generation++
        lastActivityAt = clock()
        activeRequests = 0
        return generation
    }

    /**
     * 登记一个活动请求并返回其代次；请求结束时必须把该代次传给
     * [onRequestFinished]，跨代次的迟到结束会被忽略。
     */
    @Synchronized
    fun onRequestStarted(): Long {
        lastActivityAt = clock()
        activeRequests++
        return generation
    }

    @Synchronized
    fun onRequestFinished(generation: Long) {
        if (generation != this.generation) return
        if (activeRequests <= 0) return
        activeRequests--
        lastActivityAt = clock()
    }

    /**
     * 仅刷新活动时间，不计入活动请求；用于 GET 事件流长连接。
     */
    @Synchronized
    fun onActivity() {
        lastActivityAt = clock()
    }

    @Synchronized
    fun hasActiveRequests(): Boolean = activeRequests > 0

    /**
     * 空闲达到 [timeoutMillis] 且没有在途请求时返回 true；非正数表示不自动停止。
     */
    @Synchronized
    fun isIdleFor(timeoutMillis: Long): Boolean {
        if (timeoutMillis <= 0L) return false
        if (activeRequests > 0) return false
        val lastActivity = lastActivityAt ?: return false
        return clock() - lastActivity >= timeoutMillis * NANOS_PER_MILLI
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        val shared = McpIdleTracker()
    }
}

/**
 * 在 [configureMcp] 之后安装，记录已通过鉴权的 MCP 请求活动；
 * 非 GET 请求处理期间（含调试、校验等长任务）不会触发空闲停止。
 */
fun Application.trackMcpActivity(tracker: McpIdleTracker = McpIdleTracker.shared) {
    intercept(ApplicationCallPipeline.Plugins) {
        val countedAsActive = context.request.httpMethod != HttpMethod.Get
        val activeGeneration = if (countedAsActive) {
            tracker.onRequestStarted()
        } else {
            tracker.onActivity()
            null
        }
        try {
            proceed()
        } finally {
            if (activeGeneration != null) {
                tracker.onRequestFinished(activeGeneration)
            } else {
                tracker.onActivity()
            }
        }
    }
}