package io.legado.app.web.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServiceControlTest {

    private class FakeServiceBackend : McpServiceControlBackend {
        val running = linkedMapOf(
            McpAppService.WEB to false,
            McpAppService.MCP to false,
        )
        val calls = mutableListOf<String>()
        var flipOnStart = true
        var flipOnStop = true
        var flipOnRestart = true
        var startFailure: Exception? = null
        var stopFailure: Exception? = null
        var restartFailure: Exception? = null

        override fun isRunning(service: McpAppService): Boolean =
            running.getValue(service)

        override fun start(service: McpAppService) {
            calls += "start:${service.wire}"
            startFailure?.let { throw it }
            if (flipOnStart) running[service] = true
        }

        override fun stop(service: McpAppService) {
            calls += "stop:${service.wire}"
            stopFailure?.let { throw it }
            if (flipOnStop) running[service] = false
        }

        override fun restart(service: McpAppService) {
            calls += "restart:${service.wire}"
            restartFailure?.let { throw it }
            if (flipOnRestart) running[service] = true
        }
    }

    private class ServiceHarness(actionId: String = "fixed") {
        val backend = FakeServiceBackend()
        val scheduled = mutableListOf<Pair<Long, suspend () -> Unit>>()
        val controller = McpServiceController(
            backend = backend,
            launchOneShot = { delayMs, task -> scheduled += delayMs to task },
            observeTimeoutMs = 25L,
            pollIntervalMs = 5L,
        )
        val tools = McpControlTools(
            serviceController = controller,
            actionIdProvider = { actionId },
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private suspend fun McpControlTools.control(
        service: String,
        action: String,
    ) = controlAppServiceResult(buildJsonObject {
        put("service", service)
        put("action", action)
    })

    private fun JsonObject.primitive(key: String): JsonPrimitive =
        getValue(key).jsonPrimitive

    @Test
    fun startAndStopAreIdempotentAndReportObservedState() = runBlocking {
        val harness = ServiceHarness()
        val controller = harness.controller
        val web = McpAppService.WEB
        val mcp = McpAppService.MCP

        val startWeb = controller.control(web, McpServiceAction.START)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), startWeb)
        assertEquals(listOf("start:web"), harness.backend.calls)

        val startWebAgain = controller.control(web, McpServiceAction.START)
        assertEquals(McpServiceControlOutcome.Result("unchanged", true), startWebAgain)
        assertEquals(listOf("start:web"), harness.backend.calls)

        val stopWeb = controller.control(web, McpServiceAction.STOP)
        assertEquals(McpServiceControlOutcome.Result("accepted", false), stopWeb)
        assertEquals(listOf("start:web", "stop:web"), harness.backend.calls)

        val stopWebAgain = controller.control(web, McpServiceAction.STOP)
        assertEquals(McpServiceControlOutcome.Result("unchanged", false), stopWebAgain)
        assertEquals(listOf("start:web", "stop:web"), harness.backend.calls)

        val startMcp = controller.control(mcp, McpServiceAction.START)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), startMcp)
        assertEquals(listOf("start:web", "stop:web", "start:mcp"), harness.backend.calls)

        // mcp stop is deferred one-shot: response observes it still running.
        val stopMcp = controller.control(mcp, McpServiceAction.STOP)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), stopMcp)
        assertEquals(listOf("start:web", "stop:web", "start:mcp"), harness.backend.calls)
        assertEquals(1, harness.scheduled.size)
        val (delayMs, task) = harness.scheduled.single()
        assertTrue(delayMs in 0L..250L)
        task()
        assertEquals(
            listOf("start:web", "stop:web", "start:mcp", "stop:mcp"),
            harness.backend.calls,
        )
        assertEquals(false, harness.backend.running[mcp])

        val stopMcpAgain = controller.control(mcp, McpServiceAction.STOP)
        assertEquals(McpServiceControlOutcome.Result("unchanged", false), stopMcpAgain)
        assertEquals(1, harness.scheduled.size)
    }

    @Test
    fun mcpStopAndRestartAreDeferredOneShotWithin250ms() = runBlocking {
        val harness = ServiceHarness()
        val mcp = McpAppService.MCP
        harness.backend.running[mcp] = true

        val stop = harness.controller.control(mcp, McpServiceAction.STOP)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), stop)
        assertTrue(harness.backend.calls.isEmpty())
        assertEquals(1, harness.scheduled.size)
        val stopDelay = harness.scheduled[0].first
        assertTrue("stop delay=$stopDelay", stopDelay in 0L..250L)
        harness.scheduled[0].second()
        assertEquals(listOf("stop:mcp"), harness.backend.calls)
        assertFalse(harness.backend.running.getValue(mcp))

        harness.backend.running[mcp] = true
        val restart = harness.controller.control(mcp, McpServiceAction.RESTART)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), restart)
        assertEquals(listOf("stop:mcp"), harness.backend.calls)
        assertEquals(2, harness.scheduled.size)
        val restartDelay = harness.scheduled[1].first
        assertTrue("restart delay=$restartDelay", restartDelay in 0L..250L)
        harness.scheduled[1].second()
        assertEquals(listOf("stop:mcp", "restart:mcp"), harness.backend.calls)
        assertTrue(harness.backend.running.getValue(mcp))
    }

    @Test
    fun webRestartUsesDeferredRestartAndObservesStartup() = runBlocking {
        val harness = ServiceHarness()
        val web = McpAppService.WEB
        harness.backend.running[web] = true

        val restart = harness.controller.control(web, McpServiceAction.RESTART)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), restart)
        assertTrue(harness.backend.calls.isEmpty())
        assertEquals(1, harness.scheduled.size)
        assertTrue(harness.scheduled.single().first in 0L..250L)
        harness.scheduled.single().second()
        assertEquals(listOf("restart:web"), harness.backend.calls)
        assertTrue(harness.backend.running.getValue(web))

        // Production backend maps web restart to the existing stop+start pair
        // and mcp restart to McpService.restart.
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
            .readText()
        val webRestartBlock = source.substringAfter("McpAppService.WEB -> {")
            .substringBefore("}")
        assertTrue(webRestartBlock.contains("WebService.stop(appCtx)"))
        assertTrue(webRestartBlock.contains("WebService.start(appCtx)"))
        assertTrue(source.contains("McpService.restart(appCtx)"))
    }

    @Test
    fun restartOfStoppedServiceStartsIt() = runBlocking {
        val harness = ServiceHarness()
        val web = McpAppService.WEB
        val restart = harness.controller.control(web, McpServiceAction.RESTART)
        assertEquals(McpServiceControlOutcome.Result("accepted", true), restart)
        assertEquals(listOf("start:web"), harness.backend.calls)
        assertTrue(harness.scheduled.isEmpty())
        assertTrue(harness.backend.running.getValue(web))
    }

    @Test
    fun unobservedStartReportsAcceptedWithObservedFalse() = runBlocking {
        val harness = ServiceHarness()
        harness.backend.flipOnStart = false
        val result = harness.controller.control(McpAppService.WEB, McpServiceAction.START)
        assertEquals(McpServiceControlOutcome.Result("accepted", false), result)
        assertEquals(listOf("start:web"), harness.backend.calls)
    }

    @Test
    fun backgroundRestrictedFailureMapsToServiceUnavailable() = runBlocking {
        val harness = ServiceHarness()
        harness.backend.startFailure = IllegalStateException(
            "Not allowed to start service Intent: app is in background",
        )
        val result = harness.tools.control("web", "start")
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, result.codeName())
        assertTrue(result.isError == true)
        val data = result.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("BACKGROUND_RESTRICTED", data.primitive("reason").content)
        assertTrue(data.primitive("guidance").content.contains("前台"))
        assertEquals(listOf("start:web"), harness.backend.calls)

        val securityHarness = ServiceHarness()
        securityHarness.backend.startFailure = SecurityException("denied")
        val securityResult = securityHarness.tools.control("web", "start")
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, securityResult.codeName())
        assertEquals(
            "BACKGROUND_RESTRICTED",
            securityResult.dataJson().primitive("reason").content,
        )

        val otherHarness = ServiceHarness()
        otherHarness.backend.startFailure = RuntimeException("unexpected crash")
        val otherResult = otherHarness.tools.control("web", "start")
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, otherResult.codeName())
        assertEquals(
            "SERVICE_ACTION_FAILED",
            otherResult.dataJson().primitive("reason").content,
        )
    }

    @Test
    fun controlAppServiceToolValidatesFixedEnumsAndOutputSchema() = runBlocking {
        val harness = ServiceHarness()
        val result = harness.tools.control("web", "start")
        assertEquals("OK", result.codeName())
        assertFalse(result.isError == true)
        val data = result.dataJson()
        assertEquals(
            setOf(
                "schemaVersion",
                "actionId",
                "service",
                "action",
                "status",
                "observedRunning",
            ),
            data.keys,
        )
        assertEquals(1, data.primitive("schemaVersion").content.toInt())
        assertEquals("svc-fixed", data.primitive("actionId").content)
        assertEquals("web", data.primitive("service").content)
        assertEquals("start", data.primitive("action").content)
        assertEquals("accepted", data.primitive("status").content)
        assertTrue(data.primitive("observedRunning").boolean)

        val callsAfterValid = harness.backend.calls.toList()
        listOf("adb", "WEB", "web2").forEach { invalid ->
            val bad = harness.tools.control(invalid, "start")
            assertEquals(invalid, McpControlCodes.INVALID_REQUEST, bad.codeName())
            assertEquals(
                invalid,
                "invalid-service",
                bad.dataJson().primitive("reason").content,
            )
        }
        listOf("kill", "START", "restartt").forEach { invalid ->
            val bad = harness.tools.control("web", invalid)
            assertEquals(invalid, McpControlCodes.INVALID_REQUEST, bad.codeName())
            assertEquals(
                invalid,
                "invalid-action",
                bad.dataJson().primitive("reason").content,
            )
        }
        listOf("service" to "", "action" to "").forEach { (field, blank) ->
            val bad = if (field == "service") {
                harness.tools.control(blank, "start")
            } else {
                harness.tools.control("web", blank)
            }
            assertEquals(McpControlCodes.INVALID_REQUEST, bad.codeName())
            assertEquals("invalid-argument", bad.dataJson().primitive("reason").content)
        }
        val unknown = harness.tools.controlAppServiceResult(buildJsonObject {
            put("service", "web")
            put("action", "start")
            put("force", true)
        })
        assertEquals(McpControlCodes.INVALID_REQUEST, unknown.codeName())
        assertEquals("unknown-argument", unknown.dataJson().primitive("reason").content)
        val missing = harness.tools.controlAppServiceResult(buildJsonObject { })
        assertEquals(McpControlCodes.INVALID_REQUEST, missing.codeName())
        assertEquals("missing-argument", missing.dataJson().primitive("reason").content)
        assertEquals(callsAfterValid, harness.backend.calls.toList())

        val longIdHarness = ServiceHarness(actionId = "x".repeat(120))
        val longId = longIdHarness.tools.control("web", "start")
        assertEquals("OK", longId.codeName())
        val actionId = longId.dataJson().primitive("actionId").content
        assertTrue(actionId.startsWith("svc-"))
        assertTrue("actionId length=${actionId.length}", actionId.length <= 64)

        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
            .readText()
        assertTrue(source.contains("MCP_SERVICE_MAX_RESTART_DELAY_MS = 250L"))
        assertFalse(source.contains("AlarmManager"))
        assertFalse(source.contains("WorkManager"))
        assertFalse(source.contains("BroadcastReceiver"))
    }

    private fun projectFile(path: String): java.io.File {
        var root = java.io.File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = java.io.File(root, path)
            if (candidate.exists()) return candidate
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }
}
