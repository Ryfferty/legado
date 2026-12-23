package io.legado.app.help.pack

import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.IsolationLevel
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadModeAware
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativeLoadPolicyAwareProvider
import io.legado.pack.api.NativeLoadPolicyResolver
import io.legado.pack.api.NativeLoadPolicySource
import io.legado.pack.api.NativeLoadPreflight
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.api.RuntimeCapabilities
import io.legado.pack.api.RuntimeTrust
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Host environment for the F2-02 tests: a mutable policy source whose
 * current value is read on every call (never cached), exactly like the
 * production [io.legado.app.help.config.AppConfig]-backed source.
 */
internal class NativePolicyEnvironment(
    override val packsRoot: File,
    override val platform: PackPlatform,
    override val defaultNativeLoadMode: NativeLoadMode,
    private val providers: Map<ComponentKind, PackRuntimeProvider>,
) : PackHostEnvironment, NativeLoadPolicySource {

    @Volatile
    var policy: NativeLoadPolicy = NativeLoadPolicy.AUTO

    /** Number of times the manager asked this source for a policy snapshot. */
    val policyReads = AtomicInteger()

    override val frameworkPackLibVersion: PackLibVersion = PackLibVersion(1, 0, 0)

    override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = providers[kind]

    override fun currentNativeLoadPolicy(): NativeLoadPolicy {
        policyReads.incrementAndGet()
        return policy
    }
}

/**
 * A loaded native instance as the real provider reports it: it exposes the
 * mode it was loaded with ([NativeLoadModeAware]) and never changes it.
 */
internal class RecordingNativeInstance(
    override val ref: PackRef,
    override val componentId: String,
    override val loadedNativeLoadMode: NativeLoadMode,
) : PackInstance, NativeLoadModeAware {

    @Volatile
    override var closed: Boolean = false
        private set

    val invokes = AtomicInteger()
    val closes = AtomicInteger()

    /** Optional hook run inside [invoke] (latches for in-flight tests). */
    @Volatile
    var onInvoke: (() -> Unit)? = null

    /** What [close] will report; switched to resident by the residency tests. */
    @Volatile
    var closeOutcome: CloseOutcome = CloseOutcome.released()

    override fun invoke(command: String, argJson: String, call: PackCallContext): String {
        call.checkActive()
        invokes.incrementAndGet()
        onInvoke?.invoke()
        call.checkActive()
        return argJson
    }

    override fun close(): CloseOutcome {
        closed = true
        closes.incrementAndGet()
        return closeOutcome
    }
}

/**
 * Policy-aware stand-in for [io.legado.pack.runtime.nativebridge.NativePackRuntimeProvider]:
 * its probe runs the real [NativeLoadPreflight] and its load resolves the
 * instance mode through the real [NativeLoadPolicyResolver], so the manager
 * wiring is exercised against the production mode logic.
 */
internal class RecordingNativeProvider(
    private val buildDefault: () -> NativeLoadMode,
) : PackRuntimeProvider, NativeLoadPolicyAwareProvider {

    override val kind = ComponentKind.NATIVE
    override val trust = RuntimeTrust.TRUSTED_IN_PROCESS
    override val capabilities = RuntimeCapabilities(
        hardCancellation = false,
        safeUnload = true,
        fileIsolation = IsolationLevel.NONE,
        networkIsolation = IsolationLevel.NONE,
        jsSandbox = IsolationLevel.NONE,
    )

    /** Policy snapshot of every probe of a load session, in order. */
    val probePolicies = CopyOnWriteArrayList<NativeLoadPolicy>()

    /** Policy snapshot of every load, in order. */
    val loadPolicies = CopyOnWriteArrayList<NativeLoadPolicy>()

    /** Policy-aware probe calls whose component is not native would be a wiring bug. */
    val instances = CopyOnWriteArrayList<RecordingNativeInstance>()

    @Volatile
    var onProbe: (() -> Unit)? = null

    @Volatile
    var loadFailure: Exception? = null

    /** The last (ref, context) the manager handed to a load, for driving the real provider afterwards. */
    @Volatile
    var lastLoad: Pair<PackRef, PackContext>? = null

    override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability =
        probe(component, platform, NativeLoadPolicy.AUTO)

    override fun probe(
        component: ComponentSpec,
        platform: PackPlatform,
        policy: NativeLoadPolicy,
    ): RuntimeAvailability {
        probePolicies += policy
        onProbe?.invoke()
        return if (component is ComponentSpec.Native) {
            NativeLoadPreflight.check(component, platform, policy, buildDefault())
        } else {
            RuntimeAvailability.Unavailable(
                io.legado.pack.api.PackDiagnostic(
                    io.legado.pack.api.PackErrorCode.UNSUPPORTED,
                    "native provider received ${component.kind.wire}",
                ),
            )
        }
    }

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
    ): PackInstance = load(ref, component, context, call, NativeLoadPolicy.AUTO)

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
        policy: NativeLoadPolicy,
    ): PackInstance {
        loadPolicies += policy
        lastLoad = ref to context
        loadFailure?.let { throw it }
        val native = component as ComponentSpec.Native
        val mode = NativeLoadPolicyResolver.effectiveMode(native, policy, buildDefault())
        val instance = RecordingNativeInstance(ref, component.id, mode)
        instances += instance
        return instance
    }
}

/**
 * A provider that did not adopt [NativeLoadPolicyAwareProvider]: the manager
 * must keep calling its original signatures (equivalent to AUTO) and must not
 * read the host policy for it.
 */
internal class LegacyNativeProvider : PackRuntimeProvider {

    override val kind = ComponentKind.NATIVE
    override val trust = RuntimeTrust.TRUSTED_IN_PROCESS
    override val capabilities = RuntimeCapabilities(
        hardCancellation = false,
        safeUnload = true,
        fileIsolation = IsolationLevel.NONE,
        networkIsolation = IsolationLevel.NONE,
        jsSandbox = IsolationLevel.NONE,
    )

    val probes = AtomicInteger()
    val loads = AtomicInteger()
    val instances = CopyOnWriteArrayList<RecordingNativeInstance>()

    override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability {
        probes.incrementAndGet()
        return RuntimeAvailability.Available
    }

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
    ): PackInstance {
        loads.incrementAndGet()
        val instance = RecordingNativeInstance(ref, component.id, NativeLoadMode.FILE)
        instances += instance
        return instance
    }
}

/**
 * Policy-aware stand-in for a JS provider: it records the policy it was
 * given but has no native load mode at all.
 */
internal class RecordingJsProvider : PackRuntimeProvider, NativeLoadPolicyAwareProvider {

    override val kind = ComponentKind.JS
    override val trust = RuntimeTrust.SANDBOXED_JS
    override val capabilities = RuntimeCapabilities(
        hardCancellation = false,
        safeUnload = true,
        fileIsolation = IsolationLevel.ENFORCED,
        networkIsolation = IsolationLevel.ENFORCED,
        jsSandbox = IsolationLevel.ENFORCED,
    )

    val probes = AtomicInteger()
    val loads = AtomicInteger()
    val instances = CopyOnWriteArrayList<RecordingNativeInstance>()

    override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability {
        probes.incrementAndGet()
        return RuntimeAvailability.Available
    }

    override fun probe(component: ComponentSpec, platform: PackPlatform, policy: NativeLoadPolicy): RuntimeAvailability =
        probe(component, platform)

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
    ): PackInstance {
        loads.incrementAndGet()
        val instance = RecordingNativeInstance(ref, component.id, NativeLoadMode.FILE)
        instances += instance
        return instance
    }

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
        policy: NativeLoadPolicy,
    ): PackInstance = load(ref, component, context, call)
}

/** A ZIP pack with one component and one `hello` command. */
internal object NativePolicyPack {

    const val NATIVE_PATH = "libs/arm64-v8a/libhello.so"

    fun manifestJson(
        id: String,
        declaredMode: String? = null,
        jsComponent: Boolean = false,
    ): String {
        val component = if (jsComponent) {
            """{"id":"main","type":"js","entry":"main.js"}"""
        } else {
            val mode = declaredMode?.let { ""","mode":"$it"""" } ?: ""
            """{"id":"main","type":"native","path":"$NATIVE_PATH","abi":"arm64-v8a"$mode}"""
        }
        return """{"schemaVersion":1,"id":"$id","name":"Native Policy $id","version":"1.0.0","versionCode":1,""" +
            """"packLib":">=1.0.0 <2.0.0","capabilities":["SOURCE_COMMANDS"],"components":[$component],""" +
            """"commands":[{"name":"hello","component":"main","source":true}]}"""
    }

    fun zip(manifestJson: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("pack.json"))
            zip.write(manifestJson.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            val (name, content) = if (manifestJson.contains("\"type\":\"js\"")) {
                "main.js" to "globalThis.__packExports = { hello: function (arg) { return arg; } };"
            } else {
                NATIVE_PATH to "not-a-real-native-library"
            }
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    fun grant(preview: ImportPreview): PackGrant = PackGrant(
        permissionHash = preview.permissionHash,
        networkOpenApproved = true,
    )

    fun nativeComponent(manifest: PackManifest, id: String = "main"): ComponentSpec.Native =
        manifest.components.single { it.id == id } as ComponentSpec.Native
}

/**
 * One [DefaultPackManager] wired to a [NativePolicyEnvironment] and a
 * recording provider, with install/invoke helpers.
 */
internal class NativePolicyHarness(
    root: File,
    sdkInt: Int = 36,
    buildDefault: NativeLoadMode = NativeLoadMode.FILE,
    nativeProvider: PackRuntimeProvider = RecordingNativeProvider { buildDefault },
    jsProvider: PackRuntimeProvider? = null,
) {
    val registry = PackRegistry()
    val environment = NativePolicyEnvironment(
        packsRoot = root,
        platform = PackPlatform(sdkInt = sdkInt, supportedAbis = setOf(NativeAbi.ARM64_V8A)),
        defaultNativeLoadMode = buildDefault,
        providers = buildMap<ComponentKind, PackRuntimeProvider> {
            put(ComponentKind.NATIVE, nativeProvider)
            jsProvider?.let { put(ComponentKind.JS, it) }
        },
    )
    val manager = DefaultPackManager(environment, registry)

    val policyReads: Int get() = environment.policyReads.get()

    suspend fun install(
        id: String,
        declaredMode: String? = null,
        jsComponent: Boolean = false,
    ): io.legado.pack.api.PackInfo {
        val preview = manager.prepareImport(
            ByteArrayInputStream(NativePolicyPack.zip(NativePolicyPack.manifestJson(id, declaredMode, jsComponent))),
            io.legado.pack.api.PackImportHint(),
        )
        return manager.commitImport(preview.token, NativePolicyPack.grant(preview))
    }

    fun invoke(id: String, argJson: String = "{}", timeoutMs: Long = 10_000L): PackResult =
        manager.invokeBlocking(PackId.require(id), "hello", argJson, PackCaller.Host, timeoutMs)

    fun close() {
        runCatching { manager.close() }
        runCatching { registry.close() }
    }
}
