package io.legado.app.web.mcp

import io.legado.app.help.pack.FakePackHostEnvironment
import io.legado.app.help.pack.HostPackManager
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackErrorCode
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Batch 9, O4 (W3-I): the production wiring of the live `pack` topic.
 *
 * `McpToolServer.create()` gives the event broker [McpHostPackTapRegistrar],
 * which registers the broker's listener through [PackHost.addPackEventListener]
 * — the host's non-constructing registry. The chain under test is the real
 * one: pack manager → `PackDiagnosticsStore` tap → PackHost registration →
 * broker → subscription notification.
 */
class McpPackTapWiringTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Before
    fun setUp() {
        PackHost.resetForTest()
    }

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    private fun registry(): PackRegistry = PackRegistry()

    private fun store(): PackToolPermissionStore =
        PackToolPermissionStore(File(temp.newFolder(), "tool-permissions.json"))

    private fun projectFile(path: String): String {
        var root: File? = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate.readText()
            root = root?.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }

    @Test
    fun mcpToolServerAssemblyInstallsTheProductionPackTapThroughPackHost() {
        val tools = projectFile("app/src/main/java/io/legado/app/web/mcp/McpToolServer.kt")
        // The shared broker of create() is wired with the production registrar.
        assertEquals(1, Regex("""McpEventBroker\(""").findAll(tools).count())
        assertTrue(tools.contains("packTapRegistrar = McpHostPackTapRegistrar,"))
        val create = tools.substring(tools.indexOf("fun create(): Server"))
        val brokerBlock = create.substring(create.indexOf("McpEventBroker("), create.indexOf("val importTools ="))
        assertTrue(brokerBlock.contains("sender = McpServerEventSender(server)"))
        assertTrue(brokerBlock.contains("sessionPresent = { server.sessions.containsKey(it) }"))
        assertTrue(brokerBlock.contains("packTapRegistrar = McpHostPackTapRegistrar"))
        // create() itself never registers a tap: the manager is not resolved
        // for it and the registration only happens on a pack subscription.
        assertFalse(create.contains("addPackEventListener"))

        val broker = projectFile("app/src/main/java/io/legado/app/web/mcp/McpEventBroker.kt")
        // The production registrar is the host's non-constructing registry.
        val registrarStart = broker.indexOf("internal object McpHostPackTapRegistrar")
        assertTrue(registrarStart >= 0)
        val registrar = broker.substring(registrarStart, broker.indexOf("internal data class AppEventsPage"))
        assertTrue(registrar.contains("PackHost.addPackEventListener(listener)"))
        assertFalse(registrar.contains("PackHost.manager"))
        // The broker's own default is "no tap" (JVM tests), and the tap
        // listener publishes through the non-blocking pack path.
        assertTrue(broker.contains("private val packTapRegistrar: McpPackTapRegistrar? = null,"))
        assertTrue(broker.contains("publishPackEvent(event, waitForLock = false)"))
        assertTrue(broker.contains("syncPackTapLocked()"))
    }

    @Test
    fun productionRegistrarDeliversResolvedManagerEventsToPackSubscribers() = runBlocking {
        val harness = newFailingPackHarness(temp.newFolder("prod-packs"))
        try {
            val sender = RecordingSender()
            val broker = McpEventBroker(
                sender = sender,
                sessionPresent = { true },
                expireScheduler = false,
                processEpoch = "ep-prod-tap",
                clock = { 1_000L },
                packTapRegistrar = McpHostPackTapRegistrar,
            )
            try {
                // A pack subscription while no manager is resolved is only
                // recorded: nothing is constructed for it.
                broker.subscribe("s1", listOf("pack"), null, null, 60).okOrFail()
                assertNull(PackHost.diagnosticsReader())
                assertNull(PackHost.eventReader())

                // The manager resolved afterwards picks the registration up.
                val toolStore = store()
                val host = HostPackManager(harness.manager, toolStore)
                PackHost.installForTest(harness.environment, host, harness.registry, toolStore)
                harness.install("tap-demo", jsComponent = true)

                // A real pack call fails inside the worker: its diagnostic
                // travels manager → store tap → PackHost → broker → the
                // subscriber, with the same projection as get_pack_events.
                val failed = harness.invoke("tap-demo")
                assertEquals(PackErrorCode.IO_FAILED.wire, failed.code)
                sender.awaitCount(1)
                val data = sender.dataAt(0)
                assertEquals("pack", data["event"]!!.jsonObject["topic"]!!.jsonPrimitive.content)
                val payload = data["event"]!!.jsonObject["payload"]!!.jsonObject
                assertEquals("tap-demo", payload["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content)
                assertEquals("failing command", payload["message"]!!.jsonPrimitive.content)
                assertEquals(failed.requestId, payload["requestId"]!!.jsonPrimitive.content)
                assertEquals(PackErrorCode.IO_FAILED.wire, payload["code"]!!.jsonPrimitive.content)

                // The same event is in the pack manager's own ring.
                val feed = McpWaveNineWiring.adaptPackEventFeed(PackHost.eventReader()!!)
                val ring = feed.snapshot("tap-demo", 10)
                assertEquals(1, ring.size)
                assertEquals(failed.requestId, ring.single().requestId)

                // With the subscription gone the manager still records, but
                // nothing is pushed.
                broker.closeAll()
                harness.invoke("tap-demo")
                assertEquals(1, sender.notifications.size)
                assertEquals(2, feed.snapshot("tap-demo", 10).size)
            } finally {
                broker.closeAll()
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun twoBrokersOnTheProductionRegistrarDetachOnlyTheirOwnTap() = runBlocking {
        val manager = TapCapableFakeManager()
        val registry = registry()
        try {
            PackHost.installForTest(
                FakePackHostEnvironment(temp.newFolder("packs")),
                manager,
                registry,
                store(),
            )
            val firstSender = RecordingSender()
            val secondSender = RecordingSender()
            val first = McpEventBroker(
                sender = firstSender,
                sessionPresent = { true },
                expireScheduler = false,
                processEpoch = "ep-two-a",
                clock = { 1_000L },
                packTapRegistrar = McpHostPackTapRegistrar,
            )
            val second = McpEventBroker(
                sender = secondSender,
                sessionPresent = { true },
                expireScheduler = false,
                processEpoch = "ep-two-b",
                clock = { 1_000L },
                packTapRegistrar = McpHostPackTapRegistrar,
            )
            val ref = PackFixtures.ref()
            try {
                first.subscribe("s1", listOf("pack"), null, null, 60).okOrFail()
                assertEquals(1, manager.listenerCount())
                second.subscribe("s2", listOf("pack"), null, null, 60).okOrFail()
                // Each broker owns one registration; neither replaced the other.
                assertEquals(2, manager.listenerCount())

                manager.store.record(ref, "req-1", null, "both listening")
                firstSender.awaitCount(1)
                secondSender.awaitCount(1)

                // Closing the first broker takes back only its own tap.
                first.closeAll()
                assertEquals(1, manager.listenerCount())
                manager.store.record(ref, "req-2", null, "only the second listens")
                secondSender.awaitCount(2)
                assertEquals(1, firstSender.notifications.size)
                assertEquals(
                    "only the second listens",
                    secondSender.dataAt(1)["event"]!!.jsonObject["payload"]!!.jsonObject["message"]!!
                        .jsonPrimitive.content,
                )

                second.closeAll()
                assertEquals(0, manager.listenerCount())
                manager.store.record(ref, "req-3", null, "nobody listens")
                assertEquals(1, firstSender.notifications.size)
                assertEquals(2, secondSender.notifications.size)
            } finally {
                first.closeAll()
                second.closeAll()
            }
            assertEquals(0, manager.listenerCount())
        } finally {
            PackHost.resetForTest()
            runCatching { registry.close() }
        }
    }

    private fun <T> McpResult<T>.okOrFail(): T = when (this) {
        is McpResult.Ok -> value
        is McpResult.Failure -> error("unexpected failure ${failure.code}/${failure.reason}")
    }
}
