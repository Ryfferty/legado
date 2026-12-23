package io.legado.app.help.pack

import io.legado.app.web.mcp.TapCapableFakeManager
import io.legado.app.web.mcp.newFailingPackHarness
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventTap
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Batch 9, O4 (W3-I): [PackHost.addPackEventListener], the non-constructing
 * registry through which the MCP event broker listens to pack diagnostics.
 *
 * Registering never resolves or initializes the manager; a registration made
 * before a manager exists is attached automatically once one is resolved (or
 * installed through [PackHost.installForTest]); [PackHost.installForTest]
 * re-points registrations to the new manager and [PackHost.resetForTest]
 * clears them; and the host facade forwards the tap to the production
 * delegate only.
 */
class PackHostPackEventTapTest {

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

    private fun store(): PackToolPermissionStore =
        PackToolPermissionStore(File(temp.newFolder(), "tool-permissions.json"))

    private var environmentCount = 0

    /** A fresh packs root for every manager installed during one test. */
    private fun environment(): FakePackHostEnvironment {
        environmentCount += 1
        return FakePackHostEnvironment(temp.newFolder("packs-$environmentCount"))
    }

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
    fun registrationNeverConstructsTheManagerAndAttachesOnceResolved() {
        val seen = CopyOnWriteArrayList<String>()
        // Nothing is resolved in this process: registering only records.
        val detach = PackHost.addPackEventListener { event -> seen += event.message }
        assertNull(PackHost.diagnosticsReader())
        assertNull(PackHost.eventReader())
        assertNull(PackHost.nativeLoadModeReader())
        assertNull(PackHost.resolvedPackCounts())

        val registry = PackRegistry()
        try {
            // A manager without the tap is not mistaken for one: the
            // registration stays pending.
            val plain = FakePackManager()
            PackHost.installForTest(environment(), plain, registry, store())
            assertNull(PackHost.diagnosticsReader())
            assertTrue(seen.isEmpty())

            // A manager that offers the tap picks the pending registration up.
            val tapManager = TapCapableFakeManager()
            PackHost.installForTest(environment(), tapManager, registry, store())
            assertEquals(1, tapManager.listenerCount())
            tapManager.store.record(PackFixtures.ref(), "req-1", null, "resolved manager emitted")
            assertEquals(listOf("resolved manager emitted"), seen.toList())

            // Detaching is by identity and idempotent: the listener is gone
            // from the manager and the manager keeps recording.
            detach()
            detach()
            assertEquals(0, tapManager.listenerCount())
            tapManager.store.record(PackFixtures.ref(), "req-2", null, "after detach")
            assertEquals(listOf("resolved manager emitted"), seen.toList())
            assertEquals(2, tapManager.store.snapshot(null, 10).size)

            // A registration made while the manager is already resolved is
            // attached immediately.
            val detachLate = PackHost.addPackEventListener { event -> seen += "late:${event.message}" }
            assertEquals(1, tapManager.listenerCount())
            tapManager.store.record(PackFixtures.ref(), "req-3", null, "third")
            assertEquals(listOf("resolved manager emitted", "late:third"), seen.toList())
            detachLate()
            assertEquals(0, tapManager.listenerCount())

            // The production getter attaches the registrations it finds when
            // it constructs the manager (not runnable on a plain JVM).
            val host = projectFile("app/src/main/java/io/legado/app/help/pack/PackHost.kt")
            val getter = host.substring(
                host.indexOf("val manager: PackManager"),
                host.indexOf("fun mayHaveInstalledPacks()"),
            )
            assertTrue(getter.contains("attachRegisteredPackEventTapsLocked(resolved as? PackEventTap)"))
            assertFalse(getter.contains("addPackEventListener"))
            // The registry entry never resolves the manager itself.
            val entry = host.substring(
                host.indexOf("internal fun addPackEventListener("),
                host.indexOf("private fun removePackEventListener("),
            )
            assertFalse("the entry must not touch the manager getter", entry.contains("PackHost.manager"))
            assertFalse(entry.contains(": PackManager"))
            assertTrue(entry.contains("currentPackEventTapLocked()"))
        } finally {
            runCatching { registry.close() }
        }
    }

    @Test
    fun installForTestRepointsRegisteredTapsAndResetForTestClearsThem() {
        val registry = PackRegistry()
        val firstSeen = CopyOnWriteArrayList<String>()
        val secondSeen = CopyOnWriteArrayList<String>()
        val detachFirst = PackHost.addPackEventListener { event -> firstSeen += event.message }
        val detachSecond = PackHost.addPackEventListener { event -> secondSeen += event.message }
        try {
            val a = TapCapableFakeManager()
            PackHost.installForTest(environment(), a, registry, store())
            assertEquals(2, a.listenerCount())
            a.store.record(PackFixtures.ref(), "req-a", null, "on a")
            assertEquals(listOf("on a"), firstSeen.toList())
            assertEquals(listOf("on a"), secondSeen.toList())

            // Swapping the manager moves both registrations to the new one
            // and leaves nothing behind on the old one.
            val b = TapCapableFakeManager()
            PackHost.installForTest(environment(), b, registry, store())
            assertEquals(0, a.listenerCount())
            assertEquals(2, b.listenerCount())
            a.store.record(PackFixtures.ref(), "req-a2", null, "stale a")
            assertEquals(listOf("on a"), firstSeen.toList())
            b.store.record(PackFixtures.ref(), "req-b", null, "on b")
            assertEquals(listOf("on a", "on b"), firstSeen.toList())

            // Detaching one registration leaves the other on the manager.
            detachFirst()
            detachFirst()
            assertEquals(1, b.listenerCount())
            b.store.record(PackFixtures.ref(), "req-b2", null, "on b again")
            assertEquals(listOf("on a", "on b"), firstSeen.toList())
            assertEquals(listOf("on a", "on b", "on b again"), secondSeen.toList())

            // A manager without the tap: the registration is detached from
            // the outgoing manager and stays registered (pending).
            val plain = FakePackManager()
            PackHost.installForTest(environment(), plain, registry, store())
            assertEquals(0, b.listenerCount())
            assertNull(PackHost.nativeLoadModeReader())

            val c = TapCapableFakeManager()
            PackHost.installForTest(environment(), c, registry, store())
            assertEquals(1, c.listenerCount())
            c.store.record(PackFixtures.ref(), "req-c", null, "on c")
            assertEquals(listOf("on a", "on b", "on b again", "on c"), secondSeen.toList())

            // resetForTest returns to the pristine state: the tap is removed
            // from the outgoing manager and the registry is cleared; the
            // stale detach callbacks are harmless no-ops.
            PackHost.resetForTest()
            assertEquals(0, c.listenerCount())
            detachSecond()
            c.store.record(PackFixtures.ref(), "req-c2", null, "nobody registered")
            assertEquals(listOf("on a", "on b", "on b again", "on c"), secondSeen.toList())

            // Registering works again after a reset.
            val detachNew = PackHost.addPackEventListener { event -> firstSeen += event.message }
            val d = TapCapableFakeManager()
            PackHost.installForTest(environment(), d, registry, store())
            assertEquals(1, d.listenerCount())
            d.store.record(PackFixtures.ref(), "req-d", null, "on d")
            assertEquals(listOf("on a", "on b", "on d"), firstSeen.toList())
            detachNew()
            assertEquals(0, d.listenerCount())

            // The lifecycle hooks really do the re-pointing and the clearing.
            val host = projectFile("app/src/main/java/io/legado/app/help/pack/PackHost.kt")
            val install = host.substring(
                host.indexOf("internal fun installForTest("),
                host.indexOf("internal fun resetForTest()"),
            )
            assertTrue(install.contains("detachRegisteredPackEventTapsLocked()"))
            assertTrue(install.contains("attachRegisteredPackEventTapsLocked(currentPackEventTapLocked())"))
            val reset = host.substring(
                host.indexOf("internal fun resetForTest()"),
                host.indexOf("internal class HostPackManager"),
            )
            assertTrue(reset.contains("detachRegisteredPackEventTapsLocked()"))
            assertTrue(reset.contains("packEventTaps.clear()"))
        } finally {
            runCatching { registry.close() }
        }
    }

    @Test
    fun hostManagerForwardsTheTapToTheProductionDelegateStore() = runBlocking {
        val harness = newFailingPackHarness(temp.newFolder("host-packs"))
        try {
            val toolStore = store()
            val host = HostPackManager(harness.manager, toolStore)
            // The host facade offers the tap (a static fact, so the compiler
            // accepts the typed binding).
            val tap: PackEventTap = host
            harness.install("host-tap", jsComponent = true)

            val seen = CopyOnWriteArrayList<String>()
            val listener = PackDiagnosticListener { event -> seen += "${event.code?.wire}:${event.requestId}" }
            assertTrue(tap.addDiagnosticListener(listener))
            assertFalse("the same listener registers once", tap.addDiagnosticListener(listener))

            // A failing pack call of the production delegate reaches the
            // listener registered through the host facade.
            val failed = harness.invoke("host-tap")
            assertEquals(PackErrorCode.IO_FAILED.wire, failed.code)
            assertEquals(listOf("IO_FAILED:${failed.requestId}"), seen.toList())
            assertEquals(1, host.readEvents(null, 10).size)

            assertTrue(tap.removeDiagnosticListener(listener))
            assertFalse("a second removal reports nothing removed", tap.removeDiagnosticListener(listener))
            harness.invoke("host-tap")
            assertEquals(1, seen.size)
            assertEquals(2, host.readEvents(null, 10).size)

            // A delegate without the tap fails closed: nothing is reported
            // as registered or removed.
            val plain: PackEventTap = HostPackManager(FakePackManager(), toolStore)
            assertFalse(plain.addDiagnosticListener(listener))
            assertFalse(plain.removeDiagnosticListener(listener))

            // Through PackHost the same facade feeds the registry.
            PackHost.installForTest(harness.environment, host, harness.registry, toolStore)
            val detach = PackHost.addPackEventListener { event -> seen += "host:${event.message}" }
            val again = harness.invoke("host-tap")
            assertEquals(listOf("IO_FAILED:${failed.requestId}", "host:failing command"), seen.toList())
            assertEquals(again.requestId, host.readEvents(null, 10).last().requestId)
            detach()
            harness.invoke("host-tap")
            assertEquals(2, seen.size)
            assertEquals(4, host.readEvents(null, 10).size)
        } finally {
            harness.close()
        }
    }
}
