package io.legado.pack.manager

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventTap
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Batch 9, O4 (W3-I): [DefaultPackManager] as a [PackEventTap].
 *
 * The tap is the read-only hook the MCP event broker uses for the live `pack`
 * topic. It hands out exactly the events the diagnostic ring holds, after
 * they were recorded; a failing listener changes neither the pack result nor
 * the ring; listeners are removed by identity and are per manager.
 */
class DefaultPackManagerPackEventTapTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private lateinit var manager: DefaultPackManager
    private val packId = PackId.require("tap-pack")

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
        manager = newManager(root)
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
    }

    /** A manager whose single JS command always fails with IO_FAILED. */
    private fun newManager(root: File): DefaultPackManager {
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref,
                    component.id,
                    invoker = { _, _, _ ->
                        throw PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "failing command"))
                    },
                )
            },
        )
        return DefaultPackManager(
            FakeEnvironment(root, mapOf(ComponentKind.JS to provider)),
            registry,
        )
    }

    private suspend fun installFailingPack(target: DefaultPackManager = manager) {
        PackFixtures.install(
            target,
            PackFixtures.userscript(id = packId.value, commands = listOf("fail")),
        )
    }

    @Test
    fun managerTapReceivesEveryRecordedDiagnosticAfterItEntersTheRing() = runBlocking {
        installFailingPack()
        val tap: PackEventTap = manager
        assertTrue("the manager exposes the tap", tap === manager)

        val events = CopyOnWriteArrayList<DiagnosticEvent>()
        val ringOnDelivery = CopyOnWriteArrayList<List<DiagnosticEvent>>()
        val listener = PackDiagnosticListener { event ->
            events += event
            // Reading the ring from inside the notification neither blocks
            // nor misses the event: it was committed before the tap ran.
            ringOnDelivery += manager.readEvents(null, 50)
        }
        assertTrue(tap.addDiagnosticListener(listener))

        // Nothing is delivered before a diagnostic exists.
        assertTrue(events.isEmpty())
        assertTrue(manager.readEvents(null, 50).isEmpty())

        repeat(2) { index ->
            val result = manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
            assertEquals(PackErrorCode.IO_FAILED.wire, result.code)
            assertEquals(index + 1, events.size)
        }

        val ring = manager.readEvents(null, 50)
        assertEquals(2, ring.size)
        assertEquals(ring, events.toList())
        assertEquals(listOf(ring.take(1), ring), ringOnDelivery.toList())
        assertEquals(packId, events[0].packRef?.id)
        assertEquals(PackErrorCode.IO_FAILED, events[0].code)
        assertEquals("failing command", events[0].message)
        val results = listOf(
            manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host),
            manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host),
        )
        assertEquals(results.map { it.requestId }, ringOnDelivery.drop(2).map { it.last().requestId })
        // One diagnostic per failed call, in call order.
        assertEquals(
            manager.readEvents(null, 50).map { it.requestId },
            events.map { it.requestId },
        )
        assertEquals(4, events.size)

        // After removal the ring keeps recording but nobody is told.
        assertTrue(tap.removeDiagnosticListener(listener))
        manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertEquals(4, events.size)
        assertEquals(5, manager.readEvents(null, 50).size)
    }

    @Test
    fun managerTapIsolatesListenerFailuresAndRemovesByIdentity() = runBlocking {
        installFailingPack()
        val tap: PackEventTap = manager

        val told = CopyOnWriteArrayList<String>()
        val throwing = PackDiagnosticListener { event ->
            told += "throwing:${event.requestId}"
            throw IllegalStateException("tap listener failed")
        }
        val healthy = PackDiagnosticListener { event -> told += "healthy:${event.requestId}" }
        assertTrue(tap.addDiagnosticListener(throwing))
        assertFalse("the same listener registers once", tap.addDiagnosticListener(throwing))
        assertTrue(tap.addDiagnosticListener(healthy))

        // A failing listener never changes the pack result or the ring, and
        // the other listener still gets the event.
        val result = manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertEquals(PackErrorCode.IO_FAILED.wire, result.code)
        assertEquals(1, manager.readEvents(null, 50).size)
        assertEquals(
            listOf("throwing:${result.requestId}", "healthy:${result.requestId}"),
            told.toList(),
        )

        // Removed by identity: only the named listener stops receiving.
        assertTrue(tap.removeDiagnosticListener(throwing))
        assertFalse(tap.removeDiagnosticListener(throwing))
        told.clear()
        manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertEquals(1, told.size)
        assertTrue(told.single().startsWith("healthy:"))
        assertTrue(tap.removeDiagnosticListener(healthy))
        told.clear()
        manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertTrue(told.isEmpty())
        assertEquals(3, manager.readEvents(null, 50).size)

        // A listener registered before anything was recorded still sees
        // later diagnostics, and a manager without listeners records as usual.
        val late = PackDiagnosticListener { event -> told += "late:${event.code}" }
        assertTrue(tap.addDiagnosticListener(late))
        manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertEquals(listOf("late:${PackErrorCode.IO_FAILED}"), told.toList())
    }

    @Test
    fun managerTapIsPerManagerAndNeverTouchesAnotherInstance() = runBlocking {
        installFailingPack()
        val otherRoot = temp.newFolder("other-packs")
        val otherRegistry = PackRegistry()
        val other = newManager(otherRoot)
        try {
            installFailingPack(other)
            val told = CopyOnWriteArrayList<String>()
            val listener = PackDiagnosticListener { event -> told += event.message }
            assertTrue((manager as PackEventTap).addDiagnosticListener(listener))

            manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
            assertEquals(listOf("failing command"), told.toList())

            // The other manager has its own tap: it neither notifies this
            // listener nor accepts its removal as its own registration.
            other.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
            assertEquals(listOf("failing command"), told.toList())
            assertEquals(1, manager.readEvents(null, 50).size)
            assertEquals(1, other.readEvents(null, 50).size)
            assertFalse((other as PackEventTap).removeDiagnosticListener(listener))
            assertTrue((manager as PackEventTap).removeDiagnosticListener(listener))
        } finally {
            runCatching { other.close() }
            runCatching { otherRegistry.close() }
        }
    }
}
