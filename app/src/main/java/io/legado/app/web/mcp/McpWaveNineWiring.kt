package io.legado.app.web.mcp

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.sse.SSEServerContent
import io.ktor.server.sse.ServerSSESession
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.ByteWriteChannel
import io.legado.app.help.LifecycleSnapshot
import io.legado.app.help.config.AppConfig
import io.legado.app.help.pack.PackHost
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackId
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

/**
 * Composition glue for the wave-nine (批九) host tools owned by W3-A.
 *
 * - Registers the 9 read-only introspection tools from [McpDiagnosticsTools]
 *   and the 3 observation tools from [McpEventTools] on the shared
 *   [McpToolRegistry] (W1-A `McpPermissionTools` keeps owning the single
 *   `get_mcp_permissions` / `set_mcp_tool_enabled` descriptors; W1-B's
 *   `McpDiagnosticsTools.getMcpPermissions` adapter is intentionally not
 *   registered).
 * - Wires the production [McpDiagnosticsSource] providers per W1-B §5.2:
 *   legacy write switches from [McpBuiltinPermissionStore], auth from the
 *   single `AppConfig.mcpAuthSnapshot()`, pack event feed from the already
 *   resolved `PackHost.eventReader()` (never constructs the manager), and
 *   pack counts from `PackHost.resolvedPackCounts()` (W3-I): the real
 *   installed/enabled/loaded triple of the resolved manager, or null as a
 *   whole when no manager is resolved (P02 forbids metadata-only partial
 *   counts).
 * - Provides the session-termination interceptor used by `McpService` so a
 *   client `DELETE /mcp` eagerly releases event subscriptions and pending
 *   import previews.
 * - Provides the event-stream end observer used by `McpService` (Batch 9 W7
 *   P1-01) so a `GET /mcp` SSE stream that the SDK accepted and that ends
 *   without a `DELETE /mcp` releases the same resources of its session.
 */
internal object McpWaveNineWiring {

    internal const val MCP_SESSION_ID_HEADER = "mcp-session-id"

    internal val DIAGNOSTIC_TOOL_NAMES: List<String> = listOf(
        "get_app_state",
        "get_database_stats",
        "get_storage_stats",
        "get_app_settings",
        "get_update_state",
        "get_app_logs",
        "get_crash_logs",
        "get_pack_events",
        "get_read_aloud_state",
    )

    internal val EVENT_TOOL_NAMES: List<String> = listOf(
        "subscribe_app_events",
        "unsubscribe_app_events",
        "get_app_events",
    )

    private val READ_ONLY_ANNOTATIONS = ToolAnnotations(
        readOnlyHint = true,
        openWorldHint = false,
    )

    private val EVENT_TOPICS = listOf("app_log", "http", "crash", "pack")

    // ------------------------------------------------------------------
    // Registration
    // ------------------------------------------------------------------

    fun registerDiagnosticAndEventTools(
        registry: McpToolRegistry,
        diagnosticsTools: McpDiagnosticsTools,
        eventTools: McpEventTools,
    ) {
        registry.registerHostAll(
            diagnosticDescriptors(diagnosticsTools) + eventDescriptors(eventTools),
        )
    }

    internal fun diagnosticDescriptors(tools: McpDiagnosticsTools): List<McpToolDescriptor> =
        listOf(
            readDescriptor(
                name = "get_app_state",
                description = "只读获取本进程应用状态快照：应用标识、版本与 targetSdk、已知活动/服务生命周期、" +
                    "本进程已登记任务、扩展包三计数与令牌保护状态；不启动服务、不执行包代码、" +
                    "不初始化未解析的包管理器（未解析时三计数均为 null 并在 limitations 说明）。",
                schema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
            ) { args -> tools.getAppState(args) },

            readDescriptor(
                name = "get_database_stats",
                description = "只读统计本应用 Room 数据库各表的行数（只枚举数据库自身 schema 的实际表名，逐表 COUNT；" +
                    "参数不接受 SQL 或表名，不执行检查点/VACUUM/迁移）。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put("limit", intSchema("可选：最多返回表数，默认 50", 1, 200, default = 50))
                        put("offset", intSchema("可选：分页偏移，默认 0", 0, 100_000, default = 0))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getDatabaseStats(args) },

            readDescriptor(
                name = "get_storage_stats",
                description = "只读扫描固定已知应用存储根（app_cache/chapter_cache/pack_data/pack_kv/pack_logs）的" +
                    "字节数与文件数；不接受路径参数、不跟随符号链接、不读取文件内容。",
                schema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
            ) { args -> tools.getStorageStats(args) },

            readDescriptor(
                name = "get_app_settings",
                description = "只读分页列出应用偏好设置的类型与安全值目录内的取值；敏感键值（token/密码/认证/" +
                    "路径/账号/Cookie 等）始终脱敏为 null，不提供导出原始全部偏好的选项，不修改任何值。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put("limit", intSchema("可选：每页条目数，默认 50", 1, 200, default = 50))
                        put("offset", intSchema("可选：分页偏移，默认 0", 0, 100_000, default = 0))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getAppSettings(args) },

            readDescriptor(
                name = "get_update_state",
                description = "只读查询当前版本、更新渠道与最近一次更新检查缓存；不触网、不触发检查，" +
                    "未做过检查时 lastCheck 为 null，selectorPolicy 如实描述当前选择器实现。",
                schema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
            ) { args -> tools.getUpdateState(args) },

            readDescriptor(
                name = "get_app_logs",
                description = "只读读取本进程内存应用日志环的防御拷贝（有界脱敏截断）；不改写或清空界面日志，" +
                    "不读取系统日志。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put("limit", intSchema("可选：最多返回条数，默认 50", 1, 100, default = 50))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getAppLogs(args) },

            readDescriptor(
                name = "get_crash_logs",
                description = "只读列出或读取本应用本地崩溃报告摘要/内容；id 为宿主不透明句柄，" +
                    "不接受路径或 URI，固定读取本应用本地 crash 目录并拒绝符号链接。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "id",
                            stringSchema(
                                "可选：崩溃报告句柄（不透明 id，不接受路径或 URI）",
                                minLength = 1,
                                maxLength = 128,
                            ),
                        )
                        put("limit", intSchema("可选：摘要列表条数，默认 20", 1, 20, default = 20))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getCrashLogs(args) },

            readDescriptor(
                name = "get_pack_events",
                description = "只读读取进程内扩展包诊断/网络事件环（全局 2000／每包 500，白名单字段投影，重启无历史）；" +
                    "不初始化包管理器、不执行包代码。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "id",
                            stringSchema("可选：只读取该扩展包的事件（PackId）", maxLength = 128),
                        )
                        put(
                            "kind",
                            stringSchema(
                                "可选：事件类型过滤，默认 all",
                                enumValues = listOf("diagnostic", "network", "all"),
                                default = "all",
                            ),
                        )
                        put("limit", intSchema("可选：最多返回事件数，默认 50", 1, 200, default = 50))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getPackEvents(args) },

            readDescriptor(
                name = "get_read_aloud_state",
                description = "只读查询当前朗读服务的运行/暂停状态、书籍与章节位置及引擎类型；" +
                    "不初始化数据库或服务、不合成音频。",
                schema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
            ) { args -> tools.getReadAloudState(args) },
        )

    internal fun eventDescriptors(tools: McpEventTools): List<McpToolDescriptor> =
        listOf(
            readDescriptor(
                name = "subscribe_app_events",
                description = "订阅本应用事件流（app_log/http/crash/pack），通过 MCP notifications/message" +
                    "（logger=legado.app_events）推送；每会话最多 2 个、全服务最多 16 个；" +
                    "ttlSec 5..300 秒默认 60；packId 仅在 topics 包含 pack 时合法；" +
                    "无 after 仅订阅建立之后，指定 after 按补读游标；订阅不刷新空闲停服计时。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "topics",
                            stringArraySchema(
                                "订阅主题（1..4 项、不重复）",
                                EVENT_TOPICS,
                                minItems = 1,
                                maxItems = 4,
                            ),
                        )
                        put(
                            "packId",
                            stringSchema(
                                "可选：仅 topics 包含 pack 时合法，只订阅该扩展包事件（PackId）",
                                maxLength = 128,
                            ),
                        )
                        put(
                            "after",
                            stringSchema("可选：补读游标（get_app_events 返回的 nextCursor）", maxLength = 128),
                        )
                        put("ttlSec", intSchema("可选：订阅有效期秒数，默认 60", 5, 300, default = 60))
                    },
                    required = listOf("topics"),
                ),
            ) { args -> tools.subscribeAppEvents(this.sessionId, args) },

            readDescriptor(
                name = "unsubscribe_app_events",
                description = "取消本会话的事件订阅；只能取消本会话订阅，重复取消返回 removed=false；" +
                    "未知或他人订阅统一返回 SUBSCRIPTION_NOT_FOUND，不泄露归属。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "subscriptionId",
                            stringSchema(
                                "subscribe_app_events 返回的订阅 id",
                                minLength = 1,
                                maxLength = 64,
                            ),
                        )
                    },
                    required = listOf("subscriptionId"),
                ),
            ) { args -> tools.unsubscribeAppEvents(this.sessionId, args) },

            readDescriptor(
                name = "get_app_events",
                description = "按游标分页读取本应用事件（无 after 读取当前有界尾部，默认全部主题）；" +
                    "过期或跨进程游标返回 CURSOR_EXPIRED 并提示重新读取，不静默跳过丢失事件；" +
                    "不反向开启任何录制。",
                schema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "after",
                            stringSchema("可选：上次返回的 nextCursor", maxLength = 128),
                        )
                        put(
                            "topics",
                            stringArraySchema(
                                "可选：主题过滤（1..4 项、不重复），缺省为全部主题",
                                EVENT_TOPICS,
                                minItems = 1,
                                maxItems = 4,
                            ),
                        )
                        put(
                            "packId",
                            stringSchema(
                                "可选：仅 topics 包含 pack 时合法，只读取该扩展包事件（PackId）",
                                maxLength = 128,
                            ),
                        )
                        put("limit", intSchema("可选：每页条数，默认 50", 1, 200, default = 50))
                    },
                    required = emptyList(),
                ),
            ) { args -> tools.getAppEvents(args) },
        )

    private fun readDescriptor(
        name: String,
        description: String,
        schema: ToolSchema,
        invokeTool: suspend io.modelcontextprotocol.kotlin.sdk.server.ClientConnection.(JsonObject?) ->
            io.modelcontextprotocol.kotlin.sdk.types.CallToolResult,
    ): McpToolDescriptor = McpToolDescriptor(
        name = name,
        description = description,
        inputSchema = schema,
        toolAnnotations = READ_ONLY_ANNOTATIONS,
        owner = McpToolOwner.HOST,
        policy = McpLayerPolicy.READ_DIAGNOSTIC,
        handler = { request -> invokeTool(request.arguments) },
    )

    // ------------------------------------------------------------------
    // JSON schema helpers (strict declared properties / required / bounds)
    // ------------------------------------------------------------------

    private fun intSchema(
        description: String,
        min: Int,
        max: Int,
        default: Int? = null,
    ): JsonObject = buildJsonObject {
        put("type", "integer")
        put("minimum", min)
        put("maximum", max)
        if (default != null) put("default", default)
        put("description", description)
    }

    private fun stringSchema(
        description: String,
        maxLength: Int? = null,
        minLength: Int? = null,
        enumValues: List<String>? = null,
        default: String? = null,
    ): JsonObject = buildJsonObject {
        put("type", "string")
        if (minLength != null) put("minLength", minLength)
        if (maxLength != null) put("maxLength", maxLength)
        if (enumValues != null) {
            putJsonArray("enum") { enumValues.forEach { add(JsonPrimitive(it)) } }
        }
        if (default != null) put("default", default)
        put("description", description)
    }

    private fun stringArraySchema(
        description: String,
        enumValues: List<String>,
        minItems: Int,
        maxItems: Int,
    ): JsonObject = buildJsonObject {
        put("type", "array")
        put("minItems", minItems)
        put("maxItems", maxItems)
        put("uniqueItems", true)
        put(
            "items",
            buildJsonObject {
                put("type", "string")
                putJsonArray("enum") { enumValues.forEach { add(JsonPrimitive(it)) } }
            },
        )
        put("description", description)
    }

    // ------------------------------------------------------------------
    // Production diagnostics providers (W1-B §5.2)
    // ------------------------------------------------------------------

    /**
     * Adapts the already-resolved W2-A [PackEventReader] onto W1-B's
     * [McpPackEventFeed]. [PackId.parse] failures yield an empty snapshot /
     * `exists=false`; the caller never constructs a manager.
     */
    fun adaptPackEventFeed(reader: PackEventReader): McpPackEventFeed =
        object : McpPackEventFeed {
            override fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent> {
                val id = packId?.let { PackId.parse(it) ?: return emptyList() }
                return reader.readEvents(id, limit)
            }

            override fun exists(packId: String): Boolean {
                val id = PackId.parse(packId) ?: return false
                return reader.hasPack(id)
            }
        }

    fun createProductionDiagnosticsSource(
        legacyWriteEnabledProvider: (String) -> Boolean = { tool ->
            McpBuiltinPermissionStore.default().isEnabled(tool)
        },
        authProvider: () -> McpAuthState = {
            AppConfig.mcpAuthSnapshot().let { McpAuthState(it.required, it.tokenConfigured) }
        },
        packEventReaderProvider: () -> PackEventReader? = { PackHost.eventReader() },
        packCountsProvider: () -> McpPackCounts? = {
            // Batch 9 W3-I: installed/enabled/loaded from one same-source
            // read-only snapshot of the already-resolved manager. With no
            // resolved manager (or one without the read facade) this is null,
            // so get_app_state reports the whole triple as unavailable with a
            // limitation instead of a metadata-only partial count. Reading
            // never constructs or initializes the manager.
            PackHost.resolvedPackCounts()?.let { McpPackCounts(it.installed, it.enabled, it.loaded) }
        },
        appInfoProvider: () -> McpAppInfo = { AndroidMcpDiagnosticsDefaults.appInfo() },
        lifecycleProvider: () -> LifecycleSnapshot = { AndroidMcpDiagnosticsDefaults.lifecycle() },
        taskProvider: () -> McpTaskSnapshot = { AndroidMcpDiagnosticsDefaults.tasks() },
        wallClock: () -> Long = System::currentTimeMillis,
        processEpoch: String = McpProcessEpoch.current,
    ): McpDiagnosticsSource = McpDiagnosticsSource(
        processEpoch = processEpoch,
        wallClock = wallClock,
        appInfoProvider = appInfoProvider,
        lifecycleProvider = lifecycleProvider,
        taskProvider = taskProvider,
        // P02: installed/enabled/loaded must be a real same-source triple.
        // The default provider reads PackHost.resolvedPackCounts() (W3-I);
        // null keeps the source reporting null + limitation, never partial.
        packCountsProvider = packCountsProvider,
        authProvider = authProvider,
        packEventFeedProvider = { packEventReaderProvider()?.let(::adaptPackEventFeed) },
        legacyWriteEnabledProvider = legacyWriteEnabledProvider,
        // W1-A McpPermissionTools registers the single get_mcp_permissions
        // tool; W1-B's getMcpPermissions adapter is not registered.
        packCommandsProvider = { null },
    )

    // ------------------------------------------------------------------
    // Session termination interceptor (Ktor)
    // ------------------------------------------------------------------

    /**
     * Installs a session-termination observer after `configureMcp` (same order
     * as `trackMcpActivity`). When a `DELETE /mcp` request with an
     * `Mcp-Session-Id` header succeeds (2xx), [onTerminated] receives the
     * session id so the shared lifecycle can release event subscriptions and
     * pending import previews. Unauthorized / failed DELETE requests are
     * ignored and the interceptor never alters the request/response.
     */
    fun installSessionTerminationTracking(
        application: Application,
        onTerminated: (String) -> Unit,
    ) {
        application.intercept(ApplicationCallPipeline.Plugins) {
            val isMcpDelete = context.request.httpMethod == HttpMethod.Delete &&
                context.request.path() == McpAccess.PATH
            val sessionId = if (isMcpDelete) {
                context.request.header(MCP_SESSION_ID_HEADER)
            } else {
                null
            }
            try {
                proceed()
            } finally {
                if (isMcpDelete && !sessionId.isNullOrBlank()) {
                    val status = runCatching { context.response.status()?.value }.getOrNull()
                    if (status != null && status in 200..299) {
                        runCatching { onTerminated(sessionId) }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Event-stream end observer (Ktor)
    // ------------------------------------------------------------------

    /**
     * Installs the observer for `GET /mcp` event streams after `configureMcp`
     * (same order as [installSessionTerminationTracking]). [onEnded] receives
     * the `Mcp-Session-Id` header value once an event stream the SDK really
     * accepted has ended (client disconnect, cancellation or service stop)
     * and no other accepted stream of that session is still running.
     *
     * The MCP SDK 0.15.0 `StreamableHttpServerTransport` exposes no public
     * per-stream close callback, so the stream is observed on its response:
     *
     * * Only a `GET /mcp` carrying a non-blank `Mcp-Session-Id` header is
     *   inspected; every other request is just passed on with `proceed()`.
     * * For those requests the per-call send pipeline replaces the
     *   `io.ktor.server.sse.SSEServerContent` the Ktor SSE plugin answers with
     *   by [TrackedSseStreamContent], which runs the very same SSE session
     *   handler with the SDK's session wrapped (see
     *   [AcceptanceTrackingSseSession]). The SDK validates the session id,
     *   the `Accept` header and the protocol version inside that handler and
     *   sends its first data frame (the empty `data:` flush of
     *   `handleGetRequest`) only once it accepted the stream, then parks the
     *   stream until it is cancelled. A data frame is therefore the positive
     *   proof that the stream was established, and a stream is *accepted*
     *   once one of its data frames was written, i.e. the send returned
     *   normally. Only accepted streams are counted.
     * * A comment frame (`data == null`, the SSE heartbeat) never counts, and
     *   a data frame whose send was cancelled or failed before it returned
     *   does not count either: the frame was not shown to be written, so the
     *   stream stays unaccepted.
     * * [TrackedSseStreamContent] reports an end only for an accepted stream
     *   that ended by a `CancellationException` (client gone, detected
     *   through the SSE heartbeat, or the service stopping). A GET the SDK
     *   rejects inside the SSE handler (unknown session id, `Accept` without
     *   `text/event-stream`, protocol version mismatch) never writes a data
     *   frame: Ktor's SSE plugin has already committed
     *   `200 text/event-stream` at that point, so neither the response alone
     *   nor a cancellation that hits such a GET while the SDK is still
     *   validating it (engine stop, client disconnecting right away) can be
     *   told from an established stream by the response — which is why the
     *   data frame, not the response, decides. Such a GET is never counted
     *   and never reported as a stream end: while it is still running it does
     *   not hold back the end report of an accepted stream of the same
     *   session, and when it ends it can never release the session named by
     *   its `Mcp-Session-Id`. An unauthorized GET (401) never reaches the
     *   wrapper.
     * * A second accepted `GET /mcp` of the same session replaces the SDK's
     *   previous stream. `handleGetRequest` writes the flush frame of the new
     *   stream (which is then counted) before it closes the previous one, so
     *   the end of the replaced stream always finds the new one counted and
     *   is not reported while the new stream runs.
     *
     * Note that CIO only notices a silently disconnected client of an idle
     * stream when it writes to it, which is why [configureMcp] enables the
     * SDK's SSE heartbeat (see [MCP_SSE_HEARTBEAT_PERIOD]); this observer
     * itself adds no periodic work.
     *
     * Nothing here changes a request or a response (the wrapper forwards
     * status, headers and content type and runs the original handler), adds a
     * route or a dependency, or starts periodic work.
     */
    fun installSseSessionEndTracking(
        application: Application,
        onEnded: (String) -> Unit,
    ) {
        installSseSessionEndTracking(application, onEnded) { it }
    }

    /**
     * Same as the two-argument [installSseSessionEndTracking], with
     * [wrapSession] as a test seam: it receives Ktor's SSE session before the
     * acceptance-tracking view is put around it. Production passes identity.
     */
    internal fun installSseSessionEndTracking(
        application: Application,
        onEnded: (String) -> Unit,
        wrapSession: (ServerSSESession) -> ServerSSESession,
    ) {
        // `Mcp-Session-Id` header value -> number of its accepted event
        // streams currently running (per engine instance).
        val acceptedStreams = ConcurrentHashMap<String, AtomicInteger>()
        application.intercept(ApplicationCallPipeline.Plugins) {
            val request = context.request
            val sessionId = if (request.httpMethod == HttpMethod.Get && request.path() == McpAccess.PATH) {
                request.header(MCP_SESSION_ID_HEADER)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            if (sessionId == null) {
                proceed()
                return@intercept
            }
            val call = context
            // Installed before the response is sent: the Ktor SSE plugin answers
            // GET /mcp with an SSEServerContent whose writeTo runs the SSE
            // session handler. Any other event-stream body is passed on
            // untouched: without the handler there is no way to tell whether
            // the SDK accepted the stream, so no end can be reported for it.
            call.response.pipeline.intercept(ApplicationSendPipeline.Phases.After) {
                val content = subject
                if (content is SSEServerContent) {
                    proceedWith(
                        TrackedSseStreamContent(
                            delegate = content,
                            sessionId = sessionId,
                            acceptedStreams = acceptedStreams,
                            onEnded = onEnded,
                            wrapSession = wrapSession,
                        ),
                    )
                } else {
                    proceed()
                }
            }
            proceed()
        }
    }
}

/**
 * The SSE session the SDK's `GET /mcp` handler receives, as a pass-through
 * view of Ktor's own session: every member is delegated, except that a data
 * frame (`data != null`) reports [onDataFrameSent] once its send returned
 * normally — after the frame was written, never before. Only the SDK writes
 * to a `GET /mcp` stream, and it does so for the first time after it
 * validated the request, so a written data frame is the positive proof that
 * the stream was established. The SSE heartbeat uses comment frames (`data ==
 * null`) and is not affected. A send that is cancelled or fails before it
 * returns throws from [send] and reports nothing.
 *
 * Both `send` overloads are overridden on purpose: Kotlin's `by` delegation
 * forwards a member that has a default body in the interface (the
 * `send(data, ...)` overload the SDK's flush uses) straight to the delegate,
 * so it would bypass the `send(ServerSentEvent)` override.
 */
private class AcceptanceTrackingSseSession(
    private val delegate: ServerSSESession,
    private val onDataFrameSent: () -> Unit,
) : ServerSSESession by delegate {

    override suspend fun send(event: ServerSentEvent) {
        delegate.send(event)
        if (event.data != null) onDataFrameSent()
    }

    override suspend fun send(
        data: String?,
        event: String?,
        id: String?,
        retry: Long?,
        comments: String?,
    ) {
        delegate.send(data, event, id, retry, comments)
        if (data != null) onDataFrameSent()
    }
}

/**
 * Body of a `GET /mcp` event stream. `writeTo` runs the Ktor SSE session
 * handler of [delegate] (inside which the SDK parks the stream until it is
 * cancelled) with the session wrapped by [AcceptanceTrackingSseSession], and
 * reports the end of that handler once no other accepted stream of the same
 * session is running — but only when the SDK accepted the stream (a data
 * frame of it was written) and the handler ended by cancellation. A handler
 * that never wrote a data frame (a GET the SDK rejected) is neither counted
 * nor ever reported. Status, headers, content type and the written bytes are
 * exactly those of [delegate].
 */
private class TrackedSseStreamContent(
    private val delegate: SSEServerContent,
    private val sessionId: String,
    private val acceptedStreams: ConcurrentHashMap<String, AtomicInteger>,
    private val onEnded: (String) -> Unit,
    wrapSession: (ServerSSESession) -> ServerSSESession,
) : OutgoingContent.WriteChannelContent() {

    /** Whether this stream was counted among the accepted streams of its session. */
    private val counted = AtomicBoolean(false)

    /** [delegate]'s SSE handler, run with the acceptance-tracking session. */
    private val tracked = SSEServerContent(
        call = delegate.call,
        // The lambda receiver is Ktor's session; the SDK's handler gets it wrapped.
        handle = { delegate.handle(AcceptanceTrackingSseSession(wrapSession(this)) { onAccepted() }) },
        serialize = delegate.serialize,
    )

    override val contentType: ContentType? get() = delegate.contentType
    override val status: HttpStatusCode? get() = delegate.status
    override val headers: Headers get() = delegate.headers
    override val contentLength: Long? get() = delegate.contentLength

    /**
     * The first data frame of this stream was written: the SDK accepted the
     * stream, so it is counted among the accepted streams of its session. The
     * SDK sends the first data frame from the handler itself, before it makes
     * the session known for notifications, so a stream is never counted after
     * its handler ended.
     */
    private fun onAccepted() {
        if (counted.compareAndSet(false, true)) {
            acceptedStreams.compute(sessionId) { _, count ->
                (count ?: AtomicInteger()).also { it.incrementAndGet() }
            }
        }
    }

    override suspend fun writeTo(channel: ByteWriteChannel) {
        // An accepted stream is parked by the SDK until it is cancelled, so it
        // only ever ends by a `CancellationException`. A GET the SDK rejects
        // inside the SSE handler is not parked and never writes a data frame:
        // it either returns or fails with another error before any stream
        // exists, or is cancelled while the SDK is still validating it. None of
        // these is a stream end and none may release the session.
        var streamEnded = false
        try {
            tracked.writeTo(channel)
        } catch (cancelled: CancellationException) {
            streamEnded = true
            throw cancelled
        } finally {
            runCatching {
                if (counted.get()) {
                    val noAcceptedStreamLeft = acceptedStreams.compute(sessionId) { _, count ->
                        count?.takeIf { it.decrementAndGet() > 0 }
                    } == null
                    if (streamEnded && noAcceptedStreamLeft) {
                        onEnded(sessionId)
                    }
                }
            }
        }
    }
}

/** Convenience extension used by `McpService` (mirrors `trackMcpActivity`). */
fun Application.trackMcpSessionTermination(onTerminated: (String) -> Unit) {
    McpWaveNineWiring.installSessionTerminationTracking(this, onTerminated)
}

/** Convenience extension used by `McpService` (mirrors `trackMcpSessionTermination`). */
fun Application.trackMcpSseSessionEnd(onEnded: (String) -> Unit) {
    McpWaveNineWiring.installSseSessionEndTracking(this, onEnded)
}
