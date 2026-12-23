package io.legado.pack.storage

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackStorage
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.PackEpochGuard
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Optional capability implemented by the manager's [PackStorage]. DEX/native
 * runtime providers need a real file to hand to DexClassLoader/dlopen; they
 * must check for this interface instead of guessing paths or extracting files
 * to a shared directory.
 *
 * The returned path is inside the current read-only code revision and has
 * passed canonical containment checks. Callers must re-check the call context
 * before loading and must never expose the path to pack JS.
 */
interface PackRevisionFileAccess {
    fun revisionFile(relative: RelativePath): File?
}

public class PackStorageImpl(
    private val layout: PackStorageLayout,
    private val id: PackId,
    private val revision: RevisionId,
    private val guard: PackEpochGuard,
) : PackStorage, PackRevisionFileAccess {

    /**
     * Handle layer used by [openResource]. Production uses the platform
     * default; tests substitute a simulated provable layer or the Android one.
     */
    internal var resourceHandles: DirectoryHandleProvider = defaultResourceHandles()

    /**
     * Test seam observed at deterministic points of the [openResource] chain.
     * Null in production, so a production open performs no extra work for it.
     */
    internal var openChainObserver: ResourceOpenObserver? = null

    /** How [openResource] opens files on this runtime; see [ResourceHandleMode]. */
    internal val handleMode: ResourceHandleMode
        get() = resourceHandles.mode

    /**
     * Opens a read-only resource of the active revision.
     *
     * The file is never opened by its full path. Starting from the host's
     * trusted packs root, every component (`<packId>/code/<revision>/…`) is
     * opened relative to the handle of the previous component and a symbolic
     * link is never followed, so a directory or file replaced by a link
     * between two steps cannot redirect the open outside the revision. On
     * Android every step is a real descriptor (`openat` semantics) whose
     * ownership is verified with `fstat`; [ResourceHandleMode] states what
     * other runtimes guarantee.
     */
    override fun openResource(relative: RelativePath): InputStream {
        guard.ensureActive()
        val segments = resourceSegments(relative)
        val stream = try {
            ResourceOpenChain.open(resourceHandles, layout.packsRoot, segments) { openChainObserver }
        } catch (e: ResourceHandleException) {
            throw openFailure(relative, e)
        } catch (e: IOException) {
            throw openIoFailure(relative, e, component = null)
        } catch (e: RuntimeException) {
            // A handle layer must fail with a typed [ResourceHandleException];
            // anything else is still a red card, never an open by path.
            throw openIoFailure(relative, e, component = null)
        }
        // The revision may have been disabled, upgraded or uninstalled while
        // the chain was opening. Never hand a stream of a dead epoch to the
        // pack: release what was opened and fail.
        try {
            guard.ensureActive()
        } catch (inactive: Throwable) {
            try {
                stream.close()
            } catch (suppressed: IOException) {
                inactive.addSuppressed(suppressed)
            }
            throw inactive
        }
        return stream
    }

    override fun resourceExists(relative: RelativePath): Boolean {
        guard.ensureActive()
        return resolveRevision(relative).isFile
    }

    override fun dataFile(relative: RelativePath): File {
        guard.ensureActive()
        val dataRoot = layout.dataDir(id)
        // A symlink or directory reparse point (Windows junction) can keep a
        // lexical canonical path inside data/ while redirecting the real entry
        // elsewhere; reject every component of the private pack tree before
        // creating or resolving anything.
        rejectDataRedirects(relative)
        if (!dataRoot.exists() && !dataRoot.mkdirs() && !dataRoot.isDirectory) {
            throw AtomicFiles.ioFailure("cannot create pack data directory", dataRoot)
        }
        rejectDataRedirects(relative)
        val file = try {
            layout.resolveInData(id, relative)
        } catch (e: IllegalArgumentException) {
            throw dataEscape(relative, e)
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw AtomicFiles.ioFailure("cannot create pack data directory", parent)
        }
        // Re-canonicalize after creating parents so a symlinked parent cannot
        // redirect a previously contained path outside the pack; the component
        // walk also rejects links/reparse points the platform's canonicalFile
        // may not resolve (for example Windows directory junctions).
        rejectDataRedirects(relative)
        val contained = try {
            layout.resolveInData(id, relative)
        } catch (e: IllegalArgumentException) {
            throw dataEscape(relative, e)
        }
        if (!contained.path.startsWith(dataRoot.canonicalFile.path + File.separator) &&
            contained.path != dataRoot.canonicalFile.path
        ) {
            throw dataEscape(relative)
        }
        return contained
    }

    private fun rejectDataRedirects(relative: RelativePath) {
        val packDir = layout.packDir(id)
        val dataRoot = layout.dataDir(id)
        if (isRedirect(packDir) || isRedirect(dataRoot)) throw dataEscape(relative)
        var current = dataRoot
        for (segment in relative.value.split('/')) {
            current = File(current, segment)
            if (isRedirect(current)) throw dataEscape(relative)
        }
    }

    private fun isRedirect(file: File): Boolean =
        if (ResourceHandleProviders.isAndroidRuntime()) {
            AndroidDataPathInspector.isSymbolicLink(file)
        } else {
            JvmPathDirectoryHandleProvider.isSymbolicLinkOrRedirect(file)
        }

    private fun dataEscape(relative: RelativePath, cause: Throwable? = null): PackException =
        PackException(
            PackDiagnostic(
                code = PackErrorCode.PERMISSION_DENIED,
                message = "pack data path escapes its private directory",
                path = relative.value,
            ),
            cause,
        )

    override fun revisionFile(relative: RelativePath): File? {
        guard.ensureActive()
        val file = resolveRevision(relative)
        return if (file.isFile) file else null
    }

    private fun resolveRevision(relative: RelativePath): File {
        return try {
            layout.resolveInRevision(id, revision, relative)
        } catch (e: IllegalArgumentException) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "pack resource path escapes its revision",
                    path = relative.value,
                ),
                e,
            )
        }
    }

    private fun defaultResourceHandles(): DirectoryHandleProvider =
        ResourceHandleProviders.platform { openChainObserver }

    /**
     * Components from the trusted packs root down to the resource. Every
     * entry is a single name: [PackId], the layout's code directory name,
     * [RevisionId] and the segments of an already normalized [RelativePath].
     */
    private fun resourceSegments(relative: RelativePath): List<String> {
        val segments = ArrayList<String>(6)
        segments += id.value
        segments += layout.codeRoot(id).name
        segments += revision.value
        relative.value.split('/').forEach { segments += it }
        return segments
    }

    private fun resourceFile(relative: RelativePath): File =
        File(layout.revisionDir(id, revision), relative.value)

    private fun openFailure(relative: RelativePath, e: ResourceHandleException): PackException {
        val resource = relative.value
        val component = e.component
        val details = linkedMapOf(
            "component" to component,
            "handleMode" to handleMode.name,
        )
        return when (e.failure) {
            ResourceOpenFailure.MISSING -> PackException(
                PackDiagnostic(
                    code = PackErrorCode.COMPONENT_MISSING,
                    message = "pack resource '$resource' is missing",
                    path = resource,
                    details = details,
                ),
                e,
            )
            ResourceOpenFailure.NOT_DIRECTORY -> PackException(
                PackDiagnostic(
                    code = PackErrorCode.COMPONENT_MISSING,
                    message = "pack resource '$resource' is missing (component '$component' is not a directory)",
                    path = resource,
                    details = details,
                ),
                e,
            )
            ResourceOpenFailure.NOT_REGULAR_FILE -> PackException(
                PackDiagnostic(
                    code = PackErrorCode.COMPONENT_MISSING,
                    message = "pack resource '$resource' is not a regular file",
                    path = resource,
                    details = details,
                ),
                e,
            )
            ResourceOpenFailure.SYMBOLIC_LINK -> PackException(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "pack resource '$resource' escapes its revision through a symbolic link (component '$component')",
                    path = resource,
                    details = details,
                ),
                e,
            )
            ResourceOpenFailure.OWNERSHIP_MISMATCH -> PackException(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "pack resource '$resource' changed while it was opened (component '$component')",
                    path = resource,
                    details = details,
                ),
                e,
            )
            ResourceOpenFailure.IO -> openIoFailure(relative, e, component = component)
        }
    }

    /**
     * IO red card of [openResource]. Unlike [AtomicFiles.ioFailure] it also
     * records the handle mode and the component, so a failure can be told
     * apart by the layer that produced it.
     */
    private fun openIoFailure(relative: RelativePath, cause: Throwable, component: String?): PackException {
        val details = linkedMapOf("handleMode" to handleMode.name)
        if (component != null) {
            details["component"] = component
        }
        return PackException(
            PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = "cannot open pack resource: ${cause.message} (${resourceFile(relative).path})",
                path = relative.value,
                details = details,
            ),
            cause,
        )
    }
}

/** How [PackStorageImpl.openResource] opens a resource on the current runtime. */
internal enum class ResourceHandleMode {
    /**
     * Android. Every component is opened relative to the descriptor of its
     * parent (`/proc/self/fd/<dirfd>/<name>` with `O_NOFOLLOW`), the type of
     * each opened descriptor is checked with `fstat`, the opened file is
     * compared with its directory entry, and every unexpected failure is a red
     * card. This is the only mode with a handle-level guarantee.
     */
    ANDROID_DIRECTORY_FD,

    /**
     * Non-Android JVM without a provable directory-descriptor API (the Windows
     * desktop test host). The leaf is opened with `NOFOLLOW_LINKS`, which the
     * provider enforces on the opened file, and every directory is checked by
     * path right before the chain descends into it. A directory replaced after
     * that check and before the open is still followed, so this mode is a
     * disclosed degradation, never a handle-level guarantee.
     */
    JVM_PATH_VALIDATED,
}

/** One directory opened by a [DirectoryHandleProvider]; names are single path components. */
internal interface DirectoryHandle : AutoCloseable {
    /** Opens [name] as a directory relative to this handle, never following a symbolic link. */
    fun openChildDirectory(name: String): DirectoryHandle

    /** Opens [name] as a regular file relative to this handle, never following a symbolic link. */
    fun openChildFile(name: String): InputStream

    /** Releases the handle; idempotent. */
    override fun close()
}

/** Opens the trusted anchor directory of the pack tree; [ResourceOpenChain] descends from it. */
internal interface DirectoryHandleProvider {
    val mode: ResourceHandleMode

    /** Opens the host-supplied packs root: the trust anchor and the only path opened by name. */
    fun openAnchor(anchor: File): DirectoryHandle
}

/** Why a resource could not be opened through the handle chain. */
internal enum class ResourceOpenFailure {
    MISSING,
    NOT_DIRECTORY,
    NOT_REGULAR_FILE,
    SYMBOLIC_LINK,
    OWNERSHIP_MISMATCH,
    IO,
}

/** Typed failure raised by a [DirectoryHandleProvider]; [PackStorageImpl] maps it to a diagnostic. */
internal class ResourceHandleException(
    val failure: ResourceOpenFailure,
    val component: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Test seam of [ResourceOpenChain]. Nothing observes it in production. */
internal interface ResourceOpenObserver {
    /**
     * Called right before the component [name] at [index] is opened relative
     * to the handle of its parent. [last] is true for the resource itself.
     */
    fun beforeComponentOpen(index: Int, name: String, last: Boolean) {
    }

    /**
     * Used by the path-validated JVM layer only: called after the leaf has
     * been checked by path and before it is opened.
     */
    fun beforeLeafOpenAfterValidation(name: String) {
    }
}

/**
 * Opens [segments] below [anchor] one component at a time. Once a child
 * directory has been opened relative to its parent the parent is released:
 * from then on only the child's handle identifies the directory, so renaming
 * or replacing entries elsewhere in the tree cannot move the chain. The
 * returned stream owns the leaf handle; every directory handle is closed here.
 */
internal object ResourceOpenChain {

    fun open(
        provider: DirectoryHandleProvider,
        anchor: File,
        segments: List<String>,
        observer: () -> ResourceOpenObserver?,
    ): InputStream {
        require(segments.isNotEmpty()) { "resource chain needs at least one component" }
        var directory = provider.openAnchor(anchor)
        try {
            for (index in segments.indices) {
                val name = segments[index]
                if (index == segments.lastIndex) {
                    observer()?.beforeComponentOpen(index, name, true)
                    val stream = directory.openChildFile(name)
                    try {
                        directory.close()
                    } catch (closeFailure: Throwable) {
                        try {
                            stream.close()
                        } catch (suppressed: IOException) {
                            closeFailure.addSuppressed(suppressed)
                        }
                        throw closeFailure
                    }
                    return stream
                }
                observer()?.beforeComponentOpen(index, name, false)
                val child = directory.openChildDirectory(name)
                val parent = directory
                directory = child
                parent.close()
            }
            throw IllegalStateException("unreachable: the last component always returns")
        } catch (failure: Throwable) {
            try {
                directory.close()
            } catch (suppressed: IOException) {
                failure.addSuppressed(suppressed)
            }
            throw failure
        }
    }
}

internal object ResourceHandleProviders {

    fun platform(observer: () -> ResourceOpenObserver?): DirectoryHandleProvider =
        if (runsOnAndroid()) {
            AndroidOsDirectoryHandleProvider()
        } else {
            JvmPathDirectoryHandleProvider(observer)
        }

    /**
     * `android.*` classes also exist on the JVM unit-test classpath as stubs,
     * so the runtime is identified by VM properties instead of by classes.
     * ART reports the VM name "Dalvik" and an Android vendor; a JVM that was
     * mistaken for Android would fail every open with a red card (the stub
     * operations throw) rather than open by path.
     */
    private fun runsOnAndroid(): Boolean {
        val vmName = System.getProperty("java.vm.name").orEmpty()
        if (vmName.contains("Dalvik", ignoreCase = true)) {
            return true
        }
        return System.getProperty("java.specification.vendor").orEmpty().contains("Android", ignoreCase = true) ||
            System.getProperty("java.vendor").orEmpty().contains("Android", ignoreCase = true)
    }

    /** Shared runtime classification for the data-path redirect check. */
    internal fun isAndroidRuntime(): Boolean = runsOnAndroid()
}

/**
 * `lstat`-based redirect check for pack data paths on Android. Junction-like
 * reparse points do not exist on Android's filesystems; a symbolic link at any
 * component is rejected before the path is used.
 */
private object AndroidDataPathInspector {
    fun isSymbolicLink(file: File): Boolean {
        return try {
            val stat = Os.lstat(file.path)
            OsConstants.S_ISLNK(stat.st_mode)
        } catch (e: ErrnoException) {
            when (e.errno) {
                OsConstants.ENOENT, OsConstants.ENOTDIR -> false
                else -> throw AtomicFiles.ioFailure("cannot inspect pack data path", file, e)
            }
        }
    }
}

private fun closeSuppressing(fd: AndroidOsOps.Fd, failure: Throwable) {
    try {
        fd.close()
    } catch (suppressed: Throwable) {
        failure.addSuppressed(suppressed)
    }
}

private fun symlinkOrRedirect(component: String): ResourceHandleException =
    ResourceHandleException(
        ResourceOpenFailure.SYMBOLIC_LINK,
        component,
        "component '$component' is a symbolic link or another reparse point",
    )

// ---------------------------------------------------------------------------
// Android: directory descriptors + /proc/self/fd/<dirfd>/<name> (openat semantics)
// ---------------------------------------------------------------------------

/**
 * How a raw Android descriptor operation failed. The classification lives
 * where `android.system.OsConstants` is available, so the strategy above it
 * does not touch Android classes and can be exercised with a fake on the JVM.
 */
internal class AndroidOsFailure(
    val kind: AndroidOsFailureKind,
    val detail: String,
    cause: Throwable? = null,
) : IOException(detail, cause)

internal enum class AndroidOsFailureKind {
    MISSING,
    SYMBOLIC_LINK,
    NOT_DIRECTORY,
    PERMISSION,
    OTHER,
}

private fun AndroidOsFailure.toOpenFailure(component: String): ResourceHandleException =
    when (kind) {
        AndroidOsFailureKind.MISSING -> ResourceHandleException(
            ResourceOpenFailure.MISSING,
            component,
            "component '$component' does not exist",
            this,
        )
        AndroidOsFailureKind.SYMBOLIC_LINK -> ResourceHandleException(
            ResourceOpenFailure.SYMBOLIC_LINK,
            component,
            "component '$component' is a symbolic link",
            this,
        )
        AndroidOsFailureKind.NOT_DIRECTORY -> ResourceHandleException(
            ResourceOpenFailure.NOT_DIRECTORY,
            component,
            "component '$component' is not a directory",
            this,
        )
        AndroidOsFailureKind.PERMISSION, AndroidOsFailureKind.OTHER -> ResourceHandleException(
            ResourceOpenFailure.IO,
            component,
            detail,
            this,
        )
    }

/**
 * Raw UAPI flag values that `android.system.OsConstants` does not expose on
 * every supported API level.
 */
internal object AndroidOsFlags {
    /**
     * `O_CLOEXEC`. `OsConstants.O_CLOEXEC` only exists from API 27 and would
     * raise `NoSuchFieldError` on Android 7.x and earlier, while the kernel
     * value is the same on every Android ABI: it is defined once in
     * `asm-generic/fcntl.h` (`#define O_CLOEXEC 02000000`) and no
     * per-architecture header overrides it. `O_DIRECTORY` and `O_NOFOLLOW` do
     * differ between arm and x86, so they are never hard-coded: `O_NOFOLLOW`
     * comes from `OsConstants` at run time and `O_DIRECTORY`, which
     * `OsConstants` does not offer at all, is replaced by the `fstat` type
     * check after the open.
     */
    const val O_CLOEXEC: Int = 0x80000 // octal 02000000
}

/**
 * Raw descriptor operations behind the Android strategy. The production
 * implementation delegates to `android.system.Os`; tests use an in-memory
 * model of the same semantics.
 */
internal interface AndroidOsOps {
    /** An open descriptor. [number] is what `/proc/self/fd/<number>` resolves to. */
    abstract class Fd : AutoCloseable {
        abstract val number: Int

        /** Releases the descriptor; idempotent. */
        abstract override fun close()
    }

    /** `stat` of one filesystem object. */
    class Stat(
        val isDirectory: Boolean,
        val isRegularFile: Boolean,
        val isSymbolicLink: Boolean,
        val dev: Long,
        val ino: Long,
    )

    /** Flags of the anchor, which is opened through its trusted path and may be followed. */
    val anchorOpenFlags: Int

    /** Flags of a directory component: read-only and never follows a symbolic link. */
    val directoryOpenFlags: Int

    /** Flags of the leaf: as [directoryOpenFlags], plus non-blocking so no other file type can stall the open. */
    val fileOpenFlags: Int

    fun open(path: String, flags: Int): Fd

    /** `/proc/self/fd/<parentNumber>/<name>`: [name] resolved relative to an open directory. */
    fun childPath(parentNumber: Int, name: String): String

    /** `fstat` of an open descriptor. */
    fun stat(fd: Fd): Stat

    /** `lstat` of [path]; never follows a symbolic link in its last component. */
    fun statEntry(path: String): Stat

    /** `read` on an open descriptor; 0 means end of file. */
    fun read(fd: Fd, bytes: ByteArray, offset: Int, count: Int): Int
}

/** Android strategy: every component is opened relative to the descriptor of its parent. */
internal class AndroidOsDirectoryHandleProvider(
    private val ops: AndroidOsOps = RealAndroidOsOps(),
) : DirectoryHandleProvider {

    override val mode: ResourceHandleMode
        get() = ResourceHandleMode.ANDROID_DIRECTORY_FD

    override fun openAnchor(anchor: File): DirectoryHandle {
        val fd = try {
            ops.open(anchor.path, ops.anchorOpenFlags)
        } catch (e: AndroidOsFailure) {
            throw e.toOpenFailure(ANCHOR_COMPONENT)
        }
        return try {
            if (!ops.stat(fd).isDirectory) {
                throw ResourceHandleException(
                    ResourceOpenFailure.NOT_DIRECTORY,
                    ANCHOR_COMPONENT,
                    "pack root is not a directory",
                )
            }
            AndroidOsDirectoryHandle(ops, fd)
        } catch (failure: Throwable) {
            closeSuppressing(fd, failure)
            throw failure
        }
    }

    internal companion object {
        const val ANCHOR_COMPONENT: String = "<packsRoot>"
    }
}

internal class AndroidOsDirectoryHandle(
    private val ops: AndroidOsOps,
    private val fd: AndroidOsOps.Fd,
) : DirectoryHandle {

    override fun openChildDirectory(name: String): DirectoryHandle {
        val child = try {
            ops.open(ops.childPath(fd.number, name), ops.directoryOpenFlags)
        } catch (e: AndroidOsFailure) {
            throw e.toOpenFailure(name)
        }
        return try {
            val openedStat = ops.stat(child)
            if (!openedStat.isDirectory) {
                throw ResourceHandleException(
                    ResourceOpenFailure.NOT_DIRECTORY,
                    name,
                    "component '$name' is not a directory",
                )
            }
            verifyOwnership(name, openedStat)
            AndroidOsDirectoryHandle(ops, child)
        } catch (failure: Throwable) {
            closeSuppressing(child, failure)
            throw failure
        }
    }

    override fun openChildFile(name: String): InputStream {
        val leaf = try {
            ops.open(ops.childPath(fd.number, name), ops.fileOpenFlags)
        } catch (e: AndroidOsFailure) {
            throw e.toOpenFailure(name)
        }
        return try {
            val openedStat = ops.stat(leaf)
            if (!openedStat.isRegularFile) {
                throw ResourceHandleException(
                    ResourceOpenFailure.NOT_REGULAR_FILE,
                    name,
                    "component '$name' is not a regular file",
                )
            }
            verifyOwnership(name, openedStat)
            AndroidOsInputStream(ops, leaf)
        } catch (failure: Throwable) {
            closeSuppressing(leaf, failure)
            throw failure
        }
    }

    /**
     * The descriptor must be the entry named [name] in the directory this
     * handle refers to, and not an object that was swapped into the entry
     * after the open: the descriptor's `fstat` identity is compared with the
     * `lstat` identity of the entry, read relative to the same descriptor.
     */
    private fun verifyOwnership(name: String, openedStat: AndroidOsOps.Stat) {
        val entryStat = ops.statEntry(ops.childPath(fd.number, name))
        if (entryStat.isSymbolicLink ||
            entryStat.dev != openedStat.dev ||
            entryStat.ino != openedStat.ino
        ) {
            throw ResourceHandleException(
                ResourceOpenFailure.OWNERSHIP_MISMATCH,
                name,
                "component '$name' changed while it was opened",
            )
        }
    }

    override fun close() = fd.close()
}

/** Stream over one Android descriptor; closing the stream closes the descriptor. */
internal class AndroidOsInputStream(
    private val ops: AndroidOsOps,
    private val fd: AndroidOsOps.Fd,
) : InputStream() {

    @Volatile
    private var closed: Boolean = false

    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (offset < 0 || count < 0 || offset > bytes.size - count) {
            throw IndexOutOfBoundsException("offset=$offset count=$count length=${bytes.size}")
        }
        if (count == 0) {
            return 0
        }
        synchronized(fd) {
            if (closed) {
                throw IOException("pack resource stream is closed")
            }
            val read = ops.read(fd, bytes, offset, count)
            // read(2) reports end of file as 0; InputStream reports it as -1.
            return if (read == 0) -1 else read
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val count = read(single, 0, 1)
        return if (count <= 0) -1 else single[0].toInt() and 0xff
    }

    override fun close() {
        synchronized(fd) {
            if (closed) {
                return
            }
            closed = true
            fd.close()
        }
    }
}

/**
 * [AndroidOsOps] over `android.system.Os`. The descriptor number that
 * `/proc/self/fd/<n>` needs is only readable through `ParcelFileDescriptor`,
 * so each open is duplicated once into a descriptor owned by this class.
 */
private class RealAndroidOsOps : AndroidOsOps {

    private class OwnedFd(private val pfd: ParcelFileDescriptor) : AndroidOsOps.Fd() {
        private var closed: Boolean = false

        override val number: Int
            get() = pfd.fd

        val descriptor: FileDescriptor
            get() = pfd.fileDescriptor

        override fun close() {
            if (closed) {
                return
            }
            closed = true
            try {
                pfd.close()
            } catch (e: IOException) {
                throw AndroidOsFailure(AndroidOsFailureKind.OTHER, "cannot close descriptor: ${e.message}", e)
            }
        }
    }

    override val anchorOpenFlags: Int
        get() = OsConstants.O_RDONLY or AndroidOsFlags.O_CLOEXEC

    override val directoryOpenFlags: Int
        get() = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or AndroidOsFlags.O_CLOEXEC

    override val fileOpenFlags: Int
        get() = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
            AndroidOsFlags.O_CLOEXEC

    override fun open(path: String, flags: Int): AndroidOsOps.Fd {
        val raw = os { Os.open(path, flags, 0) }
        val owned = try {
            os { ParcelFileDescriptor.dup(raw) }
        } catch (failure: Throwable) {
            try {
                Os.close(raw)
            } catch (suppressed: Throwable) {
                failure.addSuppressed(suppressed)
            }
            throw failure
        }
        try {
            os { Os.close(raw) }
        } catch (failure: Throwable) {
            try {
                owned.close()
            } catch (suppressed: Throwable) {
                failure.addSuppressed(suppressed)
            }
            throw failure
        }
        return OwnedFd(owned)
    }

    override fun childPath(parentNumber: Int, name: String): String =
        "/proc/self/fd/$parentNumber/$name"

    override fun stat(fd: AndroidOsOps.Fd): AndroidOsOps.Stat =
        toStat(os { Os.fstat((fd as OwnedFd).descriptor) })

    override fun statEntry(path: String): AndroidOsOps.Stat = toStat(os { Os.lstat(path) })

    override fun read(fd: AndroidOsOps.Fd, bytes: ByteArray, offset: Int, count: Int): Int =
        os { Os.read((fd as OwnedFd).descriptor, bytes, offset, count) }

    private fun toStat(stat: StructStat): AndroidOsOps.Stat = AndroidOsOps.Stat(
        isDirectory = OsConstants.S_ISDIR(stat.st_mode),
        isRegularFile = OsConstants.S_ISREG(stat.st_mode),
        isSymbolicLink = OsConstants.S_ISLNK(stat.st_mode),
        dev = stat.st_dev,
        ino = stat.st_ino,
    )

    private inline fun <T> os(call: () -> T): T = try {
        call()
    } catch (e: ErrnoException) {
        throw AndroidOsFailure(kindOf(e.errno), "os call failed: ${e.message}", e)
    } catch (e: IOException) {
        throw AndroidOsFailure(AndroidOsFailureKind.OTHER, "os call failed: ${e.message}", e)
    }

    private fun kindOf(errno: Int): AndroidOsFailureKind = when (errno) {
        OsConstants.ENOENT -> AndroidOsFailureKind.MISSING
        OsConstants.ELOOP -> AndroidOsFailureKind.SYMBOLIC_LINK
        OsConstants.ENOTDIR -> AndroidOsFailureKind.NOT_DIRECTORY
        OsConstants.EACCES, OsConstants.EPERM -> AndroidOsFailureKind.PERMISSION
        else -> AndroidOsFailureKind.OTHER
    }
}

// ---------------------------------------------------------------------------
// Non-Android JVM (test hosts): path validation + NOFOLLOW_LINKS on the leaf
// ---------------------------------------------------------------------------

/**
 * Disclosed degradation for JVMs without a directory-descriptor API. Each
 * directory is checked by path immediately before the chain enters it and the
 * leaf is opened with `NOFOLLOW_LINKS`, which the provider enforces on the
 * file it opened. A directory replaced after its check but before the open is
 * still followed by the provider, so [ResourceHandleMode.JVM_PATH_VALIDATED]
 * is not a handle-level guarantee.
 */
internal class JvmPathDirectoryHandleProvider(
    private val observer: () -> ResourceOpenObserver?,
) : DirectoryHandleProvider {

    override val mode: ResourceHandleMode
        get() = ResourceHandleMode.JVM_PATH_VALIDATED

    override fun openAnchor(anchor: File): DirectoryHandle {
        val path = anchor.toPath()
        if (!readAttributes(path, ANCHOR_COMPONENT, follow = true).isDirectory) {
            throw ResourceHandleException(
                ResourceOpenFailure.NOT_DIRECTORY,
                ANCHOR_COMPONENT,
                "pack root is not a directory",
            )
        }
        return JvmPathDirectoryHandle(path, observer)
    }

    internal companion object {
        const val ANCHOR_COMPONENT: String = "<packsRoot>"

        fun readAttributes(path: Path, component: String, follow: Boolean): BasicFileAttributes =
            try {
                if (follow) {
                    Files.readAttributes(path, BasicFileAttributes::class.java)
                } else {
                    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }
            } catch (e: NoSuchFileException) {
                throw ResourceHandleException(
                    ResourceOpenFailure.MISSING,
                    component,
                    "component '$component' does not exist",
                    e,
                )
            } catch (e: IOException) {
                throw ResourceHandleException(
                    ResourceOpenFailure.IO,
                    component,
                    e.message ?: e.javaClass.simpleName,
                    e,
                )
            }

        fun openLeaf(path: Path): java.nio.channels.SeekableByteChannel =
            Files.newByteChannel(path, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))

        /**
         * Symlink/reparse-point check for a pack data path component. A
         * Windows directory junction reports `isOther` under NOFOLLOW_LINKS
         * while `File.canonicalFile` may leave its path lexically unchanged,
         * so the dataFile containment check must ask the filesystem directly.
         * A missing component is not a redirect (it will be created if needed).
         */
        fun isSymbolicLinkOrRedirect(file: File): Boolean {
            return try {
                val attributes = Files.readAttributes(
                    file.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                attributes.isSymbolicLink || attributes.isOther
            } catch (_: NoSuchFileException) {
                false
            } catch (e: IOException) {
                throw AtomicFiles.ioFailure("cannot inspect pack data path", file, e)
            }
        }
    }
}

internal class JvmPathDirectoryHandle(
    private val directory: Path,
    private val observer: () -> ResourceOpenObserver?,
) : DirectoryHandle {

    override fun openChildDirectory(name: String): DirectoryHandle {
        val child = directory.resolve(name)
        val attributes = JvmPathDirectoryHandleProvider.readAttributes(child, name, follow = false)
        if (attributes.isSymbolicLink || attributes.isOther) {
            throw symlinkOrRedirect(name)
        }
        if (!attributes.isDirectory) {
            throw ResourceHandleException(
                ResourceOpenFailure.NOT_DIRECTORY,
                name,
                "component '$name' is not a directory",
            )
        }
        return JvmPathDirectoryHandle(child, observer)
    }

    override fun openChildFile(name: String): InputStream {
        val leaf = directory.resolve(name)
        val attributes = JvmPathDirectoryHandleProvider.readAttributes(leaf, name, follow = false)
        if (attributes.isSymbolicLink || attributes.isOther) {
            throw symlinkOrRedirect(name)
        }
        if (!attributes.isRegularFile) {
            throw ResourceHandleException(
                ResourceOpenFailure.NOT_REGULAR_FILE,
                name,
                "component '$name' is not a regular file",
            )
        }
        observer()?.beforeLeafOpenAfterValidation(name)
        val channel = try {
            JvmPathDirectoryHandleProvider.openLeaf(leaf)
        } catch (e: IOException) {
            // The provider opens the leaf without following a link, so a link
            // swapped in after the check above surfaces here.
            if (Files.isSymbolicLink(leaf)) {
                throw ResourceHandleException(
                    ResourceOpenFailure.SYMBOLIC_LINK,
                    name,
                    "component '$name' is a symbolic link",
                    e,
                )
            }
            throw ResourceHandleException(
                ResourceOpenFailure.IO,
                name,
                e.message ?: e.javaClass.simpleName,
                e,
            )
        }
        return Channels.newInputStream(channel)
    }

    /** This layer holds no directory resource; only the leaf channel is a real handle. */
    override fun close() = Unit
}
