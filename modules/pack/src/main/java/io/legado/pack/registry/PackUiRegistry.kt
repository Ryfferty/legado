package io.legado.pack.registry

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import io.legado.pack.api.immutableList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One host-visible UI mount: the declarative spec plus the registration
 * [PackRef] it was derived from. The host must start any interaction through
 * an invocation carrying [ref] (e.g. `PackEntryPoint.DirectCommand` with
 * `PackCaller.Host`) so a click on a stale mount — disabled, upgraded or
 * uninstalled pack — fails admission instead of being redirected to whatever
 * currently owns a similar declaration.
 */
data class PackUiEntry(
    val ref: PackRef,
    val spec: PackUiSpec,
) {
    val id: String get() = spec.id
    val packId: PackId get() = ref.id
    val kind: PackUiKind get() = spec.kind
}

/**
 * Immutable host-readable view of the UI mounts declared by the currently
 * registered packs. [version] mirrors the registration admission generation
 * the entries were derived from and never decreases while the source
 * registry keeps publishing.
 */
class PackUiSnapshot(
    val version: Long,
    entries: List<PackUiEntry>,
) {
    val entries: List<PackUiEntry> = immutableList(entries)

    init {
        require(version >= 0L) { "UI snapshot version must be >= 0" }
    }

    /** Entries of one pack, in declaration order (buttons, icons, bars, pages). */
    fun byPack(id: PackId): List<PackUiEntry> = entries.filter { it.packId == id }

    /** Entries of one mount kind across all packs, ordered by pack id. */
    fun byKind(kind: PackUiKind): List<PackUiEntry> = entries.filter { it.kind == kind }

    fun find(id: PackId, uiId: String): PackUiEntry? = byPack(id).firstOrNull { it.id == uiId }

    override fun equals(other: Any?): Boolean =
        other is PackUiSnapshot &&
            version == other.version &&
            entries == other.entries

    override fun hashCode(): Int = 31 * version.hashCode() + entries.hashCode()

    override fun toString(): String =
        "PackUiSnapshot(version=$version, mounts=${entries.size})"
}

/**
 * Read-only UI mount registry derived from [PackRegistry] snapshots.
 *
 * The registry is attached as a [PackRegistrationSink]: import, enable,
 * disable, uninstall and startup recovery all publish one atomic
 * registration snapshot, and each notification rebuilds the UI index from
 * manifest metadata alone. No package code is executed, no file is read and
 * no network I/O happens here — icons and pages are only referenced by
 * declarative paths, and the host resolves them lazily when it actually
 * renders. Uninstalling or disabling a pack therefore removes its mounts in
 * the same atomic step that removes its registration.
 *
 * This class never mutates the source registry; [attachTo] must be called
 * once and closed via [close] (or the handle contract of the source) when
 * the host tears down.
 *
 * Host surfaces that must react to mount changes should subscribe with
 * [addListener] instead of registering their own [PackRegistrationSink]:
 * listeners are invoked only after [current] has been replaced with the
 * snapshot they describe, so a listener can safely read [snapshot()] and
 * never observes the previous registration generation, regardless of sink
 * registration order in the source [PackRegistry].
 */
class PackUiRegistry : PackRegistrationSink, AutoCloseable {

    private val lock = ReentrantLock()
    private val listeners = CopyOnWriteArrayList<(PackUiSnapshot) -> Unit>()
    private var current = PackUiSnapshot(0L, emptyList())
    private var attachment: AutoCloseable? = null
    private var closed = false

    /**
     * Subscribes to published UI snapshots. The listener is called once
     * immediately with the current snapshot, then after every accepted
     * registration update — always with [snapshot] already published.
     *
     * The callback runs on the thread that published the registration (the
     * source registry's notification loop, i.e. while the source registry
     * lock is still held), so it must be fast and non-blocking and must not
     * call back into the source registry. UI work must be dispatched to the
     * main thread by the listener. A throwing listener is isolated and does
     * not prevent other listeners from running.
     */
    fun addListener(listener: (PackUiSnapshot) -> Unit): AutoCloseable {
        val initial: PackUiSnapshot
        lock.withLock {
            ensureOpen()
            listeners.add(listener)
            initial = current
        }
        try {
            listener(initial)
        } catch (failure: Exception) {
            listeners.remove(listener)
            throw failure
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    /**
     * Subscribes to [registry]. The current registration snapshot is applied
     * immediately during the call, so packs registered before this UI
     * registry existed are already visible; later updates arrive through the
     * normal atomic `replaceAll` notifications.
     */
    fun attachTo(registry: PackRegistry) {
        lock.withLock {
            ensureOpen()
            check(attachment == null) { "the UI registry is already attached" }
        }
        // Attach without holding this registry's lock: PackRegistry delivers
        // the current snapshot while holding its own lock, which calls back
        // into onSnapshot (lock order registry -> ui, never the reverse).
        val handle = registry.attach(this)
        var staleHandle: AutoCloseable? = null
        lock.withLock {
            if (closed) {
                staleHandle = handle
            } else {
                attachment = handle
            }
        }
        // Detaching the handle takes the source registry's lock; doing that
        // while holding this registry's lock would invert the order above and
        // can deadlock against a concurrent replaceAll notification.
        staleHandle?.close()
        if (staleHandle != null) throw closedFailure()
    }

    /**
     * PackRegistrationSink: rebuilds the in-memory index from the snapshot's
     * manifest metadata only. Fast, allocation-bound work; never executes
     * package code or performs I/O, and never calls back into the registry.
     */
    override fun onSnapshot(snapshot: PackRegistrationSnapshot) {
        val published: PackUiSnapshot
        lock.withLock {
            if (closed) return
            published = PackUiSnapshot(snapshot.version, entriesOf(snapshot))
            current = published
        }
        // 先发布 current 再通知：监听器在回调里读取 snapshot() 必然看到
        // 本次版本，不会像按 sink 注册顺序通知的观察器那样消费到旧快照。
        // 此处在源注册表锁内，监听器只做轻量投递；异常互相隔离。
        // 用普通 for 循环而非 listeners.forEach：Kotlin 会把 CopyOnWriteArrayList
        // 的成员 forEach 解析到 Java 8 的 Iterable#forEach(Consumer)（API 24），
        // 而 minSdk 23 且本库模块未启用 core library desugaring。for 循环走
        // iterator，无 API 版本问题，异常隔离语义不变。
        for (listener in listeners) {
            try {
                listener(published)
            } catch (_: Exception) {
                // 某个监听器失败不阻断其余监听器，也不改变注册快照发布结果
            }
        }
    }

    fun snapshot(): PackUiSnapshot = lock.withLock { current }

    override fun close() {
        var handle: AutoCloseable? = null
        lock.withLock {
            if (!closed) {
                closed = true
                handle = attachment
                attachment = null
                listeners.clear()
            }
        }
        // Detaching the sink takes the source registry's lock. Doing that
        // while holding this registry's lock inverts the lock order against
        // replaceAll (registry lock -> onSnapshot -> this lock) and can
        // deadlock, so the handle is closed only after the ui lock is
        // released.
        handle?.close()
    }

    private fun entriesOf(snapshot: PackRegistrationSnapshot): List<PackUiEntry> =
        snapshot.registrations.values
            .sortedBy { it.ref.id.value }
            .flatMap { registration ->
                registration.manifest.ui.all().map { spec ->
                    PackUiEntry(ref = registration.ref, spec = spec)
                }
            }

    private fun ensureOpen() {
        if (closed) throw closedFailure()
    }

    private fun closedFailure(): PackException = PackException(
        PackDiagnostic(
            code = PackErrorCode.INTERNAL,
            message = "UI registry is closed",
        ),
    )
}
