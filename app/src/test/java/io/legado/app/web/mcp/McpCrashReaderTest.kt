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

class McpCrashReaderTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun fileWithEpochName(dir: File, epoch: Long, content: String): File {
        val file = File(dir, "crash-2026-01-01-00-00-00-$epoch.log")
        file.writeText(content)
        return file
    }

    @Test
    fun crashListReturnsEmptyWithoutCreatingMissingDirectory() {
        val missing = File(temp.root, "no-crash-dir")
        val reader = McpCrashReader(crashDirProvider = { missing })
        val listed = reader.list(20)
        assertTrue(listed.reports.isEmpty())
        assertTrue(listed.limitations.any { it.contains("不存在") || it.contains("不可用") })
        assertFalse(missing.exists())
        assertTrue(reader.read("crash-1.log") is CrashSingleResult.NotFound)
    }

    @Test
    fun crashListReturnsSummariesNewestFirstWithoutContent() {
        val root = temp.newFolder("crash-list")
        fileWithEpochName(
            root,
            1_767_225_600_000L,
            "MODEL=Pixel\njava.lang.IllegalStateException: token=secret123\n\tat a.b.C.foo(C.java:1)\n",
        )
        fileWithEpochName(root, 1_767_225_601_000L, "java.lang.RuntimeException: boom")
        val reader = McpCrashReader(crashDirProvider = { root })

        val listed = reader.list(20)
        assertEquals(2, listed.reports.size)
        val newest = listed.reports[0]
        assertEquals(1_767_225_601_000L, newest.atEpochMs)
        assertEquals("java.lang.RuntimeException: boom", newest.summary)
        assertTrue(newest.content == null)
        assertFalse(newest.truncated)
        val older = listed.reports[1]
        assertEquals(1_767_225_600_000L, older.atEpochMs)
        assertTrue(older.summary.contains("IllegalStateException"))
        assertFalse(older.summary.contains("secret123"))
        assertTrue(older.content == null)
        assertTrue(listed.limitations.isNotEmpty())
    }

    @Test
    fun crashReadReturnsRedactedContentAndTruncatesAt64KiBBudget() {
        val root = temp.newFolder("crash-read")
        val bigEpoch = 1_767_225_600_000L
        val big = fileWithEpochName(
            root,
            bigEpoch,
            "MODEL=Pixel\ntoken=secret-big\n" + "x".repeat(70_000),
        )
        val small = File(root, "crash-small.log")
        small.writeText("java.lang.Boom: password=pw1\nline2")
        val reader = McpCrashReader(crashDirProvider = { root })

        val bigOutcome = reader.read(big.name)
        assertTrue(bigOutcome is CrashSingleResult.Found)
        val bigReport = (bigOutcome as CrashSingleResult.Found).report
        assertEquals(big.name, bigReport.id)
        assertEquals(bigEpoch, bigReport.atEpochMs)
        assertTrue(bigReport.truncated)
        assertTrue(bigReport.content != null)
        assertTrue(bigReport.content!!.toByteArray(Charsets.UTF_8).size <= 65_536)
        assertFalse(bigReport.content!!.contains("secret-big"))
        assertFalse(bigReport.summary.contains("secret-big"))

        val smallOutcome = reader.read(small.name)
        assertTrue(smallOutcome is CrashSingleResult.Found)
        val smallReport = (smallOutcome as CrashSingleResult.Found).report
        assertFalse(smallReport.truncated)
        assertTrue(smallReport.content!!.contains("java.lang.Boom"))
        assertTrue(smallReport.content!!.contains("line2"))
        assertFalse(smallReport.content!!.contains("pw1"))
    }

    @Test
    fun crashReadDropsIncompleteTrailingUtf8AtBudgetBoundary() {
        val root = temp.newFolder("crash-utf8")
        val file = File(root, "crash-utf8.log")
        file.writeText("你".repeat(30_000))
        val reader = McpCrashReader(crashDirProvider = { root })
        val outcome = reader.read(file.name)
        assertTrue(outcome is CrashSingleResult.Found)
        val report = (outcome as CrashSingleResult.Found).report
        assertTrue(report.truncated)
        val content = report.content!!
        assertFalse(content.contains('\uFFFD'))
        assertTrue(content.all { it == '你' })
        assertTrue(content.toByteArray(Charsets.UTF_8).size <= 65_536)
        assertEquals(21_845, content.length)
    }

    @Test
    fun crashReaderRejectsPathTraversalAndUriIds() {
        val root = temp.newFolder("crash-traversal")
        val outside = File(temp.root, "secret.txt").apply { writeText("outside-secret") }
        val okFile = File(root, "crash-ok.log").apply { writeText("ok") }
        val reader = McpCrashReader(crashDirProvider = { root })

        val invalidIds = listOf(
            "../secret.txt",
            "..\\secret.txt",
            "a/b",
            "file:///secret.txt",
            "C:\\secret.txt",
            "crash..log",
            "",
            "crash-ok.log/..",
        )
        invalidIds.forEach { id ->
            assertFalse("id should be invalid: $id", isValidCrashId(id))
        }
        assertTrue(isValidCrashId(okFile.name))
        assertTrue(isValidCrashId("a".repeat(128)))
        assertFalse(isValidCrashId("a".repeat(129)))
        invalidIds.forEach { id ->
            assertTrue("$id must be rejected", reader.read(id) is CrashSingleResult.InvalidId)
        }
        val ok = reader.read(okFile.name)
        assertTrue(ok is CrashSingleResult.Found)
        assertEquals("ok", (ok as CrashSingleResult.Found).report.content)
        assertTrue(reader.read(outside.name) is CrashSingleResult.NotFound)
        assertEquals("outside-secret", outside.readText())
    }

    @Test
    fun crashReaderRejectsSymlinkFilesAndRootWithInjectedDetector() {
        val root = temp.newFolder("crash-symlink")
        val normal = File(root, "crash-normal.log").apply { writeText("normal") }
        val link = File(root, "crash-link.log").apply { writeText("link-content") }
        val childReader = McpCrashReader(
            crashDirProvider = { root },
            isSymlink = { it.name == link.name },
        )
        val listed = childReader.list(20)
        assertEquals(listOf(normal.name), listed.reports.map { it.id })
        assertTrue(listed.limitations.any { it.contains("符号链接") })
        assertTrue(childReader.read(link.name) is CrashSingleResult.SymlinkRejected)
        assertTrue(childReader.read(normal.name) is CrashSingleResult.Found)

        val rootReader = McpCrashReader(
            crashDirProvider = { root },
            isSymlink = { it == root },
        )
        val rootListed = rootReader.list(20)
        assertTrue(rootListed.reports.isEmpty())
        assertTrue(rootListed.limitations.any { it.contains("符号链接") })
        assertTrue(rootReader.read(normal.name) is CrashSingleResult.NotFound)
    }

    @Test
    fun crashReaderCapsListLimitAndUnknownIdIsNotFound() {
        val root = temp.newFolder("crash-limit")
        fileWithEpochName(root, 1_000_000_100_000L, "one")
        fileWithEpochName(root, 1_000_000_200_000L, "two")
        fileWithEpochName(root, 1_000_000_300_000L, "three")
        val reader = McpCrashReader(crashDirProvider = { root })
        val listed = reader.list(2)
        assertEquals(2, listed.reports.size)
        assertEquals(1_000_000_300_000L, listed.reports[0].atEpochMs)
        assertEquals(1_000_000_200_000L, listed.reports[1].atEpochMs)
        assertTrue(reader.read("crash-missing.log") is CrashSingleResult.NotFound)

        val notDir = File(temp.root, "crash-file-root").apply { writeText("not a dir") }
        val badRoot = McpCrashReader(crashDirProvider = { notDir })
        val badListed = badRoot.list(20)
        assertTrue(badListed.reports.isEmpty())
        assertTrue(badListed.limitations.any { it.contains("不是目录") })
    }

    @Test
    fun crashLogsToolsMapInvalidIdNotFoundAndLimitsToEnvelopes() = runBlocking {
        val root = temp.newFolder("crash-tools")
        fileWithEpochName(root, 1_767_225_600_000L, "java.lang.Boom: token=tool-secret")
        val source = McpDiagnosticsSource(
            wallClock = { 33L },
            crashReader = McpCrashReader(crashDirProvider = { root }),
        )
        val tools = McpDiagnosticsTools(source)

        val ok = tools.getCrashLogs()
        assertEquals("OK", ok.structuredContent!!["code"]!!.jsonPrimitive.content)
        val okData = ok.structuredContent!!["data"]!!.jsonObject
        assertEquals("existing-local-crash-files", okData["retention"]!!.jsonPrimitive.content)
        val reports = okData["reports"]!!.jsonArray
        assertEquals(1, reports.size)
        assertTrue(reports[0].jsonObject["content"] is JsonNull)
        assertFalse(reports[0].jsonObject["summary"]!!.jsonPrimitive.content.contains("tool-secret"))

        val invalid = tools.getCrashLogs(buildJsonObject { put("id", "../secret.txt") })
        assertEquals("INVALID_REQUEST", invalid.structuredContent!!["code"]!!.jsonPrimitive.content)
        val invalidData = invalid.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, invalidData["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(invalidData["reason"]!!.jsonPrimitive.content.isNotBlank())

        val missing = tools.getCrashLogs(buildJsonObject { put("id", "crash-missing.log") })
        assertEquals("NOT_FOUND", missing.structuredContent!!["code"]!!.jsonPrimitive.content)
        val missingData = missing.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, missingData["schemaVersion"]!!.jsonPrimitive.content.toInt())

        val tooMany = tools.getCrashLogs(buildJsonObject { put("limit", 21) })
        assertEquals("INVALID_REQUEST", tooMany.structuredContent!!["code"]!!.jsonPrimitive.content)
        val zero = tools.getCrashLogs(buildJsonObject { put("limit", 0) })
        assertEquals("INVALID_REQUEST", zero.structuredContent!!["code"]!!.jsonPrimitive.content)
        val unknown = tools.getCrashLogs(buildJsonObject { put("path", "x") })
        assertEquals("INVALID_REQUEST", unknown.structuredContent!!["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun crashReaderDefaultDetectorAcceptsPlainFilesUnderNonCanonicalAndSymlinkedAncestors() {
        val workspace = temp.newFolder("crash-ancestor")
        val realParent = File(workspace, "real").apply { mkdirs() }
        val crashDir = File(realParent, "crash").apply { mkdirs() }
        val crashFile = File(crashDir, "crash-2026-01-01-00-00-00-1767225600000.log")
        crashFile.writeText("java.lang.Boom: ok")

        // Non-normalized ancestor path: canonicalFile differs from absoluteFile
        // but the crash dir/file are not symlinks (B2 regression on any host).
        val nonNormalized = File(workspace, "real/../real/crash")
        val reader = McpCrashReader(crashDirProvider = { nonNormalized })
        val listed = reader.list(20)
        assertEquals(listOf(crashFile.name), listed.reports.map { it.id })
        assertTrue(reader.read(crashFile.name) is CrashSingleResult.Found)

        // Real symlinked parent (when the host allows creating symlinks): the
        // crash dir beneath it must still be readable with the default detector.
        val linkParent = File(workspace, "link-parent")
        val symlinkCreated = try {
            java.nio.file.Files.createSymbolicLink(linkParent.toPath(), realParent.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        if (symlinkCreated) {
            val linkedReader = McpCrashReader(crashDirProvider = { File(linkParent, "crash") })
            val linkedListed = linkedReader.list(20)
            assertEquals(listOf(crashFile.name), linkedListed.reports.map { it.id })
            assertTrue(linkedReader.read(crashFile.name) is CrashSingleResult.Found)
        }
    }
}
