package io.legado.app.web.mcp

import io.legado.app.help.config.NativeLoadModeSetting
import io.legado.app.help.pack.FakePackHostEnvironment
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.NativeLoadModeReader
import io.legado.pack.api.NativeLoadModeSnapshot
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativePendingRestart
import io.legado.pack.api.NativeRestartKind
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLoadCounts
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackState
import io.legado.pack.api.RevisionId
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpSettingsControlTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private inner class FakeSettingsBackend(
        initial: Map<McpAppSettingKey, McpSettingValue> = emptyMap(),
        var pending: List<McpPendingRestartPack> = emptyList(),
    ) : McpAppSettingsBackend {
        val values = LinkedHashMap<McpAppSettingKey, McpSettingValue>()
        val writes = mutableListOf<Pair<McpAppSettingKey, McpSettingValue>>()
        /** Order of backend operations: write/read-back/pending, with the policy asked for. */
        val calls = mutableListOf<String>()
        val pendingPolicies = mutableListOf<NativeLoadPolicy>()
        val pendingAfterWrite = mutableListOf<Boolean>()
        /** Optional per-policy answer; null uses [pending] for every policy. */
        var pendingByPolicy: ((NativeLoadPolicy) -> List<McpPendingRestartPack>)? = null
        var readFailure: Exception? = null
        var writeFailure: Exception? = null
        var ignoreWrites = false

        init {
            initial.forEach { (key, value) -> values[key] = value }
        }

        override fun read(key: McpAppSettingKey): McpSettingValue {
            readFailure?.let { throw it }
            return values[key] ?: defaultValue(key)
        }

        override fun write(key: McpAppSettingKey, value: McpSettingValue) {
            writeFailure?.let { throw it }
            writes += key to value
            calls += "write"
            if (!ignoreWrites) values[key] = value
        }

        override fun pendingRestartPacks(policy: NativeLoadPolicy): List<McpPendingRestartPack> {
            calls += "pending"
            pendingPolicies += policy
            // True when a write already happened before this pending call.
            pendingAfterWrite += calls.indexOfLast { it == "write" } in 0 until calls.lastIndex
            return pendingByPolicy?.invoke(policy) ?: pending
        }
    }

    /** Stand-in for the manager's read-only native load-mode outlet (F2-02 / D-03). */
    private class FakeNativeOutlet(
        private val pending: (NativeLoadPolicy) -> List<NativePendingRestart>,
    ) : NativeLoadModeReader {
        val asked = mutableListOf<NativeLoadPolicy>()

        override fun nativeLoadModeSnapshots(policy: NativeLoadPolicy): List<NativeLoadModeSnapshot> = emptyList()

        override fun pendingNativeRestarts(policy: NativeLoadPolicy): List<NativePendingRestart> {
            asked += policy
            return pending(policy)
        }

        override fun packLoadCounts(): PackLoadCounts = PackLoadCounts(0, 0, 0, 0)
    }

    private fun nativePending(id: String, kind: NativeRestartKind): NativePendingRestart =
        NativePendingRestart(ref(id), kind)

    private fun ref(id: String): PackRef = PackRef(
        id = PackId.require(id),
        revision = RevisionId.require("c".repeat(64)),
        epoch = 5L,
    )

    private fun defaultValue(key: McpAppSettingKey): McpSettingValue = when (key) {
        McpAppSettingKey.RECORD_HTTP_LOG,
        McpAppSettingKey.RECORD_LOG,
        McpAppSettingKey.PACK_URL_ROUTE_ENABLED,
        McpAppSettingKey.AUTO_UPDATE_VARIANT -> McpSettingValue.Bool(false)

        McpAppSettingKey.MCP_IDLE_TIMEOUT_MINUTES -> McpSettingValue.IntValue(30)
        McpAppSettingKey.NATIVE_LOAD_MODE -> McpSettingValue.Text("auto")
    }

    private fun fullDefaults(): Map<McpAppSettingKey, McpSettingValue> =
        McpAppSettingKey.entries.associateWith { defaultValue(it) }

    private fun tools(
        backend: McpAppSettingsBackend,
        actionId: String = "fixed",
    ): McpControlTools = McpControlTools(
        settingsBackend = backend,
        actionIdProvider = { actionId },
        ioDispatcher = Dispatchers.Unconfined,
    )

    private suspend fun set(
        tools: McpControlTools,
        key: String,
        value: JsonElement,
        expected: JsonElement,
    ) = tools.setAppSettingResult(buildJsonObject {
        put("key", key)
        put("value", value)
        put("expectedValue", expected)
    })

    private fun JsonObject.primitive(key: String): JsonPrimitive =
        getValue(key).jsonPrimitive

    @Test
    fun booleanSettingsPersistCasAndReportChanged() = runBlocking {
        val boolKeys = listOf(
            "recordHttpLog",
            "recordLog",
            "packUrlRouteEnabled",
            "autoUpdateVariant",
        )
        boolKeys.forEach { wire ->
            val key = McpAppSettingKey.parse(wire)!!
            val backend = FakeSettingsBackend(fullDefaults())
            val tools = tools(backend)
            val beforeValues = backend.values.toMap()

            val first = set(tools, wire, JsonPrimitive(true), JsonPrimitive(false))
            assertEquals(wire, "OK", first.codeName())
            assertFalse(wire, first.isError == true)
            val data = first.dataJson()
            assertEquals(
                setOf("schemaVersion", "key", "oldValue", "newValue", "changed"),
                data.keys,
            )
            assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
            assertEquals(wire, data.primitive("key").content)
            assertFalse(data.primitive("oldValue").boolean)
            assertTrue(data.primitive("newValue").boolean)
            assertTrue(data.primitive("changed").boolean)
            assertEquals(1, backend.writes.size)
            assertEquals(key, backend.writes.single().first)
            assertEquals(McpSettingValue.Bool(true), backend.writes.single().second)
            assertEquals(
                beforeValues.filterKeys { it != key },
                backend.values.filterKeys { it != key },
            )

            // Same value with matching expected: legal no-op, changed=false.
            val second = set(tools, wire, JsonPrimitive(true), JsonPrimitive(true))
            assertEquals("OK", second.codeName())
            val secondData = second.dataJson()
            assertTrue(secondData.primitive("oldValue").boolean)
            assertTrue(secondData.primitive("newValue").boolean)
            assertFalse(secondData.primitive("changed").boolean)
            assertEquals(1, backend.writes.size)

            // Flip back with CAS.
            val third = set(tools, wire, JsonPrimitive(false), JsonPrimitive(true))
            assertEquals("OK", third.codeName())
            val thirdData = third.dataJson()
            assertTrue(thirdData.primitive("oldValue").boolean)
            assertFalse(thirdData.primitive("newValue").boolean)
            assertTrue(thirdData.primitive("changed").boolean)
            assertEquals(2, backend.writes.size)
        }
    }

    @Test
    fun idleTimeoutValidatesRangeBeforeWrite() = runBlocking {
        val backend = FakeSettingsBackend(fullDefaults())
        val tools = tools(backend)

        val upper = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(MCP_IDLE_TIMEOUT_MAX_VALUE),
            JsonPrimitive(30),
        )
        assertEquals("OK", upper.codeName())
        val upperData = upper.dataJson()
        assertEquals(30, upperData.primitive("oldValue").int)
        assertEquals(1440, upperData.primitive("newValue").int)
        assertTrue(upperData.primitive("changed").boolean)
        assertEquals(
            McpSettingValue.IntValue(1440),
            backend.writes.single().second,
        )

        val lower = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(MCP_IDLE_TIMEOUT_MIN_VALUE),
            JsonPrimitive(1440),
        )
        assertEquals("OK", lower.codeName())
        assertEquals(0, lower.dataJson().primitive("newValue").int)

        // Out-of-range value must be INVALID_REQUEST (never silently clamped).
        val writesBefore = backend.writes.size
        listOf(
            MCP_IDLE_TIMEOUT_MAX_VALUE + 1,
            -1,
            100_000,
        ).forEach { outOfRange ->
            val result = set(
                tools,
                "mcpIdleTimeoutMinutes",
                JsonPrimitive(outOfRange),
                JsonPrimitive(0),
            )
            assertEquals(McpControlCodes.INVALID_REQUEST, result.codeName())
            assertTrue(result.isError == true)
            val data = result.dataJson()
            assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
            assertEquals("value-out-of-range", data.primitive("reason").content)
        }
        val outOfRangeExpected = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(10),
            JsonPrimitive(1441),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, outOfRangeExpected.codeName())
        assertEquals(
            "value-out-of-range",
            outOfRangeExpected.dataJson().primitive("reason").content,
        )
        assertEquals(writesBefore, backend.writes.size)

        // CAS mismatch returns PRECONDITION_FAILED without any write.
        val mismatch = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(10),
            JsonPrimitive(5),
        )
        assertEquals(McpControlCodes.PRECONDITION_FAILED, mismatch.codeName())
        assertEquals(
            "EXPECTED_VALUE_MISMATCH",
            mismatch.dataJson().primitive("reason").content,
        )
        assertEquals(writesBefore, backend.writes.size)
        assertEquals(McpSettingValue.IntValue(0), backend.values[McpAppSettingKey.MCP_IDLE_TIMEOUT_MINUTES])
    }

    @Test
    fun nativeLoadModeEnumIsCaseSensitiveAndUsesPlaceholderKey() = runBlocking {
        // W3-I: the key the MCP tools use is the one real property's key
        // (`McpNativeLoadModePlaceholder` only keeps the shared constants).
        assertEquals("nativeLoadMode", McpNativeLoadModePlaceholder.KEY)
        assertEquals(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY, McpNativeLoadModePlaceholder.KEY)
        assertEquals(NativeLoadModeSetting.KEY, McpNativeLoadModePlaceholder.KEY)
        assertEquals(setOf("auto", "force_file", "force_memfd"), McpNativeLoadModePlaceholder.VALUES)
        assertEquals(McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES, McpNativeLoadModePlaceholder.VALUES)

        // The real backend reads through the normalisation the
        // `AppConfig.nativeLoadMode` getter applies: no history and illegal
        // history values are `auto`; only the three lowercase values survive.
        assertEquals("auto", NativeLoadModeSetting.normalize(null))
        assertEquals("auto", NativeLoadModeSetting.normalize(""))
        assertEquals("auto", NativeLoadModeSetting.normalize("AUTO"))
        assertEquals("auto", NativeLoadModeSetting.normalize("bogus"))
        assertEquals("force_memfd", NativeLoadModeSetting.normalize("force_memfd"))
        assertEquals(setOf("auto", "force_file", "force_memfd"), NativeLoadModeSetting.VALUES.toSet())

        // The production backend class with the two property seams injected
        // (JVM has no default preferences): the lambdas apply exactly the
        // normalisation and the validation of the AppConfig getter/setter.
        val prefs = HashMap<String, String?>()
        val backend = AndroidMcpAppSettingsBackend(
            nativeLoadModeReader = { NativeLoadModeSetting.normalize(prefs[NativeLoadModeSetting.KEY]) },
            nativeLoadModeWriter = { value ->
                require(NativeLoadModeSetting.isValid(value)) { "invalid nativeLoadMode value" }
                prefs[NativeLoadModeSetting.KEY] = value
            },
        )
        val tools = tools(backend)

        // No history -> auto default.
        val first = set(tools, "nativeLoadMode", JsonPrimitive("force_file"), JsonPrimitive("auto"))
        assertEquals("OK", first.codeName())
        val firstData = first.dataJson()
        assertEquals("auto", firstData.primitive("oldValue").content)
        assertEquals("force_file", firstData.primitive("newValue").content)
        assertTrue(firstData.primitive("changed").boolean)
        assertTrue(firstData.containsKey("pendingRestartPacks"))
        assertEquals("force_file", prefs[NativeLoadModeSetting.KEY])

        val second = set(tools, "nativeLoadMode", JsonPrimitive("force_memfd"), JsonPrimitive("force_file"))
        assertEquals("OK", second.codeName())
        assertEquals("force_memfd", second.dataJson().primitive("newValue").content)
        assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])

        // Replaying the old expected value after the value moved on fails CAS.
        val replay = set(tools, "nativeLoadMode", JsonPrimitive("auto"), JsonPrimitive("force_file"))
        assertEquals(McpControlCodes.PRECONDITION_FAILED, replay.codeName())
        assertEquals(
            "EXPECTED_VALUE_MISMATCH",
            replay.dataJson().primitive("reason").content,
        )
        assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])

        val prefsBefore = prefs.toMap()
        listOf("AUTO", "Force_file", "force_file ", "memfd", "1").forEach { invalid ->
            val result = set(
                tools,
                "nativeLoadMode",
                JsonPrimitive(invalid),
                JsonPrimitive("force_memfd"),
            )
            assertEquals(invalid, McpControlCodes.INVALID_REQUEST, result.codeName())
            assertEquals(
                invalid,
                "invalid-enum-value",
                result.dataJson().primitive("reason").content,
            )
        }
        listOf<JsonElement>(JsonPrimitive(1), JsonPrimitive(true), JsonNull).forEach { invalid ->
            val result = set(
                tools,
                "nativeLoadMode",
                invalid,
                JsonPrimitive("force_memfd"),
            )
            assertEquals(McpControlCodes.INVALID_REQUEST, result.codeName())
            assertEquals(
                "invalid-value-type",
                result.dataJson().primitive("reason").content,
            )
        }
        assertEquals(prefsBefore, prefs.toMap())
        assertTrue(prefs.keys.all { it == NativeLoadModeSetting.KEY })

        // The write seam itself is guarded like the AppConfig setter: an
        // illegal value never reaches the preference.
        try {
            backend.write(McpAppSettingKey.NATIVE_LOAD_MODE, McpSettingValue.Text("AUTO"))
            throw AssertionError("the write seam must reject an illegal value")
        } catch (expected: IllegalArgumentException) {
            assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])
        }
    }

    @Test
    fun nativeLoadModeRealBackendReadsWritesAndComputesPendingRestartsUnderTheNewPolicy() = runBlocking {
        // The manager's read-only outlet answers per policy, as the real one
        // does: under auto nothing is pending; force_file makes pack A
        // reloadable; force_memfd also leaves pack B resident.
        val outlet = FakeNativeOutlet { policy ->
            when (policy) {
                NativeLoadPolicy.AUTO -> emptyList()
                NativeLoadPolicy.FORCE_FILE -> listOf(nativePending("pack.a", NativeRestartKind.RELOADABLE))
                NativeLoadPolicy.FORCE_MEMFD -> listOf(
                    nativePending("pack.b", NativeRestartKind.PROCESS_RESTART),
                    nativePending("pack.a", NativeRestartKind.RELOADABLE),
                )
            }
        }
        val prefs = HashMap<String, String?>()
        val backend = AndroidMcpAppSettingsBackend(
            pendingRestartProvider = { policy -> readPendingRestartPacks(policy) { outlet } },
            nativeLoadModeReader = { NativeLoadModeSetting.normalize(prefs[NativeLoadModeSetting.KEY]) },
            nativeLoadModeWriter = { value -> prefs[NativeLoadModeSetting.KEY] = value },
        )
        val tools = tools(backend)

        // Before any write the property reads auto and the outlet is not asked.
        assertTrue(outlet.asked.isEmpty())

        val toForceFile = set(tools, "nativeLoadMode", JsonPrimitive("force_file"), JsonPrimitive("auto"))
        assertEquals("OK", toForceFile.codeName())
        val fileData = toForceFile.dataJson()
        assertEquals("auto", fileData.primitive("oldValue").content)
        assertEquals("force_file", fileData.primitive("newValue").content)
        assertTrue(fileData.primitive("changed").boolean)
        assertEquals("force_file", prefs[NativeLoadModeSetting.KEY])
        // Evaluated once, under the written policy, after the write.
        assertEquals(listOf(NativeLoadPolicy.FORCE_FILE), outlet.asked)
        val filePending = fileData.getValue("pendingRestartPacks").jsonArray
        assertEquals(1, filePending.size)
        assertEquals("reloadable", filePending[0].jsonObject.getValue("state").jsonPrimitive.content)
        assertEquals("pack.a", filePending[0].jsonObject.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content)

        val toForceMemfd = set(tools, "nativeLoadMode", JsonPrimitive("force_memfd"), JsonPrimitive("force_file"))
        assertEquals("OK", toForceMemfd.codeName())
        assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])
        assertEquals(listOf(NativeLoadPolicy.FORCE_FILE, NativeLoadPolicy.FORCE_MEMFD), outlet.asked)
        val memfdData = toForceMemfd.dataJson()
        val memfdPending = memfdData.getValue("pendingRestartPacks").jsonArray
        // Both states, stable order (pack id, then state), three-field pack refs.
        assertEquals(
            listOf("pack.a" to "reloadable", "pack.b" to "process_restart"),
            memfdPending.map { entry ->
                val obj = entry.jsonObject
                obj.getValue("pack").jsonObject.getValue("id").jsonPrimitive.content to
                    obj.getValue("state").jsonPrimitive.content
            },
        )
        val packB = memfdPending[1].jsonObject.getValue("pack").jsonObject
        assertEquals(setOf("id", "revision", "epoch"), packB.keys)
        assertEquals(ref("pack.b").revision.value, packB.getValue("revision").jsonPrimitive.content)
        assertEquals("5", packB.getValue("epoch").jsonPrimitive.content)

        // A legal no-op still reports what is pending under the current policy.
        val noop = set(tools, "nativeLoadMode", JsonPrimitive("force_memfd"), JsonPrimitive("force_memfd"))
        assertEquals("OK", noop.codeName())
        assertFalse(noop.dataJson().primitive("changed").boolean)
        assertEquals(2, noop.dataJson().getValue("pendingRestartPacks").jsonArray.size)
        assertEquals(listOf(NativeLoadPolicy.FORCE_MEMFD), outlet.asked.takeLast(1))

        // CAS mismatch: no write and the outlet is not consulted.
        val askedBefore = outlet.asked.size
        val mismatch = set(tools, "nativeLoadMode", JsonPrimitive("auto"), JsonPrimitive("auto"))
        assertEquals(McpControlCodes.PRECONDITION_FAILED, mismatch.codeName())
        assertEquals(askedBefore, outlet.asked.size)
        assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])

        // Illegal values never reach the property or the outlet.
        val invalid = set(tools, "nativeLoadMode", JsonPrimitive("Force_file"), JsonPrimitive("force_memfd"))
        assertEquals(McpControlCodes.INVALID_REQUEST, invalid.codeName())
        assertEquals(askedBefore, outlet.asked.size)
        assertEquals("force_memfd", prefs[NativeLoadModeSetting.KEY])
    }

    @Test
    fun nativeLoadModePendingRestartPacksIsExplicitPlaceholder() = runBlocking {
        // Identity kept from the W2-B placeholder era; the contract is the real
        // two-state one since W3-I (§2A-1 / D-03): the tool passes through
        // exactly what the backend reports under the new policy, in order.
        val reloadable = PackFixtures.ref()
        val resident = PackFixtures.ref()
        val backend = FakeSettingsBackend(
            initial = mapOf(McpAppSettingKey.NATIVE_LOAD_MODE to McpSettingValue.Text("auto")),
        )
        backend.pendingByPolicy = { policy ->
            when (policy) {
                NativeLoadPolicy.AUTO -> emptyList()
                else -> listOf(
                    McpPendingRestartPack(resident, "process_restart"),
                    McpPendingRestartPack(reloadable, "reloadable"),
                )
            }
        }
        val tools = tools(backend)

        // Under the unchanged auto policy nothing is pending.
        val autoResult = set(
            tools,
            "nativeLoadMode",
            JsonPrimitive("auto"),
            JsonPrimitive("auto"),
        )
        assertEquals("OK", autoResult.codeName())
        assertEquals(0, autoResult.dataJson().getValue("pendingRestartPacks").jsonArray.size)

        val nativeResult = set(
            tools,
            "nativeLoadMode",
            JsonPrimitive("force_file"),
            JsonPrimitive("auto"),
        )
        assertEquals("OK", nativeResult.codeName())
        val data = nativeResult.dataJson()
        assertTrue(data.containsKey("pendingRestartPacks"))
        assertEquals("force_file", data.primitive("newValue").content)
        val pending = data.getValue("pendingRestartPacks").jsonArray
        assertEquals(2, pending.size)
        assertEquals(
            listOf("process_restart", "reloadable"),
            pending.map { it.jsonObject.getValue("state").jsonPrimitive.content },
        )
        // Both kinds of entry carry the closed three-field pack reference.
        listOf(resident, reloadable).forEachIndexed { index, ref ->
            val entry = pending[index].jsonObject
            assertEquals(setOf("pack", "state"), entry.keys)
            val pack = entry.getValue("pack").jsonObject
            assertEquals(setOf("id", "revision", "epoch"), pack.keys)
            assertEquals(ref.id.value, pack.getValue("id").jsonPrimitive.content)
            assertEquals(ref.revision.value, pack.getValue("revision").jsonPrimitive.content)
            assertEquals(ref.epoch.toString(), pack.getValue("epoch").jsonPrimitive.content)
        }
        // Asked once per call, under the policy that call left behind, and
        // always after the write when there was one (the earlier auto no-op
        // asked under auto without any write).
        assertEquals(listOf(NativeLoadPolicy.AUTO, NativeLoadPolicy.FORCE_FILE), backend.pendingPolicies)
        assertEquals(listOf(false, true), backend.pendingAfterWrite)
        assertEquals(listOf("pending", "write", "pending"), backend.calls)
        assertTrue(nativeResult.structuredContent.toString().contains("reloadable"))

        // Other keys never include pendingRestartPacks and never ask the backend.
        val boolBackend = FakeSettingsBackend(fullDefaults())
        val boolResult = set(
            tools(boolBackend),
            "recordLog",
            JsonPrimitive(true),
            JsonPrimitive(false),
        )
        assertEquals("OK", boolResult.codeName())
        assertFalse(boolResult.dataJson().containsKey("pendingRestartPacks"))
        assertTrue(boolBackend.pendingPolicies.isEmpty())
        assertEquals(listOf("write"), boolBackend.calls)

        // A failing outlet never fails the write: the list degrades to empty.
        val failing = FakeSettingsBackend(
            initial = mapOf(McpAppSettingKey.NATIVE_LOAD_MODE to McpSettingValue.Text("auto")),
        ).apply {
            pendingByPolicy = { throw IllegalStateException("outlet unavailable") }
        }
        val degraded = set(
            tools(failing),
            "nativeLoadMode",
            JsonPrimitive("force_memfd"),
            JsonPrimitive("auto"),
        )
        assertEquals("OK", degraded.codeName())
        assertEquals("force_memfd", degraded.dataJson().primitive("newValue").content)
        assertEquals(0, degraded.dataJson().getValue("pendingRestartPacks").jsonArray.size)

        // The production source states the real two-state contract and no
        // longer routes the backend through the placeholder.
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
            .readText()
        assertTrue(source.contains("pendingRestartPacks"))
        assertTrue(source.contains("reloadable"))
        assertTrue(source.contains("process_restart"))
        assertFalse(source.contains("McpNativeLoadModePlaceholder.read"))
        assertFalse(source.contains("McpNativeLoadModePlaceholder.write"))
        assertFalse(source.contains("never emits"))
        assertFalse(source.contains("该字段当前为占位"))
    }

    @Test
    fun nativeLoadModeProductionBackendIsWiredToAppConfigAndPackHost() {
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
            .readText()
        val backendStart = source.indexOf("internal class AndroidMcpAppSettingsBackend(")
        val backendEnd = source.indexOf("internal object AndroidMcpServiceControlBackend")
        assertTrue(backendStart >= 0 && backendEnd > backendStart)
        val backend = source.substring(backendStart, backendEnd)

        // The production defaults are the real AppConfig property (the same
        // key the settings page uses) and the host's native load-mode outlet.
        assertTrue(backend.contains("private val nativeLoadModeReader: () -> String = { AppConfig.nativeLoadMode }"))
        assertTrue(backend.contains("private val nativeLoadModeWriter: (String) -> Unit = { value ->"))
        assertTrue(backend.contains("AppConfig.nativeLoadMode = value"))
        assertTrue(backend.contains("pendingRestartProvider: (NativeLoadPolicy) -> List<McpPendingRestartPack> = { policy ->"))
        assertTrue(backend.contains("readPendingRestartPacks(policy)"))
        // The placeholder object is no longer a production read/write path.
        assertFalse(backend.contains("McpNativeLoadModePlaceholder"))
        assertFalse(backend.contains("getPrefString"))
        assertFalse(backend.contains("putPrefString"))

        val readerStart = source.indexOf("internal fun readPendingRestartPacks(")
        val readerEnd = source.indexOf("internal interface McpAppSettingsBackend", readerStart)
        assertTrue(readerStart >= 0 && readerEnd > readerStart)
        val reader = source.substring(readerStart, readerEnd)
        assertTrue(reader.contains("readerProvider: () -> NativeLoadModeReader? = { PackHost.nativeLoadModeReader() }"))
        assertTrue(reader.contains("reader.pendingNativeRestarts(policy)"))
        assertTrue(reader.contains("NativeRestartKind") || reader.contains("it.kind.wire"))
        assertFalse(reader.contains("manager.list()"))
        assertFalse(reader.contains("PackState.NEEDS_RESTART"))

        // The tool evaluates the list under the policy it just wrote, after
        // the write and its read-back.
        val applyStart = source.indexOf("private fun applySetting(")
        val applyEnd = source.indexOf("private fun parseSettingValue(", applyStart)
        assertTrue(applyStart >= 0 && applyEnd > applyStart)
        val apply = source.substring(applyStart, applyEnd)
        val write = apply.indexOf("settingsBackend.write(key, value)")
        val pending = apply.indexOf("settingsBackend.pendingRestartPacks(newPolicy)")
        assertTrue(write >= 0 && pending > write)
        assertTrue(apply.indexOf("settingsBackend.read(key)", write) in (write + 1) until pending)

        // The descriptor documents both states and no placeholder.
        val descriptorStart = source.indexOf("name = \"set_app_setting\"")
        val descriptorEnd = source.indexOf("inputSchema = ToolSchema(", descriptorStart)
        val descriptor = source.substring(descriptorStart, descriptorEnd)
        assertTrue(descriptor.contains("reloadable"))
        assertTrue(descriptor.contains("process_restart"))
        assertFalse(descriptor.contains("占位"))

        // The key and values are still the shared ones.
        assertEquals(NativeLoadModeSetting.KEY, McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)
        assertEquals(
            NativeLoadModeSetting.VALUES.toSet(),
            McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES,
        )
    }

    @Test
    fun pendingRestartReaderMapsBothStatesFromTheNativeLoadModeOutlet() {
        val asked = mutableListOf<NativeLoadPolicy>()
        val outlet = FakeNativeOutlet { policy ->
            asked += policy
            // Deliberately unsorted and mixing both states for one pack.
            listOf(
                nativePending("pack.b", NativeRestartKind.PROCESS_RESTART),
                nativePending("pack.a", NativeRestartKind.RELOADABLE),
                nativePending("pack.a", NativeRestartKind.PROCESS_RESTART),
            )
        }

        for (policy in NativeLoadPolicy.entries) {
            asked.clear()
            val items = readPendingRestartPacks(policy) { outlet }
            assertEquals(listOf(policy), asked)
            // Stable order: pack id, then state (reloadable before process_restart).
            assertEquals(
                listOf("pack.a" to "reloadable", "pack.a" to "process_restart", "pack.b" to "process_restart"),
                items.map { it.ref.id.value to it.state },
            )
            val source = listOf(
                nativePending("pack.a", NativeRestartKind.RELOADABLE),
                nativePending("pack.a", NativeRestartKind.PROCESS_RESTART),
                nativePending("pack.b", NativeRestartKind.PROCESS_RESTART),
            )
            assertEquals(source.map { it.ref }, items.map { it.ref })
            assertEquals(source.map { it.ref.revision }, items.map { it.ref.revision })
            assertEquals(source.map { it.ref.epoch }, items.map { it.ref.epoch })
        }

        // The wire shape is the three-field pack plus the state.
        val json = readPendingRestartPacks(NativeLoadPolicy.FORCE_FILE) { outlet }
            .map { it.toJson() }
        assertEquals(
            listOf("reloadable", "process_restart", "process_restart"),
            json.map { it.getValue("state").jsonPrimitive.content },
        )
        assertEquals(
            setOf("id", "revision", "epoch"),
            json[0].getValue("pack").jsonObject.keys,
        )
    }

    @Test
    fun pendingRestartReaderIsEmptyWithoutResolvedManagerOrOutlet() {
        val policy = NativeLoadPolicy.FORCE_MEMFD
        val root = temp.newFolder("no-manager")
        val registry = PackRegistry()
        try {
            // A process without a resolved manager (production default):
            // empty, and nothing is constructed to answer.
            PackHost.installForTest(
                environment = FakePackHostEnvironment(File(root, "packs")),
                manager = null,
                registry = registry,
                toolPermissions = PackToolPermissionStore(File(root, "tool-permissions.json")),
            )
            assertNull(PackHost.nativeLoadModeReader())
            assertNull(PackHost.diagnosticsReader())
            assertTrue(readPendingRestartPacks(policy).isEmpty())
            assertTrue(PackHost.pendingNativeRestarts(policy).isEmpty())
            assertFalse(PackHost.mayHaveInstalledPacks())
            assertNull(PackHost.nativeLoadModeReader())
            assertNull(PackHost.diagnosticsReader())
            assertNull(PackHost.resolvedPackCounts())

            // A manager without the outlet, a failing provider and a failing
            // outlet all read as "nothing pending" instead of throwing.
            val plain = FakePackManager(listOf())
            PackHost.installForTest(
                environment = FakePackHostEnvironment(File(root, "packs")),
                manager = plain,
                registry = registry,
                toolPermissions = PackToolPermissionStore(File(root, "tool-permissions.json")),
            )
            assertNull(PackHost.nativeLoadModeReader())
            assertTrue(readPendingRestartPacks(policy).isEmpty())
            assertTrue(PackHost.pendingNativeRestarts(policy).isEmpty())
            assertEquals(0, plain.listCalls)
        } finally {
            PackHost.resetForTest()
            runCatching { registry.close() }
        }

        assertTrue(readPendingRestartPacks(policy) { null }.isEmpty())
        assertTrue(
            readPendingRestartPacks(policy) { throw IllegalStateException("no manager") }.isEmpty(),
        )
        assertTrue(readPendingRestartPacks(policy) { FakeNativeOutlet { throw IllegalStateException("boom") } }.isEmpty())
        assertTrue(readPendingRestartPacks(policy) { FakeNativeOutlet { emptyList() } }.isEmpty())
    }

    @Test
    fun unknownAndSensitiveSettingKeysAreRejected() = runBlocking {
        val backend = FakeSettingsBackend(fullDefaults())
        val tools = tools(backend)
        val rejectedKeys = listOf(
            "jsSourceApiToken",
            "jsSourceApiTokenRequired",
            "updateUrl",
            "signature",
            "mcp_builtin_save_source",
            "mcp_builtin_permissions",
            "recordHeapDump",
            "webPort",
            "",
        )
        rejectedKeys.forEach { key ->
            val result = set(
                tools,
                key,
                JsonPrimitive(true),
                JsonPrimitive(true),
            )
            assertEquals(key, McpControlCodes.INVALID_REQUEST, result.codeName())
            assertTrue(key, result.isError == true)
            val data = result.dataJson()
            assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
            val reason = data.primitive("reason").content
            assertTrue(
                "$key -> $reason",
                reason == "unknown-setting-key" || reason == "invalid-argument",
            )
        }
        val wrongTypeKey = tools.setAppSettingResult(buildJsonObject {
            put("key", JsonPrimitive(1))
            put("value", JsonPrimitive(true))
            put("expectedValue", JsonPrimitive(true))
        })
        assertEquals(McpControlCodes.INVALID_REQUEST, wrongTypeKey.codeName())
        assertTrue(backend.writes.isEmpty())

        // Cannot flip token protection through this interface.
        val tokenAttempt = set(
            tools,
            "jsSourceApiTokenRequired",
            JsonPrimitive(false),
            JsonPrimitive(true),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, tokenAttempt.codeName())
        assertTrue(backend.writes.isEmpty())
    }

    @Test
    fun casMismatchReturnsPreconditionFailedWithoutWrite() = runBlocking {
        val backend = FakeSettingsBackend(fullDefaults())
        val tools = tools(backend)
        val result = set(
            tools,
            "recordLog",
            JsonPrimitive(true),
            JsonPrimitive(true),
        )
        assertEquals(McpControlCodes.PRECONDITION_FAILED, result.codeName())
        assertTrue(result.isError == true)
        val data = result.dataJson()
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("EXPECTED_VALUE_MISMATCH", data.primitive("reason").content)
        assertTrue(data.primitive("guidance").content.contains("get_app_settings"))
        assertTrue(backend.writes.isEmpty())
        assertEquals(McpSettingValue.Bool(false), backend.values[McpAppSettingKey.RECORD_LOG])
    }

    @Test
    fun writeReadbackFailureReportsIoFailed() = runBlocking {
        val ignoring = FakeSettingsBackend(fullDefaults()).apply { ignoreWrites = true }
        val ignoreResult = set(
            tools(ignoring),
            "recordLog",
            JsonPrimitive(true),
            JsonPrimitive(false),
        )
        assertEquals(McpControlCodes.IO_FAILED, ignoreResult.codeName())
        assertEquals(
            "SETTING_WRITE_NOT_PERSISTED",
            ignoreResult.dataJson().primitive("reason").content,
        )
        assertEquals(1, ignoring.writes.size)

        val readFail = FakeSettingsBackend(fullDefaults()).apply {
            readFailure = IllegalStateException("prefs unreadable")
        }
        val readResult = set(
            tools(readFail),
            "recordLog",
            JsonPrimitive(true),
            JsonPrimitive(false),
        )
        assertEquals(McpControlCodes.IO_FAILED, readResult.codeName())
        assertEquals("SETTINGS_READ_FAILED", readResult.dataJson().primitive("reason").content)
        assertTrue(readFail.writes.isEmpty())

        val writeFail = FakeSettingsBackend(fullDefaults()).apply {
            writeFailure = IllegalStateException("disk full")
        }
        val writeResult = set(
            tools(writeFail),
            "recordLog",
            JsonPrimitive(true),
            JsonPrimitive(false),
        )
        assertEquals(McpControlCodes.IO_FAILED, writeResult.codeName())
        assertEquals("SETTINGS_WRITE_FAILED", writeResult.dataJson().primitive("reason").content)
        assertTrue(writeFail.writes.isEmpty())
    }

    @Test
    fun settingValueTypeStrictnessRejectsCoercedTypes() = runBlocking {
        val backend = FakeSettingsBackend(fullDefaults())
        val tools = tools(backend)

        val boolString = set(tools, "recordLog", JsonPrimitive("true"), JsonPrimitive(false))
        assertEquals(McpControlCodes.INVALID_REQUEST, boolString.codeName())
        assertEquals("invalid-value-type", boolString.dataJson().primitive("reason").content)
        val boolNumber = set(tools, "recordLog", JsonPrimitive(1), JsonPrimitive(false))
        assertEquals(McpControlCodes.INVALID_REQUEST, boolNumber.codeName())
        val boolExpectedString = set(tools, "recordLog", JsonPrimitive(true), JsonPrimitive("false"))
        assertEquals(McpControlCodes.INVALID_REQUEST, boolExpectedString.codeName())

        val intString = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive("30"),
            JsonPrimitive(30),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, intString.codeName())
        assertEquals("invalid-value-type", intString.dataJson().primitive("reason").content)
        val intFloat = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(30.5),
            JsonPrimitive(30),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, intFloat.codeName())
        val intBool = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonPrimitive(true),
            JsonPrimitive(30),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, intBool.codeName())
        val intNull = set(
            tools,
            "mcpIdleTimeoutMinutes",
            JsonNull,
            JsonPrimitive(30),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, intNull.codeName())

        val missingValue = tools.setAppSettingResult(buildJsonObject {
            put("key", "recordLog")
            put("expectedValue", false)
        })
        assertEquals(McpControlCodes.INVALID_REQUEST, missingValue.codeName())
        assertEquals("missing-argument", missingValue.dataJson().primitive("reason").content)
        val missingExpected = tools.setAppSettingResult(buildJsonObject {
            put("key", "recordLog")
            put("value", true)
        })
        assertEquals(McpControlCodes.INVALID_REQUEST, missingExpected.codeName())
        val unknownArg = tools.setAppSettingResult(buildJsonObject {
            put("key", "recordLog")
            put("value", true)
            put("expectedValue", false)
            put("extra", "x")
        })
        assertEquals(McpControlCodes.INVALID_REQUEST, unknownArg.codeName())
        assertEquals("unknown-argument", unknownArg.dataJson().primitive("reason").content)
        assertTrue(backend.writes.isEmpty())
    }

    @Test
    fun defaultPendingRestartReaderListsOnlyNeedsRestartAsProcessRestart() {
        // Identity kept from the W2-B placeholder era. Since W3-I the reader
        // maps the manager's native load-mode outlet: an outlet that reports
        // only restart-pending packs yields only `process_restart` entries,
        // with the pack reference intact and no fabricated `reloadable`.
        val needsRestart = PackFixtures.info(state = PackState.NEEDS_RESTART)
        val resident = FakeNativeOutlet { _ ->
            listOf(NativePendingRestart(needsRestart.ref, NativeRestartKind.PROCESS_RESTART))
        }
        val items = readPendingRestartPacks(NativeLoadPolicy.FORCE_FILE) { resident }
        assertEquals(1, items.size)
        assertEquals(needsRestart.ref.id.value, items.single().ref.id.value)
        assertEquals(needsRestart.ref.revision.value, items.single().ref.revision.value)
        assertEquals(needsRestart.ref.epoch, items.single().ref.epoch)
        assertEquals("process_restart", items.single().state)
        assertTrue(items.none { it.state == "reloadable" })

        // A manager that only carries the NEEDS_RESTART flag but offers no
        // native load-mode outlet is not a data source: nothing is listed and
        // its metadata is not scanned for the old wide placeholder rule.
        val needsManager = FakePackManager(listOf(needsRestart))
        assertTrue(readPendingRestartPacks(NativeLoadPolicy.FORCE_FILE) { null }.isEmpty())
        assertEquals(0, needsManager.listCalls)

        val enabledManager = FakeNativeOutlet { _ -> emptyList() }
        assertTrue(readPendingRestartPacks(NativeLoadPolicy.FORCE_FILE) { enabledManager }.isEmpty())
        assertTrue(readPendingRestartPacks(NativeLoadPolicy.FORCE_FILE) { null }.isEmpty())
    }

    private fun projectFile(path: String): java.io.File {
        var root = java.io.File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = java.io.File(root, path)
            if (candidate.exists()) return candidate
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }
}
