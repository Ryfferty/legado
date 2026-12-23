package io.legado.app.web.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSettingsProjectionTest {

    private fun entriesFor(
        values: Map<String, Any?>,
        credentialStoreConfigured: Boolean = false,
    ): List<McpSettingEntry> =
        McpSettingsCatalog.project(values, credentialStoreConfigured)

    private fun List<McpSettingEntry>.entry(key: String): McpSettingEntry =
        firstOrNull { it.key == key } ?: error("missing entry $key")

    @Test
    fun settingsCatalogProjectsAllKeysWithDetectedTypesAndSafeValuesOnly() {
        val values = linkedMapOf<String, Any?>(
            "recordLog" to true,
            "packUrlRouteEnabled" to false,
            "themeMode" to "2",
            "fontScale" to 3,
            "ttsSpeechRate" to 1.25f,
            "tags" to linkedSetOf("b", "a"),
            "customUnknown" to "keep-hidden",
            "jsSourceApiTokenRequired" to true,
        )
        val original = LinkedHashMap(values)
        val entries = entriesFor(values, credentialStoreConfigured = true)
        val expectedKeys = (values.keys + McpSettingsCatalog.NATIVE_LOAD_MODE_KEY +
            McpSettingsCatalog.CREDENTIAL_STORE_KEY).sorted()
        assertEquals(expectedKeys, entries.map { it.key })

        val recordLog = entries.entry("recordLog")
        assertEquals("boolean", recordLog.type)
        assertEquals(JsonPrimitive(true), recordLog.value)
        assertFalse(recordLog.redacted)
        assertTrue(recordLog.writable)
        assertEquals(null, recordLog.reason)

        val route = entries.entry("packUrlRouteEnabled")
        assertEquals("boolean", route.type)
        assertEquals(JsonPrimitive(false), route.value)
        assertTrue(route.writable)

        val theme = entries.entry("themeMode")
        assertEquals("string", theme.type)
        assertEquals(JsonPrimitive("2"), theme.value)
        assertFalse(theme.writable)

        val font = entries.entry("fontScale")
        assertEquals("integer", font.type)
        assertEquals(JsonPrimitive(3), font.value)

        val rate = entries.entry("ttsSpeechRate")
        assertEquals("float", rate.type)
        assertEquals(JsonPrimitive(1.25f), rate.value)

        val tags = entries.entry("tags")
        assertEquals("string_set", tags.type)
        assertEquals(null, tags.value)
        assertFalse(tags.redacted)
        assertEquals("not-in-safe-catalog", tags.reason)

        val unknown = entries.entry("customUnknown")
        assertEquals("string", unknown.type)
        assertEquals(null, unknown.value)
        assertEquals("not-in-safe-catalog", unknown.reason)

        val tokenRequired = entries.entry("jsSourceApiTokenRequired")
        assertEquals("boolean", tokenRequired.type)
        assertEquals(null, tokenRequired.value)
        assertTrue(tokenRequired.redacted)
        assertEquals("sensitive-key", tokenRequired.reason)

        val native = entries.entry(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)
        assertEquals("string", native.type)
        assertEquals(JsonPrimitive("auto"), native.value)
        assertTrue(native.writable)
        assertFalse(native.redacted)

        val credential = entries.entry(McpSettingsCatalog.CREDENTIAL_STORE_KEY)
        assertEquals("unknown", credential.type)
        assertEquals(null, credential.value)
        assertTrue(credential.redacted)
        assertEquals("credential-store:configured", credential.reason)

        val serialized = JsonArray(entries.map { it.toJson() }).toString()
        assertFalse(serialized.contains("keep-hidden"))
        assertEquals(original, values)
    }

    @Test
    fun settingsAlwaysRedactTokenPasswordPathAccountCookieAndCredentialStore() {
        val values = linkedMapOf<String, Any?>(
            "webDavPassword" to "sentinel-pass-1",
            "someToken" to "sentinel-token-2",
            "jsSourceApiToken" to "sentinel-token-3",
            "backupUri" to "content://secret/path",
            "customPath" to "C:\\Users\\alice\\secret",
            "webDavAccount" to "alice@example.com",
            "cookieJar" to "sid=sentinel-cookie-4",
            "userEmail" to "user@example.com",
            "plainSetting" to "sentinel-plain",
        )
        val entries = entriesFor(values, credentialStoreConfigured = true)
        val serialized = JsonArray(entries.map { it.toJson() }).toString()
        listOf(
            "sentinel-pass-1",
            "sentinel-token-2",
            "sentinel-token-3",
            "content://secret/path",
            "C:\\\\Users\\\\alice",
            "alice@example.com",
            "sentinel-cookie-4",
            "user@example.com",
            "sentinel-plain",
        ).forEach { sentinel ->
            assertFalse("leaked $sentinel", serialized.contains(sentinel))
        }
        listOf(
            "webDavPassword",
            "someToken",
            "jsSourceApiToken",
            "backupUri",
            "customPath",
            "webDavAccount",
            "cookieJar",
            "userEmail",
        ).forEach { key ->
            val entry = entries.entry(key)
            assertEquals(null, entry.value)
            assertTrue("$key must be redacted", entry.redacted)
            assertEquals("sensitive-key", entry.reason)
        }
        val credential = entries.entry(McpSettingsCatalog.CREDENTIAL_STORE_KEY)
        assertEquals(null, credential.value)
        assertTrue(credential.redacted)
        assertEquals("credential-store:configured", credential.reason)

        val notConfigured = entriesFor(emptyMap(), credentialStoreConfigured = false)
            .entry(McpSettingsCatalog.CREDENTIAL_STORE_KEY)
        assertEquals("credential-store:not-configured", notConfigured.reason)
    }

    @Test
    fun settingsNativeLoadModeSkeletonDefaultsToAutoAndValidatesStoredValue() {
        assertEquals("auto", McpSettingsCatalog.nativeLoadModeValue(null))
        assertEquals("auto", McpSettingsCatalog.nativeLoadModeValue("invalid"))
        assertEquals("force_memfd", McpSettingsCatalog.nativeLoadModeValue("force_memfd"))
        assertEquals(setOf("auto", "force_file", "force_memfd"), McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES)

        val valid = entriesFor(mapOf("nativeLoadMode" to "force_file"), false)
            .entry(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)
        assertEquals(JsonPrimitive("force_file"), valid.value)
        assertEquals("string", valid.type)
        assertTrue(valid.writable)
        assertFalse(valid.redacted)

        val invalid = entriesFor(mapOf("nativeLoadMode" to 123), false)
            .entry(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)
        assertEquals(JsonPrimitive("auto"), invalid.value)
        assertEquals("string", invalid.type)
        assertTrue(invalid.writable)
    }

    @Test
    fun settingsSafeCatalogDoesNotTreatReviewedKeysAsSensitive() {
        assertFalse(McpSettingsCatalog.isSensitiveKey("packUrlRouteEnabled"))
        assertFalse(McpSettingsCatalog.isSensitiveKey("recordHttpLog"))
        assertFalse(McpSettingsCatalog.isSensitiveKey("nativeLoadMode"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("webDavPassword"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("someToken"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("backupUri"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("userEmail"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("cookieJar"))
        assertTrue(McpSettingsCatalog.isSensitiveKey("customPath"))
        assertNotEquals("integer", McpSettingsCatalog.typeOf("x"))
        assertEquals("integer", McpSettingsCatalog.typeOf(5L))
        assertEquals("unknown", McpSettingsCatalog.typeOf(null))
    }

    @Test
    fun settingsPaginationThroughToolsKeepsEveryKeyAndRejectsInvalidPaging() = runBlocking {
        val values = linkedMapOf<String, Any?>(
            "recordLog" to true,
            "alpha" to "a",
            "beta" to 2,
            "gamma" to 1.5,
            "delta" to setOf("x"),
        )
        val snapshot = McpSettingsSnapshot(values, credentialStoreConfigured = false)
        val source = McpDiagnosticsSource(
            wallClock = { 100L },
            settingsProvider = { snapshot },
        )
        val tools = McpDiagnosticsTools(source)

        val collected = ArrayList<String>()
        var offset = 0
        var total = -1
        var pages = 0
        while (true) {
            val result = tools.getAppSettings(buildJsonObject { put("limit", 2); put("offset", offset) })
            assertEquals("OK", result.structuredContent!!["code"]!!.jsonPrimitive.content)
            val data = result.structuredContent!!["data"]!!.jsonObject
            total = data["total"]!!.jsonPrimitive.content.toInt()
            assertEquals(2, data["limit"]!!.jsonPrimitive.content.toInt())
            assertEquals(offset, data["offset"]!!.jsonPrimitive.content.toInt())
            assertEquals(100L, data["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
            val page = data["settings"]!!.jsonArray.map { it.jsonObject }
            page.forEach { collected.add(it["key"]!!.jsonPrimitive.content) }
            pages++
            offset += page.size
            if (offset >= total || page.isEmpty()) break
        }
        val expectedKeys = (values.keys + McpSettingsCatalog.NATIVE_LOAD_MODE_KEY +
            McpSettingsCatalog.CREDENTIAL_STORE_KEY).sorted()
        assertEquals(expectedKeys.size, total)
        assertEquals(expectedKeys, collected)
        assertTrue(pages >= 3)
        assertEquals(mapOf("recordLog" to true, "alpha" to "a", "beta" to 2, "gamma" to 1.5, "delta" to setOf("x")), values)

        suspend fun invalid(args: kotlinx.serialization.json.JsonObject) {
            val result = tools.getAppSettings(args)
            assertEquals("INVALID_REQUEST", result.structuredContent!!["code"]!!.jsonPrimitive.content)
            val data = result.structuredContent!!["data"]!!.jsonObject
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
        }
        invalid(buildJsonObject { put("limit", 201) })
        invalid(buildJsonObject { put("limit", 0) })
        invalid(buildJsonObject { put("offset", -1) })
        invalid(buildJsonObject { put("offset", 100_001) })
        invalid(buildJsonObject { put("limit", "2") })
        invalid(buildJsonObject { put("raw", true) })
    }
}
