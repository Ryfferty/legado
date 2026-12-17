package io.legado.app.help.pack

import io.legado.app.data.entities.BaseSource
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** 严格 JSON 的无引号字面量（数字/true/false/null）；kotlinx 会把裸标识符当非字符串字面量放过。 */
internal val STRICT_JSON_UNQUOTED: Regex =
    Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null")

/**
 * `java.engineCall` 与 pack:// 路由共用的源命令准入/调用门面。
 *
 * 六层准入与历史 engineCall 的顺序、语义完全一致，任何一层都不放宽：
 * 1. 非主线程（仅阻塞入口检查；挂起入口经 manager.invoke 的 withContext(IO)
 *    分派到包 worker，调用线程只挂起不停靠，网络请求本身也是异步的，
 *    getStrResponseAwait 允许在主线程挂起等待）；
 * 2. 源身份（BaseSource 非空且 PackSourceIdentity 可确定）；
 * 3. 包状态（PACK_NOT_FOUND/DISABLED/NEEDS_RESTART 拒绝，BROKEN 放行自愈）；
 * 4. sourceExported（命令必须显式向书源导出）；
 * 5. expectedRef（以识别时的 info.ref 构造 PackInvocation，过期引用由管理器拒绝）；
 * 6. JSON 参数（normalizeEngineArg 的严格校验）。
 *
 * 包管理器、应用上下文、类加载器等宿主对象不会经本门面暴露给脚本。
 */
object PackSourceBridge {

    private const val ENGINE_CALL_API = "java.engineCall"
    private const val PACK_ROUTE_API = "pack:// 路由"

    /**
     * `java.engineCall` 的阻塞入口。脚本引擎线程调用并停靠等待包 worker，
     * 因此保留主线程拒绝。
     *
     * [network] 为调用级网络旁载：AnalyzeUrl 已求值快照传入；null 表示没有
     * 快照，在六层准入完成后、调用线程入队前按宿主口径求值一次
     * `getHeaderMap(false)`（只消费 proxy 键，不附加登录头）。
     */
    fun engineCallBlocking(
        pack: String,
        cmd: String,
        arg: String?,
        source: BaseSource?,
        network: PackRuntimeNetwork? = null,
    ): String? {
        PackThreading.requireNotMainThread(ENGINE_CALL_API)
        val (liveSource, sourceKey) = requireSourceIdentity(ENGINE_CALL_API, source)
        val packId = PackId.parse(pack)
            ?: throw IllegalArgumentException("无效的扩展包 id: $pack")
        val manager = PackHost.manager
        val invocation = buildSourceInvocation(
            api = ENGINE_CALL_API,
            packId = packId,
            cmd = cmd,
            arg = arg,
            source = liveSource,
            sourceKey = sourceKey,
            manager = manager,
        )
        // 准入（含 PACK_NOT_FOUND 等）先于任何头求值；无包场景不触发
        // getHeaderMap。pack:// 与 AnalyzeUrl 内 engineCall 传已求值快照，
        // 此处不再重跑头规则。
        val resolvedNetwork = network ?: PackSourceNetworkContext.forSource(liveSource)
        val result = invokeThroughRuntime(manager, invocation, resolvedNetwork)
        return resultOrThrow(result)
    }

    /**
     * pack:// 路由的挂起入口。manager.invoke 内部 withContext(IO) 分派到包
     * worker，调用线程不停靠，无需阻塞版主线程检查；其余准入层与
     * `java.engineCall` 完全共用，不向包传递书源 Cookie 或请求头。
     */
    suspend fun invokeSourceCommand(
        packId: PackId,
        command: String,
        argJson: String,
        source: BaseSource?,
        network: PackRuntimeNetwork? = null,
    ): String? {
        val (liveSource, sourceKey) = requireSourceIdentity(PACK_ROUTE_API, source)
        val manager = PackHost.manager
        val invocation = buildSourceInvocation(
            api = PACK_ROUTE_API,
            packId = packId,
            cmd = command,
            arg = argJson,
            source = liveSource,
            sourceKey = sourceKey,
            manager = manager,
        )
        val resolvedNetwork = network ?: PackSourceNetworkContext.forSource(liveSource)
        val result = invokeThroughRuntimeSuspend(manager, invocation, resolvedNetwork)
        return resultOrThrow(result)
    }

    /**
     * 非 Direct 旁载遇到不支持 [PackRuntimeInvoker] 的 manager（未修改的旧宿主
     * 或测试 double）必须显式 PROXY_UNAVAILABLE，绝不回落直连。
     */
    private fun invokeThroughRuntime(
        manager: PackManager,
        invocation: PackInvocation,
        network: PackRuntimeNetwork,
    ): PackResult {
        val runtime = manager as? PackRuntimeInvoker
        if (runtime != null) {
            return runtime.invokeRuntimeBlocking(PackRuntimeInvocation(invocation, network))
        }
        if (network is PackRuntimeNetwork.Direct) {
            return manager.invokeBlocking(invocation)
        }
        throw proxyUnavailable()
    }

    private suspend fun invokeThroughRuntimeSuspend(
        manager: PackManager,
        invocation: PackInvocation,
        network: PackRuntimeNetwork,
    ): PackResult {
        val runtime = manager as? PackRuntimeInvoker
        if (runtime != null) {
            return runtime.invokeRuntime(PackRuntimeInvocation(invocation, network))
        }
        if (network is PackRuntimeNetwork.Direct) {
            return manager.invoke(invocation)
        }
        throw proxyUnavailable()
    }

    private fun proxyUnavailable(): IllegalStateException = IllegalStateException(
        "[PROXY_UNAVAILABLE] 扩展包宿主不支持调用级网络旁载，已拒绝该次调用（不回落直连）"
    )

    private fun requireSourceIdentity(api: String, source: BaseSource?): Pair<BaseSource, String> {
        source ?: throw IllegalStateException("$api 只能在书源或订阅源脚本中调用")
        val sourceKey = PackSourceIdentity.of(source)
            ?: throw IllegalStateException("$api 无法确定当前源身份")
        return source to sourceKey
    }

    private fun buildSourceInvocation(
        api: String,
        packId: PackId,
        cmd: String,
        arg: String?,
        source: BaseSource,
        sourceKey: String,
        manager: PackManager,
    ): PackInvocation {
        val info = manager.info(packId)
            ?: throw IllegalStateException(
                "[PACK_NOT_FOUND] 扩展包 ${packId.value} 未安装" +
                    source.requiredPackHint(packId.value)
            )
        when (info.state) {
            PackState.DISABLED ->
                throw IllegalStateException("[PACK_DISABLED] 扩展包 ${packId.value} 未启用")

            PackState.NEEDS_RESTART ->
                throw IllegalStateException("[NEEDS_RESTART] 扩展包 ${packId.value} 需要重启应用后重新启用")

            // BROKEN 不在此拦截：管理器准入不因 runtimeBroken 拒绝，调用成功即
            // markHealthy 自愈；桥上提前拒绝会让损坏的包永远无法恢复。
            PackState.BROKEN, PackState.ENABLED -> Unit
        }
        val command = info.manifest.commandByName(cmd)
        if (command == null || !command.sourceExported) {
            throw IllegalStateException(
                "[PERMISSION_DENIED] 命令 $cmd 未向书源脚本导出"
            )
        }
        return PackInvocation(
            expectedRef = info.ref,
            entry = PackEntryPoint.SourceCommand(command.name),
            argJson = normalizeEngineArg(api, arg),
            caller = PackCaller.Source(sourceKey, source.getTag()),
        )
    }

    private fun resultOrThrow(result: PackResult): String? {
        if (result.isError) {
            throw IllegalStateException(
                "[${result.code}] ${result.message ?: "扩展包调用失败"}"
            )
        }
        return result.dataJson
    }

    private fun normalizeEngineArg(api: String, arg: String?): String {
        if (arg == null || arg.isBlank()) return ""
        val element = try {
            Json.parseToJsonElement(arg)
        } catch (error: Exception) {
            throw IllegalArgumentException("$api 的 arg 必须是 JSON 字符串", error)
        }
        if (element is JsonPrimitive &&
            !element.isString &&
            !STRICT_JSON_UNQUOTED.matches(element.content)
        ) {
            throw IllegalArgumentException("$api 的 arg 必须是 JSON 字符串")
        }
        return arg
    }
}
