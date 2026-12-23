package io.legado.app.help.pack

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/**
 * Host-owned authorization for pack MCP write tools.
 *
 * A manifest `isWrite` flag is only a declaration. This store is the actual
 * grant: every declared write tool is denied until the management surface (or
 * an explicitly authorized management call) enables it. Grants are bound to
 * the loaded revision, admission epoch and manifest permission digest, so
 * disabling, reinstalling or upgrading a pack does not silently carry an old
 * grant forward.
 *
 * Revocation is fail-closed, not best-effort bookkeeping. A revoke is only
 * complete once it is durable: [removePack] bumps a per-pack revocation
 * generation in a journal written next to the grants file, and a grant is
 * honored only while its own generation is newer than the journal entry. The
 * journal is a separate file on purpose — a failing grants-file write cannot
 * undo a revocation — so identical content reinstalled with a repeating
 * admission epoch cannot revive a revoked grant after a restart. If neither
 * file can be written, the grants file itself is deleted before giving up:
 * losing grants fails closed, keeping a revoked one does not. When even the
 * delete fails, a tombstone file next to the journal records the pack as
 * denied — creating a fresh file can succeed where replacing the existing
 * two or deleting the grants file cannot, and the denial then holds across
 * restarts and repeating admission epochs until a later explicit grant
 * clears it. Only when not even the tombstone can be written does
 * [removePack] throw: nothing persistable remains, so no startup diagnosis
 * could have been recorded either, and the pack stays denied for the rest of
 * the process.
 *
 * All three files live under the host's `packs/.host/` directory, outside
 * pack-owned code/data, and are read/written defensively. Unreadable state
 * fails closed.
 */
class PackToolPermissionStore internal constructor(
    private val file: File,
    private val writeContent: (File, String) -> Unit,
) {

    /** Preserves the original one-argument constructor descriptor. */
    constructor(file: File) : this(file, ::writeHostGrantFileAtomically)

    private data class Entry(
        val revision: String,
        val epoch: Long,
        val permissionHash: String,
        val generation: Long,
        val tools: Set<String>,
    )

    /**
     * Immutable snapshot published after every load/mutation. Manager-side
     * admission reads only this snapshot (lock-free, never disk or the store
     * lock); an unloaded store publishes an empty snapshot so reads fail
     * closed until [ensureLoaded] (or any store operation) has run.
     */
    private class PublishedState(
        val entries: Map<String, Entry>,
        val revocations: Map<String, Long>,
        val undurable: Set<String>,
        val stateUnreadable: Boolean,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    @Volatile
    private var published: PublishedState = PublishedState(
        emptyMap(),
        emptyMap(),
        emptySet(),
        false,
    )

    /** packKey -> generation of the last durable revocation. */
    private val revocations = HashMap<String, Long>()

    /**
     * Mirror of the tombstone file: packs whose revocation could not be
     * journalled and is instead enforced by plain denial, so it survives a
     * restart. A pack stays tombstoned until a later explicit grant clears
     * the entry.
     */
    private val tombstonedPacks = mutableSetOf<String>()

    /**
     * Packs whose last revocation is denied in-process: every
     * [tombstonedPacks] entry plus revocations that could not be recorded
     * anywhere at all.
     */
    private val undurableRevocations = mutableSetOf<String>()

    /** Set when the journal or tombstone cannot be parsed; no grant is honored. */
    private var stateUnreadable = false

    private var loaded = false

    private val revocationFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-revocations.json")

    private val tombstoneFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-undurable.json")

    fun isWriteToolEnabled(
        ref: PackRef,
        manifest: PackManifest,
        toolName: String,
    ): Boolean = synchronized(lock) {
        loadLocked()
        val packKey = ref.id.value
        if (packKey in undurableRevocations || stateUnreadable) {
            return@synchronized false
        }
        val permissionHash = manifest.permissions.digest()
        val entry = entries[packKey] ?: return@synchronized false
        entry.revision == ref.revision.value &&
            entry.epoch == ref.epoch &&
            entry.permissionHash == permissionHash &&
            entry.generation > (revocations[packKey] ?: 0L) &&
            toolName in entry.tools
    }

    /**
     * Loads persisted state once and republishes the immutable snapshot under
     * the store's own IO lock. Callers must invoke this outside the manager's
     * admission `stateLock` (lock order: permission IO lock first, then
     * manager; the manager's stateLock never takes this store's lock).
     */
    fun ensureLoaded() {
        synchronized(lock) {
            loadLocked()
            publishLocked()
        }
    }

    /**
     * Lock-free read from the last published immutable snapshot, for use by
     * the manager's MCP command admission. Same binding rules as
     * [isWriteToolEnabled]; before the first load/mutation the snapshot is
     * empty and every write tool reads as denied.
     */
    fun isWriteToolEnabledSnapshot(
        ref: PackRef,
        manifest: PackManifest,
        toolName: String,
    ): Boolean {
        val snapshot = published
        val packKey = ref.id.value
        if (snapshot.stateUnreadable || packKey in snapshot.undurable) return false
        val entry = snapshot.entries[packKey] ?: return false
        return entry.revision == ref.revision.value &&
            entry.epoch == ref.epoch &&
            entry.permissionHash == manifest.permissions.digest() &&
            entry.generation > (snapshot.revocations[packKey] ?: 0L) &&
            toolName in entry.tools
    }

    /**
     * Enables/disables one declared write tool. Returns false when the manifest
     * does not declare the name as a write tool, so a read tool can never be
     * promoted into the write set through this API.
     */
    fun setWriteToolEnabled(
        ref: PackRef,
        manifest: PackManifest,
        toolName: String,
        enabled: Boolean,
    ): Boolean = synchronized(lock) {
        val declared = manifest.mcpTools.firstOrNull { it.name == toolName }
        if (declared == null || !declared.isWrite) return@synchronized false

        loadLocked()
        val packKey = ref.id.value
        val permissionHash = manifest.permissions.digest()
        val current: Entry? = entries[packKey]
        // A revoked or rebound grant does not carry tools forward.
        val carryForward = current?.takeIf { entry ->
            packKey !in undurableRevocations &&
                !stateUnreadable &&
                entry.revision == ref.revision.value &&
                entry.epoch == ref.epoch &&
                entry.permissionHash == permissionHash &&
                entry.generation > (revocations[packKey] ?: 0L)
        }
        val currentTools = carryForward?.tools?.toMutableSet() ?: mutableSetOf<String>()

        if (enabled) {
            if (currentTools.size >= MAX_TOOLS_PER_PACK && toolName !in currentTools) {
                return@synchronized false
            }
            currentTools += toolName
        } else {
            currentTools -= toolName
        }

        val generation = carryForward?.generation ?: nextGenerationLocked(packKey)
        if (currentTools.isEmpty()) {
            entries.remove(packKey)
        } else {
            entries[packKey] = Entry(
                revision = ref.revision.value,
                epoch = ref.epoch,
                permissionHash = permissionHash,
                generation = generation,
                tools = currentTools,
            )
        }
        try {
            persistLocked()
        } catch (error: Exception) {
            // Fail closed: memory must not keep a grant the disk does not hold.
            if (current == null) {
                entries.remove(packKey)
            } else {
                entries[packKey] = current
            }
            publishLocked()
            throw error
        }
        // The explicit grant is the user's intent, so a tombstone entry from
        // an earlier undurable revocation must go, or the grant would silently
        // die on the next restart. A failure propagates: reporting success
        // while the pack is still tombstoned would be a lie, and memory stays
        // consistent with the files — the grant is on disk while the
        // tombstone still denies it.
        if (packKey in tombstonedPacks) {
            tombstonedPacks.remove(packKey)
            try {
                persistTombstoneLocked()
            } catch (error: Exception) {
                tombstonedPacks.add(packKey)
                publishLocked()
                throw error
            }
        }
        undurableRevocations.remove(packKey)
        publishLocked()
        true
    }

    fun enabledWriteTools(ref: PackRef, manifest: PackManifest): Set<String> =
        synchronized(lock) {
            loadLocked()
            val packKey = ref.id.value
            if (packKey in undurableRevocations || stateUnreadable) {
                return@synchronized emptySet()
            }
            val permissionHash = manifest.permissions.digest()
            val entry = entries[packKey] ?: return@synchronized emptySet()
            if (entry.revision != ref.revision.value || entry.epoch != ref.epoch ||
                entry.permissionHash != permissionHash ||
                entry.generation <= (revocations[packKey] ?: 0L)
            ) {
                emptySet()
            } else {
                entry.tools.toSet()
            }
        }

    /**
     * Atomic write-tool migration for an auto reload commit.
     *
     * The reload path must not re-seed the new installation from the grant
     * snapshot taken when the reload started: the user can flip a write tool
     * in the management surface while the reload's prepare/commit is in
     * flight, and that flip only touches this store — the install ref does
     * not move, so no ref check can intercept it. This method therefore does
     * the whole migration inside the same monitor as [setWriteToolEnabled] /
     * [removePack], so a concurrent manual toggle is strictly ordered against
     * it instead of racing through the gap between "read the live state" and
     * "re-seed the new install":
     *
     * 1. read the tools currently enabled for the *previous* installation
     *    ([previousRef]/[previousManifest], with all binding checks —
     *    revision, epoch, permission digest, revocation generation);
     * 2. revoke every persisted grant for the pack (journal first, same
     *    fail-closed ladder as [removePack]);
     * 3. re-seed the surviving set under the new installation's identity,
     *    keeping only names the new manifest still declares as write tools.
     *
     * A toggle that completes before step 1 is already reflected in the set
     * that gets migrated; a toggle that runs after the method returns applies
     * to the new entry. Neither can be silently overwritten by the reload.
     *
     * Seeding a set that is not empty shares [setWriteToolEnabled]'s failure
     * contract: a failing grants-file write rolls the seed back and throws,
     * leaving the freshly reloaded pack without any write tool (the journal
     * revocation from step 2 is already durable, so a restart cannot revive
     * the old grant either).
     *
     * @return the tool names that remain enabled on the new installation.
     */
    fun migrateWriteToolsForReload(
        previousRef: PackRef,
        previousManifest: PackManifest,
        ref: PackRef,
        manifest: PackManifest,
    ): Set<String> {
        synchronized(lock) {
            try {
                require(previousRef.id == ref.id) { "reload migration must keep the pack id" }
                loadLocked()
                val packKey = ref.id.value
                // Step 1 inside the lock: the live set bound to the previous install.
                val live = enabledWriteTools(previousRef, previousManifest)
                // Step 2: revoke whatever is persisted for this pack, so a stale
                // on-disk entry can never be revived by a repeating admission epoch.
                if (entries.containsKey(packKey) || packKey in undurableRevocations) {
                    revokeLocked(packKey)
                }
                // Step 3: seed the survivors under the new identity; a tool the new
                // manifest no longer declares (or no longer marks as write) is not
                // carried over.
                val writeToolNames = manifest.mcpTools.asSequence()
                    .filter { it.isWrite }
                    .map { it.name }
                    .toSet()
                val seed = live.filterTo(LinkedHashSet()) { it in writeToolNames }
                if (seed.isNotEmpty()) {
                    entries[packKey] = Entry(
                        revision = ref.revision.value,
                        epoch = ref.epoch,
                        permissionHash = manifest.permissions.digest(),
                        generation = nextGenerationLocked(packKey),
                        tools = seed.toSet(),
                    )
                    try {
                        persistLocked()
                    } catch (error: Exception) {
                        // Fail closed: the revocation above is already durable, so the
                        // reloaded pack simply starts without write tools.
                        entries.remove(packKey)
                        throw error
                    }
                }
                return seed
            } finally {
                publishLocked()
            }
        }
    }

    /**
     * Called after import/disable/enable/uninstall so a reinstalled pack cannot
     * inherit an old grant. The revocation is durable when this returns
     * normally; if no durable record could be produced it throws and the pack
     * is denied for the rest of the process.
     */
    fun removePack(id: PackId) {
        synchronized(lock) {
            try {
                loadLocked()
                val packKey = id.value
                if (entries.containsKey(packKey) || packKey in undurableRevocations) {
                    revokeLocked(packKey)
                }
            } finally {
                publishLocked()
            }
        }
    }

    fun snapshot(): Map<String, Set<String>> = synchronized(lock) {
        loadLocked()
        if (stateUnreadable) return@synchronized emptyMap()
        entries.filter { (packKey, entry) ->
            packKey !in undurableRevocations &&
                entry.generation > (revocations[packKey] ?: 0L)
        }.mapValues { it.value.tools.toSet() }
    }

    /**
     * Makes the revocation of [packKey] durable before returning. The journal
     * is written first so a failing grants-file write cannot undo it; the
     * grants file is rewritten second and destroyed as a last resort; when
     * even the delete fails, the tombstone file records the pack as denied,
     * which survives restarts and repeating admission epochs. Only when no
     * durable record exists at all does this throw, leaving the pack denied
     * in-process via [undurableRevocations].
     */
    private fun revokeLocked(packKey: String) {
        var durable = false
        var failure: Exception? = null
        if (!stateUnreadable) {
            val previous = revocations[packKey]
            revocations[packKey] = (previous ?: 0L) + 1L
            try {
                persistRevocationsLocked()
                durable = true
            } catch (error: Exception) {
                failure = error
                if (previous == null) {
                    revocations.remove(packKey)
                } else {
                    revocations[packKey] = previous
                }
            }
        }
        // The entry always leaves memory; a stale copy left on disk by a
        // failing write is inert because its generation is not newer than
        // the journal.
        entries.remove(packKey)
        if (!durable) {
            try {
                persistLocked()
                durable = true
            } catch (error: Exception) {
                failure = error
            }
        } else {
            // Tidy-up only: the revocation is already durable via the journal.
            runCatching { persistLocked() }
        }
        if (!durable && file.delete()) {
            // Last resort: destroy the grants file rather than leave a stale
            // grant that a restart would revive. Losing grants fails closed.
            durable = true
        }
        if (durable) {
            undurableRevocations.remove(packKey)
            return
        }
        // Fourth channel: a fresh tombstone file names the pack as denied. It
        // can succeed where replacing the two existing files or deleting the
        // grants file cannot, and the denial holds across restarts regardless
        // of a repeating admission epoch — closing the window in which the
        // in-process poison alone would vanish on restart.
        tombstonedPacks.add(packKey)
        try {
            persistTombstoneLocked()
            undurableRevocations.add(packKey)
            return
        } catch (error: Exception) {
            failure = error
            tombstonedPacks.remove(packKey)
        }
        undurableRevocations.add(packKey)
        throw PackException(
            PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = "扩展包 $packKey 的写授权撤销未能落盘，撤销毒标记亦写入失败，重启后旧授权可能复活",
                path = packKey,
            ),
            failure,
        )
    }

    private fun nextGenerationLocked(packKey: String): Long =
        (revocations[packKey] ?: 0L) + 1L

    private fun publishLocked() {
        val entryCopy = LinkedHashMap<String, Entry>(entries.size)
        entries.forEach { (packKey, entry) ->
            entryCopy[packKey] = Entry(
                revision = entry.revision,
                epoch = entry.epoch,
                permissionHash = entry.permissionHash,
                generation = entry.generation,
                tools = entry.tools.toSet(),
            )
        }
        published = PublishedState(
            entries = entryCopy,
            revocations = HashMap(revocations),
            undurable = undurableRevocations.toSet(),
            stateUnreadable = stateUnreadable,
        )
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        loadFromDiskLocked()
        publishLocked()
    }

    private fun loadFromDiskLocked() {
        if (revocationFile.isFile) {
            try {
                val root = Json.parseToJsonElement(
                    revocationFile.readText(Charsets.UTF_8)
                ).jsonObject
                val journal = root["revocations"] as? JsonObject
                journal?.forEach { (packKey, value) ->
                    if (revocations.size >= MAX_PACKS) return@forEach
                    val generation = (value as? JsonPrimitive)?.content?.toLongOrNull()
                    if (generation != null && generation > 0L) {
                        revocations[packKey] = generation
                    }
                }
            } catch (_: Exception) {
                // Fail closed: revocations are unknown, so no grant is honored
                // and the journal is never rebuilt from an unreadable state.
                stateUnreadable = true
            }
        }
        if (tombstoneFile.isFile) {
            try {
                val root = Json.parseToJsonElement(
                    tombstoneFile.readText(Charsets.UTF_8)
                ).jsonObject
                (root["packs"] as? JsonArray)?.forEach { element ->
                    val packKey = (element as? JsonPrimitive)?.content
                    if (packKey.isNullOrBlank() || tombstonedPacks.size >= MAX_PACKS) {
                        return@forEach
                    }
                    tombstonedPacks += packKey
                }
            } catch (_: Exception) {
                // Fail closed: the denied packs are unknown, so no grant is
                // honored and the tombstone is never rebuilt from an
                // unreadable state.
                stateUnreadable = true
            }
        }
        // Tombstoned packs are denied exactly like an in-process undurable
        // revocation; only a successful explicit grant clears the entry.
        undurableRevocations.addAll(tombstonedPacks)
        if (!file.isFile) return
        val root = try {
            Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            // Fail closed: a corrupt permission file grants nothing.
            entries.clear()
            return
        }
        val packs = root["packs"] as? JsonObject ?: return
        packs.forEach { (packKey, value) ->
            if (entries.size >= MAX_PACKS) return@forEach
            val obj = value as? JsonObject ?: return@forEach
            val revision = (obj["revision"] as? JsonPrimitive)?.content ?: return@forEach
            val epoch = (obj["epoch"] as? JsonPrimitive)?.content?.toLongOrNull()
                ?: return@forEach
            // Entries written before the revocation journal existed carry no
            // generation; treat them as generation 1, older than every
            // revocation the journal records.
            val generation = (obj["generation"] as? JsonPrimitive)?.content?.toLongOrNull()
                ?: 1L
            val permissionHash = (obj["permissionHash"] as? JsonPrimitive)?.content
                ?: return@forEach
            val tools = (obj["tools"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.filter { it.isNotBlank() }
                ?.take(MAX_TOOLS_PER_PACK)
                ?.toSet()
                ?: return@forEach
            if (tools.isNotEmpty()) {
                entries[packKey] = Entry(revision, epoch, permissionHash, generation, tools)
            }
        }
    }

    private fun persistLocked() {
        val root = buildJsonObject {
            putJsonObject("packs") {
                entries.forEach { (packKey, entry) ->
                    putJsonObject(packKey) {
                        put("revision", entry.revision)
                        put("epoch", entry.epoch)
                        put("generation", entry.generation)
                        put("permissionHash", entry.permissionHash)
                        put("tools", buildJsonArray {
                            entry.tools.sorted().forEach { add(JsonPrimitive(it)) }
                        })
                    }
                }
            }
        }
        writeContent(file, root.toString())
    }

    private fun persistRevocationsLocked() {
        val root = buildJsonObject {
            putJsonObject("revocations") {
                revocations.forEach { (packKey, generation) ->
                    put(packKey, generation)
                }
            }
        }
        writeContent(revocationFile, root.toString())
    }

    private fun persistTombstoneLocked() {
        val root = buildJsonObject {
            put("packs", buildJsonArray {
                tombstonedPacks.sorted().forEach { add(JsonPrimitive(it)) }
            })
        }
        writeContent(tombstoneFile, root.toString())
    }

    private companion object {
        const val MAX_PACKS = 512
        const val MAX_TOOLS_PER_PACK = 128
    }
}

/**
 * Atomic host-grant file writer shared by the tool-permission and
 * command-grant stores (temp file in the same directory, replace target).
 * Kept top-level so both stores keep their fail-closed semantics identical
 * and tests may inject a blocking/failing writer through the internal
 * constructor.
 *
 * The target is never removed to make room for the new file. The temporary
 * file is renamed straight over it, which on a POSIX file system (Android's
 * app-private storage among them) swaps the two in one step. Where a rename
 * does not replace an existing target, a regular file in the target's place
 * is swapped in one step by an atomic move instead; when the runtime has no
 * such move or the move fails, the previous file is left exactly as it was
 * and the write is reported as failed. The target therefore holds either its
 * previous content or the new content at every moment, also when the process
 * dies between writing the temporary file and the swap, and when the swap
 * fails. (Deleting the target before the rename, as this writer used to, left
 * no file at all in both cases: a failed tombstone clear, for one, could drop
 * the tombstone that denied a revoked command.)
 */
internal fun writeHostGrantFileAtomically(target: File, content: String) {
    val parent = target.parentFile
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
        throw IllegalStateException("cannot create pack permission directory: $parent")
    }
    val temporary = File(parent, target.name + ".tmp")
    temporary.writeText(content, Charsets.UTF_8)
    if (temporary.renameTo(target)) return
    if (!target.exists()) {
        temporary.delete()
        throw IllegalStateException("cannot publish pack permission file: $target")
    }
    // Only a regular file can be replaced by one. A directory in the target's
    // place is neither replaced nor removed.
    if (!target.isFile) {
        temporary.delete()
        throw IllegalStateException("cannot replace pack permission file: $target")
    }
    if (!replaceHostGrantFileAtomically(temporary, target)) {
        temporary.delete()
        throw IllegalStateException("cannot publish pack permission file: $target")
    }
}

/**
 * Moves [temporary] onto the existing regular file [target] in one step:
 * `java.nio.file.Files.move` with `REPLACE_EXISTING` and `ATOMIC_MOVE`.
 *
 * That API only exists from Android API 26 and this app runs from API 23, so
 * it is looked up through reflection instead of being referenced: a reference
 * would make the writer as a whole unusable on the older devices, where only
 * the replacing of an existing file has to fall back. A runtime without the
 * API, or a move that fails, answers false. Nothing is removed here in either
 * case, so the previous file stays what it was.
 */
private fun replaceHostGrantFileAtomically(temporary: File, target: File): Boolean = try {
    val pathClass = Class.forName("java.nio.file.Path")
    val optionClass = Class.forName("java.nio.file.CopyOption")
    val standardCopyOption = Class.forName("java.nio.file.StandardCopyOption")
    val options = java.lang.reflect.Array.newInstance(optionClass, 2)
    java.lang.reflect.Array.set(options, 0, copyOption(standardCopyOption, "REPLACE_EXISTING"))
    java.lang.reflect.Array.set(options, 1, copyOption(standardCopyOption, "ATOMIC_MOVE"))
    val toPath = File::class.java.getMethod("toPath")
    val move = Class.forName("java.nio.file.Files")
        .getMethod("move", pathClass, pathClass, options.javaClass)
    move.invoke(null, toPath.invoke(temporary), toPath.invoke(target), options)
    true
} catch (_: Exception) {
    false
} catch (_: LinkageError) {
    false
}

/** The constant called [name] of the enum class [optionType] (a copy option). */
private fun copyOption(optionType: Class<*>, name: String): Any =
    optionType.enumConstants.single { (it as Enum<*>).name == name }

/**
 * Host-owned authorization for G2 MCP commands (`pack_call`).
 *
 * Every declared command is denied until explicitly granted through
 * `set_mcp_tool_enabled(scope=pack_command)`; there is no implicit read-only
 * command: commands with no `mcpTools` mapping and commands mapped only to
 * read tools both require the command grant. The grant record is bound to the
 * pack id, revision, admission epoch, manifest permission digest, command name
 * and the command mapping digest (component plus all mapped alias names,
 * sorted, SHA-256). A revision/epoch/permission/mapping change therefore
 * invalidates the old record without carrying it forward.
 *
 * Revocation is durable and fail-closed, mirroring [PackToolPermissionStore]:
 * the main file is the independent `packs/.host/command-grants.json`; a
 * separate revocation journal (`...-revocations.json`) records per-scope
 * generations so a stale grants file cannot resurrect a revoked command; a
 * tombstone (`...-undurable.json`) records denials when neither the journal
 * nor the grants file nor a destructive delete is possible, and when the
 * journal is full and can never record the scope; an overflow file
 * (`...-overflow.json`), of the same format as the tombstone, records a
 * denial whenever the journal did not record the revocation, so that an
 * older copy of the grants file cannot bring the command back, and takes the
 * scopes the tombstone cannot. Corrupt state fails closed (nothing is granted
 * and writes are rejected); that includes a journal, tombstone or overflow
 * file holding more scopes than the legal maximum, which is never cut down
 * to size: a dropped revocation would revive a command.
 *
 * A revocation that no journal entry, tombstone or overflow entry can record
 * closes the store instead of being carried by the grants file alone: the
 * lockout marker (`...-unavailable.json`) is written next to the grants file,
 * and while it exists nothing is granted and nothing can be granted, see
 * [lockStoreUnavailableLocked]. The store never removes or rewrites it.
 *
 * An explicit grant lifts a denial for the granted command only. Lifting a
 * pack-wide denial leaves the pack's other commands denied, each by a denial
 * scope of its own, and does not carry their earlier records forward: those
 * records were denied along with the pack and were never granted again.
 *
 * All IO happens under this store's own lock and publishes an immutable
 * snapshot ([published]); manager admission reads only that snapshot
 * lock-free (`isCommandGrantedSnapshot`). The manager never takes this store's
 * lock inside its `stateLock`, and this store never calls into the manager.
 */
internal class PackCommandGrantStore internal constructor(
    private val file: File,
    private val writeContent: (File, String) -> Unit,
) {

    constructor(file: File) : this(file, ::writeHostGrantFileAtomically)

    internal data class CommandGrantView(
        val enabled: Boolean,
        val reason: String?,
    )

    private data class Entry(
        val revision: String,
        val epoch: Long,
        val permissionHash: String,
        val mappingDigest: String,
        val generation: Long,
    )

    private class PublishedState(
        val entries: Map<String, Map<String, Entry>>,
        val revocations: Map<String, Long>,
        val undurable: Set<String>,
        val stateUnreadable: Boolean,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, LinkedHashMap<String, Entry>>()

    /** scopeKey -> generation of the last durable revocation. */
    private val revocations = HashMap<String, Long>()

    private val tombstonedScopes = mutableSetOf<String>()

    /**
     * Mirror of the overflow file: scopes denied there. Like a tombstoned
     * scope, one stays denied until a later explicit grant clears the entry.
     */
    private val overflowScopes = mutableSetOf<String>()

    private val undurableScopes = mutableSetOf<String>()
    private var stateUnreadable = false

    /**
     * Set when the tombstone file was rejected: the scopes it denies are
     * unknown, so the file must not be rebuilt from the incomplete set held
     * in memory.
     */
    private var tombstoneUnreadable = false

    /** Set for the same reason as [tombstoneUnreadable], for the overflow file. */
    private var overflowUnreadable = false
    private var loaded = false

    @Volatile
    private var published = PublishedState(
        entries = emptyMap(),
        revocations = emptyMap(),
        undurable = emptySet(),
        stateUnreadable = false,
    )

    private val revocationFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-revocations.json")

    private val tombstoneFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-undurable.json")

    /** Fourth durable record of a revocation, next to [tombstoneFile]. */
    private val overflowFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-overflow.json")

    /**
     * Lockout marker, see [lockStoreUnavailableLocked]. While anything exists
     * at its path — a directory in its place included — the state counts as
     * unreadable ([loadFromDiskLocked]): nothing is granted and nothing can be
     * granted. The store never removes or rewrites it.
     */
    private val unavailableFile: File =
        File(file.parentFile, file.nameWithoutExtension + "-unavailable.json")

    /**
     * Loads persisted grants/journal/tombstone once and republishes the
     * immutable snapshot under this store's lock. Must be called outside the
     * manager admission lock (lock order: permission IO first, manager second).
     */
    fun ensureLoaded() {
        synchronized(lock) {
            loadLocked()
            publishLocked()
        }
    }

    /**
     * Lock-free admission check over the last published immutable snapshot.
     * Before the first load/mutation the snapshot is empty so every command
     * reads as denied; revocations bump a generation that invalidates any
     * stale grant record even if an old grants file reappears.
     */
    fun isCommandGrantedSnapshot(
        ref: PackRef,
        manifest: PackManifest,
        command: String,
    ): Boolean {
        val snapshot = published
        if (snapshot.stateUnreadable) return false
        val packKey = ref.id.value
        val commandScope = scopeKey(packKey, command)
        if (packKey in snapshot.undurable || commandScope in snapshot.undurable) return false
        val entry = snapshot.entries[packKey]?.get(command) ?: return false
        if (!bindingMatches(entry, ref, manifest, command)) return false
        return entry.generation > revokedGeneration(snapshot.revocations, packKey, command)
    }

    /**
     * Read-only grant view for `get_mcp_permissions`. Takes this store's lock
     * and loads persisted state if needed; never called from manager stateLock.
     */
    fun view(ref: PackRef, manifest: PackManifest, command: String): CommandGrantView =
        synchronized(lock) {
            try {
                loadLocked()
                publishLocked()
                val snapshot = published
                if (snapshot.stateUnreadable) {
                    return@synchronized CommandGrantView(
                        false,
                        "COMMAND_GRANT_STORE_UNAVAILABLE",
                    )
                }
                if (manifest.commandByName(command) == null) {
                    return@synchronized CommandGrantView(false, "COMMAND_NOT_DECLARED")
                }
                val packKey = ref.id.value
                val commandScope = scopeKey(packKey, command)
                if (packKey in snapshot.undurable || commandScope in snapshot.undurable) {
                    return@synchronized CommandGrantView(false, "COMMAND_GRANT_REVOKED")
                }
                val entry = snapshot.entries[packKey]?.get(command)
                    ?: return@synchronized CommandGrantView(false, null)
                if (!bindingMatches(entry, ref, manifest, command)) {
                    return@synchronized CommandGrantView(
                        false,
                        "COMMAND_GRANT_BINDING_MISMATCH",
                    )
                }
                if (entry.generation <= revokedGeneration(snapshot.revocations, packKey, command)) {
                    return@synchronized CommandGrantView(false, "COMMAND_GRANT_REVOKED")
                }
                CommandGrantView(true, null)
            } finally {
                publishLocked()
            }
        }

    /**
     * Grants/revokes one declared command for the current installation
     * identity. Returns false on any validation or storage failure; a failed
     * enable never leaves a grant in memory, and never leaves one in the
     * grants file that a restart would honor: when the denial of the scope
     * cannot be cleared after the grant record was written, a tombstone, a
     * journal revocation or an overflow entry that denies the command is put
     * back before false is returned; when none of them can be written, the
     * store is closed as a whole first, see [lockStoreUnavailableLocked].
     * Revocation is durable through the journal-first fail-closed ladder and
     * throws `PackException(IO_FAILED)` only when no durable record (the
     * tombstone and the overflow file included) could be written; the command
     * stays denied in-process. A revocation that only the grants file, or its
     * deletion, could have carried is not reported as durable either: it
     * closes the store and fails with the same red card, because the file as
     * it is now is all that a rewrite or a deletion changes.
     *
     * An explicit grant lifts the denial of its command only. When it lifts a
     * pack-wide denial, the other declared commands of the pack keep a denial
     * of their own and their earlier records are not carried forward, see
     * [liftDenialsForGrantLocked].
     */
    fun setCommandEnabled(
        ref: PackRef,
        manifest: PackManifest,
        command: String,
        enabled: Boolean,
    ): Boolean {
        if (manifest.commandByName(command) == null) return false
        return synchronized(lock) {
            try {
                loadLocked()
                if (stateUnreadable) return@synchronized false
                val packKey = ref.id.value
                val commandScope = scopeKey(packKey, command)
                if (!enabled) {
                    val hasEntry = entries[packKey]?.containsKey(command) == true
                    if (!hasEntry && commandScope !in undurableScopes) {
                        return@synchronized true
                    }
                    revokeScopeLocked(commandScope, packKey, command)
                    return@synchronized true
                }
                val permissionHash = manifest.permissions.digest()
                val mappingDigest = packCommandMappingDigest(manifest, command)
                val previousPack = entries[packKey]
                val existing = previousPack?.get(command)
                if (existing == null && (previousPack?.size ?: 0) >= MAX_COMMANDS_PER_PACK) {
                    return@synchronized false
                }
                val activeExisting = existing?.takeIf {
                    it.generation > revokedGeneration(revocations, packKey, command)
                }
                val generation = if (activeExisting != null) {
                    activeExisting.generation
                } else {
                    val floor = maxOf(
                        revokedGeneration(revocations, packKey, command),
                        existing?.generation ?: 0L,
                    )
                    // A saturated revocation leaves no generation above it.
                    // Refuse the grant rather than persist an overflowed
                    // (negative) generation that is honored nowhere.
                    if (floor == Long.MAX_VALUE) return@synchronized false
                    floor + 1L
                }
                // A pack-wide denial is about to be lifted for this command
                // alone. The pack's other records, loaded from the grants
                // file, were denied along with the pack and are not granted
                // with it: the grant starts a fresh record of the pack that
                // holds the granted command only. Without a pack-wide denial
                // the pack's records are carried forward as before.
                val packWideDenied = packKey in tombstonedScopes || packKey in overflowScopes
                val packEntries = if (packWideDenied) {
                    LinkedHashMap<String, Entry>().also { entries[packKey] = it }
                } else {
                    previousPack ?: LinkedHashMap<String, Entry>().also {
                        entries[packKey] = it
                    }
                }
                packEntries[command] = Entry(
                    revision = ref.revision.value,
                    epoch = ref.epoch,
                    permissionHash = permissionHash,
                    mappingDigest = mappingDigest,
                    generation = generation,
                )
                try {
                    persistMainLocked()
                } catch (_: Exception) {
                    // The pack's record goes back to what it was: the fresh
                    // record of a pack-wide-denied pack is dropped, a carried
                    // record keeps its other commands and loses this one.
                    if (previousPack == null) {
                        entries.remove(packKey)
                    } else {
                        entries[packKey] = previousPack
                    }
                    restoreEntryLocked(packKey, command, existing)
                    return@synchronized false
                }
                // Explicit grant clears the denial of this pack & command
                // scope; otherwise the grant would silently die. The grant
                // record is written first on purpose: until the denial is
                // cleared the file that holds it still denies the command
                // after a restart, so a crash or a failure between the two
                // writes can only leave the command denied, never granted.
                val cleared = denialScopesLocked(packKey, commandScope)
                if (cleared.isNotEmpty()) {
                    val denials = DenialRecords(
                        tombstoned = tombstonedScopes.toSet(),
                        overflow = overflowScopes.toSet(),
                        undurable = undurableScopes.toSet(),
                    )
                    try {
                        liftDenialsForGrantLocked(packKey, command, manifest, cleared)
                    } catch (_: Exception) {
                        // The grant record is already in the grants file and
                        // the failed clear may have dropped a denial file from
                        // disk (the scopes are denied again in memory, but
                        // nothing may be written there yet). Left like this
                        // the grants file would hold the newest record of the
                        // command with nothing left that denies it after a
                        // restart. The denials go back to what they were and a
                        // record that denies the command is made durable
                        // before the grant is reported as refused.
                        tombstonedScopes.clear()
                        tombstonedScopes.addAll(denials.tombstoned)
                        overflowScopes.clear()
                        overflowScopes.addAll(denials.overflow)
                        undurableScopes.clear()
                        undurableScopes.addAll(denials.undurable)
                        denyFailedGrantLocked(packKey, command, existing, cleared)
                        return@synchronized false
                    }
                }
                undurableScopes.remove(packKey)
                undurableScopes.remove(commandScope)
                true
            } finally {
                publishLocked()
            }
        }
    }

    /**
     * The denial files as they were before an explicit grant tried to clear
     * them, so that a failed clear can put them back in memory.
     */
    private class DenialRecords(
        val tombstoned: Set<String>,
        val overflow: Set<String>,
        val undurable: Set<String>,
    )

    /**
     * The pack-wide and the command scope among the two that a denial file
     * holds (in memory, which mirrors the files while the state is readable).
     */
    private fun denialScopesLocked(packKey: String, commandScope: String): List<String> =
        buildList {
            if (packKey in tombstonedScopes || packKey in overflowScopes) add(packKey)
            if (commandScope in tombstonedScopes || commandScope in overflowScopes) {
                add(commandScope)
            }
        }

    /**
     * Clears the denials in [cleared] for an explicit grant whose record is
     * already in the grants file, and leaves in place every denial that the
     * grant does not lift. Runs with the store's lock held; throws when a
     * file cannot be written, in which case the caller restores the denials
     * in memory from before the call and makes the refusal of the grant
     * durable.
     *
     * 1. When a pack-wide denial is lifted, every other declared command of
     *    the pack gets a denial scope of its own, written to the tombstone
     *    file or, when that file cannot hold them or be written, to the
     *    overflow file ([persistCarriedDenialsLocked]). This is written
     *    before any denial is cleared, so the other commands stay denied in
     *    a file of their own by the time the pack-wide denial is gone, an
     *    older copy of the grants file that still holds their records
     *    included.
     * 2. The scopes in [cleared] leave the tombstone file and the overflow
     *    file, the tombstone first and the overflow file last, so that a
     *    file still denying the command is the last one to change: a crash or
     *    a failure in between leaves the command denied.
     */
    private fun liftDenialsForGrantLocked(
        packKey: String,
        command: String,
        manifest: PackManifest,
        cleared: List<String>,
    ) {
        if (packKey in cleared) {
            val grantedScope = scopeKey(packKey, command)
            val carried = manifest.commands.asSequence()
                .map { scopeKey(packKey, it.name) }
                .filter { it != grantedScope && it !in tombstonedScopes && it !in overflowScopes }
                .distinct()
                .toList()
            if (carried.isNotEmpty()) persistCarriedDenialsLocked(carried)
        }
        val fromTombstone = cleared.filter { tombstonedScopes.remove(it) }
        if (fromTombstone.isNotEmpty()) persistTombstoneLocked()
        val fromOverflow = cleared.filter { overflowScopes.remove(it) }
        if (fromOverflow.isNotEmpty()) persistOverflowLocked()
    }

    /**
     * Gives every scope in [scopes] a durable denial: in the tombstone file
     * while that file can hold them, else in the overflow file. Memory is
     * changed first and written afterwards, and put back when the write
     * fails.
     *
     * @throws IllegalStateException when neither file can hold the scopes or
     * be written; they are then denied nowhere new.
     */
    private fun persistCarriedDenialsLocked(scopes: List<String>) {
        if (tombstonedScopes.size + scopes.size <= MAX_SCOPES) {
            tombstonedScopes.addAll(scopes)
            val written = runCatching { persistTombstoneLocked() }.isSuccess
            if (written) {
                undurableScopes.addAll(scopes)
                return
            }
            tombstonedScopes.removeAll(scopes.toSet())
        }
        if (overflowScopes.size + scopes.size <= MAX_SCOPES) {
            overflowScopes.addAll(scopes)
            val written = runCatching { persistOverflowLocked() }.isSuccess
            if (written) {
                undurableScopes.addAll(scopes)
                return
            }
            overflowScopes.removeAll(scopes.toSet())
        }
        throw IllegalStateException("no command denial file can hold the pack's other commands")
    }

    /**
     * Makes the refusal of a grant durable. The grant record has been written
     * to the grants file, the denial of the scopes could not be cleared, and
     * that failed clear may have removed a denial file from disk. The command
     * must stay denied after a restart although the grants file now holds a
     * grant record for it.
     *
     * The scopes are denied in memory again when this is called. In order:
     *
     * 1. the tombstone is written once more, which puts the previous file
     *    back in place. It denies the refused grant only when it holds every
     *    cleared scope;
     * 2. failing that, the journal records a revocation for the cleared
     *    scopes. Its generation is taken while memory still holds the refused
     *    grant, so the revocation outranks the grant record on disk exactly as
     *    it outranks a revoked one, and an older grants-file copy cannot
     *    outrank it either;
     * 3. failing both, the cleared scopes are recorded in the overflow file
     *    and it is written. Like a journal entry it stands against an older
     *    copy of the grants file; a full overflow file is written beyond its
     *    capacity so that the next start rejects it and fails the store
     *    closed;
     * 4. failing all three, the store is closed as a whole
     *    ([lockStoreUnavailableLocked]): the lockout marker is written, or
     *    else a full denial file is written past its capacity, so that the
     *    grant record now in the grants file is honored nowhere after a
     *    restart, an older copy of the file brought back included;
     * 5. the records of the cleared scopes are dropped from memory and the
     *    grants file is written from memory, which takes the refused grant out
     *    of the present file, or else the file is deleted. This alone cannot
     *    stand against an older copy of the file, which is why the store is
     *    closed first.
     *
     * The refused grant leaves memory unless step 1, 2 or 3 succeeds, in
     * which case it is kept behind the denial that was just made durable; the
     * command stays denied in this process whatever the outcome here.
     */
    private fun denyFailedGrantLocked(
        packKey: String,
        command: String,
        existing: Entry?,
        cleared: List<String>,
    ) {
        undurableScopes.addAll(cleared)
        val tombstoneRestored = runCatching { persistTombstoneLocked() }.isSuccess
        if ((tombstoneRestored && cleared.all { it in tombstonedScopes }) ||
            journalFailedGrantLocked(packKey, command, cleared)
        ) {
            restoreEntryLocked(packKey, command, existing)
            return
        }
        if (persistOverflowDenialLocked(cleared, beyondCapacityWhenFull = true)) {
            restoreEntryLocked(packKey, command, existing)
            return
        }
        // No denial record of the scopes could be written. What follows only
        // changes the grants file as it is now.
        lockStoreUnavailableLocked()
        if (packKey in cleared) {
            entries.remove(packKey)
        } else {
            val packEntries = entries[packKey]
            if (packEntries != null) {
                packEntries.remove(command)
                if (packEntries.isEmpty()) entries.remove(packKey)
            }
        }
        if (runCatching { persistMainLocked() }.isFailure) {
            file.delete()
        }
    }

    /**
     * Journals a revocation for every scope in [cleared] of a grant that was
     * refused, see [denyFailedGrantLocked]. Memory must still hold the refused
     * grant when this is called. When the pack-wide scope is among them it is
     * retried on its own, so a journal with room for one more scope still
     * takes the revocation that outranks every record of the pack.
     *
     * @return whether the journal now outranks the refused grant. The journal
     * is left as it was when it does not.
     */
    private fun journalFailedGrantLocked(
        packKey: String,
        command: String,
        cleared: List<String>,
    ): Boolean {
        val attempts = if (packKey in cleared) {
            listOf(cleared, listOf(packKey)).distinct()
        } else {
            listOf(cleared)
        }
        attempts.forEach { scopes ->
            val previous = scopes.associateWith { revocations[it] }
            scopes.forEach { scope ->
                revocations[scope] = nextRevocationGenerationLocked(
                    scope,
                    packKey,
                    if (scope == packKey) null else command,
                )
            }
            try {
                persistRevocationsLocked()
                return true
            } catch (_: Exception) {
                previous.forEach { (scope, generation) ->
                    if (generation == null) {
                        revocations.remove(scope)
                    } else {
                        revocations[scope] = generation
                    }
                }
            }
        }
        return false
    }

    /**
     * Called after import/disable/enable/upgrade/uninstall: the pack-wide
     * revocation generation is bumped and every command grant of the pack is
     * removed so a reinstalled/upgraded pack cannot inherit an old grant.
     */
    fun removePack(id: PackId) {
        synchronized(lock) {
            try {
                loadLocked()
                val packKey = id.value
                val hasEntries = !entries[packKey].isNullOrEmpty()
                val hasUndurable = packKey in undurableScopes ||
                    packKey in tombstonedScopes ||
                    packKey in overflowScopes
                if (hasEntries || hasUndurable) {
                    revokeScopeLocked(packKey, packKey, null)
                }
            } finally {
                publishLocked()
            }
        }
    }

    private fun restoreEntryLocked(packKey: String, command: String, existing: Entry?) {
        val packEntries = entries[packKey] ?: return
        if (existing == null) {
            packEntries.remove(command)
        } else {
            packEntries[command] = existing
        }
        if (packEntries.isEmpty()) entries.remove(packKey)
    }

    private fun bindingMatches(
        entry: Entry,
        ref: PackRef,
        manifest: PackManifest,
        command: String,
    ): Boolean {
        if (entry.revision != ref.revision.value) return false
        if (entry.epoch != ref.epoch) return false
        if (entry.permissionHash != manifest.permissions.digest()) return false
        return entry.mappingDigest == packCommandMappingDigest(manifest, command)
    }

    private fun revokedGeneration(
        revocations: Map<String, Long>,
        packKey: String,
        command: String,
    ): Long = maxOf(
        revocations[packKey] ?: 0L,
        revocations[scopeKey(packKey, command)] ?: 0L,
    )

    private fun scopeKey(packKey: String, command: String): String = "$packKey/$command"

    /**
     * Generation recorded for the revocation of [scopeKey]: one above the
     * highest grant record the revocation has to outrank, never merely one
     * above the scope's previous journal entry.
     *
     * A re-grant after an earlier revocation is written with a generation
     * above that revocation (`setCommandEnabled`), and that generation is
     * derived from the pack-wide and the command scope alike. A grant record
     * can therefore carry a generation larger than `previous + 1` of the
     * scope being revoked, and revoking it with only `previous + 1` would
     * leave the record "newer" than the journal: the stale grants file left
     * behind by a failing main write, or an older copy restored over it,
     * would then resurrect the revoked command after a restart.
     *
     * No grant record of a command is ever written more than one generation
     * above the pack-wide or its own command-scope journal entry. The
     * revocation is therefore raised above the previous journal entries of
     * both scopes and above the records still held in memory, which outruns
     * every record the revocation covers — including a record that already
     * left memory through a revoke that could not be journalled and that an
     * older grants-file copy can bring back:
     *
     * - pack-wide: the pack's previous entry, its command-scope entries and
     *   the records of the pack still in memory;
     * - single command: the command scope's previous entry, the pack-wide
     *   entry and the command's record still in memory.
     *
     * Saturates at [Long.MAX_VALUE] instead of overflowing: a negative
     * generation is dropped when the journal is loaded, which would lose the
     * revocation altogether.
     */
    private fun nextRevocationGenerationLocked(
        scopeKey: String,
        packKey: String,
        command: String?,
    ): Long {
        var floor = revocations[scopeKey] ?: 0L
        if (command == null) {
            entries[packKey]?.values?.forEach { floor = maxOf(floor, it.generation) }
            // Pack ids contain no '/', so this prefix matches exactly the
            // command scopes of this pack.
            val commandScopePrefix = "$packKey/"
            revocations.forEach { (scope, generation) ->
                if (scope.startsWith(commandScopePrefix)) floor = maxOf(floor, generation)
            }
        } else {
            revocations[packKey]?.let { floor = maxOf(floor, it) }
            entries[packKey]?.get(command)?.generation?.let { floor = maxOf(floor, it) }
        }
        return if (floor == Long.MAX_VALUE) Long.MAX_VALUE else floor + 1L
    }

    /**
     * Journal-first fail-closed ladder: journal, overflow file, grants file,
     * destructive delete of the grants file, tombstone; a red card when
     * nothing could be recorded.
     *
     * The journal is the record that outranks every copy of the grants file.
     * When it did not record the revocation — its write failed, or the state
     * is unreadable and it was not consulted — the grants file and its
     * deletion only take the grant out of the file as it is now, and an older
     * copy of the grants file brought back later still holds it unless a
     * journal entry outranks it or a tombstone or overflow entry denies the
     * scope. So a denial file takes the scope first, before anything else
     * changes, unless one already denies it, see
     * [recordUnjournalledDenialLocked]. When neither the journal nor a denial
     * file records the revocation, the store is closed as a whole before the
     * grants file is changed, see [lockStoreUnavailableLocked]; a ladder that
     * then ends with the grants file, or its deletion, as the only change
     * fails with the red card instead of reporting the revocation as durable.
     *
     * One case leaves that order: a journal that is full and holds no entry of
     * this scope can never record the revocation. For such a scope the
     * tombstone stands in for the journal and is the durable record, see
     * [revokeScopeWithoutJournalSlotLocked].
     */
    private fun revokeScopeLocked(scopeKey: String, packKey: String, command: String?) {
        var durable = false
        var failure: Exception? = null
        // The journal is full and holds no entry of this scope: it has no
        // slot for the revocation and never will.
        var journalCannotRecord = false
        var journalled = false
        if (!stateUnreadable) {
            val previous = revocations[scopeKey]
            journalCannotRecord = previous == null && revocations.size >= MAX_SCOPES
            revocations[scopeKey] = nextRevocationGenerationLocked(scopeKey, packKey, command)
            try {
                persistRevocationsLocked()
                durable = true
                journalled = true
            } catch (error: Exception) {
                failure = error
                if (previous == null) {
                    revocations.remove(scopeKey)
                } else {
                    revocations[scopeKey] = previous
                }
            }
        }
        if (command == null) {
            entries.remove(packKey)
        } else {
            val packEntries = entries[packKey]
            if (packEntries != null) {
                packEntries.remove(command)
                if (packEntries.isEmpty()) entries.remove(packKey)
            }
        }
        if (journalCannotRecord) {
            revokeScopeWithoutJournalSlotLocked(scopeKey, failure)
            return
        }
        // Whether a denial file denies the scope: from now on, or from before.
        // Only such a record, or the journal, stands against an older copy of
        // the grants file.
        var denialRecorded = false
        if (!journalled) {
            // Best effort: the ladder below stands as it is whether or not
            // this succeeds.
            denialRecorded = recordUnjournalledDenialLocked(scopeKey)
        }
        if (!journalled && !denialRecorded) {
            // Neither the journal nor a denial file records the revocation.
            // The steps below change the grants file as it is now and nothing
            // else, and an older copy of the file brought back later would
            // hold the command with nothing that denies it. The store is
            // closed before the grants file is touched, so that no moment
            // exists in which that file has changed and nothing on disk says
            // why the command must stay denied. The ladder below stands as it
            // is whether or not this succeeds.
            lockStoreUnavailableLocked()
        }
        if (!durable) {
            try {
                persistMainLocked()
                durable = true
            } catch (error: Exception) {
                failure = error
            }
        } else {
            runCatching { persistMainLocked() }
        }
        if (!durable && file.delete()) {
            durable = true
        }
        if (durable) {
            if (!journalled && !denialRecorded) {
                // The revocation reached the grants file as it is now and
                // nothing else: a record that stands against every copy of
                // the file could not be written. The scope stays denied in
                // this process, and the store is closed rather than left
                // honoring a record that an older copy of the file brings
                // back. Closing it was tried before the grants file was
                // changed; this is the second attempt, for a marker that
                // could not be written then.
                lockStoreUnavailableLocked()
                undurableScopes.add(scopeKey)
                throw PackException(
                    revocationFailureDiagnostic(scopeKey, noRecordAgainstOlderCopy = true),
                    failure,
                )
            }
            undurableScopes.remove(scopeKey)
            // A tombstoned scope stays tombstoned, in memory and in the
            // tombstone file alike, until an explicit grant clears both.
            // Dropping it from memory here while the file keeps it let a later
            // explicit grant succeed in this process (the scope was no longer
            // tombstoned in memory, so the file was not rewritten) and be
            // denied again by the stale file after the next restart. The
            // write-tool store keeps its tombstones the same way.
            return
        }
        tombstonedScopes.add(scopeKey)
        try {
            if (tombstoneUnreadable) {
                // Writing the set held in memory would replace the rejected
                // file with a valid one that no longer denies the scopes the
                // rejected file stood for.
                throw java.io.IOException("command tombstone file is unreadable")
            }
            persistTombstoneLocked()
            undurableScopes.add(scopeKey)
            return
        } catch (error: Exception) {
            failure = error
            tombstonedScopes.remove(scopeKey)
        }
        // The tombstone could not be written and the failed write may have
        // removed the tombstone file from disk. The overflow file denies the
        // scope where it still can; the red card follows either way.
        val overflowRecorded = scopeKey in overflowScopes ||
            persistOverflowDenialLocked(listOf(scopeKey), beyondCapacityWhenFull = true)
        if (!journalled && !overflowRecorded && !stateUnreadable) {
            // Not one record that stands against an older copy of the grants
            // file could be written (an overflow file written past its
            // capacity counts as one and has set the state unreadable). The
            // store is closed instead; what the grants file holds is all that
            // is left otherwise.
            lockStoreUnavailableLocked()
        }
        undurableScopes.add(scopeKey)
        throw PackException(
            revocationFailureDiagnostic(scopeKey, noRecordAgainstOlderCopy = !journalled && !overflowRecorded),
            failure,
        )
    }

    /**
     * The red card of a revocation that the ladder could not record where it
     * tried to. The message says what now stands against the grant: the store
     * closed as a whole, when it is; when [noRecordAgainstOlderCopy] is set
     * and the store is not closed, neither a journal entry nor a denial file
     * nor the closed store stands against an older copy of the grants file;
     * otherwise the text stays as it was.
     */
    private fun revocationFailureDiagnostic(
        scopeKey: String,
        noRecordAgainstOlderCopy: Boolean,
    ): PackDiagnostic = PackDiagnostic(
        code = PackErrorCode.IO_FAILED,
        message = when {
            stateUnreadable -> "扩展包 $scopeKey 的命令授权撤销无法由持久拒绝记录承载，命令授权库已整体关闭，修复后需重新授权"
            noRecordAgainstOlderCopy -> "扩展包 $scopeKey 的命令授权撤销无法由持久拒绝记录承载，命令授权库亦无法整体关闭，重启后旧授权副本可能复活"
            else -> "扩展包 $scopeKey 的命令授权撤销未能落盘，撤销毒标记亦写入失败，重启后旧授权可能复活"
        },
        path = scopeKey,
    )

    /**
     * Records the denial that stands in for a journal entry the journal did
     * not record ([revokeScopeLocked]): the grants file and its deletion only
     * take the grant out of the file as it is now, an older copy of the file
     * brought back later still holds it.
     *
     * The overflow file takes the scope while it has room, else the tombstone
     * file while it has room. Neither file is written past its capacity here,
     * since the grants file may still take the revocation; a file that is
     * rejected is never written.
     *
     * @return whether a denial file now denies the scope, also when one did
     * before this call. False when the caller must not count the revocation as
     * recorded by anything but the grants file, see
     * [lockStoreUnavailableLocked].
     */
    private fun recordUnjournalledDenialLocked(scopeKey: String): Boolean {
        if (scopeKey in tombstonedScopes || scopeKey in overflowScopes) return true
        if (persistOverflowDenialLocked(listOf(scopeKey), beyondCapacityWhenFull = false)) return true
        if (tombstoneUnreadable || tombstonedScopes.size >= MAX_SCOPES) return false
        tombstonedScopes.add(scopeKey)
        val written = runCatching { persistTombstoneLocked() }.isSuccess
        if (!written) {
            tombstonedScopes.remove(scopeKey)
            return false
        }
        undurableScopes.add(scopeKey)
        return true
    }

    /**
     * Revokes [scopeKey] when the full journal holds no entry for it and
     * never will, see [revokeScopeLocked]. The revocation has left memory by
     * now.
     *
     * The tombstone is the record that denies the scope across restarts, an
     * older copy of the grants file included, so it is written first. The
     * grants file is only tidied up afterwards and is never destroyed for
     * it: losing the other grants would not make the revoked one safer.
     *
     * When not even the tombstone can be written, because it is full or its
     * write fails, the overflow file records the scope: an older copy of the
     * grants file is denied by it too. When that cannot be written either,
     * the store is closed as a whole first ([lockStoreUnavailableLocked]):
     * nothing else would stand against an older copy of the grants file. The
     * grant is also taken out of the present grants file where that is still
     * possible (rewritten, else deleted, as in the rest of the ladder), the
     * scope stays denied in this process and the failure is reported with the
     * red card. The state is never rebuilt from memory when the tombstone or
     * the overflow file was rejected.
     *
     * @param journalFailure the journal write that failed for want of a free
     * slot. It is attached to the cause of the red card when the tombstone
     * cannot be written either.
     */
    private fun revokeScopeWithoutJournalSlotLocked(
        scopeKey: String,
        journalFailure: Exception?,
    ) {
        tombstonedScopes.add(scopeKey)
        val tombstoneFailure = try {
            persistTombstoneLocked()
            null
        } catch (error: Exception) {
            tombstonedScopes.remove(scopeKey)
            error
        }
        if (tombstoneFailure == null) {
            undurableScopes.add(scopeKey)
            runCatching { persistMainLocked() }
            return
        }
        // The failed write may have removed the tombstone file from disk.
        val overflowRecorded = persistOverflowDenialLocked(
            listOf(scopeKey),
            beyondCapacityWhenFull = true,
        )
        if (!overflowRecorded && !stateUnreadable) {
            // No record that stands against an older copy of the grants file
            // (an overflow file written past its capacity counts as one and
            // has set the state unreadable). The store is closed before the
            // grants file is touched.
            lockStoreUnavailableLocked()
        }
        if (runCatching { persistMainLocked() }.isFailure) {
            file.delete()
        }
        undurableScopes.add(scopeKey)
        if (journalFailure != null) tombstoneFailure.addSuppressed(journalFailure)
        throw PackException(
            revocationFailureDiagnostic(scopeKey, noRecordAgainstOlderCopy = !overflowRecorded),
            tombstoneFailure,
        )
    }

    /**
     * Closes the store as a whole when a revocation could not be recorded by
     * any durable denial record: the journal did not take it, and neither the
     * tombstone nor the overflow file holds the scope. The grants file and
     * its deletion are then all that is left, and they only change the copy of
     * the file that exists now: an older copy brought back later would hold
     * the revoked command with nothing that denies it. Rather than report
     * such a revocation as durable, or fail with a red card that nothing on
     * disk backs, the store is closed: nothing is granted and nothing can be
     * granted from then on, in this process and after every restart, until the
     * state is repaired by hand.
     *
     * In order:
     *
     * 1. the lockout marker ([unavailableFile]) is written next to the grants
     *    file, through the same writer as the grants file. Its presence alone
     *    closes the store at the next start, whatever it holds, see
     *    [loadFromDiskLocked]. The store never removes or rewrites it. What
     *    is found in its place when the write fails — a directory, which the
     *    writer does not replace — closes the store the same way, here and
     *    now;
     * 2. when the marker cannot be written either, a file bounded by
     *    [MAX_SCOPES] that is already full is written with one scope more than
     *    it may hold. The next start rejects such a file as a whole and fails
     *    the store closed, so it stands in for the marker. Only a full file is
     *    written: a file with room left may still record a later denial, and
     *    a rejected file, whose scopes are unknown, is never written from the
     *    incomplete set held in memory.
     *
     * The state counts as unreadable in this process as soon as either
     * succeeds, and at once when it already does.
     *
     * @return whether the store is closed. False only when nothing at all
     * could be written: neither the marker nor a full file past its capacity.
     * The revocation is then denied in this process alone.
     */
    private fun lockStoreUnavailableLocked(): Boolean {
        if (stateUnreadable) return true
        val markerWritten = tryWriteLocked(unavailableFile, UNAVAILABLE_TEXT)
        if (markerWritten || unavailableFile.exists()) {
            stateUnreadable = true
            return true
        }
        if (!writeFullDenialFilePastCapacityLocked()) return false
        stateUnreadable = true
        return true
    }

    /**
     * One write of [lockStoreUnavailableLocked] or
     * [writeFullDenialFilePastCapacityLocked]. A failed write is reported as
     * false; an [Error] is not caught, so a process going down during the
     * write does not go on as if the write had merely failed.
     */
    private fun tryWriteLocked(target: File, content: String): Boolean = try {
        writeContent(target, content)
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Second way of closing the store for [lockStoreUnavailableLocked]: writes
     * the journal, the tombstone or the overflow file past [MAX_SCOPES] when
     * it holds every scope it may. The entries held in memory are written as
     * they are, plus one scope that no pack can have; the next start rejects
     * the file for its size alone. Memory is left as it was: the scope added
     * on disk is a marker, not a denial, and [stateUnreadable] stands for the
     * file from here on.
     *
     * @return whether such a file was written.
     */
    private fun writeFullDenialFilePastCapacityLocked(): Boolean {
        if (revocations.size >= MAX_SCOPES) {
            val lockoutScope = lockoutScopeLocked(revocations.keys)
            val written = tryWriteLocked(
                revocationFile,
                buildJsonObject {
                    putJsonObject("revocations") {
                        revocations.forEach { (scope, generation) ->
                            put(scope, generation)
                        }
                        put(lockoutScope, 1L)
                    }
                }.toString(),
            )
            if (written) return true
        }
        if (!tombstoneUnreadable && tombstonedScopes.size >= MAX_SCOPES) {
            if (tryWriteLocked(tombstoneFile, denialFilePastCapacityText(tombstonedScopes))) {
                return true
            }
        }
        if (!overflowUnreadable && overflowScopes.size >= MAX_SCOPES) {
            if (tryWriteLocked(overflowFile, denialFilePastCapacityText(overflowScopes))) {
                return true
            }
        }
        return false
    }

    /**
     * The tombstone's and the overflow file's wire format with every scope of
     * [scopes] and one scope more than the file may hold.
     */
    private fun denialFilePastCapacityText(scopes: Set<String>): String {
        val beyond = scopes + lockoutScopeLocked(scopes)
        return buildJsonObject {
            put("scopes", buildJsonArray {
                beyond.sorted().forEach { add(JsonPrimitive(it)) }
            })
        }.toString()
    }

    /**
     * A scope for a file written past its capacity that no pack has: pack ids
     * are lower-case ASCII labels, so this one, bracketed and with capitals,
     * matches none of them. It differs from every scope of [scopes] as well.
     */
    private fun lockoutScopeLocked(scopes: Collection<String>): String {
        var candidate = LOCKOUT_SCOPE
        var suffix = 0
        while (candidate in scopes) {
            candidate = "$LOCKOUT_SCOPE${++suffix}"
        }
        return candidate
    }

    private fun publishLocked() {
        val entryCopy = LinkedHashMap<String, Map<String, Entry>>(entries.size)
        entries.forEach { (packKey, packEntries) ->
            if (packEntries.isNotEmpty()) {
                entryCopy[packKey] = LinkedHashMap(packEntries)
            }
        }
        published = PublishedState(
            entries = entryCopy,
            revocations = HashMap(revocations),
            undurable = undurableScopes.toSet(),
            stateUnreadable = stateUnreadable,
        )
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        loadFromDiskLocked()
        publishLocked()
    }

    /**
     * Loads the lockout marker, the journal, the tombstone and the overflow
     * file in full or not at all. The last three are bounded by [MAX_SCOPES],
     * which covers every legal scope; a larger file, or one holding a record
     * that cannot be read, makes the whole state unreadable. A record must
     * never be skipped: a dropped journal entry or denial scope is a revoked
     * command handed back to the grants file.
     *
     * The lockout marker closes the state as soon as anything exists at its
     * path, whatever that is: it was written because a revocation could not be
     * recorded any other way, so the records read below may hold a grant that
     * nothing on disk denies.
     */
    private fun loadFromDiskLocked() {
        if (unavailableFile.exists()) {
            stateUnreadable = true
        }
        if (revocationFile.isFile) {
            try {
                val root = Json.parseToJsonElement(
                    revocationFile.readText(Charsets.UTF_8)
                ).jsonObject
                val journal = root["revocations"] as? JsonObject
                    ?: throw IllegalArgumentException("missing revocations")
                if (journal.size > MAX_SCOPES) {
                    throw IllegalArgumentException("revocation journal too large")
                }
                journal.forEach { (scope, value) ->
                    val generation = (value as? JsonPrimitive)?.content?.toLongOrNull()
                    if (generation == null || generation <= 0L) {
                        throw IllegalArgumentException("malformed revocation generation")
                    }
                    revocations[scope] = generation
                }
            } catch (_: Exception) {
                // Fail closed: revocations are unknown, so no grant is honored
                // and the journal is never rebuilt from a partial state.
                revocations.clear()
                stateUnreadable = true
            }
        }
        if (tombstoneFile.isFile) {
            try {
                val root = Json.parseToJsonElement(
                    tombstoneFile.readText(Charsets.UTF_8)
                ).jsonObject
                val scopes = root["scopes"] as? JsonArray
                    ?: throw IllegalArgumentException("missing scopes")
                if (scopes.size > MAX_SCOPES) {
                    throw IllegalArgumentException("tombstone too large")
                }
                scopes.forEach { element ->
                    val scope = (element as? JsonPrimitive)?.content
                    if (scope.isNullOrBlank()) {
                        throw IllegalArgumentException("malformed tombstone scope")
                    }
                    tombstonedScopes += scope
                }
            } catch (_: Exception) {
                // Fail closed: the denied scopes are unknown, so no grant is
                // honored and the tombstone is never rebuilt from a partial
                // state.
                tombstonedScopes.clear()
                tombstoneUnreadable = true
                stateUnreadable = true
            }
        }
        if (overflowFile.isFile) {
            try {
                val root = Json.parseToJsonElement(
                    overflowFile.readText(Charsets.UTF_8)
                ).jsonObject
                val scopes = root["scopes"] as? JsonArray
                    ?: throw IllegalArgumentException("missing scopes")
                if (scopes.size > MAX_SCOPES) {
                    throw IllegalArgumentException("overflow too large")
                }
                scopes.forEach { element ->
                    val scope = (element as? JsonPrimitive)?.content
                    if (scope.isNullOrBlank()) {
                        throw IllegalArgumentException("malformed overflow scope")
                    }
                    overflowScopes += scope
                }
            } catch (_: Exception) {
                // Same rule as for the tombstone: the denied scopes are
                // unknown, so no grant is honored and the overflow file is
                // never rebuilt from a partial state.
                overflowScopes.clear()
                overflowUnreadable = true
                stateUnreadable = true
            }
        }
        undurableScopes.addAll(tombstonedScopes)
        undurableScopes.addAll(overflowScopes)
        if (!file.isFile) return
        try {
            val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            val packs = root["packs"] as? JsonObject
                ?: throw IllegalArgumentException("missing packs")
            packs.forEach pack@{ (packKey, value) ->
                if (entries.size >= MAX_PACKS) return@pack
                val packObj = value as? JsonObject ?: return@pack
                val loadedPack = LinkedHashMap<String, Entry>()
                packObj.forEach cmd@{ (command, entryValue) ->
                    if (loadedPack.size >= MAX_COMMANDS_PER_PACK) return@cmd
                    val obj = entryValue as? JsonObject ?: return@cmd
                    val revision = (obj["revision"] as? JsonPrimitive)?.content ?: return@cmd
                    val epoch = (obj["epoch"] as? JsonPrimitive)?.content?.toLongOrNull()
                        ?: return@cmd
                    val permissionHash = (obj["permissionHash"] as? JsonPrimitive)?.content
                        ?: return@cmd
                    val mappingDigest = (obj["mappingDigest"] as? JsonPrimitive)?.content
                        ?: return@cmd
                    val generation = (obj["generation"] as? JsonPrimitive)?.content?.toLongOrNull()
                        ?: return@cmd
                    if (generation <= 0L) return@cmd
                    loadedPack[command] = Entry(
                        revision = revision,
                        epoch = epoch,
                        permissionHash = permissionHash,
                        mappingDigest = mappingDigest,
                        generation = generation,
                    )
                }
                if (loadedPack.isNotEmpty()) entries[packKey] = loadedPack
            }
        } catch (_: Exception) {
            entries.clear()
            stateUnreadable = true
        }
    }

    private fun persistMainLocked() {
        val root = buildJsonObject {
            put("schemaVersion", 1)
            putJsonObject("packs") {
                entries.forEach { (packKey, packEntries) ->
                    if (packEntries.isEmpty()) return@forEach
                    putJsonObject(packKey) {
                        packEntries.forEach { (command, entry) ->
                            putJsonObject(command) {
                                put("revision", entry.revision)
                                put("epoch", entry.epoch)
                                put("permissionHash", entry.permissionHash)
                                put("mappingDigest", entry.mappingDigest)
                                put("generation", entry.generation)
                            }
                        }
                    }
                }
            }
        }
        writeContent(file, root.toString())
    }

    /**
     * Writes every journalled revocation. The file is only written when the
     * loader accepts it as a whole: a journal past [MAX_SCOPES] or holding a
     * generation the loader would reject throws before anything is written,
     * so the revocation falls back to the rest of the ladder (grants file,
     * its deletion, tombstone) instead of being "written" and lost at the
     * next start.
     */
    private fun persistRevocationsLocked() {
        check(revocations.size <= MAX_SCOPES) { "command revocation journal too large" }
        val root = buildJsonObject {
            putJsonObject("revocations") {
                revocations.forEach { (scope, generation) ->
                    check(generation > 0L) { "non-positive command revocation generation" }
                    put(scope, generation)
                }
            }
        }
        writeContent(revocationFile, root.toString())
    }

    /** Same whole-file rule as [persistRevocationsLocked] for the tombstone. */
    private fun persistTombstoneLocked() {
        check(tombstonedScopes.size <= MAX_SCOPES) { "command tombstone too large" }
        val root = buildJsonObject {
            put("scopes", buildJsonArray {
                tombstonedScopes.sorted().forEach { add(JsonPrimitive(it)) }
            })
        }
        writeContent(tombstoneFile, root.toString())
    }

    /**
     * Same whole-file rule and the same wire format as
     * [persistTombstoneLocked], for the overflow file.
     */
    private fun persistOverflowLocked() {
        check(overflowScopes.size <= MAX_SCOPES) { "command overflow too large" }
        writeContent(overflowFile, overflowText())
    }

    /**
     * Records the denial of every scope in [scopes] in the overflow file.
     *
     * The scopes join the ones the file already denies and the file is
     * written as a whole. When the file is full and [beyondCapacityWhenFull]
     * is set, it is written with one scope more than it may hold, past the
     * check that [persistOverflowLocked] applies, so that the next start
     * rejects it and fails the store closed rather than load a denial that
     * was dropped; the state then counts as unreadable in this process as
     * well. Without it a full file is left as it is and the scopes are not
     * recorded. A rejected overflow file is never written.
     *
     * @param beyondCapacityWhenFull for a revocation that has no other durable
     * record: failing the whole store closed is then the safer outcome.
     *
     * @return whether the overflow file now denies the scopes. False when the
     * file was rejected, is full, or its write failed; the scopes are then no
     * longer held for it in memory.
     */
    private fun persistOverflowDenialLocked(
        scopes: Collection<String>,
        beyondCapacityWhenFull: Boolean,
    ): Boolean {
        if (overflowUnreadable) return false
        val added = scopes.filter { overflowScopes.add(it) }
        val beyondCapacity = overflowScopes.size > MAX_SCOPES
        if (beyondCapacity && !beyondCapacityWhenFull) {
            added.forEach { overflowScopes.remove(it) }
            return false
        }
        val succeeded = runCatching {
            if (beyondCapacity) {
                writeContent(overflowFile, overflowText())
            } else {
                persistOverflowLocked()
            }
        }.isSuccess
        if (!succeeded) {
            added.forEach { overflowScopes.remove(it) }
            return false
        }
        if (beyondCapacity) stateUnreadable = true
        undurableScopes.addAll(scopes)
        return true
    }

    /** The overflow file's content: its scopes, sorted. */
    private fun overflowText(): String = buildJsonObject {
        put("scopes", buildJsonArray {
            overflowScopes.sorted().forEach { add(JsonPrimitive(it)) }
        })
    }.toString()

    private companion object {
        const val MAX_PACKS = 512
        const val MAX_COMMANDS_PER_PACK = 128

        /**
         * Bound of the journal, the tombstone and the overflow file: every
         * pack-wide scope plus every command scope of [MAX_PACKS] packs, so
         * each legal state loads in full. Anything beyond it is not
         * truncated: it fails the store closed.
         */
        const val MAX_SCOPES = MAX_PACKS + MAX_PACKS * MAX_COMMANDS_PER_PACK

        /** Content of the lockout marker, see [lockStoreUnavailableLocked]. */
        const val UNAVAILABLE_TEXT = "{\"unavailable\":true}"

        /**
         * Base of the scope that a denial file written past its capacity holds
         * in addition to its own, see [lockoutScopeLocked].
         */
        const val LOCKOUT_SCOPE = "[CommandGrantStoreUnavailable]"
    }
}

/**
 * Canonical digest of one command's declaration mapping: the command name,
 * its component id and every mapped `mcpTools` alias name sorted ascending,
 * hashed with SHA-256 (lower-case hex). A command grant is bound to this
 * digest so adding/removing/re-pointing an alias or changing the component
 * invalidates the old grant.
 */
internal fun packCommandMappingDigest(manifest: PackManifest, command: String): String {
    val componentId = manifest.commandByName(command)?.componentId ?: ""
    val aliases = manifest.mcpTools.asSequence()
        .filter { it.command == command }
        .map { it.name }
        .sorted()
        .toList()
    val canonical = buildString {
        append("pack-command-mapping/v1\n")
        append("command=").append(command).append('\n')
        append("component=").append(componentId).append('\n')
        append("tools=").append(aliases.joinToString(",")).append('\n')
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    return buildString(digest.size * 2) {
        digest.forEach { byte ->
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0x0f])
        }
    }
}
