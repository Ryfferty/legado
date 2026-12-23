package io.legado.app.web.mcp

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.LifecycleSnapshot
import io.legado.app.help.config.AppConfig
import io.legado.app.help.pack.PACK_TTS_SELECTION_PREFIX
import io.legado.app.help.pack.isPackReadAloudEngine
import io.legado.app.help.update.AppUpdateChecker
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.model.Debug
import io.legado.app.model.ReadBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.utils.GSON
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.fromJsonObject
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RevisionId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splitties.init.appCtx
import java.io.Closeable
import java.io.File
import java.util.UUID

/** Stable per-process epoch shared by diagnostic snapshots and event cursors. */
internal object McpProcessEpoch {
    val current: String by lazy {
        UUID.randomUUID().toString().replace("-", "")
    }
}

internal object McpDiagnosticCodes {
    const val INVALID_REQUEST = "INVALID_REQUEST"
    const val DIAGNOSTICS_UNAVAILABLE = "DIAGNOSTICS_UNAVAILABLE"
    const val NOT_FOUND = "NOT_FOUND"
    const val PACK_NOT_FOUND = "PACK_NOT_FOUND"
    const val CURSOR_EXPIRED = "CURSOR_EXPIRED"
    const val SUBSCRIPTION_LIMIT = "SUBSCRIPTION_LIMIT"
    const val SUBSCRIPTION_NOT_FOUND = "SUBSCRIPTION_NOT_FOUND"
    const val INTERNAL = "INTERNAL"
    const val IO_FAILED = "IO_FAILED"
}

internal data class McpFailure(
    val code: String,
    val message: String,
    val reason: String,
    val guidance: String? = null,
)

internal sealed class McpResult<out T> {
    data class Ok<T>(val value: T) : McpResult<T>()
    data class Failure(val failure: McpFailure) : McpResult<Nothing>()
}

internal fun mcpOk(value: JsonObject): McpResult<JsonObject> = McpResult.Ok(value)

internal fun mcpFailure(
    code: String,
    message: String,
    reason: String,
    guidance: String? = null,
): McpResult<Nothing> = McpResult.Failure(
    McpFailure(
        code = code,
        message = message,
        reason = reason,
        guidance = guidance,
    )
)

/**
 * Redaction and UTF-8 byte-budget helpers shared by the read-only MCP
 * diagnostics, crash reader and event broker. All outputs are bounded after
 * redaction; raw values are never passed through unchanged.
 */
internal object McpDiagnosticRedaction {

    const val MAX_RAW_TEXT_CHARS = 64 * 1024
    const val REDACTED = "[redacted]"

    private val PEM_BLOCK = Regex("-----BEGIN[^-\\r\\n]*-----[\\s\\S]*?-----END[^-\\r\\n]*-----")

    // Unclosed PEM (truncated before END): redact the BEGIN line and every
    // following non-stack line so a truncated key body never leaks, while
    // stack frames after the block stay readable.
    private val PEM_UNCLOSED = Regex(
        """-----BEGIN[^-\r\n]*-----[^\r\n]*(?:\r?\n(?!\s*at\s)(?!Caused by:)(?!-----END)[^\r\n]*)*""",
    )
    private val HEADER_LINE = Regex(
        "(?im)(^|[\\r\\n])((?:authorization|proxy-authorization|cookie|set-cookie|" +
            "x-legado-token|x-api-key|api-key|x-auth-token|x-access-token)\\s*:\\s*)([^\\r\\n]*)",
    )
    private val BEARER_BASIC = Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{4,}")
    private val PLATFORM_SECRET_TOKEN = Regex("""(?i)\bsk_(?:live|test)_[A-Za-z0-9]+""")

    private val SENSITIVE_KEY_SEGMENTS = setOf(
        "password", "passwords", "passwd", "pwd", "passphrase", "passcode",
        "token", "tokens", "secret", "secrets", "key", "keys", "apikey", "apikeys",
        "privatekey", "privatekeys", "appkey", "appkeys", "jwt", "pass", "auth",
        "sid", "phpsessid", "sklive", "sktest",
        "authorization", "cookie", "cookies", "signature", "sign",
        "sessionid", "account", "username", "user", "email", "phone",
        "credential", "credentials",
    )
    private val SENSITIVE_KEY_COMPOUNDS = setOf(
        "apikey", "apikeys", "privatekey", "privatekeys", "secretkey", "secretkeys",
        "accesskey", "accesskeys", "authkey", "authkeys", "sessionid", "sessionids",
        "setcookie", "setcookies", "accesstoken", "accesstokens", "refreshtoken",
        "refreshtokens", "idtoken", "idtokens", "clientsecret", "clientsecrets",
        "xlegadotoken", "xlegadotokens", "appkey", "appkeys", "sklive", "sktest",
    )
    private val SENSITIVE_KEY_AFFIXES = listOf(
        "password", "passwd", "pwd", "token", "secret", "apikey", "sessionid",
        "credential", "authorization", "cookie",
    )
    private val SENSITIVE_CN_KEYS = listOf(
        "密码", "密碼", "口令", "令牌", "密钥", "密鑰", "私钥", "私鑰",
        "凭证", "憑證", "授权", "授權", "账号", "帐号", "帳號",
        "用户名", "用戶名", "邮箱", "郵箱", "手机号", "手機號",
    )
    private val STACK_FRAME_EXTENSIONS = setOf(
        "java", "kt", "kts", "class", "scala", "groovy", "smali",
    )

    // Candidate key/separator/value. A candidate is only redacted when the key
    // is sensitive (see isSensitiveKey); non-sensitive keys are skipped past
    // the separator so a sensitive key later in the value is still visited.
    // Keys accept camelCase, '_'/'-'/' '/' .' separators, JSON-escaped \"
    // quotes, and an ASCII prefix glued to a CJK key ("login密码").
    // Values: closed double/single quotes (plain or JSON-escaped), unclosed
    // quotes, [...] arrays, and unquoted text (which may embed quotes so a
    // residual tail after a stray quote is redacted too).
    private val KEY_VALUE_CANDIDATE = Regex(
        """(?i)(?<![A-Za-z0-9_-])([A-Za-z0-9_-]+(?:[ .][A-Za-z0-9_-]+)*|[A-Za-z0-9_.-]*[\u4e00-\u9fff]+[A-Za-z0-9_.-]*)((?:\\*["'])?\s*[:=：＝]\s*)("(?:[^"\\\r\n]|\\.)*"|'(?:[^'\\\r\n]|\\.)*'|\\+"(?:[^"\\\r\n]|\\.)*\\+"|\\+'(?:[^'\\\r\n]|\\.)*\\+'|\\*["'][^\r\n]*|\[[^\[\]\r\n]*\]|\[[^\r\n]*|[^"'\r\n,;&})\]](?:[^"'\r\n,;&})\]]|"(?![^"\r\n]*"\s*[:=：＝])|'(?![^'\r\n]*'\s*[:=：＝]))*)""",
    )
    // Matches plain, JSON-escaped ("https:\/\/") and double-escaped
    // ("https:\\/\\/") URLs; brackets are allowed for IPv6 authorities and
    // sanitizeUrl truncates at the authority.
    private val HTTP_URL = Regex("""(?i)\bhttps?:(?:\\*/){2}[^\s"'<>(){}]+""")
    private val FILE_URI = Regex("""(?i)\b(?:file|content):(?:\\*/){2}[^\s"'<>]+""")
    private val WINDOWS_PATH = Regex("(?i)\\b[A-Za-z]:\\\\[^\\s\"'<>|]+")
    private val UNC_PATH = Regex("""(?i)(?<![A-Za-z0-9])\\\\[^\s"'<>|,;)\]}]+\\[^\s"'<>|,;)\]}]+""")

    // Non-ASCII path segments (e.g. /storage/.../斗破苍穹.txt) are redacted too.
    private val UNIX_PATH = Regex("""(?<![\w:/])(?:/[^\s/\\"'<>|:*?()\[\]{},;]+){2,}/?""")

    // XML elements whose tag name is a sensitive key: redact their text body.
    private val XML_SENSITIVE_TAG = Regex(
        """(?i)<([A-Za-z][A-Za-z0-9_.:-]*)(?:\s[^<>\r\n]*)?>([^<\r\n]*)</([A-Za-z][A-Za-z0-9_.:-]*)\s*>""",
    )
    // HTML input-like tags flagged as password fields: redact their value attr.
    private val HTML_PASSWORD_TAG = Regex(
        """(?i)<[A-Za-z][^<>\r\n]*\b(?:type|name)\s*=\s*["']?(?:password|passwd|pwd)["']?[^<>\r\n]*>""",
    )
    private val HTML_VALUE_ATTR = Regex(
        """(?i)\bvalue\s*=\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s>]+)""",
    )
    private val ESCAPED_SLASHES = Regex("""\\+/""")

    fun redactText(text: String): String {
        if (text.isEmpty()) return ""
        val working = if (text.length > MAX_RAW_TEXT_CHARS) {
            text.substring(0, MAX_RAW_TEXT_CHARS)
        } else {
            text
        }
        var result = PEM_BLOCK.replace(working, "[redacted-pem]")
        result = PEM_UNCLOSED.replace(result, "[redacted-pem]")
        result = HEADER_LINE.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED"
        }
        result = BEARER_BASIC.replace(result) { match ->
            "${match.groupValues[1]} $REDACTED"
        }
        result = PLATFORM_SECRET_TOKEN.replace(result, REDACTED)
        // URL/URI/path redaction runs before key/value redaction so spaces in
        // an unquoted sensitive value cannot swallow part of a URL/path and
        // leave a trailing query/fragment unredacted.
        result = HTTP_URL.replace(result) { match -> sanitizeUrl(match.value) }
        result = FILE_URI.replace(result, "[redacted-uri]")
        result = WINDOWS_PATH.replace(result, "[redacted-path]")
        result = UNC_PATH.replace(result, "[redacted-path]")
        result = UNIX_PATH.replace(result, "[redacted-path]")
        result = XML_SENSITIVE_TAG.replace(result) { match ->
            val openName = match.groupValues[1]
            val closeName = match.groupValues[3]
            if (openName.equals(closeName, ignoreCase = true) && isSensitiveKey(openName)) {
                "<$openName>$REDACTED</$closeName>"
            } else {
                match.value
            }
        }
        result = HTML_PASSWORD_TAG.replace(result) { match ->
            HTML_VALUE_ATTR.replace(match.value) { attr ->
                val eq = attr.value.indexOf('=')
                val prefix = attr.value.substring(0, eq + 1)
                val rawValue = attr.value.substring(eq + 1).trim()
                val quote = when {
                    rawValue.startsWith("\"") -> "\""
                    rawValue.startsWith("'") -> "'"
                    else -> ""
                }
                "$prefix$quote$REDACTED$quote"
            }
        }
        result = redactKeyValues(result)
        return result
    }

    private fun redactKeyValues(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val match = KEY_VALUE_CANDIDATE.find(text, index) ?: break
            val key = match.groupValues[1]
            val separator = match.groupValues[2]
            val value = match.groupValues[3]
            if (!isSensitiveKey(key) ||
                isStackFrameLocation(text, key, separator, value, match.range)
            ) {
                val nextIndex = match.groups[2]!!.range.last + 1
                out.append(text, index, nextIndex)
                index = nextIndex
                continue
            }
            out.append(text, index, match.range.first)
            out.append(key)
            out.append(separator)
            val quote = when {
                value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") -> "\""
                value.length >= 2 && value.startsWith("'") && value.endsWith("'") -> "'"
                else -> ""
            }
            out.append(quote).append(REDACTED).append(quote)
            index = match.range.last + 1
        }
        if (index < text.length) {
            out.append(text, index, text.length)
        }
        return out.toString()
    }

    // Stack frames such as "(PasswordManager.java:12)" look like a dotted
    // sensitive key followed by ":" and digits once '.' is accepted in keys.
    private fun isStackFrameLocation(
        text: String,
        key: String,
        separator: String,
        value: String,
        range: IntRange,
    ): Boolean {
        if (range.first <= 0 || text[range.first - 1] != '(') return false
        if (separator.trim() != ":") return false
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return false
        val after = range.last + 1
        if (after >= text.length || text[after] != ')') return false
        val extension = key.substringAfterLast('.').lowercase()
        return key.contains('.') && extension in STACK_FRAME_EXTENSIONS
    }

    private fun isSensitiveKey(key: String): Boolean {
        if (SENSITIVE_CN_KEYS.any { key.contains(it) }) return true
        val segments = splitKeySegments(key)
        if (segments.isEmpty()) return false
        if (segments.any { it in SENSITIVE_KEY_SEGMENTS }) return true
        if (segments.any { segment ->
                SENSITIVE_KEY_AFFIXES.any { affix ->
                    segment.length > affix.length &&
                        (segment.startsWith(affix) || segment.endsWith(affix))
                }
            }
        ) return true
        for (index in 0 until segments.size - 1) {
            if (segments[index] + segments[index + 1] in SENSITIVE_KEY_COMPOUNDS) return true
        }
        return false
    }

    private fun splitKeySegments(key: String): List<String> {
        val segments = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                segments.add(current.toString().lowercase())
                current.setLength(0)
            }
        }
        for (index in key.indices) {
            val ch = key[index]
            if (ch == '_' || ch == '-' || ch == '.' || ch == ' ') {
                flush()
                continue
            }
            if (ch.isUpperCase() && current.isNotEmpty()) {
                val previous = key[index - 1]
                val next = key.getOrNull(index + 1)
                if (!previous.isUpperCase() || (next != null && next.isLowerCase())) {
                    flush()
                }
            }
            current.append(ch)
        }
        flush()
        return segments
    }

    /**
     * Truncates to at most [maxBytes] UTF-8 bytes without splitting a
     * multi-byte sequence. Returns the value and whether truncation happened.
     */
    fun truncateUtf8(text: String, maxBytes: Int): Pair<String, Boolean> {
        if (maxBytes <= 0) return "" to text.isNotEmpty()
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text to false
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(bytes, 0, end, Charsets.UTF_8) to true
    }

    /** Redacts first, then applies the UTF-8 byte budget. */
    fun redactAndTruncate(text: String, maxBytes: Int): Pair<String, Boolean> {
        val rawTruncated = text.length > MAX_RAW_TEXT_CHARS
        val redacted = redactText(text)
        val (bounded, cut) = truncateUtf8(redacted, maxBytes)
        return bounded to (cut || rawTruncated)
    }

    fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    fun sanitizeUrl(raw: String): String {
        val normalized = raw.replace(ESCAPED_SLASHES, "/")
        val schemeEnd = normalized.indexOf("://")
        if (schemeEnd <= 0) return "[redacted-url]"
        val scheme = normalized.substring(0, schemeEnd).lowercase()
        val rest = normalized.substring(schemeEnd + 3)
        var authority = rest.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)
        authority = authority.trim().filter { it.code in 0x21..0x7e }.take(253)
        if (authority.isEmpty()) return "$scheme://[redacted]"
        return "$scheme://$authority"
    }

    /**
     * Keeps scheme + host + path for identifiers such as bookUrl while
     * dropping userinfo, query and fragment. Credential-looking path
     * segments are replaced with [REDACTED].
     */
    fun sanitizeUrlKeepPath(raw: String): String {
        val noFragment = raw.trim().substringBefore('#')
        val noQuery = noFragment.substringBefore('?')
        val schemeEnd = noQuery.indexOf("://")
        if (schemeEnd <= 0) return redactAndTruncate(noQuery, 1024).first
        val scheme = noQuery.substring(0, schemeEnd).lowercase()
        val rest = noQuery.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        val authorityRaw = if (slash < 0) rest else rest.substring(0, slash)
        val path = if (slash < 0) "" else rest.substring(slash)
        val authority = authorityRaw.substringAfterLast('@')
            .trim()
            .filter { it.code in 0x21..0x7e }
            .take(253)
        val safePath = path.split('/').joinToString("/") { segment ->
            if (isCredentialLike(segment)) REDACTED else redactText(segment)
        }
        val combined = "$scheme://$authority$safePath"
        return truncateUtf8(combined, 1024).first
    }

    fun sanitizeHost(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var value = raw.trim()
        val at = value.lastIndexOf('@')
        if (at >= 0) value = value.substring(at + 1)
        value = value.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .trim()
            .filter { it.code in 0x21..0x7e }
        if (value.isEmpty()) return null
        return value.take(253)
    }

    private fun isCredentialLike(value: String): Boolean =
        value.length >= 24 && value.count { it == '.' } == 2
}

// ---------------------------------------------------------------------------
// Provider value types (pure data; no File/Context/DAO/Activity in getter
// results). Providers do the bounded local reads.
// ---------------------------------------------------------------------------

internal data class McpAppInfo(
    val applicationId: String,
    val versionName: String,
    val versionCode: Long,
    val targetSdk: Int,
)

internal data class McpAuthState(
    val tokenRequired: Boolean,
    val tokenConfigured: Boolean,
) {
    val newControlAvailable: Boolean get() = tokenRequired && tokenConfigured
}

internal data class McpPackCounts(
    val installed: Int,
    val enabled: Int,
    val loaded: Int,
)

internal data class McpTaskItem(
    val kind: String,
    val id: String,
    val state: String,
)

internal data class McpTaskSnapshot(
    val tasks: List<McpTaskItem>,
    val limitations: List<String>,
)

internal data class McpSettingsSnapshot(
    val values: Map<String, Any?>,
    val credentialStoreConfigured: Boolean,
)

internal data class McpUpdateLastCheck(
    val atEpochMs: Long,
    val state: String,
    val versionName: String?,
    val versionCode: Long?,
    val code: String?,
)

internal data class McpUpdateState(
    val currentVersionName: String,
    val currentVersionCode: Long,
    val automaticCheckEnabled: Boolean,
    val lastCheck: McpUpdateLastCheck?,
    val selectorPolicy: String,
)

internal data class McpRawLogEntry(
    val atEpochMs: Long,
    val message: String,
    val errorType: String?,
    val stack: String?,
)

internal data class McpReadAloudState(
    val running: Boolean,
    val paused: Boolean,
    val bookUrl: String?,
    val chapterIndex: Int?,
    val chapterPosition: Int?,
    val engineKind: String,
    val limitations: List<String>,
)

internal data class McpPackRefView(
    val id: String,
    val revision: String,
    val epoch: String,
)

internal data class McpPackCommandView(
    val pack: McpPackRefView,
    val command: String,
    val effect: String,
    val enabled: Boolean,
    val requiredToolGrants: List<String>,
    val reason: String?,
)

internal data class McpPackCommands(
    val knownPackIds: Set<String>,
    val commands: List<McpPackCommandView>,
)

/**
 * Host-side read seam for pack diagnostics/network events. W2-A provides the
 * framework-level read-only snapshot interface; W3-A adapts the already
 * resolved manager onto this host seam. Returning null from the provider
 * means the manager is not resolved (never construct it for a query).
 */
internal interface McpPackEventFeed {
    /** Newest entries last, bounded by the manager ring (global 2000 / per-pack 500). */
    fun snapshot(packId: String?, limit: Int): List<DiagnosticEvent>

    fun exists(packId: String): Boolean
}

// ---------------------------------------------------------------------------
// Storage statistics (fixed roots, no symlink following, bounded scan)
// ---------------------------------------------------------------------------

/**
 * True only when [file] itself is a symbolic link.
 *
 * The parent is resolved canonically and the file name is appended, so
 * symlinked ancestors do not make every file look like a link. On Android the
 * app data directory lives under `/data/user/0` (a symlink to `/data/data`);
 * comparing `absoluteFile` with `canonicalFile` reported every file as a
 * symbolic link and rejected storage/crash roots. A real link at the path is
 * still detected because its canonical path resolves beyond the parent.
 */
internal fun isSymlinkFile(file: File): Boolean {
    return try {
        val parent = file.parentFile ?: return false
        val expected = File(parent.canonicalFile, file.name).path
        val canonical = file.canonicalFile.path
        if (File.separatorChar == '\\') {
            !expected.equals(canonical, ignoreCase = true)
        } else {
            expected != canonical
        }
    } catch (_: Throwable) {
        // Unresolvable paths are treated as unsafe rather than followed.
        true
    }
}

internal class McpStorageStats(
    private val rootsProvider: () -> Map<String, List<File>>,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() },
    private val isSymlink: (File) -> Boolean = ::isSymlinkFile,
    private val maxEntries: Int = 10_000,
    private val maxElapsedMs: Long = 2_000L,
) {

    fun read(): JsonObject {
        val capturedAt = wallClock()
        val deadlineNanos = monotonicClock() + maxElapsedMs * 1_000_000L
        val roots = try {
            rootsProvider()
        } catch (_: Throwable) {
            null
        }
        if (roots == null) {
            return buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", capturedAt)
                putJsonArray("roots") {
                    ROOT_KINDS.forEach { kind ->
                        add(incompleteRoot(kind, "roots-unavailable"))
                    }
                }
                putJsonObject("scan") {
                    put("maxEntries", maxEntries)
                    put("maxElapsedMs", maxElapsedMs)
                }
                putJsonArray("limitations") {
                    add(JsonPrimitive("固定存储根提供者不可用，未读取任何目录"))
                }
            }
        }
        var entries = 0
        var budgetExhausted = false
        val rootObjects = ArrayList<JsonObject>()
        for (kind in ROOT_KINDS) {
            if (budgetExhausted) {
                rootObjects.add(incompleteRoot(kind, "budget-exhausted"))
                continue
            }
            val paths = roots[kind].orEmpty()
            val scan = scanPaths(paths, entries, deadlineNanos, budgetExhausted)
            entries = scan.entries
            if (scan.reason == "budget-exhausted") budgetExhausted = true
            if (scan.complete) {
                rootObjects.add(
                    buildJsonObject {
                        put("kind", kind)
                        put("bytes", scan.bytes.toString())
                        put("fileCount", scan.fileCount)
                        put("complete", true)
                        put("reason", JsonNull)
                    },
                )
            } else {
                rootObjects.add(incompleteRoot(kind, scan.reason ?: "io-error"))
            }
        }
        return buildJsonObject {
            put("schemaVersion", 1)
            put("capturedAtEpochMs", capturedAt)
            putJsonArray("roots") { rootObjects.forEach { add(it) } }
            putJsonObject("scan") {
                put("maxEntries", maxEntries)
                put("maxElapsedMs", maxElapsedMs)
            }
            putJsonArray("limitations") {
                add(JsonPrimitive("仅统计固定应用私有根；不跟随符号链接，不读取文件内容"))
                add(JsonPrimitive("不存在的根按 0 字节/0 文件计，绝不创建目录"))
            }
        }
    }

    private data class PathScan(
        val complete: Boolean,
        val bytes: Long,
        val fileCount: Int,
        val entries: Int,
        val reason: String?,
    )

    private fun scanPaths(
        paths: List<File>,
        startEntries: Int,
        deadlineNanos: Long,
        startExhausted: Boolean,
    ): PathScan {
        var entries = startEntries
        var bytes = 0L
        var fileCount = 0
        if (startExhausted) return PathScan(false, 0L, 0, entries, "budget-exhausted")
        for (rootPath in paths) {
            if (monotonicClock() >= deadlineNanos) {
                return PathScan(false, 0L, 0, entries, "budget-exhausted")
            }
            if (isSymlink(rootPath)) {
                return PathScan(false, 0L, 0, entries, "symlink")
            }
            if (!rootPath.exists()) continue
            if (!rootPath.isDirectory) {
                return PathScan(false, 0L, 0, entries, "not-a-directory")
            }
            val stack = ArrayDeque<File>()
            stack.addLast(rootPath)
            while (stack.isNotEmpty()) {
                if (monotonicClock() >= deadlineNanos) {
                    return PathScan(false, 0L, 0, entries, "budget-exhausted")
                }
                val dir = stack.removeLast()
                val children = try {
                    dir.listFiles()
                } catch (_: Throwable) {
                    null
                }
                if (children == null) {
                    if (dir.exists()) {
                        return PathScan(false, 0L, 0, entries, "io-error")
                    }
                    continue
                }
                val sorted = children.sortedBy { it.name }
                for (child in sorted) {
                    if (entries >= maxEntries || monotonicClock() >= deadlineNanos) {
                        return PathScan(false, 0L, 0, entries, "budget-exhausted")
                    }
                    entries++
                    if (isSymlink(child)) {
                        return PathScan(false, 0L, 0, entries, "symlink")
                    }
                    if (child.isDirectory) {
                        stack.addLast(child)
                    } else if (child.isFile) {
                        val length = try {
                            child.length()
                        } catch (_: Throwable) {
                            return PathScan(false, 0L, 0, entries, "io-error")
                        }
                        bytes += length.coerceAtLeast(0L)
                        fileCount++
                    }
                }
            }
        }
        return PathScan(true, bytes, fileCount, entries, null)
    }

    private fun incompleteRoot(kind: String, reason: String): JsonObject = buildJsonObject {
        put("kind", kind)
        put("bytes", JsonNull)
        put("fileCount", JsonNull)
        put("complete", false)
        put("reason", reason)
    }

    private companion object {
        val ROOT_KINDS = listOf(
            "app_cache",
            "chapter_cache",
            "pack_data",
            "pack_kv",
            "pack_logs",
        )
    }
}

// ---------------------------------------------------------------------------
// Database statistics (Room schema tables only, read-only per-table COUNT)
// ---------------------------------------------------------------------------

internal sealed interface TableCountResult {
    data class Count(val value: Long) : TableCountResult
    data class Error(val errorCode: String) : TableCountResult
}

internal interface McpDatabaseProbe : Closeable {
    fun count(tableName: String): TableCountResult
}

internal fun quoteSqlIdentifier(name: String): String =
    "\"" + name.replace("\"", "\"\"") + "\""

internal object RoomSchemaTables {
    /**
     * Actual table names declared by the Room schema (entities of
     * `AppDatabase`, schema version 114). Views (such as `book_sources_part`),
     * `sqlite_*` and `room_master_table` are intentionally excluded.
     *
     * A JVM contract test compares this list with
     * `app/schemas/io.legado.app.data.AppDatabase/<version>.json`.
     */
    val TABLES: List<String> = listOf(
        "auto_task_rules",
        "book_groups",
        "book_memos",
        "book_source_check_states",
        "book_sources",
        "bookmarks",
        "books",
        "caches",
        "chapters",
        "cookies",
        "dictRules",
        "highlightRules",
        "highlights",
        "httpTTS",
        "keyboardAssists",
        "readRecord",
        "replace_rules",
        "rssArticles",
        "rssReadRecords",
        "rssSources",
        "rssStars",
        "ruleSubs",
        "searchBooks",
        "search_keywords",
        "servers",
        "txtTocRules",
    )
}

internal class McpDatabaseStats(
    private val probeFactory: () -> McpDatabaseProbe?,
    private val tables: List<String> = RoomSchemaTables.TABLES,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() },
    private val budgetNanos: Long = 2_000_000_000L,
) {

    fun read(limit: Int, offset: Int): JsonObject {
        val capturedAt = wallClock()
        val selected = tables.drop(offset).take(limit)
        val deadlineNanos = monotonicClock() + budgetNanos
        val probe = try {
            probeFactory()
        } catch (_: Throwable) {
            null
        }
        var timedOut = false
        val rows = try {
            buildJsonArray {
                for (name in selected) {
                    if (probe == null) {
                        add(tableRow(name, null, "DB_UNAVAILABLE"))
                        continue
                    }
                    if (timedOut || monotonicClock() >= deadlineNanos) {
                        timedOut = true
                        add(tableRow(name, null, "TIMEOUT"))
                        continue
                    }
                    val result = try {
                        probe.count(name)
                    } catch (_: Throwable) {
                        TableCountResult.Error("IO_FAILED")
                    }
                    if (monotonicClock() >= deadlineNanos) {
                        timedOut = true
                        add(tableRow(name, null, "TIMEOUT"))
                    } else {
                        when (result) {
                            is TableCountResult.Count ->
                                add(tableRow(name, result.value.toString(), null))

                            is TableCountResult.Error ->
                                add(tableRow(name, null, result.errorCode))
                        }
                    }
                }
            }
        } finally {
            runCatching { probe?.close() }
        }
        return buildJsonObject {
            put("schemaVersion", 1)
            put("capturedAtEpochMs", capturedAt)
            put("tables", rows)
            put("total", tables.size)
            put("limit", limit)
            put("offset", offset)
            put("consistency", "per-table-read")
        }
    }

    private fun tableRow(name: String, rowCount: String?, errorCode: String?): JsonObject =
        buildJsonObject {
            put("name", name)
            put("rowCount", rowCount?.let { JsonPrimitive(it) } ?: JsonNull)
            put("errorCode", errorCode?.let { JsonPrimitive(it) } ?: JsonNull)
        }
}

/**
 * Read-only SQLite probe. Opens the existing database file with
 * OPEN_READONLY only; it never creates the file, never runs migrations and
 * never executes WAL checkpoint/VACUUM statements.
 */
internal class AndroidSqliteTableProbe(private val dbFile: File) : McpDatabaseProbe {

    private var database: SQLiteDatabase? = null
    private var openFailed = false

    private fun open(): SQLiteDatabase? {
        database?.let { return it }
        if (openFailed) return null
        if (!dbFile.exists() || !dbFile.isFile) {
            openFailed = true
            return null
        }
        return try {
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY,
            ).also { database = it }
        } catch (_: Throwable) {
            openFailed = true
            null
        }
    }

    override fun count(tableName: String): TableCountResult {
        val db = open() ?: return TableCountResult.Error("DB_UNAVAILABLE")
        return try {
            db.rawQuery("SELECT COUNT(*) FROM ${quoteSqlIdentifier(tableName)}", null).use { cursor ->
                if (cursor.moveToFirst()) {
                    TableCountResult.Count(cursor.getLong(0))
                } else {
                    TableCountResult.Error("IO_FAILED")
                }
            }
        } catch (error: SQLiteException) {
            val message = error.message.orEmpty()
            if (message.contains("no such table", ignoreCase = true)) {
                TableCountResult.Error("NO_SUCH_TABLE")
            } else {
                TableCountResult.Error("IO_FAILED")
            }
        } catch (_: Throwable) {
            TableCountResult.Error("IO_FAILED")
        }
    }

    override fun close() {
        runCatching { database?.close() }
        database = null
    }
}

// ---------------------------------------------------------------------------
// Pack event projection (closed whitelist; details map never passes through)
// ---------------------------------------------------------------------------

internal data class McpNetworkSummary(
    val event: String,
    val httpSequence: String,
    val hop: Int,
    val transport: String,
    val proxyEndpoint: String?,
    val targetHost: String,
    val method: String,
    val outcome: String,
    val status: Int?,
    val elapsedMs: Long?,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("event", event)
        put("httpSequence", httpSequence)
        put("hop", hop)
        put("transport", transport)
        put("proxyEndpoint", proxyEndpoint?.let { JsonPrimitive(it) } ?: JsonNull)
        put("targetHost", targetHost)
        put("method", method)
        put("outcome", outcome)
        put("status", status?.let { JsonPrimitive(it) } ?: JsonNull)
        put("elapsedMs", elapsedMs?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

internal data class McpPackEventData(
    val atEpochMs: Long,
    val pack: McpPackRefView?,
    val requestId: String?,
    val kind: String,
    val code: String?,
    val level: String,
    val message: String,
    val path: String?,
    val network: McpNetworkSummary?,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("atEpochMs", atEpochMs)
        put(
            "pack",
            pack?.let { ref ->
                buildJsonObject {
                    put("id", ref.id)
                    put("revision", ref.revision)
                    put("epoch", ref.epoch)
                }
            } ?: JsonNull,
        )
        put("requestId", requestId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("kind", kind)
        put("code", code?.let { JsonPrimitive(it) } ?: JsonNull)
        put("level", level)
        put("message", message)
        put("path", path?.let { JsonPrimitive(it) } ?: JsonNull)
        put("network", network?.toJson() ?: JsonNull)
    }
}

internal object McpPackEventProjector {

    private val NETWORK_EVENTS = setOf(
        "http.transport.selected",
        "http.completed",
        "http.failed",
        "http.denied",
    )
    private val DECIMAL = Regex("^(0|[1-9][0-9]*)$")
    private val MESSAGE_BYTES = 4096
    private val PATH_BYTES = 256

    fun project(event: DiagnosticEvent): McpPackEventData {
        val network = projectNetwork(event.message, event.details)
        val kind = if (network != null) "network" else "diagnostic"
        val (message, _) = McpDiagnosticRedaction.redactAndTruncate(event.message, MESSAGE_BYTES)
        val (path, _) = event.path?.let {
            McpDiagnosticRedaction.redactAndTruncate(it, PATH_BYTES)
        } ?: (null to false)
        val requestId = event.requestId?.let {
            McpDiagnosticRedaction.redactAndTruncate(it, 128).first
        }?.takeIf { it.isNotEmpty() }
        val code = event.code?.wire?.take(64)
        val level = when (event.level) {
            PackLogLevel.DEBUG -> "INFO"
            PackLogLevel.INFO -> "INFO"
            PackLogLevel.WARN -> "WARN"
            PackLogLevel.ERROR -> "ERROR"
        }
        return McpPackEventData(
            atEpochMs = event.timestampEpochMs,
            pack = projectRef(event.packRef),
            requestId = requestId,
            kind = kind,
            code = code,
            level = level,
            message = message.ifBlank { code ?: "pack event" },
            path = path?.takeIf { it.isNotEmpty() },
            network = network,
        )
    }

    private fun projectRef(ref: PackRef?): McpPackRefView? {
        if (ref == null) return null
        val id = PackId.parse(ref.id.value) ?: return null
        val revision = RevisionId.parse(ref.revision.value) ?: return null
        if (ref.epoch < 0L) return null
        return McpPackRefView(
            id = id.value,
            revision = revision.value,
            epoch = ref.epoch.toString(),
        )
    }

    /**
     * Whitelist projection of the pack HTTP event stored as a diagnostic
     * message + string details. All other details keys (including any raw
     * URL/header/cookie or arbitrary extras) are dropped.
     */
    fun projectNetwork(message: String, details: Map<String, String>): McpNetworkSummary? {
        if (message !in NETWORK_EVENTS) return null
        val sequence = details["httpSequence"] ?: return null
        if (!DECIMAL.matches(sequence)) return null
        val hop = details["hop"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val transport = details["transport"] ?: return null
        if (transport != "direct" && transport != "proxy") return null
        val targetHost = McpDiagnosticRedaction.sanitizeHost(details["targetHost"]) ?: return null
        val method = sanitizeShort(details["method"], 16) ?: return null
        val outcome = sanitizeShort(details["outcome"], 64) ?: return null
        val proxyEndpoint = if (transport == "proxy") {
            sanitizeProxyEndpoint(details["proxyEndpoint"])
        } else {
            null
        }
        val status = details["status"]?.toIntOrNull()
        val elapsedMs = details["elapsedMs"]?.toLongOrNull()?.takeIf { it >= 0L }
        return McpNetworkSummary(
            event = message,
            httpSequence = sequence,
            hop = hop,
            transport = transport,
            proxyEndpoint = proxyEndpoint,
            targetHost = targetHost,
            method = method,
            outcome = outcome,
            status = status,
            elapsedMs = elapsedMs,
        )
    }

    private fun sanitizeShort(raw: String?, maxBytes: Int): String? {
        if (raw.isNullOrBlank()) return null
        val (value, _) = McpDiagnosticRedaction.redactAndTruncate(raw.trim(), maxBytes)
        return value.takeIf { it.isNotEmpty() }
    }

    private fun sanitizeProxyEndpoint(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "socks" && scheme != "socks5") {
            return null
        }
        val rest = trimmed.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .trim()
            .filter { it.code in 0x21..0x7e }
        if (authority.isEmpty()) return null
        return "$scheme://${authority.take(253)}"
    }
}

// ---------------------------------------------------------------------------
// Diagnostics source
// ---------------------------------------------------------------------------

/**
 * Read-only local diagnostics adapter.
 *
 * All public getters return pure JSON values (no File/Context/DAO/Activity).
 * Default providers read existing local process/disk state only: they never
 * start services, package workers, compilation, network, recovery flows or
 * package manager construction, and they never write files or preferences.
 * Unknown values are reported as null + limitation rather than zero.
 */
internal class McpDiagnosticsSource(
    private val processEpoch: String = McpProcessEpoch.current,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val appInfoProvider: () -> McpAppInfo = { AndroidMcpDiagnosticsDefaults.appInfo() },
    private val lifecycleProvider: () -> LifecycleSnapshot = { AndroidMcpDiagnosticsDefaults.lifecycle() },
    private val taskProvider: () -> McpTaskSnapshot = { AndroidMcpDiagnosticsDefaults.tasks() },
    private val packCountsProvider: () -> McpPackCounts? = { AndroidMcpDiagnosticsDefaults.packCounts() },
    private val authProvider: () -> McpAuthState = { AndroidMcpDiagnosticsDefaults.auth() },
    private val databaseStats: () -> McpDatabaseStats = { AndroidMcpDiagnosticsDefaults.databaseStats() },
    private val storageStatsProvider: () -> McpStorageStats = { AndroidMcpDiagnosticsDefaults.storageStats() },
    private val settingsProvider: () -> McpSettingsSnapshot = { AndroidMcpDiagnosticsDefaults.settings() },
    private val updateProvider: () -> McpUpdateState = { AndroidMcpDiagnosticsDefaults.update() },
    private val appLogsProvider: (Int) -> List<McpRawLogEntry> = { limit ->
        AndroidMcpDiagnosticsDefaults.appLogs(limit)
    },
    internal val crashReader: McpCrashReader = McpCrashReader(),
    private val packEventFeedProvider: () -> McpPackEventFeed? = { AndroidMcpDiagnosticsDefaults.packEventFeed() },
    private val readAloudProvider: () -> McpReadAloudState = { AndroidMcpDiagnosticsDefaults.readAloud() },
    private val legacyWriteEnabledProvider: (String) -> Boolean = { false },
    private val packCommandsProvider: () -> McpPackCommands? = { AndroidMcpDiagnosticsDefaults.packCommands() },
    private val recordingEnabledProvider: () -> Boolean = { AndroidMcpDiagnosticsDefaults.recordingEnabled() },
) {

    fun appState(): McpResult<JsonObject> {
        val info = try {
            appInfoProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "应用信息不可用",
                "app-info-unavailable",
            )
        }
        val lifecycle = try {
            lifecycleProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "生命周期快照不可用",
                "lifecycle-unavailable",
            )
        }
        val auth = try {
            authProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "认证状态不可用",
                "auth-state-unavailable",
            )
        }
        val taskSnapshot = try {
            taskProvider()
        } catch (_: Throwable) {
            McpTaskSnapshot(emptyList(), listOf("任务快照不可用"))
        }
        val counts = try {
            packCountsProvider()
        } catch (_: Throwable) {
            null
        }
        val limitations = mutableListOf<String>()
        val activities = lifecycle.activities.take(MAX_ACTIVITIES)
        if (lifecycle.activitiesTruncated || lifecycle.activities.size > MAX_ACTIVITIES) {
            limitations += "activities truncated to $MAX_ACTIVITIES"
        }
        val services = lifecycle.services.take(MAX_SERVICES)
        if (lifecycle.servicesTruncated || lifecycle.services.size > MAX_SERVICES) {
            limitations += "services truncated to $MAX_SERVICES"
        }
        val tasks = taskSnapshot.tasks.take(MAX_TASKS)
        if (taskSnapshot.tasks.size > MAX_TASKS) {
            limitations += "tasks truncated to $MAX_TASKS"
        }
        limitations += taskSnapshot.limitations
        if (counts == null) {
            limitations += "packs: 包管理器未解析或只读计数源不可用；" +
                "installedCount/enabledCount/loadedCount 为 null（不构造管理器）"
        }
        val appJson = buildJsonObject {
            put("applicationId", McpDiagnosticRedaction.redactAndTruncate(info.applicationId, 256).first)
            put("versionName", McpDiagnosticRedaction.redactAndTruncate(info.versionName, 128).first)
            put("versionCode", info.versionCode)
            put("targetSdk", info.targetSdk)
        }
        val lifecycleJson = buildJsonObject {
            put("foreground", lifecycle.foreground)
            put("topActivity", lifecycle.topActivity?.let {
                JsonPrimitive(McpDiagnosticRedaction.redactAndTruncate(it, 256).first)
            } ?: JsonNull)
            putJsonArray("activities") {
                activities.forEach { item ->
                    val state = normalizeActivityState(item.state)
                    if (state != null) {
                        add(
                            buildJsonObject {
                                put("name", McpDiagnosticRedaction.redactAndTruncate(item.name, 256).first)
                                put("state", state)
                            },
                        )
                    }
                }
            }
            putJsonArray("services") {
                services.forEach { item ->
                    add(
                        buildJsonObject {
                            put("name", McpDiagnosticRedaction.redactAndTruncate(item.name, 256).first)
                            put("running", item.running)
                        },
                    )
                }
            }
            putJsonArray("tasks") {
                tasks.forEach { task ->
                    val kind = task.kind.takeIf { it in TASK_KINDS }
                    val state = task.state.takeIf { it in TASK_STATES }
                    if (kind != null && state != null) {
                        add(
                            buildJsonObject {
                                put("kind", kind)
                                put("id", McpDiagnosticRedaction.redactAndTruncate(task.id, 128).first)
                                put("state", state)
                            },
                        )
                    }
                }
            }
        }
        val packsJson = buildJsonObject {
            put("installedCount", counts?.installed?.let { JsonPrimitive(it) } ?: JsonNull)
            put("enabledCount", counts?.enabled?.let { JsonPrimitive(it) } ?: JsonNull)
            put("loadedCount", counts?.loaded?.let { JsonPrimitive(it) } ?: JsonNull)
        }
        val authJson = buildJsonObject {
            put("tokenRequired", auth.tokenRequired)
            put("tokenConfigured", auth.tokenConfigured)
            put("newControlAvailable", auth.newControlAvailable)
        }
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                put("processEpoch", processEpoch)
                put("app", appJson)
                put("lifecycle", lifecycleJson)
                put("packs", packsJson)
                put("auth", authJson)
                putJsonArray("limitations") {
                    limitations.forEach { add(JsonPrimitive(it)) }
                }
            },
        )
    }

    fun databaseStats(limit: Int, offset: Int): McpResult<JsonObject> {
        return try {
            mcpOk(databaseStats().read(limit, offset))
        } catch (_: Throwable) {
            mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "数据库统计不可用",
                "database-stats-unavailable",
            )
        }
    }

    fun storageStats(): McpResult<JsonObject> {
        return try {
            mcpOk(storageStatsProvider().read())
        } catch (_: Throwable) {
            mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "存储统计不可用",
                "storage-stats-unavailable",
            )
        }
    }

    fun appSettings(limit: Int, offset: Int): McpResult<JsonObject> {
        val snapshot = try {
            settingsProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "设置快照不可用",
                "settings-unavailable",
            )
        }
        val projected = McpSettingsCatalog.project(
            values = snapshot.values,
            credentialStoreConfigured = snapshot.credentialStoreConfigured,
        )
        val page = projected.drop(offset).take(limit)
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                put("total", projected.size)
                put("limit", limit)
                put("offset", offset)
                putJsonArray("settings") {
                    page.forEach { add(it.toJson()) }
                }
            },
        )
    }

    fun updateState(): McpResult<JsonObject> {
        val update = try {
            updateProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "更新状态不可用",
                "update-state-unavailable",
            )
        }
        val limitations = mutableListOf(
            "仅读取本进程已完成的更新检查缓存，不触网；重启后为空",
        )
        val last = update.lastCheck
        if (last == null) {
            limitations += "本进程尚未完成更新检查"
        }
        val selectorPolicy = McpDiagnosticRedaction.redactAndTruncate(update.selectorPolicy, 128).first
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                putJsonObject("current") {
                    put("versionName", McpDiagnosticRedaction.redactAndTruncate(update.currentVersionName, 128).first)
                    put("versionCode", update.currentVersionCode)
                }
                put("channel", "fork-stable")
                put("repository", "Ryfferty/legado")
                put("automaticCheckEnabled", update.automaticCheckEnabled)
                put(
                    "lastCheck",
                    last?.let {
                        buildJsonObject {
                            put("atEpochMs", it.atEpochMs)
                            put("state", normalizeUpdateState(it.state))
                            put(
                                "versionName",
                                it.versionName?.let { value ->
                                    JsonPrimitive(McpDiagnosticRedaction.redactAndTruncate(value, 128).first)
                                } ?: JsonNull,
                            )
                            put("versionCode", it.versionCode?.let { value -> JsonPrimitive(value) } ?: JsonNull)
                            put(
                                "code",
                                it.code?.let { value ->
                                    JsonPrimitive(McpDiagnosticRedaction.redactAndTruncate(value, 64).first)
                                } ?: JsonNull,
                            )
                        }
                    } ?: JsonNull,
                )
                put("selectorPolicy", selectorPolicy)
                putJsonArray("limitations") {
                    limitations.forEach { add(JsonPrimitive(it)) }
                }
            },
        )
    }

    fun appLogs(limit: Int): McpResult<JsonObject> {
        val rawEntries = try {
            appLogsProvider(limit)
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "应用日志不可用",
                "app-logs-unavailable",
            )
        }
        val entryObjects = ArrayList<JsonObject>()
        var totalBytes = 0L
        var topLevelTruncated = false
        for (raw in rawEntries.take(limit)) {
            val rawMessageTooLong = raw.message.length > McpDiagnosticRedaction.MAX_RAW_TEXT_CHARS
            val redactedMessage = McpDiagnosticRedaction.redactText(raw.message)
            val (message, messageCut) = McpDiagnosticRedaction.truncateUtf8(
                redactedMessage,
                LOG_FIELD_BYTES,
            )
            val errorType = raw.errorType?.let { type ->
                McpDiagnosticRedaction.redactAndTruncate(type, ERROR_TYPE_BYTES).first
                    .takeIf { it.isNotEmpty() }
            }
            val rawStack = raw.stack
            val stack: String?
            var stackCut = false
            if (rawStack != null) {
                val rawStackTooLong = rawStack.length > McpDiagnosticRedaction.MAX_RAW_TEXT_CHARS
                val redactedStack = McpDiagnosticRedaction.redactText(rawStack)
                val cut = McpDiagnosticRedaction.truncateUtf8(redactedStack, LOG_FIELD_BYTES)
                stack = cut.first
                stackCut = cut.second || rawStackTooLong
            } else {
                stack = null
            }
            val entryTruncated = messageCut || stackCut || rawMessageTooLong
            val entryBytes = McpDiagnosticRedaction.utf8Size(message) +
                McpDiagnosticRedaction.utf8Size(stack ?: "") +
                McpDiagnosticRedaction.utf8Size(errorType ?: "")
            if (totalBytes + entryBytes > APP_LOGS_TOTAL_BYTES) {
                topLevelTruncated = true
                break
            }
            totalBytes += entryBytes
            entryObjects.add(
                buildJsonObject {
                    put("atEpochMs", raw.atEpochMs)
                    put("message", message)
                    put("errorType", errorType?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("stack", stack?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("truncated", entryTruncated)
                },
            )
            if (entryTruncated) topLevelTruncated = true
        }
        val truncated = topLevelTruncated
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                put("retention", "process-memory")
                putJsonArray("entries") { entryObjects.forEach { add(it) } }
                put("truncated", truncated)
            },
        )
    }

    fun crashLogs(id: String?, limit: Int): McpResult<JsonObject> {
        if (id == null) {
            val listed = try {
                crashReader.list(limit)
            } catch (_: Throwable) {
                return mcpFailure(
                    McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                    "崩溃日志读取失败",
                    "crash-read-failed",
                )
            }
            return mcpOk(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("capturedAtEpochMs", wallClock())
                    put("retention", "existing-local-crash-files")
                    putJsonArray("reports") {
                        listed.reports.forEach { report -> add(crashReportJson(report, includeContent = false)) }
                    }
                    putJsonArray("limitations") {
                        listed.limitations.forEach { add(JsonPrimitive(it)) }
                    }
                },
            )
        }
        return when (val outcome = crashReader.read(id)) {
            is CrashSingleResult.Found -> mcpOk(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("capturedAtEpochMs", wallClock())
                    put("retention", "existing-local-crash-files")
                    putJsonArray("reports") {
                        add(crashReportJson(outcome.report, includeContent = true))
                    }
                    putJsonArray("limitations") {
                        outcome.limitations.forEach { add(JsonPrimitive(it)) }
                    }
                },
            )

            is CrashSingleResult.InvalidId -> mcpFailure(
                McpDiagnosticCodes.INVALID_REQUEST,
                outcome.reason,
                "invalid-crash-id",
            )

            is CrashSingleResult.SymlinkRejected -> mcpFailure(
                McpDiagnosticCodes.INVALID_REQUEST,
                outcome.reason,
                "symlink-rejected",
            )

            is CrashSingleResult.NotFound -> mcpFailure(
                McpDiagnosticCodes.NOT_FOUND,
                outcome.reason,
                "crash-not-found",
            )
        }
    }

    private fun crashReportJson(report: CrashReportValue, includeContent: Boolean): JsonObject =
        buildJsonObject {
            put("id", report.id)
            put("atEpochMs", report.atEpochMs?.let { JsonPrimitive(it) } ?: JsonNull)
            put("summary", report.summary)
            put(
                "content",
                if (includeContent) {
                    report.content?.let { JsonPrimitive(it) } ?: JsonNull
                } else {
                    JsonNull
                },
            )
            put("truncated", report.truncated)
        }

    fun packEvents(id: String?, kind: String, limit: Int): McpResult<JsonObject> {
        val feed = try {
            packEventFeedProvider()
        } catch (_: Throwable) {
            null
        } ?: return mcpFailure(
            McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
            "扩展包事件读取源不可用",
            "pack-event-reader-unavailable",
            "包管理器尚未解析或只读事件源未接入；本工具不会为查询初始化包管理器",
        )
        if (id != null) {
            val exists = try {
                feed.exists(id)
            } catch (_: Throwable) {
                return mcpFailure(
                    McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                    "扩展包事件读取源不可用",
                    "pack-event-reader-failed",
                )
            }
            if (!exists) {
                return mcpFailure(
                    McpDiagnosticCodes.PACK_NOT_FOUND,
                    "未找到扩展包：$id",
                    "pack-not-found",
                )
            }
        }
        val requestLimit = if (kind == "all") limit else PACK_EVENT_FILTER_SCAN_LIMIT
        val rawEvents = try {
            feed.snapshot(id, requestLimit)
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "扩展包事件快照不可用",
                "pack-event-snapshot-failed",
            )
        }
        val projected = rawEvents
            .map { McpPackEventProjector.project(it) }
            .filter { event ->
                (id == null || event.pack?.id == id) &&
                    (kind == "all" || event.kind == kind)
            }
            .takeLast(limit)
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                put("retention", "process-memory")
                putJsonArray("events") {
                    projected.forEach { add(it.toJson()) }
                }
                putJsonArray("limitations") {
                    add(JsonPrimitive("事件仅保存在当前进程内存环中；重启后无历史"))
                    add(JsonPrimitive("网络事件仅白名单字段投影，不含 URL query/body/header 或 details"))
                }
            },
        )
    }

    fun readAloudState(): McpResult<JsonObject> {
        val state = try {
            readAloudProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "朗读状态不可用",
                "read-aloud-unavailable",
            )
        }
        val kind = state.engineKind.takeIf { it in ENGINE_KINDS } ?: "unknown"
        val bookUrl = state.bookUrl?.let {
            McpDiagnosticRedaction.sanitizeUrlKeepPath(it)
        }?.takeIf { it.isNotEmpty() }
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("capturedAtEpochMs", wallClock())
                put("running", state.running)
                put("paused", state.paused)
                put("bookUrl", bookUrl?.let { JsonPrimitive(it) } ?: JsonNull)
                put("chapterIndex", state.chapterIndex?.let { JsonPrimitive(it) } ?: JsonNull)
                put("chapterPosition", state.chapterPosition?.let { JsonPrimitive(it) } ?: JsonNull)
                put("engineKind", kind)
                putJsonArray("limitations") {
                    state.limitations.forEach { add(JsonPrimitive(it)) }
                }
            },
        )
    }

    fun mcpPermissions(id: String?): McpResult<JsonObject> {
        val auth = try {
            authProvider()
        } catch (_: Throwable) {
            return mcpFailure(
                McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
                "认证状态不可用",
                "auth-state-unavailable",
            )
        }
        val commands = try {
            packCommandsProvider()
        } catch (_: Throwable) {
            null
        } ?: return mcpFailure(
            McpDiagnosticCodes.DIAGNOSTICS_UNAVAILABLE,
            "扩展包命令权限数据源不可用",
            "pack-commands-unavailable",
            "包管理器尚未解析或命令授权查询源未接入；本工具不会为查询初始化包管理器",
        )
        if (id != null && id !in commands.knownPackIds) {
            return mcpFailure(
                McpDiagnosticCodes.PACK_NOT_FOUND,
                "未找到扩展包：$id",
                "pack-not-found",
            )
        }
        val selected = commands.commands.filter { id == null || it.pack.id == id }
        return mcpOk(
            buildJsonObject {
                put("schemaVersion", 1)
                put("tokenRequired", auth.tokenRequired)
                put("tokenConfigured", auth.tokenConfigured)
                put("newControlAvailable", auth.newControlAvailable)
                putJsonArray("legacyWrites") {
                    LEGACY_WRITE_TOOLS.forEach { tool ->
                        val enabled = try {
                            legacyWriteEnabledProvider(tool)
                        } catch (_: Throwable) {
                            false
                        }
                        add(
                            buildJsonObject {
                                put("tool", tool)
                                put("enabled", enabled)
                            },
                        )
                    }
                }
                putJsonArray("packCommands") {
                    selected.forEach { command ->
                        val pack = command.pack
                        if (PackId.parse(pack.id) == null ||
                            RevisionId.parse(pack.revision) == null ||
                            !DECIMAL_REGEX.matches(pack.epoch)
                        ) {
                            return@forEach
                        }
                        add(
                            buildJsonObject {
                                putJsonObject("pack") {
                                    put("id", pack.id)
                                    put("revision", pack.revision)
                                    put("epoch", pack.epoch)
                                }
                                put(
                                    "command",
                                    McpDiagnosticRedaction.redactAndTruncate(command.command, 64).first,
                                )
                                put(
                                    "effect",
                                    if (command.effect == "write" || command.effect == "unknown") {
                                        command.effect
                                    } else {
                                        "unknown"
                                    },
                                )
                                put("enabled", command.enabled)
                                putJsonArray("requiredToolGrants") {
                                    command.requiredToolGrants.forEach { grant ->
                                        add(
                                            JsonPrimitive(
                                                McpDiagnosticRedaction.redactAndTruncate(grant, 256).first,
                                            ),
                                        )
                                    }
                                }
                                put(
                                    "reason",
                                    command.reason?.let { reason ->
                                        JsonPrimitive(McpDiagnosticRedaction.redactAndTruncate(reason, 256).first)
                                    } ?: JsonNull,
                                )
                            },
                        )
                    }
                }
                put("guidance", PERMISSIONS_GUIDANCE)
            },
        )
    }

    /**
     * Observation coverage. WebView, the standalone import/downloader and
     * native sockets are explicitly not covered; source HTTP is only
     * partially observable through the global OkHttp log ring.
     */
    fun coverage(): JsonObject = buildJsonObject {
        putJsonObject("globalOkHttp") {
            put("available", true)
            put(
                "recording",
                try {
                    recordingEnabledProvider()
                } catch (_: Throwable) {
                    false
                },
            )
        }
        putJsonObject("packHttp") {
            val available = try {
                packEventFeedProvider() != null
            } catch (_: Throwable) {
                false
            }
            put("available", available)
            put("scope", "framework-mediated")
        }
        putJsonObject("sourceHttp") {
            put("status", "partially-observable")
            put(
                "reason",
                "书源网络仅在全局 OkHttp 日志记录开启时部分可观察；不覆盖 WebView、独立下载器与原生 socket",
            )
        }
        put("webView", "not-covered")
        put("importDownloader", "not-covered")
        put("nativeSockets", "not-covered")
        put("crashDelivery", "best-effort-process-local")
    }

    /**
     * Returns whether [packId] is known to the resolved pack event source;
     * null means the source is unavailable (manager not resolved). Never
     * constructs the manager.
     */
    fun packExists(packId: String): Boolean? {
        val feed = try {
            packEventFeedProvider()
        } catch (_: Throwable) {
            return null
        } ?: return null
        return try {
            feed.exists(packId)
        } catch (_: Throwable) {
            null
        }
    }

    /** Bounded list of existing crash reports for first-subscribe replay. */
    fun crashReplayItems(limit: Int = 20): List<CrashReplayItem> {
        val listed = try {
            crashReader.list(limit)
        } catch (_: Throwable) {
            return emptyList()
        }
        return listed.reports.map { report ->
            CrashReplayItem(
                id = report.id,
                atEpochMs = report.atEpochMs,
                summary = report.summary,
                truncated = report.truncated,
            )
        }
    }

    private fun normalizeActivityState(raw: String): String? =
        raw.takeIf { it in ACTIVITY_STATES }

    private fun normalizeUpdateState(raw: String): String =
        if (raw == "available" || raw == "latest" || raw == "failed") raw else "failed"

    private companion object {
        const val MAX_ACTIVITIES = 128
        const val MAX_SERVICES = 64
        const val MAX_TASKS = 128
        const val LOG_FIELD_BYTES = 8 * 1024
        const val ERROR_TYPE_BYTES = 256
        const val APP_LOGS_TOTAL_BYTES = 256 * 1024
        const val PACK_EVENT_FILTER_SCAN_LIMIT = 2000
        val DECIMAL_REGEX = Regex("^(0|[1-9][0-9]*)$")

        val ACTIVITY_STATES = setOf("created", "started", "resumed", "paused", "stopped")
        val TASK_KINDS = setOf("debug", "source_check", "pack_call", "download")
        val TASK_STATES = setOf("running", "queued", "cancelling")
        val ENGINE_KINDS = setOf("system", "http", "pack", "unknown")
        val LEGACY_WRITE_TOOLS = listOf(
            "save_source",
            "delete_sources",
            "set_cookie",
            "clear_cookies",
        )
        const val PERMISSIONS_GUIDANCE =
            "只读权限视图：四件内置数据写工具由宿主开关控制，包命令授权按包声明与宿主授权分别判定；" +
                "控制/执行类工具还受全局令牌保护与请求级认证证明约束。"
    }
}

/** Android production defaults. Each function is only invoked when a getter runs. */
internal object AndroidMcpDiagnosticsDefaults {

    fun appInfo(): McpAppInfo {
        val info = AppConst.appInfo
        return McpAppInfo(
            applicationId = appCtx.packageName,
            versionName = info.versionName,
            versionCode = info.versionCode,
            targetSdk = appCtx.applicationInfo.targetSdkVersion,
        )
    }

    fun lifecycle(): LifecycleSnapshot = LifecycleHelp.snapshot()

    fun tasks(): McpTaskSnapshot {
        val tasks = ArrayList<McpTaskItem>()
        runCatching { Debug.currentCheckSession() }.getOrNull()?.let { session ->
            tasks.add(McpTaskItem("source_check", session.toString(), "running"))
        }
        return McpTaskSnapshot(
            tasks = tasks,
            limitations = listOf(
                "tasks 仅列本进程已登记任务；debug/pack_call/download 任务源未接入时不列出",
            ),
        )
    }

    fun packCounts(): McpPackCounts? = null

    fun auth(): McpAuthState {
        val tokenRequired = runCatching { AppConfig.jsSourceApiTokenRequired }.getOrDefault(true)
        val token = runCatching { AppConfig.jsSourceApiToken }.getOrNull()
        return McpAuthState(
            tokenRequired = tokenRequired,
            tokenConfigured = !token.isNullOrBlank(),
        )
    }

    fun databaseStats(): McpDatabaseStats {
        val dbFile = appCtx.getDatabasePath(AppDatabase.DATABASE_NAME)
        return McpDatabaseStats(probeFactory = { AndroidSqliteTableProbe(dbFile) })
    }

    fun storageStats(): McpStorageStats = McpStorageStats(rootsProvider = { storageRoots() })

    fun storageRoots(): Map<String, List<File>> {
        val packsRoot = File(appCtx.filesDir, PackStorageLayout.PACKS_DIR_NAME)
        fun packSubDirs(name: String): List<File> {
            val dirs = try {
                packsRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
                    ?.toList()
                    .orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            return dirs.map { File(it, name) }
        }
        return mapOf(
            "app_cache" to listOf(appCtx.cacheDir),
            "chapter_cache" to listOf(
                File(appCtx.getExternalFilesDir(null) ?: appCtx.filesDir, "book_cache"),
            ),
            "pack_data" to packSubDirs("data"),
            "pack_kv" to packSubDirs("kv"),
            "pack_logs" to packSubDirs("logs"),
        )
    }

    fun settings(): McpSettingsSnapshot {
        val values = LinkedHashMap<String, Any?>()
        try {
            appCtx.defaultSharedPreferences.all.forEach { (key, value) ->
                values[key] = value
            }
        } catch (_: Throwable) {
            // Empty snapshot rather than invented values.
        }
        val token = runCatching { AppConfig.jsSourceApiToken }.getOrNull()
        return McpSettingsSnapshot(
            values = values,
            credentialStoreConfigured = !token.isNullOrBlank(),
        )
    }

    fun update(): McpUpdateState {
        val info = AppConst.appInfo
        val cache = AppUpdateChecker.lastCheck()
        return McpUpdateState(
            currentVersionName = info.versionName,
            currentVersionCode = info.versionCode,
            // Same persisted property `set_app_setting(autoUpdateVariant)` reads/writes.
            automaticCheckEnabled = runCatching { AppConfig.autoUpdateVariant }.getOrDefault(false),
            lastCheck = cache?.let {
                McpUpdateLastCheck(
                    atEpochMs = it.atEpochMs,
                    state = it.state.wireValue,
                    versionName = it.versionName,
                    versionCode = it.versionCode,
                    code = it.code,
                )
            },
            selectorPolicy = AppUpdateChecker.selectorPolicy(),
        )
    }

    fun appLogs(limit: Int): List<McpRawLogEntry> {
        return AppLog.logs.take(limit).map { entry ->
            McpRawLogEntry(
                atEpochMs = entry.first,
                message = entry.second,
                errorType = entry.third?.javaClass?.name,
                stack = entry.third?.stackTraceToString(),
            )
        }
    }

    fun readAloud(): McpReadAloudState {
        val running = BaseReadAloudService.isRun
        val paused = BaseReadAloudService.pause
        val progress = runCatching { BaseReadAloudService.currentParagraphProgress() }.getOrNull()
        val bookUrl = if (running) {
            progress?.bookUrl ?: ReadBook.book?.bookUrl
        } else {
            null
        }
        val chapterIndex = if (running) {
            progress?.chapterIndex ?: BaseReadAloudService.readAloudChapterIndex.takeIf { it >= 0 }
        } else {
            null
        }
        val chapterPosition = if (running) {
            progress?.chapterPosition ?: BaseReadAloudService.readAloudChapterStart.takeIf { it >= 0 }
        } else {
            null
        }
        val engineRaw = runCatching {
            ReadBook.book?.getTtsEngine() ?: AppConfig.ttsEngine
        }.getOrNull()
        val limitations = if (running) {
            emptyList()
        } else {
            listOf("朗读服务未运行；仅返回当前配置的引擎类型，不返回书/章节位置")
        }
        return McpReadAloudState(
            running = running,
            paused = paused,
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            chapterPosition = chapterPosition,
            engineKind = classifyReadAloudEngine(engineRaw),
            limitations = limitations,
        )
    }

    fun packEventFeed(): McpPackEventFeed? = null

    fun packCommands(): McpPackCommands? = null

    fun recordingEnabled(): Boolean = runCatching { AppConfig.recordHttpLog }.getOrDefault(false)

    fun crashDir(): File? = try {
        appCtx.externalCacheDir?.let { File(it, "crash") }
    } catch (_: Throwable) {
        null
    }
}

/**
 * Classifies the persisted TTS selection without touching the database or
 * starting any service (never calls ReadAloud.getEngineName or httpTTSDao).
 */
internal fun classifyReadAloudEngine(raw: String?): String {
    if (raw.isNullOrBlank()) return "system"
    if (isPackReadAloudEngine(raw) || raw.startsWith(PACK_TTS_SELECTION_PREFIX)) {
        return "pack"
    }
    if (raw.trim().toLongOrNull() != null) return "http"
    val stored = runCatching { GSON.fromJsonObject<SelectItem<String>>(raw).getOrNull() }.getOrNull()
        ?: return "unknown"
    val value = stored.value
    if (value.isBlank()) return "system"
    if (isPackReadAloudEngine(value) || value.startsWith(PACK_TTS_SELECTION_PREFIX)) {
        return "pack"
    }
    if (value.trim().toLongOrNull() != null) return "http"
    return "system"
}
