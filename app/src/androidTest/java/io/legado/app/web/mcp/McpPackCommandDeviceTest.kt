package io.legado.app.web.mcp

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.help.pack.PackCommandGrantStore
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * 批九 W4-B G2 设备测试：`pack_call` 真实 MCP → PackCommandBridge → HostPackManager →
 * DefaultPackManager → worker 链（demo 包 + 真实授权 store），全部经真实生产 McpService
 * 的 loopback Streamable HTTP 端点。测试只清理/恢复本测试 fixture。
 */
@RunWith(AndroidJUnit4::class)
class McpPackCommandDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private val demoPackId = "mcp-control-demo"
    private val sourceToolsPackId = "demo-source-tools"

    private fun newToken(): String = "w4b-token-${UUID.randomUUID()}"

    // ------------------------------------------------------------------ a. 授权门 + 结果

    @Test(timeout = 240_000)
    fun packCallPermissionGateAndDeterministicCommandResults() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val guard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        try {
            guard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )

            // 授权前：get_mcp_permissions 列出全部 7 命令的 effect/requiredToolGrants/enabled=false
            val permissionsBefore = readPermissions(session)
            assertEquals(1, permissionsBefore.w4bInt("schemaVersion"))
            assertEquals(true, permissionsBefore.w4bBool("tokenRequired"))
            assertEquals(true, permissionsBefore.w4bBool("tokenConfigured"))
            assertEquals(true, permissionsBefore.w4bBool("newControlAvailable"))
            val legacyTools = (permissionsBefore.w4bArr("legacyWrites") ?: throw AssertionError("缺少 legacyWrites"))
                .mapNotNull { it as? JsonObject }
            assertEquals(
                setOf("save_source", "delete_sources", "set_cookie", "clear_cookies"),
                legacyTools.mapNotNull { it.w4bStr("tool") }.toSet(),
            )
            legacyTools.forEach { entry ->
                assertTrue(
                    "legacyWrites[${entry.w4bStr("tool")}].enabled 必须为布尔",
                    entry.w4bBool("enabled") != null,
                )
            }
            val commandsBefore = commandsByPack(permissionsBefore, demoPackId)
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
                commandsBefore.keys,
            )
            assertEquals("unknown", commandsBefore.getValue("source_echo").w4bStr("effect"))
            assertEquals("unknown", commandsBefore.getValue("internal_echo").w4bStr("effect"))
            assertEquals("unknown", commandsBefore.getValue("alias_read").w4bStr("effect"))
            assertEquals("write", commandsBefore.getValue("alias_write").w4bStr("effect"))
            assertEquals("unknown", commandsBefore.getValue("slow_bounded").w4bStr("effect"))
            assertEquals("unknown", commandsBefore.getValue("tts_say").w4bStr("effect"))
            assertEquals("unknown", commandsBefore.getValue("selfcheck").w4bStr("effect"))
            assertEquals(
                listOf("mcpctl_read"),
                commandsBefore.getValue("alias_read").w4bStringList("requiredToolGrants"),
            )
            assertEquals(
                listOf("mcpctl_write"),
                commandsBefore.getValue("alias_write").w4bStringList("requiredToolGrants"),
            )
            commandsBefore.values.forEach { entry ->
                assertEquals("授权前命令应默认拒绝: ${entry.w4bStr("command")}", false, entry.w4bBool("enabled"))
                assertNull(entry.w4bStr("reason"))
            }

            // 授权前 pack_call：PERMISSION_DENIED（PackResult 六键，含 manager requestId）
            val denied = packCall(session, "source_echo", "{\"keyword\":\"离线演示\",\"page\":2}")
            assertPackResultFailure(denied, "PERMISSION_DENIED")
            assertTrue("PERMISSION_DENIED data 应为 null", denied.dataElement is JsonNull)

            // 授权 source_echo 后返回 demo 真实确定性 JSON
            setCommandGrant(session, "source_echo", true)
            val sourceArg = "{\"keyword\":\"离线演示\",\"page\":2}"
            val source = packCall(session, "source_echo", sourceArg)
            val sourceData = assertPackOk(source)
            assertEquals(demoPackId, sourceData.w4bStr("packId"))
            assertEquals("source_echo", sourceData.w4bStr("command"))
            assertEquals(true, sourceData.w4bBool("sourceExported"))
            val parsedSourceArg = Json.parseToJsonElement(sourceArg)
            assertEquals(parsedSourceArg, sourceData["arg"])
            assertEquals("object", sourceData.w4bStr("argKind"))
            assertEquals("离线演示", sourceData.w4bStr("keyword"))
            assertEquals(2, sourceData.w4bInt("page"))
            val summary = sourceData.w4bStr("summary")
                ?: throw AssertionError("缺少 summary")
            assertTrue(summary.startsWith("$demoPackId/source_echo:"))
            assertEquals(
                parsedSourceArg,
                Json.parseToJsonElement(summary.removePrefix("$demoPackId/source_echo:")),
            )
            val route = sourceData.w4bStr("route") ?: throw AssertionError("缺少 route")
            assertTrue(route.startsWith("pack://$demoPackId/source_echo?arg="))
            val decodedRouteArg = URLDecoder.decode(route.substringAfter("?arg="), "UTF-8")
            assertEquals(parsedSourceArg, Json.parseToJsonElement(decodedRouteArg))

            // source=false 的内部声明命令同样可经 pack_call + 命令授权调用
            setCommandGrant(session, "internal_echo", true)
            val internalArg = "{\"n\":7}"
            val internal = packCall(session, "internal_echo", internalArg)
            val internalData = assertPackOk(internal)
            assertEquals(demoPackId, internalData.w4bStr("packId"))
            assertEquals("internal_echo", internalData.w4bStr("command"))
            assertEquals(false, internalData.w4bBool("sourceExported"))
            assertEquals(true, internalData.w4bBool("internalOnly"))
            assertEquals(Json.parseToJsonElement(internalArg), internalData["arg"])
            assertEquals("object", internalData.w4bStr("argKind"))

            // engineCall / Source 入口准入对照（生产 manager 同链）
            val packInfo = PackHost.manager.info(PackId.require(demoPackId))
                ?: throw AssertionError("导入后找不到 $demoPackId")
            val sourceCaller = PackCaller.Source("w4b-source-${UUID.randomUUID()}", "w4b-source")
            val sourceAllowed = runBlocking {
                PackHost.manager.invoke(
                    packInfo.ref.id,
                    "source_echo",
                    "{}",
                    sourceCaller,
                    timeoutMs = 8_000,
                )
            }
            assertFalse(
                "Source 入口应允许 source:true 命令: ${sourceAllowed.code} ${sourceAllowed.message}",
                sourceAllowed.isError,
            )
            val sourceAllowedData = Json.parseToJsonElement(sourceAllowed.dataJson ?: "null") as? JsonObject
            assertEquals("source_echo", sourceAllowedData?.w4bStr("command"))
            val sourceDenied = runBlocking {
                PackHost.manager.invoke(
                    packInfo.ref.id,
                    "internal_echo",
                    "{}",
                    sourceCaller,
                    timeoutMs = 8_000,
                )
            }
            assertTrue("Source 入口必须拒绝 source=false 命令", sourceDenied.isError)
            assertEquals("PERMISSION_DENIED", sourceDenied.code)

            // 严格参数白名单：未知键 / 非严格 JSON / 非法 timeoutMs → 新失败封套（无 requestId）
            val unknownField = session.callTool(
                "pack_call",
                buildJsonObject {
                    put("id", demoPackId)
                    put("command", "source_echo")
                    put("sourceKey", "forged")
                },
            )
            w4bAssertNewFailure(unknownField, "INVALID_REQUEST", "INVALID_REQUEST")
            assertEquals(
                setOf("code", "data", "message", "isError"),
                unknownField.envelope.keys,
            )
            assertFalse(unknownField.envelope.containsKey("requestId"))
            val bareIdentifier = packCall(session, "source_echo", "bare-identifier")
            w4bAssertNewFailure(bareIdentifier, "INVALID_REQUEST", "INVALID_REQUEST")
            val badJson = packCall(session, "source_echo", "{not-json")
            w4bAssertNewFailure(badJson, "INVALID_REQUEST", "INVALID_REQUEST")
            val zeroTimeout = packCall(session, "source_echo", "{}", timeoutMs = 0)
            w4bAssertNewFailure(zeroTimeout, "INVALID_REQUEST", "INVALID_REQUEST")
            val stringTimeout = session.callTool(
                "pack_call",
                buildJsonObject {
                    put("id", demoPackId)
                    put("command", "source_echo")
                    put("timeoutMs", "100")
                },
            )
            w4bAssertNewFailure(stringTimeout, "INVALID_REQUEST", "INVALID_REQUEST")

            // 声明外命令（manager 结果路径六键）/ 未安装包（准入前新失败封套）
            val unknownCommand = packCall(session, "not_a_command")
            assertPackResultFailure(unknownCommand, "COMMAND_NOT_FOUND")
            val unknownPack = session.callTool(
                "pack_call",
                buildJsonObject {
                    put("id", "w4b-missing-pack")
                    put("command", "source_echo")
                },
            )
            w4bAssertNewFailure(unknownPack, "PACK_NOT_FOUND", "PACK_NOT_FOUND")
            assertFalse(unknownPack.envelope.containsKey("requestId"))

            // 授权后 get_mcp_permissions 反映真实开关
            val permissionsAfter = readPermissions(session)
            val commandsAfter = commandsByPack(permissionsAfter, demoPackId)
            assertEquals(true, commandsAfter.getValue("source_echo").w4bBool("enabled"))
            assertEquals(true, commandsAfter.getValue("internal_echo").w4bBool("enabled"))
            assertEquals(false, commandsAfter.getValue("alias_write").w4bBool("enabled"))
            assertEquals(false, commandsAfter.getValue("selfcheck").w4bBool("enabled"))

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            guard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ b. 读写别名与撤销

    @Test(timeout = 240_000)
    fun packCallAliasReadWriteGrantsAndRevocation() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val guard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        try {
            guard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                // 导入 grant：读别名放行，写别名明确不授权
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )
            val info = PackHost.manager.info(PackId.require(demoPackId))
                ?: throw AssertionError("导入后找不到 $demoPackId")

            // pack_tool_permissions 真实读取：写工具默认未授权
            val toolPermsBefore = readToolPermissions(session)
            assertEquals(false, toolByName(toolPermsBefore, "mcpctl_write")?.w4bBool("writeEnabled"))
            assertEquals(false, toolByName(toolPermsBefore, "mcpctl_read")?.w4bBool("isWrite"))
            assertNull("读别名不应有 writeEnabled 字段", toolByName(toolPermsBefore, "mcpctl_read")?.get("writeEnabled"))

            // 读别名：命令授权 + 原导入 grant（mcpctl_read=true）即可
            setCommandGrant(session, "alias_read", true)
            val readArg = "{\"value\":\"r1\"}"
            val readData = assertPackOk(packCall(session, "alias_read", readArg))
            assertEquals("alias_read", readData.w4bStr("command"))
            assertEquals("mcpctl_read", readData.w4bStr("toolAlias"))
            assertEquals(false, readData.w4bBool("declaredWrite"))
            assertEquals("read-alias-ok", readData.w4bStr("result"))
            assertEquals(Json.parseToJsonElement(readArg), readData["arg"])

            // 写别名：只有命令授权、无动态写工具授权 → PERMISSION_DENIED
            setCommandGrant(session, "alias_write", true)
            val writeDenied = packCall(session, "alias_write", "{\"value\":\"w1\"}")
            assertPackResultFailure(writeDenied, "PERMISSION_DENIED")

            // 读别名不构成写授权：对非写工具 mcjctl_read 的写授权请求被拒（旧错误封套）
            val readToolAsWrite = session.callTool(
                "pack_set_write_tool",
                buildJsonObject {
                    put("id", demoPackId)
                    put("tool", "mcpctl_read")
                    put("enabled", true)
                },
            )
            assertLegacyError(readToolAsWrite, "INVALID_REQUEST")

            // 授权写别名（真实 store 持久化）
            setWriteTool(session, "mcpctl_write", true)
            val toolPermsAfterGrant = readToolPermissions(session)
            assertEquals(true, toolByName(toolPermsAfterGrant, "mcpctl_write")?.w4bBool("writeEnabled"))
            val writeArg = "{\"value\":\"w1\"}"
            val writeData = assertPackOk(packCall(session, "alias_write", writeArg))
            assertEquals("alias_write", writeData.w4bStr("command"))
            assertEquals("mcpctl_write", writeData.w4bStr("toolAlias"))
            assertEquals(true, writeData.w4bBool("declaredWrite"))
            assertEquals(false, writeData.w4bBool("persisted"))
            assertEquals("write-alias-ack", writeData.w4bStr("result"))
            assertEquals(Json.parseToJsonElement(writeArg), writeData["arg"])

            // 授权状态落盘：全新 store 实例重新加载仍可见
            val hostDir = File(PackHost.packsRoot, ".host")
            val freshCommandStore = PackCommandGrantStore(File(hostDir, "command-grants.json"))
            freshCommandStore.ensureLoaded()
            assertTrue(freshCommandStore.isCommandGrantedSnapshot(info.ref, info.manifest, "alias_write"))
            assertTrue(freshCommandStore.isCommandGrantedSnapshot(info.ref, info.manifest, "alias_read"))
            val freshToolStore = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
            freshToolStore.ensureLoaded()
            assertTrue(freshToolStore.isWriteToolEnabled(info.ref, info.manifest, "mcpctl_write"))

            // 撤销写工具授权：立即拒绝
            setWriteTool(session, "mcpctl_write", false)
            assertPackResultFailure(
                packCall(session, "alias_write", "{\"value\":\"w2\"}"),
                "PERMISSION_DENIED",
            )
            val freshToolStoreAfter = PackToolPermissionStore(File(hostDir, "tool-permissions.json"))
            freshToolStoreAfter.ensureLoaded()
            assertFalse(freshToolStoreAfter.isWriteToolEnabled(info.ref, info.manifest, "mcpctl_write"))
            assertEquals(false, toolByName(readToolPermissions(session), "mcpctl_write")?.w4bBool("writeEnabled"))

            // 再启用写工具，撤销命令授权：同样立即拒绝
            setWriteTool(session, "mcpctl_write", true)
            setCommandGrant(session, "alias_write", false)
            assertPackResultFailure(
                packCall(session, "alias_write", "{\"value\":\"w3\"}"),
                "PERMISSION_DENIED",
            )
            val freshCommandRevoked = PackCommandGrantStore(File(hostDir, "command-grants.json"))
            freshCommandRevoked.ensureLoaded()
            assertFalse(freshCommandRevoked.isCommandGrantedSnapshot(info.ref, info.manifest, "alias_write"))
            val writeEntry = commandsByPack(readPermissions(session), demoPackId).getValue("alias_write")
            assertEquals(false, writeEntry.w4bBool("enabled"))
            assertEquals("write", writeEntry.w4bStr("effect"))
            assertEquals(listOf("mcpctl_write"), writeEntry.w4bStringList("requiredToolGrants"))

            // 撤销读别名命令授权：读别名立即拒绝
            setCommandGrant(session, "alias_read", false)
            assertPackResultFailure(packCall(session, "alias_read", "{\"value\":\"r2\"}"), "PERMISSION_DENIED")

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            guard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ c. 超时 / 队列 / 取消

    @Test(timeout = 300_000)
    fun packCallTimeoutQueueRejectionAndWorkerRecovery() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val guard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        var sessionA: McpSession? = null
        var sessionB: McpSession? = null
        var sessionCancel: McpSession? = null
        try {
            guard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )
            setCommandGrant(session, "slow_bounded", true)
            setCommandGrant(session, "selfcheck", true)

            // 快命令基线
            val baselineSelfcheck = assertPackOk(packCall(session, "selfcheck"))
            assertEquals(true, baselineSelfcheck.w4bBool("ok"))
            assertEquals(3244, baselineSelfcheck.w4bObj("tts")?.w4bInt("bytes"))

            // 有限退出慢命令设小 timeoutMs → TIMEOUT（PackResult 六键），worker 协作退出后可继续
            val slowArg = "{\"durationMs\":2000,\"iterations\":2000000}"
            val timeoutResult = packCall(
                session,
                "slow_bounded",
                slowArg,
                timeoutMs = 200,
                readTimeoutMs = 20_000,
            )
            assertPackResultFailure(timeoutResult, "TIMEOUT")
            val afterTimeoutMetrics = awaitPackMetrics(session, 10_000, 50L) { metrics ->
                val worker = metrics.w4bObj("worker")
                worker?.w4bBool("running") == false &&
                    worker.w4bInt("queueDepth") == 0 &&
                    worker.w4bBool("quarantined") == false
            }
            assertTrue(
                "TIMEOUT 应计入 timeoutCount",
                (afterTimeoutMetrics.w4bObj("counters")?.w4bLong("timeoutCount") ?: 0L) >= 1L,
            )
            // TIMEOUT 是红牌：生产 applyFailureSideEffects() 对 TIMEOUT 调 markBroken → BROKEN；
            // BROKEN 与 ENABLED 一样放行调用以自愈（docs/pack-api.md:278,379），
            // 故 TIMEOUT 后只要求未进入 NEEDS_RESTART 且状态属于 ENABLED/BROKEN，
            // 不强制 ENABLED，也不把 BROKEN 当失败。
            val afterTimeoutInfo = packInfo(session)
            val afterTimeoutState = afterTimeoutInfo.w4bStr("state")
            assertNotNull("pack_info.state 必须存在", afterTimeoutState)
            assertNotEquals("NEEDS_RESTART", afterTimeoutState)
            assertTrue(
                "TIMEOUT 后包状态应为 ENABLED 或 BROKEN（实际 $afterTimeoutState）",
                afterTimeoutState == "ENABLED" || afterTimeoutState == "BROKEN",
            )
            val quickAfterTimeout = assertPackOk(packCall(session, "selfcheck"))
            assertEquals(true, quickAfterTimeout.w4bBool("ok"))
            // 成功调用走 deliver() → markHealthy() 自愈：BROKEN → ENABLED。
            assertEquals("ENABLED", packInfo(session).w4bStr("state"))

            // 排队：A 运行中、B 排队（队列容量 1）、C 队列满被拒；A/B 完成不污染结果
            // 并发调用各用独立 MCP 会话，避免单会话请求串行化掩盖真实队列行为。
            val clientForA = McpSession(harness.baseUrl, token).also { sessionA = it }
            clientForA.start(token)
            val resultA = AtomicReference<McpToolCall?>()
            val errorA = AtomicReference<Throwable?>()
            val threadA = Thread({
                try {
                    resultA.set(
                        packCall(clientForA, "slow_bounded", slowArg, timeoutMs = 10_000, readTimeoutMs = 25_000)
                    )
                } catch (t: Throwable) {
                    errorA.set(t)
                }
            }, "w4b-pack-call-A")
            threadA.start()
            try {
                awaitPackMetrics(session, 8_000, 25L) { metrics ->
                    metrics.w4bObj("worker")?.w4bBool("running") == true
                }
                val clientForB = McpSession(harness.baseUrl, token).also { sessionB = it }
                clientForB.start(token)
                val resultB = AtomicReference<McpToolCall?>()
                val errorB = AtomicReference<Throwable?>()
                val threadB = Thread({
                    try {
                        resultB.set(
                            packCall(clientForB, "slow_bounded", slowArg, timeoutMs = 10_000, readTimeoutMs = 25_000)
                        )
                    } catch (t: Throwable) {
                        errorB.set(t)
                    }
                }, "w4b-pack-call-B")
                threadB.start()
                try {
                    awaitPackMetrics(session, 5_000, 25L) { metrics ->
                        metrics.w4bObj("worker")?.w4bInt("queueDepth") == 1
                    }
                    val queueFull = packCall(session, "selfcheck", timeoutMs = 10_000)
                    assertPackResultFailure(queueFull, "INVALID_REQUEST")
                    assertTrue(
                        "队列满消息应说明 queue is full: ${queueFull.message}",
                        queueFull.message?.contains("queue is full") == true,
                    )
                    threadB.join(20_000)
                    assertFalse("排队调用线程 B 未退出", threadB.isAlive)
                    assertNull("B 调用异常: ${errorB.get()}", errorB.get())
                    val dataB = assertPackOk(resultB.get() ?: throw AssertionError("B 无结果"))
                    assertEquals("slow_bounded", dataB.w4bStr("command"))
                    assertEquals(true, dataB.w4bBool("bounded"))
                    threadA.join(20_000)
                    assertFalse("运行调用线程 A 未退出", threadA.isAlive)
                    assertNull("A 调用异常: ${errorA.get()}", errorA.get())
                    val dataA = assertPackOk(resultA.get() ?: throw AssertionError("A 无结果"))
                    assertEquals("slow_bounded", dataA.w4bStr("command"))
                    assertEquals(true, dataA.w4bBool("bounded"))
                    val afterQueueMetrics = awaitPackMetrics(session, 10_000, 50L) { metrics ->
                        val worker = metrics.w4bObj("worker")
                        worker?.w4bBool("running") == false && worker.w4bInt("queueDepth") == 0
                    }
                    assertTrue(
                        "队列满拒绝应计入 queueRejectedCount",
                        (afterQueueMetrics.w4bObj("counters")?.w4bLong("queueRejectedCount") ?: 0L) >= 1L,
                    )
                } finally {
                    runCatching { threadB.join(20_000) }
                }
            } finally {
                runCatching { threadA.join(20_000) }
                assertFalse("运行调用线程 A 未退出", threadA.isAlive)
            }

            // 撤销命令授权：在途调用被协作取消（CANCELLED），worker 不隔离，其他命令不受影响
            val clientForCancel = McpSession(harness.baseUrl, token).also { sessionCancel = it }
            clientForCancel.start(token)
            val cancelResult = AtomicReference<McpToolCall?>()
            val cancelError = AtomicReference<Throwable?>()
            val cancelThread = Thread({
                try {
                    cancelResult.set(
                        packCall(clientForCancel, "slow_bounded", slowArg, timeoutMs = 10_000, readTimeoutMs = 25_000)
                    )
                } catch (t: Throwable) {
                    cancelError.set(t)
                }
            }, "w4b-pack-call-cancel")
            cancelThread.start()
            try {
                awaitPackMetrics(session, 8_000, 25L) { metrics ->
                    metrics.w4bObj("worker")?.w4bBool("running") == true
                }
                setCommandGrant(session, "slow_bounded", false)
                cancelThread.join(20_000)
                assertFalse("撤销后运行中的调用线程未退出", cancelThread.isAlive)
                assertNull("取消调用异常: ${cancelError.get()}", cancelError.get())
                assertPackResultFailure(
                    cancelResult.get() ?: throw AssertionError("取消调用无结果"),
                    "CANCELLED",
                )
                val afterCancelMetrics = awaitPackMetrics(session, 10_000, 50L) { metrics ->
                    val worker = metrics.w4bObj("worker")
                    worker?.w4bBool("running") == false &&
                        worker.w4bBool("quarantined") == false &&
                        worker.w4bInt("queueDepth") == 0
                }
                assertTrue(afterCancelMetrics.w4bObj("worker")?.w4bBool("quarantined") == false)
                // 撤销后立即拒绝；未撤销的快命令仍成功（worker 未永久占用）
                assertPackResultFailure(packCall(session, "slow_bounded"), "PERMISSION_DENIED")
                val quickAfterCancel = assertPackOk(packCall(session, "selfcheck"))
                assertEquals(true, quickAfterCancel.w4bBool("ok"))
                assertEquals("ENABLED", packInfo(session).w4bStr("state"))
            } finally {
                runCatching { cancelThread.join(20_000) }
            }

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            runCatching { sessionA?.deleteSession(token) }
            runCatching { sessionB?.deleteSession(token) }
            runCatching { sessionCancel?.deleteSession(token) }
            guard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ d. 生命周期与持久

    @Test(timeout = 300_000)
    fun packCallLifecycleDisableEnableUpgradeUninstallAndPersistence() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val guard = PackFixtureGuard(context, demoPackId)
        var client: McpSession? = null
        try {
            guard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            val firstImport = w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )
            setCommandGrant(session, "source_echo", true)
            assertPackOk(packCall(session, "source_echo", "{}"))

            // 停用：PACK_DISABLED；停用/启用撤销命令授权
            val disable = session.callTool(
                "pack_set_enabled",
                buildJsonObject {
                    put("id", demoPackId)
                    put("enabled", false)
                },
            )
            disable.assertEnvelopeConsistent()
            assertEquals("OK", disable.code)
            assertEquals(false, disable.data?.w4bBool("enabled"))
            assertEquals("DISABLED", disable.data?.w4bStr("state"))
            assertPackResultFailure(packCall(session, "source_echo", "{}"), "PACK_DISABLED")
            assertEquals(
                false,
                commandsByPack(readPermissions(session), demoPackId).getValue("source_echo").w4bBool("enabled"),
            )
            val enable = session.callTool(
                "pack_set_enabled",
                buildJsonObject {
                    put("id", demoPackId)
                    put("enabled", true)
                },
            )
            enable.assertEnvelopeConsistent()
            assertEquals("OK", enable.code)
            assertEquals(true, enable.data?.w4bBool("enabled"))
            assertEquals("ENABLED", enable.data?.w4bStr("state"))
            // 启停后旧命令授权已撤销
            assertPackResultFailure(packCall(session, "source_echo", "{}"), "PERMISSION_DENIED")
            setCommandGrant(session, "source_echo", true)
            assertPackOk(packCall(session, "source_echo", "{}"))

            // 升级（同 zip 再 commit，显式 confirmUpgrade）：命令授权撤销、新 ref 绑定后可重新授权
            val oldInfo = PackHost.manager.info(PackId.require(demoPackId))
                ?: throw AssertionError("升级前找不到 $demoPackId")
            val oldRef = oldInfo.ref
            val oldManifest = oldInfo.manifest
            val upgrade = w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )
            val newInfo = PackHost.manager.info(PackId.require(demoPackId))
                ?: throw AssertionError("升级后找不到 $demoPackId")
            assertTrue(
                "升级应推进安装 epoch（old=${oldRef.epoch} new=${newInfo.ref.epoch}）",
                newInfo.ref.epoch > oldRef.epoch,
            )
            assertEquals(upgrade.contentSha256, newInfo.ref.revision.value)
            assertPackResultFailure(packCall(session, "source_echo", "{}"), "PERMISSION_DENIED")
            // 旧 ref 的入口准入拒绝（生产 manager 真实 stale-ref 检查；MCP wire 无 ref 入参）
            val staleInvocation = PackInvocation(
                expectedRef = oldRef,
                entry = PackEntryPoint.McpCommand("source_echo"),
                argJson = "{}",
                caller = PackCaller.Mcp("w4b-stale-client"),
                timeoutMs = 5_000,
            )
            val runtime = PackHost.manager as? PackRuntimeInvoker
                ?: throw AssertionError("生产 manager 必须实现 PackRuntimeInvoker")
            val stale = runBlocking {
                runtime.invokeRuntime(
                    PackRuntimeInvocation(staleInvocation, PackRuntimeNetwork.Direct)
                )
            }
            assertTrue("旧 ref 必须被拒绝", stale.isError)
            assertEquals("INVALID_REQUEST", stale.code)
            assertTrue(PackHost.manager.info(PackId.require(demoPackId))!!.ref == newInfo.ref)
            setCommandGrant(session, "source_echo", true)
            assertPackOk(packCall(session, "source_echo", "{}"))
            val permAfterUpgrade = commandsByPack(readPermissions(session), demoPackId).getValue("source_echo")
            assertEquals(true, permAfterUpgrade.w4bBool("enabled"))
            assertEquals(
                newInfo.ref.epoch.toString(),
                permAfterUpgrade.w4bObj("pack")?.w4bScalar("epoch"),
            )
            assertEquals(
                newInfo.ref.revision.value,
                permAfterUpgrade.w4bObj("pack")?.w4bStr("revision"),
            )

            // 声明外命令 / 非法命令名
            assertPackResultFailure(packCall(session, "no_such_command"), "COMMAND_NOT_FOUND")
            w4bAssertNewFailure(
                packCall(session, "bad command"),
                "INVALID_REQUEST",
                "INVALID_REQUEST",
            )

            // 授权持久性：全新 store 实例从磁盘加载（等价重启后重新加载）
            val hostDir = File(PackHost.packsRoot, ".host")
            val freshGranted = PackCommandGrantStore(File(hostDir, "command-grants.json"))
            freshGranted.ensureLoaded()
            assertTrue(
                freshGranted.isCommandGrantedSnapshot(
                    newInfo.ref,
                    newInfo.manifest,
                    "source_echo",
                ),
            )
            assertFalse(
                "旧 ref 的授权不得被新安装继承",
                freshGranted.isCommandGrantedSnapshot(
                    oldRef,
                    oldManifest,
                    "source_echo",
                ),
            )
            setCommandGrant(session, "source_echo", false)
            val freshRevoked = PackCommandGrantStore(File(hostDir, "command-grants.json"))
            freshRevoked.ensureLoaded()
            assertFalse(
                freshRevoked.isCommandGrantedSnapshot(
                    newInfo.ref,
                    newInfo.manifest,
                    "source_echo",
                ),
            )

            // 卸载：pack_call 准入前 PACK_NOT_FOUND（新失败封套、无 requestId），目录清理
            val uninstall = session.callTool("pack_uninstall", buildJsonObject { put("id", demoPackId) })
            uninstall.assertEnvelopeConsistent()
            assertEquals("OK", uninstall.code)
            assertEquals(demoPackId, uninstall.data?.w4bStr("packId"))
            assertEquals(true, uninstall.data?.w4bBool("clean"))
            assertEquals(emptyList<String>(), uninstall.data?.w4bStringList("residualPaths"))
            assertEquals(false, uninstall.data?.w4bBool("needsRestart"))
            assertEquals(false, uninstall.data?.w4bBool("loadedCodeStillResident"))
            val callAfterUninstall = packCall(session, "source_echo", "{}")
            w4bAssertNewFailure(callAfterUninstall, "PACK_NOT_FOUND", "PACK_NOT_FOUND")
            assertFalse(callAfterUninstall.envelope.containsKey("requestId"))
            val infoAfterUninstall = session.callTool("pack_info", buildJsonObject { put("id", demoPackId) })
            assertEquals("PACK_NOT_FOUND", infoAfterUninstall.code)
            assertTrue(infoAfterUninstall.isError)
            val permAfterUninstall = session.callTool(
                "get_mcp_permissions",
                buildJsonObject { put("id", demoPackId) },
            )
            w4bAssertNewFailure(permAfterUninstall, "PACK_NOT_FOUND", "PACK_NOT_FOUND")
            val listAfterUninstall = session.callTool("pack_list")
            listAfterUninstall.assertEnvelopeConsistent()
            assertEquals("OK", listAfterUninstall.code)
            val remaining = (listAfterUninstall.data?.w4bArr("packs") ?: kotlinx.serialization.json.JsonArray(emptyList()))
                .mapNotNull { it as? JsonObject }
                .mapNotNull { it.w4bStr("id") }
            assertFalse("卸载后 pack_list 不应包含 $demoPackId", remaining.contains(demoPackId))
            assertFalse(File(PackHost.packsRoot, demoPackId).exists())

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            guard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ e. 包间隔离

    @Test(timeout = 300_000)
    fun packCallIsolationAcrossDemoPacks() {
        val token = newToken()
        val harness = McpServiceHarness(instrumentation, context)
        val controlGuard = PackFixtureGuard(context, demoPackId)
        val sourceGuard = PackFixtureGuard(context, sourceToolsPackId)
        var client: McpSession? = null
        try {
            controlGuard.captureBeforeImport()
            sourceGuard.captureBeforeImport()
            harness.start(token, required = true)
            val session = McpSession(harness.baseUrl, token).also { client = it }
            session.start(token)
            w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$demoPackId/$demoPackId.zip",
                fileName = "$demoPackId.zip",
                toolPermissions = mapOf("mcpctl_read" to true, "mcpctl_write" to false),
            )
            w4bImportPackViaMcp(
                session = session,
                instrumentation = instrumentation,
                assetPath = "$sourceToolsPackId/$sourceToolsPackId.zip",
                fileName = "$sourceToolsPackId.zip",
            )

            // 授权仅对 demo-control 生效，不串到 demo-source-tools
            setCommandGrant(session, "source_echo", true)
            val controlData = assertPackOk(packCall(session, "source_echo", "{\"keyword\":\"隔离\"}"))
            assertEquals(demoPackId, controlData.w4bStr("packId"))
            assertEquals("source_echo", controlData.w4bStr("command"))
            val otherDenied = packCall(session, "search", "{\"keyword\":\"离线\"}", packId = sourceToolsPackId)
            assertPackResultFailure(otherDenied, "PERMISSION_DENIED")

            // 授权 demo-source-tools 的 search，返回其自身确定性结果，不串包/不串代理
            setCommandGrant(
                session,
                "search",
                true,
                packId = sourceToolsPackId,
            )
            val searchArg = "{\"keyword\":\"离线\",\"page\":1}"
            val searchData = assertPackOk(
                packCall(session, "search", searchArg, packId = sourceToolsPackId)
            )
            assertEquals("离线", searchData.w4bStr("keyword"))
            assertEquals(1, searchData.w4bInt("page"))
            assertTrue((searchData.w4bInt("total") ?: 0) >= 1)
            val books = searchData.w4bArr("books") ?: throw AssertionError("search 缺少 books")
            val bookNames = books.mapNotNull { (it as? JsonObject)?.w4bStr("name") }
            assertTrue("search 应返回 demo-source-tools 自己的离线书目: $bookNames", bookNames.any { it.contains("离线山海志") })
            assertTrue("search 结果不得含 demo-control 的字段", searchData.w4bStr("packId") == null)
            assertFalse(searchData.containsKey("command"))
            assertFalse(searchData.containsKey("sourceExported"))

            // 控制包结果仍独立
            val controlAgain = assertPackOk(packCall(session, "source_echo", "{\"keyword\":\"隔离2\"}"))
            assertEquals(demoPackId, controlAgain.w4bStr("packId"))
            assertEquals("source_echo", controlAgain.w4bStr("command"))
            assertEquals("隔离2", controlAgain.w4bStr("keyword"))

            // get_mcp_permissions 两个包各自独立列出与授权状态
            val allPermissions = readPermissions(session, id = null)
            val controlCommands = commandsByPack(allPermissions, demoPackId)
            val sourceCommands = commandsByPack(allPermissions, sourceToolsPackId)
            assertEquals(7, controlCommands.size)
            assertEquals(8, sourceCommands.size)
            assertEquals(true, controlCommands.getValue("source_echo").w4bBool("enabled"))
            assertEquals(false, controlCommands.getValue("internal_echo").w4bBool("enabled"))
            assertEquals(true, sourceCommands.getValue("search").w4bBool("enabled"))
            assertEquals(false, sourceCommands.getValue("book").w4bBool("enabled"))
            sourceCommands.values.forEach { entry ->
                assertEquals("unknown", entry.w4bStr("effect"))
                assertEquals(emptyList<String>(), entry.w4bStringList("requiredToolGrants"))
            }
            val controlPackRef = controlCommands.getValue("source_echo").w4bObj("pack")!!
            val sourcePackRef = sourceCommands.getValue("search").w4bObj("pack")!!
            assertEquals(demoPackId, controlPackRef.w4bStr("id"))
            assertEquals(sourceToolsPackId, sourcePackRef.w4bStr("id"))
            assertFalse(controlPackRef.w4bStr("revision") == sourcePackRef.w4bStr("revision") &&
                controlPackRef.w4bScalar("epoch") == sourcePackRef.w4bScalar("epoch"))

            // Source 入口：demo-source-tools 的 search 是 source:true，直接 Source 调用成功且不依赖命令授权
            val sourceToolsInfo = PackHost.manager.info(PackId.require(sourceToolsPackId))
                ?: throw AssertionError("导入后找不到 $sourceToolsPackId")
            val sourceResult = runBlocking {
                PackHost.manager.invoke(
                    sourceToolsInfo.ref.id,
                    "search",
                    searchArg,
                    PackCaller.Source("w4b-source-${UUID.randomUUID()}", "w4b-source"),
                    timeoutMs = 8_000,
                )
            }
            assertFalse(
                "Source 入口调用 demo-source-tools/search 失败: ${sourceResult.code} ${sourceResult.message}",
                sourceResult.isError,
            )
            val sourceData = Json.parseToJsonElement(sourceResult.dataJson ?: "null") as? JsonObject
            assertEquals("离线", sourceData?.w4bStr("keyword"))

            // 代理/调用方/路径等字段一律拒绝：pack_call 只能走 Direct 链路
            val forbiddenFields = listOf(
                "sourceKey",
                "url",
                "proxy",
                "network",
                "caller",
                "component",
                "path",
                "isWrite",
                "readOnly",
            )
            for (field in forbiddenFields) {
                val args = buildJsonObject {
                    put("id", demoPackId)
                    put("command", "source_echo")
                    put("argJson", "{}")
                    when (field) {
                        "isWrite", "readOnly" -> put(field, true)
                        else -> put(field, "w4b-forged")
                    }
                }
                val rejected = session.callTool("pack_call", args)
                w4bAssertNewFailure(rejected, "INVALID_REQUEST", "INVALID_REQUEST")
            }

            assertTrue(session.deleteSession(token).status in 200..299)
            client = null
        } finally {
            runCatching { client?.deleteSession(token) }
            sourceGuard.cleanup()
            controlGuard.cleanup()
            harness.close()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun packCall(
        session: McpSession,
        command: String,
        argJson: String? = null,
        timeoutMs: Int? = null,
        packId: String = demoPackId,
        readTimeoutMs: Int = 40_000,
    ): McpToolCall {
        val args = buildJsonObject {
            put("id", packId)
            put("command", command)
            if (argJson != null) put("argJson", argJson)
            if (timeoutMs != null) put("timeoutMs", timeoutMs)
        }
        return session.callTool("pack_call", args, readTimeoutMs = readTimeoutMs)
    }

    private fun assertPackOk(result: McpToolCall): JsonObject {
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        assertFalse(result.isError)
        val envelope = result.envelope
        assertEquals(
            "PackResult 必须为六键",
            setOf("code", "data", "message", "isError", "requestId", "elapsedMs"),
            envelope.keys,
        )
        assertTrue("requestId 必须非空", !envelope.w4bStr("requestId").isNullOrBlank())
        assertTrue("elapsedMs 必须 >= 0", (envelope.w4bLong("elapsedMs") ?: -1L) >= 0L)
        return result.data ?: throw AssertionError("pack_call 成功结果 data 应为对象: ${result.envelope}")
    }

    private fun assertPackResultFailure(result: McpToolCall, expectedCode: String) {
        result.assertEnvelopeConsistent()
        assertTrue("isError 必须为 true", result.isError)
        assertEquals(expectedCode, result.code)
        val envelope = result.envelope
        assertEquals(
            "包层失败保持 PackResult 六键（含 manager requestId）",
            setOf("code", "data", "message", "isError", "requestId", "elapsedMs"),
            envelope.keys,
        )
        assertTrue("requestId 必须非空", !envelope.w4bStr("requestId").isNullOrBlank())
        assertTrue("elapsedMs 必须 >= 0", (envelope.w4bLong("elapsedMs") ?: -1L) >= 0L)
        assertTrue("message 必须非空", !envelope.w4bStr("message").isNullOrBlank())
    }

    private fun assertLegacyError(result: McpToolCall, expectedCode: String) {
        result.assertEnvelopeConsistent()
        assertTrue(result.isError)
        assertEquals(expectedCode, result.code)
        assertTrue(!result.message.isNullOrBlank())
        assertTrue("旧工具错误 data 为 null", result.dataElement is JsonNull)
    }

    private fun setCommandGrant(
        session: McpSession,
        command: String,
        enabled: Boolean,
        packId: String = demoPackId,
    ) {
        val result = session.callTool(
            "set_mcp_tool_enabled",
            buildJsonObject {
                put("scope", "pack_command")
                put("id", packId)
                put("command", command)
                put("enabled", enabled)
            },
        )
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        val data = result.data ?: throw AssertionError("set_mcp_tool_enabled 缺少 data")
        assertEquals(1, data.w4bInt("schemaVersion"))
        assertEquals("pack_command", data.w4bStr("scope"))
        assertTrue(data.w4bIsNull("tool"))
        assertEquals(packId, data.w4bObj("pack")?.w4bStr("id"))
        assertEquals(command, data.w4bStr("command"))
        assertEquals(enabled, data.w4bBool("enabled"))
    }

    private fun setWriteTool(session: McpSession, tool: String, enabled: Boolean) {
        val result = session.callTool(
            "pack_set_write_tool",
            buildJsonObject {
                put("id", demoPackId)
                put("tool", tool)
                put("enabled", enabled)
            },
        )
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        val data = result.data ?: throw AssertionError("pack_set_write_tool 缺少 data")
        assertEquals(demoPackId, data.w4bStr("packId"))
        assertEquals(tool, data.w4bStr("tool"))
        assertEquals(enabled, data.w4bBool("enabled"))
    }

    private fun readPermissions(session: McpSession, id: String? = demoPackId): JsonObject {
        val args = buildJsonObject { if (id != null) put("id", id) }
        val result = session.callTool("get_mcp_permissions", args)
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        return result.data ?: throw AssertionError("get_mcp_permissions 缺少 data")
    }

    private fun commandsByPack(permissions: JsonObject, packId: String): Map<String, JsonObject> =
        (permissions.w4bArr("packCommands") ?: kotlinx.serialization.json.JsonArray(emptyList()))
            .mapNotNull { it as? JsonObject }
            .filter { it.w4bObj("pack")?.w4bStr("id") == packId }
            .associateBy { it.w4bStr("command") ?: "" }

    private fun readToolPermissions(session: McpSession): JsonObject {
        val result = session.callTool("pack_tool_permissions", buildJsonObject { put("id", demoPackId) })
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        return result.data ?: throw AssertionError("pack_tool_permissions 缺少 data")
    }

    private fun toolByName(toolPermissions: JsonObject, name: String): JsonObject? =
        (toolPermissions.w4bArr("tools") ?: kotlinx.serialization.json.JsonArray(emptyList()))
            .mapNotNull { it as? JsonObject }
            .firstOrNull { it.w4bStr("name") == name }

    private fun packInfo(session: McpSession): JsonObject {
        val result = session.callTool("pack_info", buildJsonObject { put("id", demoPackId) })
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        return result.data ?: throw AssertionError("pack_info 缺少 data")
    }

    private fun packMetrics(session: McpSession, packId: String = demoPackId): JsonObject {
        val result = session.callTool("pack_metrics", buildJsonObject { put("id", packId) })
        result.assertEnvelopeConsistent()
        assertEquals("OK", result.code)
        return result.data ?: throw AssertionError("pack_metrics 缺少 data")
    }

    private fun awaitPackMetrics(
        session: McpSession,
        timeoutMs: Long,
        intervalMs: Long = 50L,
        predicate: (JsonObject) -> Boolean,
    ): JsonObject = awaitValue(timeoutMs, "等待 pack_metrics 状态", intervalMs) {
        val metrics = packMetrics(session)
        if (predicate(metrics)) metrics else null
    }
}
