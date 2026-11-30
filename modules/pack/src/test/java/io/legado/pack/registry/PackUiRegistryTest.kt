package io.legado.pack.registry

import io.legado.pack.TestPacks
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PackUiRegistryTest {

    private val uiSection = TestPacks.uiJson(
        buttons = """[{"id":"btn-open","title":"打开","command":"hello"}]""",
        icons = """[{"id":"icon-main","path":"icons/main.png"}]""",
        bars = """[{"id":"bar-find","title":"发现","command":"hello"}]""",
        pages = """[{"id":"page-form","title":"表单","command":"hello"}]""",
    )

    private fun manifest(id: String, ui: String? = null): PackManifest =
        TestPacks.parseValid(
            TestPacks.manifestJson(
                id = id,
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = ui,
            ),
        )

    private fun registration(id: String, ui: String? = null): PackRegistration =
        PackRegistration(TestPacks.ref(id), manifest(id, ui))

    @Test
    fun `attach applies the current snapshot immediately`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()

        uiRegistry.attachTo(registry)

        val snapshot = uiRegistry.snapshot()
        assertEquals(0L, snapshot.version)
        assertTrue(snapshot.entries.isEmpty())
    }

    @Test
    fun `replaceAll publishes the ui mounts of all packs in one snapshot`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)

        val applied = registry.replaceAll(
            listOf(
                registration("pack-a", uiSection),
                registration("pack-b", uiSection),
            ),
        ) as RegistrationResult.Applied

        assertEquals(registry.snapshot().version, uiRegistry.snapshot().version)
        assertEquals(applied.snapshot.version, uiRegistry.snapshot().version)
        assertEquals(
            setOf("pack-a", "pack-b"),
            uiRegistry.snapshot().entries.map { it.packId.value }.toSet(),
        )
        // Entries of both packs appear together: the snapshot is replaced
        // atomically, never pack by pack.
        assertEquals(8, uiRegistry.snapshot().entries.size)
    }

    @Test
    fun `entries carry the registration ref and derive from manifest metadata only`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)

        val registration = registration("pack-a", uiSection)
        registry.replaceAll(listOf(registration))

        val snapshot = uiRegistry.snapshot()
        val button = snapshot.byKind(PackUiKind.BUTTON).single()
        assertEquals(registration.ref, button.ref)
        assertEquals(PackId.require("pack-a"), button.packId)
        val spec = button.spec as PackUiSpec.Button
        assertEquals("btn-open", spec.id)
        assertEquals("打开", spec.title)
        assertEquals("hello", spec.command)

        val icon = snapshot.byKind(PackUiKind.ICON).single()
        assertEquals("icons/main.png", (icon.spec as PackUiSpec.Icon).path.value)
        assertEquals(icon, snapshot.find(PackId.require("pack-a"), "icon-main"))
        assertNull(snapshot.find(PackId.require("pack-a"), "missing"))
        assertNull(snapshot.find(PackId.require("pack-b"), "btn-open"))
        assertEquals(4, snapshot.byPack(PackId.require("pack-a")).size)
    }

    @Test
    fun `removing a pack from the registrations removes its ui mounts`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        val packA = registration("pack-a", uiSection)
        registry.replaceAll(listOf(packA))
        assertTrue(uiRegistry.snapshot().entries.isNotEmpty())

        // Disable/uninstall path: the manager republishes the full set
        // without the pack; the UI snapshot follows in the same step.
        registry.replaceAll(emptyList())

        val snapshot = uiRegistry.snapshot()
        assertTrue(snapshot.entries.isEmpty())
        assertEquals(registry.snapshot().version, snapshot.version)
        assertTrue(snapshot.version > 0L)
    }

    @Test
    fun `snapshot versions follow the registration admission generation monotonically`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)

        val packA = registration("pack-a", uiSection)
        val packB = registration("pack-b", uiSection)
        registry.replaceAll(listOf(packA))
        val first = uiRegistry.snapshot().version
        registry.replaceAll(listOf(packA, packB))
        val second = uiRegistry.snapshot().version
        registry.replaceAll(listOf(packB))
        val third = uiRegistry.snapshot().version

        assertTrue(first < second)
        assertTrue(second < third)
        assertEquals(registry.snapshot().version, third)
    }

    @Test
    fun `concurrent replaceAll and snapshot reads stay consistent`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        val packA = registration("pack-a", uiSection)
        val packB = registration("pack-b", uiSection)

        val writer = Thread {
            repeat(100) { round ->
                val candidates = if (round % 2 == 0) listOf(packA) else listOf(packB)
                registry.replaceAll(candidates)
            }
        }
        writer.start()
        while (writer.isAlive) {
            val uiSnapshot = uiRegistry.snapshot()
            val registrySnapshot = registry.snapshot()
            // The UI snapshot is never ahead of the admission generation it
            // was derived from.
            assertTrue(uiSnapshot.version <= registrySnapshot.version)
            assertTrue(uiSnapshot.entries.size <= 4)
        }
        writer.join()

        val finalUi = uiRegistry.snapshot()
        val finalRegistry = registry.snapshot()
        assertEquals(finalRegistry.version, finalUi.version)
        assertEquals(
            finalRegistry.registrations.keys,
            finalUi.entries.map { it.packId }.toSet(),
        )
    }

    @Test
    fun `a closed ui registry stops following updates`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        registry.replaceAll(listOf(registration("pack-a", uiSection)))
        val before = uiRegistry.snapshot()

        uiRegistry.close()
        registry.replaceAll(emptyList())

        assertEquals(before.entries, uiRegistry.snapshot().entries)
        assertThrows(PackException::class.java) {
            uiRegistry.attachTo(PackRegistry())
            Unit
        }
    }

    @Test
    fun `attachTo twice is rejected`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)

        assertThrows(IllegalStateException::class.java) {
            uiRegistry.attachTo(registry)
            Unit
        }
    }

    @Test
    fun `packs without ui mounts contribute no entries`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)

        registry.replaceAll(listOf(registration("pack-a", ui = null)))

        assertTrue(uiRegistry.snapshot().entries.isEmpty())
        assertEquals(1, registry.snapshot().registrations.size)
    }

    @Test
    fun `closed ui registry failure is typed`() {
        val uiRegistry = PackUiRegistry()
        uiRegistry.close()

        val failure = assertThrows(PackException::class.java) {
            uiRegistry.attachTo(PackRegistry())
        }
        assertEquals(PackErrorCode.INTERNAL, failure.diagnostic.code)
    }

    /**
     * Deterministic interleave of close() against an in-flight replaceAll
     * notification: the blocking sink is notified before the UI registry, so
     * the writer provably holds the registry lock (and has not yet reached
     * the UI lock) while close() runs. Closing the sink handle while holding
     * the UI lock would take the registry lock inside the UI lock — the
     * reverse of the notification order — and both threads would wait
     * forever; the fix keeps every registry-lock acquisition outside the UI
     * lock, so both operations complete within the bounded join.
     */
    @Test(timeout = 30_000)
    fun `close during a replaceAll notification completes without lock inversion`() {
        val registry = PackRegistry()
        val sinkEntered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        // Attached first so replaceAll notifies it before the UI registry:
        // version 0 (the attach-time snapshot) passes through, later
        // notifications park the writer while it holds the registry lock.
        val blockingSink = PackRegistrationSink { snapshot ->
            if (snapshot.version > 0) {
                sinkEntered.countDown()
                proceed.await(10, TimeUnit.SECONDS)
            }
        }
        registry.attach(blockingSink)
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        registry.replaceAll(listOf(registration("pack-a", uiSection)))

        val writer = Thread {
            registry.replaceAll(listOf(registration("pack-b", uiSection)))
        }
        writer.start()
        assertTrue(sinkEntered.await(10, TimeUnit.SECONDS))
        val closer = Thread { uiRegistry.close() }
        closer.start()
        // Give the closer time to enter its UI-lock section before the
        // writer advances to the UI registry notification.
        Thread.sleep(200)
        proceed.countDown()
        writer.join(10_000)
        closer.join(10_000)
        assertTrue("replaceAll must finish", !writer.isAlive)
        assertTrue("close must finish", !closer.isAlive)
        // The UI registry was closed before the writer reached its sink:
        // the closed snapshot (pack-a) is kept and pack-b is never applied.
        assertEquals(
            setOf("pack-a"),
            uiRegistry.snapshot().entries.map { it.packId.value }.toSet(),
        )
    }

    /**
     * attachTo racing a closed registry detaches its fresh handle outside
     * the UI lock and the registry keeps notifying sinks afterwards without
     * deadlocking on the detached UI sink.
     */
    @Test(timeout = 30_000)
    fun `attachTo against a closed registry detaches outside the ui lock`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        registry.replaceAll(listOf(registration("pack-a", uiSection)))
        val before = uiRegistry.snapshot()
        uiRegistry.close()

        // The attach-time snapshot delivery sees `closed` and parks; the
        // failure must surface after the handle is detached outside the lock.
        val failure = assertThrows(PackException::class.java) {
            uiRegistry.attachTo(registry)
        }
        assertEquals(PackErrorCode.INTERNAL, failure.diagnostic.code)

        // The stale sink is gone: the registry publishes updates and the
        // closed UI registry never follows them again.
        registry.replaceAll(emptyList())
        assertEquals(before.entries, uiRegistry.snapshot().entries)
        assertTrue(registry.snapshot().version > before.version)
    }

    /**
     * 确定性交错：更早注册的 sink 先于 UI registry sink 收到通知，它读到
     * 的 UI 快照仍是上一版本（旧观察器正是这种 sink 顺序下的受害者）；
     * addListener 的监听器则只在 current 替换后回调，回调内读取
     * snapshot() 必然与参数一致。
     */
    @Test
    fun `listeners observe the published snapshot even when another sink is notified first`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        val earlierSinkReads = mutableListOf<Pair<Long, Long>>()
        val earlierSink = registry.attach(
            PackRegistrationSink { registration ->
                earlierSinkReads += uiRegistry.snapshot().version to registration.version
            }
        )
        try {
            uiRegistry.attachTo(registry)
            val listenerVersions = mutableListOf<Long>()
            val listenerSnapshotReads = mutableListOf<Long>()
            uiRegistry.addListener { published ->
                listenerVersions += published.version
                listenerSnapshotReads += uiRegistry.snapshot().version
            }

            registry.replaceAll(listOf(registration("pack-a", uiSection)))

            // 注册顺序更早的 sink 在 UI 快照发布前读取：注册表已是 v1，UI 仍是 v0。
            assertEquals(0L, earlierSinkReads.last().first)
            assertEquals(1L, earlierSinkReads.last().second)
            // 监听器只在发布后收到通知，且回调内 current 与参数版本一致。
            assertEquals(listOf(0L, 1L), listenerVersions)
            assertEquals(listenerVersions, listenerSnapshotReads)
            assertEquals(1L, uiRegistry.snapshot().version)
        } finally {
            earlierSink.close()
        }
    }

    @Test
    fun `listener handle detaches and close stops further callbacks`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        val versions = mutableListOf<Long>()
        val handle = uiRegistry.addListener { versions += it.version }
        registry.replaceAll(listOf(registration("pack-a", uiSection)))
        handle.close()
        registry.replaceAll(emptyList())
        // attach 时的一次 + pack-a 发布；detach 后不再收到卸载发布。
        assertEquals(listOf(0L, 1L), versions)

        val afterClose = mutableListOf<Long>()
        uiRegistry.addListener { afterClose += it.version }
        uiRegistry.close()
        registry.replaceAll(listOf(registration("pack-b", uiSection)))
        assertEquals(listOf(2L), afterClose)
    }

    @Test
    fun `a failing listener does not block other listeners`() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        uiRegistry.attachTo(registry)
        var failingCalls = 0
        uiRegistry.addListener {
            failingCalls++
            if (failingCalls > 1) throw IllegalStateException("listener failure")
        }
        val observed = mutableListOf<Long>()
        uiRegistry.addListener { observed += it.version }

        val applied = registry.replaceAll(
            listOf(registration("pack-a", uiSection))
        ) as RegistrationResult.Applied

        assertEquals(listOf(0L, 1L), observed)
        assertTrue(applied.sinkFailures.isEmpty())
    }
}
