package io.legado.pack.storage

import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.PackEpochGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T2 (openResource TOCTOU), Android strategy. The strategy runs on
 * `android.system.Os` in production, which the JVM cannot execute, so it is
 * driven here through [AndroidOsOps] with an in-memory model of the kernel
 * semantics it relies on:
 *
 * * `/proc/self/fd/<dirfd>/<name>` resolves [name] relative to the open
 *   directory descriptor, whatever happened to the path it was opened from;
 * * `O_NOFOLLOW` makes the open of a symbolic link fail with `ELOOP`;
 * * `fstat` reports the type and identity of the opened descriptor.
 *
 * These tests check the strategy's use of that contract (flags, paths, type
 * and ownership checks, descriptor hygiene, red-card failures). They do not
 * verify the kernel or SELinux behaviour itself, which needs a device.
 */
class AndroidOsHandleStrategyTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun chainOpensEveryComponentRelativeToParentFdThroughProcSelfFd() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["main.js"] = FakeAndroidOs.Text("MAIN")
            children["lib"] = FakeAndroidOs.Dir(
                linkedMapOf("inner.js" to FakeAndroidOs.Text("INNER")),
            )
        }
        val storage = storage(fake)

        assertEquals("INNER", storage.read("lib/inner.js"))
        // The anchor is descriptor 3 and the only path opened by name; every
        // later open goes through the descriptor of its parent.
        assertFalse(fake.openCalls.first().first.startsWith("/proc/self/fd/"))
        assertEquals(
            listOf(
                "/proc/self/fd/3/demo-pack",
                "/proc/self/fd/4/code",
                "/proc/self/fd/5/${FakeAndroidOs.REVISION}",
                "/proc/self/fd/6/lib",
                "/proc/self/fd/7/inner.js",
            ),
            fake.openCalls.drop(1).map { it.first },
        )
        assertEquals(
            listOf(
                FakeAndroidOs.O_RDONLY or FakeAndroidOs.O_CLOEXEC,
                FakeAndroidOs.DIRECTORY_FLAGS,
                FakeAndroidOs.DIRECTORY_FLAGS,
                FakeAndroidOs.DIRECTORY_FLAGS,
                FakeAndroidOs.DIRECTORY_FLAGS,
                FakeAndroidOs.FILE_FLAGS,
            ),
            fake.openCalls.map { it.second },
        )
        // read() closed the stream, so nothing is left open.
        assertEquals(0, fake.openFdCount)

        // The leaf descriptor lives exactly as long as the stream, and the
        // stream reports end of file as -1, not as the 0 of read(2).
        val stream = storage.openResource(RelativePath.require("main.js"))
        assertEquals(1, fake.openFdCount)
        stream.close()
        assertEquals(0, fake.openFdCount)
        val toEnd = storage.openResource(RelativePath.require("lib/inner.js"))
        assertEquals("INNER", String(toEnd.readBytes(), Charsets.UTF_8))
        assertEquals(-1, toEnd.read())
        toEnd.close()
        assertEquals(0, fake.openFdCount)
    }

    @Test
    fun leafSymlinkIsRefusedByNoFollowAndMappedToPermissionDenied() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["main.js"] = FakeAndroidOs.Symlink()
            children["sentinel.txt"] = FakeAndroidOs.Text("SENTINEL")
        }
        val storage = storage(fake)

        assertPermissionDenied(storage, "main.js")

        // The refusal comes from the open itself: no descriptor was created
        // for the link and nothing was read.
        assertEquals("${underRevision("main.js")}", fake.openCalls.last().first)
        assertTrue(fake.openCalls.last().second and FakeAndroidOs.O_NOFOLLOW != 0)
        assertEquals(0, fake.openFdCount)
        assertTrue(fake.textReads.isEmpty())
    }

    @Test
    fun intermediateSymlinkIsRefusedByNoFollow() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["lib"] = FakeAndroidOs.Symlink()
        }
        val storage = storage(fake)

        val error = assertPermissionDenied(storage, "lib/inner.js")
        assertEquals("lib", error.diagnostic.details["component"])
        assertEquals(underRevision("lib"), fake.openCalls.last().first)
        assertTrue(fake.openCalls.last().second and FakeAndroidOs.O_NOFOLLOW != 0)
        // The revision's descriptor is released and nothing was opened below the link.
        assertEquals(0, fake.openFdCount)
        assertTrue(fake.openCalls.none { it.first.endsWith("/inner.js") })
    }

    @Test
    fun openedFdOwnershipIsVerifiedAgainstDirectoryEntry() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["main.js"] = FakeAndroidOs.Text("ORIGINAL")
        }
        // The entry is replaced by a different object right after the open.
        fake.swapEntryAfterOpen = "main.js"
        val storage = storage(fake)

        val error = assertPermissionDenied(storage, "main.js")
        assertTrue(error.diagnostic.message.contains("changed while it was opened"))
        assertEquals("main.js", error.diagnostic.details["component"])
        // The descriptor that no longer matches its entry is closed and never read.
        assertEquals(0, fake.openFdCount)
        assertTrue(fake.textReads.isEmpty())
    }

    @Test
    fun nonRegularLeafIsRejectedAndFdClosed() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            // Not a regular file and not a link: a pipe, a device or a socket.
            children["pipe"] = FakeAndroidOs.Other()
        }
        val storage = storage(fake)

        val error = assertComponentMissing(storage, "pipe")
        assertTrue(error.diagnostic.message.contains("not a regular file"))
        assertEquals("pipe", error.diagnostic.details["component"])
        // The leaf was opened non-blocking, recognised by fstat and closed.
        assertEquals(listOf("/proc/self/fd/6/pipe"), fake.openCalls.map { it.first }.drop(4))
        assertTrue(fake.openCalls.last().second and FakeAndroidOs.O_NONBLOCK != 0)
        assertEquals(0, fake.openFdCount)
        assertTrue(fake.textReads.isEmpty())
    }

    @Test
    fun regularFileAsDirectoryComponentIsRejectedAndFdClosed() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["flat.js"] = FakeAndroidOs.Text("FLAT")
        }
        val storage = storage(fake)

        val error = assertComponentMissing(storage, "flat.js/x.js")
        assertTrue(error.diagnostic.message.contains("is not a directory"))
        assertEquals("flat.js", error.diagnostic.details["component"])
        // The chain stops at the component that is not a directory.
        assertTrue(fake.openCalls.any { it.first == underRevision("flat.js") })
        assertTrue(fake.openCalls.none { it.first.endsWith("/x.js") })
        assertEquals(0, fake.openFdCount)
    }

    @Test
    fun unexpectedOsFailureIsRedCardWithoutPathFallback() {
        val fake = FakeAndroidOs()
        fake.withRevision {
            children["main.js"] = FakeAndroidOs.Text("MAIN")
        }
        // `code` is descriptor 5; opening the revision through it fails.
        fake.failOpenAt = "/proc/self/fd/5/${FakeAndroidOs.REVISION}"
        fake.failOpenWith = IllegalStateException("descriptor table broken")
        val storage = storage(fake)

        try {
            storage.read("main.js")
            fail("expected a red card")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.IO_FAILED, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertTrue(e.diagnostic.message.contains("descriptor table broken"))
            assertEquals(ResourceHandleMode.ANDROID_DIRECTORY_FD.name, e.diagnostic.details["handleMode"])
        }
        // No retry by path: the only path ever opened by name is the anchor.
        assertFalse(fake.openCalls.first().first.startsWith("/proc/self/fd/"))
        assertTrue(fake.openCalls.drop(1).all { it.first.startsWith("/proc/self/fd/") })
        assertEquals(4, fake.openCalls.size)
        assertEquals(0, fake.openFdCount)
    }

    @Test
    fun allFdsAreClosedAfterSuccessAndAfterEveryFailure() {
        val scenarios = ArrayList<Pair<String, () -> Unit>>()

        scenarios += "after a successful open whose stream was closed" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["main.js"] = FakeAndroidOs.Text("MAIN") }
            assertEquals("MAIN", storage(fake).read("main.js"))
            assertNoFdLeft(fake)
        }
        scenarios += "after a refused leaf link" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["main.js"] = FakeAndroidOs.Symlink() }
            assertPermissionDenied(storage(fake), "main.js")
            assertNoFdLeft(fake)
        }
        scenarios += "after a refused directory link" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["lib"] = FakeAndroidOs.Symlink() }
            assertPermissionDenied(storage(fake), "lib/inner.js")
            assertNoFdLeft(fake)
        }
        scenarios += "after an ownership mismatch" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["main.js"] = FakeAndroidOs.Text("ORIGINAL") }
            fake.swapEntryAfterOpen = "main.js"
            assertPermissionDenied(storage(fake), "main.js")
            assertNoFdLeft(fake)
        }
        scenarios += "after a leaf that is not a regular file" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["pipe"] = FakeAndroidOs.Other() }
            assertComponentMissing(storage(fake), "pipe")
            assertNoFdLeft(fake)
        }
        scenarios += "after an unexpected descriptor failure" to {
            val fake = FakeAndroidOs()
            fake.withRevision { children["main.js"] = FakeAndroidOs.Text("MAIN") }
            fake.failOpenAt = "/proc/self/fd/4/code"
            fake.failOpenWith = IllegalStateException("descriptor table broken")
            try {
                storage(fake).read("main.js")
                fail("expected a red card")
            } catch (_: PackException) {
                // A red card is the expected outcome.
            }
            assertNoFdLeft(fake)
        }

        assertEquals(6, scenarios.size)
        for ((label, scenario) in scenarios) {
            scenario()
            // The descriptor hygiene is asserted inside each scenario; the
            // label is kept so a failure names the scenario.
            assertTrue(label, label.isNotBlank())
        }
    }

    // ---------------------------------------------------------------------
    // fixture
    // ---------------------------------------------------------------------

    /** The revision directory is descriptor 6: anchor 3, pack 4, code 5. */
    private fun underRevision(name: String): String = "/proc/self/fd/6/$name"

    private fun storage(fake: FakeAndroidOs): PackStorageImpl =
        PackStorageImpl(
            PackStorageLayout(temp.root),
            PackId.require("demo-pack"),
            RevisionId.require(FakeAndroidOs.REVISION),
            PackEpochGuard { true },
        ).apply { resourceHandles = AndroidOsDirectoryHandleProvider(fake) }

    private fun assertPermissionDenied(storage: PackStorageImpl, relative: String): PackException {
        try {
            storage.read(relative)
            fail("expected PERMISSION_DENIED for '$relative'")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.PERMISSION_DENIED, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertEquals(relative, e.diagnostic.path)
            assertEquals(ResourceHandleMode.ANDROID_DIRECTORY_FD.name, e.diagnostic.details["handleMode"])
            return e
        }
        throw AssertionError("unreachable")
    }

    private fun assertComponentMissing(storage: PackStorageImpl, relative: String): PackException {
        try {
            storage.read(relative)
            fail("expected COMPONENT_MISSING for '$relative'")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.COMPONENT_MISSING, e.diagnostic.code)
            assertTrue(e.diagnostic.isRedCard)
            assertEquals(relative, e.diagnostic.path)
            return e
        }
        throw AssertionError("unreachable")
    }

    private fun assertNoFdLeft(fake: FakeAndroidOs) {
        assertEquals("open descriptors left", 0, fake.openFdCount)
        assertEquals("every descriptor must be closed exactly once", fake.openedFdCount, fake.closedFds.size)
    }

    private fun PackStorageImpl.read(relative: String): String =
        openResource(RelativePath.require(relative)).use { String(it.readBytes(), Charsets.UTF_8) }

    private class FakeAndroidOs : AndroidOsOps {

        sealed class Node {
            val ino: Long = nextIno++
        }

        class Dir(val children: MutableMap<String, Node> = LinkedHashMap()) : Node()

        class Text(val content: String) : Node()

        /** A symbolic link; the model never follows it, as the kernel does with O_NOFOLLOW. */
        class Symlink : Node()

        /** Any other file type: pipe, device or socket. */
        class Other : Node()

        inner class FakeFd(override val number: Int) : AndroidOsOps.Fd() {
            private var closed = false

            override fun close() {
                if (closed) {
                    return
                }
                closed = true
                open.remove(number)
                closedFds += number
            }
        }

        val root = Dir()
        val openCalls = ArrayList<Pair<String, Int>>()
        val textReads = ArrayList<String>()
        val closedFds = ArrayList<Int>()

        /** Name of an entry that is replaced by another object right after it was opened. */
        var swapEntryAfterOpen: String? = null

        /** Makes the open of exactly this path fail with [failOpenWith]. */
        var failOpenAt: String? = null
        var failOpenWith: RuntimeException? = null

        private val open = HashMap<Int, Node>()
        private val positions = HashMap<Int, Int>()
        private var nextFd = 3
        private var opened = 0

        override val anchorOpenFlags: Int = O_RDONLY or O_CLOEXEC

        override val directoryOpenFlags: Int = DIRECTORY_FLAGS

        override val fileOpenFlags: Int = FILE_FLAGS

        val openFdCount: Int
            get() = open.size

        val openedFdCount: Int
            get() = opened

        fun withRevision(block: Dir.() -> Unit) {
            val revision = Dir()
            revision.block()
            root.children["demo-pack"] = Dir(
                linkedMapOf("code" to Dir(linkedMapOf(REVISION to revision))),
            )
        }

        override fun open(path: String, flags: Int): AndroidOsOps.Fd {
            openCalls += path to flags
            if (path == failOpenAt) {
                throw failOpenWith ?: IllegalStateException("open failure requested without a cause")
            }
            val node: Node = if (!path.startsWith(PROC_SELF_FD_PREFIX)) {
                root
            } else {
                val parent = directoryOf(path)
                val name = nameOf(path)
                val child = parent.children[name]
                    ?: throw AndroidOsFailure(AndroidOsFailureKind.MISSING, "open($path): ENOENT")
                if (child is Symlink) {
                    throw AndroidOsFailure(AndroidOsFailureKind.SYMBOLIC_LINK, "open($path): ELOOP")
                }
                if (swapEntryAfterOpen == name) {
                    parent.children[name] = Text("SWAPPED")
                }
                child
            }
            val number = nextFd++
            open[number] = node
            opened++
            return FakeFd(number)
        }

        override fun childPath(parentNumber: Int, name: String): String =
            "/proc/self/fd/$parentNumber/$name"

        override fun stat(fd: AndroidOsOps.Fd): AndroidOsOps.Stat {
            val node = open[fd.number]
                ?: throw AndroidOsFailure(AndroidOsFailureKind.OTHER, "fstat(${fd.number}): EBADF")
            return node.toStat()
        }

        override fun statEntry(path: String): AndroidOsOps.Stat {
            val entry = directoryOf(path).children[nameOf(path)]
                ?: throw AndroidOsFailure(AndroidOsFailureKind.MISSING, "lstat($path): ENOENT")
            return entry.toStat()
        }

        override fun read(fd: AndroidOsOps.Fd, bytes: ByteArray, offset: Int, count: Int): Int {
            val node = open[fd.number] as? Text
                ?: throw AndroidOsFailure(AndroidOsFailureKind.OTHER, "read(${fd.number}): not a regular file")
            val position = positions[fd.number] ?: 0
            if (position == 0) {
                textReads += node.content
            }
            val content = node.content.toByteArray(Charsets.UTF_8)
            var copied = 0
            while (copied < count && position + copied < content.size) {
                bytes[offset + copied] = content[position + copied]
                copied++
            }
            positions[fd.number] = position + copied
            return copied
        }

        private fun directoryOf(path: String): Dir {
            val match = CHILD.matchEntire(path)
                ?: throw AndroidOsFailure(AndroidOsFailureKind.OTHER, "not a descriptor-relative path: $path")
            return open[match.groupValues[1].toInt()] as? Dir
                ?: throw AndroidOsFailure(
                    AndroidOsFailureKind.OTHER,
                    "parent descriptor of $path is not an open directory",
                )
        }

        private fun nameOf(path: String): String = CHILD.matchEntire(path)!!.groupValues[2]

        private fun Node.toStat(): AndroidOsOps.Stat = AndroidOsOps.Stat(
            isDirectory = this is Dir,
            isRegularFile = this is Text,
            isSymbolicLink = this is Symlink,
            dev = 1L,
            ino = ino,
        )

        companion object {
            /** The revision directory name, as the layout derives it from the RevisionId. */
            const val REVISION = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

            // Values of the x86_64 Linux UAPI, to mirror what the real ops
            // pass on that ABI. The strategy only forwards them.
            const val O_RDONLY = 0
            const val O_NONBLOCK = 0x800
            const val O_NOFOLLOW = 0x20000
            const val O_CLOEXEC = 0x80000
            const val DIRECTORY_FLAGS = O_RDONLY or O_NOFOLLOW or O_CLOEXEC
            const val FILE_FLAGS = O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC

            private const val PROC_SELF_FD_PREFIX = "/proc/self/fd/"
            private val CHILD = Regex("^/proc/self/fd/(\\d+)/([^/]+)$")
            private var nextIno = 1L
        }
    }
}
