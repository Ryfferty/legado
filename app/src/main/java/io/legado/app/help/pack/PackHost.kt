package io.legado.app.help.pack

import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.legado.app.BuildConfig
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.ToolSpec
import io.legado.pack.api.UninstallReport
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

    private var environmentInstance: PackHostEnvironment? = null
    private var registryInstance: PackRegistry? = null
    private var uiRegistryInstance: PackUiRegistry? = null
    private var managerInstance: PackManager? = null
    private var permissionsInstance: PackToolPermissionStore? = null

    val limits: PackResourceLimits by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PackResourceLimits()
    }

    val environment: PackHostEnvironment
        get() = synchronized(lock) {
            testEnvironment ?: environmentInstance ?: AndroidPackHostEnvironment.create()
                .also { environmentInstance = it }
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
            ).also { managerInstance = it }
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
     * Host-owned write grants for pack MCP tools. Default state is empty, so
     * every manifest write tool is denied until explicitly enabled through
     * [setPackWriteToolEnabled] by the management surface.
     */
    val toolPermissions: PackToolPermissionStore
        get() = synchronized(lock) {
            testToolPermissions ?: permissionsInstance ?: PackToolPermissionStore(
                File(
                    File(environment.packsRoot, ".host"),
                    "tool-permissions.json",
                )
            ).also { permissionsInstance = it }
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
     */
    fun setPackWriteToolEnabled(
        id: PackId,
        toolName: String,
        enabled: Boolean,
    ): Boolean {
        val info = manager.info(id) ?: return false
        return toolPermissions.setWriteToolEnabled(
            info.ref,
            info.manifest,
            toolName,
            enabled,
        )
    }

    internal fun installForTest(
        environment: PackHostEnvironment,
        manager: PackManager?,
        registry: PackRegistry,
        toolPermissions: PackToolPermissionStore,
    ) {
        synchronized(lock) {
            testEnvironment = environment
            testManager = manager
            testRegistry = registry
            testToolPermissions = toolPermissions
            environmentInstance = null
            managerInstance = null
            registryInstance = null
            permissionsInstance = null
            // The UI registry is attached to whatever `registry` resolves to;
            // swapping the registry detaches the old sink so it cannot keep
            // receiving updates from a previous test's registry.
            uiRegistryInstance?.close()
            uiRegistryInstance = null
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            testEnvironment = null
            testManager = null
            testRegistry = null
            testToolPermissions = null
            environmentInstance = null
            managerInstance = null
            registryInstance = null
            permissionsInstance = null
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
) : PackManager by delegate {

    override suspend fun commitImport(previewToken: String, grant: PackGrant): PackInfo {
        val info = delegate.commitImport(previewToken, grant)
        // The import dialog's explicit write checks are the initial grant.
        // Everything else starts off; later management toggles use the same
        // store through setPackWriteToolEnabled. A revoke or seed that cannot
        // be persisted throws: the pack is imported, but no write tool is
        // granted and the caller sees the red card.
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
        return info
    }

    override suspend fun setEnabled(id: PackId, enabled: Boolean): PackResult {
        val result = delegate.setEnabled(id, enabled)
        if (result.isError) {
            return result
        }
        return try {
            permissions.removePack(id)
            result
        } catch (failure: PackException) {
            PackResult.failure(result.requestId, failure.diagnostic, result.elapsedMs)
        }
    }

    override suspend fun uninstall(id: PackId): UninstallReport {
        val report = delegate.uninstall(id)
        return try {
            permissions.removePack(id)
            report
        } catch (failure: PackException) {
            report.copy(failure = failure.diagnostic)
        }
    }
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
) : PackHostEnvironment {

    override val frameworkPackLibVersion: PackLibVersion = PackLibVersion.CURRENT

    private val providers: Map<ComponentKind, PackRuntimeProvider> by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED
    ) {
        mapOf(
            ComponentKind.JS to JsPackRuntimeProvider(),
            ComponentKind.DEX to DexPackRuntimeProvider(),
            ComponentKind.NATIVE to NativePackRuntimeProvider(defaultNativeLoadMode),
        )
    }

    override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? =
        providers[kind]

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
            return AndroidPackHostEnvironment(
                packsRoot = layout.packsRoot,
                platform = PackPlatform(
                    sdkInt = Build.VERSION.SDK_INT,
                    supportedAbis = abis,
                    pageSizeBytes = pageSize,
                ),
                defaultNativeLoadMode = nativeMode,
            )
        }
    }
}