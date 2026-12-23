package io.legado.app.web.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

enum class McpBuiltinToolState {
    ENABLED,
    DISABLED,
    UNAVAILABLE,
}

/**
 * O7 host-owned permission switches for the four built-in data-write tools.
 *
 * Storage is independent from the pack grant files (packs/.host/): it lives
 * in its own application-private JSON file. All four tools start disabled.
 *
 * - Corrupt/unreadable storage fails closed (all tools disabled, writes
 *   rejected).
 * - Enable requires a successful durable write before it is reported.
 * - Revoke is persisted first into a revocation journal and then into the
 *   main file; if the main write fails the journal still forces the tool
 *   disabled across restarts, and if both fail the tool is revoked for the
 *   current process and the call reports failure.
 */
class McpBuiltinPermissionStore(
    private val file: File,
    private val atomicWriter: (File, ByteArray) -> Boolean = ::writeAtomicallyFile,
) {

    /**
     * Mutex shared by every store instance targeting the same absolute path
     * (settings page, MCP registry, `set_mcp_tool_enabled`, ...). Without it a
     * read-modify-write from one instance could overwrite a concurrent revoke
     * performed by another instance and resurrect a disabled tool.
     */
    private val lock: Any = sharedLockFor(file)
    private val revocationFile = File(
        file.absoluteFile.parentFile,
        file.name.removeSuffix(".json") + "-revocations.json",
    )

    fun state(tool: String): McpBuiltinToolState {
        if (tool !in BUILTIN_TOOLS) return McpBuiltinToolState.DISABLED
        return synchronized(lock) {
            val persisted = readLocked() ?: return@synchronized McpBuiltinToolState.UNAVAILABLE
            when {
                tool in persisted.revoked -> McpBuiltinToolState.DISABLED
                persisted.enabled[tool] == true -> McpBuiltinToolState.ENABLED
                else -> McpBuiltinToolState.DISABLED
            }
        }
    }

    fun isEnabled(tool: String): Boolean = state(tool) == McpBuiltinToolState.ENABLED

    fun isReadable(): Boolean = synchronized(lock) { readLocked() != null }

    fun snapshot(): Map<String, Boolean> = synchronized(lock) {
        val persisted = readLocked()
        BUILTIN_TOOLS.associateWith { tool ->
            persisted != null &&
                tool !in persisted.revoked &&
                persisted.enabled[tool] == true
        }
    }

    /**
     * Persists one switch. Returns true only when the requested state is
     * durably effective. Non-builtin tool names and unreadable storage are
     * rejected.
     */
    fun setEnabled(tool: String, enabled: Boolean): Boolean {
        if (tool !in BUILTIN_TOOLS) return false
        return synchronized(lock) {
            val persisted = readLocked() ?: return@synchronized false
            if (enabled) {
                persistEnableLocked(tool, persisted)
            } else {
                persistRevokeLocked(tool, persisted)
            }
        }
    }

    private data class Persisted(
        val enabled: Map<String, Boolean>,
        val revoked: Set<String>,
    )

    private fun readLocked(): Persisted? {
        val enabled = readMainLocked() ?: return null
        val revoked = readRevocationsLocked() ?: return null
        val processRevoked = processRevocations[file.absolutePath].orEmpty()
        return Persisted(enabled, revoked + processRevoked)
    }

    private fun readMainLocked(): Map<String, Boolean>? {
        if (!file.exists()) return BUILTIN_TOOLS.associateWith { false }
        if (!file.isFile) return null
        val root = parseObject(file) ?: return null
        val schema = root["schemaVersion"] as? JsonPrimitive ?: return null
        if (schema.isString || schema.intOrNull != 1) return null
        val tools = root["tools"] as? JsonObject ?: return null
        val result = BUILTIN_TOOLS.associateWith { false }.toMutableMap()
        tools.forEach { (key, value) ->
            if (key !in BUILTIN_TOOLS) return null
            val primitive = value as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            result[key] = primitive.booleanOrNull ?: return null
        }
        return result
    }

    private fun readRevocationsLocked(): Set<String>? {
        if (!revocationFile.exists()) return emptySet()
        if (!revocationFile.isFile) return null
        val root = parseObject(revocationFile) ?: return null
        val schema = root["schemaVersion"] as? JsonPrimitive ?: return null
        if (schema.isString || schema.intOrNull != 1) return null
        val array = root["revoked"] as? JsonArray ?: return null
        val result = LinkedHashSet<String>()
        array.forEach { element ->
            val primitive = element as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            result += primitive.content
        }
        return result
    }

    private fun parseObject(target: File): JsonObject? {
        val text = runCatching { target.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val element = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return null
        return element as? JsonObject
    }

    /**
     * Main-file content derived from the effective state: a tool listed in the
     * revocation journal (or only revoked in-process) always wins over a stale
     * `enabled=true` in the main file, so rewriting the main file can never
     * resurrect another disabled tool.
     */
    private fun effectiveEnabledLocked(persisted: Persisted): MutableMap<String, Boolean> {
        val result = persisted.enabled.toMutableMap()
        persisted.revoked.forEach { revokedTool -> result[revokedTool] = false }
        return result
    }

    private fun persistEnableLocked(tool: String, persisted: Persisted): Boolean {
        val nextEnabled = effectiveEnabledLocked(persisted).apply { put(tool, true) }
        if (!writeMainLocked(nextEnabled)) return false
        if (revocationFile.exists() || tool in persisted.revoked) {
            val remaining = persisted.revoked - tool
            val markerCleared = if (remaining.isEmpty()) {
                !revocationFile.exists() || runCatching { revocationFile.delete() }.getOrDefault(false)
            } else {
                writeRevocationsLocked(remaining)
            }
            if (!markerCleared) {
                // The revocation journal still overrides the main file:
                // keep the tool disabled and report failure.
                writeMainLocked(nextEnabled + (tool to false))
                return false
            }
        }
        processRevocations[file.absolutePath]?.remove(tool)
        return true
    }

    private fun persistRevokeLocked(tool: String, persisted: Persisted): Boolean {
        val nextRevoked = persisted.revoked + tool
        val markerWritten = writeRevocationsLocked(nextRevoked)
        val nextEnabled = effectiveEnabledLocked(persisted).apply { put(tool, false) }
        val mainWritten = writeMainLocked(nextEnabled)
        if (mainWritten) {
            val remaining = persisted.revoked - tool
            if (remaining.isEmpty()) {
                if (markerWritten || revocationFile.exists()) {
                    // Every revoked tool is now durably disabled in the main
                    // file; the journal is redundant, a failed delete only
                    // keeps tools disabled.
                    runCatching { revocationFile.delete() }
                }
            } else {
                // Other tools are still only revoked through the journal:
                // drop this tool's entry and keep the rest durably.
                writeRevocationsLocked(remaining)
            }
            processRevocations[file.absolutePath]?.remove(tool)
            return true
        }
        if (markerWritten) {
            // Durable revocation survives a restart via the journal.
            return true
        }
        // Neither write succeeded: revoke for the current process and report
        // failure instead of pretending success.
        processRevocations
            .computeIfAbsent(file.absolutePath) { ConcurrentHashMap.newKeySet<String>() }
            .add(tool)
        return false
    }

    private fun writeMainLocked(enabled: Map<String, Boolean>): Boolean {
        val root = buildJsonObject {
            put("schemaVersion", 1)
            putJsonObject("tools") {
                BUILTIN_TOOLS.forEach { tool -> put(tool, enabled[tool] == true) }
            }
        }
        return atomicWriter(file, root.toString().encodeToByteArray())
    }

    private fun writeRevocationsLocked(revoked: Set<String>): Boolean {
        val root = buildJsonObject {
            put("schemaVersion", 1)
            putJsonArray("revoked") {
                revoked.sorted().forEach { add(JsonPrimitive(it)) }
            }
        }
        return atomicWriter(revocationFile, root.toString().encodeToByteArray())
    }

    companion object {
        val BUILTIN_TOOLS: List<String> = listOf(
            "save_source",
            "delete_sources",
            "set_cookie",
            "clear_cookies",
        )

        private val processRevocations =
            ConcurrentHashMap<String, MutableSet<String>>()

        /**
         * Static per-absolute-path mutex so every store instance for the same
         * file (default singleton, injected stores, settings page and MCP
         * thread) shares one lock and cannot interleave read-modify-write.
         */
        private val sharedLocks = ConcurrentHashMap<String, Any>()

        private fun sharedLockFor(target: File): Any =
            sharedLocks.computeIfAbsent(target.absolutePath) { Any() }

        @Volatile
        private var defaultStore: McpBuiltinPermissionStore? = null

        /** Process-wide singleton for the app-private permission file. */
        @Synchronized
        fun default(): McpBuiltinPermissionStore {
            defaultStore?.let { return it }
            return McpBuiltinPermissionStore(
                File(appCtx.filesDir, "mcp/builtin-tool-permissions.json")
            ).also { defaultStore = it }
        }
    }
}

private fun writeAtomicallyFile(target: File, bytes: ByteArray): Boolean {
        val parent = target.absoluteFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val temporary = File(parent, target.name + ".tmp-" + System.nanoTime())
        return try {
            FileOutputStream(temporary).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (target.exists() && !target.delete()) {
                temporary.delete()
                return false
            }
            if (!temporary.renameTo(target)) {
                temporary.delete()
                false
            } else {
                true
            }
        } catch (_: Exception) {
            temporary.delete()
            false
        }
    }
