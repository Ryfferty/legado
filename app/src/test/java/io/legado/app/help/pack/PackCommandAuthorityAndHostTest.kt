package io.legado.app.help.pack

import io.legado.pack.api.CommandSpec
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackState
import io.legado.pack.api.RevisionId
import io.legado.pack.api.ToolSpec
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W2-A host-side authorization/host wiring: [HostPackCommandAuthority] over
 * published snapshots, [HostPackManager] lifecycle command-grant revocation,
 * and the resolved-only [PackHost.eventReader] getter.
 */
class PackCommandAuthorityAndHostTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun authorityRequiresCommandGrantAndAllWriteAliasesDynamicallyGranted() {
        val dir = temp.newFolder("authority")
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val commandStore = PackCommandGrantStore(File(dir, "command-grants.json"))
        val toolStore = PackToolPermissionStore(File(dir, "tool-permissions.json"))
        val authority = HostPackCommandAuthority(commandStore, toolStore)

        assertFalse(authority.isCommandGranted(ref, manifest, "add", "session-1"))
        assertTrue(commandStore.setCommandEnabled(ref, manifest, "add", true))
        assertFalse(
            "write alias requires the dynamic write grant snapshot",
            authority.isCommandGranted(ref, manifest, "add", "session-1"),
        )
        assertTrue(toolStore.setWriteToolEnabled(ref, manifest, "demo_write", true))
        assertTrue(authority.isCommandGranted(ref, manifest, "add", "session-1"))
        assertTrue(toolStore.setWriteToolEnabled(ref, manifest, "demo_write", false))
        assertFalse(authority.isCommandGranted(ref, manifest, "add", "session-1"))

        // Mixed read + write aliases: the authority still requires the write
        // alias grant; read aliases are verified by the manager's import grant.
        val mixedManifest = manifest.copy(
            mcpTools = listOf(
                ToolSpec(
                    name = "demo_read",
                    command = "add",
                    description = "read alias",
                    inputSchema = PackFixtures.schema(),
                    isWrite = false,
                ),
                ToolSpec(
                    name = "demo_write",
                    command = "add",
                    description = "write alias",
                    inputSchema = PackFixtures.schema(),
                    isWrite = true,
                ),
            ),
        )
        val mixedRef = PackFixtures.ref(mixedManifest)
        val mixedCommandStore = PackCommandGrantStore(File(dir, "mixed-command-grants.json"))
        val mixedToolStore = PackToolPermissionStore(File(dir, "mixed-tool-permissions.json"))
        val mixedAuthority = HostPackCommandAuthority(mixedCommandStore, mixedToolStore)
        assertTrue(mixedCommandStore.setCommandEnabled(mixedRef, mixedManifest, "add", true))
        assertFalse(mixedAuthority.isCommandGranted(mixedRef, mixedManifest, "add", "s"))
        assertTrue(mixedToolStore.setWriteToolEnabled(mixedRef, mixedManifest, "demo_write", true))
        assertTrue(mixedAuthority.isCommandGranted(mixedRef, mixedManifest, "add", "s"))

        // Read-only aliases never satisfy the command grant by themselves.
        val readManifest = PackFixtures.manifest(toolName = "demo_read", isWrite = false)
        val readRef = PackFixtures.ref(readManifest)
        val readCommandStore = PackCommandGrantStore(File(dir, "read-command-grants.json"))
        val readToolStore = PackToolPermissionStore(File(dir, "read-tool-permissions.json"))
        val readAuthority = HostPackCommandAuthority(readCommandStore, readToolStore)
        assertFalse(readAuthority.isCommandGranted(readRef, readManifest, "add", "s"))
        assertTrue(readCommandStore.setCommandEnabled(readRef, readManifest, "add", true))
        assertTrue(readAuthority.isCommandGranted(readRef, readManifest, "add", "s"))
    }

    @Test
    fun authorityFailsClosedOnCorruptStoresAndUnloadedSnapshots() {
        val dir = temp.newFolder("authority-fail-closed")
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val commandFile = File(dir, "command-grants.json")
        val toolFile = File(dir, "tool-permissions.json")
        val commandStore = PackCommandGrantStore(commandFile)
        val toolStore = PackToolPermissionStore(toolFile)
        assertTrue(commandStore.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(toolStore.setWriteToolEnabled(ref, manifest, "demo_write", true))

        // Fresh instances have an empty published snapshot until ensureLoaded:
        // authority checks never read disk or take the store locks.
        val coldCommand = PackCommandGrantStore(commandFile)
        val coldTool = PackToolPermissionStore(toolFile)
        val coldAuthority = HostPackCommandAuthority(coldCommand, coldTool)
        assertFalse(coldAuthority.isCommandGranted(ref, manifest, "add", "s"))
        coldCommand.ensureLoaded()
        assertFalse("tool snapshot still unloaded", coldAuthority.isCommandGranted(ref, manifest, "add", "s"))
        coldTool.ensureLoaded()
        assertTrue(coldAuthority.isCommandGranted(ref, manifest, "add", "s"))

        // Corrupt command grant file -> fail closed.
        val corruptCommandDir = temp.newFolder("corrupt-command")
        val corruptCommandFile = File(corruptCommandDir, "command-grants.json")
        corruptCommandFile.writeText("not-json", Charsets.UTF_8)
        val corruptCommandStore = PackCommandGrantStore(corruptCommandFile)
        corruptCommandStore.ensureLoaded()
        val corruptAuthority = HostPackCommandAuthority(corruptCommandStore, coldTool)
        assertFalse(corruptAuthority.isCommandGranted(ref, manifest, "add", "s"))
        assertEquals(
            "COMMAND_GRANT_STORE_UNAVAILABLE",
            corruptCommandStore.view(ref, manifest, "add").reason,
        )

        // Corrupt tool permission file -> fail closed for write aliases.
        val corruptToolDir = temp.newFolder("corrupt-tool")
        val corruptToolFile = File(corruptToolDir, "tool-permissions.json")
        corruptToolFile.writeText("not-json", Charsets.UTF_8)
        val corruptToolStore = PackToolPermissionStore(corruptToolFile)
        corruptToolStore.ensureLoaded()
        val corruptToolAuthority = HostPackCommandAuthority(coldCommand, corruptToolStore)
        assertFalse(corruptToolAuthority.isCommandGranted(ref, manifest, "add", "s"))

        // Corrupt tool revocation journal -> fail closed.
        val corruptJournalDir = temp.newFolder("corrupt-tool-journal")
        val journalToolFile = File(corruptJournalDir, "tool-permissions.json")
        val journalStore = PackToolPermissionStore(journalToolFile)
        assertTrue(journalStore.setWriteToolEnabled(ref, manifest, "demo_write", true))
        File(corruptJournalDir, "tool-permissions-revocations.json").writeText("{", Charsets.UTF_8)
        val unreadableJournalStore = PackToolPermissionStore(journalToolFile)
        unreadableJournalStore.ensureLoaded()
        val journalAuthority = HostPackCommandAuthority(coldCommand, unreadableJournalStore)
        assertFalse(journalAuthority.isCommandGranted(ref, manifest, "add", "s"))
    }

    @Test
    fun toolPermissionSnapshotPublishesOnMutationAndFailsClosedOnCorruption() {
        val dir = temp.newFolder("tool-snapshot")
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val file = File(dir, "tool-permissions.json")
        val store = PackToolPermissionStore(file)
        assertFalse(store.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))
        assertTrue(store.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
        assertTrue(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        store.removePack(PackFixtures.packId)
        assertFalse(store.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        val restarted = PackToolPermissionStore(file)
        assertFalse("unloaded snapshot denies by default", restarted.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
        restarted.ensureLoaded()
        assertTrue(restarted.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))

        val corruptDir = temp.newFolder("corrupt-tool-snapshot")
        val corruptFile = File(corruptDir, "tool-permissions.json")
        corruptFile.writeText("not-json", Charsets.UTF_8)
        val corrupt = PackToolPermissionStore(corruptFile)
        corrupt.ensureLoaded()
        assertFalse(corrupt.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
        assertFalse(corrupt.isWriteToolEnabled(ref, manifest, "demo_write"))
    }

    @Test
    fun toolPermissionSnapshotReadStaysLockFreeWhileWriteBlocked() {
        val file = File(temp.newFolder("tool-lockfree"), "tool-permissions.json")
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = PackToolPermissionStore(file) { target, content ->
            if (block.get()) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
            writeHostGrantFileAtomically(target, content)
        }
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        block.set(true)
        val writerExecutor = Executors.newSingleThreadExecutor()
        val readerExecutor = Executors.newSingleThreadExecutor()
        try {
            val writer = writerExecutor.submit<Boolean> {
                store.setWriteToolEnabled(ref, manifest, "demo_write", false)
            }
            assertTrue("writer must hold the store lock", entered.await(3, TimeUnit.SECONDS))
            val snapshotValue = readerExecutor.submit<Boolean> {
                store.isWriteToolEnabledSnapshot(ref, manifest, "demo_write")
            }.get(2, TimeUnit.SECONDS)
            assertTrue("snapshot read must not wait for the permission IO lock", snapshotValue)
            release.countDown()
            assertTrue(writer.get(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            readerExecutor.shutdownNow()
            writerExecutor.shutdownNow()
        }
        assertFalse(store.isWriteToolEnabledSnapshot(ref, manifest, "demo_write"))
    }

    @Test
    fun hostPackManagerLifecycleRevokesCommandGrantsOnCommitDisableUninstallAndReload() = runBlocking {
        val dir = temp.newFolder("host-lifecycle")
        val manifest = PackFixtures.manifest()
        val id = PackFixtures.packId
        val info1 = info(manifest, 'a', epoch = 1)
        val info2 = info(manifest, 'b', epoch = 2)
        val info3 = info(manifest, 'c', epoch = 3)
        val fake = FakePackManager(listOf(info1))
        val toolStore = PackToolPermissionStore(File(dir, "tool-permissions.json"))
        val commandFile = File(dir, "command-grants.json")
        val commandStore = PackCommandGrantStore(commandFile)
        val host = HostPackManager(fake, toolStore, commandStore)

        assertTrue(commandStore.setCommandEnabled(info1.ref, manifest, "add", true))
        assertTrue(commandStore.isCommandGrantedSnapshot(info1.ref, manifest, "add"))

        // Import/upgrade commits revoke command grants.
        fake.enqueueImport(info2)
        host.commitImport("token-1", PackGrant("a".repeat(64)))
        assertFalse(commandStore.isCommandGrantedSnapshot(info1.ref, manifest, "add"))
        assertFalse(commandStore.isCommandGrantedSnapshot(info2.ref, manifest, "add"))
        assertTrue(commandStore.setCommandEnabled(info2.ref, manifest, "add", true))

        // Disable and enable both revoke command grants.
        assertFalse(host.setEnabled(id, false).isError)
        assertFalse(commandStore.isCommandGrantedSnapshot(info2.ref, manifest, "add"))
        assertTrue(commandStore.setCommandEnabled(info2.ref, manifest, "add", true))
        assertFalse(host.setEnabled(id, true).isError)
        assertFalse(commandStore.isCommandGrantedSnapshot(info2.ref, manifest, "add"))

        // Uninstall revokes command grants.
        fake.add(info2)
        assertTrue(commandStore.setCommandEnabled(info2.ref, manifest, "add", true))
        host.uninstall(id)
        assertFalse(commandStore.isCommandGrantedSnapshot(info2.ref, manifest, "add"))
        val afterUninstall = PackCommandGrantStore(commandFile)
        afterUninstall.ensureLoaded()
        assertFalse(afterUninstall.isCommandGrantedSnapshot(info2.ref, manifest, "add"))

        // Reload commit revokes command grants as well.
        fake.add(info2)
        assertTrue(commandStore.setCommandEnabled(info2.ref, manifest, "add", true))
        fake.enqueueImport(info3)
        val committed = host.commitImportForReload(
            "token-2",
            PackGrant("a".repeat(64)),
            currentInstall = info2,
        )
        assertEquals(info3, committed)
        assertFalse(commandStore.isCommandGrantedSnapshot(info2.ref, manifest, "add"))
        assertFalse(commandStore.isCommandGrantedSnapshot(info3.ref, manifest, "add"))
        val restarted = PackCommandGrantStore(commandFile)
        restarted.ensureLoaded()
        assertFalse(restarted.isCommandGrantedSnapshot(info3.ref, manifest, "add"))
    }

    @Test
    fun hostPackManagerEventReaderForwardsAndFailsClosedWhenDelegateMissing() {
        val dir = temp.newFolder("host-event-reader")
        val toolStore = PackToolPermissionStore(File(dir, "tool-permissions.json"))
        val event = DiagnosticEvent(
            timestampEpochMs = 10L,
            level = PackLogLevel.INFO,
            message = "pack event",
            packRef = PackFixtures.ref(),
        )

        val missing = HostPackManager(FakePackManager(), toolStore)
        val readFailure = assertThrows(PackException::class.java) {
            missing.readEvents(null, 10)
        }
        assertEquals(PackErrorCode.INTERNAL, readFailure.diagnostic.code)
        val hasPackFailure = assertThrows(PackException::class.java) {
            missing.hasPack(PackFixtures.packId)
        }
        assertEquals(PackErrorCode.INTERNAL, hasPackFailure.diagnostic.code)

        val delegate = EventReaderDelegate(
            events = listOf(event),
            packs = setOf(PackFixtures.packId),
        )
        val host = HostPackManager(delegate, toolStore)
        assertEquals(listOf(event), host.readEvents(null, 10))
        assertEquals(listOf(event), host.readEvents(PackFixtures.packId, 5))
        assertTrue(host.hasPack(PackFixtures.packId))
        assertFalse(host.hasPack(PackId.require("missing.pack")))
    }

    @Test
    fun packHostEventReaderReturnsResolvedInstanceWithoutConstructingManager() {
        val dir = temp.newFolder("packhost-event-reader")
        val absentPacksRoot = File(dir, "packs-absent")
        val toolStore = PackToolPermissionStore(File(dir, "tool-permissions.json"))
        val commandStore = PackCommandGrantStore(File(dir, "command-grants.json"))
        val registry = PackRegistry()
        try {
            PackHost.installForTest(
                environment = FakePackHostEnvironment(absentPacksRoot),
                manager = null,
                registry = registry,
                toolPermissions = toolStore,
                commandGrants = commandStore,
            )
            assertNull(PackHost.eventReader())
            assertFalse("eventReader must not construct the manager", absentPacksRoot.exists())

            val noEventDelegate = HostPackManager(FakePackManager(), toolStore)
            PackHost.installForTest(
                environment = FakePackHostEnvironment(absentPacksRoot),
                manager = noEventDelegate,
                registry = registry,
                toolPermissions = toolStore,
                commandGrants = commandStore,
            )
            val reader = PackHost.eventReader()
            assertNotNull(reader)
            assertSame(noEventDelegate, reader)
            assertThrows(PackException::class.java) { reader!!.readEvents(null, 5) }

            val event = DiagnosticEvent(
                timestampEpochMs = 11L,
                level = PackLogLevel.WARN,
                message = "host event",
                packRef = PackFixtures.ref(),
            )
            val delegate = EventReaderDelegate(listOf(event), setOf(PackFixtures.packId))
            val host = HostPackManager(delegate, toolStore)
            PackHost.installForTest(
                environment = FakePackHostEnvironment(absentPacksRoot),
                manager = host,
                registry = registry,
                toolPermissions = toolStore,
                commandGrants = commandStore,
            )
            val hostReader = PackHost.eventReader()
            assertSame(host, hostReader)
            assertEquals(listOf(event), hostReader!!.readEvents(null, 10))
            assertTrue(hostReader.hasPack(PackFixtures.packId))
            assertFalse(hostReader.hasPack(PackId.require("other.pack")))
        } finally {
            PackHost.resetForTest()
            registry.close()
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun info(manifest: PackManifest, revisionChar: Char, epoch: Long): PackInfo =
        PackInfo(
            ref = PackFixtures.ref(
                manifest,
                revision = RevisionId.require(revisionChar.toString().repeat(64)),
                epoch = epoch,
            ),
            manifest = manifest,
            state = PackState.ENABLED,
            installedAtEpochMs = epoch,
        )

    private class EventReaderDelegate(
        private val events: List<DiagnosticEvent>,
        private val packs: Set<PackId>,
    ) : PackManager by FakePackManager(), PackEventReader {
        override fun readEvents(id: PackId?, limit: Int): List<DiagnosticEvent> =
            if (limit <= 0) emptyList() else events.take(limit)

        override fun hasPack(id: PackId): Boolean = id in packs
    }
}
