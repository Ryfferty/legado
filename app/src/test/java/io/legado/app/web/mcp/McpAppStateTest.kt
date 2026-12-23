package io.legado.app.web.mcp

import android.app.Activity
import io.legado.app.base.BaseService
import io.legado.app.help.LifecycleActivitySnapshot
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.LifecycleServiceSnapshot
import io.legado.app.help.LifecycleSnapshot
import io.legado.app.help.pack.FakePackHostEnvironment
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostPackManager
import io.legado.app.help.pack.NativePolicyHarness
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackId
import io.legado.pack.registry.PackRegistry
import org.mockito.Mockito.mock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class McpAppStateTest {

    private fun source(
        lifecycle: LifecycleSnapshot = LifecycleSnapshot(
            foreground = true,
            topActivity = "io.legado.app.ui.main.MainActivity",
            activities = listOf(
                LifecycleActivitySnapshot("io.legado.app.ui.main.MainActivity", "resumed"),
                LifecycleActivitySnapshot("io.legado.app.ui.about.AboutFragment", "stopped"),
            ),
            services = listOf(
                LifecycleServiceSnapshot("io.legado.app.service.McpService", true),
            ),
            activitiesTruncated = false,
            servicesTruncated = false,
        ),
        tasks: McpTaskSnapshot = McpTaskSnapshot(
            tasks = listOf(McpTaskItem("source_check", "42", "running")),
            limitations = emptyList(),
        ),
        counts: McpPackCounts? = null,
        auth: McpAuthState = McpAuthState(tokenRequired = true, tokenConfigured = false),
        appInfo: McpAppInfo = McpAppInfo(
            applicationId = "io.legado.ryz",
            versionName = "3.1.0",
            versionCode = 12345L,
            targetSdk = 36,
        ),
        clock: () -> Long = { 1_700_000_000_000L },
    ): McpDiagnosticsSource = McpDiagnosticsSource(
        processEpoch = "epoch-app-state",
        wallClock = clock,
        appInfoProvider = { appInfo },
        lifecycleProvider = { lifecycle },
        taskProvider = { tasks },
        packCountsProvider = { counts },
        authProvider = { auth },
    )

    @Test
    fun appStateReportsPureValuesAndUnresolvedPackCountsAsNull() = runBlocking {
        val result = McpDiagnosticsTools(source()).getAppState()
        assertEquals("OK", result.structuredContent!!["code"]!!.jsonPrimitive.content)
        assertFalse(result.isError == true)
        val data = result.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(1_700_000_000_000L, data["capturedAtEpochMs"]!!.jsonPrimitive.long)
        assertEquals("epoch-app-state", data["processEpoch"]!!.jsonPrimitive.content)

        val app = data["app"]!!.jsonObject
        assertEquals("io.legado.ryz", app["applicationId"]!!.jsonPrimitive.content)
        assertEquals("3.1.0", app["versionName"]!!.jsonPrimitive.content)
        assertEquals(12345L, app["versionCode"]!!.jsonPrimitive.long)
        assertEquals(36, app["targetSdk"]!!.jsonPrimitive.content.toInt())

        val lifecycle = data["lifecycle"]!!.jsonObject
        assertTrue(lifecycle["foreground"]!!.jsonPrimitive.boolean)
        assertEquals(
            "io.legado.app.ui.main.MainActivity",
            lifecycle["topActivity"]!!.jsonPrimitive.content,
        )
        val activities = lifecycle["activities"]!!.jsonArray
        assertEquals(2, activities.size)
        assertEquals("resumed", activities[0].jsonObject["state"]!!.jsonPrimitive.content)
        assertEquals("stopped", activities[1].jsonObject["state"]!!.jsonPrimitive.content)
        val services = lifecycle["services"]!!.jsonArray
        assertEquals(1, services.size)
        assertTrue(services[0].jsonObject["running"]!!.jsonPrimitive.boolean)
        val tasks = lifecycle["tasks"]!!.jsonArray
        assertEquals(1, tasks.size)
        assertEquals("source_check", tasks[0].jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("42", tasks[0].jsonObject["id"]!!.jsonPrimitive.content)

        val packs = data["packs"]!!.jsonObject
        assertTrue(packs["installedCount"] is JsonNull)
        assertTrue(packs["enabledCount"] is JsonNull)
        assertTrue(packs["loadedCount"] is JsonNull)

        val auth = data["auth"]!!.jsonObject
        assertTrue(auth["tokenRequired"]!!.jsonPrimitive.boolean)
        assertFalse(auth["tokenConfigured"]!!.jsonPrimitive.boolean)
        assertFalse(auth["newControlAvailable"]!!.jsonPrimitive.boolean)

        val limitations = data["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(limitations.any { it.contains("包管理器未解析") })
    }

    @Test
    fun appStateUsesResolvedPackCountsAndCapsListsWithLimitations() {
        val manyActivities = (0 until 140).map {
            LifecycleActivitySnapshot("io.legado.app.Activity$it", "created")
        }
        val manyServices = (0 until 70).map {
            LifecycleServiceSnapshot("io.legado.app.Service$it", true)
        }
        val manyTasks = (0 until 140).map {
            McpTaskItem("download", "dl-$it", "queued")
        }
        val state = source(
            lifecycle = LifecycleSnapshot(
                foreground = false,
                topActivity = null,
                activities = manyActivities,
                services = manyServices,
                activitiesTruncated = false,
                servicesTruncated = false,
            ),
            tasks = McpTaskSnapshot(manyTasks, emptyList()),
            counts = McpPackCounts(installed = 3, enabled = 2, loaded = 1),
            auth = McpAuthState(tokenRequired = true, tokenConfigured = true),
        )
        val outcome = state.appState()
        val data = when (outcome) {
            is McpResult.Ok -> outcome.value
            is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
        }
        val packs = data["packs"]!!.jsonObject
        assertEquals(3, packs["installedCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, packs["enabledCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, packs["loadedCount"]!!.jsonPrimitive.content.toInt())
        val auth = data["auth"]!!.jsonObject
        assertTrue(auth["newControlAvailable"]!!.jsonPrimitive.boolean)

        val lifecycle = data["lifecycle"]!!.jsonObject
        assertEquals(128, lifecycle["activities"]!!.jsonArray.size)
        assertEquals(64, lifecycle["services"]!!.jsonArray.size)
        assertEquals(128, lifecycle["tasks"]!!.jsonArray.size)
        val limitations = data["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(limitations.contains("activities truncated to 128"))
        assertTrue(limitations.contains("services truncated to 64"))
        assertTrue(limitations.contains("tasks truncated to 128"))
        assertFalse(limitations.any { it.contains("包管理器未解析") })
    }

    @Test
    fun appStateCallsEachProviderOncePerSnapshotAndSurvivesTaskFailure() {
        val calls = AtomicInteger(0)
        val state = McpDiagnosticsSource(
            processEpoch = "epoch-once",
            wallClock = { 55L },
            appInfoProvider = {
                calls.incrementAndGet()
                McpAppInfo("io.legado.ryz", "3.1.0", 1L, 36)
            },
            lifecycleProvider = {
                calls.incrementAndGet()
                LifecycleSnapshot(false, null, emptyList(), emptyList(), false, false)
            },
            taskProvider = { throw IllegalStateException("task source down") },
            packCountsProvider = {
                calls.incrementAndGet()
                null
            },
            authProvider = {
                calls.incrementAndGet()
                McpAuthState(false, false)
            },
        )
        val outcome = state.appState()
        assertEquals(4, calls.get())
        val data = when (outcome) {
            is McpResult.Ok -> outcome.value
            is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
        }
        val limitations = data["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(limitations.any { it.contains("任务快照不可用") })
        assertEquals(0, data["lifecycle"]!!.jsonObject["tasks"]!!.jsonArray.size)
        assertTrue(data["lifecycle"]!!.jsonObject["topActivity"] is JsonNull)
    }

    @Test
    fun appStateInvalidArgumentsReturnSchemaFailureWithoutCallingProviders() = runBlocking {
        val calls = AtomicInteger(0)
        val tools = McpDiagnosticsTools(
            McpDiagnosticsSource(
                appInfoProvider = {
                    calls.incrementAndGet()
                    McpAppInfo("io.legado.ryz", "3.1.0", 1L, 36)
                },
            ),
        )
        val result = tools.getAppState(JsonObject(mapOf("extra" to kotlinx.serialization.json.JsonPrimitive(1))))
        assertEquals("INVALID_REQUEST", result.structuredContent!!["code"]!!.jsonPrimitive.content)
        assertTrue(result.isError == true)
        val data = result.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
        assertTrue(data["guidance"] is JsonNull)
        assertEquals(0, calls.get())
    }

    @Test
    fun lifecycleHelpSnapshotTracksActivitiesAndServicesAsPureValues() {
        val activity = mock(Activity::class.java)
        val service = mock(BaseService::class.java)
        try {
            LifecycleHelp.onActivityCreated(activity, null)
            LifecycleHelp.onActivityStarted(activity)
            LifecycleHelp.onActivityResumed(activity)
            LifecycleHelp.onServiceCreate(service)

            val resumed = LifecycleHelp.snapshot()
            assertTrue(resumed.foreground)
            assertEquals(activity.javaClass.name.take(256), resumed.topActivity)
            assertEquals(1, resumed.activities.size)
            assertEquals("resumed", resumed.activities[0].state)
            assertEquals(activity.javaClass.name.take(256), resumed.activities[0].name)
            assertEquals(1, resumed.services.size)
            assertTrue(resumed.services[0].running)
            assertEquals(service.javaClass.name.take(256), resumed.services[0].name)
            assertFalse(resumed.activitiesTruncated)
            assertFalse(resumed.servicesTruncated)

            LifecycleHelp.onActivityPaused(activity)
            val paused = LifecycleHelp.snapshot()
            assertEquals("paused", paused.activities[0].state)
            assertFalse(paused.foreground)
            assertTrue(paused.topActivity == null)

            val capped = LifecycleHelp.snapshot(maxActivities = 0, maxServices = 0)
            assertTrue(capped.activities.isEmpty())
            assertTrue(capped.services.isEmpty())
            assertTrue(capped.activitiesTruncated)
            assertTrue(capped.servicesTruncated)

            LifecycleHelp.onActivityDestroyed(activity)
            LifecycleHelp.onServiceDestroy(service)
            val empty = LifecycleHelp.snapshot()
            assertFalse(empty.foreground)
            assertTrue(empty.activities.isEmpty())
            assertTrue(empty.services.isEmpty())
        } finally {
            LifecycleHelp.onActivityDestroyed(activity)
            LifecycleHelp.onServiceDestroy(service)
        }
    }

    // ------------------------------------------------------------------
    // Batch 9 W3-I: the production pack counts provider
    // ------------------------------------------------------------------

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    /**
     * The production provider set of `McpWaveNineWiring` with only the
     * host-unrelated providers replaced; `packCountsProvider` stays the
     * production default (`PackHost.resolvedPackCounts()`).
     */
    private fun productionSource(): McpDiagnosticsSource =
        McpWaveNineWiring.createProductionDiagnosticsSource(
            authProvider = { McpAuthState(true, false) },
            appInfoProvider = { McpAppInfo("io.legado.ryz", "3.1.0", 1L, 36) },
            lifecycleProvider = {
                LifecycleSnapshot(true, "MainActivity", emptyList(), emptyList(), false, false)
            },
            taskProvider = { McpTaskSnapshot(emptyList(), emptyList()) },
            wallClock = { 1_700_000_000_000L },
            processEpoch = "epoch-production-counts",
        )

    private fun packsOf(source: McpDiagnosticsSource): JsonObject = when (val outcome = source.appState()) {
        is McpResult.Ok -> outcome.value["packs"]!!.jsonObject
        is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
    }

    private fun limitationsOf(source: McpDiagnosticsSource): List<String> = when (val outcome = source.appState()) {
        is McpResult.Ok -> outcome.value["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
    }

    @Test
    fun productionPackCountsProviderMapsResolvedPackHostCounts() {
        PackHost.resetForTest()
        val harness = NativePolicyHarness(root = temp.newFolder("counts-packs"))
        val store = PackToolPermissionStore(File(temp.newFolder("counts-store"), "tool-permissions.json"))
        try {
            // A real manager behind the production host facade, resolved in
            // this process: the three counts are the manager's own.
            val host = HostPackManager(harness.manager, store)
            PackHost.installForTest(harness.environment, host, harness.registry, store)
            val source = productionSource()

            fun assertCounts(installed: Int, enabled: Int, loaded: Int) {
                val packs = packsOf(source)
                assertEquals(installed, packs["installedCount"]!!.jsonPrimitive.content.toInt())
                assertEquals(enabled, packs["enabledCount"]!!.jsonPrimitive.content.toInt())
                assertEquals(loaded, packs["loadedCount"]!!.jsonPrimitive.content.toInt())
                assertFalse(limitationsOf(source).any { it.contains("包管理器未解析") })
                // Same-source: the host outlet and the tool agree.
                val outlet = PackHost.resolvedPackCounts()!!
                assertEquals(
                    McpPackCounts(outlet.installed, outlet.enabled, outlet.loaded),
                    McpPackCounts(installed, enabled, loaded),
                )
            }

            assertCounts(0, 0, 0)
            runBlocking { harness.install("count-a") }
            runBlocking { harness.install("count-b") }
            assertCounts(2, 2, 0)

            assertEquals(PackCallStatus.OK, harness.invoke("count-a").status)
            assertCounts(2, 2, 1)
            assertEquals(PackCallStatus.OK, harness.invoke("count-b").status)
            assertCounts(2, 2, 2)

            // A real lifecycle change is reflected by the next snapshot.
            assertFalse(runBlocking { harness.manager.setEnabled(PackId.require("count-a"), false) }.isError)
            assertCounts(2, 1, 1)

            // get_app_state through the tool layer carries the same numbers.
            val result = runBlocking { McpDiagnosticsTools(source).getAppState() }
            assertEquals("OK", result.structuredContent!!["code"]!!.jsonPrimitive.content)
            val packs = result.structuredContent!!["data"]!!.jsonObject["packs"]!!.jsonObject
            assertEquals(2, packs["installedCount"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, packs["enabledCount"]!!.jsonPrimitive.content.toInt())
            assertEquals(1, packs["loadedCount"]!!.jsonPrimitive.content.toInt())
        } finally {
            harness.close()
            PackHost.resetForTest()
        }
    }

    @Test
    fun productionPackCountsProviderStaysNullWithoutResolvedManager() {
        val root = temp.newFolder("counts-none")
        val registry = PackRegistry()
        val toolPermissions = PackToolPermissionStore(File(root, "tool-permissions.json"))
        try {
            // Nothing resolved: the whole triple is null with the limitation.
            PackHost.resetForTest()
            val source = productionSource()
            fun assertNullCounts() {
                val packs = packsOf(source)
                assertTrue(packs["installedCount"] is JsonNull)
                assertTrue(packs["enabledCount"] is JsonNull)
                assertTrue(packs["loadedCount"] is JsonNull)
                assertTrue(limitationsOf(source).any { it.contains("包管理器未解析") })
                assertNull(PackHost.resolvedPackCounts())
                assertNull(PackHost.nativeLoadModeReader())
            }
            assertNullCounts()

            // A resolved manager without the read facade (a plain test
            // double) is not mistaken for a count source: no metadata half
            // values, and its metadata is not listed for the counts.
            val plain = FakePackManager(listOf(PackFixtures.info(), PackFixtures.info()))
            PackHost.installForTest(
                environment = FakePackHostEnvironment(File(root, "packs")),
                manager = plain,
                registry = registry,
                toolPermissions = toolPermissions,
            )
            val packs = packsOf(source)
            assertTrue(packs["installedCount"] is JsonNull)
            assertTrue(packs["enabledCount"] is JsonNull)
            assertTrue(packs["loadedCount"] is JsonNull)
            assertEquals(0, plain.listCalls)
            assertNull(PackHost.resolvedPackCounts())

            // No manager at all, then back to nothing resolved.
            PackHost.installForTest(
                environment = FakePackHostEnvironment(File(root, "packs")),
                manager = null,
                registry = registry,
                toolPermissions = toolPermissions,
            )
            assertNullCounts()
            assertFalse(PackHost.mayHaveInstalledPacks())
        } finally {
            PackHost.resetForTest()
            runCatching { registry.close() }
        }
    }
}
