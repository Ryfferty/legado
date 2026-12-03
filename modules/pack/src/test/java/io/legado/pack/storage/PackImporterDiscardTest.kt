package io.legado.pack.storage

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.PackValidationStatus
import io.legado.pack.api.PackValidationStep
import io.legado.pack.manager.PackFixtures
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream

/**
 * Discard/reclaim contract of [PackImporter]:
 *
 * * reclaiming the pack skeleton must never destroy content it did not
 *   check (the emptiness checks race with a concurrent prepare creating a
 *   new staging token), so the reclaim is rmdir-only instead of recursive;
 * * a foreign staging token present at check time keeps the skeleton alive;
 * * a staging directory that cannot be deleted is a typed IO red card, not a
 *   swallowed Boolean (only enforceable where an open handle blocks
 *   deletion; otherwise the test is skipped via an assumption);
 * * input temp-file and empty `.incoming` cleanup failures are surfaced into
 *   the validation trace as IO red cards, using injected file operations so
 *   the branches are deterministic on every platform.
 */
class PackImporterDiscardTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun importer(
        root: File,
        cleanupFileOps: PackCleanupFileOps = PackCleanupFileOps.Default,
    ): PackImporter = PackImporter(
        PackStorageLayout(root),
        PackResourceLimits(),
        ManifestValidationContext(),
        cleanupFileOps,
    )

    private fun prepare(root: File, id: String): PreparedPack {
        val content = PackFixtures.userscript(id = id)
        return importer(root).prepare(
            input = ByteArrayInputStream(content),
            hint = PackImportHint(),
            baseRevision = null,
            baseEpoch = null,
        )
    }

    @Test
    fun discardKeepsForeignStagingTokensOfTheSamePack() {
        val root = temp.newFolder("packs")
        val first = prepare(root, "token-race-pack")

        // A second preview of the same pack id owns another token directory.
        val second = prepare(root, "token-race-pack")
        val secondDir = second.stagingDir
        assertTrue(secondDir.isDirectory)

        importer(root).discard(first)

        // The foreign token (and the skeleton that contains it) must survive
        // the discard of the first preview.
        assertTrue(secondDir.isDirectory)
        assertTrue(secondDir.listFiles()!!.isNotEmpty())
        assertTrue(File(root, "token-race-pack").isDirectory)
    }

    @Test
    fun skeletonReclaimNeverRemovesUncheckedContent() {
        val root = temp.newFolder("packs")
        val prepared = prepare(root, "skeleton-pack")
        val packDir = File(root, "skeleton-pack")
        assertTrue(packDir.isDirectory)

        // Content the emptiness checks do not cover (data/code/staging are
        // checked; kv is not) simulates a writer that added an entry after
        // the checks ran. Recursive deletion would destroy it; the rmdir-only
        // reclaim must leave it in place.
        val kvDir = File(packDir, "kv")
        assertTrue(kvDir.mkdirs())
        val rogue = File(kvDir, "rogue.txt")
        rogue.writeText("kept")

        importer(root).discard(prepared)

        assertTrue("reclaim destroyed unchecked pack content", rogue.isFile)
        assertTrue(packDir.isDirectory)
    }

    @Test
    fun discardReclaimsTheSkeletonWhenNothingRemains() {
        val root = temp.newFolder("packs")
        val prepared = prepare(root, "clean-pack")
        val packDir = File(root, "clean-pack")
        assertTrue(packDir.isDirectory)

        importer(root).discard(prepared)

        assertFalse("empty skeleton was not reclaimed", packDir.exists())
    }

    @Test
    fun discardReportsAnEmptySkeletonThatCannotBeRemoved() {
        // Probe: can this platform block the rmdir of an empty child by
        // making its parent read-only? POSIX non-root blocks it; Windows
        // ignores the directory read-only attribute, so the branch is not
        // enforceable there and the test is skipped via the assumption.
        val probeRoot = temp.newFolder()
        val probeParent = File(probeRoot, "parent")
        val probeChild = File(probeParent, "child")
        assertTrue(probeChild.mkdirs())
        probeParent.setWritable(false, false)
        val rmdirBlocked = !probeChild.delete()
        probeParent.setWritable(true, false)
        probeChild.delete()
        Assume.assumeTrue(
            "this platform does not block rmdir of an empty directory under a read-only parent; the empty-skeleton branch is not enforceable here",
            rmdirBlocked,
        )

        val root = temp.newFolder("packs")
        val prepared = prepare(root, "undeletable-skeleton-pack")
        val packDir = File(root, "undeletable-skeleton-pack")
        assertTrue(packDir.isDirectory)

        // The staging token itself is reclaimed (its parent stays writable),
        // but the pack dir is read-only, so the rmdir of the now-empty
        // `.staging` skeleton directory fails: that is a genuine empty-
        // skeleton delete failure and must surface as a typed IO red card,
        // not a silent success that leaves the residue behind.
        packDir.setWritable(false, false)
        try {
            importer(root).discard(prepared)
            fail("expected a typed IO failure for the undeletable empty skeleton")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.IO_FAILED, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertTrue(
                "expected the empty-skeleton failure, got: ${e.diagnostic.message}",
                e.diagnostic.message.contains("cannot reclaim the empty pack skeleton"),
            )
        } finally {
            packDir.setWritable(true, false)
        }
    }

    @Test
    fun discardReportsResidualStagingAsTypedIoFailure() {
        val probeDir = temp.newFolder("probe")
        val probe = File(probeDir, "probe.txt")
        probe.writeText("probe")
        val probeStream = FileInputStream(probe)
        val deletionBlocked = !probe.delete()
        probeStream.close()
        probe.delete()
        Assume.assumeTrue(
            "this platform does not block deletion of an open file; the residual branch is not enforceable here",
            deletionBlocked,
        )

        val root = temp.newFolder("packs")
        val prepared = prepare(root, "locked-staging-pack")
        val stagedFiles = prepared.stagingDir.listFiles()?.filter { it.isFile }.orEmpty()
        assertTrue(stagedFiles.isNotEmpty())
        val lock = FileInputStream(stagedFiles.first())

        try {
            importer(root).discard(prepared)
            fail("expected a typed IO failure for the residual staging")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.IO_FAILED, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertTrue(e.diagnostic.message.contains("cannot discard import staging"))
        } finally {
            lock.close()
        }
    }

    @Test
    fun `validation trace merges staging and incoming cleanup diagnostics`() {
        val trace = ImportValidationTrace()
        trace.recordCleanup(
            listOf(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "staging residue",
                    path = "staging/token",
                ),
            ),
        )
        trace.recordCleanup(
            listOf(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "incoming residue",
                    path = ".incoming",
                ),
            ),
        )

        val cleanup = trace.build().item(PackValidationStep.STAGING_CLEANUP)
        assertEquals(PackValidationStatus.FAIL, cleanup?.status)
        assertEquals(2, cleanup?.diagnostics?.size)
        assertEquals(
            setOf("staging residue", "incoming residue"),
            cleanup!!.diagnostics.map { it.message }.toSet(),
        )
    }

    @Test
    fun `discardEmptyIncomingDirReportsAnUnlistableDirectory`() {
        val root = temp.newFolder("packs")
        assertTrue(File(root, ".incoming").mkdirs())
        val ops = object : PackCleanupFileOps {
            override fun delete(file: File): Boolean = file.delete()
            override fun listFiles(directory: File): Array<File>? = null
        }

        val diagnostics = importer(root, ops).discardEmptyIncomingDir()

        assertEquals(1, diagnostics.size)
        assertEquals(PackErrorCode.IO_FAILED, diagnostics.single().code)
        assertTrue(diagnostics.single().isRedCard)
        assertTrue(File(root, ".incoming").isDirectory)
    }

    @Test
    fun `discardEmptyIncomingDirReportsAnEmptyDirectoryThatCannotBeRemoved`() {
        val root = temp.newFolder("packs")
        assertTrue(File(root, ".incoming").mkdirs())
        val ops = object : PackCleanupFileOps {
            override fun delete(file: File): Boolean = false
            override fun listFiles(directory: File): Array<File>? = directory.listFiles()
        }

        val diagnostics = importer(root, ops).discardEmptyIncomingDir()

        assertEquals(1, diagnostics.size)
        assertEquals(PackErrorCode.IO_FAILED, diagnostics.single().code)
        assertTrue(diagnostics.single().isRedCard)
        assertTrue(File(root, ".incoming").isDirectory)
    }

    @Test
    fun `discardEmptyIncomingDirLeavesNonEmptyDirectoryToItsOwner`() {
        val root = temp.newFolder("packs")
        val incoming = File(root, ".incoming").apply { mkdirs() }
        val foreign = File(incoming, "other.import").apply { writeText("concurrent import") }

        val diagnostics = importer(root).discardEmptyIncomingDir()

        assertTrue(diagnostics.isEmpty())
        assertTrue(foreign.isFile)
    }

    @Test
    fun `prepareRecordsInputTempCleanupFailureInTheValidationReport`() {
        val root = temp.newFolder("packs")
        // Fail only the `.incoming/<token>.import` delete; staging cleanup
        // must still work so the report isolates the temp-file residue.
        val ops = object : PackCleanupFileOps {
            override fun delete(file: File): Boolean =
                if (file.name.endsWith(".import")) false else file.delete()

            override fun listFiles(directory: File): Array<File>? = directory.listFiles()
        }
        val trace = ImportValidationTrace()
        val prepared = importer(root, ops).prepare(
            input = ByteArrayInputStream(PackFixtures.userscript(id = "temp-cleanup")),
            hint = PackImportHint(),
            baseRevision = null,
            baseEpoch = null,
            trace = trace,
        )
        try {
            val cleanup = trace.build().item(PackValidationStep.STAGING_CLEANUP)
            assertEquals(PackValidationStatus.FAIL, cleanup?.status)
            assertTrue(
                cleanup!!.diagnostics.any {
                    it.code == PackErrorCode.IO_FAILED &&
                        it.message.contains("interrupted import file")
                },
            )
            assertTrue("the failed temp file is still present", File(root, ".incoming").isDirectory)
        } finally {
            prepared.stagingDir.deleteRecursively()
            File(root, ".incoming").deleteRecursively()
        }
    }
}
