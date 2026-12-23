package io.legado.app.web.mcp

import io.legado.app.api.controller.HttpLogController
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
import io.legado.app.help.pack.PackHost
import io.legado.app.service.McpService
import io.legado.app.service.WebService
import io.legado.app.utils.LogUtils
import io.legado.app.utils.putPrefBoolean
import io.legado.pack.api.NativeLoadModeReader
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativePendingRestart
import io.legado.pack.api.PackRef
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splitties.init.appCtx
import java.util.UUID

/** Wire error codes used by the new control tools (§3.1). */
internal object McpControlCodes {
    const val INVALID_REQUEST = "INVALID_REQUEST"
    const val PRECONDITION_FAILED = "PRECONDITION_FAILED"
    const val NOT_FOUND = "NOT_FOUND"
    const val SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE"
    const val UNSUPPORTED = "UNSUPPORTED"
    const val IO_FAILED = "IO_FAILED"
    const val TIMEOUT = "TIMEOUT"
    const val INTERNAL = "INTERNAL"
    const val BUSY = "BUSY"
    const val CANCELLED = "CANCELLED"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
}

internal const val MCP_MAX_BOOK_URL_BYTES = 16384
internal const val MCP_MAX_SAFE_INTEGER = 9_007_199_254_740_991L
internal const val MCP_IDLE_TIMEOUT_MIN_VALUE = 0
internal const val MCP_IDLE_TIMEOUT_MAX_VALUE = 1440

// ---------------------------------------------------------------------------
// set_app_setting backend (six keys, D-02/D-03)
// ---------------------------------------------------------------------------

internal enum class McpAppSettingKind {
    BOOLEAN,
    INTEGER,
    STRING_ENUM,
}

internal enum class McpAppSettingKey(
    val wire: String,
    val kind: McpAppSettingKind,
) {
    RECORD_HTTP_LOG("recordHttpLog", McpAppSettingKind.BOOLEAN),
    RECORD_LOG("recordLog", McpAppSettingKind.BOOLEAN),
    PACK_URL_ROUTE_ENABLED("packUrlRouteEnabled", McpAppSettingKind.BOOLEAN),
    AUTO_UPDATE_VARIANT("autoUpdateVariant", McpAppSettingKind.BOOLEAN),
    MCP_IDLE_TIMEOUT_MINUTES("mcpIdleTimeoutMinutes", McpAppSettingKind.INTEGER),
    NATIVE_LOAD_MODE("nativeLoadMode", McpAppSettingKind.STRING_ENUM);

    companion object {
        fun parse(raw: String): McpAppSettingKey? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal sealed interface McpSettingValue {
    data class Bool(val value: Boolean) : McpSettingValue
    data class IntValue(val value: Int) : McpSettingValue
    data class Text(val value: String) : McpSettingValue

    fun toJson(): JsonElement = when (this) {
        is Bool -> JsonPrimitive(value)
        is IntValue -> JsonPrimitive(value)
        is Text -> JsonPrimitive(value)
    }
}

/**
 * Compatibility constants of the W2-B placeholder era (key / value set /
 * default of `nativeLoadMode`), kept only so existing tests keep compiling.
 *
 * Since Batch 9 W3-I the production backend no longer goes through this
 * object: `set_app_setting(nativeLoadMode)` reads and writes the real
 * [AppConfig.nativeLoadMode] property (the same default-preference key the
 * settings page uses), and `pendingRestartPacks` comes from
 * [PackHost.pendingNativeRestarts].
 */
internal object McpNativeLoadModePlaceholder {
    val KEY: String get() = McpSettingsCatalog.NATIVE_LOAD_MODE_KEY
    val VALUES: Set<String> get() = McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES
    val DEFAULT: String get() = McpSettingsCatalog.NATIVE_LOAD_MODE_DEFAULT
}

/**
 * One entry of `set_app_setting(nativeLoadMode).pendingRestartPacks` (§2A-1,
 * D-03). The closed wire shape is the three-field `pack` reference plus
 * `state`, where `state` is one of the two frozen values:
 * * `reloadable` — the pack has a loaded native instance whose mode differs
 *   from the policy the call just wrote; a disable/enable cycle whose close is
 *   confirmed released makes the next load session use the new policy.
 * * `process_restart` — native code of the pack is still resident (or the pack
 *   is quarantined `NEEDS_RESTART`); only a process restart clears it.
 */
internal data class McpPendingRestartPack(
    val ref: PackRef,
    val state: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        putJsonObject("pack") {
            put("id", ref.id.value)
            put("revision", ref.revision.value)
            put("epoch", ref.epoch.toString())
        }
        put("state", state)
    }
}

/**
 * Real D-03 data source (Batch 9 W3-I): the read-only native load-mode outlet
 * of the already-resolved manager, mapped onto the wire shape.
 *
 * [readerProvider] yields the outlet of the manager resolved in this process
 * (production: [PackHost.nativeLoadModeReader], which never constructs one).
 * No manager, a manager without the outlet, or a failing outlet yields an
 * empty list: without a resolved manager there is no loaded instance and
 * nothing resident. Entries are sorted (pack id, revision, state) so the
 * order is stable regardless of the provider.
 */
internal fun readPendingRestartPacks(
    policy: NativeLoadPolicy,
    readerProvider: () -> NativeLoadModeReader? = { PackHost.nativeLoadModeReader() },
): List<McpPendingRestartPack> {
    val reader = runCatching { readerProvider() }.getOrNull() ?: return emptyList()
    val pending = runCatching { reader.pendingNativeRestarts(policy) }.getOrNull() ?: return emptyList()
    return pending
        .sortedWith(
            compareBy<NativePendingRestart> { it.ref.id.value }
                .thenBy { it.ref.revision.value }
                .thenBy { it.kind.ordinal },
        )
        .map { McpPendingRestartPack(it.ref, it.kind.wire) }
}

internal interface McpAppSettingsBackend {
    fun read(key: McpAppSettingKey): McpSettingValue

    fun write(key: McpAppSettingKey, value: McpSettingValue)

    /**
     * `set_app_setting(nativeLoadMode)` evaluates this under [policy] — the
     * value the call just wrote and read back — after the write, so the list
     * describes what is pending for the *new* policy (§2A-1).
     */
    fun pendingRestartPacks(policy: NativeLoadPolicy): List<McpPendingRestartPack> = emptyList()
}

internal class AndroidMcpAppSettingsBackend(
    private val pendingRestartProvider: (NativeLoadPolicy) -> List<McpPendingRestartPack> = { policy ->
        readPendingRestartPacks(policy)
    },
    private val nativeLoadModeReader: () -> String = { AppConfig.nativeLoadMode },
    private val nativeLoadModeWriter: (String) -> Unit = { value ->
        AppConfig.nativeLoadMode = value
    },
) : McpAppSettingsBackend {

    override fun read(key: McpAppSettingKey): McpSettingValue = when (key) {
        McpAppSettingKey.RECORD_HTTP_LOG ->
            McpSettingValue.Bool(AppConfig.recordHttpLog)

        McpAppSettingKey.RECORD_LOG ->
            McpSettingValue.Bool(AppConfig.recordLog)

        McpAppSettingKey.PACK_URL_ROUTE_ENABLED ->
            McpSettingValue.Bool(AppConfig.packUrlRouteEnabled)

        McpAppSettingKey.AUTO_UPDATE_VARIANT ->
            McpSettingValue.Bool(AppConfig.autoUpdateVariant)

        McpAppSettingKey.MCP_IDLE_TIMEOUT_MINUTES ->
            McpSettingValue.IntValue(AppConfig.mcpIdleTimeoutMinutes)

        McpAppSettingKey.NATIVE_LOAD_MODE ->
            McpSettingValue.Text(nativeLoadModeReader())
    }

    override fun write(key: McpAppSettingKey, value: McpSettingValue) {
        when (key) {
            McpAppSettingKey.RECORD_HTTP_LOG -> {
                // Same persist+runtime path as the legacy set_http_log_recording tool.
                HttpLogController.setRecording((value as McpSettingValue.Bool).value)
            }

            McpAppSettingKey.RECORD_LOG -> {
                val enabled = (value as McpSettingValue.Bool).value
                appCtx.putPrefBoolean(PreferKey.recordLog, enabled)
                AppConfig.recordLog = enabled
                runCatching { LogUtils.upLevel() }
            }

            McpAppSettingKey.PACK_URL_ROUTE_ENABLED ->
                AppConfig.packUrlRouteEnabled = (value as McpSettingValue.Bool).value

            McpAppSettingKey.AUTO_UPDATE_VARIANT ->
                AppConfig.autoUpdateVariant = (value as McpSettingValue.Bool).value

            McpAppSettingKey.MCP_IDLE_TIMEOUT_MINUTES ->
                AppConfig.mcpIdleTimeoutMinutes = (value as McpSettingValue.IntValue).value

            McpAppSettingKey.NATIVE_LOAD_MODE ->
                nativeLoadModeWriter((value as McpSettingValue.Text).value)
        }
    }

    override fun pendingRestartPacks(policy: NativeLoadPolicy): List<McpPendingRestartPack> =
        pendingRestartProvider(policy)
}

// ---------------------------------------------------------------------------
// control_app_service backend / controller
// ---------------------------------------------------------------------------

internal enum class McpAppService(val wire: String) {
    WEB("web"),
    MCP("mcp");

    companion object {
        fun parse(raw: String): McpAppService? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal enum class McpServiceAction(val wire: String) {
    START("start"),
    STOP("stop"),
    RESTART("restart");

    companion object {
        fun parse(raw: String): McpServiceAction? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal sealed interface McpServiceControlOutcome {
    data class Result(
        val status: String,
        val observedRunning: Boolean,
    ) : McpServiceControlOutcome

    data class Failure(
        val failure: McpFailure,
    ) : McpServiceControlOutcome
}

internal interface McpServiceControlBackend {
    fun isRunning(service: McpAppService): Boolean
    fun start(service: McpAppService)
    fun stop(service: McpAppService)
    fun restart(service: McpAppService)
}

internal object AndroidMcpServiceControlBackend : McpServiceControlBackend {
    override fun isRunning(service: McpAppService): Boolean = when (service) {
        McpAppService.WEB -> WebService.isRun
        McpAppService.MCP -> McpService.isRun
    }

    override fun start(service: McpAppService) {
        when (service) {
            McpAppService.WEB -> WebService.start(appCtx)
            McpAppService.MCP -> McpService.start(appCtx)
        }
    }

    override fun stop(service: McpAppService) {
        when (service) {
            McpAppService.WEB -> WebService.stop(appCtx)
            McpAppService.MCP -> McpService.stop(appCtx)
        }
    }

    override fun restart(service: McpAppService) {
        when (service) {
            McpAppService.MCP -> McpService.restart(appCtx)
            McpAppService.WEB -> {
                // WebService only exposes start/stop; restart is the existing
                // stop+start combination, reported as accepted.
                WebService.stop(appCtx)
                WebService.start(appCtx)
            }
        }
    }
}

internal const val MCP_SERVICE_RESTART_DELAY_MS = 200L
private const val MCP_SERVICE_MAX_RESTART_DELAY_MS = 250L

/**
 * Controller for `control_app_service` (fixed web/mcp services only).
 *
 * - start/stop are idempotent: already-desired state returns `unchanged`
 *   without issuing a request.
 * - mcp stop/restart must not cut off the in-flight MCP response: they schedule
 *   one bounded one-shot task (delay <= 250 ms) and return `accepted` with the
 *   state observed at response time (never claiming stop completed).
 * - Startup is observed for at most 2 seconds; `observedRunning` is always the
 *   last observed truth. Background/foreground-service restrictions surface as
 *   SERVICE_UNAVAILABLE with foreground guidance.
 */
internal class McpServiceController(
    private val backend: McpServiceControlBackend = AndroidMcpServiceControlBackend,
    private val launchOneShot: (Long, suspend () -> Unit) -> Unit = ::launchDefaultOneShot,
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val observeTimeoutMs: Long = 2_000L,
    private val pollIntervalMs: Long = 25L,
    private val restartDelayMs: Long = MCP_SERVICE_RESTART_DELAY_MS,
) {

    suspend fun control(
        service: McpAppService,
        action: McpServiceAction,
    ): McpServiceControlOutcome {
        val before = runCatching { backend.isRunning(service) }.getOrDefault(false)
        return when (action) {
            McpServiceAction.START -> {
                if (before) {
                    McpServiceControlOutcome.Result("unchanged", true)
                } else {
                    dispatchFailure(service, action) { backend.start(service) }?.let {
                        return it
                    }
                    val observed = observeRunning(service, want = true)
                    McpServiceControlOutcome.Result("accepted", observed)
                }
            }

            McpServiceAction.STOP -> {
                if (!before) {
                    McpServiceControlOutcome.Result("unchanged", false)
                } else if (service == McpAppService.MCP) {
                    scheduleOneShot {
                        runCatching { backend.stop(service) }
                        observeRunning(service, want = false)
                    }
                    McpServiceControlOutcome.Result("accepted", before)
                } else {
                    dispatchFailure(service, action) { backend.stop(service) }?.let {
                        return it
                    }
                    val observed = observeRunning(service, want = false)
                    McpServiceControlOutcome.Result("accepted", observed)
                }
            }

            McpServiceAction.RESTART -> {
                if (!before) {
                    dispatchFailure(service, action) { backend.start(service) }?.let {
                        return it
                    }
                    val observed = observeRunning(service, want = true)
                    McpServiceControlOutcome.Result("accepted", observed)
                } else {
                    scheduleOneShot {
                        runCatching { backend.restart(service) }
                        observeRunning(service, want = true)
                    }
                    McpServiceControlOutcome.Result("accepted", before)
                }
            }
        }
    }

    private fun scheduleOneShot(task: suspend () -> Unit) {
        val delayMs = restartDelayMs.coerceIn(0L, MCP_SERVICE_MAX_RESTART_DELAY_MS)
        launchOneShot(delayMs) {
            try {
                task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // One-shot observation task; bounded and no permanent scheduler.
            }
        }
    }

    private fun dispatchFailure(
        service: McpAppService,
        action: McpServiceAction,
        operation: () -> Unit,
    ): McpServiceControlOutcome.Failure? = try {
        operation()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val backgroundRestricted = error is IllegalStateException ||
            error is SecurityException ||
            error.javaClass.simpleName.contains("ForegroundServiceStartNotAllowed")
        val message = McpDiagnosticRedaction.redactAndTruncate(
            error.localizedMessage ?: "服务控制请求失败",
            512,
        ).first.ifBlank { "服务控制请求失败" }
        McpServiceControlOutcome.Failure(
            McpFailure(
                code = McpControlCodes.SERVICE_UNAVAILABLE,
                message = message,
                reason = if (backgroundRestricted) {
                    "BACKGROUND_RESTRICTED"
                } else {
                    "SERVICE_ACTION_FAILED"
                },
                guidance = "请将应用置于前台后重试",
            ),
        )
    }

    private suspend fun observeRunning(
        service: McpAppService,
        want: Boolean,
    ): Boolean {
        var observed = runCatching { backend.isRunning(service) }.getOrDefault(!want)
        if (observed == want) return observed
        val deadline = wallClock() + observeTimeoutMs
        while (wallClock() < deadline) {
            delay(pollIntervalMs)
            observed = runCatching { backend.isRunning(service) }.getOrDefault(observed)
            if (observed == want) return observed
        }
        return observed
    }
}

private fun launchDefaultOneShot(delayMs: Long, task: suspend () -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch {
        try {
            delay(delayMs)
            task()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Bounded one-shot task; failures never crash the process.
        }
    }
}

// ---------------------------------------------------------------------------
// McpControlTools
// ---------------------------------------------------------------------------

/**
 * Six new CONTROL tools owned by W2-B:
 * `check_app_update`, `navigate_app`, `set_app_setting`, `control_app_service`,
 * `control_read_aloud`, `set_reading_progress`.
 *
 * The registry ([McpToolRegistry]) applies the central CONTROL layer gate
 * (request-level auth marker + generation, CONTROL_LAYER_LOCKED); this class
 * does not duplicate or bypass authentication. Tool arguments are strictly
 * whitelisted and nested objects reject unknown keys; no class names, raw
 * Intent extras, SQL or paths are accepted. W3-A registers this class with the
 * shared registry; it never touches McpToolServer directly.
 */
internal class McpControlTools(
    private val updateFacade: McpUpdateFacade = McpUpdateFacade(),
    private val navigationAdapter: McpNavigationAdapter = McpNavigationAdapter(),
    private val settingsBackend: McpAppSettingsBackend = AndroidMcpAppSettingsBackend(),
    private val serviceController: McpServiceController = McpServiceController(),
    private val readAloudAdapter: McpReadAloudAdapter = McpReadAloudAdapter(),
    private val readingProgressStore: McpReadingProgressStore = McpReadingProgressStore(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val actionIdProvider: () -> String = { UUID.randomUUID().toString() },
) {

    private val controlAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = true,
        openWorldHint = false,
    )

    fun register(registry: McpToolRegistry) {
        registry.registerHostAll(
            listOf(
                McpToolDescriptor(
                    name = "check_app_update",
                    description = "显式触发 fork 稳定版更新检查（与界面及 get_update_state 共用同一 " +
                        "AppUpdateChecker 选择器与缓存）；不下载、不安装 APK，不修改书源；10 秒预算。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject { },
                        required = emptyList(),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    checkAppUpdateResult(request.arguments)
                },

                McpToolDescriptor(
                    name = "navigate_app",
                    description = "打开应用内固定页面（main/settings/about/pack_manage/source_manage/reader）。" +
                        "reader 必须提供本地已有书的 bookUrl，其他目标禁止 bookUrl；" +
                        "不接受任意 URI、组件名、Intent extras 或深链；应用在后台时返回 SERVICE_UNAVAILABLE " +
                        "并提示将应用置前台；仅观察到的目标页面才报告 opened，否则为 accepted。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put(
                                "destination",
                                enumSchema(
                                    "固定内部页面",
                                    McpNavigationDestination.entries.map { it.wire },
                                ),
                            )
                            put("bookUrl", buildJsonObject {
                                put("type", "string")
                                put("minLength", 1)
                                put("maxLength", MCP_MAX_BOOK_URL_BYTES)
                                put("description", "仅 destination=reader 时必填：本地已有书的 bookUrl")
                            })
                        },
                        required = listOf("destination"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    navigateAppResult(request.arguments)
                },

                McpToolDescriptor(
                    name = "set_app_setting",
                    description = "修改六个白名单应用设置键之一（recordHttpLog/recordLog/" +
                        "packUrlRouteEnabled/autoUpdateVariant/mcpIdleTimeoutMinutes/nativeLoadMode），" +
                        "按 expectedValue 做 CAS；不接受令牌、签名、URL 或权限库键，不能开启令牌保护。" +
                        "仅 nativeLoadMode 键返回 pendingRestartPacks：按写入并读回后的新策略求值，" +
                        "state 为 reloadable（已加载的 native 实例其加载模式与新策略不一致，" +
                        "禁用再启用即按新策略重载）或 process_restart（该包 native 代码仍驻留进程" +
                        "或处于 NEEDS_RESTART，需进程重启），可为空数组。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("key", buildJsonObject {
                                put("type", "string")
                                put("description", "六个白名单设置键之一")
                                putJsonArray("enum") {
                                    McpAppSettingKey.entries.forEach { add(JsonPrimitive(it.wire)) }
                                }
                            })
                            put(
                                "value",
                                settingValueSchema(
                                    "新值：布尔键为 boolean；mcpIdleTimeoutMinutes 为 0..1440 的 integer" +
                                        "（不接受字符串）；nativeLoadMode 为 auto|force_file|force_memfd 小写字符串枚举",
                                ),
                            )
                            put(
                                "expectedValue",
                                settingValueSchema(
                                    "期望的当前值（CAS）；类型和范围与 value 相同，不符返回 PRECONDITION_FAILED",
                                ),
                            )
                        },
                        required = listOf("key", "value", "expectedValue"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    setAppSettingResult(request.arguments)
                },

                McpToolDescriptor(
                    name = "control_app_service",
                    description = "启动、停止或重启固定服务 web/mcp；已处于目标状态返回 unchanged。" +
                        "mcp 的 stop/restart 先返回 accepted，随后由有界一次性任务（延迟不超过 250ms）执行，" +
                        "并最多观察 2 秒；响应送达不代表停服完成，失联后只能经应用界面重启。" +
                        "后台限制或启动失败返回 SERVICE_UNAVAILABLE 与置前台指引；无永久调度与开机自启。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put(
                                "service",
                                enumSchema("固定服务", McpAppService.entries.map { it.wire }),
                            )
                            put(
                                "action",
                                enumSchema("服务动作", McpServiceAction.entries.map { it.wire }),
                            )
                        },
                        required = listOf("service", "action"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    controlAppServiceResult(request.arguments)
                },

                McpToolDescriptor(
                    name = "control_read_aloud",
                    description = "控制当前朗读服务：play/pause/resume/stop/next_paragraph/" +
                        "prev_paragraph/next_chapter/prev_chapter。play 仅对当前已打开且正文已缓存的阅读会话生效，" +
                        "不隐式开书、联网或切换引擎；未运行时 pause/resume/stop 及前后导航返回 unchanged；" +
                        "无阅读会话时 play 返回 PRECONDITION_FAILED；服务状态未确认时返回 accepted，可查询 get_read_aloud_state。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put(
                                "action",
                                enumSchema("朗读动作", McpReadAloudAction.entries.map { it.wire }),
                            )
                        },
                        required = listOf("action"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    controlReadAloudResult(request.arguments)
                },

                McpToolDescriptor(
                    name = "set_reading_progress",
                    description = "CAS 写入本地已有书的阅读进度（chapterIndex/chapterPosition/" +
                        "updatedAtEpochMs 分别映射 Book.durChapterIndex/durChapterPos/durChapterTime）。" +
                        "存在活动阅读会话或 expected 与当前不一致时返回 PRECONDITION_FAILED 且 DB 零写入；" +
                        "缺目录章节、缺正文缓存或位置越界被拒且不下载；无活动会话时单事务提交；" +
                        "不触发 WebDAV 上传，不修改阅读器内存状态。",
                    inputSchema = ToolSchema(
                        properties = buildJsonObject {
                            put("bookUrl", buildJsonObject {
                                put("type", "string")
                                put("minLength", 1)
                                put("maxLength", MCP_MAX_BOOK_URL_BYTES)
                                put("description", "本地已有书的 bookUrl")
                            })
                            put("chapterIndex", intSchema("目标章节索引", 0L, Int.MAX_VALUE.toLong()))
                            put("chapterPosition", intSchema("章内字符位置", 0L, Int.MAX_VALUE.toLong()))
                            put("expected", buildJsonObject {
                                put("type", "object")
                                put("additionalProperties", false)
                                put("description", "期望的当前三元组（CAS）")
                                putJsonObject("properties") {
                                    put("chapterIndex", intSchema("章节索引", 0L, Int.MAX_VALUE.toLong()))
                                    put("chapterPosition", intSchema("章内字符位置", 0L, Int.MAX_VALUE.toLong()))
                                    put(
                                        "updatedAtEpochMs",
                                        intSchema("Book.durChapterTime（epoch 毫秒）", 0L, MCP_MAX_SAFE_INTEGER),
                                    )
                                }
                                putJsonArray("required") {
                                    add(JsonPrimitive("chapterIndex"))
                                    add(JsonPrimitive("chapterPosition"))
                                    add(JsonPrimitive("updatedAtEpochMs"))
                                }
                            })
                        },
                        required = listOf("bookUrl", "chapterIndex", "chapterPosition", "expected"),
                    ),
                    toolAnnotations = controlAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    setReadingProgressResult(request.arguments)
                },
            )
        )
    }

    // -----------------------------------------------------------------------
    // Tool handlers
    // -----------------------------------------------------------------------

    suspend fun checkAppUpdateResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments)
        val outcome = withContext(ioDispatcher) { updateFacade.check() }
        when (outcome) {
            is McpUpdateCheckOutcome.Success -> PackMcpJson.success(outcome.result.toJson())
            is McpUpdateCheckOutcome.Failure -> mcpFailureResult(outcome.failure)
        }
    }

    suspend fun navigateAppResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments, "destination", "bookUrl")
        val destinationRaw = arguments.mcpReqString("destination", 64)
        val destination = McpNavigationDestination.parse(destinationRaw)
            ?: mcpInvalid(
                "参数 destination 必须为 main|settings|about|pack_manage|source_manage|reader",
                "invalid-destination",
            )
        val bookUrl = if (destination == McpNavigationDestination.READER) {
            val raw = arguments.mcpOptString("bookUrl", MCP_MAX_BOOK_URL_BYTES)
                ?: mcpInvalid("destination=reader 时必须提供 bookUrl", "book-url-required")
            if (raw.isBlank()) {
                mcpInvalid("参数 bookUrl 不能为空", "book-url-required")
            }
            raw
        } else {
            if (arguments != null && arguments.containsKey("bookUrl")) {
                mcpInvalid(
                    "destination=${destination.wire} 时不允许提供 bookUrl",
                    "unexpected-book-url",
                )
            }
            null
        }
        val outcome = navigationAdapter.navigate(destination, bookUrl)
        when (outcome) {
            is McpNavigationOutcome.Result -> PackMcpJson.success(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("actionId", nextActionId("nav"))
                    put("destination", destination.wire)
                    put("status", outcome.status)
                    put(
                        "observedActivity",
                        outcome.observedActivity?.let { JsonPrimitive(it) } ?: JsonNull,
                    )
                },
            )

            is McpNavigationOutcome.Failure -> mcpFailureResult(outcome.failure)
        }
    }

    suspend fun setAppSettingResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments, "key", "value", "expectedValue")
        val args = arguments ?: JsonObject(emptyMap())
        val keyRaw = args.mcpReqString("key", 128)
        val key = McpAppSettingKey.parse(keyRaw)
            ?: mcpInvalid("参数 key 不在允许的六键白名单内", "unknown-setting-key")
        val valueElement = args["value"]
            ?: mcpInvalid("缺少参数：value", "missing-argument")
        val expectedElement = args["expectedValue"]
            ?: mcpInvalid("缺少参数：expectedValue", "missing-argument")
        val value = parseSettingValue(key, valueElement, "value")
        val expected = parseSettingValue(key, expectedElement, "expectedValue")
        withContext(ioDispatcher) { applySetting(key, value, expected) }
    }

    suspend fun controlAppServiceResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments, "service", "action")
        val serviceRaw = arguments.mcpReqString("service", 32)
        val service = McpAppService.parse(serviceRaw)
            ?: mcpInvalid("参数 service 必须为 web|mcp", "invalid-service")
        val actionRaw = arguments.mcpReqString("action", 32)
        val action = McpServiceAction.parse(actionRaw)
            ?: mcpInvalid("参数 action 必须为 start|stop|restart", "invalid-action")
        val outcome = serviceController.control(service, action)
        when (outcome) {
            is McpServiceControlOutcome.Result -> PackMcpJson.success(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("actionId", nextActionId("svc"))
                    put("service", service.wire)
                    put("action", action.wire)
                    put("status", outcome.status)
                    put("observedRunning", outcome.observedRunning)
                },
            )

            is McpServiceControlOutcome.Failure -> mcpFailureResult(outcome.failure)
        }
    }

    suspend fun controlReadAloudResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments, "action")
        val actionRaw = arguments.mcpReqString("action", 64)
        val action = McpReadAloudAction.parse(actionRaw)
            ?: mcpInvalid(
                "参数 action 必须为 play|pause|resume|stop|next_paragraph|" +
                    "prev_paragraph|next_chapter|prev_chapter",
                "invalid-action",
            )
        val outcome = readAloudAdapter.control(action)
        when (outcome) {
            is McpReadAloudOutcome.Result -> PackMcpJson.success(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("actionId", nextActionId("ra"))
                    put("action", action.wire)
                    put("status", outcome.status)
                    put("before", outcome.before.toJson())
                    put("after", outcome.after.toJson())
                },
            )

            is McpReadAloudOutcome.Failure -> mcpFailureResult(outcome.failure)
        }
    }

    suspend fun setReadingProgressResult(arguments: JsonObject? = null): CallToolResult = runTool {
        mcpCheckAllowed(arguments, "bookUrl", "chapterIndex", "chapterPosition", "expected")
        val args = arguments ?: JsonObject(emptyMap())
        val bookUrl = args.mcpReqString("bookUrl", MCP_MAX_BOOK_URL_BYTES)
        if (bookUrl.isBlank()) {
            mcpInvalid("参数 bookUrl 不能为空", "invalid-argument")
        }
        val chapterIndex = requireStrictInt(args, "chapterIndex", 0, Int.MAX_VALUE)
        val chapterPosition = requireStrictInt(args, "chapterPosition", 0, Int.MAX_VALUE)
        val expectedElement = args["expected"]
            ?: mcpInvalid("缺少参数：expected", "missing-argument")
        if (expectedElement is JsonNull) {
            mcpInvalid("参数 expected 必须为对象", "invalid-value-type")
        }
        val expectedObj = expectedElement as? JsonObject
            ?: mcpInvalid("参数 expected 必须为对象", "invalid-value-type")
        val unknownExpected = expectedObj.keys - EXPECTED_PROGRESS_KEYS
        if (unknownExpected.isNotEmpty()) {
            mcpInvalid(
                "参数 expected 含未知键：${unknownExpected.sorted().joinToString(",")}",
                "unknown-argument",
            )
        }
        val expectedChapterIndex = requireStrictInt(
            expectedObj,
            "chapterIndex",
            0,
            Int.MAX_VALUE,
        )
        val expectedChapterPosition = requireStrictInt(
            expectedObj,
            "chapterPosition",
            0,
            Int.MAX_VALUE,
        )
        val expectedUpdatedAt = requireStrictLong(
            expectedObj,
            "updatedAtEpochMs",
            0L,
            MCP_MAX_SAFE_INTEGER,
        )
        val outcome = readingProgressStore.write(
            McpReadingProgressRequest(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                chapterPosition = chapterPosition,
                expected = McpProgressTriple(
                    chapterIndex = expectedChapterIndex,
                    chapterPosition = expectedChapterPosition,
                    updatedAtEpochMs = expectedUpdatedAt,
                ),
            ),
        )
        when (outcome) {
            is McpReadingProgressOutcome.Success -> PackMcpJson.success(outcome.toJson())
            is McpReadingProgressOutcome.Failure -> mcpFailureResult(outcome.failure)
        }
    }

    // -----------------------------------------------------------------------
    // Shared helpers
    // -----------------------------------------------------------------------

    private fun applySetting(
        key: McpAppSettingKey,
        value: McpSettingValue,
        expected: McpSettingValue,
    ): CallToolResult {
        val current = try {
            settingsBackend.read(key)
        } catch (error: Exception) {
            return controlFailure(
                code = McpControlCodes.IO_FAILED,
                message = safeError(error, "读取设置失败"),
                reason = "SETTINGS_READ_FAILED",
            )
        }
        if (current != expected) {
            return controlFailure(
                code = McpControlCodes.PRECONDITION_FAILED,
                message = "当前设置值与 expectedValue 不一致",
                reason = "EXPECTED_VALUE_MISMATCH",
                guidance = "请先用 get_app_settings 读取当前值后重试",
            )
        }
        val changed = value != current
        var newValue = current
        if (changed) {
            try {
                settingsBackend.write(key, value)
            } catch (error: Exception) {
                return controlFailure(
                    code = McpControlCodes.IO_FAILED,
                    message = safeError(error, "写入设置失败"),
                    reason = "SETTINGS_WRITE_FAILED",
                )
            }
            val readBack = try {
                settingsBackend.read(key)
            } catch (error: Exception) {
                return controlFailure(
                    code = McpControlCodes.IO_FAILED,
                    message = safeError(error, "写入后读取设置失败"),
                    reason = "SETTINGS_READ_FAILED",
                )
            }
            if (readBack != value) {
                return controlFailure(
                    code = McpControlCodes.IO_FAILED,
                    message = "设置写入后校验失败，值未生效",
                    reason = "SETTING_WRITE_NOT_PERSISTED",
                )
            }
            newValue = readBack
        }
        // Only nativeLoadMode reports pendingRestartPacks, and it does so under
        // the policy this call wrote (the read-back newValue), evaluated after
        // the write: a mismatch is relative to the new policy, never the old one.
        val pending = if (key == McpAppSettingKey.NATIVE_LOAD_MODE) {
            val newPolicy = (newValue as? McpSettingValue.Text)
                ?.value
                ?.let { NativeLoadPolicy.parse(it) }
                ?: NativeLoadPolicy.AUTO
            runCatching { settingsBackend.pendingRestartPacks(newPolicy) }.getOrElse { emptyList() }
        } else {
            null
        }
        return PackMcpJson.success(
            buildJsonObject {
                put("schemaVersion", 1)
                put("key", key.wire)
                put("oldValue", current.toJson())
                put("newValue", newValue.toJson())
                put("changed", changed)
                if (pending != null) {
                    putJsonArray("pendingRestartPacks") {
                        pending.forEach { add(it.toJson()) }
                    }
                }
            },
        )
    }

    private fun parseSettingValue(
        key: McpAppSettingKey,
        element: JsonElement,
        field: String,
    ): McpSettingValue = when (key.kind) {
        McpAppSettingKind.BOOLEAN -> {
            if (element is JsonNull) {
                mcpInvalid("参数 $field 必须为布尔值", "invalid-value-type")
            }
            val primitive = element as? JsonPrimitive
                ?: mcpInvalid("参数 $field 必须为布尔值", "invalid-value-type")
            if (primitive.isString) {
                mcpInvalid("参数 $field 必须为布尔值（不接受字符串）", "invalid-value-type")
            }
            val parsed = primitive.booleanOrNull
                ?: mcpInvalid("参数 $field 必须为布尔值", "invalid-value-type")
            McpSettingValue.Bool(parsed)
        }

        McpAppSettingKind.INTEGER -> {
            if (element is JsonNull) {
                mcpInvalid("参数 $field 必须为整数", "invalid-value-type")
            }
            val primitive = element as? JsonPrimitive
                ?: mcpInvalid("参数 $field 必须为整数", "invalid-value-type")
            if (primitive.isString) {
                mcpInvalid("参数 $field 必须为整数（不接受字符串）", "invalid-value-type")
            }
            val parsed = primitive.longOrNull
                ?: mcpInvalid("参数 $field 必须为整数", "invalid-value-type")
            if (parsed < MCP_IDLE_TIMEOUT_MIN_VALUE.toLong() ||
                parsed > MCP_IDLE_TIMEOUT_MAX_VALUE.toLong()
            ) {
                mcpInvalid(
                    "参数 $field 超出范围 $MCP_IDLE_TIMEOUT_MIN_VALUE..$MCP_IDLE_TIMEOUT_MAX_VALUE",
                    "value-out-of-range",
                )
            }
            McpSettingValue.IntValue(parsed.toInt())
        }

        McpAppSettingKind.STRING_ENUM -> {
            if (element is JsonNull) {
                mcpInvalid(
                    "参数 $field 必须为字符串枚举 auto|force_file|force_memfd",
                    "invalid-value-type",
                )
            }
            val primitive = element as? JsonPrimitive
                ?: mcpInvalid(
                    "参数 $field 必须为字符串枚举 auto|force_file|force_memfd",
                    "invalid-value-type",
                )
            if (!primitive.isString) {
                mcpInvalid(
                    "参数 $field 必须为字符串枚举 auto|force_file|force_memfd",
                    "invalid-value-type",
                )
            }
            val parsed = primitive.contentOrNull ?: ""
            if (parsed !in McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES) {
                mcpInvalid(
                    "参数 $field 仅允许 auto|force_file|force_memfd（小写、大小写敏感）",
                    "invalid-enum-value",
                )
            }
            McpSettingValue.Text(parsed)
        }
    }

    private fun requireStrictInt(
        obj: JsonObject,
        key: String,
        min: Int,
        max: Int,
    ): Int {
        val raw = requireStrictLong(obj, key, min.toLong(), max.toLong())
        return raw.toInt()
    }

    private fun requireStrictLong(
        obj: JsonObject,
        key: String,
        min: Long,
        max: Long,
    ): Long {
        val element = obj[key] ?: mcpInvalid("缺少参数：$key", "missing-argument")
        if (element is JsonNull) {
            mcpInvalid("参数 $key 必须为整数", "invalid-value-type")
        }
        val primitive = element as? JsonPrimitive
            ?: mcpInvalid("参数 $key 必须为整数", "invalid-value-type")
        if (primitive.isString) {
            mcpInvalid("参数 $key 必须为整数（不接受字符串）", "invalid-value-type")
        }
        val value = primitive.longOrNull
            ?: mcpInvalid("参数 $key 必须为整数", "invalid-value-type")
        if (value < min || value > max) {
            mcpInvalid("参数 $key 超出范围 $min..$max", "value-out-of-range")
        }
        return value
    }

    private fun nextActionId(prefix: String): String {
        val raw = runCatching { actionIdProvider() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val bounded = McpDiagnosticRedaction.truncateUtf8(raw, 56).first
        return "$prefix-$bounded"
    }

    private fun controlFailure(
        code: String,
        message: String,
        reason: String,
        guidance: String? = null,
    ): CallToolResult = mcpFailureResult(
        McpFailure(
            code = code,
            message = message.ifBlank { "请求失败" },
            reason = reason,
            guidance = guidance,
        ),
    )

    private fun safeError(error: Exception, fallback: String): String {
        val raw = error.localizedMessage?.takeIf { it.isNotBlank() } ?: fallback
        val safe = McpDiagnosticRedaction.redactAndTruncate(raw, 512).first
        return safe.ifBlank { fallback }
    }

    private fun enumSchema(description: String, values: List<String>): JsonObject =
        buildJsonObject {
            put("type", "string")
            put("description", description)
            putJsonArray("enum") {
                values.forEach { add(JsonPrimitive(it)) }
            }
        }

    private fun intSchema(description: String, min: Long, max: Long): JsonObject =
        buildJsonObject {
            put("type", "integer")
            put("description", description)
            put("minimum", min)
            put("maximum", max)
        }

    private fun settingValueSchema(description: String): JsonObject = buildJsonObject {
        put("description", description)
        putJsonArray("anyOf") {
            add(buildJsonObject { put("type", "boolean") })
            add(buildJsonObject {
                put("type", "integer")
                put("minimum", MCP_IDLE_TIMEOUT_MIN_VALUE)
                put("maximum", MCP_IDLE_TIMEOUT_MAX_VALUE)
            })
            add(buildJsonObject {
                put("type", "string")
                putJsonArray("enum") {
                    McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES.forEach { value ->
                        add(JsonPrimitive(value))
                    }
                }
            })
        }
    }

    private suspend fun runTool(block: suspend () -> CallToolResult): CallToolResult = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (invalid: McpToolArgException) {
        mcpFailureResult(invalid.failure)
    } catch (error: Exception) {
        controlFailure(
            code = McpControlCodes.INTERNAL,
            message = safeError(error, "控制操作失败"),
            reason = "INTERNAL",
        )
    }

    private companion object {
        val EXPECTED_PROGRESS_KEYS = setOf(
            "chapterIndex",
            "chapterPosition",
            "updatedAtEpochMs",
        )
    }
}
