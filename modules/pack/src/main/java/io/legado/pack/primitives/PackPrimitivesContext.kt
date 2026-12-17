package io.legado.pack.primitives

import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackComponentInvoker
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackCrypto
import io.legado.pack.api.PackDeviceView
import io.legado.pack.api.PackHttpClient
import io.legado.pack.api.PackJsProtocol
import io.legado.pack.api.PackKeyValueStore
import io.legado.pack.api.PackLogger
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorage
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException

internal class PackPrimitivesContext(
    override val ref: PackRef,
    override val manifest: PackManifest,
    override val platform: PackPlatform,
    override val storage: PackStorage,
    override val kv: PackKeyValueStore,
    override val http: PackHttpClient,
    override val crypto: PackCrypto,
    override val logger: PackLogger,
    override val components: PackComponentInvoker,
    override val limits: PackResourceLimits,
    override val device: PackDeviceView? = null,
    private val httpClient: PackHttpClientImpl?,
) : PackContext, AutoCloseable {

    /** X3 只读 HTTP 缓存快照；scope 尚未创建 client 时由 manager 自组 known-empty。 */
    internal fun httpCacheStats(): PackMetricsSnapshot.HttpCacheSnapshot? = httpClient?.cacheStats()

    override fun close() {
        httpClient?.close()
    }
}

internal class PackComponentInvokerImpl(
    private val ref: PackRef,
    private val guard: PackEpochGuard,
    private val invokeComponent: (componentId: String, command: String, argJson: String, call: PackCallContext) -> String,
) : PackComponentInvoker {

    override fun invoke(
        componentId: String,
        command: String,
        argJson: String,
        call: PackCallContext,
    ): String {
        guard.ensureActive()
        if (call.packRef != ref) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "component call context belongs to another revision",
                    path = "components.$componentId",
                ),
            )
        }
        if (argJson.length > PackJsProtocol.MAX_JSON_CHARS) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                    message = "component argument exceeds ${PackJsProtocol.MAX_JSON_CHARS} characters",
                    path = "components.$componentId",
                ),
            )
        }
        call.checkActive()
        // 成员函数与本构造器函数型属性同名时 `invoke(...)` 会解析成成员函数
        // （自递归）；这里的属性必须用不同名字，嵌套组件调用才真正下发给 manager。
        val result = invokeComponent(componentId, command, argJson, call)
        call.checkActive()
        return result
    }
}