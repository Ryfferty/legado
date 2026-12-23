package io.legado.pack.api

/**
 * Optional host capability used by the manager's MCP command admission
 * (G2 `pack_call`), acquired through a safe cast on the host environment.
 * Existing [PackHostEnvironment] implementations keep compiling unchanged;
 * when this capability is absent every MCP command is denied.
 *
 * Implementations must be **memory-only** and lock-free: this predicate runs
 * inside the manager's admission `stateLock` critical section (and again on
 * the worker right before execution), so it must never take a permission IO
 * lock, read disk or call host configuration. Hosts publish immutable
 * snapshots from their own store lock and only read those snapshots here.
 *
 * A host returns `true` only when:
 *  * [command] is a declared command explicitly granted for [ref] and
 *    [manifest], bound to the pack id, revision, epoch, permission hash and
 *    the command mapping digest (component + all mapped alias names sorted),
 *    and the grant has not been revoked (generation check); **and**
 *  * every declared write-tool alias (`mcpTools` entry whose `command` is
 *    [command] and `isWrite == true`) currently holds the host's dynamic write
 *    grant (`PackToolPermissionStore` equivalent).
 *
 * Read-only aliases are not part of this predicate: the manager additionally
 * verifies each read alias against the import-time [PackGrant]. Commands
 * without any `mcpTools` mapping are treated as write-class and stay denied
 * until the host explicitly grants the command; a command with only read
 * aliases is not exempt either. [clientId] is the MCP session id and is
 * provided for host audit/forward-compatible policy without relying on it for
 * identity.
 */
interface PackMcpCommandAuthority {
    fun isCommandGranted(
        ref: PackRef,
        manifest: PackManifest,
        command: String,
        clientId: String?,
    ): Boolean
}
