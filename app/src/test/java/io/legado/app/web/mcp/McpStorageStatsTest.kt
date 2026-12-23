package io.legado.app.web.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpStorageStatsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun treeSnapshot(root: File): List<String> {
        val result = ArrayList<String>()
        fun visit(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                result.add("$rel:${child.length()}:${child.lastModified()}")
                if (child.isDirectory) visit(child, rel)
            }
        }
        visit(root, "")
        return result
    }

    @Test
    fun storageStatsSumsFixedRootsWithoutCreatingMissingDirectories() {
        val workspace = temp.newFolder("storage")
        val cacheDir = File(workspace, "app_cache").apply { mkdirs() }
        File(cacheDir, "a.bin").writeBytes(ByteArray(100))
        File(cacheDir, "b.bin").writeBytes(ByteArray(50))
        File(cacheDir, "nested").mkdirs()
        File(cacheDir, "nested/c.bin").writeBytes(ByteArray(25))
        val chapterDir = File(workspace, "book_cache").apply { mkdirs() }
        File(chapterDir, "chapter.txt").writeBytes(ByteArray(7))
        val missingPackData = File(workspace, "packs/demo.pack/data")
        val missingPackLogs = File(workspace, "packs/demo.pack/logs")
        val before = treeSnapshot(workspace)

        val stats = McpStorageStats(
            rootsProvider = {
                mapOf(
                    "app_cache" to listOf(cacheDir),
                    "chapter_cache" to listOf(chapterDir),
                    "pack_data" to listOf(missingPackData),
                    "pack_kv" to emptyList(),
                    "pack_logs" to listOf(missingPackLogs),
                )
            },
            wallClock = { 42L },
            monotonicClock = { 0L },
        )
        val data = stats.read()
        assertEquals(42L, data["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        val roots = data["roots"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("app_cache", "chapter_cache", "pack_data", "pack_kv", "pack_logs"),
            roots.map { it["kind"]!!.jsonPrimitive.content },
        )
        val appCache = roots[0]
        assertEquals("175", appCache["bytes"]!!.jsonPrimitive.content)
        assertTrue(appCache["bytes"]!!.jsonPrimitive.isString)
        assertEquals(3, appCache["fileCount"]!!.jsonPrimitive.content.toInt())
        assertTrue(appCache["complete"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(appCache["reason"] is JsonNull)
        val chapter = roots[1]
        assertEquals("7", chapter["bytes"]!!.jsonPrimitive.content)
        assertEquals(1, chapter["fileCount"]!!.jsonPrimitive.content.toInt())
        val packData = roots[2]
        assertEquals("0", packData["bytes"]!!.jsonPrimitive.content)
        assertEquals(0, packData["fileCount"]!!.jsonPrimitive.content.toInt())
        assertTrue(packData["complete"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(packData["reason"] is JsonNull)
        val packKv = roots[3]
        assertEquals("0", packKv["bytes"]!!.jsonPrimitive.content)
        assertEquals(0, packKv["fileCount"]!!.jsonPrimitive.content.toInt())
        val packLogs = roots[4]
        assertEquals("0", packLogs["bytes"]!!.jsonPrimitive.content)
        assertEquals(0, packLogs["fileCount"]!!.jsonPrimitive.content.toInt())
        assertFalse(missingPackData.exists())
        assertFalse(missingPackLogs.exists())
        assertEquals(before, treeSnapshot(workspace))

        val scan = data["scan"]!!.jsonObject
        assertEquals(10_000, scan["maxEntries"]!!.jsonPrimitive.content.toInt())
        assertEquals(2_000, scan["maxElapsedMs"]!!.jsonPrimitive.content.toInt())
        val limitations = data["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(limitations.any { it.contains("不创建目录") })
    }

    @Test
    fun storageStatsRejectsSymlinkRootAndChildWithInjectedDetector() {
        val workspace = temp.newFolder("symlink")
        val root = File(workspace, "app_cache").apply { mkdirs() }
        File(root, "normal.bin").writeBytes(ByteArray(10))
        File(root, "link.bin").writeBytes(ByteArray(5))
        val childStats = McpStorageStats(
            rootsProvider = { mapOf("app_cache" to listOf(root)) },
            wallClock = { 1L },
            monotonicClock = { 0L },
            isSymlink = { it.name == "link.bin" },
        ).read()
        val appCache = childStats["roots"]!!.jsonArray[0].jsonObject
        assertTrue(appCache["bytes"] is JsonNull)
        assertTrue(appCache["fileCount"] is JsonNull)
        assertFalse(appCache["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("symlink", appCache["reason"]!!.jsonPrimitive.content)

        val rootStats = McpStorageStats(
            rootsProvider = { mapOf("app_cache" to listOf(root)) },
            wallClock = { 1L },
            monotonicClock = { 0L },
            isSymlink = { it == root },
        ).read()
        val rootEntry = rootStats["roots"]!!.jsonArray[0].jsonObject
        assertFalse(rootEntry["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("symlink", rootEntry["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun storageStatsMarksPartialWhenEntryBudgetExceeded() {
        val workspace = temp.newFolder("budget-entries")
        val root = File(workspace, "app_cache").apply { mkdirs() }
        (0 until 5).forEach { index ->
            File(root, "file-$index.bin").writeBytes(ByteArray(1))
        }
        val stats = McpStorageStats(
            rootsProvider = {
                mapOf(
                    "app_cache" to listOf(root),
                    "chapter_cache" to listOf(File(workspace, "missing")),
                )
            },
            wallClock = { 9L },
            monotonicClock = { 0L },
            maxEntries = 3,
        )
        val data = stats.read()
        val roots = data["roots"]!!.jsonArray.map { it.jsonObject }
        val appCache = roots[0]
        assertTrue(appCache["bytes"] is JsonNull)
        assertTrue(appCache["fileCount"] is JsonNull)
        assertFalse(appCache["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("budget-exhausted", appCache["reason"]!!.jsonPrimitive.content)
        val chapter = roots[1]
        assertFalse(chapter["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("budget-exhausted", chapter["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun storageStatsMarksPartialWhenTimeBudgetExceeded() {
        val workspace = temp.newFolder("budget-time")
        val root = File(workspace, "app_cache").apply { mkdirs() }
        File(root, "file.bin").writeBytes(ByteArray(3))
        var now = 0L
        val stats = McpStorageStats(
            rootsProvider = { mapOf("app_cache" to listOf(root)) },
            wallClock = { 1L },
            monotonicClock = {
                now += 1_000_000L
                now
            },
            maxElapsedMs = 1L,
        )
        val data = stats.read()
        val appCache = data["roots"]!!.jsonArray[0].jsonObject
        assertTrue(appCache["bytes"] is JsonNull)
        assertFalse(appCache["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("budget-exhausted", appCache["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun storageStatsToolsRejectArgumentsAndReportScanBudget() = runBlocking {
        val stats = McpStorageStats(
            rootsProvider = { emptyMap() },
            wallClock = { 5L },
            monotonicClock = { 0L },
        )
        val tools = McpDiagnosticsTools(
            McpDiagnosticsSource(storageStatsProvider = { stats }),
        )
        val ok = tools.getStorageStats()
        assertEquals("OK", ok.structuredContent!!["code"]!!.jsonPrimitive.content)
        val data = ok.structuredContent!!["data"]!!.jsonObject
        assertEquals(5, data["roots"]!!.jsonArray.size)
        assertEquals(10_000, data["scan"]!!.jsonObject["maxEntries"]!!.jsonPrimitive.content.toInt())
        assertEquals(2_000, data["scan"]!!.jsonObject["maxElapsedMs"]!!.jsonPrimitive.content.toInt())

        val invalid = tools.getStorageStats(buildJsonObject { put("path", "C:/") })
        assertEquals("INVALID_REQUEST", invalid.structuredContent!!["code"]!!.jsonPrimitive.content)
        assertTrue(invalid.isError == true)
        assertEquals(
            1,
            invalid.structuredContent!!["data"]!!.jsonObject["schemaVersion"]!!.jsonPrimitive.content.toInt(),
        )
    }

    @Test
    fun symlinkDetectorChecksTargetOnlyNotAncestorsAndScansUnderSymlinkedParent() {
        val workspace = temp.newFolder("symlink-ancestor-detector")
        val realParent = File(workspace, "real").apply { mkdirs() }
        val nested = File(realParent, "nested").apply { mkdirs() }
        File(nested, "data.bin").writeBytes(ByteArray(12))
        val plainFile = File(realParent, "plain.bin").apply { writeBytes(ByteArray(3)) }

        // Plain file and directory under a normal parent are not symlinks.
        assertFalse(isSymlinkFile(plainFile))
        assertFalse(isSymlinkFile(nested))

        // A path whose ancestor contains a non-normalized segment canonicalizes
        // differently from absoluteFile but is NOT a symlink (B2 regression).
        val nonNormalizedRoot = File(workspace, "real/../real/nested")
        assertFalse(isSymlinkFile(nonNormalizedRoot))
        val stats = McpStorageStats(
            rootsProvider = { mapOf("app_cache" to listOf(nonNormalizedRoot)) },
            wallClock = { 7L },
            monotonicClock = { 0L },
        ).read()
        val rootEntry = stats["roots"]!!.jsonArray[0].jsonObject
        assertTrue(rootEntry["complete"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("12", rootEntry["bytes"]!!.jsonPrimitive.content)
        assertEquals(1, rootEntry["fileCount"]!!.jsonPrimitive.content.toInt())

        // Real symlinked parent (when the host allows creating symlinks): plain
        // file/dir beneath it must NOT be reported as symlinks and must scan.
        val linkParent = File(workspace, "link-parent")
        val symlinkCreated = try {
            java.nio.file.Files.createSymbolicLink(linkParent.toPath(), realParent.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (symlinkCreated) {
            val linkedFile = File(linkParent, "plain.bin")
            val linkedDir = File(linkParent, "nested")
            assertFalse(isSymlinkFile(linkedFile))
            assertFalse(isSymlinkFile(linkedDir))
            val linkedStats = McpStorageStats(
                rootsProvider = { mapOf("app_cache" to listOf(linkedDir)) },
                wallClock = { 8L },
                monotonicClock = { 0L },
            ).read()
            val linkedEntry = linkedStats["roots"]!!.jsonArray[0].jsonObject
            assertTrue(linkedEntry["complete"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("12", linkedEntry["bytes"]!!.jsonPrimitive.content)
            assertEquals(1, linkedEntry["fileCount"]!!.jsonPrimitive.content.toInt())

            // A real symlink itself is still detected when the host's canonical
            // resolution follows symbolic links (POSIX/Android); on Windows
            // File.canonicalFile does not resolve reparse points, which is why
            // the non-normalized-ancestor case above is the cross-platform
            // regression for the ancestor false positive.
            val linkFile = File(realParent, "link.bin")
            val fileLinkCreated = try {
                java.nio.file.Files.createSymbolicLink(linkFile.toPath(), plainFile.toPath())
                true
            } catch (_: Throwable) {
                false
            }
            if (fileLinkCreated) {
                val canonicalFollowsLinks = try {
                    linkFile.canonicalPath != linkFile.absolutePath ||
                        linkParent.canonicalPath != linkParent.absolutePath
                } catch (_: Throwable) {
                    false
                }
                if (canonicalFollowsLinks) {
                    assertTrue(isSymlinkFile(linkFile))
                }
            }
        }
    }
}
