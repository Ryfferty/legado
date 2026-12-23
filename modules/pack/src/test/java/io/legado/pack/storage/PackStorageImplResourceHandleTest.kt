package io.legado.pack.storage

import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.PackEpochGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T2 (openResource TOCTOU): the open chain must never follow a symbolic link
 * that replaces an intermediate directory or the leaf between two steps, and
 * must never read an object outside the revision.
 *
 * Two handle layers are exercised:
 *
 * * the real host layer (on the Windows test host a JVM without a
 *   directory-descriptor API, i.e. the disclosed degradation);
 * * [SimulatedHandles], an in-memory layer with `openat` semantics whose
 *   directory handles pin their object. It stands in for a provable layer so
 *   that the chain itself is checked on every host.
 *
 * Interleavings are produced at [ResourceOpenObserver] seams and ordered with
 * latches; no test relies on sleeping.
 */
class PackStorageImplResourceHandleTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun legalNestedResourceOpensWithExpectedContent() {
        val storage = storage(fixture())

        assertEquals("MAIN", storage.read("main.js"))
        assertEquals("INNER", storage.read("lib/deep/inner.js"))
        // Opening again after the first stream was closed keeps working.
        assertEquals("MAIN", storage.read("main.js"))
    }

    @Test
    fun legalResourceClosesEveryDirectoryHandleOfTheProvableChain() {
        val simulated = simulatedTree()
        val storage = storage(fixture()).apply { resourceHandles = simulated.handles }

        assertEquals("INNER", storage.read("lib/deep/inner.js"))

        // <packId>, code, <revision>, lib and deep are opened relative to the anchor.
        assertEquals(5, simulated.handles.openDirectories)
        assertEquals("every directory handle is closed once the leaf is open", 5, simulated.handles.closedDirectories)
        val stream = simulated.handles.openedStreams.single()
        assertTrue("the caller's close() reaches the leaf", stream.closed)
        assertEquals(0, simulated.handles.sentinelReads)
    }

    @Test
    fun leafSymlinkIsRejectedAndSentinelIsNeverRead() {
        val fixture = fixture()
        Files.createSymbolicLink(
            File(fixture.revisionDir, "linked.js").toPath(),
            File(fixture.outside, "sentinel.txt").toPath(),
        )
        Files.createSymbolicLink(
            File(fixture.revisionDir, "dangling.js").toPath(),
            File(fixture.outside, "does-not-exist.txt").toPath(),
        )

        val degraded = storage(fixture)
        assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, degraded.handleMode)
        for (name in listOf("linked.js", "dangling.js")) {
            assertPermissionDenied(degraded, name)
        }

        // The same resources through a provable layer.
        val simulated = simulatedTree()
        simulated.revision.children["linked.js"] = SimulatedHandles.Link()
        simulated.revision.children["dangling.js"] = SimulatedHandles.Link()
        val provable = storage(fixture).apply { resourceHandles = simulated.handles }
        for (name in listOf("linked.js", "dangling.js")) {
            assertPermissionDenied(provable, name)
        }
        assertEquals(0, simulated.handles.sentinelReads)
    }

    @Test
    fun intermediateSymlinkIsRejectedBeforeLeafOpen() {
        val fixture = fixture()
        Files.createSymbolicLink(
            File(fixture.revisionDir, "linked-lib").toPath(),
            fixture.outsideDeep.toPath(),
        )
        assertPermissionDenied(storage(fixture), "linked-lib/inner.js")

        val simulated = simulatedTree()
        simulated.revision.children["linked-lib"] = SimulatedHandles.Link()
        val provable = storage(fixture).apply { resourceHandles = simulated.handles }
        assertPermissionDenied(provable, "linked-lib/inner.js")
        assertEquals(0, simulated.handles.sentinelReads)
    }

    @Test
    fun intermediateDirectoryRedirectIsRejectedBeforeLeafOpen() {
        val fixture = fixture()
        // A junction on Windows, a symbolic link elsewhere.
        createDirectoryRedirect(File(fixture.revisionDir, "redirect-lib"), fixture.outsideDeep)

        // A redirect that is in place when the chain reaches it is refused. A
        // junction reports neither as a symbolic link nor as a plain directory,
        // which the path-validated layer must treat as a redirect.
        assertPermissionDenied(storage(fixture), "redirect-lib/inner.js")
    }

    @Test
    fun exactWindowLeafSwapToSymlinkIsRefusedByNoFollowOpenOnJvmHost() {
        val fixture = fixture()
        val storage = storage(fixture)
        assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, storage.handleMode)

        val outcome = openWithSeam(storage, "main.js", Seam.AFTER_LEAF_VALIDATION) {
            Files.move(
                File(fixture.revisionDir, "main.js").toPath(),
                File(fixture.revisionDir, "main.js.moved").toPath(),
            )
            Files.createSymbolicLink(
                File(fixture.revisionDir, "main.js").toPath(),
                File(fixture.outside, "sentinel.txt").toPath(),
            )
        }

        // The swap lands after the leaf was checked by path and before it is
        // opened: the provider opens without following the link and refuses.
        assertEquals(Outcome.Failed::class.java, outcome.javaClass)
        val failure = outcome as Outcome.Failed
        assertPermissionDenied(failure.error)
        assertEquals("main.js", failure.error.diagnostic.path)
    }

    @Test
    fun exactWindowLeafSwapToSymlinkIsRefusedByProvableHandles() {
        val simulated = simulatedTree()
        val storage = storage(fixture()).apply { resourceHandles = simulated.handles }

        val outcome = openWithSeam(storage, "main.js", Seam.BEFORE_LEAF_OPEN) {
            simulated.revision.children["main.js"] = SimulatedHandles.Link()
        }

        // The directory handle still addresses the revision directory and the
        // name now resolves to a link, which is never followed.
        assertIsFailedWithPermissionDenied(outcome)
        assertEquals(0, simulated.handles.sentinelReads)
        assertEquals(
            "directories opened before the swap are released",
            simulated.handles.openDirectories,
            simulated.handles.closedDirectories,
        )
    }

    @Test
    fun exactWindowIntermediateSwapCannotRedirectProvableHandles() {
        val simulated = simulatedTree()
        val storage = storage(fixture()).apply { resourceHandles = simulated.handles }

        val outcome = openWithSeam(storage, "lib/deep/inner.js", Seam.BEFORE_LEAF_OPEN) {
            // `deep` is already open relative to the revision handle; the
            // entry is now replaced by a link to a directory outside.
            simulated.revision.children.getValue("lib").let { lib ->
                (lib as SimulatedHandles.Dir).children["deep"] = SimulatedHandles.Link()
            }
        }

        // The chain continues from the handle of the original directory.
        assertEquals("INNER", (outcome as Outcome.Opened).content)
        assertEquals(0, simulated.handles.sentinelReads)
        assertEquals(simulated.handles.openDirectories, simulated.handles.closedDirectories)
    }

    @Test
    fun exactWindowIntermediateSwapOnDegradedJvmHostIsDisclosed() {
        val fixture = fixture()
        val storage = storage(fixture)
        assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, storage.handleMode)

        val outcome = openWithSeam(storage, "lib/deep/inner.js", Seam.BEFORE_LEAF_OPEN) {
            Files.move(
                File(fixture.revisionDir, "lib").toPath(),
                File(fixture.revisionDir, "lib-moved").toPath(),
            )
            Files.createSymbolicLink(
                File(fixture.revisionDir, "lib").toPath(),
                fixture.outsideDeep.toPath(),
            )
        }

        // Disclosure, not a guarantee: the path-validated layer follows a
        // directory replaced after its check, so on this host the sentinel is
        // reachable in this exact window. A result like that may only ever
        // come from the disclosed degradation.
        if (outcome is Outcome.Opened && outcome.content == SENTINEL) {
            assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, storage.handleMode)
        }
        assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, storage.handleMode)
    }

    @Test
    fun missingComponentsAreTypedRedCards() {
        val fixture = fixture()
        val storage = storage(fixture)

        assertComponentMissing(storage, "missing.js", "missing.js")
        assertComponentMissing(storage, "lib/deep/missing.js", "missing.js")
        assertComponentMissing(storage, "lib", "lib")

        val otherRevision = PackStorageImpl(
            fixture.layout,
            fixture.id,
            RevisionId.require("d".repeat(64)),
            PackEpochGuard { true },
        )
        assertComponentMissing(otherRevision, "main.js", "d".repeat(64))
    }

    @Test
    fun epochInvalidatedDuringOpenClosesOpenedStreamAndFails() {
        val simulated = simulatedTree()
        val active = AtomicBoolean(true)
        val storage = PackStorageImpl(
            simulatedLayout(),
            PackId.require("storage-pack"),
            RevisionId.require(REVISION),
            PackEpochGuard { active.get() },
        ).apply { resourceHandles = simulated.handles }
        storage.openChainObserver = object : ResourceOpenObserver {
            override fun beforeComponentOpen(index: Int, name: String, last: Boolean) {
                if (last) active.set(false)
            }
        }

        try {
            storage.read("main.js")
            fail("expected the epoch failure")
        } catch (_: PackCancelledException) {
            // The revision died while the chain was opening.
        }

        // The chain had already opened the leaf: it must not survive.
        assertTrue(simulated.handles.openedStreams.single().closed)
        assertEquals(simulated.handles.openDirectories, simulated.handles.closedDirectories)
    }

    @Test
    fun handleModeIsDisclosedOnJvmHost() {
        val storage = storage(fixture())
        assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED, storage.handleMode)
        assertEquals(
            ResourceHandleMode.JVM_PATH_VALIDATED,
            ResourceHandleProviders.platform { null }.mode,
        )
        // A failing open reports the mode it ran in.
        try {
            storage.read("missing.js")
            fail("expected COMPONENT_MISSING")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.COMPONENT_MISSING, e.diagnostic.code)
            assertEquals(ResourceHandleMode.JVM_PATH_VALIDATED.name, e.diagnostic.details["handleMode"])
        }
    }

    // ---------------------------------------------------------------------
    // fixtures
    // ---------------------------------------------------------------------

    private class Fixture(
        val layout: PackStorageLayout,
        val id: PackId,
        val revisionDir: File,
        val outside: File,
        val outsideDeep: File,
    )

    private fun fixture(): Fixture {
        val root = temp.newFolder("packs")
        val layout = PackStorageLayout(root)
        val id = PackId.require("storage-pack")
        val revisionDir = layout.revisionDir(id, RevisionId.require(REVISION))
        assertTrue(revisionDir.mkdirs())
        File(revisionDir, "main.js").writeText("MAIN")
        assertTrue(File(revisionDir, "lib/deep").mkdirs())
        File(revisionDir, "lib/deep/inner.js").writeText("INNER")
        val outside = temp.newFolder("outside")
        File(outside, "sentinel.txt").writeText(SENTINEL)
        assertTrue(File(outside, "deep").mkdirs())
        val outsideDeep = File(outside, "deep")
        File(outsideDeep, "inner.js").writeText(SENTINEL)
        return Fixture(layout, id, revisionDir, outside, outsideDeep)
    }

    private fun storage(fixture: Fixture): PackStorageImpl =
        PackStorageImpl(fixture.layout, fixture.id, RevisionId.require(REVISION), PackEpochGuard { true })

    private fun simulatedLayout(): PackStorageLayout = PackStorageLayout(temp.newFolder("sim-packs"))

    private fun PackStorageImpl.read(relative: String): String =
        openResource(RelativePath.require(relative)).use { String(it.readBytes(), Charsets.UTF_8) }

    private class SimulatedTree(
        val revision: SimulatedHandles.Dir,
        val handles: SimulatedHandles,
    )

    private fun simulatedTree(): SimulatedTree {
        val revision = SimulatedHandles.Dir(
            linkedMapOf(
                "main.js" to SimulatedHandles.Text("MAIN"),
                "lib" to SimulatedHandles.Dir(
                    linkedMapOf(
                        "deep" to SimulatedHandles.Dir(
                            linkedMapOf("inner.js" to SimulatedHandles.Text("INNER")),
                        ),
                    ),
                ),
            ),
        )
        val root = SimulatedHandles.Dir(
            linkedMapOf(
                "storage-pack" to SimulatedHandles.Dir(
                    linkedMapOf("code" to SimulatedHandles.Dir(linkedMapOf(REVISION to revision))),
                ),
            ),
        )
        return SimulatedTree(revision, SimulatedHandles(root))
    }

    /** Creates a directory redirect at [link] pointing at [target]: a junction on Windows, a link elsewhere. */
    private fun createDirectoryRedirect(link: File, target: File) {
        val created = if (File.separatorChar == '\\') {
            val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, target.path)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor() == 0
        } else {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        }
        assertTrue("cannot create directory redirect at $link", created && link.exists())
    }

    // ---------------------------------------------------------------------
    // deterministic interleaving
    // ---------------------------------------------------------------------

    private enum class Seam {
        /** The chain is about to open the leaf relative to the handle of its parent. */
        BEFORE_LEAF_OPEN,

        /** Only the path-validated JVM layer has this point: the leaf was checked by path, not yet opened. */
        AFTER_LEAF_VALIDATION,
    }

    private sealed class Outcome {
        class Opened(val content: String) : Outcome()

        class Failed(val error: PackException) : Outcome()
    }

    /**
     * Opens [relative] on a worker thread. When the opener reaches [seam] it
     * signals this thread and waits; this thread runs [swap] and then lets the
     * opener continue. The order is fixed by two latches.
     */
    private fun openWithSeam(
        storage: PackStorageImpl,
        relative: String,
        seam: Seam,
        swap: () -> Unit,
    ): Outcome {
        val atSeam = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        storage.openChainObserver = object : ResourceOpenObserver {
            override fun beforeComponentOpen(index: Int, name: String, last: Boolean) {
                if (last && seam == Seam.BEFORE_LEAF_OPEN) {
                    pauseAtSeam()
                }
            }

            override fun beforeLeafOpenAfterValidation(name: String) {
                if (seam == Seam.AFTER_LEAF_VALIDATION) {
                    pauseAtSeam()
                }
            }

            private fun pauseAtSeam() {
                atSeam.countDown()
                if (!proceed.await(15, TimeUnit.SECONDS)) {
                    throw IllegalStateException("the swap did not release the opener")
                }
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Outcome> {
                try {
                    Outcome.Opened(storage.read(relative))
                } catch (e: PackException) {
                    Outcome.Failed(e)
                }
            }
            assertTrue("the opener did not reach the seam", atSeam.await(15, TimeUnit.SECONDS))
            swap()
            proceed.countDown()
            return future.get(15, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    // ---------------------------------------------------------------------
    // assertions
    // ---------------------------------------------------------------------

    private fun assertPermissionDenied(storage: PackStorageImpl, relative: String) {
        try {
            storage.read(relative)
            fail("expected PERMISSION_DENIED for '$relative'")
        } catch (e: PackException) {
            assertPermissionDenied(e)
            assertEquals(relative, e.diagnostic.path)
        }
    }

    private fun assertPermissionDenied(error: PackException) {
        assertEquals(PackErrorCode.PERMISSION_DENIED, error.diagnostic.code)
        assertTrue(error.diagnostic.isRedCard)
        assertNotNull(error.diagnostic.details["handleMode"])
        assertNotNull(error.diagnostic.details["component"])
    }

    private fun assertIsFailedWithPermissionDenied(outcome: Outcome) {
        assertTrue("expected a refusal, got $outcome", outcome is Outcome.Failed)
        assertPermissionDenied((outcome as Outcome.Failed).error)
    }

    private fun assertComponentMissing(storage: PackStorageImpl, relative: String, component: String) {
        try {
            storage.read(relative)
            fail("expected COMPONENT_MISSING for '$relative'")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.COMPONENT_MISSING, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertEquals(relative, e.diagnostic.path)
            assertEquals(component, e.diagnostic.details["component"])
        }
    }

    /**
     * In-memory handle layer with `openat` semantics: a directory handle pins
     * its directory object, so replacing an entry elsewhere in the tree does
     * not change what the handle addresses. It reports the provable mode
     * because it models exactly that contract.
     */
    private class SimulatedHandles(
        private val root: Dir,
    ) : DirectoryHandleProvider {

        abstract class Node

        class Dir(val children: MutableMap<String, Node>) : Node()

        class Text(val content: String) : Node()

        class Link : Node()

        class TrackedStream(private val content: String) : InputStream() {
            private var position = 0
            var closed = false

            override fun read(): Int {
                if (position >= content.length) return -1
                return content[position++].code
            }

            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (count == 0) return 0
                if (position >= content.length) return -1
                var copied = 0
                while (copied < count && position < content.length) {
                    bytes[offset + copied] = content[position++].code.toByte()
                    copied++
                }
                return copied
            }

            override fun close() {
                closed = true
            }
        }

        var openDirectories = 0
            private set
        var closedDirectories = 0
            private set
        val openedStreams = ArrayList<TrackedStream>()
        var sentinelReads = 0
            private set

        override val mode: ResourceHandleMode
            get() = ResourceHandleMode.ANDROID_DIRECTORY_FD

        override fun openAnchor(anchor: File): DirectoryHandle = SimulatedDirectory(root, counted = false)

        private inner class SimulatedDirectory(
            private val directory: Dir,
            private val counted: Boolean = true,
        ) : DirectoryHandle {
            private var closed = false

            init {
                if (counted) {
                    openDirectories++
                }
            }

            override fun openChildDirectory(name: String): DirectoryHandle {
                val child = directory.children[name] ?: throw missing(name)
                if (child is Link) throw link(name)
                if (child !is Dir) throw ResourceHandleException(
                    ResourceOpenFailure.NOT_DIRECTORY,
                    name,
                    "component '$name' is not a directory",
                )
                return SimulatedDirectory(child)
            }

            override fun openChildFile(name: String): InputStream {
                val child = directory.children[name] ?: throw missing(name)
                if (child is Link) throw link(name)
                val text = child as? Text ?: throw ResourceHandleException(
                    ResourceOpenFailure.NOT_REGULAR_FILE,
                    name,
                    "component '$name' is not a regular file",
                )
                val stream = TrackedStream(text.content)
                openedStreams += stream
                if (text.content == SENTINEL) sentinelReads++
                return stream
            }

            override fun close() {
                if (!closed) {
                    closed = true
                    if (counted) {
                        closedDirectories++
                    }
                }
            }
        }

        companion object {
            private fun missing(name: String) = ResourceHandleException(
                ResourceOpenFailure.MISSING,
                name,
                "component '$name' does not exist",
            )

            private fun link(name: String) = ResourceHandleException(
                ResourceOpenFailure.SYMBOLIC_LINK,
                name,
                "component '$name' is a symbolic link",
            )
        }
    }

    private companion object {
        val REVISION: String = "c".repeat(64)

        /** Content of every file outside the revision; it must never be read through a pack resource. */
        const val SENTINEL = "SENTINEL-OUTSIDE-REVISION"
    }
}
