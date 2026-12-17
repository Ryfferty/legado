package io.legado.pack.api

import java.net.InetAddress
import java.net.Proxy
import javax.net.SocketFactory

/**
 * 调用级网络传输旁载。由宿主在调用线程构造，经 [PackRuntimeInvocation] 进入
 * manager、在 admit 临界区内冻结进 InvocationPlan，再由 runPlan 装入
 * [PackCallContext]。不可变、非 JSON、不可持久化；包 JS/DEX/manifest 均无
 * 构造或读取通道。
 */
sealed interface PackRuntimeNetwork {
    /** 无代理：批八前 pack 自建客户端的默认行为，逐字节等价。 */
    data object Direct : PackRuntimeNetwork {
        override fun toString(): String = "PackRuntimeNetwork.Direct"
    }

    /** 宿主选择的一条代理传输。transport 由宿主实现并持有凭证。 */
    data class Proxy(val transport: PackProxyTransport) : PackRuntimeNetwork {
        override fun toString(): String = "PackRuntimeNetwork.Proxy"
    }

    /**
     * 有代理意图但拿不到可用 transport（格式错／头求值失败／动态头重入）。
     * 只在 PackHttpClientImpl.execute 实际发起 HTTP 处兑现为显式失败；
     * crypto／KV／log／storage 原语不因它失败。
     */
    data class Unavailable(val diagnostic: PackDiagnostic) : PackRuntimeNetwork {
        override fun toString(): String =
            "PackRuntimeNetwork.Unavailable(code=${diagnostic.code.wire})"
    }
}

/** 代理服务器地址：仅 scheme/host/port，无 userinfo、query、fragment。 */
class PackProxyEndpoint(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    init {
        require(scheme == "http" || scheme == "socks4" || scheme == "socks5") {
            "unsupported proxy scheme"
        }
        require(host.isNotBlank()) { "proxy host must not be blank" }
        require(port in 1..65535) { "proxy port must be between 1 and 65535" }
    }

    /** 固定安全格式 "scheme://host:port"，IPv6 host 带方括号；无 userinfo。 */
    override fun toString(): String =
        "$scheme://" + (if (host.contains(':')) "[$host]" else host) + ":$port"

    override fun equals(other: Any?): Boolean =
        other is PackProxyEndpoint &&
            scheme == other.scheme &&
            host == other.host &&
            port == other.port

    override fun hashCode(): Int {
        var result = scheme.hashCode()
        result = 31 * result + host.hashCode()
        result = 31 * result + port
        return result
    }
}

/**
 * pack 定义的无字段标记接口；equals/hashCode/toString 由宿主实现类负责。
 * 同配置重复解析必须相等，换凭证必须不等；宿主实现不得在 toString 中输出
 * 凭证或哈希。
 */
interface PackProxyCacheKey

/**
 * 宿主实现的代理传输工件。只依赖 JDK 类型；实现位于宿主层，pack 不 import
 * 任何宿主类型。
 */
interface PackProxyTransport {
    val cacheKey: PackProxyCacheKey
    val endpoint: PackProxyEndpoint

    /** 普通 HTTP／无认证 SOCKS 为宿主产出的 Proxy；认证 SOCKS5 为 [Proxy.NO_PROXY]。 */
    val proxy: Proxy

    /** 仅认证 SOCKS5 非 null；复用宿主既有的 SOCKS5 SocketFactory。 */
    val socketFactory: SocketFactory?

    /** 仅认证 SOCKS5 非 null；pack 适配为自己的 DNS 实现，不导入宿主类型。 */
    val dnsLookup: ((String) -> List<InetAddress>)?

    /**
     * 仅 HTTP 代理收到 407 时被 pack 的 proxyAuthenticator 调用；返回要补的
     * `Proxy-Authorization` 值，或 null（不再重试）。返回的凭证值只在 pack
     * 的代理认证器内使用，绝不进入 JS／报告／源站请求。
     */
    fun httpAuthorization(
        code: Int,
        hasAuthorization: Boolean,
        consecutiveChallenges: Int,
    ): String?

    /** 固定脱敏文本（如 "HostProxyTransport(http://host:port)"），不打印凭证。 */
    override fun toString(): String
}

/** 宿主专用包装：原 invocation + 调用级网络旁载；不取代原 [PackInvocation]。 */
class PackRuntimeInvocation(
    val invocation: PackInvocation,
    val network: PackRuntimeNetwork,
) {
    override fun toString(): String = "PackRuntimeInvocation(network=$network)"
}

/**
 * 新增独立宿主入口；原 [PackManager] 接口不加任何抽象方法。
 * 生产 DefaultPackManager 与宿主 HostPackManager 均实现／转发。
 */
interface PackRuntimeInvoker {
    suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult
    fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult
}