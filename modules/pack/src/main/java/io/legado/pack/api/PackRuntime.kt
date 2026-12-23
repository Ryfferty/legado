package io.legado.pack.api

/**
 * Host platform facts injected by the app. Constructing this in pure JVM tests
 * is intentional; the framework module never reads Android `Build` itself.
 */
data class PackPlatform(
    val sdkInt: Int,
    val supportedAbis: Set<NativeAbi>,
    val pageSizeBytes: Int = 4096,
) {
    init {
        require(sdkInt >= 1) { "sdkInt must be >= 1" }
        require(pageSizeBytes >= 4096 && Integer.bitCount(pageSizeBytes) == 1) {
            "pageSizeBytes must be a power of two >= 4096"
        }
    }
}

enum class RuntimeTrust {
    /** Rhino-based JS with an explicit deny-all Java bridge and no host objects. */
    SANDBOXED_JS,

    /** DEX/native code runs inside the app process. ClassLoader/native loading is not a security sandbox. */
    TRUSTED_IN_PROCESS,
}

enum class IsolationLevel {
    /** The host can actually enforce the boundary for calls through this runtime. */
    ENFORCED,

    /** The runtime cooperates, but trusted code may bypass the primitive. */
    COOPERATIVE,

    NONE,
}

/**
 * What a concrete runtime provider can actually enforce. These values must be
 * reported by the provider, never inferred from a manifest declaration.
 */
data class RuntimeCapabilities(
    val hardCancellation: Boolean,
    val safeUnload: Boolean,
    val fileIsolation: IsolationLevel,
    val networkIsolation: IsolationLevel,
    val jsSandbox: IsolationLevel,
)

sealed interface RuntimeAvailability {
    /** The provider has checked the actual component file and can load it on demand. */
    data object Available : RuntimeAvailability

    /** A known hard failure (wrong ABI, unsupported API, missing symbol, ...). */
    data class Unavailable(val failure: PackDiagnostic) : RuntimeAvailability

    /**
     * Manifest/static facts are compatible, but only a device probe or first
     * load can establish availability. The host must not display this as
     * "supported" yet.
     */
    data class RequiresDeviceProbe(val reason: String) : RuntimeAvailability
}

/**
 * Result of releasing a runtime instance. [stillResident] means code may still
 * be mapped/executing; [needsRestart] means the host cannot safely reload a
 * different revision in this process.
 */
data class CloseOutcome(
    val released: Boolean,
    val stillResident: Boolean = !released,
    val needsRestart: Boolean = stillResident,
    val failure: PackDiagnostic? = null,
) {
    init {
        if (released) {
            require(!stillResident) { "released close outcome cannot still be resident" }
            require(!needsRestart) { "released close outcome cannot need a restart" }
        }
        if (needsRestart) {
            require(stillResident) { "needsRestart implies stillResident" }
        }
    }

    companion object {
        fun released(): CloseOutcome = CloseOutcome(released = true)

        fun resident(reason: String, needsRestart: Boolean = true): CloseOutcome =
            CloseOutcome(
                released = false,
                stillResident = true,
                needsRestart = needsRestart,
                failure = PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = reason,
                ),
            )

        fun failed(failure: PackDiagnostic, stillResident: Boolean = true): CloseOutcome =
            CloseOutcome(
                released = false,
                stillResident = stillResident,
                needsRestart = stillResident,
                failure = failure,
            )
    }
}

/**
 * Runtime handle for one component of one revision. Invocation happens on the
 * pack's own worker with a [PackCallContext] whose deadline/cancellation must
 * be checked by the implementation.
 */
interface PackInstance {
    val ref: PackRef
    val componentId: String
    val closed: Boolean

    fun invoke(command: String, argJson: String, call: PackCallContext): String

    /** Must be bounded by the host close budget and must not claim a kill it cannot perform. */
    fun close(): CloseOutcome
}

/**
 * Entry point contract for DEX components. The class named in a DEX manifest is
 * loaded with DexClassLoader on first use, checked to implement this interface,
 * then initialized once on the pack worker.
 *
 * [call] is the exact first command/self-test call that triggered loading. Its
 * deadline and cancellation cover class verification, top-level/static
 * initialization and the first invocation; the runtime must not restart the
 * clock. [PackContext] primitives receive this same call explicitly.
 */
interface PackEntry {
    fun initialize(context: PackContext, call: PackCallContext)

    fun invoke(command: String, argJson: String, call: PackCallContext): String

    fun close(): CloseOutcome
}

/**
 * A concrete component runtime (JS/DEX/native). Providers are installed by the
 * host; the manifest can declare components but cannot make a provider
 * available.
 *
 * JS providers must use their own Rhino ContextFactory and must not call the
 * global `Context.enter()` or the book-source `RhinoScriptEngine` bindings.
 * They must implement [PackJsProtocol] and expose only
 * [PackJsPrimitiveFacade] through the fixed `__packApi` object; DEX/native
 * providers must never be described as security sandboxes.
 */
interface PackRuntimeProvider {
    val kind: ComponentKind
    val trust: RuntimeTrust
    val capabilities: RuntimeCapabilities

    /**
     * Static/device capability check; must not execute package code.
     * [component] must have kind == [kind]; otherwise the provider returns
     * an Unsupported diagnostic instead of loading it.
     */
    fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability

    /**
     * Loads and initializes one component. [component] must have kind == [kind].
     * Called only on the pack worker and only after admission checks (enabled,
     * epoch, permission). [call] is the first call that triggered loading; the
     * same deadline/cancellation covers verification, top-level/static
     * initialization and the first command. It must not be re-timed. May throw
     * [PackException] with LOAD_FAILED/COMPONENT_MISSING/NATIVE_PLATFORM.
     */
    fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
    ): PackInstance
}

/**
 * Host-level global native load policy (batch 9, F2-02 / W3-L).
 *
 * The wire values are the persisted `nativeLoadMode` setting: a lowercase,
 * case-sensitive string enum. The settings page and the MCP
 * `set_app_setting` / `get_app_settings` tools read and write that single
 * key; this enum is its typed form inside the framework.
 *
 * * [AUTO] — the pack's declared `mode` wins; a pack that declares none uses
 *   the host build default, which already encodes the SDK branch.
 * * [FORCE_FILE] / [FORCE_MEMFD] — the forced mode is the effective mode for
 *   every native component; a pack's declared mode never overrides it.
 *
 * A policy only decides how the *next* load session maps a library. An
 * instance that is already loaded keeps the mode it was loaded with; it is
 * never re-opened or hot-swapped when the setting changes.
 */
enum class NativeLoadPolicy(val wire: String) {
    AUTO("auto"),
    FORCE_FILE("force_file"),
    FORCE_MEMFD("force_memfd");

    companion object {
        /**
         * Strict parse: only the exact lowercase wire value is accepted.
         * Anything else (null, blank, upper-case or mixed-case variants)
         * yields null, so an illegal value can never silently select a
         * policy.
         */
        fun parse(raw: String?): NativeLoadPolicy? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * The single place that turns (component, policy, build default) into a
 * native load mode. The offline probe ([NativeLoadPreflight]) and the real
 * load ([io.legado.pack.runtime.nativebridge.NativePackRuntimeProvider]) both
 * call [effectiveMode] / [resolve] here: a second copy of the expression
 * would let a probe run under one policy and the load under another.
 */
object NativeLoadPolicyResolver {

    /** Minimum Android API that offers the public memfd path. */
    const val MEMFD_MIN_API: Int = 30

    /** Guidance attached to the explicit FORCE_MEMFD rejection below [MEMFD_MIN_API]. */
    const val FORCE_MEMFD_GUIDANCE: String = "该档需 API≥30"

    /**
     * One resolution. [failure] is the API-gate verdict: null means the mode
     * may be used, anything else is the explicit rejection (the caller must
     * surface it; a silent fallback to FILE is forbidden).
     */
    data class Resolution(val mode: NativeLoadMode, val failure: PackDiagnostic?)

    /**
     * The one effective-mode function:
     * `AUTO -> component.requestedMode ?: buildDefault`, otherwise the
     * forced mode, regardless of what the pack declared.
     */
    fun effectiveMode(
        component: ComponentSpec.Native,
        policy: NativeLoadPolicy,
        buildDefault: NativeLoadMode,
    ): NativeLoadMode = when (policy) {
        NativeLoadPolicy.AUTO -> component.requestedMode ?: buildDefault
        NativeLoadPolicy.FORCE_FILE -> NativeLoadMode.FILE
        NativeLoadPolicy.FORCE_MEMFD -> NativeLoadMode.MEMFD
    }

    /**
     * Effective mode plus the shared MEMFD API gate. The gate is evaluated
     * on the *effective* mode, so it also covers AUTO when the pack or the
     * build default asks for MEMFD on an older host.
     */
    fun resolve(
        component: ComponentSpec.Native,
        platform: PackPlatform,
        policy: NativeLoadPolicy,
        buildDefault: NativeLoadMode,
    ): Resolution {
        val mode = effectiveMode(component, policy, buildDefault)
        if (mode != NativeLoadMode.MEMFD || platform.sdkInt >= MEMFD_MIN_API) {
            return Resolution(mode, null)
        }
        return Resolution(mode, memfdRejection(policy, platform))
    }

    private fun memfdRejection(policy: NativeLoadPolicy, platform: PackPlatform): PackDiagnostic =
        when (policy) {
            // Batch 9 (F2-02): the forced-memory tier is a host policy the
            // device cannot honour, so it is an explicit UNSUPPORTED red
            // card with guidance. It is never reported as a pack defect and
            // never downgraded to file loading.
            NativeLoadPolicy.FORCE_MEMFD -> PackDiagnostic(
                code = PackErrorCode.UNSUPPORTED,
                message = "force_memfd native loading requires Android API $MEMFD_MIN_API or newer; " +
                    "file fallback is forbidden",
                details = mapOf(
                    "policy" to policy.wire,
                    "effectiveMode" to NativeLoadMode.MEMFD.wire,
                    "sdkInt" to platform.sdkInt.toString(),
                    "requiredApi" to MEMFD_MIN_API.toString(),
                    "guidance" to FORCE_MEMFD_GUIDANCE,
                    "fallback" to "forbidden",
                ),
            )

            // AUTO: the pack (or the build default) asked for MEMFD on a host
            // that cannot provide it. This is the pre-existing diagnostic and
            // keeps its code and detail shape unchanged.
            else -> PackDiagnostic(
                code = PackErrorCode.NATIVE_PLATFORM,
                message = "MEMFD native loading requires Android API 30 or newer",
                details = mapOf(
                    "requestedMode" to NativeLoadMode.MEMFD.wire,
                    "sdkInt" to platform.sdkInt.toString(),
                ),
            )
        }
}

/**
 * Optional provider capability (F2-02): probe and load bound to an immutable
 * load-session policy snapshot.
 *
 * The manager installs no new requirement on [PackRuntimeProvider]; it
 * safe-casts the provider it was given. A provider that does not implement
 * this interface keeps being called through the [PackRuntimeProvider]
 * signatures, which are equivalent to [NativeLoadPolicy.AUTO].
 */
interface NativeLoadPolicyAwareProvider : PackRuntimeProvider {

    /** Offline probe under [policy]; must not execute package code. */
    fun probe(component: ComponentSpec, platform: PackPlatform, policy: NativeLoadPolicy): RuntimeAvailability

    /** Loads one component under the same [policy] the probe was given. */
    fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
        policy: NativeLoadPolicy,
    ): PackInstance
}

/**
 * Optional host-side source of the current global native load policy
 * (F2-02). Implemented by the host environment; the framework never reads
 * a setting itself. Every call must re-read the host setting — a value
 * captured once at construction would hide later changes from new load
 * sessions.
 */
interface NativeLoadPolicySource {

    /** The current policy as an immutable enum value. */
    fun currentNativeLoadPolicy(): NativeLoadPolicy
}

/**
 * Optional: a loaded native instance reports the mode it was actually
 * loaded with. The host read-only outlet uses it to tell a pack whose
 * instance no longer matches the current policy from one that still does.
 */
interface NativeLoadModeAware {

    val loadedNativeLoadMode: NativeLoadMode
}

/** One loaded native instance and the mode it was loaded with. */
data class NativeInstanceMode(
    val componentId: String,
    val mode: NativeLoadMode,
)

/**
 * Read-only snapshot of one installed pack's native load-mode state (the
 * D-03 data source for `pendingRestartPacks`). It describes what *is*
 * loaded; it never loads, reloads or closes anything.
 *
 * [loadedInstances] holds every loaded instance whose provider reports its
 * mode; [unknownInstanceModes] lists loaded instances whose provider does
 * not. An instance with an unknown mode is never reported as a mismatch.
 */
data class NativeLoadModeSnapshot(
    val ref: PackRef,
    val state: PackState,
    val policy: NativeLoadPolicy,
    val loadedInstances: List<NativeInstanceMode> = emptyList(),
    val unknownInstanceModes: List<String> = emptyList(),
    /** Component id -> the mode [policy] resolves to right now for every declared native component. */
    val effectiveModes: Map<String, NativeLoadMode> = emptyMap(),
    /** True when a load of this pack failed after its native code stayed mapped in this process. */
    val residentLoadFailure: Boolean = false,
) {
    /** True when at least one native instance of this pack is loaded in this process. */
    val hasLoadedInstance: Boolean
        get() = loadedInstances.isNotEmpty() || unknownInstanceModes.isNotEmpty()

    /** True when only a process restart can make this pack loadable again. */
    val needsProcessRestart: Boolean
        get() = state == PackState.NEEDS_RESTART || residentLoadFailure

    /**
     * True when at least one loaded instance was loaded in a mode other than
     * the one [policy] resolves to for the same component.
     */
    val hasModeMismatch: Boolean
        get() = loadedInstances.any { instance ->
            effectiveModes[instance.componentId]?.let { it != instance.mode } == true
        }
}

/**
 * The two `pendingRestartPacks` states of F2-02 (a closed set).
 */
enum class NativeRestartKind(val wire: String) {
    /**
     * The pack has a loaded instance whose mode differs from the current
     * policy; a disable/enable cycle whose close is confirmed released makes
     * the next load session use the new policy.
     */
    RELOADABLE("reloadable"),

    /** Native code of the pack is still resident; only a process restart clears it. */
    PROCESS_RESTART("process_restart");

    companion object {
        fun parse(raw: String?): NativeRestartKind? = entries.firstOrNull { it.wire == raw }
    }
}

/** One `pendingRestartPacks` entry: the pack and why it is pending. */
data class NativePendingRestart(
    val ref: PackRef,
    val kind: NativeRestartKind,
)

/**
 * Same-source pack counts for diagnostics. [enabled] follows the existing
 * lifecycle convention `state != DISABLED` (a quarantined NEEDS_RESTART pack
 * still has its enabled switch on); [needsRestart] and [loaded] let a
 * consumer refine that number without reading the manager a second time.
 */
data class PackLoadCounts(
    val installed: Int,
    val enabled: Int,
    val needsRestart: Int,
    val loaded: Int,
)

/**
 * Optional read-only facade over an already resolved manager (F2-02 / D-03).
 * Every method only reads in-memory state: no package code runs, no file is
 * touched and no runtime provider is constructed.
 */
interface NativeLoadModeReader {

    /**
     * One entry per installed pack that declares at least one native
     * component, evaluated against [policy]. Packs without native
     * components are not listed: the native load mode does not affect them.
     */
    fun nativeLoadModeSnapshots(policy: NativeLoadPolicy): List<NativeLoadModeSnapshot>

    /**
     * Packs that need attention before [policy] is fully in effect:
     * [NativeRestartKind.PROCESS_RESTART] for a pack whose native code is
     * resident, otherwise [NativeRestartKind.RELOADABLE] for a pack whose
     * loaded instance no longer matches [policy]. Empty when nothing is
     * pending.
     */
    fun pendingNativeRestarts(policy: NativeLoadPolicy): List<NativePendingRestart>

    /** Process-wide counts of installed, enabled, restart-pending and loaded packs. */
    fun packLoadCounts(): PackLoadCounts
}

/**
 * Pure preflight for native declarations. It deliberately never returns
 * [RuntimeAvailability.Available]: a manifest plus ABI/API compatibility is
 * not proof that the file can be mapped/loaded on the actual device.
 *
 * The mode (and the MEMFD API gate) always comes from
 * [NativeLoadPolicyResolver], the same function the load path uses.
 */
object NativeLoadPreflight {

    /** Original signature, kept for existing callers: equivalent to [NativeLoadPolicy.AUTO]. */
    fun check(
        component: ComponentSpec.Native,
        platform: PackPlatform,
        hostDefaultMode: NativeLoadMode,
    ): RuntimeAvailability = check(component, platform, NativeLoadPolicy.AUTO, hostDefaultMode)

    /** Batch 9 (F2-02): preflight under an immutable load-session policy snapshot. */
    fun check(
        component: ComponentSpec.Native,
        platform: PackPlatform,
        policy: NativeLoadPolicy,
        hostDefaultMode: NativeLoadMode,
    ): RuntimeAvailability {
        if (component.abi !in platform.supportedAbis) {
            return RuntimeAvailability.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.NATIVE_PLATFORM,
                    message = "native ABI ${component.abi.wire} is not supported by this host",
                    details = mapOf(
                        "abi" to component.abi.wire,
                        "supportedAbis" to platform.supportedAbis.joinToString(",") { it.wire },
                    ),
                ),
            )
        }
        if (component.abiVersion != PackNativeAbiV1.ABI_VERSION) {
            return RuntimeAvailability.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.NATIVE_PLATFORM,
                    message = "native ABI version ${component.abiVersion} is not supported",
                    details = mapOf("abiVersion" to component.abiVersion.toString()),
                ),
            )
        }
        // One resolver for both the probe and the load (F2-02). The gate
        // rejects explicitly; it never falls back to file loading.
        val resolved = NativeLoadPolicyResolver.resolve(component, platform, policy, hostDefaultMode)
        resolved.failure?.let { return RuntimeAvailability.Unavailable(it) }
        return RuntimeAvailability.RequiresDeviceProbe(
            "native ${resolved.mode.wire} loading must be verified on the actual device; " +
                "manifest, ABI and API level are not sufficient",
        )
    }
}