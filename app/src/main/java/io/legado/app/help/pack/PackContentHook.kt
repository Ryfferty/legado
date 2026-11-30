package io.legado.app.help.pack

import io.legado.app.constant.AppLog
import io.legado.app.utils.toastOnUi
import io.legado.pack.api.HookSpec
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackJsProtocol
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splitties.init.appCtx
import kotlin.coroutines.cancellation.CancellationException

/**
 * 内容 hook（阅读净化环节挂点）运行器。
 *
 * 挂点在 `ContentProcessor.getContent` 的替换规则链之后、标题重加与分段
 * 之前（详见 docs/pack-api.md §12）：入参为当章净化后的正文文本，返回
 * 处理后的正文。约束：
 *
 * * 只作用于阅读链路（`ReadBook.processChapterContent`），不进入章节缓存
 *   写回、导出、Web 正文与编辑正文等出口，包停用/卸载后下一次加载即撤销，
 *   不污染落盘正文；
 * * 未启用且未声明 hook 的包零影响：`contentHook()` 返回 null 时
 *   `getContent` 与原版行为完全一致；
 * * 每个包的每个 hook 顺序调用（包按 id 稳定排序、hook 按声明顺序），
 *   前一个 hook 的输出是后一个的输入；
 * * 走 `PackManager.invokeBlocking`（派发到包 worker，超时沿用
 *   `PackCall` 默认 10s、硬上限 30s），调用线程仅停靠等待；
 * * 失败＝红牌：诊断进 `AppLog` 并向用户提示，正文保留该次调用前的原文，
 *   绝不静默吞错，也绝不把错误文本写进正文。
 */
object PackContentHook {

    private const val API = "pack content hook"

    /** hook 入参与返回的唯一载荷字段名。 */
    const val CONTENT_FIELD = "content"

    /** 失败上报出口；JVM 测试可注入替换，生产写 AppLog 并向用户提示。 */
    @Volatile
    private var failureSinkForTest: ((PackInfo, HookSpec, PackDiagnostic) -> Unit)? = null

    internal fun installFailureSinkForTest(
        sink: ((PackInfo, HookSpec, PackDiagnostic) -> Unit)?,
    ) {
        failureSinkForTest = sink
    }

    /**
     * 可参与内容 hook 的包：ENABLED 直调；BROKEN 与 `java.engineCall`、
     * 朗读引擎同款放行，成功即自愈；DISABLED/NEEDS_RESTART 属于显式撤下，
     * 不再进入净化链。按 pack id 稳定排序保证多包结果确定。
     */
    fun hookTargets(infos: List<PackInfo>): List<PackInfo> = infos.asSequence()
        .filter { it.state == PackState.ENABLED || it.state == PackState.BROKEN }
        .filter { it.manifest.hooks.isNotEmpty() }
        .sortedBy { it.ref.id.value }
        .toList()

    /**
     * 净化链的 hook 入口。无包声明内容 hook 时返回 null（调用方零开销，
     * `getContent` 行为与原版一致）；返回的函数要求在后台线程执行。
     * 每次调用都重新读取当前包状态，包启停/卸载后下一次取值即生效。
     *
     * 无包快速路径：磁盘上没有任何包目录时直接返回 null，不构造、不访问
     * 包管理器（构造即触发 `files/packs` 恢复扫描，扫描异常会进入阅读加
     * 载错误路径），未装扩展的阅读链路与原版一致。
     */
    fun contentHook(): ((String) -> String)? {
        if (!PackHost.mayHaveInstalledPacks()) return null
        val targets = hookTargets(PackHost.manager.list())
        if (targets.isEmpty()) return null
        return { content -> applyHooks(targets, content) }
    }

    /** 逐包逐 hook 串行应用；任一失败保留该次输入并继续后续包。 */
    internal fun applyHooks(targets: List<PackInfo>, content: String): String {
        PackThreading.requireNotMainThread(API)
        var current = content
        targets.forEach { info ->
            info.manifest.hooks.forEach { hook ->
                current = invokeHook(info, hook, current)
            }
        }
        return current
    }

    private fun invokeHook(info: PackInfo, hook: HookSpec, content: String): String {
        val argJson = buildJsonObject {
            put(CONTENT_FIELD, content)
        }.toString()
        if (argJson.length > PackJsProtocol.MAX_JSON_CHARS) {
            reportFailure(
                info, hook,
                PackDiagnostic(
                    code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                    message = "章节正文超过 ${PackJsProtocol.MAX_JSON_CHARS} 字符上限，内容 hook 未执行",
                    path = "arg",
                ),
                null,
            )
            return content
        }
        val result = try {
            PackHost.manager.invokeBlocking(
                PackInvocation(
                    expectedRef = info.ref,
                    entry = PackEntryPoint.DirectCommand(hook.command),
                    argJson = argJson,
                    caller = PackCaller.Host,
                )
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            reportFailure(
                info, hook,
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "内容 hook 调用异常: ${error.localizedMessage}",
                ),
                error,
            )
            return content
        }
        if (result.isError) {
            // 执行失败的红牌诊断已由包管理器记录；阅读侧补充日志与提示。
            reportFailure(info, hook, requireNotNull(result.error), null)
            return content
        }
        return try {
            parseHookContent(result.dataJson)
        } catch (error: IllegalArgumentException) {
            reportFailure(
                info, hook,
                PackDiagnostic(
                    code = PackErrorCode.UNSUPPORTED,
                    message = error.message ?: "内容 hook 返回不符合契约",
                    path = "result",
                ),
                error,
            )
            content
        }
    }

    /**
     * 解析 hook 命令的 `dataJson`，固定为 `{"content": "<处理后正文>"}`：
     * 空返回、非 JSON、非对象、缺字段、非字符串、空正文都是显式错误。
     */
    internal fun parseHookContent(dataJson: String?): String {
        if (dataJson.isNullOrBlank()) {
            throw IllegalArgumentException("内容 hook 命令返回为空")
        }
        val root = try {
            Json.parseToJsonElement(dataJson)
        } catch (error: Exception) {
            throw IllegalArgumentException("内容 hook 命令返回值不是合法 JSON", error)
        }
        val obj = root as? JsonObject
            ?: throw IllegalArgumentException("内容 hook 命令返回值必须是 JSON 对象")
        val field = obj[CONTENT_FIELD]
            ?: throw IllegalArgumentException("内容 hook 命令返回缺少 content 字段")
        if (field !is JsonPrimitive || !field.isString) {
            throw IllegalArgumentException("内容 hook 命令返回的 content 必须是字符串")
        }
        if (field.content.isEmpty()) {
            throw IllegalArgumentException("内容 hook 命令返回了空正文")
        }
        return field.content
    }

    private fun reportFailure(
        info: PackInfo,
        hook: HookSpec,
        diagnostic: PackDiagnostic,
        cause: Throwable?,
    ) {
        failureSinkForTest?.invoke(info, hook, diagnostic)
            ?: run {
                val text = "内容净化: 扩展包 ${info.ref.id.value} hook ${hook.name} 失败" +
                    " [${diagnostic.code.wire}] ${diagnostic.message}"
                AppLog.put(text, cause)
                appCtx.toastOnUi("内容净化: 扩展包 ${info.ref.id.value} 失败，正文保留原文")
            }
    }
}
