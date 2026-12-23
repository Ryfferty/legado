package io.legado.app.web.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class McpDatabaseStatsTest {

    private class FakeProbe(
        private val results: Map<String, TableCountResult>,
        private val onCount: (String) -> Unit = {},
    ) : McpDatabaseProbe {
        val counted = ArrayList<String>()
        var closed = false

        override fun count(tableName: String): TableCountResult {
            counted.add(tableName)
            onCount(tableName)
            return results[tableName] ?: TableCountResult.Error("IO_FAILED")
        }

        override fun close() {
            closed = true
        }
    }

    private fun schemaFile(): File {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, "app/schemas/io.legado.app.data.AppDatabase/114.json")
            if (candidate.exists()) return candidate
            root = root.parentFile ?: error("project root not found")
        }
        error("schema 114.json not found from user.dir")
    }

    @Test
    fun databaseStatsCountsSelectedTablesPerTableAndClosesProbe() {
        val probe = FakeProbe(
            mapOf(
                "a" to TableCountResult.Count(0L),
                "b" to TableCountResult.Count(5L),
                "c" to TableCountResult.Count(7L),
            ),
        )
        val stats = McpDatabaseStats(
            probeFactory = { probe },
            tables = listOf("a", "b", "c"),
            wallClock = { 111L },
            monotonicClock = { 0L },
            budgetNanos = 1_000L,
        )
        val data = stats.read(limit = 2, offset = 1)
        assertEquals(111L, data["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(3, data["total"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, data["limit"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, data["offset"]!!.jsonPrimitive.content.toInt())
        assertEquals("per-table-read", data["consistency"]!!.jsonPrimitive.content)
        val tables = data["tables"]!!.jsonArray
        assertEquals(2, tables.size)
        assertEquals("b", tables[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("c", tables[1].jsonObject["name"]!!.jsonPrimitive.content)
        val countB = tables[0].jsonObject["rowCount"]!!.jsonPrimitive
        assertTrue(countB.isString)
        assertEquals("5", countB.content)
        assertTrue(tables[0].jsonObject["errorCode"] is JsonNull)
        assertEquals(listOf("b", "c"), probe.counted)
        assertTrue(probe.closed)
    }

    @Test
    fun databaseStatsReportsErrorsAndTimeoutWithoutZeroFilling() {
        var now = 0L
        val probe = FakeProbe(
            mapOf(
                "a" to TableCountResult.Count(3L),
                "b" to TableCountResult.Error("NO_SUCH_TABLE"),
                "c" to TableCountResult.Count(7L),
            ),
            onCount = { table ->
                if (table == "c") now = 1_000L
            },
        )
        val stats = McpDatabaseStats(
            probeFactory = { probe },
            tables = listOf("a", "b", "c"),
            wallClock = { 5L },
            monotonicClock = { now },
            budgetNanos = 100L,
        )
        val data = stats.read(limit = 50, offset = 0)
        val tables = data["tables"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, tables.size)
        assertEquals("3", tables[0]["rowCount"]!!.jsonPrimitive.content)
        assertTrue(tables[0]["errorCode"] is JsonNull)
        assertTrue(tables[1]["rowCount"] is JsonNull)
        assertEquals("NO_SUCH_TABLE", tables[1]["errorCode"]!!.jsonPrimitive.content)
        assertTrue(tables[2]["rowCount"] is JsonNull)
        assertEquals("TIMEOUT", tables[2]["errorCode"]!!.jsonPrimitive.content)
        assertEquals(3, probe.counted.size)
    }

    @Test
    fun databaseStatsProbeUnavailableOrThrowingIsReportedPerTable() {
        val unavailable = McpDatabaseStats(
            probeFactory = { null },
            tables = listOf("x", "y"),
            wallClock = { 1L },
            monotonicClock = { 0L },
        ).read(limit = 50, offset = 0)
        val unavailableRows = unavailable["tables"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, unavailableRows.size)
        unavailableRows.forEach { row ->
            assertTrue(row["rowCount"] is JsonNull)
            assertEquals("DB_UNAVAILABLE", row["errorCode"]!!.jsonPrimitive.content)
        }

        val throwing = object : McpDatabaseProbe {
            var closed = false
            override fun count(tableName: String): TableCountResult =
                throw IllegalStateException("disk error")

            override fun close() {
                closed = true
            }
        }
        val failed = McpDatabaseStats(
            probeFactory = { throwing },
            tables = listOf("books"),
            wallClock = { 1L },
            monotonicClock = { 0L },
        ).read(limit = 50, offset = 0)
        val failedRow = failed["tables"]!!.jsonArray[0].jsonObject
        assertTrue(failedRow["rowCount"] is JsonNull)
        assertEquals("IO_FAILED", failedRow["errorCode"]!!.jsonPrimitive.content)
        assertTrue(throwing.closed)
    }

    @Test
    fun databaseStatsIdentifierQuotingEscapesDoubleQuotes() {
        assertEquals("\"books\"", quoteSqlIdentifier("books"))
        assertEquals("\"a\"\"b\"", quoteSqlIdentifier("a\"b"))
    }

    @Test
    fun androidSqliteProbeMissingDatabaseDoesNotCreateFile() {
        val missing = java.io.File(
            java.nio.file.Files.createTempDirectory("mcp-db-probe").toFile(),
            "legado.db",
        )
        val probe = AndroidSqliteTableProbe(missing)
        val result = probe.count("books")
        assertTrue(result is TableCountResult.Error)
        assertEquals("DB_UNAVAILABLE", (result as TableCountResult.Error).errorCode)
        assertFalse(missing.exists())
        probe.close()
    }

    @Test
    fun roomSchemaTablesMatchExportedSchemaAndExcludeViews() {
        val text = schemaFile().readText()
        val database = Json.parseToJsonElement(text).jsonObject["database"]!!.jsonObject
        val entityTables = database["entities"]!!.jsonArray
            .map { it.jsonObject["tableName"]!!.jsonPrimitive.content }
            .sorted()
        val views = database["views"]?.jsonArray
            ?.map { it.jsonObject["viewName"]!!.jsonPrimitive.content }
            .orEmpty()
        assertEquals(entityTables, RoomSchemaTables.TABLES.sorted())
        assertEquals(RoomSchemaTables.TABLES.size, RoomSchemaTables.TABLES.distinct().size)
        assertEquals(26, RoomSchemaTables.TABLES.size)
        assertFalse(RoomSchemaTables.TABLES.contains("book_sources_part"))
        assertTrue(views.contains("book_sources_part"))
        assertFalse(RoomSchemaTables.TABLES.any { it.startsWith("sqlite_") })
        assertFalse(RoomSchemaTables.TABLES.contains("room_master_table"))
    }

    @Test
    fun databaseStatsToolsValidatePagingAndSerializeDecimalStrings() = runBlocking {
        val probe = FakeProbe(mapOf("a" to TableCountResult.Count(0L)))
        val stats = McpDatabaseStats(
            probeFactory = { probe },
            tables = listOf("a"),
            wallClock = { 9L },
            monotonicClock = { 0L },
        )
        val tools = McpDiagnosticsTools(
            McpDiagnosticsSource(databaseStats = { stats }),
        )
        val ok = tools.getDatabaseStats(buildJsonObject { put("limit", 1) })
        assertEquals("OK", ok.structuredContent!!["code"]!!.jsonPrimitive.content)
        val row = ok.structuredContent!!["data"]!!.jsonObject["tables"]!!.jsonArray[0].jsonObject
        assertTrue(row["rowCount"]!!.jsonPrimitive.isString)
        assertEquals("0", row["rowCount"]!!.jsonPrimitive.content)

        suspend fun failure(args: JsonObject): String {
            val result = tools.getDatabaseStats(args)
            assertEquals("INVALID_REQUEST", result.structuredContent!!["code"]!!.jsonPrimitive.content)
            assertTrue(result.isError == true)
            val data = result.structuredContent!!["data"]!!.jsonObject
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
            return data["reason"]!!.jsonPrimitive.content
        }
        failure(buildJsonObject { put("limit", 201) })
        failure(buildJsonObject { put("limit", 0) })
        failure(buildJsonObject { put("offset", -1) })
        failure(buildJsonObject { put("limit", "5") })
        failure(buildJsonObject { put("sql", "select 1") })
        failure(JsonObject(mapOf("limit" to JsonPrimitive("x"))))
        Unit
    }
}
