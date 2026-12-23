package io.legado.app.web.mcp

import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class McpDiagnosticsToolsTest {

    private class FakeFeed(
        private val events: List<DiagnosticEvent>,
        private val known: Set<String> = setOf("demo.pack"),
    ) : McpPackEventFeed {
        var lastPackId: String? = null
        var lastLimit: Int = -1

        override fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent> {
            lastPackId = packId
            lastLimit = limit
            return events.filter { packId == null || it.packRef?.id?.value == packId }
        }

        override fun exists(packId: String): Boolean = packId in known
    }

    private fun ref(id: String): PackRef = PackRef(
        id = PackId.require(id),
        revision = RevisionId.require("b".repeat(64)),
        epoch = 7L,
    )

    @Test
    fun getPackEventsUnavailableWithoutManagerAndProjectsWhitelistedFields() = runBlocking {
        val unavailableTools = McpDiagnosticsTools(
            McpDiagnosticsSource(packEventFeedProvider = { null }),
        )
        val unavailable = unavailableTools.getPackEvents()
        assertEquals("DIAGNOSTICS_UNAVAILABLE", unavailable.codeName())
        assertTrue(unavailable.isError == true)
        val unavailableData = unavailable.dataJson()
        assertEquals(1, unavailableData["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(unavailableData["reason"]!!.jsonPrimitive.content.isNotBlank())
        assertFalse(unavailableData["guidance"] is JsonNull)

        val networkDetails = mapOf(
            "httpSequence" to "8",
            "hop" to "1",
            "transport" to "direct",
            "targetHost" to "target.example.com",
            "method" to "GET",
            "outcome" to "ok",
            "status" to "200",
            "elapsedMs" to "42",
            "url" to "https://target.example.com/secret?token=leak-url",
            "cookie" to "sid=leak-cookie",
        )
        val feed = FakeFeed(
            events = listOf(
                DiagnosticEvent(
                    timestampEpochMs = 100L,
                    level = PackLogLevel.INFO,
                    message = "sync ok token=leak-message",
                    packRef = ref("demo.pack"),
                    requestId = "req-1",
                    details = mapOf("token" to "leak-detail"),
                ),
                DiagnosticEvent(
                    timestampEpochMs = 200L,
                    level = PackLogLevel.WARN,
                    message = "http.completed",
                    packRef = ref("demo.pack"),
                    requestId = "req-2",
                    details = networkDetails,
                ),
                DiagnosticEvent(
                    timestampEpochMs = 300L,
                    level = PackLogLevel.INFO,
                    message = "other diag",
                    packRef = ref("demo.pack"),
                    requestId = null,
                ),
            ),
        )
        val tools = McpDiagnosticsTools(McpDiagnosticsSource(packEventFeedProvider = { feed }))

        val all = tools.getPackEvents(buildJsonObject { put("limit", 10) })
        assertEquals("OK", all.codeName())
        val allData = all.dataJson()
        assertEquals(1, allData["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals("process-memory", allData["retention"]!!.jsonPrimitive.content)
        assertEquals(10, feed.lastLimit)
        val events = allData["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, events.size)
        assertEquals(
            setOf("atEpochMs", "pack", "requestId", "kind", "code", "level", "message", "path", "network"),
            events[0].keys,
        )
        assertEquals("diagnostic", events[0]["kind"]!!.jsonPrimitive.content)
        assertTrue(events[0]["network"] is JsonNull)
        assertEquals("7", events[0]["pack"]!!.jsonObject["epoch"]!!.jsonPrimitive.content)
        assertTrue(events[0]["pack"]!!.jsonObject["epoch"]!!.jsonPrimitive.isString)
        assertFalse(events[0]["message"]!!.jsonPrimitive.content.contains("leak-message"))
        val allSerialized = allData.toString()
        listOf("leak-url", "leak-cookie", "leak-message", "leak-detail").forEach {
            assertFalse("leaked $it", allSerialized.contains(it))
        }
        assertEquals("network", events[1]["kind"]!!.jsonPrimitive.content)
        val network = events[1]["network"]!!.jsonObject
        assertEquals("http.completed", network["event"]!!.jsonPrimitive.content)
        assertEquals("8", network["httpSequence"]!!.jsonPrimitive.content)
        assertFalse(network["hop"]!!.jsonPrimitive.isString)
        assertEquals("direct", network["transport"]!!.jsonPrimitive.content)
        assertEquals("target.example.com", network["targetHost"]!!.jsonPrimitive.content)
        assertEquals("INFO", events[0]["level"]!!.jsonPrimitive.content)
        assertEquals("WARN", events[1]["level"]!!.jsonPrimitive.content)

        val networkOnly = tools.getPackEvents(buildJsonObject { put("kind", "network"); put("limit", 5) })
        assertEquals("OK", networkOnly.codeName())
        assertEquals(2000, feed.lastLimit)
        val networkEvents = networkOnly.dataJson()["events"]!!.jsonArray
        assertEquals(1, networkEvents.size)
        assertEquals("network", networkEvents[0].jsonObject["kind"]!!.jsonPrimitive.content)

        val diagnosticLast = tools.getPackEvents(buildJsonObject { put("kind", "diagnostic"); put("limit", 1) })
        assertEquals("OK", diagnosticLast.codeName())
        val diagEvents = diagnosticLast.dataJson()["events"]!!.jsonArray
        assertEquals(1, diagEvents.size)
        assertEquals("other diag", diagEvents[0].jsonObject["message"]!!.jsonPrimitive.content)

        val missing = tools.getPackEvents(buildJsonObject { put("id", "unknown.pack") })
        assertEquals("PACK_NOT_FOUND", missing.codeName())
        assertTrue(missing.dataJson()["reason"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(
            "INVALID_REQUEST",
            tools.getPackEvents(buildJsonObject { put("id", "Bad Id") }).codeName(),
        )
        assertEquals(
            "INVALID_REQUEST",
            tools.getPackEvents(buildJsonObject { put("kind", "bogus") }).codeName(),
        )
        assertEquals(
            "INVALID_REQUEST",
            tools.getPackEvents(buildJsonObject { put("limit", 201) }).codeName(),
        )
        assertEquals(
            "INVALID_REQUEST",
            tools.getPackEvents(buildJsonObject { put("sql", "select 1") }).codeName(),
        )
    }

    @Test
    fun getMcpPermissionsUnavailableUntilWiredAndReportsClosedData() = runBlocking {
        val unavailable = McpDiagnosticsTools(
            McpDiagnosticsSource(
                authProvider = { McpAuthState(true, true) },
                packCommandsProvider = { null },
            ),
        ).getMcpPermissions()
        assertEquals("DIAGNOSTICS_UNAVAILABLE", unavailable.codeName())
        assertTrue(unavailable.isError == true)
        assertEquals(1, unavailable.dataJson()["schemaVersion"]!!.jsonPrimitive.content.toInt())

        val demoRef = McpPackRefView("demo.pack", "a".repeat(64), "3")
        val otherRef = McpPackRefView("other.pack", "c".repeat(64), "4")
        val commands = McpPackCommands(
            knownPackIds = setOf("demo.pack", "other.pack"),
            commands = listOf(
                McpPackCommandView(
                    pack = demoRef,
                    command = "search",
                    effect = "unknown",
                    enabled = false,
                    requiredToolGrants = listOf("search"),
                    reason = "token=reason-secret",
                ),
                McpPackCommandView(
                    pack = otherRef,
                    command = "write_thing",
                    effect = "write",
                    enabled = true,
                    requiredToolGrants = listOf("write_thing"),
                    reason = null,
                ),
            ),
        )
        val tools = McpDiagnosticsTools(
            McpDiagnosticsSource(
                authProvider = { McpAuthState(tokenRequired = true, tokenConfigured = true) },
                legacyWriteEnabledProvider = { tool -> tool == "save_source" },
                packCommandsProvider = { commands },
            ),
        )
        val result = tools.getMcpPermissions()
        assertEquals("OK", result.codeName())
        val data = result.dataJson()
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(data["tokenRequired"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(data["tokenConfigured"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(data["newControlAvailable"]!!.jsonPrimitive.content.toBoolean())
        val legacy = data["legacyWrites"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("save_source", "delete_sources", "set_cookie", "clear_cookies"),
            legacy.map { it["tool"]!!.jsonPrimitive.content },
        )
        assertEquals(
            listOf(true, false, false, false),
            legacy.map { it["enabled"]!!.jsonPrimitive.content.toBoolean() },
        )
        val packCommands = data["packCommands"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, packCommands.size)
        assertEquals("demo.pack", packCommands[0]["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("3", packCommands[0]["pack"]!!.jsonObject["epoch"]!!.jsonPrimitive.content)
        assertEquals("unknown", packCommands[0]["effect"]!!.jsonPrimitive.content)
        assertFalse(packCommands[0]["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(packCommands[0]["reason"]!!.jsonPrimitive.content.contains("reason-secret"))
        assertEquals("write", packCommands[1]["effect"]!!.jsonPrimitive.content)
        assertTrue(packCommands[1]["reason"] is JsonNull)
        assertTrue(data["guidance"]!!.jsonPrimitive.content.isNotBlank())

        val filtered = tools.getMcpPermissions(buildJsonObject { put("id", "demo.pack") })
        assertEquals("OK", filtered.codeName())
        val filteredCommands = filtered.dataJson()["packCommands"]!!.jsonArray
        assertEquals(1, filteredCommands.size)
        assertEquals(
            "demo.pack",
            filteredCommands[0].jsonObject["pack"]!!.jsonObject["id"]!!.jsonPrimitive.content,
        )
        val missing = tools.getMcpPermissions(buildJsonObject { put("id", "missing.pack") })
        assertEquals("PACK_NOT_FOUND", missing.codeName())
        val invalid = tools.getMcpPermissions(buildJsonObject { put("id", "Bad Id") })
        assertEquals("INVALID_REQUEST", invalid.codeName())
        val unknownKey = tools.getMcpPermissions(buildJsonObject { put("extra", 1) })
        assertEquals("INVALID_REQUEST", unknownKey.codeName())
    }

    @Test
    fun getUpdateStateReadsCachedCheckWithoutNetwork() = runBlocking {
        val noCheck = McpDiagnosticsTools(
            McpDiagnosticsSource(
                wallClock = { 44L },
                updateProvider = {
                    McpUpdateState(
                        currentVersionName = "3.1.0",
                        currentVersionCode = 12345L,
                        automaticCheckEnabled = false,
                        lastCheck = null,
                        selectorPolicy = "fork-stable:stable+apk+abi+newer",
                    )
                },
            ),
        ).getUpdateState()
        assertEquals("OK", noCheck.codeName())
        val noCheckData = noCheck.dataJson()
        assertEquals(1, noCheckData["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(44L, noCheckData["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals("3.1.0", noCheckData["current"]!!.jsonObject["versionName"]!!.jsonPrimitive.content)
        assertEquals(12345L, noCheckData["current"]!!.jsonObject["versionCode"]!!.jsonPrimitive.content.toLong())
        assertEquals("fork-stable", noCheckData["channel"]!!.jsonPrimitive.content)
        assertEquals("Ryfferty/legado", noCheckData["repository"]!!.jsonPrimitive.content)
        assertFalse(noCheckData["automaticCheckEnabled"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(noCheckData["lastCheck"] is JsonNull)
        assertEquals(
            "fork-stable:stable+apk+abi+newer",
            noCheckData["selectorPolicy"]!!.jsonPrimitive.content,
        )
        val noCheckLimitations = noCheckData["limitations"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(noCheckLimitations.any { it.contains("重启后为空") })
        assertTrue(noCheckLimitations.any { it.contains("尚未完成更新检查") })

        val withCheck = McpDiagnosticsTools(
            McpDiagnosticsSource(
                wallClock = { 55L },
                updateProvider = {
                    McpUpdateState(
                        currentVersionName = "3.1.0",
                        currentVersionCode = 12345L,
                        automaticCheckEnabled = true,
                        lastCheck = McpUpdateLastCheck(
                            atEpochMs = 1_000L,
                            state = "available",
                            versionName = "3.2.0",
                            versionCode = 13_000L,
                            code = null,
                        ),
                        selectorPolicy = "fork-stable:selector",
                    )
                },
            ),
        ).getUpdateState()
        val last = withCheck.dataJson()["lastCheck"]!!.jsonObject
        assertEquals(1_000L, last["atEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals("available", last["state"]!!.jsonPrimitive.content)
        assertEquals("3.2.0", last["versionName"]!!.jsonPrimitive.content)
        assertEquals(13_000L, last["versionCode"]!!.jsonPrimitive.content.toLong())
        assertTrue(last["code"] is JsonNull)

        val invalid = McpDiagnosticsTools(
            McpDiagnosticsSource(updateProvider = { throw IllegalStateException("no") }),
        ).getUpdateState(buildJsonObject { put("x", 1) })
        assertEquals("INVALID_REQUEST", invalid.codeName())
    }

    @Test
    fun androidUpdateStateReadsAutoUpdateVariant() {
        fun projectFile(path: String): String {
            var root = File(requireNotNull(System.getProperty("user.dir")))
            repeat(6) {
                val candidate = File(root, path)
                if (candidate.exists()) return candidate.readText()
                root = root.parentFile ?: error("Project root not found for: $path")
            }
            error("Project path not found: $path")
        }

        // Production default wiring: AndroidMcpDiagnosticsDefaults.update()
        // reads the persisted AppConfig property instead of a hard-coded false.
        val diagnosticsSource = projectFile(
            "app/src/main/java/io/legado/app/web/mcp/McpDiagnosticsSource.kt",
        )
        val updateStart = diagnosticsSource.indexOf("fun update(): McpUpdateState {")
        val updateEnd = diagnosticsSource.indexOf("fun appLogs(limit: Int)", updateStart)
        assertTrue(updateStart >= 0 && updateEnd > updateStart)
        val update = diagnosticsSource.substring(updateStart, updateEnd)
        assertTrue(update.contains("AppConfig.autoUpdateVariant"))
        assertFalse(update.contains("automaticCheckEnabled = false"))
        val automaticCheckLine = update.lines().single { it.contains("automaticCheckEnabled =") }
        assertTrue(automaticCheckLine.contains("AppConfig.autoUpdateVariant"))
        assertTrue(automaticCheckLine.contains("runCatching") || automaticCheckLine.contains("try"))

        // set_app_setting (McpControlTools) reads and writes the same property.
        val controlSource = projectFile(
            "app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt",
        )
        val backendStart = controlSource.indexOf("internal class AndroidMcpAppSettingsBackend(")
        val backendEnd = controlSource.indexOf("internal object AndroidMcpServiceControlBackend", backendStart)
        assertTrue(backendStart >= 0 && backendEnd > backendStart)
        val backend = controlSource.substring(backendStart, backendEnd)
        assertTrue(backend.contains("McpSettingValue.Bool(AppConfig.autoUpdateVariant)"))
        assertTrue(backend.contains("AppConfig.autoUpdateVariant = (value as McpSettingValue.Bool).value"))
        assertTrue(
            controlSource.contains(
                "private val settingsBackend: McpAppSettingsBackend = AndroidMcpAppSettingsBackend()",
            ),
        )
        assertTrue(controlSource.contains("settingsBackend.write(key, value)"))

        // The diagnostic tool projects automaticCheckEnabled as-is.
        val state = runBlocking {
            McpDiagnosticsTools(
                McpDiagnosticsSource(
                    wallClock = { 1L },
                    updateProvider = {
                        McpUpdateState(
                            currentVersionName = "3.1.0",
                            currentVersionCode = 100L,
                            automaticCheckEnabled = true,
                            lastCheck = null,
                            selectorPolicy = "fork-stable:stable+apk+abi+newer",
                        )
                    },
                ),
            ).getUpdateState()
        }
        assertEquals("OK", state.codeName())
        assertTrue(state.dataJson()["automaticCheckEnabled"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun getReadAloudStateReturnsPureSanitizedState() = runBlocking {
        val runningTools = McpDiagnosticsTools(
            McpDiagnosticsSource(
                wallClock = { 77L },
                readAloudProvider = {
                    McpReadAloudState(
                        running = true,
                        paused = false,
                        bookUrl = "https://user:pass@book.example.com/book/12?token=secret#frag",
                        chapterIndex = 4,
                        chapterPosition = 99,
                        engineKind = "pack",
                        limitations = emptyList(),
                    )
                },
            ),
        )
        val running = runningTools.getReadAloudState()
        assertEquals("OK", running.codeName())
        val data = running.dataJson()
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(77L, data["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertTrue(data["running"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(data["paused"]!!.jsonPrimitive.content.toBoolean())
        val bookUrl = data["bookUrl"]!!.jsonPrimitive.content
        assertEquals("https://book.example.com/book/12", bookUrl)
        assertFalse(bookUrl.contains("secret"))
        assertFalse(bookUrl.contains("user"))
        assertEquals(4, data["chapterIndex"]!!.jsonPrimitive.content.toInt())
        assertEquals(99, data["chapterPosition"]!!.jsonPrimitive.content.toInt())
        assertEquals("pack", data["engineKind"]!!.jsonPrimitive.content)
        assertEquals(0, data["limitations"]!!.jsonArray.size)

        val idle = McpDiagnosticsTools(
            McpDiagnosticsSource(
                readAloudProvider = {
                    McpReadAloudState(
                        running = false,
                        paused = true,
                        bookUrl = null,
                        chapterIndex = null,
                        chapterPosition = null,
                        engineKind = "weird",
                        limitations = listOf("朗读服务未运行"),
                    )
                },
            ),
        ).getReadAloudState()
        val idleData = idle.dataJson()
        assertFalse(idleData["running"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(idleData["paused"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(idleData["bookUrl"] is JsonNull)
        assertTrue(idleData["chapterIndex"] is JsonNull)
        assertTrue(idleData["chapterPosition"] is JsonNull)
        assertEquals("unknown", idleData["engineKind"]!!.jsonPrimitive.content)
        assertTrue(
            idleData["limitations"]!!.jsonArray.any { it.jsonPrimitive.content.contains("未运行") },
        )

        val invalid = runningTools.getReadAloudState(buildJsonObject { put("a", 1) })
        assertEquals("INVALID_REQUEST", invalid.codeName())
    }

    @Test
    fun constructingDefaultDiagnosticsObjectsIsSideEffectFree() {
        val tools = McpDiagnosticsTools()
        val source = McpDiagnosticsSource()
        assertNotNull(tools)
        assertNotNull(source)
        // Pure catalog helpers do not touch Android state either.
        assertTrue(McpSettingsCatalog.project(emptyMap(), false).isNotEmpty())
        assertEquals("system", classifyReadAloudEngine(null))
        assertEquals("pack", classifyReadAloudEngine("pack:demo.pack:engine"))
        assertEquals("http", classifyReadAloudEngine("12345"))
        assertEquals("unknown", classifyReadAloudEngine("not-json-or-number"))
    }
}
