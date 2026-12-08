package io.legado.pack.diagnostics

import io.legado.pack.api.JsonValue
import io.legado.pack.storage.PackJsonText

/**
 * Public, diagnostics-only redaction rules used by the batch 6 crash/log
 * export (contract C3). It extends the internal [Redaction] rules with the
 * closed C3 categories:
 *
 * * header / Bearer / Basic / secret-assignment text (delegated to
 *   [Redaction.redactText]);
 * * PEM blocks are removed as a whole;
 * * URLs keep only scheme + host (userinfo, path, query and fragment are
 *   dropped);
 * * nested JSON keys whose name contains secret/token/key/password/
 *   credential/cookie are omitted together with their value, including JSON
 *   documents encoded inside string values, up to a bounded decoding depth;
 * * unknown or unparsable JSON content is omitted conservatively;
 * * free-text fields are capped at [MAX_FIELD_BYTES] UTF-8 bytes without
 *   splitting a multi-byte code point.
 *
 * This is not a universal secret detector. "Package keys/tokens/cookies never
 * enter the file" is backed by the closed field whitelist plus conservative
 * omission, not by the regexes alone.
 */
object PackDiagnosticsRedaction {

    /** C3 per-field truncation limit, in UTF-8 bytes. */
    const val MAX_FIELD_BYTES: Int = 4 * 1024

    private val PEM_BLOCK = Regex("-----BEGIN[^-\\r\\n]*-----[\\s\\S]*?-----END[^-\\r\\n]*-----")
    private val URL = Regex("(?i)\\bhttps?://[^\\s\"'<>()\\[\\]]+")

    private val SENSITIVE_KEY_PARTS = listOf(
        "secret",
        "token",
        "key",
        "password",
        "credential",
        "cookie",
    )

    /** Text-level C3 redaction; stack frames and unrelated lines are kept. */
    fun redactText(text: String): String {
        var result = text
        result = PEM_BLOCK.replace(result, "[redacted-pem]")
        result = Redaction.redactText(result)
        result = URL.replace(result) { match -> sanitizeUrl(match.value) }
        return result
    }

    /** Redacts and truncates one free-text field to at most 4 KB of UTF-8. */
    fun redactField(text: String): String = truncateUtf8(redactText(text), MAX_FIELD_BYTES)

    /**
     * C3 key rule: the key name contains secret/token/key/password/
     * credential/cookie. Such a key/value pair is omitted entirely, never
     * emitted with a mask placeholder that keeps the key name.
     */
    fun isSensitiveKey(key: String): Boolean {
        val normalized = key.lowercase()
        return SENSITIVE_KEY_PARTS.any { normalized.contains(it) }
    }

    /**
     * Sanitizes a free-text field that may be JSON or plain text with embedded
     * JSON (self-test message/dataJson/notes/path, diagnostic messages and
     * details values).
     *
     * * Text that starts with `{`/`[` is parsed as one JSON document; sensitive
     *   key/value pairs are dropped, string values are redacted recursively,
     *   and an unparsable document is omitted (`null`).
     * * Plain text goes through the text rules, and every embedded JSON object
     *   (a `{` whose first non-space content is a quoted key) is parsed and
     *   sanitized in place, so a secret hidden in nested JSON cannot ride
     *   through a free-text field. A JSON-looking span that cannot be parsed
     *   omits the whole field (`null`) instead of being copied through.
     */
    fun redactJsonOrText(text: String): String? = redactFreeText(text, depth = 0)

    /**
     * Shared free-text sanitizer. Structured content is parsed and sanitized
     * with the same rules, including JSON documents encoded as JSON string
     * literals and plain text with embedded JSON objects. Every decoding layer
     * is counted so recursion stays bounded: content beyond
     * [MAX_ENCODED_JSON_DEPTH] layers, or unparsable JSON-looking content, is
     * omitted conservatively (C3).
     */
    private fun redactFreeText(text: String, depth: Int): String? {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return redactJsonText(trimmed, depth)
        }
        if (trimmed.startsWith("\"")) {
            val decoded = runCatching {
                PackJsonText.parseValue(trimmed, MAX_JSON_CHARS, "diagnostics")
            }.getOrNull()
            if (decoded is JsonValue.Str) {
                // The field is a JSON string literal: its decoded content is
                // the actual free text.
                if (depth >= MAX_ENCODED_JSON_DEPTH) return null
                return redactFreeText(decoded.value, depth + 1)
            }
        }
        return redactEmbeddedJsonText(text, depth)
    }

    private fun redactEmbeddedJsonText(text: String, depth: Int): String? {
        val result = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val start = findEmbeddedJsonStart(text, index)
            if (start < 0) break
            result.append(redactText(text.substring(index, start)))
            val end = findJsonObjectEnd(text, start)
            // An unterminated JSON-looking object is unknown content: omit the
            // whole field conservatively rather than exporting a fragment.
            if (end < 0) return null
            // Embedded JSON nests through decoded string values, so the number
            // of decoding layers must stay bounded.
            if (depth >= MAX_ENCODED_JSON_DEPTH) return null
            val parsed = runCatching {
                PackJsonText.parseValue(text.substring(start, end), MAX_JSON_CHARS, "diagnostics")
            }.getOrNull() ?: return null
            val sanitized = sanitizeJson(parsed, depth + 1) ?: return null
            result.append(truncateUtf8(PackJsonText.write(sanitized), MAX_FIELD_BYTES))
            index = end
        }
        if (index < text.length) result.append(redactText(text.substring(index)))
        return truncateUtf8(result.toString(), MAX_FIELD_BYTES)
    }

    /** First `{` at/after [from] that is immediately followed by a quoted key. */
    private fun findEmbeddedJsonStart(text: String, from: Int): Int {
        var searchFrom = from
        while (searchFrom < text.length) {
            val brace = text.indexOf('{', searchFrom)
            if (brace < 0) return -1
            var probe = brace + 1
            while (probe < text.length && text[probe].isWhitespace()) probe++
            if (probe < text.length && text[probe] == '"') return brace
            searchFrom = brace + 1
        }
        return -1
    }

    /** Matching `}` position (exclusive end) for the object starting at [start]. */
    private fun findJsonObjectEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while (index < text.length) {
            val char = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) return index + 1
                        if (depth < 0) return -1
                    }
                }
            }
            index++
        }
        return -1
    }

    /**
     * Parses and sanitizes one JSON document. Returns null (conservative
     * omission) when the text is not valid JSON or exceeds the parser bound.
     */
    fun redactJsonText(json: String): String? = redactJsonText(json, depth = 0)

    private fun redactJsonText(json: String, depth: Int): String? {
        val parsed = runCatching {
            PackJsonText.parseValue(json, MAX_JSON_CHARS, "diagnostics")
        }.getOrNull() ?: return null
        val sanitized = sanitizeJson(parsed, depth) ?: return null
        return truncateUtf8(PackJsonText.write(sanitized), MAX_FIELD_BYTES)
    }

    private fun sanitizeJson(value: JsonValue, depth: Int): JsonValue? = when (value) {
        is JsonValue.Obj -> {
            val entries = LinkedHashMap<String, JsonValue>()
            value.entries.forEach { (key, child) ->
                if (isSensitiveKey(key)) return@forEach
                val safeChild = sanitizeJson(child, depth) ?: return@forEach
                entries[redactField(key)] = safeChild
            }
            JsonValue.Obj(entries)
        }

        is JsonValue.Arr -> JsonValue.Arr(
            value.items.mapNotNull { sanitizeJson(it, depth) },
        )

        is JsonValue.Str -> sanitizeJsonString(value.value, depth)
        is JsonValue.Num -> JsonValue.Num(value.raw)
        is JsonValue.Bool -> JsonValue.Bool(value.value)
        JsonValue.Null -> JsonValue.Null
    }

    /**
     * A JSON string value may itself hold structured content: another JSON
     * document (`JSON.stringify` output stored under a non-sensitive key) or
     * plain text with an embedded JSON object. Both are sanitized with the
     * same rules instead of only the text regexes. Recursion is bounded by
     * [MAX_ENCODED_JSON_DEPTH] decoding layers; deeper or unparsable
     * structured content is omitted conservatively (C3), never copied through.
     */
    private fun sanitizeJsonString(raw: String, depth: Int): JsonValue? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            if (depth >= MAX_ENCODED_JSON_DEPTH) return null
            val nested = redactJsonText(trimmed, depth + 1) ?: return null
            return JsonValue.Str(nested)
        }
        // A JSON string literal whose decoded content is another free-text
        // payload, e.g. a string value `"{\"token\":\"…\"}"`.
        if (trimmed.startsWith("\"")) {
            val decoded = runCatching {
                PackJsonText.parseValue(trimmed, MAX_JSON_CHARS, "diagnostics")
            }.getOrNull()
            if (decoded is JsonValue.Str) {
                if (depth >= MAX_ENCODED_JSON_DEPTH) return null
                val nested = redactFreeText(decoded.value, depth + 1) ?: return null
                return JsonValue.Str(nested)
            }
        }
        return JsonValue.Str(redactEmbeddedJsonText(raw, depth) ?: return null)
    }

    private fun sanitizeUrl(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd <= 0) return raw
        val scheme = raw.substring(0, schemeEnd)
        val rest = raw.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        val hostAndPort = authority.substringAfterLast('@')
        return if (hostAndPort.isEmpty()) "$scheme://" else "$scheme://$hostAndPort"
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return value
        var end = maxBytes
        // Do not split a UTF-8 multi-byte sequence.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private const val MAX_JSON_CHARS = 64 * 1024

    /**
     * Maximum number of nested JSON decoding layers inside free-text fields.
     * Legitimate payloads nest once or twice; deeper content is unknown and is
     * omitted conservatively instead of risking unbounded recursion.
     */
    private const val MAX_ENCODED_JSON_DEPTH = 4
}
