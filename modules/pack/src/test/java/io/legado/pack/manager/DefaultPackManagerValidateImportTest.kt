package io.legado.pack.manager

import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.PackValidationStatus
import io.legado.pack.api.PackValidationStep
import io.legado.pack.registry.PackRegistry
import io.legado.pack.storage.PackCleanupFileOps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * Validate-only import contract:
 *
 * * `validateImport` runs the real prepare pipeline, reports every step and
 *   discards the staging before returning: registry, metadata and the pack
 *   tree are unchanged (asserted, not assumed);
 * * a rejected manifest reports all parser diagnostics, later steps are
 *   explicitly NOT_RUN instead of omitted;
 * * `discardImport` is token-scoped and idempotent, never touches the
 *   installed revision, and surfaces a residual staging as an IO red card.
 */
class DefaultPackManagerValidateImportTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var environment: FakeEnvironment
    private lateinit var registry: PackRegistry
    private lateinit var manager: DefaultPackManager

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        environment = FakeEnvironment(root, emptyMap())
        registry = PackRegistry()
        manager = DefaultPackManager(environment, registry)
    }

    @After
    fun tearDown() {
        manager.close()
        registry.close()
    }

    @Test
    fun validationLeavesTheRegistryAndFilesystemUnchanged() = runBlocking {
        val before = snapshot(root)
        val registryBefore = registry.snapshot()

        val report = manager.validateImport(
            ByteArrayInputStream(PackFixtures.userscript(id = "validate-only")),
            PackImportHint(),
        )

        assertTrue("expected a passing report, failures=${report.failures}", report.passed)
        assertFalse(report.failed)
        assertEquals(PackId.require("validate-only"), report.manifest?.id)
        assertNotNull(report.contentSha256)
        assertEquals(
            listOf(
                PackValidationStep.INPUT,
                PackValidationStep.FORMAT,
                PackValidationStep.USERSCRIPT,
                PackValidationStep.ARCHIVE_EXTRACT,
                PackValidationStep.CONTENT_DIGEST,
                PackValidationStep.COMPONENTS,
                PackValidationStep.UI_ASSETS,
                PackValidationStep.STAGING_CLEANUP,
            ),
            report.items.map { it.step },
        )
        assertTrue(report.items.all { it.status == PackValidationStatus.PASS })
        assertTrue(report.stagingDiscarded)

        // Zero side effects: no pack tree (not even an empty skeleton), no
        // staging token, no `.incoming` temp file/directory, no metadata.
        assertEquals(before, snapshot(root))
        assertEquals(registryBefore, registry.snapshot())
        assertTrue(manager.list().isEmpty())
        assertFalse(File(root, "validate-only").exists())
        assertFalse(File(root, ".incoming").exists())

        // Unknown tokens are no-ops, and validation left no preview to discard.
        manager.discardImport("unknown-token")
        assertTrue(manager.list().isEmpty())
    }

    @Test
    fun validationZipReportsArchiveStepsAndStillInstallsNothing() = runBlocking {
        val zip = PackFixtures.zip(
            PackFixtures.manifestJson(id = "zip-validate"),
            mapOf(
                "main.js" to
                    "globalThis.__packExports = { hello: function (arg) { return arg; } };",
            ),
        )
        val before = snapshot(root)
        val registryBefore = registry.snapshot()

        val report = manager.validateImport(ByteArrayInputStream(zip), PackImportHint())

        assertTrue("expected a passing report, failures=${report.failures}", report.passed)
        assertEquals(
            listOf(
                PackValidationStep.INPUT,
                PackValidationStep.FORMAT,
                PackValidationStep.ARCHIVE_STRUCTURE,
                PackValidationStep.ARCHIVE_MANIFEST,
                PackValidationStep.MANIFEST,
                PackValidationStep.ARCHIVE_EXTRACT,
                PackValidationStep.CONTENT_DIGEST,
                PackValidationStep.COMPONENTS,
                PackValidationStep.UI_ASSETS,
                PackValidationStep.STAGING_CLEANUP,
            ),
            report.items.map { it.step },
        )
        assertEquals(before, snapshot(root))
        assertEquals(registryBefore, registry.snapshot())
        assertFalse(File(root, "zip-validate").exists())
        assertFalse(File(root, ".incoming").exists())
    }

    @Test
    fun rejectedManifestReportsAllDiagnosticsAndExplicitlySkipsLaterSteps() = runBlocking {
        val before = snapshot(root)
        val registryBefore = registry.snapshot()

        val report: PackValidationReport = manager.validateImport(
            ByteArrayInputStream(
                PackFixtures.userscript(
                    id = "bad-manifest",
                    commands = listOf("hello missing"),
                    extraHeaders = listOf("@bogus value"),
                ),
            ),
            PackImportHint(),
        )

        assertTrue(report.failed)
        assertFalse(report.passed)
        val userscript = report.item(PackValidationStep.USERSCRIPT)
        assertNotNull(userscript)
        assertEquals(PackValidationStatus.FAIL, userscript!!.status)
        // The header parser reports both the malformed @command token and the
        // unknown header key; the report must not collapse them to one.
        assertTrue(
            "expected every parser diagnostic, got ${userscript.diagnostics.size}",
            userscript.diagnostics.size >= 2,
        )
        assertTrue(userscript.diagnostics.all { it.code == PackErrorCode.MANIFEST_INVALID })

        // Steps after the failure are listed as NOT_RUN, never omitted.
        listOf(
            PackValidationStep.ARCHIVE_EXTRACT,
            PackValidationStep.CONTENT_DIGEST,
            PackValidationStep.COMPONENTS,
            PackValidationStep.UI_ASSETS,
        ).forEach { step ->
            assertEquals(
                "step $step should be NOT_RUN",
                PackValidationStatus.NOT_RUN,
                report.item(step)?.status,
            )
        }
        // Validation created no staging before the failure and discarded none.
        assertEquals(PackValidationStatus.PASS, report.item(PackValidationStep.STAGING_CLEANUP)?.status)
        assertNull(report.manifest)
        assertNull(report.contentSha256)

        assertEquals(before, snapshot(root))
        assertEquals(registryBefore, registry.snapshot())
        assertFalse(File(root, "bad-manifest").exists())
        assertFalse(File(root, ".incoming").exists())
        assertTrue(manager.list().isEmpty())
    }

    @Test
    fun discardImportReclaimsStagingAndMakesThePreviewUncommittable() = runBlocking {
        val preview = manager.prepareImport(
            ByteArrayInputStream(PackFixtures.userscript(id = "discard-api")),
            PackImportHint(),
        )
        val staging = File(File(File(root, "discard-api"), ".staging"), preview.token)
        assertTrue(staging.isDirectory)

        manager.discardImport(preview.token)

        assertFalse(staging.exists())
        assertFalse("empty skeleton was not reclaimed", File(root, "discard-api").exists())
        // Idempotent: the token is gone and nothing else is touched.
        manager.discardImport(preview.token)
        assertTrue(manager.list().isEmpty())

        try {
            manager.commitImport(preview.token, PackFixtures.defaultGrant(preview))
            fail("expected INVALID_REQUEST after discardImport")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.INVALID_REQUEST, e.diagnostic.code)
        }
    }

    @Test
    fun discardImportSurfacesResidualStagingAsTypedRedCard() = runBlocking {
        // Probe whether this platform blocks deleting an open file; the
        // residual branch is only enforceable there.
        val probeDir = temp.newFolder("probe")
        val probe = File(probeDir, "probe.txt").apply { writeText("probe") }
        val probeStream = FileInputStream(probe)
        val deletionBlocked = !probe.delete()
        probeStream.close()
        probe.delete()
        Assume.assumeTrue(
            "this platform does not block deletion of an open file; the residual branch is not enforceable here",
            deletionBlocked,
        )

        val preview = manager.prepareImport(
            ByteArrayInputStream(PackFixtures.userscript(id = "locked-discard")),
            PackImportHint(),
        )
        val staged = File(File(File(root, "locked-discard"), ".staging"), preview.token)
            .listFiles()
            ?.firstOrNull { it.isFile }
        assertNotNull(staged)
        val lock = FileInputStream(staged!!)
        try {
            manager.discardImport(preview.token)
            fail("expected a typed IO failure for the residual staging")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.IO_FAILED, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
        } finally {
            lock.close()
        }
    }

    /**
     * Cancellation + cleanup failure contract: the cancelled caller never
     * receives a validation report, so both cleanup failure sources (the
     * importer's input-temp/staging residue written to the trace, and the
     * manager's shared `.incoming` reclaim) must be persisted as IO red cards
     * in the diagnostics store instead of being dropped with the exception.
     *
     * The cleanup seam fails deletes and directory enumeration
     * deterministically, so the branch is covered on every platform without
     * relying on open-file/delete semantics.
     */
    @Test
    fun cancelledValidationPersistsCleanupFailuresAsRedCards() = runBlocking {
        val failingCleanup = object : PackCleanupFileOps {
            override fun delete(file: File): Boolean = false
            override fun listFiles(directory: File): Array<File>? = null
        }
        val failingManager = DefaultPackManager(
            environment = environment,
            registry = registry,
            limits = PackResourceLimits(),
            executionPolicy = PackExecutionPolicy(),
            dynamicWriteToolGrant = null,
            cleanupFileOps = failingCleanup,
        )
        try {
            val job = Job()
            val payload = PackFixtures.userscript(id = "cancel-cleanup")
            var cancelOnFirstRead = false
            val cancellingInput = object : InputStream() {
                private val delegate = payload.inputStream()

                override fun read(): Int = delegate.read()

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!cancelOnFirstRead) {
                        cancelOnFirstRead = true
                        // The copy loop re-checks the job immediately after
                        // this read, so cancellation lands while the input
                        // temp file already exists and the forced-failing
                        // cleanup path is the only one left to run.
                        job.cancel()
                    }
                    return delegate.read(b, off, len)
                }
            }
            val validation = async(Dispatchers.Default + job) {
                failingManager.validateImport(cancellingInput, PackImportHint())
            }
            var cancellation: CancellationException? = null
            try {
                validation.await()
            } catch (e: CancellationException) {
                cancellation = e
            }
            // `await` may resume as soon as the job is cancelled, before the
            // coroutine body has unwound through the manager's cancellation
            // cleanup. Join the job so the persistence assertions below run
            // only after the whole validation call has finished.
            job.join()
            assertNotNull("cancellation must propagate to the caller", cancellation)

            val redCards = failingManager.diagnosticEvents(null).filter {
                it.code == PackErrorCode.IO_FAILED
            }
            assertTrue(
                "expected the input-temp residue red card, got ${redCards.map { it.message }}",
                redCards.any { it.message.contains("interrupted import file") },
            )
            assertTrue(
                "expected the shared .incoming red card, got ${redCards.map { it.message }}",
                redCards.any { it.message.contains("enumerate import directory") },
            )
            // The failing deletes really left the residue the cards describe;
            // it is reported, not silently assumed gone.
            val incoming = File(root, ".incoming")
            assertTrue(incoming.isDirectory)
            assertTrue(incoming.listFiles().orEmpty().any { it.name.endsWith(".import") })
            assertTrue(failingManager.list().isEmpty())
        } finally {
            failingManager.close()
        }
    }

    /** Relative path tree including directories, so empty skeletons cannot hide. */
    private fun snapshot(root: File): List<String> {
        val result = ArrayList<String>()
        fun walk(directory: File, prefix: String) {
            val children = directory.listFiles() ?: return
            children.sortedBy { it.name }.forEach { child ->
                val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                result += if (child.isDirectory) "$relative/" else relative
                if (child.isDirectory) walk(child, relative)
            }
        }
        walk(root, "")
        return result
    }
}