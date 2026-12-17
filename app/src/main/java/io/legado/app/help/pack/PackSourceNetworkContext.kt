package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.app.help.http.PackProxyTransportFactory
import io.legado.app.help.http.parseProxyConfig
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackRuntimeNetwork
import java.util.concurrent.CancellationException

/**
 * 宿主内部「源 → PackRuntimeNetwork」求值与护栏。
 *
 * 冻结分工（方案 §2.2 / W0 处方 §二）：
 * * Cookie、UA、Authorization、完整 headerMap 都不进入包；
 * * 已经求值完成的 proxy/dnsIp 快照不重跑 getHeaderMap（pack:// 与
 *   AnalyzeUrl 内 engineCall 复用快照）；
 * * 没有快照的源入口在**当前书源调用线程**求值一次 `getHeaderMap(false)`，
 *   只消费精确小写 `proxy` 键，不附加登录头；
 * * 动态头递归用「线程 × sourceKey」护栏截断：护栏命中返回
 *   PROXY_CONTEXT_UNAVAILABLE，不递归求值、不回落 Direct；
 * * 该 ThreadLocal 只作求值护栏，不跨队列携带代理；代理本体只存在于
 *   PackRuntimeInvocation/InvocationPlan。
 */
internal object PackSourceNetworkContext {

    private val evaluating = ThreadLocal<MutableSet<String>?>()

    internal fun beginHeaderEvaluation(sourceKey: String) {
        val active = evaluating.get() ?: LinkedHashSet<String>().also(evaluating::set)
        active.add(sourceKey)
    }

    internal fun endHeaderEvaluation(sourceKey: String) {
        val active = evaluating.get() ?: return
        active.remove(sourceKey)
        if (active.isEmpty()) {
            evaluating.remove()
        }
    }

    fun isEvaluating(sourceKey: String?): Boolean {
        if (sourceKey == null) return false
        return evaluating.get()?.contains(sourceKey) == true
    }

    /**
     * 路径 1/2：已有求值完毕的 proxy/dnsIp 字段（不跑任何 JS）。
     * 空/空白 proxy 等于 Direct；proxy 与 dnsIp 互斥（与原
     * `validateDnsIpProxyCompatibility` 同语义）；格式错只兑现为
     * Unavailable，等真正 HTTP 执行时才失败。
     */
    fun fromResolvedProxy(proxy: String?, dnsIp: String?): PackRuntimeNetwork {
        if (proxy.isNullOrBlank()) return PackRuntimeNetwork.Direct
        if (!dnsIp.isNullOrBlank()) {
            return PackRuntimeNetwork.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_INVALID_CONFIG,
                    message = "proxy 与 dnsIp 互斥",
                    path = "http.proxy",
                ),
            )
        }
        return evaluateProxyString(proxy)
    }

    fun evaluateProxyString(raw: String): PackRuntimeNetwork {
        val config = try {
            parseProxyConfig(raw)
        } catch (_: IllegalArgumentException) {
            // 固定文案，不带原串（原串可能含凭证）。
            return PackRuntimeNetwork.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_INVALID_CONFIG,
                    message = "代理配置被宿主解析器拒绝",
                    path = "http.proxy",
                ),
            )
        }
        return PackRuntimeNetwork.Proxy(PackProxyTransportFactory.create(config))
    }

    /**
     * 路径 3：无快照源入口。全部在调用线程同步执行；取消异常原样传播，
     * 其余求值异常转为 Unavailable（不静默直连）。求值受既有脚本上下文
     * 取消/线程生命周期约束，不新开线程、不在 manager 锁内执行。
     *
     * 无 header 规则的源不可能产出 `proxy` 键（本路径 hasLoginHeader=false，
     * 登录头不参与），直接 Direct：既不多跑一次纯 UA 求值，也不在 JVM 单测
     * 环境触碰 Android 配置依赖。
     */
    fun forSource(source: BaseSource): PackRuntimeNetwork {
        if (source.header.isNullOrBlank()) return PackRuntimeNetwork.Direct
        val sourceKey = PackSourceIdentity.of(source) ?: return PackRuntimeNetwork.Direct
        if (isEvaluating(sourceKey)) {
            return PackRuntimeNetwork.Unavailable(contextUnavailable())
        }
        beginHeaderEvaluation(sourceKey)
        try {
            val headerMap = try {
                source.getHeaderMap(false)
            } catch (e: CancellationException) {
                // 正常生命周期取消（离开阅读等），保持原传播语义。
                throw e
            } catch (_: Exception) {
                return PackRuntimeNetwork.Unavailable(
                    PackDiagnostic(
                        code = PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
                        message = "网络头求值失败",
                        path = "http.proxy",
                    ),
                )
            }
            val rawProxy = headerMap["proxy"]
            if (rawProxy.isNullOrBlank()) return PackRuntimeNetwork.Direct
            return evaluateProxyString(rawProxy)
        } finally {
            endHeaderEvaluation(sourceKey)
        }
    }

    private fun contextUnavailable(): PackDiagnostic = PackDiagnostic(
        code = PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
        message = "动态头求值中，网络上下文不可用",
        path = "http.proxy",
    )
}