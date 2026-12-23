package io.legado.app.help.pack

import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.api.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

class PackCommandGrantStoreTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val manifest: PackManifest = PackFixtures.manifest()

    private fun newFile(name: String = "command-grants.json"): File =
        File(temp.newFolder(), name)

    @Test
    fun storeDefaultsToEmptyAndDeniesAllCommands() {
        val file = newFile()
        val store = PackCommandGrantStore(file)
        val ref = PackFixtures.ref(manifest)

        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val defaultView = store.view(ref, manifest, "add")
        assertFalse(defaultView.enabled)
        assertEquals(null, defaultView.reason)

        store.ensureLoaded()
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        val undeclared = store.view(ref, manifest, "missing_cmd")
        assertFalse(undeclared.enabled)
        assertEquals("COMMAND_NOT_DECLARED", undeclared.reason)
        assertFalse(store.setCommandEnabled(ref, manifest, "missing_cmd", true))
        assertFalse(file.exists())

        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(file.isFile)
    }

    @Test
    fun grantPersistsAcrossRestartAndBindsRevisionEpochPermissionHashAndMappingDigest() {
        val file = newFile()
        val store = PackCommandGrantStore(file)
        val ref = PackFixtures.ref(manifest)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val view = store.view(ref, manifest, "add")
        assertTrue(view.enabled)
        assertEquals(null, view.reason)

        // A fresh instance has an empty published snapshot until ensureLoaded:
        // snapshot checks never touch disk or the store lock.
        val restarted = PackCommandGrantStore(file)
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        restarted.ensureLoaded()
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(restarted.view(ref, manifest, "add").enabled)

        val otherRevision = ref.copy(revision = RevisionId.require("b".repeat(64)))
        assertFalse(restarted.isCommandGrantedSnapshot(otherRevision, manifest, "add"))
        assertEquals("COMMAND_GRANT_BINDING_MISMATCH", restarted.view(otherRevision, manifest, "add").reason)

        val otherEpoch = ref.copy(epoch = ref.epoch + 1)
        assertFalse(restarted.isCommandGrantedSnapshot(otherEpoch, manifest, "add"))
        assertEquals("COMMAND_GRANT_BINDING_MISMATCH", restarted.view(otherEpoch, manifest, "add").reason)

        val changedPermission = manifest.copy(
            capabilities = manifest.capabilities - PackCapability.CRYPTO,
        )
        assertFalse(restarted.isCommandGrantedSnapshot(ref, changedPermission, "add"))
        assertEquals("COMMAND_GRANT_BINDING_MISMATCH", restarted.view(ref, changedPermission, "add").reason)

        val renamedAlias = manifest.copy(
            mcpTools = listOf(toolSpec("demo_add_renamed", "add", false)),
        )
        assertFalse(restarted.isCommandGrantedSnapshot(ref, renamedAlias, "add"))
        assertEquals("COMMAND_GRANT_BINDING_MISMATCH", restarted.view(ref, renamedAlias, "add").reason)

        // The original binding is untouched by the failed checks.
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(restarted.view(ref, manifest, "add").enabled)
    }

    @Test
    fun mappingDigestCoversComponentAndSortedAliases() {
        val base = PackFixtures.manifest()
        val digest = packCommandMappingDigest(base, "add")
        assertTrue(digest.matches(Regex("[0-9a-f]{64}")))

        val aliasA = toolSpec("tool_a", "add", false)
        val aliasB = toolSpec("tool_b", "add", true)
        val ordered = base.copy(mcpTools = listOf(aliasA, aliasB))
        val reordered = base.copy(mcpTools = listOf(aliasB, aliasA))
        assertEquals(
            "aliases must be sorted before hashing",
            packCommandMappingDigest(ordered, "add"),
            packCommandMappingDigest(reordered, "add"),
        )
        assertEquals(
            "manifest permission digest must stay equal for the same alias set",
            ordered.permissions.digest(),
            reordered.permissions.digest(),
        )

        val file = newFile()
        val store = PackCommandGrantStore(file)
        val ref = PackFixtures.ref(ordered)
        assertTrue(store.setCommandEnabled(ref, ordered, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, reordered, "add"))

        val extraAlias = ordered.copy(mcpTools = ordered.mcpTools + toolSpec("tool_c", "add", false))
        assertTrue(packCommandMappingDigest(extraAlias, "add") != packCommandMappingDigest(ordered, "add"))
        assertFalse(store.isCommandGrantedSnapshot(ref, extraAlias, "add"))

        // Same permission digest (component is not part of it) but a different
        // component changes the mapping digest and invalidates the grant.
        val movedComponent = ordered.copy(
            components = ordered.components + ComponentSpec.Js(
                "second",
                RelativePath.require("second.js"),
            ),
            commands = ordered.commands.map { command ->
                if (command.name == "add") command.copy(componentId = "second") else command
            },
        )
        assertEquals(ordered.permissions.digest(), movedComponent.permissions.digest())
        assertTrue(
            packCommandMappingDigest(movedComponent, "add") !=
                packCommandMappingDigest(ordered, "add"),
        )
        assertFalse(store.isCommandGrantedSnapshot(ref, movedComponent, "add"))
        assertEquals(
            "COMMAND_GRANT_BINDING_MISMATCH",
            store.view(ref, movedComponent, "add").reason,
        )

        // Commands with the same component and no aliases differ by name.
        assertTrue(
            packCommandMappingDigest(base, "route_echo") !=
                packCommandMappingDigest(base, "selftest"),
        )
    }

    @Test
    fun revokeSingleCommandPersistsAndLeavesOtherCommandsEnabled() {
        val file = newFile()
        val store = PackCommandGrantStore(file)
        val ref = PackFixtures.ref(manifest)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.setCommandEnabled(ref, manifest, "source_echo", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        assertTrue(store.setCommandEnabled(ref, manifest, "add", false))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        assertFalse(store.view(ref, manifest, "add").enabled)
        assertTrue(store.view(ref, manifest, "source_echo").enabled)

        val restarted = PackCommandGrantStore(file)
        restarted.ensureLoaded()
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        // Re-granting after a revocation receives a generation newer than the
        // revocation record and survives another restart.
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val restartedAgain = PackCommandGrantStore(file)
        restartedAgain.ensureLoaded()
        assertTrue(restartedAgain.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(restartedAgain.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        // Disabling an already-disabled command is an idempotent success.
        assertTrue(store.setCommandEnabled(ref, manifest, "selftest", false))
        assertTrue(store.setCommandEnabled(ref, manifest, "add", false))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
    }

    @Test
    fun removePackRevokesAllCommandsAndJournalPreventsStaleFileResurrection() {
        val dir = temp.newFolder("resurrect")
        val file = File(dir, "command-grants.json")
        val blockMainWrite = AtomicBoolean(false)
        val store = PackCommandGrantStore(file) { target, content ->
            if (blockMainWrite.get() && target.name == "command-grants.json") {
                throw IllegalStateException("main grants write blocked")
            }
            writeHostGrantFileAtomically(target, content)
        }
        val ref = PackFixtures.ref(manifest)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.setCommandEnabled(ref, manifest, "source_echo", true))
        val staleGrants = file.readText(Charsets.UTF_8)

        // Journal write succeeds while the stale grants file cannot be
        // rewritten; the revocation must still hold across a restart.
        blockMainWrite.set(true)
        store.removePack(PackFixtures.packId)
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        assertEquals("stale grants file is expected to remain", staleGrants, file.readText(Charsets.UTF_8))
        assertTrue(File(dir, "command-grants-revocations.json").isFile)

        blockMainWrite.set(false)
        val restarted = PackCommandGrantStore(file)
        restarted.ensureLoaded()
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        assertFalse(restarted.view(ref, manifest, "add").enabled)

        // Explicit re-grant creates a fresh generation above the journal.
        assertTrue(restarted.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        val restartedAgain = PackCommandGrantStore(file)
        restartedAgain.ensureLoaded()
        assertTrue(restartedAgain.isCommandGrantedSnapshot(ref, manifest, "add"))
    }

    @Test
    fun corruptGrantJournalOrTombstoneFileFailsClosed() {
        val ref = PackFixtures.ref(manifest)

        val corruptMain = File(temp.newFolder(), "command-grants.json")
        corruptMain.writeText("not-json", Charsets.UTF_8)
        val mainStore = PackCommandGrantStore(corruptMain)
        mainStore.ensureLoaded()
        assertFalse(mainStore.isCommandGrantedSnapshot(ref, manifest, "add"))
        val mainView = mainStore.view(ref, manifest, "add")
        assertFalse(mainView.enabled)
        assertEquals("COMMAND_GRANT_STORE_UNAVAILABLE", mainView.reason)
        assertFalse(mainStore.setCommandEnabled(ref, manifest, "add", true))
        assertEquals("not-json", corruptMain.readText(Charsets.UTF_8))

        val journalDir = temp.newFolder("bad-journal")
        File(journalDir, "command-grants-revocations.json").writeText("{", Charsets.UTF_8)
        val journalStore = PackCommandGrantStore(File(journalDir, "command-grants.json"))
        journalStore.ensureLoaded()
        assertFalse(journalStore.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals("COMMAND_GRANT_STORE_UNAVAILABLE", journalStore.view(ref, manifest, "add").reason)
        assertFalse(journalStore.setCommandEnabled(ref, manifest, "add", true))

        val tombstoneDir = temp.newFolder("bad-tombstone")
        File(tombstoneDir, "command-grants-undurable.json").writeText("[]", Charsets.UTF_8)
        val tombstoneStore = PackCommandGrantStore(File(tombstoneDir, "command-grants.json"))
        tombstoneStore.ensureLoaded()
        assertFalse(tombstoneStore.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "COMMAND_GRANT_STORE_UNAVAILABLE",
            tombstoneStore.view(ref, manifest, "add").reason,
        )
        assertFalse(tombstoneStore.setCommandEnabled(ref, manifest, "add", true))
    }

    @Test
    fun undurableRevocationThrowsAndDeniesInProcessUntilExplicitGrant() {
        val dir = temp.newFolder("undurable")
        val file = File(dir, "command-grants.json")
        val store = PackCommandGrantStore(file)
        val ref = PackFixtures.ref(manifest)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))

        // Block every durable channel: journal, main file, delete and tombstone.
        File(dir, "command-grants.json.tmp").mkdirs()
        File(dir, "command-grants-revocations.json.tmp").mkdirs()
        File(dir, "command-grants-undurable.json.tmp").mkdirs()
        file.delete()
        file.mkdirs()
        File(file, "occupied").writeText("x")

        val failure = assertThrows(PackException::class.java) {
            store.removePack(PackFixtures.packId)
        }
        assertEquals(io.legado.pack.api.PackErrorCode.IO_FAILED, failure.diagnostic.code)
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val deniedView = store.view(ref, manifest, "add")
        assertFalse(deniedView.enabled)
        assertEquals("COMMAND_GRANT_REVOKED", deniedView.reason)

        // Repair the filesystem: an explicit grant clears the in-process
        // undurable revocation and persists again.
        File(file, "occupied").delete()
        file.delete()
        File(dir, "command-grants.json.tmp").delete()
        File(dir, "command-grants-revocations.json.tmp").delete()
        File(dir, "command-grants-undurable.json.tmp").delete()
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(store.view(ref, manifest, "add").enabled)
        val restarted = PackCommandGrantStore(file)
        restarted.ensureLoaded()
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
    }

    @Test
    fun snapshotReadsStayLockFreeWhileStoreWriteIsBlocked() {
        val file = newFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = PackCommandGrantStore(file) { target, content ->
            if (block.get()) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
            writeHostGrantFileAtomically(target, content)
        }
        val ref = PackFixtures.ref(manifest)
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))

        block.set(true)
        val writerExecutor = Executors.newSingleThreadExecutor()
        val readerExecutor = Executors.newSingleThreadExecutor()
        try {
            val writer = writerExecutor.submit<Boolean> {
                store.setCommandEnabled(ref, manifest, "source_echo", true)
            }
            assertTrue("writer must hold the store lock", entered.await(3, TimeUnit.SECONDS))

            // A snapshot read from another thread must complete while the
            // store's IO lock is held and the write has not published yet.
            val oldGrant = readerExecutor.submit<Boolean> {
                store.isCommandGrantedSnapshot(ref, manifest, "add")
            }.get(2, TimeUnit.SECONDS)
            assertTrue(oldGrant)
            val pendingGrant = readerExecutor.submit<Boolean> {
                store.isCommandGrantedSnapshot(ref, manifest, "source_echo")
            }.get(2, TimeUnit.SECONDS)
            assertFalse(pendingGrant)

            release.countDown()
            assertTrue(writer.get(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            readerExecutor.shutdownNow()
            writerExecutor.shutdownNow()
        }
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
    }

    private fun toolSpec(name: String, command: String, isWrite: Boolean): ToolSpec =
        ToolSpec(
            name = name,
            command = command,
            description = "demo tool",
            inputSchema = PackFixtures.schema(),
            isWrite = isWrite,
        )
}
