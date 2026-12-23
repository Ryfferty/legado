package io.legado.pack.runtime.nativebridge

import io.legado.pack.TestPacks
import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.IsolationLevel
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativeLoadPolicyResolver
import io.legado.pack.api.NativeLoadPreflight
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.api.RuntimeCapabilities
import io.legado.pack.api.RuntimeTrust
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.manager.FakeInstance
import io.legado.pack.manager.PackFixtures
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Batch 9, F2-02 (W3-L): the global native load policy at the provider layer.
 *
 * * [NativeLoadPolicyResolver] is the one effective-mode function for every
 *   policy and every pack declaration;
 * * the original `probe` / `load` / `NativeLoadPreflight.check` signatures
 *   keep their descriptors and behave exactly like `AUTO`;
 * * the load path resolves its mode through the same resolver as the
 *   preflight (observed through the same-module `resolvedModeObserver` seam);
 * * `force_memfd` below API 30 is rejected before any file is staged and
 *   never falls back to file loading.
 */
class NativeLoadPolicyProviderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val managers = ArrayList<DefaultPackManager>()

    private val registries = ArrayList<PackRegistry>()

    @Before
    fun setUp() {
        managers.clear()
        registries.clear()
    }

    @After
    fun tearDown() {
        managers.forEach { runCatching { it.close() } }
        registries.forEach { runCatching { it.close() } }
    }

    private fun component(requested: NativeLoadMode?): ComponentSpec.Native =
        ComponentSpec.Native(
            id = "main",
            path = io.legado.pack.api.RelativePath.require("libs/arm64-v8a/libhello.so"),
            abi = NativeAbi.ARM64_V8A,
            requestedMode = requested,
        )

    private fun platform(sdkInt: Int): PackPlatform =
        PackPlatform(sdkInt = sdkInt, supportedAbis = setOf(NativeAbi.ARM64_V8A))

    /** Sentinel thrown by the seam: stops `load` right after the mode was resolved. */
    private class ResolvedModeObserved : RuntimeException("resolved-mode-observed")

    // ------------------------------------------------------------------
    // The single resolver
    // ------------------------------------------------------------------

    @Test
    fun resolverIsTheSingleEffectiveModeFunctionForEveryPolicyAndPack() {
        val requestedModes = listOf(null, NativeLoadMode.FILE, NativeLoadMode.MEMFD)
        val buildDefaults = listOf(NativeLoadMode.FILE, NativeLoadMode.MEMFD)

        for (requested in requestedModes) {
            for (buildDefault in buildDefaults) {
                val pack = component(requested)
                // auto: the pack declaration wins, otherwise the build default.
                assertEquals(
                    requested ?: buildDefault,
                    NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.AUTO, buildDefault),
                )
                // Both forced tiers override every pack, including one with
                // an explicit requestedMode, and ignore the build default.
                assertEquals(
                    NativeLoadMode.FILE,
                    NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_FILE, buildDefault),
                )
                assertEquals(
                    NativeLoadMode.MEMFD,
                    NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_MEMFD, buildDefault),
                )
            }
        }

        // Strict wire parsing: lowercase and case-sensitive only.
        listOf(
            "auto" to NativeLoadPolicy.AUTO,
            "force_file" to NativeLoadPolicy.FORCE_FILE,
            "force_memfd" to NativeLoadPolicy.FORCE_MEMFD,
        ).forEach { (wire, policy) ->
            assertEquals(policy, NativeLoadPolicy.parse(wire))
            assertEquals(wire, policy.wire)
        }
        listOf<String?>(
            null,
            "",
            "AUTO",
            "Force_File",
            "force_file ",
            " memfd",
            "memfd",
            "file",
            "force_memfd\u0000",
        ).forEach { illegal ->
            assertNull("'$illegal' must not parse", NativeLoadPolicy.parse(illegal))
        }
        assertEquals(listOf("auto", "force_file", "force_memfd"), NativeLoadPolicy.entries.map { it.wire })

        // The shared API gate, evaluated on the effective mode.
        fun resolve(
            requested: NativeLoadMode?,
            sdkInt: Int,
            policy: NativeLoadPolicy,
            buildDefault: NativeLoadMode = NativeLoadMode.FILE,
        ) = NativeLoadPolicyResolver.resolve(component(requested), platform(sdkInt), policy, buildDefault)

        // Every tier is allowed on API 30+.
        NativeLoadPolicy.entries.forEach { policy ->
            val onApi30 = resolve(NativeLoadMode.MEMFD, 30, policy)
            assertEquals(
                NativeLoadPolicyResolver.effectiveMode(component(NativeLoadMode.MEMFD), policy, NativeLoadMode.FILE),
                onApi30.mode,
            )
            assertNull(onApi30.failure)
        }

        // force_file also rescues a build default of MEMFD on an old host.
        val forcedFileOnOldHost = resolve(null, 29, NativeLoadPolicy.FORCE_FILE, NativeLoadMode.MEMFD)
        assertEquals(NativeLoadMode.FILE, forcedFileOnOldHost.mode)
        assertNull(forcedFileOnOldHost.failure)

        // force_memfd below API 30: explicit UNSUPPORTED with guidance, for
        // every pack declaration (a pack declaring file does not escape).
        requestedModes.forEach { requested ->
            val rejected = resolve(requested, 29, NativeLoadPolicy.FORCE_MEMFD)
            assertEquals(NativeLoadMode.MEMFD, rejected.mode)
            val failure = rejected.failure
            assertNotNull(rejected.failure)
            assertEquals(PackErrorCode.UNSUPPORTED, failure!!.code)
            assertTrue(failure.isRedCard)
            assertTrue(failure.message.contains("API 30"))
            assertEquals("该档需 API≥30", failure.details["guidance"])
            assertEquals("force_memfd", failure.details["policy"])
            assertEquals("memfd", failure.details["effectiveMode"])
            assertEquals("29", failure.details["sdkInt"])
            assertEquals("30", failure.details["requiredApi"])
            assertEquals("forbidden", failure.details["fallback"])
        }

        // auto on an old host keeps the pre-existing diagnostic for a pack
        // (or a build default) that asks for MEMFD.
        val autoPackMemfd = resolve(NativeLoadMode.MEMFD, 29, NativeLoadPolicy.AUTO)
        assertEquals(NativeLoadMode.MEMFD, autoPackMemfd.mode)
        assertNotNull(autoPackMemfd.failure)
        val autoFailure = autoPackMemfd.failure!!
        assertEquals(PackErrorCode.NATIVE_PLATFORM, autoFailure.code)
        assertEquals("memfd", autoFailure.details["requestedMode"])
        val autoBuildDefaultMemfd = resolve(null, 29, NativeLoadPolicy.AUTO, NativeLoadMode.MEMFD)
        assertNotNull(autoBuildDefaultMemfd.failure)
        assertEquals(PackErrorCode.NATIVE_PLATFORM, autoBuildDefaultMemfd.failure!!.code)
    }

    // ------------------------------------------------------------------
    // Legacy signatures = AUTO
    // ------------------------------------------------------------------

    @Test
    fun legacyProviderAndPreflightSignaturesKeepTheirDescriptorsAndBehaveAsAuto() {
        val providerType = NativePackRuntimeProvider::class.java
        // The original public descriptors still exist.
        providerType.getMethod(
            "probe",
            ComponentSpec::class.java,
            PackPlatform::class.java,
        )
        providerType.getMethod(
            "load",
            PackRef::class.java,
            ComponentSpec::class.java,
            PackContext::class.java,
            PackCallContext::class.java,
        )
        val preflight = NativeLoadPreflight::class.java.getMethod(
            "check",
            ComponentSpec.Native::class.java,
            PackPlatform::class.java,
            NativeLoadMode::class.java,
        )
        assertSame(RuntimeAvailability::class.java, preflight.returnType)

        // No abstract member was added to PackRuntimeProvider: probe still
        // takes exactly two arguments and load exactly four there.
        val legacy = PackRuntimeProvider::class.java.declaredMethods
            .filter { !it.isSynthetic }
            .filter { it.name == "probe" || it.name == "load" }
            .map { it.name to it.parameterTypes.size }
            .toSet()
        assertEquals(setOf("probe" to 2, "load" to 4), legacy)

        val requestedModes = listOf(null, NativeLoadMode.FILE, NativeLoadMode.MEMFD)
        val buildDefaults = listOf(NativeLoadMode.FILE, NativeLoadMode.MEMFD)
        for (sdkInt in listOf(29, 36)) {
            for (buildDefault in buildDefaults) {
                val provider = NativePackRuntimeProvider(buildDefault)
                for (requested in requestedModes) {
                    val pack = component(requested)
                    val platform = platform(sdkInt)

                    // Legacy probe == policy-aware probe under AUTO, value for value.
                    assertEquals(
                        provider.probe(pack, platform),
                        provider.probe(pack, platform, NativeLoadPolicy.AUTO),
                    )
                    // Legacy preflight == policy-aware preflight under AUTO.
                    assertEquals(
                        NativeLoadPreflight.check(pack, platform, buildDefault),
                        NativeLoadPreflight.check(pack, platform, NativeLoadPolicy.AUTO, buildDefault),
                    )
                    // Both are the resolver's verdict.
                    val resolved = NativeLoadPolicyResolver.resolve(pack, platform, NativeLoadPolicy.AUTO, buildDefault)
                    val legacyProbe = provider.probe(pack, platform)
                    if (resolved.failure == null) {
                        assertTrue(legacyProbe is RuntimeAvailability.RequiresDeviceProbe)
                        assertTrue(
                            (legacyProbe as RuntimeAvailability.RequiresDeviceProbe).reason
                                .contains(resolved.mode.wire),
                        )
                    } else {
                        val gateFailure = resolved.failure
                        assertNotNull(gateFailure)
                        assertEquals(
                            RuntimeAvailability.Unavailable(gateFailure),
                            legacyProbe,
                        )
                    }

                    // Force_memfd below API 30 is refused by the preflight
                    // itself; above API 30 every tier only needs a device probe.
                    val forced = provider.probe(pack, platform, NativeLoadPolicy.FORCE_MEMFD)
                    if (sdkInt < NativeLoadPolicyResolver.MEMFD_MIN_API) {
                        val failure = (forced as RuntimeAvailability.Unavailable).failure
                        assertEquals(PackErrorCode.UNSUPPORTED, failure.code)
                        assertEquals("该档需 API≥30", failure.details["guidance"])
                    } else {
                        assertTrue(forced is RuntimeAvailability.RequiresDeviceProbe)
                    }
                    assertTrue(provider.probe(pack, platform, NativeLoadPolicy.FORCE_FILE) is RuntimeAvailability.RequiresDeviceProbe)
                }
            }
        }

        // A non-native component is still rejected by the native provider.
        val js = ComponentSpec.Js("main", io.legado.pack.api.RelativePath.require("main.js"))
        val wrongKind = NativePackRuntimeProvider(NativeLoadMode.FILE).probe(js, platform(36), NativeLoadPolicy.FORCE_FILE)
        assertEquals(PackErrorCode.UNSUPPORTED, (wrongKind as RuntimeAvailability.Unavailable).failure.code)
    }

    // ------------------------------------------------------------------
    // probe and load share the resolver
    // ------------------------------------------------------------------

    @Test
    fun loadResolvesTheSameModeAsPreflightForEveryPolicyAndPack() = runBlocking {
        val fixture = captureNativeContext(sdkInt = 36, buildDefault = NativeLoadMode.FILE)
        val context = fixture.context
        val component = context.manifest.componentById("main") as ComponentSpec.Native
        assertEquals(NativeLoadMode.MEMFD, component.requestedMode)
        val call = PackCallContext.after("native-policy-load", fixture.ref, PackCaller.Host, 10_000L)

        val buildDefaults = listOf(NativeLoadMode.FILE, NativeLoadMode.MEMFD)
        for (buildDefault in buildDefaults) {
            val provider = NativePackRuntimeProvider(buildDefault)
            for (policy in NativeLoadPolicy.entries) {
                val seen = ArrayList<Pair<NativeLoadPolicy, NativeLoadMode>>()
                provider.resolvedModeObserver = { snapshot, mode ->
                    seen += snapshot to mode
                    throw ResolvedModeObserved()
                }
                val thrown = runCatching {
                    provider.load(fixture.ref, component, context, call, policy)
                }.exceptionOrNull()
                assertTrue("the seam must stop the load: $thrown", thrown is ResolvedModeObserved)

                // The load resolved exactly the mode the single resolver (and
                // therefore the preflight) resolves for the same inputs.
                val expected = NativeLoadPolicyResolver.effectiveMode(component, policy, buildDefault)
                assertEquals(policy to expected, seen.single())
                val preflight = NativeLoadPreflight.check(component, context.platform, policy, buildDefault)
                assertTrue(preflight is RuntimeAvailability.RequiresDeviceProbe)
                assertTrue(
                    (preflight as RuntimeAvailability.RequiresDeviceProbe).reason.contains(expected.wire),
                )
            }
        }
    }

    @Test
    fun forceMemfdLoadBelowApi30IsRejectedBeforeStagingAndNeverFallsBackToFile() = runBlocking {
        val fixture = captureNativeContext(sdkInt = 29, buildDefault = NativeLoadMode.MEMFD)
        val context = fixture.context
        val component = context.manifest.componentById("main") as ComponentSpec.Native
        val call = PackCallContext.after("native-policy-gate", fixture.ref, PackCaller.Host, 10_000L)

        // Reaching load directly, without consulting the preflight result,
        // still yields the same explicit rejection from the same resolver.
        val provider = NativePackRuntimeProvider(NativeLoadMode.MEMFD)
        var seamInvoked = false
        provider.resolvedModeObserver = { _, _ -> seamInvoked = true }
        val thrown = runCatching {
            provider.load(fixture.ref, component, context, call, NativeLoadPolicy.FORCE_MEMFD)
        }.exceptionOrNull()
        assertTrue("expected PackException, got $thrown", thrown is PackException)
        val failure = (thrown as PackException).diagnostic
        assertEquals(PackErrorCode.UNSUPPORTED, failure.code)
        assertTrue(failure.isRedCard)
        assertEquals("该档需 API≥30", failure.details["guidance"])
        assertEquals("force_memfd", failure.details["policy"])
        assertFalse("the gate must reject before any mode reaches staging", seamInvoked)

        // Same verdict from the preflight and from the resolver.
        val preflight = NativeLoadPreflight.check(component, context.platform, NativeLoadPolicy.FORCE_MEMFD, NativeLoadMode.MEMFD)
        assertEquals(
            failure,
            (preflight as RuntimeAvailability.Unavailable).failure,
        )
        assertEquals(
            failure,
            NativeLoadPolicyResolver.resolve(component, context.platform, NativeLoadPolicy.FORCE_MEMFD, NativeLoadMode.MEMFD)
                .failure,
        )

        // No silent fallback: force_file is a different, explicit tier and is
        // allowed on this host; force_memfd never turns into it.
        val fileProvider = NativePackRuntimeProvider(NativeLoadMode.MEMFD)
        var fileMode: NativeLoadMode? = null
        fileProvider.resolvedModeObserver = { _, mode ->
            fileMode = mode
            throw ResolvedModeObserved()
        }
        val fileThrown = runCatching {
            fileProvider.load(fixture.ref, component, context, call, NativeLoadPolicy.FORCE_FILE)
        }.exceptionOrNull()
        assertTrue(fileThrown is ResolvedModeObserved)
        assertEquals(NativeLoadMode.FILE, fileMode)

        // auto keeps the pack's declaration, which this host cannot honour.
        val autoProvider = NativePackRuntimeProvider(NativeLoadMode.MEMFD)
        val autoThrown = runCatching {
            autoProvider.load(fixture.ref, component, context, call, NativeLoadPolicy.AUTO)
        }.exceptionOrNull() as PackException
        assertEquals(PackErrorCode.NATIVE_PLATFORM, autoThrown.diagnostic.code)
    }

    // ------------------------------------------------------------------
    // fixture: a real PackContext handed to a native provider by the manager
    // ------------------------------------------------------------------

    private class CapturedContext(val ref: PackRef, val context: PackContext)

    /** Stands in for the native runtime so the manager hands over a real [PackContext]. */
    private class ContextCapturingProvider : PackRuntimeProvider {
        var captured: CapturedContext? = null

        override val kind = ComponentKind.NATIVE
        override val trust = RuntimeTrust.TRUSTED_IN_PROCESS
        override val capabilities = RuntimeCapabilities(
            hardCancellation = false,
            safeUnload = true,
            fileIsolation = IsolationLevel.NONE,
            networkIsolation = IsolationLevel.NONE,
            jsSandbox = IsolationLevel.NONE,
        )

        override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability =
            RuntimeAvailability.Available

        override fun load(
            ref: PackRef,
            component: ComponentSpec,
            context: PackContext,
            call: PackCallContext,
        ): PackInstance {
            captured = CapturedContext(ref, context)
            return FakeInstance(ref, component.id, closer = { CloseOutcome.released() })
        }
    }

    private class PolicyEnvironment(
        override val packsRoot: File,
        override val platform: PackPlatform,
        override val defaultNativeLoadMode: NativeLoadMode,
        private val providers: Map<ComponentKind, PackRuntimeProvider>,
    ) : PackHostEnvironment {
        override val frameworkPackLibVersion = PackLibVersion(1, 0, 0)
        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = providers[kind]
    }

    private suspend fun captureNativeContext(
        sdkInt: Int,
        buildDefault: NativeLoadMode,
    ): CapturedContext {
        val root = temp.newFolder("packs-$sdkInt-$buildDefault")
        val registry = PackRegistry().also { registries += it }
        val capturing = ContextCapturingProvider()
        val manager = DefaultPackManager(
            PolicyEnvironment(
                packsRoot = root,
                platform = platform(sdkInt),
                defaultNativeLoadMode = buildDefault,
                providers = mapOf(ComponentKind.NATIVE to capturing),
            ),
            registry,
        ).also { managers += it }
        val id = "native-policy"
        val manifestJson = TestPacks.manifestJson(
            id = id,
            name = "Native Policy",
            components = """[{"id":"main","type":"native","path":"libs/arm64-v8a/libhello.so","abi":"arm64-v8a","mode":"memfd"}]""",
        )
        val content = PackFixtures.zip(
            manifestJson,
            mapOf("libs/arm64-v8a/libhello.so" to "not-a-real-native-library"),
        )
        val installed = PackFixtures.install(manager, content)
        assertEquals(PackState.ENABLED, installed.info.state)

        val result = manager.invokeBlocking(PackId.require(id), "hello", "{}", PackCaller.Host, 10_000L)
        assertEquals(PackCallStatus.OK, result.status)
        val captured = capturing.captured
        assertNotNull("the manager must have handed the native provider a context", captured)
        return captured!!
    }
}
