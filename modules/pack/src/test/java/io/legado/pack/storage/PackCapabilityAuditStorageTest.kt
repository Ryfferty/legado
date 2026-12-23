package io.legado.pack.storage

import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackJsPrimitiveFacade
import io.legado.pack.api.PackStorage
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.primitives.PackEpochGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F6-01 capability audit for pack-isolated files and the JS vs trusted
 * DEX/native API split.
 *
 * The T2 handle-chain tests (PackStorageImplResourceHandleTest 12 +
 * AndroidOsHandleStrategyTest 8) stay the proof for resource opens; this class
 * adds the capability-exit evidence they do not cover: a writable data
 * round-trip that persists across storage rebuild, cross-pack/traversal/
 * symlink escape rejection for dataFile, and the explicit separation of the
 * JS primitive facade from the trusted File-returning storage API.
 */
class PackCapabilityAuditStorageTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun legalResourceAndDataRoundTripPersistsAcrossStorageRebuild() {
        val root = temp.newFolder("packs")
        val layout = PackStorageLayout(root)
        val id = PackId.require("audit-storage-pack")
        val revision = RevisionId.require("a".repeat(64))
        val revisionDir = layout.revisionDir(id, revision)
        assertTrue(revisionDir.mkdirs())
        val resourceFile = File(revisionDir, "assets/config.txt")
        assertTrue(resourceFile.parentFile.mkdirs())
        resourceFile.writeText("resource-content", Charsets.UTF_8)

        val active = AtomicBoolean(true)
        val storage = PackStorageImpl(layout, id, revision, PackEpochGuard { active.get() })
        val resource = RelativePath.require("assets/config.txt")
        assertTrue(storage.resourceExists(resource))
        assertEquals(
            "resource-content",
            storage.openResource(resource).use { String(it.readBytes(), Charsets.UTF_8) },
        )

        // Writable private data: write, read back, then read again through a
        // rebuilt storage instance (persistence across process rebuild).
        val relative = RelativePath.require("accounts/state.json")
        val dataFile = storage.dataFile(relative)
        dataFile.writeText("saved-data", Charsets.UTF_8)
        assertEquals("saved-data", dataFile.readText(Charsets.UTF_8))
        assertTrue(dataFile.canonicalPath.startsWith(layout.dataDir(id).canonicalPath))

        val rebuilt = PackStorageImpl(layout, id, revision, PackEpochGuard { true })
        assertEquals(
            "resource-content",
            rebuilt.openResource(resource).use { String(it.readBytes(), Charsets.UTF_8) },
        )
        val rebuiltData = rebuilt.dataFile(relative)
        assertEquals(dataFile.canonicalFile, rebuiltData.canonicalFile)
        assertEquals("saved-data", rebuiltData.readText(Charsets.UTF_8))

        // Trusted DEX/native revisionFile returns a real File for the
        // immutable code revision; it is a different surface from openResource.
        val trustedAccess: PackRevisionFileAccess = rebuilt
        val revisionFile = trustedAccess.revisionFile(resource)
        assertNotNull(revisionFile)
        assertTrue(revisionFile!!.isFile)
        assertEquals(resourceFile.canonicalFile, revisionFile.canonicalFile)
        assertNull(trustedAccess.revisionFile(RelativePath.require("missing.txt")))

        active.set(false)
        try {
            storage.dataFile(relative)
            fail("expected stale epoch dataFile to fail")
        } catch (_: PackCancelledException) {
        }
        try {
            storage.openResource(resource)
            fail("expected stale epoch openResource to fail")
        } catch (_: PackCancelledException) {
        }
    }

    @Test
    fun crossPackTraversalAndSymlinkEscapesAreRejected() {
        val root = temp.newFolder("packs")
        val layout = PackStorageLayout(root)
        val idA = PackId.require("audit-pack-a")
        val idB = PackId.require("audit-pack-b")
        val revA = RevisionId.require("a".repeat(64))
        val revB = RevisionId.require("b".repeat(64))
        val revisionA = layout.revisionDir(idA, revA)
        val revisionB = layout.revisionDir(idB, revB)
        assertTrue(revisionA.mkdirs())
        assertTrue(revisionB.mkdirs())
        File(revisionB, "secret-b.txt").writeText("B-RESOURCE", Charsets.UTF_8)
        File(revisionA, "own.txt").writeText("A-RESOURCE", Charsets.UTF_8)

        // Traversal and absolute paths are rejected at the RelativePath
        // boundary before any storage call can see them.
        assertNull(RelativePath.parse("../audit-pack-b/code/$revB/secret-b.txt"))
        assertNull(RelativePath.parse("../audit-pack-b/data/secret.txt"))
        assertNull(RelativePath.parse("audit-pack-b/../secret.txt"))
        assertNull(RelativePath.parse("/audit-pack-b/data/secret.txt"))
        assertNull(RelativePath.parse("..\\audit-pack-b\\data\\secret.txt"))

        val storageA = PackStorageImpl(layout, idA, revA, PackEpochGuard { true })
        // A resource that exists only in pack B is not visible through pack A.
        val secret = RelativePath.require("secret-b.txt")
        assertFalse(storageA.resourceExists(secret))
        try {
            storageA.openResource(secret)
            fail("expected cross-pack resource open to fail")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.COMPONENT_MISSING, e.diagnostic.code)
        }
        // Even a path shaped like another pack's revision is just a missing
        // component inside pack A's own revision root.
        val crossPackShaped = RelativePath.require("audit-pack-b/code/$revB/secret-b.txt")
        assertFalse(storageA.resourceExists(crossPackShaped))
        try {
            storageA.openResource(crossPackShaped)
            fail("expected pack-shaped path inside A to fail")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.COMPONENT_MISSING, e.diagnostic.code)
        }
        assertEquals(
            "A-RESOURCE",
            storageA.openResource(RelativePath.require("own.txt")).use { String(it.readBytes(), Charsets.UTF_8) },
        )

        // dataFile rejects a symlink/redirect that escapes into another pack's
        // private data directory.
        val dataA = layout.dataDir(idA)
        val dataB = layout.dataDir(idB)
        assertTrue(dataA.mkdirs())
        assertTrue(dataB.mkdirs())
        File(dataB, "secret.txt").writeText("B-DATA-SECRET", Charsets.UTF_8)
        val redirect = File(dataA, "escape")
        createDirectoryRedirect(redirect, dataB)
        try {
            try {
                storageA.dataFile(RelativePath.require("escape/secret.txt"))
                fail("expected symlink escape in dataFile to be rejected")
            } catch (e: PackException) {
                assertEquals(PackErrorCode.PERMISSION_DENIED, e.diagnostic.code)
                assertTrue(e.diagnostic.isRedCard)
            }
            // A plain in-pack path still resolves (the redirect itself is the
            // thing refused, not all data writes).
            val normal = storageA.dataFile(RelativePath.require("normal/state.json"))
            assertTrue(normal.canonicalPath.startsWith(dataA.canonicalPath))
        } finally {
            removeDirectoryRedirect(redirect)
        }
    }

    @Test
    fun jsAndTrustedFileApisAreSeparateSurfaces() {
        // JS surface: the fixed __packApi facade has no file/resource method
        // and returns no File/InputStream value.
        val jsMethods = PackJsPrimitiveFacade::class.java.methods.toList()
        val forbiddenNames = setOf(
            "openResource", "resourceExists", "dataFile", "revisionFile",
            "readResource", "readFile", "writeFile",
        )
        assertTrue(
            "JS facade must not expose file primitives: " +
                jsMethods.map { it.name }.filter { it in forbiddenNames },
            jsMethods.none { it.name in forbiddenNames },
        )
        assertTrue(
            "JS facade must not return File/InputStream",
            jsMethods.none { it.returnType == File::class.java || it.returnType == InputStream::class.java },
        )
        assertTrue(
            "JS facade must not expose any file/resource named method",
            jsMethods.none {
                val name = it.name.lowercase()
                name.contains("file") || name.contains("resource")
            },
        )
        assertTrue(jsMethods.any { it.name == "kvGet" })
        assertTrue(jsMethods.any { it.name == "cookieClear" })

        // Trusted DEX/native surface: PackStorage.dataFile and the
        // PackRevisionFileAccess.revisionFile capability return real File
        // paths inside the pack's own private directory.
        val root = temp.newFolder("packs-trusted")
        val layout = PackStorageLayout(root)
        val id = PackId.require("trusted-code-pack")
        val revision = RevisionId.require("c".repeat(64))
        val revisionDir = layout.revisionDir(id, revision)
        assertTrue(revisionDir.mkdirs())
        File(revisionDir, "main.dex").writeText("code", Charsets.UTF_8)
        val storageImpl = PackStorageImpl(layout, id, revision, PackEpochGuard { true })
        val storage: PackStorage = storageImpl
        val data = storage.dataFile(RelativePath.require("runtime-code/optimized"))
        assertTrue(data.canonicalPath.startsWith(layout.dataDir(id).canonicalPath))
        val access: PackRevisionFileAccess = storageImpl
        val codeFile = access.revisionFile(RelativePath.require("main.dex"))
        assertNotNull(codeFile)
        assertTrue(codeFile!!.isFile)
        assertTrue(codeFile.canonicalPath.startsWith(revisionDir.canonicalPath))
    }

    private fun createDirectoryRedirect(link: File, target: File) {
        val created = if (File.separatorChar == '\\') {
            val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.path, target.path)
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().readText()
            process.waitFor() == 0
        } else {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        }
        assertTrue("cannot create directory redirect at $link", created && link.exists())
    }

    private fun removeDirectoryRedirect(link: File) {
        if (!link.exists()) return
        try {
            Files.deleteIfExists(link.toPath())
        } catch (_: Exception) {
            if (File.separatorChar == '\\') {
                runCatching {
                    ProcessBuilder("cmd", "/c", "rmdir", link.path)
                        .redirectErrorStream(true)
                        .start()
                        .waitFor()
                }
            }
        }
    }
}
