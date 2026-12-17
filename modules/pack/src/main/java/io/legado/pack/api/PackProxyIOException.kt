package io.legado.pack.api

import java.io.IOException

/**
 * 代理阶段标记异常。类型本体定义在 pack（分类判定点在 pack 的
 * PackHttpClientImpl），抛点在宿主适配层（SOCKS5 协议实现等，宿主到 pack
 * 的依赖方向允许 import 本类型）。pack 侧只按类型分类，绝不匹配异常消息
 * 文本；原调用方仍作为 [IOException] 接收，行为不变。
 */
sealed class PackProxyIOException(message: String) : IOException(message) {

    /** 认证被拒（RFC1929 口令子协商失败、本地凭证非法）→ PROXY_AUTH_FAILED。 */
    class Authentication(message: String) : PackProxyIOException(message)

    /** 连接／协商失败（方法协商被拒、CONNECT 回复非 0、管道中断）→ PROXY_CONNECT_FAILED。 */
    class Connect(message: String) : PackProxyIOException(message)
}