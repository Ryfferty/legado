package io.legado.app.help.pack

import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counterexamples for two defects of [PackCommandGrantStore] reported by the
 * batch9 W4-A review.
 *
 * F1 (fail-open): the loader kept only the first 2048 scopes of the revocation
 * journal and of the tombstone file and silently dropped the rest, although
 * every pack-wide and every command scope of the maximum number of packs is a
 * legal scope. A revoked command whose record sat behind the cut-off was
 * granted again after a restart by the grants file. A file beyond the legal
 * capacity, or one holding a record that cannot be read, must fail the store
 * closed as a whole and must not be rebuilt from the part memory still holds.
 *
 * B3 (grant lost): a journal-durable revocation forgot the scope's tombstone in
 * memory but left it in the tombstone file. An explicit grant made later in the
 * same process succeeded there and was denied again after the next restart.
 *
 * F2-1 (re-grant after a failed clear): an explicit grant wrote its record to
 * the grants file first and cleared the tombstone second. When the clear
 * failed after removing the previous tombstone file, only memory was rolled
 * back: the grants file kept the new record, the journal held nothing newer,
 * and the command was granted after the next restart.
 *
 * F1-2 (stale grants file at a full journal): a revocation the full journal
 * cannot record was carried by the grants file alone. An older copy of the
 * grants file brought back later held the command's record with nothing left
 * to outrank or deny it.
 *
 * r4, four further counterexamples of the same store:
 *
 * - every recovery of a failed tombstone clear fails (tombstone lost, journal
 *   and grants file unwritable): the grant record already in the grants file
 *   came back after a restart;
 * - a full journal and no writable (or already full) tombstone: the red card
 *   left no record that an older copy of the grants file could not undo;
 * - a journal that fails for an IO reason, not for capacity: the revocation
 *   was carried by the grants file alone, as in F1-2;
 * - N-1: clearing a pack-wide tombstone by granting one command brought the
 *   other commands' records of the same pack back to life.
 *
 * r5, three counterexamples of the store closed with every channel of a
 * durable denial record unavailable while the grants file itself could still
 * be rewritten. Rewriting or deleting that file only changes the copy that
 * exists now; an older copy brought back later held the command's record with
 * nothing left to deny it:
 *
 * - a failed clear of the tombstone after the grant's own write went through,
 *   with the tombstone lost and the journal and the overflow file blocked: the
 *   grant came back with an older copy of the grants file;
 * - a full journal with the tombstone and the overflow file blocked: the
 *   red card left no record that an older copy of the grants file could not
 *   undo;
 * - a journal that fails for an Io reason with the tombstone and the overflow
 *   file already full: the revocation was carried by the grants file alone.
 *
 * In each of them the store must now close as a whole: nothing is granted
 * and nothing can be granted until the state is repaired by hand. The marker
 * file that closes it (`command-grants-unavailable.json`) stands next to the
 * grants file and is neither removed nor rewritten by the store.
 *
 * The state files are written directly, so the cases do not depend on the
 * store's own writer, and every case is judged by a freshly opened store.
 */
class PackCommandGrantStoreCapacityCounterexampleTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val manifest: PackManifest = PackFixtures.manifest()
    private val ref: PackRef = PackFixtures.ref(manifest)
    private val packKey: String = PackFixtures.packId.value

    @Test
    fun oversizedJournalAndTombstoneFailClosedWithoutSilentTruncation() {
        val addScope = "$packKey/add"
        val midScope = "$packKey/source_echo"

        // Control: without a journal and without a tombstone the hand-written
        // record is honored, so the denials below are attributable to those
        // two files and not to a broken fixture.
        val control = temp.newFolder("control")
        write(control, MAIN_FILE, grants("add" to 1L))
        assertTrue(reopen(control).isCommandGrantedSnapshot(ref, manifest, "add"))

        // (1) 3000 journal scopes: past the former 2048 cut-off, inside the
        // legal capacity. The last scope carries generation 5 against the
        // generation-4 record in the grants file.
        val filler = fillerScopes(3_000 - 2).map { it to 1L }
        val journalEntries = filler.take(2_500) +
            listOf(midScope to 3L) +
            filler.drop(2_500) +
            listOf(addScope to 5L)
        assertEquals(3_000, journalEntries.size)
        assertEquals(addScope, journalEntries.last().first)
        val oversizedJournal = temp.newFolder("journal-3000")
        write(oversizedJournal, JOURNAL_FILE, journalText(journalEntries))
        write(oversizedJournal, MAIN_FILE, grants("add" to 4L, "source_echo" to 2L))
        val fromJournal = reopen(oversizedJournal)
        assertRevokedAfterRestart(fromJournal, "add")
        assertRevokedAfterRestart(fromJournal, "source_echo")

        // (2) The whole legal space loads in full: every pack-wide scope plus
        // every command scope of 512 packs. The last entry still counts and
        // the store stays usable at the boundary.
        val atCapacityEntries = fillerScopes(LEGAL_SCOPE_CAPACITY - 1).map { it to 1L } +
            listOf(addScope to 2L)
        assertEquals(LEGAL_SCOPE_CAPACITY, atCapacityEntries.size)
        val legalDir = temp.newFolder("journal-legal-capacity")
        write(legalDir, JOURNAL_FILE, journalText(atCapacityEntries))
        write(legalDir, MAIN_FILE, grants("add" to 1L, "source_echo" to 1L))
        val atCapacity = reopen(legalDir)
        assertFalse(atCapacity.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals("COMMAND_GRANT_REVOKED", atCapacity.view(ref, manifest, "add").reason)
        assertTrue(atCapacity.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        // A revocation that would push the journal past its capacity must not
        // write a file the loader would reject or truncate: the journal stays
        // as it is and the revocation is carried by the grants file.
        val journalAtCapacity = File(legalDir, JOURNAL_FILE).readText(Charsets.UTF_8)
        assertTrue(atCapacity.setCommandEnabled(ref, manifest, "source_echo", false))
        assertEquals(
            "journal unchanged by the revocation that does not fit",
            journalAtCapacity,
            File(legalDir, JOURNAL_FILE).readText(Charsets.UTF_8),
        )
        assertFalse(atCapacity.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        assertFalse(reopen(legalDir).isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        // Re-granting a journalled scope needs no new journal entry.
        assertTrue(atCapacity.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(reopen(legalDir).isCommandGrantedSnapshot(ref, manifest, "add"))

        // (3) 3000 tombstoned scopes with the revoked command last, against a
        // generation-1 record in the grants file.
        val tombstonedScopes = fillerScopes(3_000 - 1) + listOf(addScope)
        assertEquals(3_000, tombstonedScopes.size)
        val oversizedTombstone = temp.newFolder("tombstone-3000")
        write(oversizedTombstone, TOMBSTONE_FILE, tombstoneText(tombstonedScopes))
        write(oversizedTombstone, MAIN_FILE, grants("add" to 1L))
        assertRevokedAfterRestart(reopen(oversizedTombstone), "add")

        // (4) A tombstone that fills the whole legal space loads in full and
        // the last entry still denies; an explicit grant clears it.
        val tombstoneAtCapacity = fillerScopes(LEGAL_SCOPE_CAPACITY - 1) + listOf(addScope)
        assertEquals(LEGAL_SCOPE_CAPACITY, tombstoneAtCapacity.size)
        val legalTombstoneDir = temp.newFolder("tombstone-legal-capacity")
        write(legalTombstoneDir, TOMBSTONE_FILE, tombstoneText(tombstoneAtCapacity))
        write(legalTombstoneDir, MAIN_FILE, grants("add" to 1L))
        val fromTombstone = reopen(legalTombstoneDir)
        assertFalse(fromTombstone.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals("COMMAND_GRANT_REVOKED", fromTombstone.view(ref, manifest, "add").reason)
        assertTrue(fromTombstone.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(reopen(legalTombstoneDir).isCommandGrantedSnapshot(ref, manifest, "add"))

        // (5) Beyond the legal capacity neither file is truncated: the state
        // is rejected as a whole, nothing is granted and nothing is written.
        val beyondCapacity = fillerScopes(BEYOND_LEGAL_CAPACITY)
        val tooLargeJournal = temp.newFolder("journal-beyond-capacity")
        write(tooLargeJournal, JOURNAL_FILE, journalText(beyondCapacity.map { it to 1L }))
        write(tooLargeJournal, MAIN_FILE, grants("add" to 1L))
        assertStoreUnavailable(tooLargeJournal, JOURNAL_FILE, MAIN_FILE)

        val tooLargeTombstone = temp.newFolder("tombstone-beyond-capacity")
        write(tooLargeTombstone, TOMBSTONE_FILE, tombstoneText(beyondCapacity))
        write(tooLargeTombstone, MAIN_FILE, grants("add" to 1L))
        assertStoreUnavailable(tooLargeTombstone, TOMBSTONE_FILE, MAIN_FILE)

        // (6) A journal entry that is not a positive generation is a corrupt
        // journal, never a revocation that may be dropped: dropping it would
        // hand the command back to the grants file.
        val malformedGenerations = listOf("0", "-1", "\"x\"", "null", "{}", "1.5")
        malformedGenerations.forEachIndexed { index, malformed ->
            val dir = temp.newFolder("journal-malformed-$index")
            write(dir, JOURNAL_FILE, """{"revocations":{"$addScope":$malformed}}""")
            write(dir, MAIN_FILE, grants("add" to 1L))
            val store = reopen(dir)
            assertEquals(
                "generation $malformed must fail the journal closed",
                "COMMAND_GRANT_STORE_UNAVAILABLE",
                store.view(ref, manifest, "add").reason,
            )
            assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        }

        // (7) A rejected tombstone is not rebuilt from memory either. When a
        // later revocation can only be recorded by the tombstone, it fails
        // with a red card and the rejected file stays as it is: rewriting it
        // from the scopes still in memory would turn the unreadable state
        // into a readable one that grants what the rejected file denied.
        val otherManifest = manifest.copy(id = PackId.require("other.pack"))
        val otherRef = PackRef(otherManifest.id, ref.revision, ref.epoch)
        val rejected = FaultyGrants(temp.newFolder("tombstone-rejected"))
        val rejectedTombstone = tombstoneText(
            fillerScopes(BEYOND_LEGAL_CAPACITY - 1) + listOf("other.pack/add"),
        )
        val twoPacks = grantsFile(
            packKey to mapOf("add" to record(ref, manifest, "add", 1L)),
            "other.pack" to mapOf("add" to record(otherRef, otherManifest, "add", 1L)),
        )
        write(rejected.dir, TOMBSTONE_FILE, rejectedTombstone)
        write(rejected.dir, MAIN_FILE, twoPacks)
        rejected.store.ensureLoaded()
        assertEquals("COMMAND_GRANT_STORE_UNAVAILABLE", rejected.store.view(ref, manifest, "add").reason)
        assertFalse(rejected.store.isCommandGrantedSnapshot(otherRef, otherManifest, "add"))

        // The grants file can be neither rewritten nor deleted, so the
        // revocation has the tombstone channel left.
        rejected.breakGrantsFile()
        assertThrows(PackException::class.java) {
            rejected.store.removePack(PackFixtures.packId)
        }
        assertFalse(rejected.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "the rejected tombstone must not be rewritten",
            rejectedTombstone,
            rejected.tombstone.readText(Charsets.UTF_8),
        )

        // The failed write leaves the old grants file in place.
        rejected.repairGrantsFile()
        write(rejected.dir, MAIN_FILE, twoPacks)
        val afterRejected = reopen(rejected.dir)
        assertEquals("COMMAND_GRANT_STORE_UNAVAILABLE", afterRejected.view(ref, manifest, "add").reason)
        assertFalse(afterRejected.isCommandGrantedSnapshot(otherRef, otherManifest, "add"))
    }

    @Test
    fun journalDurableRevocationClearsDiskTombstoneSoRegrantSurvivesRestart() {
        // (1) Pack-wide tombstone, then a pack-wide journal-durable revocation.
        val packWide = FaultyGrants(temp.newFolder("pack-wide"))
        assertTrue(packWide.store.setCommandEnabled(ref, manifest, "add", true))

        // Journal blocked, grants file neither rewritable nor deletable: the
        // tombstone is the only durable record of this revocation.
        packWide.blockJournal.set(true)
        packWide.breakGrantsFile()
        packWide.store.removePack(PackFixtures.packId)
        assertEquals(tombstoneText(listOf(packKey)), packWide.tombstone.readText(Charsets.UTF_8))
        assertFalse(packWide.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The next revocation is journal-durable (disable and enable both call
        // removePack).
        packWide.blockJournal.set(false)
        packWide.store.removePack(PackFixtures.packId)
        assertTrue(packWide.journal.isFile)

        // Repair, then an explicit grant in the same process.
        packWide.repairGrantsFile()
        assertTrue(packWide.store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(packWide.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(packWide.store.view(ref, manifest, "add").enabled)

        // The grant must survive a restart instead of dying on the stale tombstone.
        val restarted = reopen(packWide.dir)
        assertTrue(
            "explicit grant must survive a restart",
            restarted.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        assertTrue(restarted.view(ref, manifest, "add").enabled)

        // (2) Command-level tombstone, then a single-command journal-durable
        // revocation.
        val singleCommand = FaultyGrants(temp.newFolder("single-command"))
        assertTrue(singleCommand.store.setCommandEnabled(ref, manifest, "add", true))
        singleCommand.blockJournal.set(true)
        singleCommand.breakGrantsFile()
        assertTrue(singleCommand.store.setCommandEnabled(ref, manifest, "add", false))
        assertEquals(
            tombstoneText(listOf("$packKey/add")),
            singleCommand.tombstone.readText(Charsets.UTF_8),
        )
        singleCommand.blockJournal.set(false)
        assertTrue(singleCommand.store.setCommandEnabled(ref, manifest, "add", false))
        assertTrue(singleCommand.journal.isFile)
        singleCommand.repairGrantsFile()
        assertTrue(singleCommand.store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(singleCommand.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        val restartedSingle = reopen(singleCommand.dir)
        assertTrue(
            "explicit grant must survive a restart",
            restartedSingle.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        assertTrue(restartedSingle.view(ref, manifest, "add").enabled)

        // (3) Fail closed: while the tombstone cannot be cleared on disk, the
        // explicit grant must not report success in this process or after a
        // restart; once it can be cleared, the grant holds.
        val blocked = FaultyGrants(temp.newFolder("tombstone-write-blocked"))
        assertTrue(blocked.store.setCommandEnabled(ref, manifest, "add", true))
        blocked.blockJournal.set(true)
        blocked.breakGrantsFile()
        blocked.store.removePack(PackFixtures.packId)
        blocked.blockJournal.set(false)
        blocked.store.removePack(PackFixtures.packId)
        blocked.repairGrantsFile()

        blocked.blockTombstone.set(true)
        assertFalse(
            "grant must be refused while the tombstone cannot be cleared",
            blocked.store.setCommandEnabled(ref, manifest, "add", true),
        )
        assertFalse(blocked.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(reopen(blocked.dir).isCommandGrantedSnapshot(ref, manifest, "add"))

        blocked.blockTombstone.set(false)
        assertTrue(blocked.store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(blocked.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(reopen(blocked.dir).isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(reopen(blocked.dir).view(ref, manifest, "add").enabled)
    }

    @Test
    fun tombstoneCleanupPartialWriteFailureNeverRegrantsAfterRestart() {
        // (1) A pack-wide tombstone on disk and a pack-wide journal revocation.
        val packWide = tombstonedAndJournalled(
            temp.newFolder("pack-wide-partial-clear"),
            command = null,
        )
        assertPartialTombstoneClearNeverRegrants(packWide)

        // (2) A single-command tombstone on disk and the command's journal
        // revocation.
        val singleCommand = tombstonedAndJournalled(
            temp.newFolder("single-command-partial-clear"),
            command = "add",
        )
        assertPartialTombstoneClearNeverRegrants(singleCommand)

        // (3) The tombstone alone denies the command: the journal holds no
        // entry for it and an older copy of the grants file, still holding
        // the record, is back in place.
        val tombstoneOnly = FaultyGrants(temp.newFolder("tombstone-only-partial-clear"))
        assertTrue(tombstoneOnly.store.setCommandEnabled(ref, manifest, "add", true))
        val staleGrants = tombstoneOnly.file.readText(Charsets.UTF_8)
        tombstoneOnly.blockJournal.set(true)
        tombstoneOnly.breakGrantsFile()
        tombstoneOnly.store.removePack(PackFixtures.packId)
        assertEquals(tombstoneText(listOf(packKey)), tombstoneOnly.tombstone.readText(Charsets.UTF_8))
        tombstoneOnly.repairGrantsFile()
        write(tombstoneOnly.dir, MAIN_FILE, staleGrants)
        assertFalse(tombstoneOnly.journal.exists())
        tombstoneOnly.blockJournal.set(false)
        assertRevokedAfterRestart(reopen(tombstoneOnly.dir), "add")
        assertPartialTombstoneClearNeverRegrants(tombstoneOnly)
    }

    @Test
    fun journalFullRevocationSurvivesStaleGrantsFileRestore() {
        // The journal holds one entry for every scope slot the loader accepts,
        // all of them other packs' scopes: it cannot record one more.
        val fullJournal = journalText(fillerScopes(LEGAL_SCOPE_CAPACITY).map { it to 1L })
        val staleGrants = grants("add" to 1L)

        // (1) Pack-wide revoke.
        val packWideDir = temp.newFolder("journal-full-pack-wide")
        write(packWideDir, JOURNAL_FILE, fullJournal)
        write(packWideDir, MAIN_FILE, staleGrants)
        val packWide = reopen(packWideDir)
        assertTrue(
            "granted before the revoke: the journal holds nothing on this pack",
            packWide.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        val packWideOutcome = runCatching {
            packWide.removePack(PackFixtures.packId)
        }.exceptionOrNull()
        assertRevokedOrRedCard(packWideOutcome)
        assertFalse(packWide.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "a full journal must not be written past its capacity",
            fullJournal,
            File(packWideDir, JOURNAL_FILE).readText(Charsets.UTF_8),
        )
        // The grants file as it was before the revoke comes back.
        write(packWideDir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(packWideDir), "add")

        // (2) Single-command revoke.
        val singleCommandDir = temp.newFolder("journal-full-single-command")
        write(singleCommandDir, JOURNAL_FILE, fullJournal)
        write(singleCommandDir, MAIN_FILE, staleGrants)
        val singleCommand = reopen(singleCommandDir)
        assertTrue(singleCommand.isCommandGrantedSnapshot(ref, manifest, "add"))
        val singleCommandOutcome = runCatching {
            singleCommand.setCommandEnabled(ref, manifest, "add", false)
        }.exceptionOrNull()
        assertRevokedOrRedCard(singleCommandOutcome)
        assertFalse(singleCommand.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(fullJournal, File(singleCommandDir, JOURNAL_FILE).readText(Charsets.UTF_8))
        write(singleCommandDir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(singleCommandDir), "add")
    }

    @Test
    fun tombstoneCleanupAllRecoveryFailureKeepsDenialAfterRestart() {
        // A pack-wide tombstone is the only record that denies `add`: there is
        // no journal, and the grants file still holds the command's record.
        val dir = temp.newFolder("all-recovery-failed")
        write(dir, TOMBSTONE_FILE, tombstoneText(listOf(packKey)))
        val staleGrants = grants("add" to 1L)
        write(dir, MAIN_FILE, staleGrants)
        val grants = FaultyGrants(dir)
        grants.store.ensureLoaded()
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The grant's own write of the grants file goes through. Every later
        // write of the grants file and every write of the journal fail, and a
        // tombstone write removes the previous tombstone file before it fails,
        // the way a replace that deletes its target first fails when the
        // publishing step does not complete.
        grants.mainWritesLeft.set(1)
        grants.blockJournal.set(true)
        grants.loseTombstoneOnWrite.set(true)

        assertFalse(grants.store.setCommandEnabled(ref, manifest, "add", true))
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(
            "the failed tombstone writes must have removed the tombstone file for this case to cover the lost-tombstone state",
            grants.tombstone.isFile,
        )

        // The grants file holds a grant record and nothing that was written to
        // deny it survives: a fresh store must nevertheless deny the command.
        val restarted = reopen(dir)
        assertRevokedAfterRestart(restarted, "add")

        // The refusal is not a dead end: once the fault is gone the explicit
        // grant holds across a restart.
        grants.mainWritesLeft.set(Int.MAX_VALUE)
        grants.blockJournal.set(false)
        grants.loseTombstoneOnWrite.set(false)
        assertTrue(restarted.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(reopen(dir).isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(reopen(dir).view(ref, manifest, "add").enabled)
    }

    @Test
    fun journalFullTombstoneUnavailableRevocationSurvivesStaleGrantsRestore() {
        // The journal holds one entry for every scope slot the loader accepts,
        // all of them other packs' scopes: it cannot record one more.
        val fullJournal = journalText(fillerScopes(LEGAL_SCOPE_CAPACITY).map { it to 1L })
        val staleGrants = grants("add" to 1L)

        // (1) The tombstone cannot be written, and the grants file can be
        // neither rewritten nor deleted.
        val unavailableDir = temp.newFolder("journal-full-tombstone-unavailable")
        write(unavailableDir, JOURNAL_FILE, fullJournal)
        write(unavailableDir, MAIN_FILE, staleGrants)
        val unavailable = FaultyGrants(unavailableDir)
        unavailable.store.ensureLoaded()
        assertTrue(
            "granted before the revoke: the journal holds nothing on this pack",
            unavailable.store.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        unavailable.blockTombstone.set(true)
        unavailable.breakGrantsFile()
        val unavailableFailure = assertThrows(PackException::class.java) {
            unavailable.store.removePack(PackFixtures.packId)
        }
        assertEquals(PackErrorCode.IO_FAILED, unavailableFailure.diagnostic.code)
        assertFalse(unavailable.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "a full journal must not be written past its capacity",
            fullJournal,
            unavailable.journal.readText(Charsets.UTF_8),
        )
        // The grants file as it was before the revoke comes back.
        unavailable.repairGrantsFile()
        write(unavailableDir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(unavailableDir), "add")

        // (2) The journal and the tombstone are both full: neither can take
        // the scope of this pack.
        val bothFullDir = temp.newFolder("journal-and-tombstone-full")
        val fullTombstone = tombstoneText(fillerScopes(LEGAL_SCOPE_CAPACITY))
        write(bothFullDir, JOURNAL_FILE, fullJournal)
        write(bothFullDir, TOMBSTONE_FILE, fullTombstone)
        write(bothFullDir, MAIN_FILE, staleGrants)
        val bothFull = reopen(bothFullDir)
        assertTrue(bothFull.isCommandGrantedSnapshot(ref, manifest, "add"))
        val bothFullFailure = assertThrows(PackException::class.java) {
            bothFull.removePack(PackFixtures.packId)
        }
        assertEquals(PackErrorCode.IO_FAILED, bothFullFailure.diagnostic.code)
        assertFalse(bothFull.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(fullJournal, File(bothFullDir, JOURNAL_FILE).readText(Charsets.UTF_8))
        assertEquals(fullTombstone, File(bothFullDir, TOMBSTONE_FILE).readText(Charsets.UTF_8))
        // The grants file as it was before the revoke comes back.
        write(bothFullDir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(bothFullDir), "add")
    }

    @Test
    fun packWideTombstoneGrantKeepsOtherCommandsRevoked() {
        val dir = temp.newFolder("pack-wide-tombstone-grant")
        // A pack-wide tombstone denies the whole pack; the grants file still
        // holds records of two of its commands.
        val staleGrants = grants("add" to 1L, "source_echo" to 1L)
        write(dir, MAIN_FILE, staleGrants)
        write(dir, TOMBSTONE_FILE, tombstoneText(listOf(packKey)))
        val store = reopen(dir)
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "source_echo"))

        // The explicit grant lifts the pack-wide denial for the granted
        // command alone; the other commands of the pack were never granted
        // again and must not come back with it.
        assertTrue(store.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        listOf("source_echo", "selftest").forEach { other ->
            assertFalse(
                "$other must stay revoked in-process",
                store.isCommandGrantedSnapshot(ref, manifest, other),
            )
            val view = store.view(ref, manifest, other)
            assertFalse(view.enabled)
            assertEquals("COMMAND_GRANT_REVOKED", view.reason)
        }

        val restarted = reopen(dir)
        assertTrue(restarted.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "source_echo"))
        assertFalse(restarted.isCommandGrantedSnapshot(ref, manifest, "selftest"))

        // The grants file as it was before the grant still holds the other
        // command's record. Brought back, it must not revive that command.
        write(dir, MAIN_FILE, staleGrants)
        val afterStale = reopen(dir)
        assertFalse(
            "source_echo must stay revoked after a stale grants file comes back",
            afterStale.isCommandGrantedSnapshot(ref, manifest, "source_echo"),
        )
        assertTrue(afterStale.isCommandGrantedSnapshot(ref, manifest, "add"))
    }

    @Test
    fun journalIoFailureRevocationSurvivesStaleGrantsRestore() {
        val dir = temp.newFolder("journal-io-failure")
        val staleGrants = grants("add" to 1L)
        write(dir, MAIN_FILE, staleGrants)
        val grants = FaultyGrants(dir)
        grants.store.ensureLoaded()
        assertTrue(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The journal write fails, for an IO reason and not for capacity: the
        // journal has room for the scope. The grants file can be written.
        grants.blockJournal.set(true)
        grants.store.removePack(PackFixtures.packId)
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The grants file as it was before the revoke comes back.
        write(dir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(dir), "add")
    }

    @Test
    fun grantCleanupWithoutAnyDenialChannelLocksStoreClosed() {
        // A pack-wide tombstone is the only record that denies `add`: there is
        // no journal, and the grants file still holds the command's record.
        val dir = temp.newFolder("grant-cleanup-without-denial-channel")
        write(dir, TOMBSTONE_FILE, tombstoneText(listOf(packKey)))
        val staleGrants = grants("add" to 1L)
        write(dir, MAIN_FILE, staleGrants)
        val grants = FaultyGrants(dir)
        grants.store.ensureLoaded()
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The grant's own write of the grants file goes through, and so does
        // every later write of it. The journal and the overflow file cannot be
        // written at all, and a tombstone write removes the previous tombstone
        // file before it fails, the way a replace that deletes its target
        // first fails when the publishing step does not complete. No denial
        // record of the command can be made durable, before or after the
        // grant.
        grants.loseTombstoneOnWrite.set(true)
        grants.blockJournal.set(true)
        grants.blockOverflow.set(true)

        assertFalse(grants.store.setCommandEnabled(ref, manifest, "add", true))
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(
            "the failed tombstone writes must have removed the tombstone file for this case to cover the lost-tombstone state",
            grants.tombstone.isFile,
        )

        // The grants file as it was before the grant comes back: it holds the
        // command's record and nothing that was written to deny it survives. A
        // fresh store must nevertheless deny the command, and close as a whole
        // rather than trust the records it can still read.
        write(dir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(dir), "add")
        assertTrue(
            "the store must be closed by its lockout marker file",
            File(dir, "command-grants-unavailable.json").isFile,
        )
    }

    @Test
    fun journalFullTombstoneAndOverflowBlockedLocksStoreClosed() {
        // The journal holds one entry for every scope slot the loader accepts,
        // all of them other packs' scopes: it cannot record one more. No
        // tombstone and no overflow file exists yet.
        val dir = temp.newFolder("journal-full-tombstone-and-overflow-blocked")
        val fullJournal = journalText(fillerScopes(LEGAL_SCOPE_CAPACITY).map { it to 1L })
        val staleGrants = grants("add" to 1L)
        write(dir, JOURNAL_FILE, fullJournal)
        write(dir, MAIN_FILE, staleGrants)
        val grants = FaultyGrants(dir)
        grants.store.ensureLoaded()
        assertTrue(
            "granted before the revoke: the journal holds nothing on this pack",
            grants.store.isCommandGrantedSnapshot(ref, manifest, "add"),
        )

        // The tombstone and the overflow file cannot be written; the grants
        // file can.
        grants.blockTombstone.set(true)
        grants.blockOverflow.set(true)
        val failure = assertThrows(PackException::class.java) {
            grants.store.removePack(PackFixtures.packId)
        }
        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "a full journal must not be written past its capacity",
            fullJournal,
            grants.journal.readText(Charsets.UTF_8),
        )
        assertFalse(
            "the blocked tombstone writes must not leave a tombstone file behind",
            grants.tombstone.exists(),
        )

        // The grants file as it was before the revoke comes back: it holds the
        // command's record and no denial file was written. A fresh store must
        // nevertheless deny the command.
        write(dir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(dir), "add")
        assertTrue(
            "the store must be closed by its lockout marker file",
            File(dir, "command-grants-unavailable.json").isFile,
        )
    }

    @Test
    fun journalIoFailureWithFullTombstoneAndOverflowLocksStoreClosed() {
        // The tombstone and the overflow file each hold one scope for every
        // slot the loader accepts, none of them this pack's, so neither can
        // take the scope of the revoke. The journal has room for it.
        val dir = temp.newFolder("journal-io-failure-tombstone-and-overflow-full")
        val journal = journalText(listOf("filler00000.pack/cmd" to 1L))
        val fullTombstone = tombstoneText(fillerScopes(LEGAL_SCOPE_CAPACITY))
        val fullOverflow = tombstoneText(fillerScopes(LEGAL_SCOPE_CAPACITY))
        val staleGrants = grants("add" to 1L)
        write(dir, JOURNAL_FILE, journal)
        write(dir, TOMBSTONE_FILE, fullTombstone)
        write(dir, OVERFLOW_FILE, fullOverflow)
        write(dir, MAIN_FILE, staleGrants)
        val grants = FaultyGrants(dir)
        grants.store.ensureLoaded()
        assertTrue(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        // The journal write fails, for an Io reason and not for capacity: the
        // journal has room for the scope. The grants file can be written, but
        // rewriting it only takes the record out of the copy that exists now.
        grants.blockJournal.set(true)
        val failure = assertThrows(PackException::class.java) {
            grants.store.removePack(PackFixtures.packId)
        }
        assertEquals(PackErrorCode.IO_FAILED, failure.diagnostic.code)
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertEquals(
            "the blocked journal write must leave the journal as it is",
            journal,
            grants.journal.readText(Charsets.UTF_8),
        )
        assertEquals(fullTombstone, grants.tombstone.readText(Charsets.UTF_8))
        assertEquals(fullOverflow, grants.overflow.readText(Charsets.UTF_8))

        // The grants file as it was before the revoke comes back: it holds the
        // command's record and no denial file took the scope. A fresh store
        // must nevertheless deny the command.
        write(dir, MAIN_FILE, staleGrants)
        assertRevokedAfterRestart(reopen(dir), "add")
        assertTrue(
            "the store must be closed by its lockout marker file",
            File(dir, "command-grants-unavailable.json").isFile,
        )
    }

    /**
     * [grants] holds a tombstone that denies `add` on disk. An explicit grant
     * is made while the tombstone write removes the previous tombstone file
     * and then fails, the way a replace that deletes its target before
     * publishing the new file fails when the publishing step does not
     * complete. The grant must be refused here and must not come back with
     * the grants file after a restart.
     */
    private fun assertPartialTombstoneClearNeverRegrants(grants: FaultyGrants) {
        assertTrue("the tombstone must be on disk before the grant", grants.tombstone.isFile)
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))

        grants.loseTombstoneOnWrite.set(true)
        assertFalse(
            "the grant must be refused while the tombstone cannot be cleared",
            grants.store.setCommandEnabled(ref, manifest, "add", true),
        )
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(
            "the failed clear must have removed the tombstone file for this case to cover a partial write",
            grants.tombstone.isFile,
        )

        grants.loseTombstoneOnWrite.set(false)
        val restarted = reopen(grants.dir)
        assertFalse(
            "add must stay revoked after a restart",
            restarted.isCommandGrantedSnapshot(ref, manifest, "add"),
        )
        val view = restarted.view(ref, manifest, "add")
        assertFalse(view.enabled)
        assertTrue(
            "unexpected reason: ${view.reason}",
            view.reason == "COMMAND_GRANT_REVOKED" ||
                view.reason == "COMMAND_GRANT_STORE_UNAVAILABLE",
        )

        // The refusal is not a dead end: once the tombstone can be written
        // again the explicit grant holds across a restart.
        assertTrue(restarted.setCommandEnabled(ref, manifest, "add", true))
        assertTrue(reopen(grants.dir).isCommandGrantedSnapshot(ref, manifest, "add"))
        assertTrue(reopen(grants.dir).view(ref, manifest, "add").enabled)
    }

    /**
     * A store whose `add` command is denied by a tombstone on disk and by a
     * journal revocation as well: the first revoke could only be recorded by
     * the tombstone, the second one was journalled.
     */
    private fun tombstonedAndJournalled(dir: File, command: String?): FaultyGrants {
        val grants = FaultyGrants(dir)
        assertTrue(grants.store.setCommandEnabled(ref, manifest, "add", true))

        // Journal blocked, grants file neither rewritable nor deletable.
        grants.blockJournal.set(true)
        grants.breakGrantsFile()
        revokeAdd(grants, command)
        assertTrue(grants.tombstone.isFile)

        // The same revoke once more, now journal-durable.
        grants.blockJournal.set(false)
        revokeAdd(grants, command)
        assertTrue(grants.journal.isFile)
        grants.repairGrantsFile()
        assertFalse(grants.store.isCommandGrantedSnapshot(ref, manifest, "add"))
        return grants
    }

    private fun revokeAdd(grants: FaultyGrants, command: String?) {
        if (command == null) {
            grants.store.removePack(PackFixtures.packId)
        } else {
            assertTrue(grants.store.setCommandEnabled(ref, manifest, command, false))
        }
    }

    /**
     * A revoke either returns with a durable record of the revocation or fails
     * closed with the store's red card; no other outcome is acceptable.
     */
    private fun assertRevokedOrRedCard(outcome: Throwable?) {
        assertTrue(
            "unexpected outcome of the revoke: $outcome",
            outcome == null || outcome is PackException,
        )
        if (outcome is PackException) {
            assertEquals(PackErrorCode.IO_FAILED, outcome.diagnostic.code)
        }
    }

    /**
     * The command is denied after a restart for a reason the journal or the
     * tombstone gives: either the record was loaded and outranks the grant
     * (`COMMAND_GRANT_REVOKED`), or the whole state was rejected as unreadable.
     * A record that was silently dropped leaves the grants file in charge and
     * the command granted.
     */
    private fun assertRevokedAfterRestart(store: PackCommandGrantStore, command: String) {
        val view = store.view(ref, manifest, command)
        assertFalse("$command must stay revoked after a restart", view.enabled)
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, command))
        assertTrue(
            "unexpected reason for $command: ${view.reason}",
            view.reason == "COMMAND_GRANT_REVOKED" ||
                view.reason == "COMMAND_GRANT_STORE_UNAVAILABLE",
        )
    }

    /** The state is unreadable: nothing is granted, nothing is written. */
    private fun assertStoreUnavailable(dir: File, vararg fileNames: String) {
        val contentsBefore = fileNames.associateWith { File(dir, it).readText(Charsets.UTF_8) }
        val store = reopen(dir)
        assertEquals("COMMAND_GRANT_STORE_UNAVAILABLE", store.view(ref, manifest, "add").reason)
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        assertFalse(
            "a grant must be refused while the state is unreadable",
            store.setCommandEnabled(ref, manifest, "add", true),
        )
        assertFalse(store.isCommandGrantedSnapshot(ref, manifest, "add"))
        fileNames.forEach { name ->
            assertEquals(
                "$name must not be rewritten from an unreadable state",
                contentsBefore[name],
                File(dir, name).readText(Charsets.UTF_8),
            )
        }
    }

    private fun reopen(dir: File): PackCommandGrantStore =
        PackCommandGrantStore(File(dir, MAIN_FILE)).also { it.ensureLoaded() }

    private fun write(dir: File, name: String, content: String): File =
        File(dir, name).also { it.writeText(content, Charsets.UTF_8) }

    /** One grants-file record bound to [ref] and [manifest]. */
    private fun record(ref: PackRef, manifest: PackManifest, command: String, generation: Long): JsonObject =
        buildJsonObject {
            put("revision", ref.revision.value)
            put("epoch", ref.epoch)
            put("permissionHash", manifest.permissions.digest())
            put("mappingDigest", packCommandMappingDigest(manifest, command))
            put("generation", generation)
        }

    /** Grants file holding one record bound to [ref] and [manifest] per entry. */
    private fun grants(vararg commandToGeneration: Pair<String, Long>): String =
        grantsFile(
            packKey to commandToGeneration.associate { (command, generation) ->
                command to record(ref, manifest, command, generation)
            },
        )

    /** Grants file holding the given commands per pack. */
    private fun grantsFile(vararg packs: Pair<String, Map<String, JsonObject>>): String =
        buildJsonObject {
            put("schemaVersion", 1)
            putJsonObject("packs") {
                packs.forEach { (key, commands) ->
                    putJsonObject(key) {
                        commands.forEach { (command, entry) -> put(command, entry) }
                    }
                }
            }
        }.toString()

    /** `{"revocations":{...}}` with the entries in the given order. */
    private fun journalText(entries: List<Pair<String, Long>>): String = buildString {
        append("{\"revocations\":{")
        entries.forEachIndexed { index, (scope, generation) ->
            if (index > 0) append(',')
            append('"').append(scope).append("\":").append(generation)
        }
        append("}}")
    }

    /** `{"scopes":[...]}` with the scopes in the given order. */
    private fun tombstoneText(scopes: List<String>): String = buildString {
        append("{\"scopes\":[")
        scopes.forEachIndexed { index, scope ->
            if (index > 0) append(',')
            append('"').append(scope).append('"')
        }
        append("]}")
    }

    /** Distinct scopes of other packs; they never collide with [packKey]. */
    private fun fillerScopes(count: Int): List<String> =
        List(count) { "filler${it.toString().padStart(5, '0')}.pack/cmd" }

    /**
     * A store whose journal and tombstone writes can be blocked separately.
     * [loseTombstoneOnWrite] models the partial write of a replace that
     * deletes its target before publishing the new file: the previous
     * tombstone file is removed and the write then fails.
     *
     * [mainWritesLeft] is the number of writes of the grants file that still go
     * through; [blockOverflow] blocks the overflow file the same way
     * [blockJournal] blocks the journal. Both are off by default.
     */
    private class FaultyGrants(val dir: File) {
        val file = File(dir, MAIN_FILE)
        val journal = File(dir, JOURNAL_FILE)
        val tombstone = File(dir, TOMBSTONE_FILE)
        val overflow = File(dir, OVERFLOW_FILE)
        val blockJournal = AtomicBoolean(false)
        val blockTombstone = AtomicBoolean(false)
        val blockOverflow = AtomicBoolean(false)
        val loseTombstoneOnWrite = AtomicBoolean(false)
        val mainWritesLeft = AtomicInteger(Int.MAX_VALUE)
        val store: PackCommandGrantStore

        init {
            val writer: (File, String) -> Unit = { target, content ->
                if (target == tombstone && loseTombstoneOnWrite.get()) {
                    target.delete()
                    throw IllegalStateException("tombstone lost before the write: ${target.name}")
                }
                if ((target == journal && blockJournal.get()) ||
                    (target == tombstone && blockTombstone.get()) ||
                    (target == overflow && blockOverflow.get())
                ) {
                    throw IllegalStateException("write blocked: ${target.name}")
                }
                if (target == file && mainWritesLeft.getAndUpdate { it - 1 } <= 0) {
                    throw IllegalStateException("grants file write blocked: ${target.name}")
                }
                writeHostGrantFileAtomically(target, content)
            }
            store = PackCommandGrantStore(file, writer)
        }

        /** Replaces the grants file with a non-empty directory: unwritable, undeletable. */
        fun breakGrantsFile() {
            check(file.delete())
            check(file.mkdirs())
            File(file, "occupied").writeText("x", Charsets.UTF_8)
        }

        fun repairGrantsFile() {
            File(file, "occupied").delete()
            check(file.delete())
        }
    }

    private companion object {
        const val MAIN_FILE = "command-grants.json"
        const val JOURNAL_FILE = "command-grants-revocations.json"
        const val TOMBSTONE_FILE = "command-grants-undurable.json"
        const val OVERFLOW_FILE = "command-grants-overflow.json"

        /**
         * Every pack-wide scope plus every command scope of the maximum number
         * of packs: the largest journal / tombstone the store must load in
         * full (512 packs, 128 commands per pack).
         */
        const val LEGAL_SCOPE_CAPACITY = 512 + 512 * 128

        /** Beyond the legal capacity: the file must be rejected as a whole. */
        const val BEYOND_LEGAL_CAPACITY = 70_000
    }
}
