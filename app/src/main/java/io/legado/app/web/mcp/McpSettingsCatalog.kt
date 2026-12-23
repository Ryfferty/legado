package io.legado.app.web.mcp

import io.legado.pack.api.NativeLoadPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One projected default-preference entry (pure JSON value or null). */
internal data class McpSettingEntry(
    val key: String,
    val type: String,
    val value: JsonElement?,
    val redacted: Boolean,
    val writable: Boolean,
    val reason: String?,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("key", key)
        put("type", type)
        put("value", value ?: JsonNull)
        put("redacted", redacted)
        put("writable", writable)
        put("reason", reason?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

/**
 * Safe value catalog for `get_app_settings`.
 *
 * Every default preference key is listed with its detected type, but only
 * explicit allowlisted keys expose a value. Any token/password/auth/path/
 * account/cookie-like value is always null. The dedicated credential store
 * is reported only as a configuration state row; its keys are never
 * enumerated and its values are never read into the output.
 *
 * `nativeLoadMode` (batch 9, F2-02 / W3-L) is the global native load policy
 * setting: type=string, writable=true, and its value is one of
 * `auto|force_file|force_memfd` (lowercase, case-sensitive). The row is the
 * projection of the same default-preference key that the settings page
 * `ListPreference` and `AppConfig.nativeLoadMode` read and write, so the
 * page and the MCP tools can never disagree. A missing or invalid history
 * value is projected as `auto` (the default; no migration code), and an
 * invalid history value is additionally flagged through a non-leaking
 * `reason` — the stored value itself is never echoed.
 */
internal object McpSettingsCatalog {

    const val NATIVE_LOAD_MODE_KEY = "nativeLoadMode"
    const val NATIVE_LOAD_MODE_DEFAULT = "auto"

    /** Reason on the `nativeLoadMode` row when a stored value is present but not one of the three wire values. */
    const val NATIVE_LOAD_MODE_INVALID_REASON = "invalid-history-value-defaulted"

    /**
     * The three wire values, taken from the framework policy enum so this
     * catalog and the resolver can never drift apart.
     */
    val NATIVE_LOAD_MODE_VALUES: Set<String> = NativeLoadPolicy.entries.mapTo(linkedSetOf()) { it.wire }

    /**
     * Typed form of the stored `nativeLoadMode` value: the policy the host
     * would apply to the next native load session. Missing or invalid
     * history means [NativeLoadPolicy.AUTO].
     */
    fun nativeLoadPolicy(raw: Any?): NativeLoadPolicy =
        (raw as? String)?.let { NativeLoadPolicy.parse(it) } ?: NativeLoadPolicy.AUTO

    const val CREDENTIAL_STORE_KEY = "js_source_api_credentials"

    private data class CatalogSpec(
        val type: String,
        val writable: Boolean,
    )

    private fun bool(writable: Boolean = false) = CatalogSpec("boolean", writable)
    private fun integer(writable: Boolean = false) = CatalogSpec("integer", writable)
    private fun float(writable: Boolean = false) = CatalogSpec("float", writable)
    private fun string(writable: Boolean = false) = CatalogSpec("string", writable)

    private val CATALOG: Map<String, CatalogSpec> = linkedMapOf(
        // Writable through set_app_setting (the six MCP-settable keys).
        "recordLog" to bool(writable = true),
        "recordHttpLog" to bool(writable = true),
        "packUrlRouteEnabled" to bool(writable = true),
        "autoUpdateVariant" to bool(writable = true),
        "mcpIdleTimeoutMinutes" to integer(writable = true),
        // Safe read-only boolean preferences.
        "paragraphReadMode" to bool(),
        "paragraphReadControls" to bool(),
        "paragraphReadProgress" to bool(),
        "showUnread" to bool(),
        "showSourceCheckStatus" to bool(),
        "showSourceBookshelfCount" to bool(),
        "blockSourceNavigation" to bool(),
        "showBookshelfReadProgress" to bool(),
        "showBookshelfRecentReading" to bool(),
        "showBookshelfStats" to bool(),
        "showLastUpdateTime" to bool(),
        "showSearchReadRecord" to bool(),
        "showWaitUpCount" to bool(),
        "enableReadRecord" to bool(),
        "enableRssReadRecord" to bool(),
        "enableReview" to bool(),
        "showRss" to bool(),
        "showDiscovery" to bool(),
        "showExploreCategories" to bool(),
        "useDefaultCover" to bool(),
        "loadCoverOnlyWifi" to bool(),
        "coverShowName" to bool(),
        "coverShowAuthor" to bool(),
        "hideStatusBar" to bool(),
        "hideNavigationBar" to bool(),
        "selectText" to bool(),
        "longPressSelectParagraph" to bool(),
        "readBodyToLh" to bool(),
        "readAloudByPage" to bool(),
        "ttsFollowSys" to bool(),
        "syncBookProgress" to bool(),
        "syncBookProgressPlus" to bool(),
        "autoClearExpired" to bool(),
        "autoChangeSource" to bool(),
        "autoCheckNewBackup" to bool(),
        "autoBackup" to bool(),
        "onlyLatestBackup" to bool(),
        "Cronet" to bool(),
        "antiAlias" to bool(),
        "useZhLayout" to bool(),
        "webService" to bool(),
        "mcpService" to bool(),
        "autoTaskService" to bool(),
        "recordHeapDump" to bool(),
        "optimizeRender" to bool(),
        "liveUpdateNotifications" to bool(),
        "auto_refresh" to bool(),
        "onlyUpdateRead" to bool(),
        "defaultToRead" to bool(),
        "showBookshelfFastScroller" to bool(),
        "showDiscoveryFastScroller" to bool(),
        "openBookInfoByClickTitle" to bool(),
        "pullToToggleBookmark" to bool(),
        "showAddToShelfAlert" to bool(),
        "ignoreAudioFocus" to bool(),
        "parallelExportBook" to bool(),
        "webServiceWakeLock" to bool(),
        "audioPlayWakeLock" to bool(),
        "readAloudWakeLock" to bool(),
        "readAloudByMediaButton" to bool(),
        "pauseReadAloudWhilePhoneCalls" to bool(),
        "streamReadAloudAudio" to bool(),
        "audioSkipOpenCredits" to bool(),
        "audioSkipCloseCredits" to bool(),
        // Safe read-only integer preferences.
        "fontScale" to integer(),
        "editTheme" to integer(),
        "editThemeDark" to integer(),
        "editFontScale" to integer(),
        "editNonPrintable" to integer(),
        "showBoardLine" to integer(),
        "webPort" to integer(),
        "mcpPort" to integer(),
        "threadCount" to integer(),
        "bitmapCacheSize" to integer(),
        "preDownloadNum" to integer(),
        "mangaPreDownloadNum" to integer(),
        "pageTouchSlop" to integer(),
        "pageTouchClick" to integer(),
        "pullBookmarkDistance" to integer(),
        "bookshelfMargin" to integer(),
        "showBooknameLayout" to integer(),
        "contentSearchScope" to integer(),
        "sourceEditMaxLine" to integer(),
        "batchChangeSourceDelay" to integer(),
        "autoBackupIntervalDays" to integer(),
        "clickActionTopLeft" to integer(),
        "clickActionTopCenter" to integer(),
        "clickActionTopRight" to integer(),
        "clickActionMiddleLeft" to integer(),
        "clickActionMiddleCenter" to integer(),
        "clickActionMiddleRight" to integer(),
        "clickActionBottomLeft" to integer(),
        "clickActionBottomCenter" to integer(),
        "clickActionBottomRight" to integer(),
        // Safe read-only float preference.
        "ttsSpeechRate" to float(),
        // Safe read-only string preferences.
        "themeMode" to string(),
        "language" to string(),
        "bookMetadataSync" to string(),
        "chineseConverterType" to string(),
        "exportCharset" to string(),
        "exportType" to string(),
        "updateToVariant" to string(),
    )

    private val SENSITIVE_PARTS = listOf(
        "token",
        "password",
        "passwd",
        "secret",
        "auth",
        "credential",
        "cookie",
        "account",
        "user",
        "email",
        "phone",
        "login",
        "uri",
        "url",
        "path",
        "dir",
        "folder",
        "file",
        "image",
        "webdav",
        "sign",
        "cert",
        "host",
        "key",
        "device",
        "proxy",
    )

    fun isSensitiveKey(key: String): Boolean {
        if (key in CATALOG) return false
        val normalized = key.lowercase()
        return SENSITIVE_PARTS.any { normalized.contains(it) }
    }

    /**
     * Projected `nativeLoadMode` value: exactly one of the three wire values.
     * A missing value, a non-string value or an invalid string (including
     * upper-case or mixed-case variants) means `auto`; the caller decides
     * whether such a value is flagged through [NATIVE_LOAD_MODE_INVALID_REASON].
     */
    fun nativeLoadModeValue(raw: Any?): String = nativeLoadPolicy(raw).wire

    /** True when a stored value is present but is not a valid `nativeLoadMode` wire value. */
    fun isInvalidNativeLoadMode(raw: Any?): Boolean =
        raw != null && (raw as? String)?.let { NativeLoadPolicy.parse(it) } == null

    fun typeOf(value: Any?): String = when (value) {
        is Boolean -> "boolean"
        is Int, is Long -> "integer"
        is Float, is Double -> "float"
        is String -> "string"
        is Set<*> -> "string_set"
        else -> "unknown"
    }

    /**
     * Projects the full default-preference map plus the `nativeLoadMode`
     * skeleton and the credential-store status row, sorted by key for stable
     * paging. No preference is written or modified.
     */
    fun project(
        values: Map<String, Any?>,
        credentialStoreConfigured: Boolean,
    ): List<McpSettingEntry> {
        val keys = LinkedHashSet<String>(values.size + 2)
        keys.addAll(values.keys)
        keys.add(NATIVE_LOAD_MODE_KEY)
        keys.add(CREDENTIAL_STORE_KEY)
        return keys.sorted().map { key ->
            projectEntry(
                key = key,
                raw = values[key],
                present = values.containsKey(key),
                credentialStoreConfigured = credentialStoreConfigured,
            )
        }
    }

    private fun projectEntry(
        key: String,
        raw: Any?,
        present: Boolean,
        credentialStoreConfigured: Boolean,
    ): McpSettingEntry {
        val safeKey = McpDiagnosticRedaction.truncateUtf8(key, 256).first
        if (key == CREDENTIAL_STORE_KEY) {
            return McpSettingEntry(
                key = safeKey,
                type = "unknown",
                value = null,
                redacted = true,
                writable = false,
                reason = if (credentialStoreConfigured) {
                    "credential-store:configured"
                } else {
                    "credential-store:not-configured"
                },
            )
        }
        if (key == NATIVE_LOAD_MODE_KEY) {
            return McpSettingEntry(
                key = safeKey,
                type = "string",
                value = JsonPrimitive(nativeLoadModeValue(raw)),
                redacted = false,
                writable = true,
                // The invalid stored value itself is never echoed; only the
                // fact that it was replaced by the default is reported.
                reason = if (isInvalidNativeLoadMode(raw)) NATIVE_LOAD_MODE_INVALID_REASON else null,
            )
        }
        val type = typeOf(raw)
        if (isSensitiveKey(key)) {
            return McpSettingEntry(
                key = safeKey,
                type = type,
                value = null,
                redacted = true,
                writable = false,
                reason = "sensitive-key",
            )
        }
        val spec = CATALOG[key]
        if (spec == null) {
            return McpSettingEntry(
                key = safeKey,
                type = type,
                value = null,
                redacted = false,
                writable = false,
                reason = "not-in-safe-catalog",
            )
        }
        if (!present || type != spec.type) {
            return McpSettingEntry(
                key = safeKey,
                type = type,
                value = null,
                redacted = false,
                writable = spec.writable,
                reason = "type-mismatch",
            )
        }
        val value: JsonElement? = when (raw) {
            is Boolean -> JsonPrimitive(raw)
            is Int -> JsonPrimitive(raw)
            is Long -> JsonPrimitive(raw)
            is Float -> JsonPrimitive(raw)
            is Double -> JsonPrimitive(raw)
            is String -> JsonPrimitive(raw)
            is Set<*> -> JsonArray(
                raw.mapNotNull { it as? String }.sorted().map { item -> JsonPrimitive(item) },
            )

            else -> null
        }
        if (value == null) {
            return McpSettingEntry(
                key = safeKey,
                type = type,
                value = null,
                redacted = false,
                writable = spec.writable,
                reason = "unsupported-value",
            )
        }
        return McpSettingEntry(
            key = safeKey,
            type = type,
            value = value,
            redacted = false,
            writable = spec.writable,
            reason = null,
        )
    }
}
