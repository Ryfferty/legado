package io.legado.app.help.pack

import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.legado.app.BuildConfig
import io.legado.app.help.config.AppConfig
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadModeReader
import io.legado.pack.api.NativeLoadModeSnapshot
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativePendingRestart
import io.legado.pack.api.NativeLoadPolicySource
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackDiagnosticsReader
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackEventTap
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackHostDeviceFacts
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackMetricsReader
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.PackWorkerCpuClock
import io.legado.pack.api.PackHostRuntimeMetricsSource
import io.legado.pack.api.PackLoadCounts
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.ToolSpec
import io.legado.pack.api.UninstallReport
import io.legado.pack.diagnostics.PackLogEntry
import io.legado.pack.diagnostics.PackSupportSnapshot
import io.legado.pack.diagnostics.PackSupportSnapshotPublisher
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import io.legado.pack.registry.PackUiRegistry
import io.legado.pack.runtime.dex.DexPackRuntimeProvider
import io.legado.pack.runtime.js.JsPackRuntimeProvider
import io.legado.pack.runtime.nativebridge.NativePackRuntimeProvider
import splitties.init.appCtx
import java.io.File

/**
 * Single host entry point for the pack framework.
 *
 * Both the UI and every bridge (JavaScript, MCP, Web) obtain the manager and
 * registry here; no other object constructs them. Everything is lazy: merely
 * loading `PackHost` does not create the manager, touch pack files, or execute
 * package code. The manager only registers metadata until a call/self-test is
 * explicitly made.
 */
object PackHost {

    private val lock = Any()

    private var testEnvironment: PackHostEnvironment? = null
    private var testManager: PackManager? = null
    private var testRegistry: PackRegistry? = null
    private var testToolPermissions: PackToolPermissionStore? = null
    private var testCommandGrants: PackCommandGrantStore? = null

    /** F2-02 测试缝：非 null 时 [currentNativeLoadPolicy] 每次现取该源的值。 */
    @Volatile
    private var testNativeLoadPolicySource: (() -> NativeLoadPolicy)? = null

    private var environmentInstance: PackHostEnvironment? = null
    private var registryInstance: PackRegistry? = null
    private var uiRegistryInstance: PackUiRegistry? = null
    private var managerInstance: PackManager? = null
    private var permissionsInstance: PackToolPermissionStore? = null
    private var commandGrantsInstance: PackCommandGrantStore? = null

    /**
     * Crash-path witness of the resolved packs root, published outside the
     * manager-initialization monitor.
     *
     * [manager] holds [lock] while it constructs [DefaultPackManager] and
     * recovers from disk; [hasPackTrace] must never wait on that monitor, or a
     * crash write (and the default handler after it) would block behind the
     * first concurrent manager initialization. The witness is a plain volatile
     * value: it is set before the manager constructor runs and read without
     * locking. A null witness means nothing has been resolved in this process
     * yet and the crash path uses the direct `files/packs` fallback.
     */
    @Volatile
    private var crashWitnessRoot: File? = null

    /**
     * 包生命周期变更通知（导入/启停/升级/卸载真正提交之后触发）。生产启动时由
     * App 注册一个后台刷新调度器的监听器；测试或未注册时是 no-op，不影响既有
     * 生命周期语义。回调在调用线程同步执行，实现方必须自己切到后台线程。
     */
    @Volatile
    private var lifecycleListener: (() -> Unit)? = null

    internal fun installLifecycleListener(listener: (() -> Unit)?) {
        lifecycleListener = listener
    }

    internal fun notifyLifecycleChanged() {
        val listener = lifecycleListener ?: return
        try {
            listener()
        } catch (error: Exception) {
            // 生命周期通知只是调度重算的触发器：它失败不能反过来让已经
            // 提交的导入/启停/卸载报告失败；错误写入宿主日志待诊断。
            io.legado.app.constant.AppLog.put("扩展包生命周期调度通知失败", error)
        }
    }

    /**
     * 批九 O4（W3-I）pack 实时诊断事件 tap 的登记表：有序、按登记身份摘除，
     * 受 [lock] 保护。每个登记记住自己当前挂在哪个 manager 的 [PackEventTap]
     * 上（尚未挂上时为 null）。为空即“无人在听”，包执行路径不做任何额外工作。
     */
    private val packEventTaps = ArrayList<PackEventTapRegistration>()

    /** One registered pack event listener and the manager tap it is attached to. */
    private class PackEventTapRegistration(val listener: PackDiagnosticListener) {
        /** The tap this listener is attached to right now; null while only registered. */
        var attachedTo: PackEventTap? = null
    }

    val limits: PackResourceLimits by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PackResourceLimits()
    }

    val environment: PackHostEnvironment
        get() = synchronized(lock) {
            val resolved = testEnvironment ?: environmentInstance
                ?: AndroidPackHostEnvironment.create().also { environmentInstance = it }
            // Publish the crash witness before returning; the manager getter
            // constructs DefaultPackManager (and recovers from disk) after
            // this getter returned, still holding the same monitor. The crash
            // path reads only the volatile value and never takes the monitor.
            crashWitnessRoot = resolved.packsRoot
            resolved
        }

    /**
     * The registry starts with every host-owned MCP tool name reserved. A pack
     * manifest that tries to reuse one is rejected by the registry's atomic
     * `replaceAll` validation and never overwrites a built-in.
     */
    val registry: PackRegistry
        get() = synchronized(lock) {
            testRegistry ?: registryInstance ?: PackRegistry(
                reservedToolNames = HostMcpToolNames.RESERVED,
            ).also { registryInstance = it }
        }

    /**
     * Read-only view of the UI mounts (buttons, icons, discover bars, pages)
     * declared by the currently enabled packs. Derived as a sink of
     * [registry], so import/enable/disable/uninstall and startup recovery
     * update it atomically with the pack registrations; uninstalling a pack
     * removes its mounts in the same step.
     *
     * Attaching alone does not produce the initial pack set: the first
     * [manager] access publishes the registrations recovered from disk, so a
     * surface that reads this before touching [manager] should trigger a
     * metadata-only initialization first (the McpToolServer precedent calls
     * `manager.list()` on startup). Rendering hosts must start clicks
     * through an invocation bound to each entry's registration ref.
     */
    val uiRegistry: PackUiRegistry
        get() = synchronized(lock) {
            uiRegistryInstance ?: PackUiRegistry()
                .also { uiRegistry ->
                    uiRegistry.attachTo(registry)
                    uiRegistryInstance = uiRegistry
                }
        }

    val manager: PackManager
        get() = synchronized(lock) {
            testManager ?: managerInstance ?: HostPackManager(
                delegate = DefaultPackManager(
                    environment = environment,
                    registry = registry,
                    limits = limits,
                    dynamicWriteToolGrant = { ref, manifest, toolName ->
                        toolPermissions.isWriteToolEnabled(ref, manifest, toolName)
                    },
                ),
                permissions = toolPermissions,
                commandGrants = commandGrants,
            ).also { resolved ->
                managerInstance = resolved
                // 批九 O4（W3-I）：manager 构造出来之前登记的 pack 事件监听
                // 现在自动挂上（仍在本监视器内，登记与挂接对订阅方原子可见）。
                attachRegisteredPackEventTapsLocked(resolved as? PackEventTap)
            }
        }

    /**
     * 无包快速路径的廉价见证，供宿主高频挂点（内容 hook、界面挂载首访）
     * 判断是否值得触碰包管理器：
     * * manager 已在本进程解析（用户进过包管理/导入/朗读引擎等入口，或
     *   测试注入）——直接放行，之后的 `manager.list()` 只读内存注册表；
     * * manager 尚未构造——只做一次 packs 根目录检查：根目录不存在或没
     *   有任何包目录（以 `.` 开头的隐藏目录是宿主元数据，不算包，全部
     *   卸载后残留的空根同样不算）时返回 false，调用方跳过 manager 构造，
     *   磁盘恢复扫描不进入阅读/界面路径。
     *
     * 本进程内的导入必经 [manager]，构造后本见证恒为 true，不会漏掉新装
     * 的包；每次调用都重查目录，跨进程导入后的下一次取值即生效。
     */
    fun mayHaveInstalledPacks(): Boolean {
        val packsRoot = synchronized(lock) {
            if (testManager != null || managerInstance != null) return true
            (testEnvironment ?: environmentInstance)?.packsRoot
        } ?: environment.packsRoot
        return packsRoot.isDirectory &&
            packsRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
                ?.isNotEmpty() == true
    }

    /**
     * Pure read-only "extension exists" witness for the crash path (C1).
     *
     * Unlike [mayHaveInstalledPacks] this never falls back to [environment]
     * (which would allocate the host environment): when nothing has been
     * resolved in this process it checks `files/packs` directly. It never
     * constructs a manager, never recovers from disk and never creates a file
     * or directory. A missing root, an empty root, or a root left with only
     * hidden host metadata (`.`-prefixed) all count as "no extension".
     */
    fun hasPackTrace(): Boolean {
        // Crash path: no monitor, no manager, no environment allocation. The
        // volatile witness is published before any manager initialization can
        // hold the monitor; the fallback reads `files/packs` directly.
        val packsRoot = crashWitnessRoot ?: try {
            File(appCtx.filesDir, PackStorageLayout.PACKS_DIR_NAME)
        } catch (_: Throwable) {
            return false
        }
        return try {
            packsRoot.isDirectory &&
                packsRoot.listFiles { file -> !file.name.startsWith(".") }
                    ?.isNotEmpty() == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The last published immutable active-pack snapshot (C1). This is a plain
     * volatile read; it never constructs the manager or touches manager locks.
     */
    fun publishedPackSupportSnapshot(): PackSupportSnapshot? =
        PackSupportSnapshotPublisher.current()

    /**
     * Read-only diagnostics facade over an already-resolved manager. It never
     * constructs the manager; null means no manager exists in this process.
     */
    fun diagnosticsReader(): PackDiagnosticsReader? =
        synchronized(lock) { testManager ?: managerInstance } as? PackDiagnosticsReader

    /**
     * Read-only metrics facade over an already-resolved manager. It never
     * constructs the manager; null means no manager exists in this process
     * (the MCP tool then reports METRICS_UNAVAILABLE), 不触发恢复、不下转型。
     */
    fun metricsReader(): PackMetricsReader? =
        synchronized(lock) { testManager ?: managerInstance } as? PackMetricsReader

    /**
     * Read-only pack event facade over an already-resolved manager (F8/G2).
     * Like [diagnosticsReader] it never constructs the manager; null means no
     * manager exists in this process. The returned reader never executes
     * package code or performs file IO under a manager lock.
     */
    fun eventReader(): PackEventReader? =
        synchronized(lock) { testManager ?: managerInstance } as? PackEventReader

    /**
     * F2-02（W3-L）全局 native 加载策略的只读出口。
     *
     * 每次调用都现读 [AppConfig.nativeLoadMode]，不缓存任何一次读到的值；
     * 经 [NativeLoadPolicy.parse] 严格映射。缺失或非法的历史值已由该属性
     * 回落 `auto`，这里再防御性回落 [NativeLoadPolicy.AUTO]。
     *
     * 宿主环境（[AndroidPackHostEnvironment]）把它交给 manager 的加载会话
     * 快照；构造时注入的构建默认模式（`defaultNativeLoadMode`）只作 auto 档
     * 的回落值，不再代表全局策略。
     */
    fun currentNativeLoadPolicy(): NativeLoadPolicy {
        val injected = synchronized(lock) { testNativeLoadPolicySource }
        if (injected != null) return injected()
        return NativeLoadPolicy.parse(AppConfig.nativeLoadMode) ?: NativeLoadPolicy.AUTO
    }

    /**
     * D-03 只读出口（F2-02）：已解析 manager 的 native 实例模式只读门面。
     * 与 [diagnosticsReader] 同款：不构造 manager，本进程尚无 manager 时为
     * null；注入的普通测试 manager 未实现该门面时同样为 null。
     */
    fun nativeLoadModeReader(): NativeLoadModeReader? =
        synchronized(lock) { testManager ?: managerInstance } as? NativeLoadModeReader

    /**
     * [policy] 下待处理的包，即 `set_app_setting(nativeLoadMode)` 返回的
     * `pendingRestartPacks` 的数据源：`process_restart`＝native 驻留失败
     * （无论有无实例）；`reloadable`＝有已加载实例且实例模式与该策略的
     * effective 模式不一致。默认按当前策略求值。
     *
     * 本进程没有已解析 manager 时为空列表：没有 manager 就没有任何已加载
     * 实例，也没有任何驻留；此方法不会为此构造 manager。
     */
    fun pendingNativeRestarts(
        policy: NativeLoadPolicy = currentNativeLoadPolicy(),
    ): List<NativePendingRestart> = nativeLoadModeReader()?.pendingNativeRestarts(policy) ?: emptyList()

    /**
     * `get_app_state.packs` 的同源只读计数（installed／enabled／loaded）。
     * 不构造 manager、不初始化 runtime；本进程尚无已解析 manager 时为 null，
     * 调用方应保持整体不可用，不得用元数据半值冒充。
     */
    fun resolvedPackCounts(): PackLoadCounts? = nativeLoadModeReader()?.packLoadCounts()

    /** 测试缝：注入策略源（每次调用现取）；传 null 恢复为读取 [AppConfig]。 */
    internal fun installNativeLoadPolicySourceForTest(source: (() -> NativeLoadPolicy)?) {
        synchronized(lock) { testNativeLoadPolicySource = source }
    }

    /**
     * 批九 O4（W3-I）：登记一个 pack 实时诊断事件监听，返回“按身份摘除”的
     * 回调（可重复调用，第二次起为 no-op）。供 MCP 事件 broker 在出现含
     * `pack` 主题的订阅时挂接，最后一个此类订阅消失时摘除。
     *
     * **非构造型**：只看本进程已解析的 manager（[testManager]／
     * [managerInstance]），绝不解析、构造或初始化 manager／runtime，也不读包
     * 文件。本进程尚无 manager、或已解析的 manager 不提供 [PackEventTap]
     * （如普通测试替身）时只登记不挂；之后 manager 首次解析（[manager]）或
     * 经 [installForTest] 换入提供 tap 的 manager 时自动挂上。
     *
     * 事件由框架的诊断环在写入之后、于记录事件的线程（包 worker 或交付结果
     * 的调用线程）同步回调；监听必须非阻塞，其异常由框架隔离。
     */
    internal fun addPackEventListener(listener: PackDiagnosticListener): () -> Unit {
        val registration = synchronized(lock) {
            PackEventTapRegistration(listener).also {
                packEventTaps += it
                attachPackEventTapLocked(it, currentPackEventTapLocked())
            }
        }
        return { removePackEventListener(registration) }
    }

    private fun removePackEventListener(registration: PackEventTapRegistration) {
        synchronized(lock) {
            // 身份已不在登记表（重复摘除）：no-op。
            if (!packEventTaps.remove(registration)) return
            detachPackEventTapLocked(registration)
        }
    }

    /** 已解析 manager 的只读 tap（未实现该门面时为 null）；不构造 manager。 */
    private fun currentPackEventTapLocked(): PackEventTap? =
        (testManager ?: managerInstance) as? PackEventTap

    private fun attachPackEventTapLocked(
        registration: PackEventTapRegistration,
        tap: PackEventTap?,
    ) {
        if (tap == null || registration.attachedTo === tap) return
        detachPackEventTapLocked(registration)
        val attached = runCatching { tap.addDiagnosticListener(registration.listener) }
            .getOrDefault(false)
        registration.attachedTo = if (attached) tap else null
    }

    private fun detachPackEventTapLocked(registration: PackEventTapRegistration) {
        val tap = registration.attachedTo ?: return
        registration.attachedTo = null
        runCatching { tap.removeDiagnosticListener(registration.listener) }
    }

    private fun attachRegisteredPackEventTapsLocked(tap: PackEventTap?) {
        if (packEventTaps.isEmpty()) return
        packEventTaps.forEach { attachPackEventTapLocked(it, tap) }
    }

    private fun detachRegisteredPackEventTapsLocked() {
        if (packEventTaps.isEmpty()) return
        packEventTaps.forEach { detachPackEventTapLocked(it) }
    }

    /**
     * Host-owned write grants for pack MCP tools. Default state is empty, so
     * every manifest write tool is denied until explicitly enabled through
     * [setPackWriteToolEnabled] by the management surface.
     */
    val toolPermissions: PackToolPermissionStore
        get() = synchronized(lock) {
            testToolPermissions ?: permissionsInstance ?: run {
                val env = environment
                val resolved = if (env is AndroidPackHostEnvironment) {
                    env.toolPermissionStore
                } else {
                    PackToolPermissionStore(
                        File(File(env.packsRoot, ".host"), "tool-permissions.json")
                    )
                }
                permissionsInstance = resolved
                resolved
            }
        }

    /**
     * Host-owned command grants for G2 MCP commands (`packs/.host/command-grants.json`).
     * Independent from [toolPermissions]; default empty (every command denied).
     */
    internal val commandGrants: PackCommandGrantStore
        get() = synchronized(lock) {
            testCommandGrants ?: commandGrantsInstance ?: run {
                val env = environment
                val resolved = if (env is AndroidPackHostEnvironment) {
                    env.commandGrantStore
                } else {
                    PackCommandGrantStore(
                        File(File(env.packsRoot, ".host"), "command-grants.json")
                    )
                }
                commandGrantsInstance = resolved
                resolved
            }
        }

    /**
     * Publishes immutable grant snapshots before a pack command admission.
     * Runs outside the manager admission lock (each store uses its own lock),
     * satisfying the fixed lock order: permission IO first, manager second.
     */
    internal fun prepareCommandAuthorization() {
        val grants = commandGrants
        val tools = toolPermissions
        runCatching { grants.ensureLoaded() }
        runCatching { tools.ensureLoaded() }
    }

    val packsRoot: File
        get() = environment.packsRoot

    fun newSourceKvBridge(sourceKeyProvider: () -> String?): PackKvBridge =
        PackKvBridge(sourceKeyProvider, manager, environment.packsRoot, limits)

    data class PackToolStatus(
        val tool: ToolSpec,
        val writeEnabled: Boolean,
    )

    fun declaredTools(id: PackId): List<PackToolStatus> {
        val info = manager.info(id) ?: return emptyList()
        return info.manifest.mcpTools.map { tool ->
            PackToolStatus(
                tool = tool,
                writeEnabled = toolPermissions.isWriteToolEnabled(
                    info.ref,
                    info.manifest,
                    tool.name,
                ),
            )
        }
    }

    fun isPackWriteToolEnabled(id: PackId, toolName: String): Boolean {
        val info = manager.info(id) ?: return false
        return toolPermissions.isWriteToolEnabled(info.ref, info.manifest, toolName)
    }

    /**
     * Management-surface entry for enabling a declared write tool. Read tools
     * and undeclared names are rejected by [PackToolPermissionStore].
     *
     * With the production [HostPackManager] the toggle goes through
     * [HostPackManager.setWriteToolEnabled]: it resolves the install identity
     * and writes the store under the manager's reload gate, so it cannot
     * observe the new identity of an auto-reload between the delegate's
     * publication and the write-tool migration (that window would otherwise
     * let the migration revoke the just-written grant as a stale entry).
     * A plain test-injected [PackManager] has no gate and keeps the
     * read-then-write form, matching [commitDevReloadImport]'s fallback.
     */
    fun setPackWriteToolEnabled(
        id: PackId,
        toolName: String,
        enabled: Boolean,
    ): Boolean {
        val host = manager as? HostPackManager
        if (host != null) {
            return host.setWriteToolEnabled(id, toolName, enabled)
        }
        val info = manager.info(id) ?: return false
        return toolPermissions.setWriteToolEnabled(
            info.ref,
            info.manifest,
            toolName,
            enabled,
        )
    }

    /**
     * Auto-reload commit entry: the production manager
     * ([HostPackManager.commitImportForReload]) migrates the write-tool
     * authorization from the host's live state in one critical section shared
     * with the manual toggles, instead of re-seeding from the reload grant
     * snapshot — a write tool the user disabled while the reload was in
     * flight stays disabled, and one they enabled stays enabled. The new
     * install identity the delegate publishes mid-commit also stays invisible
     * to [setPackWriteToolEnabled] until the migration completed (the reload
     * gate in [HostPackManager]), so a toggle landing between publication and
     * migration cannot be revoked by the migration as a stale grant.
     *
     * A manager injected through [installForTest] has no such path and falls
     * back to the plain [PackManager.commitImport]; tests that need the real
     * migration construct [HostPackManager] around their own delegate and
     * store, exactly like the production wiring.
     */
    suspend fun commitDevReloadImport(
        previewToken: String,
        grant: PackGrant,
        currentInstall: PackInfo,
    ): PackInfo {
        val host = manager as? HostPackManager
            ?: return manager.commitImport(previewToken, grant)
        return host.commitImportForReload(previewToken, grant, currentInstall)
    }

    /** Preserves the original four-parameter test/install descriptor. */
    internal fun installForTest(
        environment: PackHostEnvironment,
        manager: PackManager?,
        registry: PackRegistry,
        toolPermissions: PackToolPermissionStore,
    ) {
        installForTest(environment, manager, registry, toolPermissions, null)
    }

    internal fun installForTest(
        environment: PackHostEnvironment,
        manager: PackManager?,
        registry: PackRegistry,
        toolPermissions: PackToolPermissionStore,
        commandGrants: PackCommandGrantStore?,
    ) {
        synchronized(lock) {
            // 批九 O4（W3-I）：已登记的 pack 事件监听先离开原 manager 的 tap，
            // 再随新换入的 manager 重新挂上；新 manager 不提供 tap 时保持登记。
            detachRegisteredPackEventTapsLocked()
            testEnvironment = environment
            testManager = manager
            testRegistry = registry
            testToolPermissions = toolPermissions
            testCommandGrants = commandGrants
            testNativeLoadPolicySource = null
            environmentInstance = null
            managerInstance = null
            registryInstance = null
            permissionsInstance = null
            commandGrantsInstance = null
            crashWitnessRoot = environment.packsRoot
            // The UI registry is attached to whatever `registry` resolves to;
            // swapping the registry detaches the old sink so it cannot keep
            // receiving updates from a previous test's registry.
            uiRegistryInstance?.close()
            uiRegistryInstance = null
            attachRegisteredPackEventTapsLocked(currentPackEventTapLocked())
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            // 批九 O4（W3-I）：回到“本进程尚未解析任何东西”的初始状态——已登记
            // 的 pack 事件监听从原 manager 的 tap 摘除并清空登记表；仍存活的
            // 订阅方需重新订阅（其摘除回调随后调用为 no-op）。
            detachRegisteredPackEventTapsLocked()
            packEventTaps.clear()
            testEnvironment = null
            testManager = null
            testRegistry = null
            testToolPermissions = null
            testCommandGrants = null
            testNativeLoadPolicySource = null
            environmentInstance = null
            managerInstance = null
            registryInstance = null
            permissionsInstance = null
            commandGrantsInstance = null
            crashWitnessRoot = null
            uiRegistryInstance?.close()
            uiRegistryInstance = null
        }
    }
}

/**
 * Host facade around the framework manager. Lifecycle transitions that make a
 * prior write grant meaningless (import/disable/enable/uninstall) revoke the
 * persisted write permission; re-importing identical content therefore cannot
 * inherit an old grant just because its revision and epoch happen to repeat.
 *
 * The revocation is fail-closed, not best-effort: [PackToolPermissionStore]
 * records it durably (journal first, grants file second, destructive delete as
 * the last resort), so a failing write does not silently resurrect a grant
 * after a restart. When no durable record was possible the failure surfaces as
 * a red card — thrown for [commitImport], whose result type cannot carry a
 * diagnostic, and attached to the [PackResult]/[UninstallReport] the framework
 * already produced, so a completed transition is neither reported as a plain
 * success nor loses its report.
 */
internal class HostPackManager(
    private val delegate: PackManager,
    private val permissions: PackToolPermissionStore,
    private val commandGrants: PackCommandGrantStore? = null,
) : PackManager by delegate, PackRuntimeInvoker, PackDiagnosticsReader, PackMetricsReader, PackEventReader,
    NativeLoadModeReader, PackEventTap {

    /** Preserves the original two-argument constructor descriptor. */
    constructor(
        delegate: PackManager,
        permissions: PackToolPermissionStore,
    ) : this(delegate, permissions, null)

    private val eventDelegate: PackEventReader? = delegate as? PackEventReader

    override fun readEvents(id: PackId?, limit: Int): List<DiagnosticEvent> =
        eventReader().readEvents(id, limit)

    override fun hasPack(id: PackId): Boolean = eventReader().hasPack(id)

    private fun eventReader(): PackEventReader = eventDelegate ?: throw PackException(
        PackDiagnostic(
            code = PackErrorCode.INTERNAL,
            message = "pack event reader is not available for this manager",
        ),
    )

    /**
     * 批九 O4（W3-I）pack 实时事件 tap：只转发给提供 [PackEventTap] 的
     * delegate（生产为 [DefaultPackManager]）；delegate 没有该门面时如实
     * 报告“未挂接”，不伪造成功。
     */
    override fun addDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        (delegate as? PackEventTap)?.addDiagnosticListener(listener) ?: false

    override fun removeDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        (delegate as? PackEventTap)?.removeDiagnosticListener(listener) ?: false

    /**
     * Cooperative cancellation hook for a revoked MCP command grant. Forwards
     * only when the delegate is the production framework manager; test
     * doubles without active-call bookkeeping are a no-op.
     */
    internal fun cancelActiveMcpCommand(id: PackId, command: String) {
        (delegate as? io.legado.pack.manager.DefaultPackManager)
            ?.cancelActiveMcpCommand(id, command)
    }

    /**
     * The production delegate is the only diagnostics provider; an injected
     * test manager that does not implement the facade fails closed instead of
     * silently exporting an empty/partial log set.
     */
    private val diagnosticsDelegate: PackDiagnosticsReader? =
        delegate as? PackDiagnosticsReader

    override fun readLogEvents(id: PackId, limit: Int): List<PackLogEntry> =
        diagnosticsReader().readLogEvents(id, limit)

    override fun readLogBytes(id: PackId): Long = diagnosticsReader().readLogBytes(id)

    override fun readLogFile(id: PackId): File = diagnosticsReader().readLogFile(id)

    override fun readSelfTestReports(id: PackId, limit: Int): List<SelfTestReport> =
        diagnosticsReader().readSelfTestReports(id, limit)

    private fun diagnosticsReader(): PackDiagnosticsReader =
        diagnosticsDelegate ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.INTERNAL,
                message = "pack diagnostics reader is not available for this manager",
            ),
        )

    override fun readMetrics(id: PackId): PackMetricsSnapshot? {
        val reader = delegate as? PackMetricsReader ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.INTERNAL,
                message = "pack metrics reader is not available for this manager",
            ),
        )
        return reader.readMetrics(id)
    }

    /**
     * F2-02 / D-03 只读出口：仅生产 delegate（[DefaultPackManager]）提供。
     * 注入的普通测试 manager 没有该门面时显式拒绝（INTERNAL），不返回空表，
     * 以免把“读不到”误当成“没有待处理包”。
     */
    private val nativeLoadDelegate: NativeLoadModeReader? = delegate as? NativeLoadModeReader

    override fun nativeLoadModeSnapshots(policy: NativeLoadPolicy): List<NativeLoadModeSnapshot> =
        nativeLoadReader().nativeLoadModeSnapshots(policy)

    override fun pendingNativeRestarts(policy: NativeLoadPolicy): List<NativePendingRestart> =
        nativeLoadReader().pendingNativeRestarts(policy)

    override fun packLoadCounts(): PackLoadCounts = nativeLoadReader().packLoadCounts()

    private fun nativeLoadReader(): NativeLoadModeReader =
        nativeLoadDelegate ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.INTERNAL,
                message = "native load mode reader is not available for this manager",
            ),
        )

    /**
     * Serializes the auto-reload's install-identity publication with the
     * manual write-tool toggles; see [commitImportForReload].
     */
    private val reloadGate = Any()

    /**
     * Pack id -> the installation a reload commit is currently replacing.
     * An entry exists from before the delegate commit starts until the
     * write-tool migration ends: while it exists, [info] still reports that
     * installation and [setWriteToolEnabled] still writes under its
     * identity.
     */
    private val reloadPending = LinkedHashMap<PackId, PackInfo>()

    /**
     * While a reload commit for [id] is in flight, the delegate has usually
     * already published the new install identity — [DefaultPackManager]
     * updates its records before it finishes the old-runtime cleanup and
     * returns. The host must not let its permission surfaces observe that
     * new identity before the write-tool migration re-seeded the store: a
     * manual toggle landing in that window would bind the grant to the new
     * identity, and the migration — still reading the previous identity —
     * would revoke it as a stale entry, leaving the user's just-enabled
     * tool off. Reporting the pending installation keeps every host surface
     * on one identity until the reload's commit *and* migration are done.
     */
    override fun info(id: PackId): PackInfo? {
        val pendingInstall = synchronized(reloadGate) { reloadPending[id] }
        if (pendingInstall != null) {
            return pendingInstall
        }
        return delegate.info(id)
    }

    /**
     * Manual write-tool toggle under the reload gate: the identity it
     * resolves and the store write cannot be split by an auto-reload's
     * migration. [PackHost.setPackWriteToolEnabled] routes here for the
     * production manager; an injected plain [PackManager] has no gate and
     * keeps the read-then-write form, exactly like
     * [PackHost.commitDevReloadImport]'s documented test fallback.
     */
    fun setWriteToolEnabled(id: PackId, toolName: String, enabled: Boolean): Boolean =
        synchronized(reloadGate) {
            val install = reloadPending[id] ?: delegate.info(id) ?: return@synchronized false
            permissions.setWriteToolEnabled(install.ref, install.manifest, toolName, enabled)
        }

    override suspend fun commitImport(previewToken: String, grant: PackGrant): PackInfo {
        val info = delegate.commitImport(previewToken, grant)
        // The import dialog's explicit write checks are the initial grant.
        // Everything else starts off; later management toggles use the same
        // store through setPackWriteToolEnabled. A revoke or seed that cannot
        // be persisted throws: the pack is imported, but no write tool is
        // granted and the caller sees the red card.
        try {
            try {
                permissions.removePack(info.ref.id)
                info.manifest.mcpTools
                    .filter { it.isWrite && grant.permitsTool(it.name) }
                    .forEach { tool ->
                        permissions.setWriteToolEnabled(
                            info.ref,
                            info.manifest,
                            tool.name,
                            true,
                        )
                    }
            } finally {
                // Import/upgrade always revokes command grants so a new
                // installation never inherits a previous command authorization.
                commandGrants?.removePack(info.ref.id)
            }
        } finally {
            // 导入已完成，无论写工具授权是否持久化成功都要让调度层看到
            // 新声明（总开关/执行门仍由既有设置控制）。
            PackHost.notifyLifecycleChanged()
        }
        return info
    }

    /**
     * Auto-reload commit. The install itself is the ordinary delegate commit
     * (baseline and permission-hash validation unchanged), but the write-tool
     * authorization is *not* re-seeded from [grant]: the grant's write flags
     * are a snapshot from when the reload started, and the user can flip a
     * write tool in the management surface while the reload's prepare/commit
     * is in flight — a flip that does not move the install ref, so the
     * reloader's ref check cannot see it. Seeding from the snapshot would
     * silently resurrect that revocation (docs/pack-authoring.md §5.2).
     *
     * The delegate publishes the new install identity before it returns (and
     * before it finishes its old-runtime cleanup), so `info()` can already
     * observe the new ref while this method still has to migrate the store
     * from the previous identity. That publication window is closed by the
     * reload gate ([reloadPending]): from before the delegate commit until
     * the migration ends, [info] reports the previous installation and
     * [setWriteToolEnabled] writes under its identity, in the same monitor
     * the migration runs in. A manual toggle therefore either completes
     * before the migration — it lands in the live set the migration reads —
     * or resolves the already-migrated new identity after it; neither can be
     * revoked as a stale grant by the migration itself.
     *
     * Read tools and the permission hash still come from [grant]; management
     * toggles only ever apply to write tools.
     *
     * [currentInstall] is the installation the reloader verified as its own
     * last commit right before calling this. Migration failures share
     * [commitImport]'s fail-closed contract: the pack is reloaded, no write
     * tool is granted, and the exception surfaces to the reload flow.
     */
    suspend fun commitImportForReload(
        previewToken: String,
        grant: PackGrant,
        currentInstall: PackInfo,
    ): PackInfo {
        val id = currentInstall.ref.id
        synchronized(reloadGate) {
            check(id !in reloadPending) {
                "a reload commit for pack ${id.value} is already in flight"
            }
            // Arm the identity gate before the delegate can publish: from
            // here on, the host surfaces resolve this installation until the
            // migration below re-seeds the store.
            reloadPending[id] = currentInstall
        }
        var committed = false
        try {
            val info = delegate.commitImport(previewToken, grant)
            committed = true
            // Migration and disarm share one gate hold with the manual toggle
            // path: a toggle either acquired the gate before this block — it
            // wrote the previous identity and the migration reads that live
            // state — or waits on the gate and resolves the new identity
            // afterwards. No toggle can land between the two.
            synchronized(reloadGate) {
                try {
                    try {
                        permissions.migrateWriteToolsForReload(
                            previousRef = currentInstall.ref,
                            previousManifest = currentInstall.manifest,
                            ref = info.ref,
                            manifest = info.manifest,
                        )
                    } finally {
                        // Upgrade/reload always revokes command grants; the new
                        // revision/epoch never inherits the old authorization.
                        commandGrants?.removePack(id)
                    }
                } finally {
                    reloadPending.remove(id)
                }
            }
            return info
        } finally {
            synchronized(reloadGate) { reloadPending.remove(id) }
            // 自动重载同样换了一份 manifest（tasks 段可能变化）。
            if (committed) PackHost.notifyLifecycleChanged()
        }
    }

    override suspend fun setEnabled(id: PackId, enabled: Boolean): PackResult {
        val result = delegate.setEnabled(id, enabled)
        if (result.isError) {
            return result
        }
        return try {
            try {
                permissions.removePack(id)
            } finally {
                // Enable/disable both revoke command grants (disable revokes
                // explicitly; enable keeps it safe if a stale grant is found).
                commandGrants?.removePack(id)
            }
            result
        } catch (failure: PackException) {
            PackResult.failure(result.requestId, failure.diagnostic, result.elapsedMs)
        } finally {
            // 启停已经生效：投影保留行、执行门按包状态拦截；调度重算一次。
            PackHost.notifyLifecycleChanged()
        }
    }

    override suspend fun uninstall(id: PackId): UninstallReport {
        val report = delegate.uninstall(id)
        try {
            try {
                permissions.removePack(id)
            } finally {
                commandGrants?.removePack(id)
            }
            return report
        } catch (failure: PackException) {
            return report.copy(failure = failure.diagnostic)
        } finally {
            // 卸载即删投影行，撤销该包的全部已登记调度。
            PackHost.notifyLifecycleChanged()
        }
    }

    // ------------------------------------------------------------------
    // PackRuntimeInvoker: call-level network side-load
    // ------------------------------------------------------------------

    /**
     * 转发调用级网络旁载入口，权限／诊断包装层不动，也不下转型绕过宿主层。
     * 生产 delegate 一定实现 [PackRuntimeInvoker]；注入的普通测试 manager
     * 只在 Direct 时保持旧行为，非 Direct 显式 PROXY_UNAVAILABLE。
     */
    override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
        val runtime = delegate as? PackRuntimeInvoker
        if (runtime != null) return runtime.invokeRuntime(call)
        if (call.network is PackRuntimeNetwork.Direct) {
            return delegate.invoke(call.invocation)
        }
        throw proxyUnavailable()
    }

    override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
        val runtime = delegate as? PackRuntimeInvoker
        if (runtime != null) return runtime.invokeRuntimeBlocking(call)
        if (call.network is PackRuntimeNetwork.Direct) {
            return delegate.invokeBlocking(call.invocation)
        }
        throw proxyUnavailable()
    }

    private fun proxyUnavailable(): PackException = PackException(
        PackDiagnostic(
            code = PackErrorCode.PROXY_UNAVAILABLE,
            message = "host pack manager does not support call-level network side-load",
            path = "http.proxy",
        ),
    )
}

/**
 * Android facts are injected into the framework; the pack module itself never
 * reads `Build` or hardcodes an application id. `filesDir/packs` is the current
 * app's private directory, so uninstalling the app structurally removes all
 * pack files.
 */
internal class AndroidPackHostEnvironment private constructor(
    override val packsRoot: File,
    override val platform: PackPlatform,
    override val defaultNativeLoadMode: NativeLoadMode,
    override val deviceFacts: PackHostDeviceFacts,
    internal val toolPermissionStore: PackToolPermissionStore,
    internal val commandGrantStore: PackCommandGrantStore,
) : PackHostEnvironment, PackHostRuntimeMetricsSource, PackMcpCommandAuthority, NativeLoadPolicySource {

    private val commandAuthority = HostPackCommandAuthority(
        commandGrants = commandGrantStore,
        toolPermissions = toolPermissionStore,
    )

    override fun isCommandGranted(
        ref: PackRef,
        manifest: PackManifest,
        command: String,
        clientId: String?,
    ): Boolean = commandAuthority.isCommandGranted(ref, manifest, command, clientId)

    /**
     * F2-02（W3-L）：每次加载会话都现读宿主策略出口，不缓存构造时的值；
     * 构造参数 [defaultNativeLoadMode] 仅保留为 auto 档的构建默认值
     * （provider 构造参数，旧公开 ABI 不动）。
     */
    override fun currentNativeLoadPolicy(): NativeLoadPolicy = PackHost.currentNativeLoadPolicy()

    override val frameworkPackLibVersion: PackLibVersion = PackLibVersion.CURRENT

    /**
     * workerCpuMs 的宿主时钟：只取当前 worker 线程的 CPU ns；平台不支持时
     * Debug.threadCpuTimeNanos() 返回 -1，manager 视为采样失败（null＋原因）。
     */
    override val workerCpuClock: PackWorkerCpuClock = object : PackWorkerCpuClock {
        override fun currentThreadCpuTimeNanos(): Long = android.os.Debug.threadCpuTimeNanos()
    }

    // 显式持有 Lazy 委托：指标查询只在 isInitialized() 后读 value，不能因
    // 查询创建 provider（不乱触发 JS/DEX/native 初始化，不起线程）。
    private val providersLazy: Lazy<Map<ComponentKind, PackRuntimeProvider>> = lazy(
        LazyThreadSafetyMode.SYNCHRONIZED
    ) {
        mapOf(
            ComponentKind.JS to JsPackRuntimeProvider(),
            ComponentKind.DEX to DexPackRuntimeProvider(),
            ComponentKind.NATIVE to NativePackRuntimeProvider(defaultNativeLoadMode),
        )
    }
    private val providers by providersLazy

    override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? =
        providers[kind]

    override fun jsCacheMetrics(): PackMetricsSnapshot.JsCacheSnapshot =
        if (!providersLazy.isInitialized()) {
            knownEmptyJsCache()
        } else {
            (providersLazy.value[ComponentKind.JS] as? JsPackRuntimeProvider)?.compileCacheStats()
                ?: knownEmptyJsCache()
        }

    override fun dexCacheMetrics(): PackMetricsSnapshot.DexCacheSnapshot =
        if (!providersLazy.isInitialized()) {
            knownEmptyDexCache()
        } else {
            (providersLazy.value[ComponentKind.DEX] as? DexPackRuntimeProvider)?.loaderCacheStats()
                ?: knownEmptyDexCache()
        }

    private fun knownEmptyJsCache(): PackMetricsSnapshot.JsCacheSnapshot =
        PackMetricsSnapshot.JsCacheSnapshot(
            scope = "host-provider",
            entries = 0,
            sourceChars = 0L,
            maxEntries = JsPackRuntimeProvider.MAX_CACHE_ENTRIES,
            maxSourceChars = JsPackRuntimeProvider.MAX_CACHE_CHARS.toLong(),
            reason = "provider-not-initialized",
        )

    private fun knownEmptyDexCache(): PackMetricsSnapshot.DexCacheSnapshot =
        PackMetricsSnapshot.DexCacheSnapshot(
            scope = "host-provider",
            loaders = 0,
            maxLoaders = DexPackRuntimeProvider.MAX_LOADERS,
            evictable = false,
            reason = "provider-not-initialized",
        )

    companion object {
        fun create(): AndroidPackHostEnvironment {
            val filesDir = appCtx.filesDir
            val layout = PackStorageLayout.fromHostFilesDir(filesDir)
            val abis = Build.SUPPORTED_ABIS
                .mapNotNull { NativeAbi.parse(it) }
                .toSet()
            val rawPageSize = try {
                Os.sysconf(OsConstants._SC_PAGESIZE).toInt()
            } catch (_: Throwable) {
                4096
            }
            val pageSize = if (
                rawPageSize >= 4096 && Integer.bitCount(rawPageSize) == 1
            ) {
                rawPageSize
            } else {
                4096
            }
            val nativeMode = if (
                !BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 30
            ) {
                NativeLoadMode.MEMFD
            } else {
                NativeLoadMode.FILE
            }
            val hostDir = File(layout.packsRoot, ".host")
            return AndroidPackHostEnvironment(
                packsRoot = layout.packsRoot,
                platform = PackPlatform(
                    sdkInt = Build.VERSION.SDK_INT,
                    supportedAbis = abis,
                    pageSizeBytes = pageSize,
                ),
                defaultNativeLoadMode = nativeMode,
                // Real device values behind deviceProfile passthrough, read
                // here in the app layer so the pack module stays Build-free.
                // getDataDir needs API 24; on API 23 fall back to the parent
                // of filesDir, which is the same private data directory.
                deviceFacts = PackHostDeviceFacts(
                    packageName = appCtx.packageName,
                    filesDir = filesDir?.absolutePath,
                    dataDir = if (Build.VERSION.SDK_INT >= 24) {
                        appCtx.dataDir?.absolutePath
                    } else {
                        filesDir?.parent
                    },
                    properties = mapOf(
                        "ro.product.model" to Build.MODEL.orEmpty(),
                        "ro.product.manufacturer" to Build.MANUFACTURER.orEmpty(),
                        "ro.product.brand" to Build.BRAND.orEmpty(),
                        "ro.build.version.release" to Build.VERSION.RELEASE.orEmpty(),
                        "ro.build.version.sdk" to Build.VERSION.SDK_INT.toString(),
                    ),
                ),
                toolPermissionStore = PackToolPermissionStore(
                    File(hostDir, "tool-permissions.json")
                ),
                commandGrantStore = PackCommandGrantStore(
                    File(hostDir, "command-grants.json")
                ),
            )
        }
    }
}
