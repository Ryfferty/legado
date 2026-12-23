package io.legado.app.web.mcp

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.pack.PackHost
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.McpService
import io.legado.app.service.PackReadAloudService
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.read.config.ClickActionConfigDialog
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.main.MainActivity
import io.legado.app.ui.pack.PackManageActivity
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.putPrefBoolean
import io.legado.pack.api.PackState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * 批九 W4-B 设备测试（控制/观测/SSE/导入/服务/朗读/进度/导航）：
 * 以进程内真实生产 [McpService] 的 Ktor Streamable HTTP 端点（仅 127.0.0.1）为接线，
 * 全部状态在 finally 中恢复（令牌/保护开关/端口/ttsEngine/本地书/包/活动/订阅）。
 */
@RunWith(AndroidJUnit4::class)
class McpDebugControlDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val appContext = context.applicationContext

    private val demoPackId = "mcp-control-demo"

    private fun newToken(): String = "w4b-token-${UUID.randomUUID()}"

    // ------------------------------------------------------------------ 1. 分层授权

    @Test(timeout = 180_000)
    fun layerAuthorizationMatrixThroughRealHttpAndMcp() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        var client: McpSession? = null
        try {
            // 保护关闭但已配置非空令牌：新 C/E 必须 CONTROL_LAYER_LOCKED（即使携 token 头）
            harness.start(token, required = false)
            val baseUrl = harness.baseUrl
            val session = McpSession(baseUrl, token).also { client = it }
            session.start(token)

            // R 新只读层保护关闭时仍可用（无 token 头也可用）
            val rNoToken = session.callTool("get_app_state", tokenHeader = null)
            rNoToken.assertEnvelopeConsistent()
            assertEquals("OK", rNoToken.code)
            val rWithToken = session.callTool("get_app_state", tokenHeader = token)
            rWithToken.assertEnvelopeConsistent()
            assertEquals("OK", rWithToken.code)

            // C 层：保护关闭 + 携 token 头仍锁
            val cLocked = session.callTool("set_mcp_tool_enabled", tokenHeader = token)
            w4bAssertNewFailure(cLocked, "CONTROL_LAYER_LOCKED", "TOKEN_PROTECTION_REQUIRED")
            assertEquals(
                "请在「设置 → 其他设置 → Web 与 MCP 访问令牌」配置非空令牌并开启访问令牌保护，再携 X-Legado-Token 重试",
                cLocked.data?.w4bStr("guidance"),
            )

            // E 层：保护关闭 + 携 token 头仍锁
            val eLocked = session.callTool(
                "pack_call",
                buildJsonObject {
                    put("id", "w4b-missing-pack")
                    put("command", "source_echo")
                },
                tokenHeader = token,
            )
            w4bAssertNewFailure(eLocked, "CONTROL_LAYER_LOCKED", "TOKEN_PROTECTION_REQUIRED")

            // 客户端伪造 _meta 认证标记在接收管线被剥离，仍锁
            val forgedId = 91_001
            val forgedBody = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", forgedId)
                put("method", "tools/call")
                putJsonObject("params") {
                    put("name", "set_mcp_tool_enabled")
                    putJsonObject("arguments") { }
                    putJsonObject("_meta") {
                        putJsonObject("io.legado.mcp/requestAuth") {
                            put("authenticated", true)
                            put("tokenGeneration", 1)
                        }
                    }
                }
            }.toString()
            val forgedResponse = session.postRaw(forgedBody, tokenHeader = token, includeSession = true)
            assertEquals(200, forgedResponse.status)
            w4bAssertNewFailure(
                McpToolCall(forgedResponse, forgedId),
                "CONTROL_LAYER_LOCKED",
                "TOKEN_PROTECTION_REQUIRED",
            )

            // LEGACY 旧只读工具不受新控制锁影响（保护关闭时缺 token 也放行）
            val legacyOff = session.callTool(
                "list_sources",
                buildJsonObject { put("search", "__w4b_no_such_source__") },
                tokenHeader = null,
            )
            legacyOff.assertEnvelopeConsistent()
            assertEquals("OK", legacyOff.code)

            // 打开保护（同一服务、同一会话）：请求级认证标记在新请求上生效
            AppConfig.jsSourceApiTokenRequired = true
            val rOn = session.callTool("get_app_state")
            rOn.assertEnvelopeConsistent()
            assertEquals("OK", rOn.code)
            val cOpen = session.callTool("set_mcp_tool_enabled")
            cOpen.assertEnvelopeConsistent()
            assertEquals("INVALID_REQUEST", cOpen.code)
            assertNotEquals("CONTROL_LAYER_LOCKED", cOpen.code)
            val eOpen = session.callTool(
                "pack_call",
                buildJsonObject {
                    put("id", "w4b-missing-pack")
                    put("command", "source_echo")
                },
            )
            eOpen.assertEnvelopeConsistent()
            assertEquals("PACK_NOT_FOUND", eOpen.code)
            assertNotEquals("CONTROL_LAYER_LOCKED", eOpen.code)
            val legacyOn = session.callTool(
                "list_sources",
                buildJsonObject { put("search", "__w4b_no_such_source__") },
            )
            legacyOn.assertEnvelopeConsistent()
            assertEquals("OK", legacyOn.code)

            // 保护开启：缺/错 token 在 JSON-RPC 解析前 401
            val freshMissing = McpSession(baseUrl, null)
            assertEquals(401, freshMissing.initialize(tokenHeader = null).status)
            val wrongToken = "wrong-$token"
            val freshWrong = McpSession(baseUrl, wrongToken)
            assertEquals(401, freshWrong.initialize(tokenHeader = wrongToken).status)
            assertEquals(401, session.postRaw("{", tokenHeader = null, includeSession = false).status)
            assertEquals(401, session.postRaw("{", tokenHeader = wrongToken, includeSession = false).status)
            assertEquals(
                401,
                session.callTool("list_sources", tokenHeader = null).http.status,
            )
            assertEquals(
                401,
                session.callTool("list_sources", tokenHeader = wrongToken).http.status,
            )
            val sseNoToken = session.openSse(tokenHeader = null)
            try {
                assertEquals(401, sseNoToken.status)
            } finally {
                sseNoToken.close()
            }
            assertEquals(401, session.deleteSession(tokenHeader = null).status)

            // Host / Origin 拒绝始终生效（raw socket 避免客户端改写 Host）
            val port = harness.port
            assertEquals(
                403,
                w4bRawHttpStatus(port, w4bRawMcpInitializeRequest("example.test", token)),
            )
            assertEquals(
                403,
                w4bRawHttpStatus(
                    port,
                    w4bRawMcpInitializeRequest("127.0.0.1:$port", token, "http://example.test"),
                ),
            )
            assertEquals(
                200,
                w4bRawHttpStatus(
                    port,
                    w4bRawMcpInitializeRequest("127.0.0.1:$port", token),
                ),
            )

            // 再次关闭保护：HTTP 200 放行到工具层，C/E 仍被锁（携 token 头不豁免）
            AppConfig.jsSourceApiTokenRequired = false
            val cLockedAgain = session.callTool("set_mcp_tool_enabled", tokenHeader = token)
            assertEquals(200, cLockedAgain.http.status)
            w4bAssertNewFailure(cLockedAgain, "CONTROL_LAYER_LOCKED", "TOKEN_PROTECTION_REQUIRED")

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 2. get_app_state

    @Test(timeout = 180_000)
    fun getAppStateReportsRealAppLifecycleAndPackCounts() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        var anchorScenario: ActivityScenario<AboutActivity>? = null
        var client: McpSession? = null
        try {
            anchorScenario = ActivityScenario.launch(AboutActivity::class.java)
            awaitUntil(8_000, "get_app_state 前台锚点 AboutActivity 未进入 resumed") {
                LifecycleHelp.snapshot().foreground &&
                    LifecycleHelp.snapshot().topActivity == AboutActivity::class.java.name
            }
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)

            val result = session.callTool("get_app_state")
            result.assertEnvelopeConsistent()
            assertEquals("OK", result.code)
            val data = result.data ?: throw AssertionError("get_app_state 缺少 data")
            assertEquals(1, data.w4bInt("schemaVersion"))
            assertTrue((data.w4bLong("capturedAtEpochMs") ?: 0L) > 0L)
            assertTrue(!data.w4bStr("processEpoch").isNullOrBlank())

            val app = data.w4bObj("app") ?: throw AssertionError("缺少 app")
            assertEquals(context.packageName, app.w4bStr("applicationId"))
            assertEquals(AppConst.appInfo.versionName, app.w4bStr("versionName"))
            assertEquals(AppConst.appInfo.versionCode, app.w4bLong("versionCode") ?: -1L)
            assertEquals(
                context.applicationInfo.targetSdkVersion,
                app.w4bInt("targetSdk") ?: -1,
            )

            val auth = data.w4bObj("auth") ?: throw AssertionError("缺少 auth")
            val snapshot = AppConfig.mcpAuthSnapshot()
            assertEquals("tokenRequired", snapshot.required, auth.w4bBool("tokenRequired"))
            assertEquals("tokenConfigured", snapshot.tokenConfigured, auth.w4bBool("tokenConfigured"))
            assertEquals(
                "newControlAvailable",
                snapshot.newControlAvailable,
                auth.w4bBool("newControlAvailable"),
            )
            assertTrue(snapshot.required)
            assertTrue(snapshot.tokenConfigured)
            assertTrue(snapshot.newControlAvailable)

            val lifecycle = data.w4bObj("lifecycle") ?: throw AssertionError("缺少 lifecycle")
            assertTrue("前台锚点 Activity 应被记录为 foreground", lifecycle.w4bBool("foreground") == true)
            assertEquals(AboutActivity::class.java.name, lifecycle.w4bStr("topActivity"))
            val activities: JsonArray = lifecycle.w4bArr("activities") ?: JsonArray(emptyList())
            val aboutEntry = activities.mapNotNull { it as? JsonObject }
                .firstOrNull { it.w4bStr("name") == AboutActivity::class.java.name }
            assertNotNull("真实 Activity 生命周期记录应包含 AboutActivity", aboutEntry)
            assertEquals("resumed", aboutEntry!!.w4bStr("state"))
            val services: JsonArray = lifecycle.w4bArr("services") ?: JsonArray(emptyList())
            val serviceEntry = services.mapNotNull { it as? JsonObject }
                .firstOrNull { it.w4bStr("name") == McpService::class.java.name }
            assertNotNull("真实 Service 记录应包含运行中的 McpService", serviceEntry)
            assertTrue(serviceEntry!!.w4bBool("running") == true)
            val tasks: JsonArray = lifecycle.w4bArr("tasks") ?: JsonArray(emptyList())
            tasks.forEach { element ->
                val task = element as? JsonObject
                    ?: throw AssertionError("tasks 元素不是对象: $element")
                assertTrue(
                    (task.w4bStr("kind") ?: "") in setOf("debug", "source_check", "pack_call", "download"),
                )
                assertTrue(!task.w4bStr("id").isNullOrBlank())
                assertTrue((task.w4bStr("state") ?: "") in setOf("running", "queued", "cancelling"))
            }

            val limitations = data.w4bStringList("limitations")
            assertTrue(limitations.any { it.contains("tasks 仅列本进程已登记任务") })

            val packs = data.w4bObj("packs") ?: throw AssertionError("缺少 packs")
            val expectedCounts = PackHost.resolvedPackCounts()
            if (expectedCounts != null) {
                assertEquals(expectedCounts.installed, packs.w4bInt("installedCount") ?: -1)
                assertEquals(expectedCounts.enabled, packs.w4bInt("enabledCount") ?: -1)
                assertEquals(expectedCounts.loaded, packs.w4bInt("loadedCount") ?: -1)
                assertFalse(limitations.any { it.startsWith("packs:") })
            } else {
                assertTrue(packs.w4bIsNull("installedCount"))
                assertTrue(packs.w4bIsNull("enabledCount"))
                assertTrue(packs.w4bIsNull("loadedCount"))
                assertTrue(limitations.any { it.startsWith("packs:") })
            }

            // 严格参数白名单
            val unknown = session.callTool("get_app_state", buildJsonObject { put("bogus", true) })
            w4bAssertNewFailure(unknown, "INVALID_REQUEST", "unknown-argument")

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            harness.close()
            runCatching { anchorScenario?.close() }
            anchorScenario = null
        }
    }

    // ------------------------------------------------------------------ 3. 真实 SSE 订阅

    @Test(timeout = 180_000)
    fun appEventSubscriptionPushesNotificationAndCleansUpOverRealSse() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        var client: McpSession? = null
        var sse: McpSseStream? = null
        try {
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)

            sse = session.openSse()
            assertTrue(
                "GET /mcp 应返回 text/event-stream，实际 status=${sse.status} contentType=${sse.contentType} body=${sse.bodySnippet}",
                sse.ok,
            )

            val subscribe = session.callTool(
                "subscribe_app_events",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("ttlSec", 30)
                },
            )
            subscribe.assertEnvelopeConsistent()
            assertEquals("OK", subscribe.code)
            val sub = subscribe.data ?: throw AssertionError("subscribe 缺少 data")
            assertEquals(1, sub.w4bInt("schemaVersion"))
            val subscriptionId = sub.w4bStr("subscriptionId")
                ?: throw AssertionError("缺少 subscriptionId")
            assertTrue(subscriptionId.isNotBlank() && subscriptionId.length <= 64)
            val processEpoch = sub.w4bStr("processEpoch")
                ?: throw AssertionError("缺少 processEpoch")
            assertTrue(processEpoch.isNotBlank() && processEpoch.length <= 64)
            val cursor = sub.w4bStr("cursor") ?: throw AssertionError("缺少 cursor")
            val cursorParts = cursor.split(':')
            assertEquals("游标格式应为 v1:<processEpoch>:<seq>", 3, cursorParts.size)
            assertEquals("v1", cursorParts[0])
            assertEquals(processEpoch, cursorParts[1])
            val seq0 = cursorParts[2].toLongOrNull()
                ?: throw AssertionError("游标 seq 非十进制: $cursor")
            assertTrue(seq0 >= 0L)
            assertTrue((sub.w4bLong("expiresAtEpochMs") ?: 0L) > System.currentTimeMillis())
            assertEquals(listOf("app_log"), sub.w4bStringList("topics"))
            val coverage = sub.w4bObj("coverage") ?: throw AssertionError("缺少 coverage")
            assertEquals("not-covered", coverage.w4bStr("webView"))
            assertEquals("not-covered", coverage.w4bStr("importDownloader"))
            assertEquals("not-covered", coverage.w4bStr("nativeSockets"))
            assertEquals("best-effort-process-local", coverage.w4bStr("crashDelivery"))
            val sourceHttp = coverage.w4bObj("sourceHttp") ?: throw AssertionError("缺少 sourceHttp")
            assertEquals("partially-observable", sourceHttp.w4bStr("status"))
            assertTrue(!sourceHttp.w4bStr("reason").isNullOrBlank())
            val packHttp = coverage.w4bObj("packHttp") ?: throw AssertionError("缺少 packHttp")
            assertEquals("framework-mediated", packHttp.w4bStr("scope"))
            val globalOkHttp = coverage.w4bObj("globalOkHttp") ?: throw AssertionError("缺少 globalOkHttp")
            assertNotNull(globalOkHttp["available"])
            assertNotNull(globalOkHttp["recording"])

            assertTrue("订阅后应已挂接 AppLog 监听", AppLog.eventListener != null)
            val marker = "W4B-SSE-${UUID.randomUUID()}"
            AppLog.put(marker)

            val notification = sse.awaitMessage(10_000) { msg ->
                val params = msg.w4bObj("params")
                val payloadData = params?.w4bObj("data")
                val event = payloadData?.w4bObj("event")
                msg.w4bStr("method") == "notifications/message" &&
                    params?.w4bStr("logger") == "legado.app_events" &&
                    payloadData?.w4bStr("subscriptionId") == subscriptionId &&
                    event?.w4bObj("payload")?.w4bStr("message") == marker
            } ?: throw AssertionError(
                "SSE 未在 10s 内收到 marker 通知；已收到=${sse.messages.map { it.toString().take(200) }}"
            )
            assertEquals("2.0", notification.w4bStr("jsonrpc"))
            val params = notification.w4bObj("params") ?: throw AssertionError("通知缺少 params")
            assertEquals("legado.app_events", params.w4bStr("logger"))
            val notificationData = params.w4bObj("data") ?: throw AssertionError("通知缺少 data")
            assertEquals(1, notificationData.w4bInt("schemaVersion"))
            assertEquals(subscriptionId, notificationData.w4bStr("subscriptionId"))
            assertTrue("event 与 gap 恰一个非 null（gap 应为 null）", notificationData.w4bIsNull("gap"))
            val event = notificationData.w4bObj("event") ?: throw AssertionError("通知缺少 event")
            assertEquals(1, event.w4bInt("schemaVersion"))
            assertEquals(processEpoch, event.w4bStr("processEpoch"))
            val seqText = event.w4bStr("seq") ?: throw AssertionError("event.seq 应为十进制字符串")
            assertTrue("seq 必须为十进制字符串: $seqText", seqText.matches(Regex("^(0|[1-9][0-9]*)$")))
            val eventSeq = seqText.toLong()
            assertTrue("通知 seq($eventSeq) 应大于订阅游标 seq($seq0)", eventSeq > seq0)
            assertTrue((event.w4bLong("atEpochMs") ?: 0L) > 0L)
            assertEquals("app_log", event.w4bStr("topic"))
            assertEquals("app_log", event.w4bStr("type"))
            val eventPayload = event.w4bObj("payload") ?: throw AssertionError("event 缺少 payload")
            assertEquals(marker, eventPayload.w4bStr("message"))
            assertTrue(eventPayload.w4bIsNull("errorType"))
            assertTrue(eventPayload.w4bIsNull("stack"))
            assertTrue(eventPayload.containsKey("truncated"))

            // 游标补读与通知的 event 必须一致
            val replay = session.callTool(
                "get_app_events",
                buildJsonObject {
                    put("after", cursor)
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("limit", 200)
                },
            )
            replay.assertEnvelopeConsistent()
            assertEquals("OK", replay.code)
            val replayData = replay.data ?: throw AssertionError("get_app_events 缺少 data")
            assertEquals(1, replayData.w4bInt("schemaVersion"))
            assertEquals(processEpoch, replayData.w4bStr("processEpoch"))
            val events = replayData.w4bArr("events") ?: throw AssertionError("缺少 events")
            val replayed = events.mapNotNull { it as? JsonObject }
                .firstOrNull { it.w4bStr("seq") == seqText }
            assertNotNull("get_app_events(after=cursor) 应包含通知对应事件 seq=$seqText", replayed)
            assertEquals("通知 event 与补读事件必须同值", event, replayed)
            assertTrue(replayed!!.w4bObj("payload")?.w4bStr("message") == marker)
            val nextCursor = replayData.w4bStr("nextCursor") ?: throw AssertionError("缺少 nextCursor")
            assertTrue(nextCursor.startsWith("v1:$processEpoch:"))

            // 取消订阅：removed=true，重复 removed=false，未知 SUBSCRIPTION_NOT_FOUND
            val unsubscribe = session.callTool(
                "unsubscribe_app_events",
                buildJsonObject { put("subscriptionId", subscriptionId) },
            )
            unsubscribe.assertEnvelopeConsistent()
            assertEquals("OK", unsubscribe.code)
            assertEquals(true, unsubscribe.data?.w4bBool("removed"))
            assertEquals(subscriptionId, unsubscribe.data?.w4bStr("subscriptionId"))
            val unsubscribeAgain = session.callTool(
                "unsubscribe_app_events",
                buildJsonObject { put("subscriptionId", subscriptionId) },
            )
            unsubscribeAgain.assertEnvelopeConsistent()
            assertEquals("OK", unsubscribeAgain.code)
            assertEquals(false, unsubscribeAgain.data?.w4bBool("removed"))
            val unknown = session.callTool(
                "unsubscribe_app_events",
                buildJsonObject { put("subscriptionId", "sub_w4b_unknown") },
            )
            w4bAssertNewFailure(unknown, "SUBSCRIPTION_NOT_FOUND", "subscription-not-found")
            awaitUntil(5_000, "最后一个订阅取消后 AppLog 监听器未摘除") {
                AppLog.eventListener == null
            }

            // 取消后新事件不再投递
            val indexBefore = sse.messages.size
            val markerAfter = "W4B-SSE-AFTER-${UUID.randomUUID()}"
            AppLog.put(markerAfter)
            SystemClock.sleep(700)
            val leaked = sse.messages.drop(indexBefore).any { msg ->
                msg.w4bObj("params")?.w4bObj("data")
                    ?.w4bObj("event")?.w4bObj("payload")?.w4bStr("message") == markerAfter
            }
            assertFalse("取消订阅后不应再收到通知", leaked)

            // 再订阅一次，随后 DELETE /mcp 终止会话：订阅与监听器随会话清理
            val subscribe2 = session.callTool(
                "subscribe_app_events",
                buildJsonObject {
                    putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                    put("ttlSec", 30)
                },
            )
            subscribe2.assertEnvelopeConsistent()
            assertEquals("OK", subscribe2.code)
            assertNotNull(AppLog.eventListener)
            val delete = session.deleteSession(token)
            assertTrue("DELETE /mcp 应成功: HTTP ${delete.status}", delete.status in 200..299)
            awaitUntil(5_000, "DELETE 会话后订阅监听器应摘除") {
                AppLog.eventListener == null
            }
            client = null
        } finally {
            runCatching { sse?.close() }
            runCatching { client?.deleteSession(token) }
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 4. MCP 导入

    @Test(timeout = 240_000)
    fun packImportPrepareCommitRegistersMetadataAndPermissions() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val guard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        try {
            guard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)

            val bytes = instrumentation.context.assets
                .open("$demoPackId/$demoPackId.zip").use { it.readBytes() }
            val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val sha256 = w4bSha256Hex(bytes)
            val prepareArgs = buildJsonObject {
                putJsonObject("source") {
                    put("kind", "bytes")
                    put("fileName", "$demoPackId.zip")
                    put("base64", base64)
                }
            }
            val countsBefore = PackHost.resolvedPackCounts()
            val prepare = session.callTool("pack_import_prepare", prepareArgs)
            prepare.assertEnvelopeConsistent()
            assertEquals("OK", prepare.code)
            val preview = prepare.data ?: throw AssertionError("prepare 缺少 data")
            assertEquals(1, preview.w4bInt("schemaVersion"))
            assertTrue(preview.containsKey("pack"))
            if (!guard.hadPreExistingPack) {
                assertTrue("全新导入预览的 pack 应为 null", preview.w4bIsNull("pack"))
            }
            val previewId = preview.w4bStr("previewId") ?: throw AssertionError("缺少 previewId")
            assertTrue(previewId.isNotBlank() && previewId.length <= 64)
            assertTrue((preview.w4bLong("expiresAtEpochMs") ?: 0L) > System.currentTimeMillis())
            val contentSha256 = preview.w4bStr("contentSha256")
                ?: throw AssertionError("缺少 contentSha256")
            val permissionHash = preview.w4bStr("permissionHash")
                ?: throw AssertionError("缺少 permissionHash")
            assertTrue(contentSha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(permissionHash.matches(Regex("[0-9a-f]{64}")))
            val download = preview.w4bObj("download") ?: throw AssertionError("缺少 download")
            assertTrue(download.containsKey("initialHost") && download.w4bIsNull("initialHost"))
            assertTrue(download.containsKey("finalHost") && download.w4bIsNull("finalHost"))
            assertEquals(bytes.size.toString(), download.w4bStr("bytes"))
            assertEquals(sha256, download.w4bStr("sha256"))

            val manifest = preview.w4bObj("manifest") ?: throw AssertionError("缺少 manifest")
            assertEquals(demoPackId, manifest.w4bStr("id"))
            assertEquals("MCP 控制面演示包", manifest.w4bStr("name"))
            assertEquals("1.0.0", manifest.w4bStr("versionName"))
            assertEquals(1, manifest.w4bInt("versionCode"))
            val components = manifest.w4bArr("components") ?: throw AssertionError("缺少 components")
            assertEquals(1, components.size)
            val component = components.first() as JsonObject
            assertEquals("main", component.w4bStr("id"))
            assertEquals("js", component.w4bStr("kind"))
            val commands = manifest.w4bArr("commands") ?: throw AssertionError("缺少 commands")
            val sourceExported = commands.mapNotNull { it as? JsonObject }.associate {
                (it.w4bStr("name") ?: "") to (it.w4bBool("sourceExported") == true)
            }
            assertEquals(
                mapOf(
                    "source_echo" to true,
                    "internal_echo" to false,
                    "alias_read" to false,
                    "alias_write" to false,
                    "slow_bounded" to false,
                    "tts_say" to false,
                    "selfcheck" to false,
                ),
                sourceExported,
            )
            commands.mapNotNull { it as? JsonObject }.forEach {
                assertEquals("main", it.w4bStr("component"))
            }

            val permissions = preview.w4bObj("permissions") ?: throw AssertionError("缺少 permissions")
            assertEquals("none", permissions.w4bStr("network"))
            assertEquals(
                setOf("SOURCE_COMMANDS", "MCP_TOOLS", "SELF_TEST", "TTS"),
                permissions.w4bStringList("capabilities").toSet(),
            )
            val tools = permissions.w4bArr("tools") ?: throw AssertionError("缺少 permissions.tools")
            val toolMap = tools.mapNotNull { it as? JsonObject }.associate {
                (it.w4bStr("name") ?: "") to (it.w4bBool("isWrite") == true)
            }
            assertEquals(mapOf("mcpctl_read" to false, "mcpctl_write" to true), toolMap)
            assertEquals(emptyList<String>(), permissions.w4bStringList("routes"))

            val requires = preview.w4bObj("requires") ?: throw AssertionError("缺少 requires")
            assertEquals(false, requires.w4bBool("trustConfirmation"))
            assertEquals(false, requires.w4bBool("networkOpenApproval"))
            assertEquals(guard.hadPreExistingPack, requires.w4bBool("upgradeConfirmation"))
            val expectedEnabledOnCommit = if (guard.hadPreExistingPack) {
                guard.savedState != PackState.DISABLED
            } else {
                true
            }
            assertEquals(expectedEnabledOnCommit, preview.w4bBool("enabledOnCommit"))
            val risks = preview.w4bStringList("risks")
            assertTrue("写别名应产生写工具风险提示", risks.any { it.contains("写工具") })

            // 提交：显式选择读别名授权、不授权写别名；真实哈希/风险确认
            val commitArgs = buildJsonObject {
                put("previewId", previewId)
                put("contentSha256", contentSha256)
                put("permissionHash", permissionHash)
                put("confirmTrust", false)
                put("confirmUpgrade", requires.w4bBool("upgradeConfirmation") == true)
                put("networkOpenApproved", false)
                putJsonObject("toolPermissions") {
                    put("mcpctl_read", true)
                    put("mcpctl_write", false)
                }
                putJsonObject("routePermissions") { }
            }
            val commit = session.callTool("pack_import_commit", commitArgs)
            commit.assertEnvelopeConsistent()
            assertEquals("OK", commit.code)
            val commitData = commit.data ?: throw AssertionError("commit 缺少 data")
            assertEquals(1, commitData.w4bInt("schemaVersion"))
            assertEquals(contentSha256, commitData.w4bStr("contentSha256"))
            assertEquals(expectedEnabledOnCommit, commitData.w4bBool("enabled"))
            val info = commitData.w4bObj("info") ?: throw AssertionError("commit 缺少 info")
            assertEquals(demoPackId, info.w4bStr("id"))
            assertEquals(contentSha256, info.w4bStr("revision"))
            assertEquals(permissionHash, info.w4bStr("permissionHash"))
            val expectedStateName = if (expectedEnabledOnCommit) "ENABLED" else "DISABLED"
            assertEquals(expectedStateName, info.w4bStr("state"))
            val newEpoch = info.w4bLong("epoch") ?: throw AssertionError("缺少 epoch")
            assertTrue(newEpoch >= 1L)

            // 仅登记元数据：未执行包代码（loaded 计数不因导入而增加；staging 清理）
            val countsAfter = PackHost.resolvedPackCounts()
            if (!guard.hadPreExistingPack && countsBefore != null && countsAfter != null) {
                assertEquals("导入/启用不得执行包代码（loadedCount 应不变）", countsBefore.loaded, countsAfter.loaded)
            }
            val stagingDir = File(PackHost.packsRoot, "$demoPackId/.staging")
            assertTrue(
                "commit 后不应残留 staging 目录: ${stagingDir.listFiles()?.map { it.name }}",
                stagingDir.listFiles()?.none { it.isDirectory } != false,
            )

            // pack_list / pack_info 与提交结果一致
            val packList = session.callTool("pack_list")
            packList.assertEnvelopeConsistent()
            assertEquals("OK", packList.code)
            val listData = packList.data ?: throw AssertionError("pack_list 缺少 data")
            assertTrue(listData.w4bObj("mcpWarnings") != null)
            val listed = (listData.w4bArr("packs") ?: JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
                .firstOrNull { it.w4bStr("id") == demoPackId }
                ?: throw AssertionError("pack_list 未包含 $demoPackId")
            assertEquals(contentSha256, listed.w4bStr("revision"))
            assertEquals(newEpoch, listed.w4bLong("epoch"))
            assertEquals(info.w4bStr("state"), listed.w4bStr("state"))

            val packInfo = session.callTool("pack_info", buildJsonObject { put("id", demoPackId) })
            packInfo.assertEnvelopeConsistent()
            assertEquals("OK", packInfo.code)
            val infoData = packInfo.data ?: throw AssertionError("pack_info 缺少 data")
            assertEquals(demoPackId, infoData.w4bStr("id"))
            assertEquals(contentSha256, infoData.w4bStr("revision"))
            assertEquals(newEpoch, infoData.w4bLong("epoch"))
            assertEquals(expectedStateName, infoData.w4bStr("state"))
            assertEquals(permissionHash, infoData.w4bStr("permissionHash"))
            val declaredTools = (infoData.w4bArr("tools") ?: JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
                .associate { (it.w4bStr("name") ?: "") to it }
            val writeTool = declaredTools["mcpctl_write"]
                ?: throw AssertionError("pack_info 缺少 mcpctl_write")
            assertEquals(true, writeTool.w4bBool("isWrite"))
            assertEquals("默认不授权写工具", false, writeTool.w4bBool("writeEnabled"))

            // get_mcp_permissions：全部 7 条声明命令的 effect / requiredToolGrants / enabled=false
            val permissionsResult = session.callTool(
                "get_mcp_permissions",
                buildJsonObject { put("id", demoPackId) },
            )
            permissionsResult.assertEnvelopeConsistent()
            assertEquals("OK", permissionsResult.code)
            val permData = permissionsResult.data ?: throw AssertionError("get_mcp_permissions 缺少 data")
            assertEquals(1, permData.w4bInt("schemaVersion"))
            assertTrue(permData.w4bBool("tokenRequired") == true)
            assertTrue(permData.w4bBool("tokenConfigured") == true)
            assertTrue(permData.w4bBool("newControlAvailable") == true)
            val packCommands = (permData.w4bArr("packCommands") ?: JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
                .filter { it.w4bObj("pack")?.w4bStr("id") == demoPackId }
                .associateBy { it.w4bStr("command") ?: "" }
            assertEquals(
                setOf(
                    "source_echo",
                    "internal_echo",
                    "alias_read",
                    "alias_write",
                    "slow_bounded",
                    "tts_say",
                    "selfcheck",
                ),
                packCommands.keys,
            )
            assertEquals("unknown", packCommands.getValue("source_echo").w4bStr("effect"))
            assertEquals("unknown", packCommands.getValue("internal_echo").w4bStr("effect"))
            assertEquals("unknown", packCommands.getValue("alias_read").w4bStr("effect"))
            assertEquals("write", packCommands.getValue("alias_write").w4bStr("effect"))
            assertEquals(
                listOf("mcpctl_read"),
                packCommands.getValue("alias_read").w4bStringList("requiredToolGrants"),
            )
            assertEquals(
                listOf("mcpctl_write"),
                packCommands.getValue("alias_write").w4bStringList("requiredToolGrants"),
            )
            packCommands.values.forEach { entry ->
                assertEquals(false, entry.w4bBool("enabled"))
                assertNull(entry.w4bStr("reason"))
                val packRef = entry.w4bObj("pack") ?: throw AssertionError("缺少 pack ref")
                assertEquals(contentSha256, packRef.w4bStr("revision"))
                assertEquals(newEpoch.toString(), packRef.w4bScalar("epoch"))
            }

            // 再 prepare 后 discard：首次 discarded=true，重复 false；已安装包保持不变
            val prepare2 = session.callTool("pack_import_prepare", prepareArgs)
            prepare2.assertEnvelopeConsistent()
            assertEquals("OK", prepare2.code)
            val preview2Id = prepare2.data?.w4bStr("previewId")
                ?: throw AssertionError("第二次 prepare 缺少 previewId")
            val discard1 = session.callTool(
                "pack_import_discard",
                buildJsonObject { put("previewId", preview2Id) },
            )
            discard1.assertEnvelopeConsistent()
            assertEquals("OK", discard1.code)
            assertEquals(true, discard1.data?.w4bBool("discarded"))
            assertEquals(preview2Id, discard1.data?.w4bStr("previewId"))
            val discard2 = session.callTool(
                "pack_import_discard",
                buildJsonObject { put("previewId", preview2Id) },
            )
            discard2.assertEnvelopeConsistent()
            assertEquals("OK", discard2.code)
            assertEquals(false, discard2.data?.w4bBool("discarded"))
            val discardUnknown = session.callTool(
                "pack_import_discard",
                buildJsonObject { put("previewId", "w4b-unknown-preview") },
            )
            w4bAssertNewFailure(discardUnknown, "IMPORT_PREVIEW_EXPIRED", "IMPORT_PREVIEW_EXPIRED")
            val stillThere = session.callTool("pack_info", buildJsonObject { put("id", demoPackId) })
            stillThere.assertEnvelopeConsistent()
            assertEquals("OK", stillThere.code)

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            guard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 5. control_app_service

    @Test(timeout = 240_000)
    fun controlAppServiceRestartAndStopReleasesOldSseSubscription() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        var clientA: McpSession? = null
        var clientB: McpSession? = null
        var sseA: McpSseStream? = null
        var sseB: McpSseStream? = null
        try {
            harness.start(token, required = true)
            val sessionA = McpSession(harness.baseUrl, token).also { clientA = it }
            sessionA.start(token)

            // start 已运行 -> unchanged
            val startResult = sessionA.callTool(
                "control_app_service",
                buildJsonObject {
                    put("service", "mcp")
                    put("action", "start")
                },
            )
            startResult.assertEnvelopeConsistent()
            assertEquals("OK", startResult.code)
            val startData = startResult.data ?: throw AssertionError("缺少 control_app_service data")
            assertEquals(1, startData.w4bInt("schemaVersion"))
            assertTrue(startData.w4bStr("actionId")?.startsWith("svc-") == true)
            assertEquals("mcp", startData.w4bStr("service"))
            assertEquals("start", startData.w4bStr("action"))
            assertEquals("unchanged", startData.w4bStr("status"))
            assertEquals(true, startData.w4bBool("observedRunning"))

            sseA = sessionA.openSse()
            assertTrue(sseA.ok)
            val subA = subscribeAppLog(sessionA)
            val subAId = subA.w4bStr("subscriptionId") ?: throw AssertionError("缺少 subscriptionId")
            assertTrue(AppLog.eventListener != null)

            // restart：先 accepted（observedRunning 为响应时观测到的旧状态 true），随后一次性任务执行
            val restartResult = sessionA.callTool(
                "control_app_service",
                buildJsonObject {
                    put("service", "mcp")
                    put("action", "restart")
                },
            )
            restartResult.assertEnvelopeConsistent()
            assertEquals("OK", restartResult.code)
            val restartData = restartResult.data ?: throw AssertionError("缺少 restart data")
            assertEquals("restart", restartData.w4bStr("action"))
            assertEquals("accepted", restartData.w4bStr("status"))
            assertEquals(true, restartData.w4bBool("observedRunning"))

            // 旧 SSE 连接随旧引擎停止关闭，旧订阅随 onServiceStopped 释放
            assertTrue("restart 后旧 SSE 流未关闭", sseA.awaitEnded(12_000))
            awaitUntil(8_000, "restart 后 AppLog 监听器未摘除") {
                AppLog.eventListener == null
            }

            // 新引擎新会话可用；旧会话 id 失效；旧 subscriptionId 归新会话查询为 SUBSCRIPTION_NOT_FOUND
            awaitUntil(10_000, "restart 后新服务未监听") {
                runCatching {
                    java.net.Socket().use { socket ->
                        socket.connect(java.net.InetSocketAddress("127.0.0.1", harness.port), 300)
                        true
                    }
                }.getOrDefault(false)
            }
            val sessionB = McpSession(harness.baseUrl, token).also { clientB = it }
            sessionB.start(token)
            val oldSessionCall = sessionA.callTool("get_app_state")
            assertTrue(
                "重启后旧会话/旧传输应失效（实际 HTTP ${oldSessionCall.http.status}）",
                oldSessionCall.http.status in 400..499,
            )
            val oldSubscription = sessionB.callTool(
                "unsubscribe_app_events",
                buildJsonObject { put("subscriptionId", subAId) },
            )
            w4bAssertNewFailure(oldSubscription, "SUBSCRIPTION_NOT_FOUND", "subscription-not-found")

            // stop：先 accepted，随后服务停止、旧 SSE/订阅释放
            sseB = sessionB.openSse()
            assertTrue(sseB.ok)
            subscribeAppLog(sessionB)
            assertTrue(AppLog.eventListener != null)
            val stopResult = sessionB.callTool(
                "control_app_service",
                buildJsonObject {
                    put("service", "mcp")
                    put("action", "stop")
                },
            )
            stopResult.assertEnvelopeConsistent()
            assertEquals("OK", stopResult.code)
            val stopData = stopResult.data ?: throw AssertionError("缺少 stop data")
            assertEquals("stop", stopData.w4bStr("action"))
            assertEquals("accepted", stopData.w4bStr("status"))
            assertEquals(true, stopData.w4bBool("observedRunning"))
            awaitUntil(10_000, "stop 后 McpService.isRun 未变为 false") { !McpService.isRun }
            assertTrue("stop 后旧 SSE 流未关闭", sseB.awaitEnded(12_000))
            awaitUntil(8_000, "stop 后 AppLog 监听器未摘除") {
                AppLog.eventListener == null
            }
            clientA = null
            clientB = null
        } finally {
            runCatching { sseA?.close() }
            runCatching { sseB?.close() }
            runCatching { clientA?.deleteSession(token) }
            runCatching { clientB?.deleteSession(token) }
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 6. 朗读 + 7. 活动会话冲突

    @Test(timeout = 300_000)
    fun readAloudControlsWithDemoPackTtsAndActiveReaderProgressConflict() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val bookFixture = LocalBookFixture(context, "aloud")
        val packGuard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        var readerScenario: ActivityScenario<ReadBookActivity>? = null
        val savedTtsEngine = AppConfig.ttsEngine
        val savedSyncBookProgress = context.getPrefBoolean(PreferKey.syncBookProgress, true)
        val savedMenuHelp = LocalConfig.all["readMenuHelpVersion"]
        val packTtsDir = File(context.cacheDir, "packTTS")
        val packTtsBefore = packTtsDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        try {
            bookFixture.install()
            packGuard.captureBeforeImport()
            packGuard.importViaManager(
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                writeToolGrants = mapOf("mcpctl_read" to true),
            )
            // 防止读屏/进度上传触发 WebDAV 网络（仅本地状态断言）
            context.putPrefBoolean(PreferKey.syncBookProgress, false)
            LocalConfig.edit().putInt("readMenuHelpVersion", 1).commit()
            AppConfig.ttsEngine = "pack:$demoPackId:mock-wav"
            instrumentation.runOnMainSync { ReadAloud.upReadAloudClass() }

            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)

            // 无阅读会话：get_read_aloud_state 返回未运行与 pack 引擎类型；play 拒绝 PRECONDITION_FAILED
            val initialState = w4bReadAloudState(session)
            assertEquals(1, initialState.w4bInt("schemaVersion"))
            assertEquals(false, initialState.w4bBool("running"))
            assertEquals(true, initialState.w4bBool("paused"))
            assertEquals("pack", initialState.w4bStr("engineKind"))
            assertTrue(initialState.w4bIsNull("bookUrl"))
            assertTrue(initialState.w4bIsNull("chapterIndex"))
            assertTrue(initialState.w4bIsNull("chapterPosition"))
            assertTrue(initialState.w4bStringList("limitations").isNotEmpty())
            val playNoReader = controlReadAloud(session, "play")
            w4bAssertNewFailure(playNoReader, "PRECONDITION_FAILED", "NO_READABLE_CONTEXT")

            // 打开本地三章书的真实阅读界面
            val bookUrl = bookFixture.bookUrl
            val scenario: ActivityScenario<ReadBookActivity> = ActivityScenario.launch(
                Intent(context, ReadBookActivity::class.java).putExtra("bookUrl", bookUrl)
            )
            readerScenario = scenario
            scenario.onActivity { activity ->
                activity.supportFragmentManager.fragments
                    .filterIsInstance<ClickActionConfigDialog>()
                    .forEach { it.view?.findViewById<View>(R.id.iv_close)?.performClick() }
            }
            awaitUntil(25_000, "阅读界面未打开本地三章 fixture 书并完成正文加载") {
                ReadBook.book?.bookUrl == bookUrl &&
                    ReadBook.curTextChapter?.isCompleted == true &&
                    ReadBook.callBack != null
            }
            awaitUntil(12_000, "下一章未预加载完成（章节导航前提）") {
                ReadBook.nextTextChapter?.isCompleted == true
            }

            // play：真实 PackReadAloudService + demo 包 mock-wav TTS
            val playData = assertReadAloudOk(controlReadAloud(session, "play"), "play")
            assertTrue(playData.w4bObj("before")?.w4bBool("running") == false)
            val afterPlay = playData.w4bObj("after") ?: throw AssertionError("play 缺少 after")
            assertEquals(true, afterPlay.w4bBool("running"))
            assertEquals(false, afterPlay.w4bBool("paused"))
            assertEquals("pack", afterPlay.w4bStr("engineKind"))
            // 生产 McpReadAloudAdapter.normalize() 对无 scheme 的本地绝对路径 bookUrl 走
            // sanitizeUrlKeepPath → redactText，整段路径替换为 [redacted-path]；
            // 精确断言脱敏值非空且不泄露原始文件名/本地路径。
            val afterPlayBookUrl = afterPlay.w4bStr("bookUrl")
            assertEquals("[redacted-path]", afterPlayBookUrl)
            assertTrue("bookUrl 脱敏值必须非空", !afterPlayBookUrl.isNullOrBlank())
            assertFalse(
                "bookUrl 不得泄露原始文件名",
                afterPlayBookUrl.orEmpty().contains(bookFixture.fileName),
            )
            assertFalse(
                "bookUrl 不得泄露本地绝对路径",
                afterPlayBookUrl.orEmpty().contains(bookFixture.bookUrl),
            )

            // 立即暂停：demo 包固定返回 0.2 秒短 WAV，暂停可冻结 ExoPlayer 自动续播/自动跨章，
            // 保证后续状态与位置断言只由本测试动作驱动。
            val pauseData = freezeReadAloud(session, "play 后暂停")
            assertEquals(true, pauseData.w4bObj("after")?.w4bBool("paused"))
            assertEquals(true, pauseData.w4bObj("after")?.w4bBool("running"))
            try {
                awaitUntil(12_000, "demo 包 TTS 未生成音频缓存（PackReadAloudService 合成链未走通）") {
                    packTtsDir.listFiles()?.any { file ->
                        file.isFile && file.length() > 0L && file.name !in packTtsBefore
                    } == true
                }
            } catch (error: AssertionError) {
                val recent = AppLog.logs.take(8).joinToString(" | ") { it.second.take(120) }
                throw AssertionError("demo 包 TTS 音频缓存未出现；最近 AppLog: $recent", error)
            }
            awaitUntil(10_000, "暂停态朗读状态未稳定在章节 0") {
                val state = w4bReadAloudState(session)
                state.w4bBool("running") == true &&
                    state.w4bBool("paused") == true &&
                    state.w4bInt("chapterIndex") == 0
            }
            val pausedState = w4bReadAloudState(session)
            assertEquals(true, pausedState.w4bBool("running"))
            assertEquals(true, pausedState.w4bBool("paused"))
            assertEquals("pack", pausedState.w4bStr("engineKind"))
            assertEquals(0, pausedState.w4bInt("chapterIndex"))
            val pausedBookUrl = pausedState.w4bStr("bookUrl")
            assertEquals("[redacted-path]", pausedBookUrl)
            assertTrue("bookUrl 脱敏值必须非空", !pausedBookUrl.isNullOrBlank())
            assertFalse(
                "bookUrl 不得泄露原始文件名",
                pausedBookUrl.orEmpty().contains(bookFixture.fileName),
            )
            assertFalse(
                "bookUrl 不得泄露本地绝对路径",
                pausedBookUrl.orEmpty().contains(bookFixture.bookUrl),
            )

            // resume（随后再次暂停以冻结播放）
            val resumeData = assertReadAloudOk(controlReadAloud(session, "resume"), "resume")
            assertEquals(false, resumeData.w4bObj("after")?.w4bBool("paused"))
            awaitUntil(8_000, "resume 后状态未一致") {
                val state = w4bReadAloudState(session)
                state.w4bBool("running") == true && state.w4bBool("paused") == false
            }
            freezeReadAloud(session, "resume 后暂停")

            // next_paragraph / prev_paragraph
            assertParagraphMove(session, "next_paragraph")
            assertParagraphMove(session, "prev_paragraph")

            // next_chapter / prev_chapter（真实 ReadBook 章节导航 + 朗读同步）
            val chapterBeforeNext = w4bReadAloudState(session).w4bInt("chapterIndex") ?: -1
            assertReadAloudOk(controlReadAloud(session, "next_chapter"), "next_chapter")
            awaitUntil(15_000, "next_chapter 未推进朗读章节", intervalMs = 25L) {
                val state = w4bReadAloudState(session)
                (state.w4bInt("chapterIndex") ?: -1) != chapterBeforeNext
            }
            freezeReadAloud(session, "next_chapter 后暂停")
            val chapterBeforePrev = w4bReadAloudState(session).w4bInt("chapterIndex") ?: -1
            assertReadAloudOk(controlReadAloud(session, "prev_chapter"), "prev_chapter")
            awaitUntil(15_000, "prev_chapter 未回退朗读章节", intervalMs = 25L) {
                val state = w4bReadAloudState(session)
                (state.w4bInt("chapterIndex") ?: -1) != chapterBeforePrev
            }
            freezeReadAloud(session, "prev_chapter 后暂停")

            // stop
            val stopData = assertReadAloudOk(controlReadAloud(session, "stop"), "stop")
            assertEquals(false, stopData.w4bObj("after")?.w4bBool("running"))
            awaitUntil(10_000, "stop 后朗读服务仍在运行") {
                val state = w4bReadAloudState(session)
                state.w4bBool("running") == false && !BaseReadAloudService.isRun
            }
            val stoppedState = w4bReadAloudState(session)
            assertEquals(false, stoppedState.w4bBool("running"))
            assertTrue(stoppedState.w4bIsNull("bookUrl"))
            assertTrue(stoppedState.w4bStringList("limitations").isNotEmpty())

            // 7. 活动阅读会话存在时 set_reading_progress 必须 PRECONDITION_FAILED 且 DB 零写入
            // 等待朗读服务销毁时排队的进度写回落稳
            SystemClock.sleep(300)
            val stableBook: Book = awaitValue(8_000, "读取稳定 fixture 进度三元组") {
                val first = appDb.bookDao.getBook(bookUrl) ?: return@awaitValue null
                SystemClock.sleep(250)
                val second = appDb.bookDao.getBook(bookUrl) ?: return@awaitValue null
                if (first.durChapterIndex == second.durChapterIndex &&
                    first.durChapterPos == second.durChapterPos &&
                    first.durChapterTime == second.durChapterTime
                ) {
                    second
                } else {
                    null
                }
            }
            val conflictResult = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 2)
                    put("chapterPosition", 0)
                    putJsonObject("expected") {
                        put("chapterIndex", stableBook.durChapterIndex)
                        put("chapterPosition", stableBook.durChapterPos)
                        put("updatedAtEpochMs", stableBook.durChapterTime)
                    }
                },
            )
            w4bAssertNewFailure(conflictResult, "PRECONDITION_FAILED", "ACTIVE_READING_SESSION")
            val afterConflict = appDb.bookDao.getBook(bookUrl)
                ?: throw AssertionError("活动会话冲突后 fixture 书丢失")
            assertEquals(stableBook.durChapterIndex, afterConflict.durChapterIndex)
            assertEquals(stableBook.durChapterPos, afterConflict.durChapterPos)
            assertEquals(stableBook.durChapterTime, afterConflict.durChapterTime)

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            runCatching { readerScenario?.close() }
            readerScenario = null
            waitUntil(8_000) { ReadBook.callBack == null }
            if (BaseReadAloudService.isRun) {
                runCatching {
                    context.stopService(Intent(context, PackReadAloudService::class.java))
                }
                waitUntil(8_000) { !BaseReadAloudService.isRun }
            }
            runCatching { instrumentation.runOnMainSync { ReadAloud.stop(appContext) } }
            AppConfig.ttsEngine = savedTtsEngine
            context.putPrefBoolean(PreferKey.syncBookProgress, savedSyncBookProgress)
            LocalConfig.edit().apply {
                if (savedMenuHelp == null) remove("readMenuHelpVersion")
                else putInt("readMenuHelpVersion", savedMenuHelp as Int)
            }.commit()
            runCatching { instrumentation.runOnMainSync { ReadAloud.upReadAloudClass() } }
            runCatching { packGuard.cleanup() }
            runCatching { bookFixture.close() }
            runCatching {
                packTtsDir.listFiles()?.forEach { file ->
                    if (file.name !in packTtsBefore) file.delete()
                }
            }
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 7. set_reading_progress

    @Test(timeout = 240_000)
    fun setReadingProgressCasAndValidationOnLocalThreeChapterBook() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val fixture = LocalBookFixture(context, "progress")
        var client: McpSession? = null
        var uncachedBook: Book? = null
        var uncachedChapter: BookChapter? = null
        try {
            val book = fixture.install()
            val bookUrl = fixture.bookUrl
            val initialTime = fixture.initialTime
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)

            // 旧 get_reading_progress 读回初始三元组（durChapterTime = Book.durChapterTime 同源）
            val initialRead = session.callTool(
                "get_reading_progress",
                buildJsonObject { put("url", bookUrl) },
            )
            initialRead.assertEnvelopeConsistent()
            assertEquals("OK", initialRead.code)
            val initialData = initialRead.data ?: throw AssertionError("get_reading_progress 缺少 data")
            assertEquals(bookUrl, initialData.w4bStr("bookUrl"))
            assertEquals(0, initialData.w4bInt("durChapterIndex"))
            assertEquals(0, initialData.w4bInt("durChapterPos"))
            assertEquals(initialTime, initialData.w4bLong("durChapterTime") ?: -1L)
            val beforeBook = appDb.bookDao.getBook(bookUrl)
                ?: throw AssertionError("fixture 书未写入 DB")
            assertTrue(fixture.chapterTexts[1].length > 5)

            // CAS 成功：0/0 -> 1/5
            val write = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 1)
                    put("chapterPosition", 5)
                    putJsonObject("expected") {
                        put("chapterIndex", 0)
                        put("chapterPosition", 0)
                        put("updatedAtEpochMs", initialTime)
                    }
                },
            )
            write.assertEnvelopeConsistent()
            assertEquals("OK", write.code)
            val writeData = write.data ?: throw AssertionError("set_reading_progress 缺少 data")
            assertEquals(1, writeData.w4bInt("schemaVersion"))
            assertEquals(bookUrl, writeData.w4bStr("bookUrl"))
            assertEquals(true, writeData.w4bBool("changed"))
            val oldTriple = writeData.w4bObj("old") ?: throw AssertionError("缺少 old")
            assertEquals(0, oldTriple.w4bInt("chapterIndex"))
            assertEquals(0, oldTriple.w4bInt("chapterPosition"))
            assertEquals(initialTime, oldTriple.w4bLong("updatedAtEpochMs") ?: -1L)
            val currentTriple = writeData.w4bObj("current") ?: throw AssertionError("缺少 current")
            assertEquals(1, currentTriple.w4bInt("chapterIndex"))
            assertEquals(5, currentTriple.w4bInt("chapterPosition"))
            val newTime = currentTriple.w4bLong("updatedAtEpochMs")
                ?: throw AssertionError("缺少 current.updatedAtEpochMs")
            assertTrue(newTime > initialTime)

            val afterBook = appDb.bookDao.getBook(bookUrl)
                ?: throw AssertionError("写入后 fixture 书丢失")
            assertEquals(1, afterBook.durChapterIndex)
            assertEquals(5, afterBook.durChapterPos)
            assertEquals(newTime, afterBook.durChapterTime)
            assertEquals(
                "除三个进度字段外其余 Book 列必须保持不变（含 syncTime，无 WebDAV 副作用）",
                true,
                w4bBookExceptProgressEquals(beforeBook, afterBook),
            )

            val readBack = session.callTool(
                "get_reading_progress",
                buildJsonObject { put("url", bookUrl) },
            )
            readBack.assertEnvelopeConsistent()
            assertEquals("OK", readBack.code)
            val readBackData = readBack.data ?: throw AssertionError("get_reading_progress 缺少 data")
            assertEquals(1, readBackData.w4bInt("durChapterIndex"))
            assertEquals(5, readBackData.w4bInt("durChapterPos"))
            assertEquals(newTime, readBackData.w4bLong("durChapterTime") ?: -1L)

            // 同值重复调用：CAS 匹配、changed=false、时间戳不前进
            val noop = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 1)
                    put("chapterPosition", 5)
                    putJsonObject("expected") {
                        put("chapterIndex", 1)
                        put("chapterPosition", 5)
                        put("updatedAtEpochMs", newTime)
                    }
                },
            )
            noop.assertEnvelopeConsistent()
            assertEquals("OK", noop.code)
            val noopData = noop.data ?: throw AssertionError("no-op 缺少 data")
            assertEquals(false, noopData.w4bBool("changed"))
            assertEquals(currentTriple, noopData.w4bObj("current"))
            assertEquals(currentTriple, noopData.w4bObj("old"))
            assertEquals(newTime, appDb.bookDao.getBook(bookUrl)!!.durChapterTime)

            // 过期 expected：PRECONDITION_FAILED，DB 零写入
            val stale = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 2)
                    put("chapterPosition", 0)
                    putJsonObject("expected") {
                        put("chapterIndex", 0)
                        put("chapterPosition", 0)
                        put("updatedAtEpochMs", initialTime)
                    }
                },
            )
            w4bAssertNewFailure(stale, "PRECONDITION_FAILED", "EXPECTED_PROGRESS_MISMATCH")
            assertProgressTriple(bookUrl, 1, 5, newTime)

            // chapterPosition 越界：INVALID_REQUEST POSITION_OUT_OF_RANGE
            val tooFar = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 0)
                    put("chapterPosition", fixture.chapterTexts[0].length + 1)
                    putJsonObject("expected") {
                        put("chapterIndex", 1)
                        put("chapterPosition", 5)
                        put("updatedAtEpochMs", newTime)
                    }
                },
            )
            w4bAssertNewFailure(tooFar, "INVALID_REQUEST", "POSITION_OUT_OF_RANGE")
            assertProgressTriple(bookUrl, 1, 5, newTime)

            // 章节不存在：NOT_FOUND CHAPTER_NOT_FOUND
            val badChapter = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 3)
                    put("chapterPosition", 0)
                    putJsonObject("expected") {
                        put("chapterIndex", 1)
                        put("chapterPosition", 5)
                        put("updatedAtEpochMs", newTime)
                    }
                },
            )
            w4bAssertNewFailure(badChapter, "NOT_FOUND", "CHAPTER_NOT_FOUND")

            // 书籍不存在：NOT_FOUND BOOK_NOT_FOUND
            val missingBook = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", "https://w4b.invalid/missing-${UUID.randomUUID()}")
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    putJsonObject("expected") {
                        put("chapterIndex", 0)
                        put("chapterPosition", 0)
                        put("updatedAtEpochMs", 0L)
                    }
                },
            )
            w4bAssertNewFailure(missingBook, "NOT_FOUND", "BOOK_NOT_FOUND")

            // 缺正文缓存（非本地书、无缓存）：NOT_FOUND CONTENT_NOT_CACHED 且不下载
            val uncachedPair = w4bCreateUncachedBookFixture(context, "progress-uncached")
            uncachedBook = uncachedPair.first
            uncachedChapter = uncachedPair.second
            val uncached = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", uncachedPair.first.bookUrl)
                    put("chapterIndex", 0)
                    put("chapterPosition", 0)
                    putJsonObject("expected") {
                        put("chapterIndex", 0)
                        put("chapterPosition", 0)
                        put("updatedAtEpochMs", uncachedPair.first.durChapterTime)
                    }
                },
            )
            w4bAssertNewFailure(uncached, "NOT_FOUND", "CONTENT_NOT_CACHED")

            // expected 含未知键 / 顶层含未知键：INVALID_REQUEST
            val unknownExpected = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 1)
                    put("chapterPosition", 5)
                    putJsonObject("expected") {
                        put("chapterIndex", 1)
                        put("chapterPosition", 5)
                        put("updatedAtEpochMs", newTime)
                        put("bogus", true)
                    }
                },
            )
            w4bAssertNewFailure(unknownExpected, "INVALID_REQUEST", "unknown-argument")
            val unknownTop = session.callTool(
                "set_reading_progress",
                buildJsonObject {
                    put("bookUrl", bookUrl)
                    put("chapterIndex", 1)
                    put("chapterPosition", 5)
                    putJsonObject("expected") {
                        put("chapterIndex", 1)
                        put("chapterPosition", 5)
                        put("updatedAtEpochMs", newTime)
                    }
                    put("extra", true)
                },
            )
            w4bAssertNewFailure(unknownTop, "INVALID_REQUEST", "unknown-argument")

            // 最终 DB 仍仅为成功写入的三元组，syncTime 未动（无 WebDAV/联网副作用）
            val finalBook = appDb.bookDao.getBook(bookUrl)!!
            assertEquals(1, finalBook.durChapterIndex)
            assertEquals(5, finalBook.durChapterPos)
            assertEquals(newTime, finalBook.durChapterTime)
            assertEquals(beforeBook.syncTime, finalBook.syncTime)

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            uncachedBook?.let { book ->
                w4bDeleteBookFixture(book, listOfNotNull(uncachedChapter))
            }
            runCatching { fixture.close() }
            harness.close()
        }
    }

    // ------------------------------------------------------------------ 8. navigate_app

    @Test(timeout = 300_000)
    fun navigateAppRejectsInvalidInputsAndOpensFixedDestinations() {
        val token = newToken()
        val fixture = LocalBookFixture(context, "nav")
        val harness = McpServiceHarness(instrumentation, context)
        val savedLocalConfig: Map<String, Any?> = LocalConfig.all.entries.associate { it.key to it.value }
        var anchorScenario: ActivityScenario<AboutActivity>? = null
        var anchorActivity: Activity? = null
        var client: McpSession? = null
        try {
            fixture.install()
            anchorScenario = ActivityScenario.launch(AboutActivity::class.java)
            anchorScenario!!.onActivity { anchorActivity = it }
            awaitUntil(8_000, "导航测试锚点 AboutActivity 未进入 resumed") {
                LifecycleHelp.snapshot().foreground &&
                    LifecycleHelp.snapshot().topActivity == AboutActivity::class.java.name
            }
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            val anchor = anchorActivity ?: throw AssertionError("缺少锚点 Activity")

            // 非法输入：一律在适配器前拒绝，不启动任何页面
            val invalidCases: List<Pair<JsonObject, Pair<String, String?>>> = listOf(
                buildJsonObject { } to ("INVALID_REQUEST" to "missing-argument"),
                buildJsonObject {
                    put("destination", "https://example.invalid/raw")
                } to ("INVALID_REQUEST" to "invalid-destination"),
                buildJsonObject {
                    put("destination", "settings")
                    put("className", "com.evil.RawActivity")
                } to ("INVALID_REQUEST" to "unknown-argument"),
                buildJsonObject {
                    put("destination", "settings")
                    put("uri", "legado://import/pack?src=https://example.invalid/x.zip")
                } to ("INVALID_REQUEST" to "unknown-argument"),
                buildJsonObject {
                    put("destination", "settings")
                    putJsonObject("extras") { put("android.intent.extra.TEXT", "x") }
                } to ("INVALID_REQUEST" to "unknown-argument"),
                buildJsonObject { put("destination", "reader") } to
                    ("INVALID_REQUEST" to "book-url-required"),
                buildJsonObject {
                    put("destination", "settings")
                    put("bookUrl", "https://w4b.invalid/not-allowed")
                } to ("INVALID_REQUEST" to "unexpected-book-url"),
                buildJsonObject {
                    put("destination", "reader")
                    put("bookUrl", "https://w4b.invalid/missing-${UUID.randomUUID()}")
                } to ("NOT_FOUND" to "BOOK_NOT_FOUND"),
            )
            for ((args, expected) in invalidCases) {
                val result = session.callTool("navigate_app", args)
                w4bAssertNewFailure(result, expected.first, expected.second)
                assertEquals(
                    "非法 navigate_app 请求不得改变前台页面",
                    AboutActivity::class.java.name,
                    LifecycleHelp.snapshot().topActivity,
                )
                assertTrue(
                    "非法 navigate_app 请求不得新建 Activity: " +
                        w4bResumedActivities(instrumentation).map { it.javaClass.name },
                    w4bResumedActivities(instrumentation).all { it === anchor },
                )
            }

            // 六个固定内部落点（真实启动并通过 LifecycleHelp 观测）
            verifyNavigateDestination(
                session = session,
                destination = "main",
                expectedActivity = MainActivity::class.java,
                anchor = anchor,
            )
            verifyNavigateDestination(
                session = session,
                destination = "settings",
                expectedActivity = ConfigActivity::class.java,
                anchor = anchor,
            )
            verifyNavigateDestination(
                session = session,
                destination = "about",
                expectedActivity = AboutActivity::class.java,
                anchor = anchor,
            )
            verifyNavigateDestination(
                session = session,
                destination = "pack_manage",
                expectedActivity = PackManageActivity::class.java,
                anchor = anchor,
            )
            verifyNavigateDestination(
                session = session,
                destination = "source_manage",
                expectedActivity = BookSourceActivity::class.java,
                anchor = anchor,
            )
            verifyNavigateDestination(
                session = session,
                destination = "reader",
                expectedActivity = ReadBookActivity::class.java,
                anchor = anchor,
                bookUrl = fixture.bookUrl,
                afterObserved = {
                    awaitUntil(12_000, "reader 落点未打开本地 fixture 书") {
                        ReadBook.book?.bookUrl == fixture.bookUrl
                    }
                },
            )
            awaitUntil(10_000, "关闭 reader 后 ReadBook 回调未释放") {
                ReadBook.callBack == null
            }

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            listOf(
                MainActivity::class.java,
                ConfigActivity::class.java,
                AboutActivity::class.java,
                PackManageActivity::class.java,
                BookSourceActivity::class.java,
                ReadBookActivity::class.java,
            ).forEach { activityClass ->
                runCatching {
                    w4bFinishActivitiesOfClass(
                        instrumentation,
                        activityClass,
                        keep = anchorActivity,
                    )
                }
            }
            harness.close()
            runCatching { anchorScenario?.close() }
            anchorScenario = null
            waitUntil(6_000) { ReadBook.callBack == null }
            runCatching { fixture.close() }
            runCatching { w4bRestoreLocalConfig(savedLocalConfig) }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun subscribeAppLog(session: McpSession): JsonObject {
        val result = session.callTool(
            "subscribe_app_events",
            buildJsonObject {
                putJsonArray("topics") { add(JsonPrimitive("app_log")) }
                put("ttlSec", 30)
            },
        )
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        return result.data ?: throw AssertionError("subscribe_app_events 缺少 data")
    }

    private fun controlReadAloud(session: McpSession, action: String): McpToolCall =
        session.callTool("control_read_aloud", buildJsonObject { put("action", action) })

    private fun assertReadAloudOk(result: McpToolCall, action: String): JsonObject {
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        val data = result.data ?: throw AssertionError("control_read_aloud 缺少 data")
        assertEquals(1, data.w4bInt("schemaVersion"))
        assertEquals(action, data.w4bStr("action"))
        val actionId = data.w4bStr("actionId")
        assertTrue("actionId 应带 ra- 前缀: $actionId", actionId?.startsWith("ra-") == true)
        assertTrue((data.w4bStr("status") ?: "") in setOf("applied", "unchanged", "accepted"))
        val before = data.w4bObj("before") ?: throw AssertionError("缺少 before")
        val after = data.w4bObj("after") ?: throw AssertionError("缺少 after")
        listOf(before, after).forEach { view ->
            assertTrue((view.w4bLong("capturedAtEpochMs") ?: 0L) > 0L)
            assertTrue(view.containsKey("running"))
            assertTrue(view.containsKey("paused"))
            assertTrue(view.containsKey("bookUrl"))
            assertTrue(view.containsKey("chapterIndex"))
            assertTrue(view.containsKey("chapterPosition"))
            assertTrue((view.w4bStr("engineKind") ?: "") in setOf("system", "http", "pack", "unknown"))
            assertTrue(view.containsKey("limitations"))
        }
        return data
    }

    private fun freezeReadAloud(session: McpSession, label: String): JsonObject {
        val firstPause = controlReadAloud(session, "pause")
        assertReadAloudOk(firstPause, "pause")
        val deadline = SystemClock.uptimeMillis() + 6_000
        while (SystemClock.uptimeMillis() < deadline) {
            val state = w4bReadAloudState(session)
            if (state.w4bBool("running") == true && state.w4bBool("paused") == true) {
                // 确认稳定一小段时间，排除刚启动的 newReadAloud 把 pause 覆盖回 false
                SystemClock.sleep(120)
                val confirm = w4bReadAloudState(session)
                if (confirm.w4bBool("running") == true && confirm.w4bBool("paused") == true) {
                    val finalPause = controlReadAloud(session, "pause")
                    val finalData = assertReadAloudOk(finalPause, "pause")
                    if (finalData.w4bObj("after")?.w4bBool("paused") == true) {
                        return finalData
                    }
                }
            }
            val retry = controlReadAloud(session, "pause")
            assertReadAloudOk(retry, "pause")
            SystemClock.sleep(60)
        }
        throw AssertionError("$label：朗读未能在暂停态稳定")
    }

    private fun assertParagraphMove(session: McpSession, action: String) {
        val beforeState = w4bReadAloudState(session)
        val beforePosition = beforeState.w4bInt("chapterPosition") ?: -1
        val beforeChapter = beforeState.w4bInt("chapterIndex") ?: -1
        val result = controlReadAloud(session, action)
        val data = assertReadAloudOk(result, action)
        if (data.w4bStr("status") == "applied") {
            val beforeView = data.w4bObj("before")
            val afterView = data.w4bObj("after")
            val changed = beforeView?.w4bInt("chapterIndex") != afterView?.w4bInt("chapterIndex") ||
                beforeView?.w4bInt("chapterPosition") != afterView?.w4bInt("chapterPosition")
            assertTrue("$action 状态为 applied 但 before/after 位置未变化", changed)
        }
        freezeReadAloud(session, "$action 后暂停")
        awaitUntil(10_000, "$action 未改变朗读位置", intervalMs = 25L) {
            val state = w4bReadAloudState(session)
            val position = state.w4bInt("chapterPosition") ?: -1
            val chapter = state.w4bInt("chapterIndex") ?: -1
            (position != beforePosition || chapter != beforeChapter) &&
                state.w4bBool("running") == true
        }
    }

    private fun assertProgressTriple(
        bookUrl: String,
        expectedIndex: Int,
        expectedPosition: Int,
        expectedTime: Long,
    ) {
        val stored = appDb.bookDao.getBook(bookUrl)
            ?: throw AssertionError("fixture 书不存在: $bookUrl")
        assertEquals(expectedIndex, stored.durChapterIndex)
        assertEquals(expectedPosition, stored.durChapterPos)
        assertEquals(expectedTime, stored.durChapterTime)
    }

    private fun verifyNavigateDestination(
        session: McpSession,
        destination: String,
        expectedActivity: Class<*>,
        anchor: Activity,
        bookUrl: String? = null,
        afterObserved: (() -> Unit)? = null,
    ) {
        val args = buildJsonObject {
            put("destination", destination)
            if (bookUrl != null) put("bookUrl", bookUrl)
        }
        val result = session.callTool("navigate_app", args)
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        val data = result.data ?: throw AssertionError("navigate_app 缺少 data")
        assertEquals(1, data.w4bInt("schemaVersion"))
        val actionId = data.w4bStr("actionId")
        assertTrue("actionId 应带 nav- 前缀: $actionId", actionId?.startsWith("nav-") == true)
        assertEquals(destination, data.w4bStr("destination"))
        val status = data.w4bStr("status")
        assertTrue("status 非法: $status", status == "opened" || status == "accepted")
        if (status == "opened") {
            assertEquals(
                "opened 时 observedActivity 必须为目标页面",
                expectedActivity.name,
                data.w4bStr("observedActivity"),
            )
        }
        awaitUntil(
            10_000,
            "navigate_app($destination) 未观察到内部页面 ${expectedActivity.simpleName}",
        ) {
            LifecycleHelp.snapshot().topActivity == expectedActivity.name
        }
        afterObserved?.invoke()
        w4bFinishActivitiesOfClass(instrumentation, expectedActivity, keep = anchor)
        awaitUntil(10_000, "关闭 ${expectedActivity.simpleName} 后未回到锚点 AboutActivity") {
            w4bResumedActivities(instrumentation).any { it === anchor }
        }
        val resumed = w4bResumedActivities(instrumentation)
        assertTrue(
            "关闭目标页面后仍有其他 Activity 残留: ${resumed.map { it.javaClass.name }}",
            resumed.all { it === anchor },
        )
    }
}
