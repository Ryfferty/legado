package io.legado.app.web.mcp

import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.McpAuthSnapshot
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.pack.api.PackId
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import java.util.Locale

/**
 * Minimal installation sink for the tool registry. The SDK implementation
 * ([SdkServerToolHost]) forwards to the shared MCP [io.modelcontextprotocol.kotlin.sdk.server.Server];
 * the indirection keeps registry lock order independent from any transport
 * detail and lets JVM tests drive the registry without a live server.
 */
internal interface McpToolHost {
    fun addTool(
        tool: Tool,
        handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
    )

    fun removeTool(name: String): Boolean
}

internal sealed interface McpPackInstallResult {
    object Installed : McpPackInstallResult
    data class Rejected(val message: String) : McpPackInstallResult
    data class Failed(val message: String) : McpPackInstallResult
}

/**
 * Unified MCP tool registry (M-01).
 *
 * Owns the descriptor catalog, case-insensitive name ownership, host
 * reservation checks and the central authorization gate. Both host tools and
 * dynamically registered pack tools install through this single path.
 *
 * Locking rules: the registry lock only guards its own maps and calls
 * [McpToolHost.addTool]/[removeTool] which merely update the SDK tool table and
 * enqueue list-changed notifications; it never waits for network, pack
 * execution, tool handlers or permission-store IO. A failed add never restores
 * a previously removed tool, and removing a pack tool requires the current
 * entry to be pack-owned by that same pack, so host tools can never be
 * removed by pack conflict retries or revocation.
 */
internal class McpToolRegistry(
    private val host: McpToolHost,
    reservedNames: Set<String> = HostMcpToolNames.RESERVED,
    private val authSnapshotProvider: () -> McpAuthSnapshot = { AppConfig.mcpAuthSnapshot() },
    private val builtinPermissionsProvider: () -> McpBuiltinPermissionStore = {
        McpBuiltinPermissionStore.default()
    },
) {

    private class Entry(
        val descriptor: McpToolDescriptor,
        val tool: Tool,
        val handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val lowerIndex = HashMap<String, String>()
    private val reservedLower: Set<String> =
        reservedNames.mapTo(HashSet<String>(reservedNames.size)) { it.lowercase(Locale.ROOT) }

    fun registerHost(descriptor: McpToolDescriptor) {
        registerHostAll(listOf(descriptor))
    }

    fun registerHostAll(descriptors: List<McpToolDescriptor>) {
        synchronized(lock) {
            descriptors.forEach { descriptor ->
                require(descriptor.owner == McpToolOwner.HOST) {
                    "host registration requires owner=HOST: ${descriptor.name}"
                }
                require(descriptor.packRef == null) {
                    "host registration must not carry packRef: ${descriptor.name}"
                }
                val lower = descriptor.name.lowercase(Locale.ROOT)
                if (lowerIndex.containsKey(lower) || entries.containsKey(descriptor.name)) {
                    throw IllegalStateException("duplicate MCP tool name: ${descriptor.name}")
                }
                val tool = descriptor.toTool()
                val handler = wrapHandler(descriptor)
                host.addTool(tool, handler)
                entries[descriptor.name] = Entry(descriptor, tool, handler)
                lowerIndex[lower] = descriptor.name
            }
        }
    }

    /**
     * Installs (or replaces) a dynamic pack tool. Conflict checks are
     * case-insensitive across host and pack ownership. A stale same-name entry
     * left on the server may be retried once by removing it, but only when no
     * host entry/reserved name owns that name.
     */
    fun installPackTool(descriptor: McpToolDescriptor): McpPackInstallResult {
        require(descriptor.owner == McpToolOwner.PACK) {
            "pack install requires owner=PACK: ${descriptor.name}"
        }
        val packRef = descriptor.packRef
            ?: return McpPackInstallResult.Rejected("pack tool ${descriptor.name} has no packRef")
        return synchronized(lock) {
            val lower = descriptor.name.lowercase(Locale.ROOT)
            if (reservedLower.contains(lower)) {
                return@synchronized McpPackInstallResult.Rejected(
                    "tool '${descriptor.name}' is reserved by the host"
                )
            }
            val existingName = lowerIndex[lower]
            if (existingName != null) {
                val existing = entries.getValue(existingName)
                when {
                    existing.descriptor.owner == McpToolOwner.HOST ||
                        existingName != descriptor.name -> {
                        return@synchronized McpPackInstallResult.Rejected(
                            "tool '${descriptor.name}' conflicts with an existing tool"
                        )
                    }

                    existing.descriptor.packRef?.id != packRef.id -> {
                        return@synchronized McpPackInstallResult.Rejected(
                            "tool '${descriptor.name}' is already provided by another pack"
                        )
                    }

                    else -> {
                        // Same pack, new registration/spec: replace. If the
                        // new add fails the old tool stays removed.
                        removeEntryLocked(existingName)
                    }
                }
            }
            val tool = descriptor.toTool()
            val handler = wrapHandler(descriptor)
            try {
                host.addTool(tool, handler)
            } catch (first: Exception) {
                if (isHostOwnedLocked(descriptor.name) || reservedLower.contains(lower)) {
                    return@synchronized McpPackInstallResult.Rejected(
                        "tool '${descriptor.name}' conflicts with a host tool"
                    )
                }
                try {
                    host.removeTool(descriptor.name)
                } catch (_: Exception) {
                    // Stale entry on a closed server; the retry below reports the real error.
                }
                try {
                    host.addTool(tool, handler)
                } catch (second: Exception) {
                    try {
                        host.removeTool(descriptor.name)
                    } catch (_: Exception) {
                        // Best effort; the server may be shutting down.
                    }
                    return@synchronized McpPackInstallResult.Failed(
                        second.localizedMessage
                            ?: first.localizedMessage
                            ?: "failed to register MCP tool '${descriptor.name}'"
                    )
                }
            }
            entries[descriptor.name] = Entry(descriptor, tool, handler)
            lowerIndex[lower] = descriptor.name
            McpPackInstallResult.Installed
        }
    }

    /** Removes a pack-owned tool; never removes a host-owned or differently-owned tool. */
    fun removePackTool(name: String, owner: PackId): Boolean = synchronized(lock) {
        val entry = entries[name] ?: return@synchronized false
        if (entry.descriptor.owner != McpToolOwner.PACK) return@synchronized false
        if (entry.descriptor.packRef?.id != owner) return@synchronized false
        removeEntryLocked(name)
        true
    }

    fun removePackOwner(owner: PackId) {
        synchronized(lock) {
            entries.values
                .filter {
                    it.descriptor.owner == McpToolOwner.PACK &&
                        it.descriptor.packRef?.id == owner
                }
                .map { it.descriptor.name }
                .forEach(::removeEntryLocked)
        }
    }

    fun isReservedName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower in reservedLower) return true
        return synchronized(lock) {
            val existingName = lowerIndex[lower]
            existingName != null &&
                entries.getValue(existingName).descriptor.owner == McpToolOwner.HOST
        }
    }

    fun isHostOwned(name: String): Boolean = synchronized(lock) { isHostOwnedLocked(name) }

    fun ownerOf(name: String): McpToolOwner? = synchronized(lock) {
        lowerIndex[name.lowercase(Locale.ROOT)]
            ?.let { entries[it] }
            ?.descriptor
            ?.owner
    }

    fun descriptors(): List<McpToolDescriptor> = synchronized(lock) {
        entries.values.map { it.descriptor }
    }

    fun descriptorFor(name: String): McpToolDescriptor? = synchronized(lock) {
        entries[name]?.descriptor
    }

    private fun isHostOwnedLocked(name: String): Boolean {
        val existingName = lowerIndex[name.lowercase(Locale.ROOT)] ?: return false
        return entries[existingName]?.descriptor?.owner == McpToolOwner.HOST
    }

    private fun removeEntryLocked(name: String) {
        val removed = entries.remove(name) ?: return
        lowerIndex.remove(name.lowercase(Locale.ROOT))
        if (removed.descriptor.owner == McpToolOwner.PACK) {
            try {
                host.removeTool(name)
            } catch (_: Exception) {
                // The server may already be closed during process shutdown.
            }
        }
    }

    private fun wrapHandler(
        descriptor: McpToolDescriptor,
    ): suspend ClientConnection.(CallToolRequest) -> CallToolResult {
        val original = descriptor.handler
        return { request ->
            val blocked = McpLayerGate.evaluate(
                policy = descriptor.policy,
                toolName = descriptor.name,
                meta = request.meta?.json,
                authSnapshotProvider = authSnapshotProvider,
                builtinStoreProvider = builtinPermissionsProvider,
            )
            if (blocked != null) {
                blocked
            } else {
                original(this, request)
            }
        }
    }
}
