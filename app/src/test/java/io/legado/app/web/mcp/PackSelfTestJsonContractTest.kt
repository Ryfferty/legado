package io.legado.app.web.mcp

import io.legado.app.help.pack.PackJson
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RevisionId
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.diagnostics.SelfTestReportStore
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Batch 7 P0-2 contract: the self-test report has three projections that must
 * stay distinct.
 *
 * - MCP `data`: [PackJson.report], the object returned by `pack_selftest` and
 *   `pack_selftest_report` (wrapped by [PackMcpJson]).
 * - Disk codec: `SelfTestReportStore` / `SelfTestCodec`, the real
 *   `<runId>.json` file.
 * - logs.zip projection: `SelfTestReportProjector`, a sanitized 128 KiB
 *   bounded document (asserted by its own pack-side test, referenced in
 *   docs/pack-mcp.md).
 *
 * The tests below use the production projection functions, not a copy of the
 * documented field list, so docs/pack-mcp.md §4 can be checked against the
 * code. `documentedExampleArtifacts` also prints the exact examples used in
 * the docs so the published sample cannot drift from the codec.
 */
class PackSelfTestJsonContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val packId = PackId.require("batch6-kv-marker")

    // A real SHA-256-shaped revision (64 lower-case hex characters).
    private val revision = RevisionId.require(
        "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
    )

    private val ref = PackRef(packId, revision, epoch = 3L)

    // 16 hex timestamp + "-" + 16 hex, matching DefaultPackManager.newRunId().
    private val runId = "0193a5c1d2e3f4a5-0011223344556677"

    private fun exampleReport(): SelfTestReport = SelfTestReport(
        runId = runId,
        packRef = ref,
        startedAtEpochMs = 1_765_200_000_000L,
        finishedAtEpochMs = 1_765_200_001_234L,
        cases = listOf(
            SelfTestCaseResult(
                name = "require-marker",
                status = SelfTestStatus.PASS,
                dataJson = """{"ok":true,"marker":"batch6-marker"}""",
                elapsedMs = 12L,
            ),
            SelfTestCaseResult(
                name = "format-probe",
                status = SelfTestStatus.PASS,
                dataJson = "\"v1\"",
                elapsedMs = 1L,
            ),
            SelfTestCaseResult(
                name = "network-probe",
                status = SelfTestStatus.SKIP,
                message = "network capability not declared",
                dataJson = null,
                elapsedMs = 0L,
            ),
            SelfTestCaseResult(
                name = "vm-probe",
                status = SelfTestStatus.ERROR,
                message = "component needs a process restart",
                elapsedMs = 7L,
            ),
        ),
        metrics = PackMetrics(
            elapsedMs = 1_234L,
            workerCpuMs = null,
            networkBytesIn = 0L,
            networkBytesOut = 0L,
            logBytes = 42L,
            notes = emptyList(),
        ),
        diagnostics = listOf(
            PackDiagnostic(
                code = PackErrorCode.NEEDS_RESTART,
                message = "component needs a process restart",
                path = "components/main",
                details = mapOf("component" to "main"),
            ),
        ),
    )

    private fun JsonObject.assertKeys(vararg expected: String) {
        assertEquals(expected.toSet(), keys)
    }

    @Test
    fun `mcp projection carries the documented keys and derived fields`() {
        val report = exampleReport()
        val data = PackJson.report(report)

        // The MCP data object: ten keys, exactly. No dataJson / packRef / summary.
        data.assertKeys(
            "runId",
            "pack",
            "startedAtEpochMs",
            "finishedAtEpochMs",
            "passed",
            "cases",
            "metrics",
            "diagnostics",
            "redCards",
            "failedCases",
        )
        assertEquals(runId, data["runId"]!!.jsonPrimitive.content)
        assertEquals(
            1_765_200_000_000L,
            data["startedAtEpochMs"]!!.jsonPrimitive.long,
        )
        assertEquals(
            1_765_200_001_234L,
            data["finishedAtEpochMs"]!!.jsonPrimitive.long,
        )

        // MCP says "pack"; the disk codec says "packRef". Same subfields.
        val pack = data["pack"]!!.jsonObject
        pack.assertKeys("id", "revision", "epoch")
        assertEquals("batch6-kv-marker", pack["id"]!!.jsonPrimitive.content)
        assertEquals(revision.value, pack["revision"]!!.jsonPrimitive.content)
        assertEquals(3L, pack["epoch"]!!.jsonPrimitive.long)

        // Derived: a SKIP is not in failedCases but still makes passed=false.
        assertFalse(data["passed"]!!.jsonPrimitive.boolean)
        assertEquals(
            listOf("vm-probe"),
            data["failedCases"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // One red-card diagnostic: ERROR case carries NEEDS_RESTART.
        assertEquals(
            listOf("NEEDS_RESTART"),
            data["redCards"]!!.jsonArray.map {
                it.jsonObject["code"]!!.jsonPrimitive.content
            },
        )

        // cases: MCP uses "data" (JSON value), never "dataJson".
        val cases = data["cases"]!!.jsonArray
        assertEquals(4, cases.size)
        cases.forEach { case ->
            case.jsonObject.assertKeys("name", "status", "message", "data", "elapsedMs")
        }
        val marker = cases[0].jsonObject
        assertEquals("require-marker", marker["name"]!!.jsonPrimitive.content)
        assertEquals("PASS", marker["status"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, marker["message"])
        assertEquals(
            """{"ok":true,"marker":"batch6-marker"}""",
            marker["data"].toString(),
        )
        assertEquals(12L, marker["elapsedMs"]!!.jsonPrimitive.long)

        val scalar = cases[1].jsonObject
        assertEquals("format-probe", scalar["name"]!!.jsonPrimitive.content)
        assertEquals("PASS", scalar["status"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("v1"), scalar["data"])

        val skipped = cases[2].jsonObject
        assertEquals("network-probe", skipped["name"]!!.jsonPrimitive.content)
        assertEquals("SKIP", skipped["status"]!!.jsonPrimitive.content)
        assertEquals("network capability not declared", skipped["message"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, skipped["data"])

        // metrics: six keys, workerCpuMs may be null and must stay null (not 0).
        val metrics = data["metrics"]!!.jsonObject
        metrics.assertKeys(
            "elapsedMs",
            "workerCpuMs",
            "networkBytesIn",
            "networkBytesOut",
            "logBytes",
            "notes",
        )
        assertEquals(1_234L, metrics["elapsedMs"]!!.jsonPrimitive.long)
        assertEquals(JsonNull, metrics["workerCpuMs"])
        assertEquals(0L, metrics["networkBytesIn"]!!.jsonPrimitive.long)
        assertEquals(0L, metrics["networkBytesOut"]!!.jsonPrimitive.long)
        assertEquals(42L, metrics["logBytes"]!!.jsonPrimitive.long)
        assertEquals(0, metrics["notes"]!!.jsonArray.size)

        // Diagnostics: severity/redCard are projected from PackDiagnostic, and
        // path stays present-as-null; details is an object of strings.
        val diagnostic = data["diagnostics"]!!.jsonArray.single().jsonObject
        diagnostic.assertKeys("code", "message", "path", "severity", "redCard", "details")
        assertEquals("NEEDS_RESTART", diagnostic["code"]!!.jsonPrimitive.content)
        assertEquals("components/main", diagnostic["path"]!!.jsonPrimitive.content)
        assertEquals("RED_CARD", diagnostic["severity"]!!.jsonPrimitive.content)
        assertTrue(diagnostic["redCard"]!!.jsonPrimitive.boolean)
        assertEquals(
            "main",
            diagnostic["details"]!!.jsonObject["component"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `warning diagnostics stay non-red and severities come from codes`() {
        val warning = SelfTestReport(
            runId = "run_warning",
            packRef = ref,
            startedAtEpochMs = 1L,
            finishedAtEpochMs = 2L,
            cases = listOf(
                SelfTestCaseResult("basic", SelfTestStatus.PASS, elapsedMs = 1L),
            ),
            diagnostics = listOf(
                PackDiagnostic(PackErrorCode.INVALID_REQUEST, "manifest declares no self-tests"),
            ),
        )
        val data = PackJson.report(warning)
        assertTrue(data["passed"]!!.jsonPrimitive.boolean)
        val projected = data["diagnostics"]!!.jsonArray.single().jsonObject
        assertEquals("WARNING", projected["severity"]!!.jsonPrimitive.content)
        assertFalse(projected["redCard"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, projected["path"])
        assertEquals(0, data["redCards"]!!.jsonArray.size)
        assertEquals(0, data["failedCases"]!!.jsonArray.size)
    }

    @Test
    fun `data parses valid json and preserves invalid text or blanks as null`() {
        fun reportWith(vararg dataJson: String?) = SelfTestReport(
            runId = "run_data",
            packRef = ref,
            startedAtEpochMs = 1L,
            finishedAtEpochMs = 2L,
            cases = dataJson.mapIndexed { index, raw ->
                SelfTestCaseResult(
                    name = "case-$index",
                    status = SelfTestStatus.PASS,
                    dataJson = raw,
                    elapsedMs = 0L,
                )
            },
        )

        val data = PackJson.report(
            reportWith(
                """{"a":1}""",
                "42",
                "true",
                "null",
                "not json",
                "",
                "   ",
                null,
            )
        )["cases"]!!.jsonArray

        assertEquals("""{"a":1}""", data[0].jsonObject["data"].toString())
        assertEquals(42, data[1].jsonObject["data"]!!.jsonPrimitive.int)
        assertTrue(data[2].jsonObject["data"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, data[3].jsonObject["data"])
        // Invalid JSON is kept verbatim as a string instead of being dropped.
        assertEquals(JsonPrimitive("not json"), data[4].jsonObject["data"])
        // Blank/absent input becomes JSON null (there is no empty-string data).
        assertEquals(JsonNull, data[5].jsonObject["data"])
        assertEquals(JsonNull, data[6].jsonObject["data"])
        assertEquals(JsonNull, data[7].jsonObject["data"])
    }

    @Test
    fun `disk codec keeps packRef and dataJson and omits derived or severity fields`() {
        val root = temp.newFolder("packs")
        val store = SelfTestReportStore(PackStorageLayout(root))
        val report = exampleReport()

        assertNull(store.save(report))
        val file = File(root, "batch6-kv-marker/self-tests/$runId.json")
        assertTrue(file.isFile)

        val disk = Json.parseToJsonElement(file.readText()).jsonObject
        disk.assertKeys(
            "runId",
            "packRef",
            "startedAtEpochMs",
            "finishedAtEpochMs",
            "metrics",
            "cases",
            "diagnostics",
        )
        val packRef = disk["packRef"]!!.jsonObject
        packRef.assertKeys("id", "revision", "epoch")
        assertEquals("batch6-kv-marker", packRef["id"]!!.jsonPrimitive.content)
        assertEquals(revision.value, packRef["revision"]!!.jsonPrimitive.content)
        assertEquals(3L, packRef["epoch"]!!.jsonPrimitive.long)

        val cases = disk["cases"]!!.jsonArray
        cases.forEach { case ->
            case.jsonObject.assertKeys("name", "status", "message", "dataJson", "elapsedMs")
        }
        assertEquals(
            """{"ok":true,"marker":"batch6-marker"}""",
            cases[0].jsonObject["dataJson"]!!.jsonPrimitive.content,
        )
        assertEquals("v1", Json.parseToJsonElement(
            cases[1].jsonObject["dataJson"]!!.jsonPrimitive.content
        ).jsonPrimitive.content)

        val diagnostic = disk["diagnostics"]!!.jsonArray.single().jsonObject
        diagnostic.assertKeys("code", "message", "path", "details")
        assertEquals("NEEDS_RESTART", diagnostic["code"]!!.jsonPrimitive.content)

        // Derived fields and MCP-only severity/redCard are not disk fields.
        listOf("passed", "redCards", "failedCases", "severity", "redCard", "summary").forEach {
            assertFalse("disk report must not serialize $it", disk.containsKey(it))
        }

        // A diagnostic without a path omits the key entirely on disk.
        val noPathReport = report.copy(
            runId = "run_no_path",
            diagnostics = listOf(
                PackDiagnostic(PackErrorCode.INTERNAL, "driver failed"),
            ),
        )
        assertNull(store.save(noPathReport))
        val noPathDisk = Json.parseToJsonElement(
            File(root, "batch6-kv-marker/self-tests/run_no_path.json").readText()
        ).jsonObject
        val noPathDiagnostic = noPathDisk["diagnostics"]!!.jsonArray.single().jsonObject
        assertFalse(noPathDiagnostic.containsKey("path"))
        assertEquals("{}", noPathDiagnostic["details"].toString())

        // The store round-trips the report through the real codec.
        assertEquals(report, store.load(packId, runId))
    }

    @Test
    fun `structured envelope wraps the report under data`() {
        val report = exampleReport()
        val result = PackMcpJson.success(PackJson.report(report))
        val envelope = result.structuredContent!!
        envelope.assertKeys("code", "data", "message", "isError")
        assertEquals("OK", envelope["code"]!!.jsonPrimitive.content)
        assertFalse(envelope["isError"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, envelope["message"])
        assertEquals(PackJson.report(report), envelope["data"])
        // The text block and structuredContent carry the same object.
        assertEquals(envelope.toString(), (result.content.first() as TextContent).text)
    }

    /**
     * Generates the docs/pack-mcp.md §4 examples from the real store + MCP
     * projections. The printed blocks are copied into the documentation
     * (formatting only) and archived under
     * `.zcode/batch7-selftest-schema/` as evidence; see the task report.
     */
    @Test
    fun documentedExampleArtifacts() {
        val root = temp.newFolder("doc-packs")
        val store = SelfTestReportStore(PackStorageLayout(root))
        val report = exampleReport()
        assertNull(store.save(report))
        val diskText = File(root, "batch6-kv-marker/self-tests/$runId.json").readText()
        val envelope = PackMcpJson.success(PackJson.report(report)).structuredContent!!

        // The doc example must never present a SKIP report as passed.
        assertFalse(envelope["data"]!!.jsonObject["passed"]!!.jsonPrimitive.boolean)
        assertTrue(
            envelope["data"]!!.jsonObject["cases"]!!.jsonArray.any {
                it.jsonObject["status"]!!.jsonPrimitive.content == "SKIP"
            }
        )

        println("===BATCH7-SELFTEST-DISK-JSON-BEGIN===")
        println(diskText)
        println("===BATCH7-SELFTEST-DISK-JSON-END===")
        println("===BATCH7-SELFTEST-MCP-ENVELOPE-BEGIN===")
        println(envelope.toString())
        println("===BATCH7-SELFTEST-MCP-ENVELOPE-END===")
    }
}