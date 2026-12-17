package io.legado.app.help.http

import io.legado.pack.api.PackProxyCacheKey
import io.legado.pack.api.PackProxyEndpoint
import io.legado.pack.api.PackProxyTransport
import okhttp3.Credentials
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import javax.net.SocketFactory

/**
 * 宿主侧代理传输工件工厂：把已解析的 [ProxyConfig] 包装成 pack 可见的
 * [PackProxyTransport]。只依赖 JDK 类型；凭证仅由本文件的私有实现闭包持有。
 *
 * 复用点（不重写既有行为）：
 * * [parseProxyConfig] 之后才进入本工厂，格式错误在解析层拒绝；
 * * 认证 SOCKS5 复用 [Socks5SocketFactory]（RFC1929 协议不重写）；
 * * HTTP 407 复用 [shouldRetryProxyAuthentication] 语义；
 * * 不改变 `getProxyClient` 与宿主 `proxyClientCache` 的既有行为。
 */
internal object PackProxyTransportFactory {

    fun create(config: ProxyConfig): PackProxyTransport = HostProxyTransport(config)
}

/**
 * pack 定义的标记接口实现：equals/hashCode 直接委托归一 [ProxyConfig]
 * （含凭证身份），同配置重复解析键相等、换凭证键必变；toString 只给
 * 协议/主机/端口，不序列化、不输出 hash 或用户名。
 */
private class HostProxyCacheKey(
    private val config: ProxyConfig,
) : PackProxyCacheKey {

    override fun equals(other: Any?): Boolean =
        other is HostProxyCacheKey && config == other.config

    override fun hashCode(): Int = config.hashCode()

    override fun toString(): String =
        "HostProxyCacheKey(${config.protocol}:${config.host}:${config.port})"
}

private class HostProxyTransport(
    private val config: ProxyConfig,
) : PackProxyTransport {

    private val authenticatedSocks5: Boolean =
        config.protocol == ProxyProtocol.SOCKS5 && config.credentials != null

    override val cacheKey: PackProxyCacheKey = HostProxyCacheKey(config)

    override val endpoint: PackProxyEndpoint = PackProxyEndpoint(
        scheme = when (config.protocol) {
            ProxyProtocol.HTTP -> "http"
            ProxyProtocol.SOCKS4 -> "socks4"
            ProxyProtocol.SOCKS5 -> "socks5"
        },
        host = config.host,
        port = config.port,
    )

    override val proxy: Proxy = if (authenticatedSocks5) {
        Proxy.NO_PROXY
    } else {
        Proxy(
            config.protocol.proxyType,
            InetSocketAddress(config.host, config.port),
        )
    }

    override val socketFactory: SocketFactory? = if (authenticatedSocks5) {
        Socks5SocketFactory(
            config.host,
            config.port,
            config.credentials!!,
        )
    } else {
        null
    }

    /**
     * 与 [socks5ProxyDns] 同语义：隧道使用保留的目标主机名，这个占位地址
     * 永远不会被直接连接。
     */
    override val dnsLookup: ((String) -> List<InetAddress>)? = if (authenticatedSocks5) {
        { host -> listOf(InetAddress.getByAddress(host, syntheticSocksAddress)) }
    } else {
        null
    }

    override fun httpAuthorization(
        code: Int,
        hasAuthorization: Boolean,
        consecutiveChallenges: Int,
    ): String? {
        val credentials = config.credentials ?: return null
        if (config.protocol != ProxyProtocol.HTTP) return null
        if (!shouldRetryProxyAuthentication(code, hasAuthorization, consecutiveChallenges)) {
            return null
        }
        return Credentials.basic(credentials.username, credentials.password)
    }

    override fun toString(): String = "HostProxyTransport($endpoint)"

    private companion object {
        private val syntheticSocksAddress = byteArrayOf(0, 0, 0, 0)
    }
}