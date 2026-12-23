package io.legado.pack.manager

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * W2-A F8 narrow read interface: [PackEventReader] reads the manager's
 * existing bounded diagnostic ring (global 2000 / per-pack 500) without
 * executing package code, initializing anything or doing file IO.
 */
class PackEventReaderContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private lateinit var provider: FakeRuntimeProvider
    private lateinit var manager: DefaultPackManager
    private val invocations = AtomicInteger()
    private val packId = PackId.require("event-reader")

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
        provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref,
                    component.id,
                    invoker = { _, _, _ ->
                        invocations.incrementAndGet()
                        throw PackException(
                            PackDiagnostic(PackErrorCode.IO_FAILED, "failing command"),
                        )
                    },
                )
            },
        )
        manager = DefaultPackManager(
            FakeEnvironment(root, mapOf(ComponentKind.JS to provider)),
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 5_000,
                hardTimeoutMs = 5_000,
                closeTimeoutMs = 500,
            ),
        )
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
    }

    @Test
    fun eventReaderReturnsBoundedSnapshotsAndHasPackWithoutExecutingPackage() = runBlocking {
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = packId.value, commands = listOf("fail")),
        )
        val reader: PackEventReader = manager
        assertTrue(reader.hasPack(packId))
        assertFalse(reader.hasPack(PackId.require("missing.pack")))
        assertTrue(reader.readEvents(null, 10).isEmpty())
        assertTrue(reader.readEvents(packId, 10).isEmpty())
        assertEquals("metadata reads must not load the package", 0, provider.loadCount.get())
        assertEquals(0, invocations.get())

        val failed = manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
        assertEquals(PackErrorCode.IO_FAILED.wire, failed.code)
        assertEquals(1, provider.loadCount.get())
        assertEquals(1, invocations.get())

        val global = reader.readEvents(null, 50)
        assertEquals(1, global.size)
        val event = global.single()
        assertEquals(packId, event.packRef?.id)
        assertEquals(failed.requestId, event.requestId)
        assertEquals(PackErrorCode.IO_FAILED, event.code)
        assertEquals(global, reader.readEvents(packId, 50))

        assertTrue(reader.readEvents(packId, 0).isEmpty())
        assertTrue(reader.readEvents(packId, -5).isEmpty())
        assertEquals(1, reader.readEvents(packId, 1).size)
        assertTrue(reader.readEvents(PackId.require("missing.pack"), 10).isEmpty())

        // Reading events never executes package code or loads another instance.
        assertEquals(1, provider.loadCount.get())
        assertEquals(1, invocations.get())
    }

    @Test
    fun eventReaderEnforcesPerPackAndGlobalRingBounds() = runBlocking {
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = packId.value, commands = listOf("fail")),
        )
        val reader: PackEventReader = manager
        var lastRequestId = ""
        repeat(2_010) {
            val result = manager.invokeBlocking(packId, "fail", "{}", PackCaller.Host)
            assertEquals(PackErrorCode.IO_FAILED.wire, result.code)
            lastRequestId = result.requestId
        }
        assertEquals("instance is cached after the first load", 1, provider.loadCount.get())
        assertEquals(2_010, invocations.get())

        val perPack = reader.readEvents(packId, Int.MAX_VALUE)
        assertEquals(500, perPack.size)
        val global = reader.readEvents(null, Int.MAX_VALUE)
        assertEquals(2_000, global.size)
        assertEquals(lastRequestId, perPack.last().requestId)
        assertEquals(lastRequestId, global.last().requestId)
        assertEquals(lastRequestId, reader.readEvents(packId, 1).single().requestId)
        assertEquals(3, reader.readEvents(packId, 3).size)
        assertEquals(3, reader.readEvents(null, 3).size)
        assertEquals(perPack.takeLast(3), reader.readEvents(packId, 3))
    }
}
