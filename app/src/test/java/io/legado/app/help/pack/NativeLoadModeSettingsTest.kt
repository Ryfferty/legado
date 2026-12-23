package io.legado.app.help.pack

import io.legado.app.help.config.NativeLoadModeSetting
import io.legado.app.web.mcp.McpNativeLoadModePlaceholder
import io.legado.app.web.mcp.McpSettingsCatalog
import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeInstanceMode
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativeLoadPolicyResolver
import io.legado.pack.api.NativeLoadPreflight
import io.legado.pack.api.NativePendingRestart
import io.legado.pack.api.NativeRestartKind
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLoadCounts
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.registry.PackRegistry
import io.legado.pack.runtime.nativebridge.NativePackRuntimeProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Batch 9, F2-02 (W3-L): the global native load mode (`nativeLoadMode`).
 *
 * Covers the §2A-1 test set on the JVM: the three policies one by one (auto
 * keeps each pack's declared behaviour; both forced tiers cover every pack,
 * including packs with an explicit `mode`), the policy source being read on
 * every call, the load-session snapshot (a latch interleaving), already
 * loaded instances keeping their mode across a switch, the two
 * disable/enable branches, in-flight calls not being interrupted, returning
 * to auto, `force_memfd` below API 30, the read-only outlets, and the
 * settings page / MCP sharing one key and one set of values.
 */
class NativeLoadModeSettingsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val harnesses = ArrayList<NativePolicyHarness>()

    private val registries = ArrayList<PackRegistry>()

    @Before
    fun setUp() {
        harnesses.clear()
        registries.clear()
        PackHost.resetForTest()
    }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        registries.forEach { runCatching { it.close() } }
        PackHost.resetForTest()
    }

    private fun nativeComponent(requested: NativeLoadMode?): ComponentSpec.Native =
        ComponentSpec.Native(
            id = "main",
            path = RelativePath.require(NativePolicyPack.NATIVE_PATH),
            abi = NativeAbi.ARM64_V8A,
            requestedMode = requested,
        )

    private val requestedModes = listOf(null, NativeLoadMode.FILE, NativeLoadMode.MEMFD)

    private fun platform(sdkInt: Int): PackPlatform =
        PackPlatform(sdkInt = sdkInt, supportedAbis = setOf(NativeAbi.ARM64_V8A))

    private fun harness(
        sdkInt: Int = 36,
        buildDefault: NativeLoadMode = NativeLoadMode.FILE,
        nativeProvider: PackRuntimeProvider = RecordingNativeProvider { buildDefault },
        jsProvider: PackRuntimeProvider? = null,
    ): NativePolicyHarness = NativePolicyHarness(
        root = temp.newFolder("packs-${harnesses.size}"),
        sdkInt = sdkInt,
        buildDefault = buildDefault,
        nativeProvider = nativeProvider,
        jsProvider = jsProvider,
    ).also { harnesses += it }

    private fun nativeProviderOf(harness: NativePolicyHarness): RecordingNativeProvider =
        harness.environment.runtimeProvider(ComponentKind.NATIVE) as RecordingNativeProvider

    private fun id(value: String): PackId = PackId.require(value)

    private fun currentRef(harness: NativePolicyHarness, packId: String): PackRef =
        harness.manager.info(id(packId))!!.ref

    // ------------------------------------------------------------------
    // The three policies, one by one
    // ------------------------------------------------------------------

    @Test
    fun autoPolicyKeepsPackDeclaredModeAndBuildDefault() {
        for (requested in requestedModes) {
            val pack = nativeComponent(requested)
            // auto: the pack declaration first, then the build default.
            assertEquals(
                requested ?: NativeLoadMode.FILE,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.AUTO, NativeLoadMode.FILE),
            )
            assertEquals(
                requested ?: NativeLoadMode.MEMFD,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.AUTO, NativeLoadMode.MEMFD),
            )
        }

        // "Each pack keeps its behaviour": under auto the policy-aware probe
        // is value-for-value the legacy probe for every pack on both API levels.
        val provider = NativePackRuntimeProvider(NativeLoadMode.FILE)
        for (sdkInt in listOf(29, 36)) {
            for (requested in requestedModes) {
                val pack = nativeComponent(requested)
                assertEquals(
                    provider.probe(pack, platform(sdkInt)),
                    provider.probe(pack, platform(sdkInt), NativeLoadPolicy.AUTO),
                )
                assertEquals(
                    NativeLoadPreflight.check(pack, platform(sdkInt), NativeLoadMode.FILE),
                    provider.probe(pack, platform(sdkInt), NativeLoadPolicy.AUTO),
                )
            }
        }
    }

    @Test
    fun forceFileOverridesEveryPackIncludingExplicitRequestedMode() {
        for (requested in requestedModes) {
            val pack = nativeComponent(requested)
            // The forced tier wins over the pack declaration and the build default.
            assertEquals(
                NativeLoadMode.FILE,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_FILE, NativeLoadMode.FILE),
            )
            assertEquals(
                NativeLoadMode.FILE,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_FILE, NativeLoadMode.MEMFD),
            )
            val resolved = NativeLoadPolicyResolver.resolve(pack, platform(29), NativeLoadPolicy.FORCE_FILE, NativeLoadMode.MEMFD)
            assertEquals(NativeLoadMode.FILE, resolved.mode)
            assertNull(resolved.failure)
            assertTrue(
                NativeLoadPreflight.check(pack, platform(29), NativeLoadPolicy.FORCE_FILE, NativeLoadMode.MEMFD)
                    is RuntimeAvailability.RequiresDeviceProbe,
            )
        }

        // Through the manager: a pack that declares memfd is still loaded
        // from a file under force_file, even with a memfd build default.
        val harness = harness(buildDefault = NativeLoadMode.MEMFD)
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("forced-file", declaredMode = "memfd") }
        harness.environment.policy = NativeLoadPolicy.FORCE_FILE
        assertEquals(PackCallStatus.OK, harness.invoke("forced-file").status)
        assertEquals(listOf(NativeLoadPolicy.FORCE_FILE), provider.loadPolicies)
        assertEquals(NativeLoadMode.FILE, provider.instances.single().loadedNativeLoadMode)
    }

    @Test
    fun forceMemfdOverridesEveryPackIncludingExplicitRequestedMode() {
        for (requested in requestedModes) {
            val pack = nativeComponent(requested)
            assertEquals(
                NativeLoadMode.MEMFD,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_MEMFD, NativeLoadMode.FILE),
            )
            assertEquals(
                NativeLoadMode.MEMFD,
                NativeLoadPolicyResolver.effectiveMode(pack, NativeLoadPolicy.FORCE_MEMFD, NativeLoadMode.MEMFD),
            )
            assertTrue(
                NativeLoadPreflight.check(pack, platform(36), NativeLoadPolicy.FORCE_MEMFD, NativeLoadMode.FILE)
                    is RuntimeAvailability.RequiresDeviceProbe,
            )
        }

        // Every pack, including the ones that declare a mode of their own.
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("forced-memfd-none") }
        runBlocking { harness.install("forced-memfd-file", declaredMode = "file") }
        runBlocking { harness.install("forced-memfd-memfd", declaredMode = "memfd") }
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        for (packId in listOf("forced-memfd-none", "forced-memfd-file", "forced-memfd-memfd")) {
            assertEquals(packId, PackCallStatus.OK, harness.invoke(packId).status)
        }
        assertEquals(List(3) { NativeLoadPolicy.FORCE_MEMFD }, provider.loadPolicies)
        assertEquals(
            List(3) { NativeLoadMode.MEMFD },
            provider.instances.map { it.loadedNativeLoadMode },
        )
    }

    @Test
    fun policySourceIsReadOnEveryCallAndBuildDefaultStaysTheConstructorValue() {
        val harness = harness(buildDefault = NativeLoadMode.FILE)
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("source-reads") }
        runBlocking { harness.install("source-reads-2") }

        assertEquals(PackCallStatus.OK, harness.invoke("source-reads").status)
        assertEquals(1, harness.policyReads)
        assertEquals(NativeLoadMode.FILE, provider.instances.single().loadedNativeLoadMode)

        // A cached instance is returned without consulting the policy source.
        harness.environment.policy = NativeLoadPolicy.FORCE_FILE
        assertEquals(PackCallStatus.OK, harness.invoke("source-reads").status)
        assertEquals(1, harness.policyReads)
        assertEquals(1, provider.loadPolicies.size)

        // The next load session re-reads the source and sees the new value.
        assertEquals(PackCallStatus.OK, harness.invoke("source-reads-2").status)
        assertEquals(2, harness.policyReads)
        assertEquals(listOf(NativeLoadPolicy.AUTO, NativeLoadPolicy.FORCE_FILE), provider.loadPolicies)

        // The build default keeps its own value: it is only the auto tier's
        // fallback and is never overwritten by the global policy.
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        assertEquals(NativeLoadMode.FILE, harness.environment.defaultNativeLoadMode)
        assertEquals(
            NativeLoadMode.FILE,
            NativeLoadPolicyResolver.effectiveMode(
                nativeComponent(null),
                NativeLoadPolicy.AUTO,
                harness.environment.defaultNativeLoadMode,
            ),
        )
        assertEquals(
            NativeLoadMode.MEMFD,
            NativeLoadPolicyResolver.effectiveMode(
                nativeComponent(null),
                NativeLoadPolicy.FORCE_MEMFD,
                harness.environment.defaultNativeLoadMode,
            ),
        )
    }

    @Test
    fun legacyProbeAndPreflightSignaturesStayEquivalentToAuto() {
        val providerType = NativePackRuntimeProvider::class.java
        providerType.getMethod("probe", ComponentSpec::class.java, PackPlatform::class.java)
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

        // Nothing abstract was added to the provider interface.
        val legacy = PackRuntimeProvider::class.java.declaredMethods
            .filter { !it.isSynthetic }
            .filter { it.name == "probe" || it.name == "load" }
            .map { it.name to it.parameterTypes.size }
            .toSet()
        assertEquals(setOf("probe" to 2, "load" to 4), legacy)

        val provider = NativePackRuntimeProvider(NativeLoadMode.MEMFD)
        for (sdkInt in listOf(29, 36)) {
            for (requested in requestedModes) {
                val pack = nativeComponent(requested)
                assertEquals(
                    NativeLoadPreflight.check(pack, platform(sdkInt), NativeLoadMode.MEMFD),
                    provider.probe(pack, platform(sdkInt), NativeLoadPolicy.AUTO),
                )
                assertEquals(provider.probe(pack, platform(sdkInt)), provider.probe(pack, platform(sdkInt), NativeLoadPolicy.AUTO))
            }
        }

        // The host still hands the build default to the provider constructor.
        val host = projectFile("app/src/main/java/io/legado/app/help/pack/PackHost.kt")
        assertTrue(host.contains("NativePackRuntimeProvider(defaultNativeLoadMode)"))
    }

    @Test
    fun forceMemfdBelowApi30IsRejectedAsUnsupportedWithGuidance() {
        val harness = harness(sdkInt = 29)
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("memfd-29") }

        // The preflight refuses the tier before any load is attempted.
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        val result = harness.invoke("memfd-29")
        assertEquals(PackCallStatus.ERROR, result.status)
        val failure = result.error!!
        assertEquals(PackErrorCode.UNSUPPORTED, failure.code)
        assertTrue(failure.isRedCard)
        assertEquals(NativeLoadPolicyResolver.FORCE_MEMFD_GUIDANCE, failure.details["guidance"])
        assertEquals("该档需 API≥30", failure.details["guidance"])
        assertEquals("force_memfd", failure.details["policy"])
        assertEquals("forbidden", failure.details["fallback"])
        assertEquals(listOf(NativeLoadPolicy.FORCE_MEMFD), provider.probePolicies)
        assertTrue("no load may be attempted", provider.loadPolicies.isEmpty())
        assertTrue(provider.instances.isEmpty())

        // The same policy on a host that can honour it loads from memory.
        val harness30 = harness(sdkInt = 30)
        val provider30 = nativeProviderOf(harness30)
        runBlocking { harness30.install("memfd-30") }
        harness30.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        assertEquals(PackCallStatus.OK, harness30.invoke("memfd-30").status)
        assertEquals(NativeLoadMode.MEMFD, provider30.instances.single().loadedNativeLoadMode)

        // Reaching the real provider's load path directly, without the
        // preflight result, is refused by the same resolver with the same
        // diagnostic. The context comes from a tier this host does allow:
        // the rejection is a host-policy refusal, not a broken pack, so back
        // to auto the already enabled pack loads without being re-enabled.
        harness.environment.policy = NativeLoadPolicy.AUTO
        assertEquals(PackCallStatus.OK, harness.invoke("memfd-29").status)
        assertEquals(listOf(NativeLoadPolicy.FORCE_MEMFD, NativeLoadPolicy.AUTO), provider.probePolicies)
        assertEquals(listOf(NativeLoadPolicy.AUTO), provider.loadPolicies)

        val (ref, context) = provider.lastLoad!!
        val component = context.manifest.componentById("main") as ComponentSpec.Native
        val call = PackCallContext.after("memfd-29-direct", ref, PackCaller.Host, 10_000L)
        val real = NativePackRuntimeProvider(NativeLoadMode.FILE)
        val thrown = runCatching {
            real.load(ref, component, context, call, NativeLoadPolicy.FORCE_MEMFD)
        }.exceptionOrNull()
        assertTrue("expected PackException, got $thrown", thrown is PackException)
        val direct = (thrown as PackException).diagnostic
        assertEquals(PackErrorCode.UNSUPPORTED, direct.code)
        assertEquals(failure.details["guidance"], direct.details["guidance"])
        assertEquals(failure, direct)

        // force_file is an explicit, different tier: it loads on this host and
        // never masquerades as the refused one.
        harness.environment.policy = NativeLoadPolicy.FORCE_FILE
        assertEquals(PackCallStatus.OK, harness.invoke("memfd-29").status)
        assertEquals(NativeLoadMode.FILE, provider.instances.single().loadedNativeLoadMode)
    }

    @Test
    fun autoPathBelowApi30KeepsTheExistingNativePlatformRejection() {
        val harness = harness(sdkInt = 29)
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("auto-memfd-29", declaredMode = "memfd") }

        // auto + a pack asking for memfd on an old host keeps the
        // pre-existing diagnostic (not the new tier code) and never falls back.
        harness.environment.policy = NativeLoadPolicy.AUTO
        val result = harness.invoke("auto-memfd-29")
        assertEquals(PackCallStatus.ERROR, result.status)
        assertEquals(PackErrorCode.NATIVE_PLATFORM, result.error!!.code)
        assertTrue(result.error!!.isRedCard)
        assertTrue(provider.loadPolicies.isEmpty())

        val oldHost = platform(29)
        assertEquals(
            PackErrorCode.NATIVE_PLATFORM,
            NativeLoadPolicyResolver
                .resolve(nativeComponent(NativeLoadMode.MEMFD), oldHost, NativeLoadPolicy.AUTO, NativeLoadMode.FILE)
                .failure!!.code,
        )
        assertEquals(
            PackErrorCode.NATIVE_PLATFORM,
            NativeLoadPolicyResolver
                .resolve(nativeComponent(null), oldHost, NativeLoadPolicy.AUTO, NativeLoadMode.MEMFD)
                .failure!!.code,
        )
        assertNull(
            NativeLoadPolicyResolver
                .resolve(nativeComponent(NativeLoadMode.MEMFD), oldHost, NativeLoadPolicy.FORCE_FILE, NativeLoadMode.FILE)
                .failure,
        )
    }

    // ------------------------------------------------------------------
    // Loaded instances, outlets and the two disable/enable branches
    // ------------------------------------------------------------------

    @Test
    fun loadedInstanceKeepsItsModeAfterPolicySwitchAndOutletReportsReloadable() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("switched") }
        assertEquals(PackCallStatus.OK, harness.invoke("switched").status)
        val ref = currentRef(harness, "switched")

        val before = harness.manager.nativeLoadModeSnapshots(NativeLoadPolicy.AUTO).single()
        assertEquals(ref, before.ref)
        assertEquals(PackState.ENABLED, before.state)
        assertEquals(listOf(NativeInstanceMode("main", NativeLoadMode.FILE)), before.loadedInstances)
        assertTrue(before.unknownInstanceModes.isEmpty())
        assertEquals(mapOf("main" to NativeLoadMode.FILE), before.effectiveModes)
        assertTrue(before.hasLoadedInstance)
        assertFalse(before.hasModeMismatch)
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).isEmpty())

        // Switch the policy: the loaded instance is reused exactly as it is.
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        assertEquals(PackCallStatus.OK, harness.invoke("switched").status)
        assertEquals(listOf(NativeLoadPolicy.AUTO), provider.loadPolicies)
        assertEquals(1, provider.instances.size)
        assertFalse(provider.instances.single().closed)

        val after = harness.manager.nativeLoadModeSnapshots(NativeLoadPolicy.FORCE_MEMFD).single()
        assertEquals(NativeLoadMode.FILE, after.loadedInstances.single().mode)
        assertEquals(mapOf("main" to NativeLoadMode.MEMFD), after.effectiveModes)
        assertTrue(after.hasModeMismatch)
        assertEquals(
            listOf(NativePendingRestart(ref, NativeRestartKind.RELOADABLE)),
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD),
        )
        // A policy whose effective mode equals the instance mode is not pending.
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_FILE).isEmpty())
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).isEmpty())
        // The outlet never loaded anything on its own.
        assertEquals(1, provider.loadPolicies.size)
        assertEquals(1, harness.policyReads)
    }

    @Test
    fun disableThenEnableReloadsUnderTheNewPolicyWhenReleaseIsConfirmed() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("reload") }
        assertEquals(PackCallStatus.OK, harness.invoke("reload").status)
        val first = provider.instances.single()
        assertEquals(NativeLoadMode.FILE, first.loadedNativeLoadMode)

        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        assertEquals(1, harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD).size)

        // The existing close mechanism confirms the release (no resident code).
        val disabled = runBlocking { harness.manager.setEnabled(id("reload"), false) }
        assertFalse(disabled.isError)
        assertTrue(first.closed)
        assertEquals(1, first.closes.get())
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD).isEmpty())

        // A new load session is a disable/enable cycle: it reads the policy
        // again and loads under the new tier.
        val enabled = runBlocking { harness.manager.setEnabled(id("reload"), true) }
        assertFalse(enabled.isError)
        assertEquals(PackCallStatus.OK, harness.invoke("reload").status)
        assertEquals(listOf(NativeLoadPolicy.AUTO, NativeLoadPolicy.FORCE_MEMFD), provider.loadPolicies)
        val second = provider.instances.last()
        assertEquals(NativeLoadMode.MEMFD, second.loadedNativeLoadMode)
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD).isEmpty())
        assertEquals(2, harness.policyReads)
    }

    @Test
    fun residentDisableKeepsNeedsRestartAndEnableStaysRefused() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("resident") }
        assertEquals(PackCallStatus.OK, harness.invoke("resident").status)
        val instance = provider.instances.single()

        // The close reports the library still mapped.
        instance.closeOutcome = CloseOutcome.resident("native library remains mapped")
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        val disabled = runBlocking { harness.manager.setEnabled(id("resident"), false) }
        assertEquals(PackErrorCode.NEEDS_RESTART, disabled.error!!.code)
        assertEquals(PackState.NEEDS_RESTART, harness.manager.info(id("resident"))!!.state)

        // A policy switch never produces a reload and never clears the mark.
        val enabled = runBlocking { harness.manager.setEnabled(id("resident"), true) }
        assertEquals(PackErrorCode.NEEDS_RESTART, enabled.error!!.code)
        assertEquals(PackState.NEEDS_RESTART, harness.manager.info(id("resident"))!!.state)
        assertEquals(1, provider.loadPolicies.size)

        // With no closable instance left, the pack is still process_restart
        // ("regardless of whether an instance exists"). Disable advanced the
        // admission epoch, so the pending entry carries the current ref.
        val snapshot = harness.manager.nativeLoadModeSnapshots(NativeLoadPolicy.FORCE_MEMFD).single()
        assertFalse(snapshot.hasLoadedInstance)
        assertTrue(snapshot.needsProcessRestart)
        val pendingRef = currentRef(harness, "resident")
        assertEquals(
            listOf(NativePendingRestart(pendingRef, NativeRestartKind.PROCESS_RESTART)),
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD),
        )
        assertEquals(
            listOf(NativeRestartKind.PROCESS_RESTART),
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).map { it.kind },
        )
        harness.environment.policy = NativeLoadPolicy.AUTO
        assertEquals(PackState.NEEDS_RESTART, harness.manager.info(id("resident"))!!.state)
        assertEquals(1, provider.loadPolicies.size)
    }

    @Test
    fun residentLoadFailureIsProcessRestartAndIsNeverClearedByPolicySwitch() {
        val provider = RecordingNativeProvider { NativeLoadMode.FILE }
        val harness = harness(nativeProvider = provider)
        runBlocking { harness.install("resident-failure") }

        // A load that failed after mapping the library: the shape the native
        // bridge reports through the resident-after-failure detail.
        provider.loadFailure = PackException(
            PackDiagnostic(
                code = PackErrorCode.NATIVE_PLATFORM,
                message = "native memfd load failed: mapped library is pinned until restart",
                details = mapOf("residentAfterFailure" to "true"),
            ),
        )
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        val result = harness.invoke("resident-failure")
        assertEquals(PackErrorCode.NATIVE_PLATFORM, result.error!!.code)
        assertEquals(PackState.NEEDS_RESTART, harness.manager.info(id("resident-failure"))!!.state)

        // Enable cannot make the mark disappear and never reloads.
        val enable = runBlocking { harness.manager.setEnabled(id("resident-failure"), true) }
        assertEquals(PackErrorCode.NEEDS_RESTART, enable.error!!.code)
        val pending = harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD)
        assertEquals(1, pending.size)
        assertEquals(NativeRestartKind.PROCESS_RESTART, pending.single().kind)
        assertEquals(currentRef(harness, "resident-failure"), pending.single().ref)
        assertTrue(
            harness.manager.nativeLoadModeSnapshots(NativeLoadPolicy.FORCE_MEMFD).single().residentLoadFailure,
        )

        // Switching the policy neither clears the mark nor triggers a load.
        harness.environment.policy = NativeLoadPolicy.AUTO
        assertEquals(PackState.NEEDS_RESTART, harness.manager.info(id("resident-failure"))!!.state)
        assertEquals(
            listOf(NativeRestartKind.PROCESS_RESTART),
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).map { it.kind },
        )
        assertEquals(1, provider.loadPolicies.size)
    }

    @Test
    fun loadingSessionSnapshotIsConsistentWhenPolicyChangesDuringProbe() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("snapshot") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.onProbe = {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<PackResult> { harness.invoke("snapshot") }
            assertTrue("the load never reached the probe", entered.await(10, TimeUnit.SECONDS))
            // The setting changes while this load session sits between its
            // snapshot and its load.
            harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
            release.countDown()
            assertEquals(PackCallStatus.OK, future.get(15, TimeUnit.SECONDS).status)
        } finally {
            release.countDown()
            provider.onProbe = null
            executor.shutdownNow()
        }

        // One snapshot served both the probe and the load of that session.
        assertEquals(listOf(NativeLoadPolicy.AUTO), provider.probePolicies)
        assertEquals(listOf(NativeLoadPolicy.AUTO), provider.loadPolicies)
        assertEquals(NativeLoadMode.FILE, provider.instances.single().loadedNativeLoadMode)
        assertEquals(1, harness.policyReads)

        // The next load session sees the new value.
        assertFalse(runBlocking { harness.manager.setEnabled(id("snapshot"), false) }.isError)
        assertFalse(runBlocking { harness.manager.setEnabled(id("snapshot"), true) }.isError)
        assertEquals(PackCallStatus.OK, harness.invoke("snapshot").status)
        assertEquals(listOf(NativeLoadPolicy.AUTO, NativeLoadPolicy.FORCE_MEMFD), provider.loadPolicies)
        assertEquals(2, harness.policyReads)
    }

    @Test
    fun inFlightCallCompletesOnExistingInstanceAcrossPolicySwitch() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("in-flight") }
        assertEquals(PackCallStatus.OK, harness.invoke("in-flight").status)
        val instance = provider.instances.single()
        val invokesBefore = instance.invokes.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        instance.onInvoke = {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<PackResult> { harness.invoke("in-flight") }
            assertTrue("the call never started", entered.await(10, TimeUnit.SECONDS))
            // The policy changes while the call is executing; a second call
            // is queued behind it on the same worker.
            harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
            val second = executor.submit<PackResult> { harness.invoke("in-flight") }
            release.countDown()
            assertEquals(PackCallStatus.OK, first.get(15, TimeUnit.SECONDS).status)
            assertEquals(PackCallStatus.OK, second.get(15, TimeUnit.SECONDS).status)
        } finally {
            release.countDown()
            instance.onInvoke = null
            executor.shutdownNow()
        }

        // Neither call was interrupted, neither caused a reload, and the
        // existing instance (still in its original mode) served both.
        assertEquals(invokesBefore + 2, instance.invokes.get())
        assertFalse(instance.closed)
        assertEquals(1, provider.loadPolicies.size)
        assertEquals(1, harness.policyReads)
        assertEquals(1, harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD).size)
    }

    @Test
    fun returningToAutoRestoresThePackDeclaredModeAfterReload() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        runBlocking { harness.install("back-to-auto", declaredMode = "memfd") }

        // auto honours the pack's declaration.
        assertEquals(PackCallStatus.OK, harness.invoke("back-to-auto").status)
        assertEquals(NativeLoadMode.MEMFD, provider.instances.single().loadedNativeLoadMode)

        // force_file ignores the declaration only for new loads.
        harness.environment.policy = NativeLoadPolicy.FORCE_FILE
        assertEquals(PackCallStatus.OK, harness.invoke("back-to-auto").status)
        assertEquals(1, provider.loadPolicies.size)
        assertEquals(
            NativeRestartKind.RELOADABLE,
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.FORCE_FILE).single().kind,
        )
        runBlocking { harness.manager.setEnabled(id("back-to-auto"), false) }
        runBlocking { harness.manager.setEnabled(id("back-to-auto"), true) }
        assertEquals(PackCallStatus.OK, harness.invoke("back-to-auto").status)
        assertEquals(NativeLoadMode.FILE, provider.instances.last().loadedNativeLoadMode)

        // Back to auto: the declaration wins again after the next reload.
        harness.environment.policy = NativeLoadPolicy.AUTO
        assertEquals(
            NativeRestartKind.RELOADABLE,
            harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).single().kind,
        )
        runBlocking { harness.manager.setEnabled(id("back-to-auto"), false) }
        runBlocking { harness.manager.setEnabled(id("back-to-auto"), true) }
        assertEquals(PackCallStatus.OK, harness.invoke("back-to-auto").status)
        assertEquals(listOf(NativeLoadPolicy.AUTO, NativeLoadPolicy.FORCE_FILE, NativeLoadPolicy.AUTO), provider.loadPolicies)
        assertEquals(NativeLoadMode.MEMFD, provider.instances.last().loadedNativeLoadMode)
        assertTrue(harness.manager.pendingNativeRestarts(NativeLoadPolicy.AUTO).isEmpty())
    }

    @Test
    fun nonNativeComponentsNeverReadThePolicySource() {
        // A JS component has no native load mode.
        val js = RecordingJsProvider()
        val jsHarness = harness(jsProvider = js)
        runBlocking { jsHarness.install("js-pack", jsComponent = true) }
        assertEquals(PackCallStatus.OK, jsHarness.invoke("js-pack").status)
        assertEquals(1, js.loads.get())
        assertEquals(0, jsHarness.policyReads)

        // A native component served by a provider that did not adopt the
        // policy interface keeps the legacy (auto) path and reads nothing.
        val legacy = LegacyNativeProvider()
        val legacyHarness = harness(nativeProvider = legacy)
        runBlocking { legacyHarness.install("legacy-native") }
        assertEquals(PackCallStatus.OK, legacyHarness.invoke("legacy-native").status)
        assertEquals(1, legacy.loads.get())
        assertEquals(0, legacyHarness.policyReads)

        // A policy-aware native provider reads the source exactly once per load session.
        val aware = harness()
        runBlocking { aware.install("aware-native") }
        assertEquals(PackCallStatus.OK, aware.invoke("aware-native").status)
        assertEquals(PackCallStatus.OK, aware.invoke("aware-native").status)
        assertEquals(1, aware.policyReads)
    }

    // ------------------------------------------------------------------
    // PackHost outlets
    // ------------------------------------------------------------------

    @Test
    fun packHostPolicyOutletReadsTheInjectedSourceOnEveryCall() {
        PackHost.resetForTest()
        val reads = AtomicInteger()
        var current = NativeLoadPolicy.AUTO
        PackHost.installNativeLoadPolicySourceForTest {
            reads.incrementAndGet()
            current
        }

        assertEquals(NativeLoadPolicy.AUTO, PackHost.currentNativeLoadPolicy())
        assertEquals(1, reads.get())
        current = NativeLoadPolicy.FORCE_MEMFD
        assertEquals(NativeLoadPolicy.FORCE_MEMFD, PackHost.currentNativeLoadPolicy())
        assertEquals(2, reads.get())
        current = NativeLoadPolicy.FORCE_FILE
        assertEquals(NativeLoadPolicy.FORCE_FILE, PackHost.currentNativeLoadPolicy())
        assertEquals(3, reads.get())
    }

    @Test
    fun readOnlyOutletsNeverConstructTheManagerAndFailClosedWithoutReader() {
        // Nothing is resolved in this process: every outlet answers "no
        // manager" without constructing one (on a plain JVM construction
        // would throw) and an explicit policy never reaches a settings read.
        PackHost.resetForTest()
        assertNull(PackHost.nativeLoadModeReader())
        assertNull(PackHost.resolvedPackCounts())
        assertTrue(PackHost.pendingNativeRestarts(NativeLoadPolicy.FORCE_FILE).isEmpty())

        // A manager without the read facade (a plain test double) is not
        // mistaken for one: the outlets stay unavailable instead of reporting
        // an empty "nothing pending" list.
        val root = temp.newFolder("no-reader")
        val registry = PackRegistry().also { registries += it }
        val store = PackToolPermissionStore(File(root, "tool-permissions.json"))
        PackHost.installForTest(FakePackHostEnvironment(root), FakePackManager(), registry, store)
        assertNull(PackHost.nativeLoadModeReader())
        assertNull(PackHost.resolvedPackCounts())
        assertTrue(PackHost.pendingNativeRestarts(NativeLoadPolicy.FORCE_FILE).isEmpty())

        val wrapped = HostPackManager(FakePackManager(), PackToolPermissionStore(File(root, "host.json")))
        for (policy in NativeLoadPolicy.entries) {
            try {
                wrapped.pendingNativeRestarts(policy)
                fail("a manager without the native load mode facade must fail closed")
            } catch (expected: PackException) {
                assertEquals(PackErrorCode.INTERNAL, expected.diagnostic.code)
            }
            try {
                wrapped.nativeLoadModeSnapshots(policy)
                fail("a manager without the native load mode facade must fail closed")
            } catch (expected: PackException) {
                assertEquals(PackErrorCode.INTERNAL, expected.diagnostic.code)
            }
        }
        try {
            wrapped.packLoadCounts()
            fail("a manager without the native load mode facade must fail closed")
        } catch (expected: PackException) {
            assertEquals(PackErrorCode.INTERNAL, expected.diagnostic.code)
        }
        PackHost.resetForTest()
    }

    @Test
    fun packCountsOutletReportsInstalledEnabledAndLoadedFromOneSnapshot() {
        val harness = harness()
        val provider = nativeProviderOf(harness)
        assertEquals(PackLoadCounts(installed = 0, enabled = 0, needsRestart = 0, loaded = 0), harness.manager.packLoadCounts())

        runBlocking { harness.install("count-a") }
        runBlocking { harness.install("count-b") }
        assertEquals(PackLoadCounts(installed = 2, enabled = 2, needsRestart = 0, loaded = 0), harness.manager.packLoadCounts())

        assertEquals(PackCallStatus.OK, harness.invoke("count-a").status)
        assertEquals(PackLoadCounts(installed = 2, enabled = 2, needsRestart = 0, loaded = 1), harness.manager.packLoadCounts())
        assertEquals(PackCallStatus.OK, harness.invoke("count-b").status)
        assertEquals(PackLoadCounts(installed = 2, enabled = 2, needsRestart = 0, loaded = 2), harness.manager.packLoadCounts())

        // A clean disable releases the instance and the switch.
        assertFalse(runBlocking { harness.manager.setEnabled(id("count-a"), false) }.isError)
        assertEquals(PackLoadCounts(installed = 2, enabled = 1, needsRestart = 0, loaded = 1), harness.manager.packLoadCounts())

        // A disable that leaves native code resident: the pack keeps its
        // enabled switch (`state != DISABLED`) but is restart-pending, and
        // its instance table was cleared by the close attempt.
        val resident = provider.instances.single { it.ref.id.value == "count-b" }
        resident.closeOutcome = CloseOutcome.resident("native library remains mapped")
        val disabled = runBlocking { harness.manager.setEnabled(id("count-b"), false) }
        assertEquals(PackErrorCode.NEEDS_RESTART, disabled.error!!.code)
        assertEquals(PackLoadCounts(installed = 2, enabled = 1, needsRestart = 1, loaded = 0), harness.manager.packLoadCounts())
    }

    @Test
    fun hostManagerExposesPendingRestartsUnderTheNewPolicy() {
        val harness = harness()
        runBlocking { harness.install("host-outlet") }
        assertEquals(PackCallStatus.OK, harness.invoke("host-outlet").status)

        val store = PackToolPermissionStore(File(temp.newFolder("host-store"), "tool-permissions.json"))
        val host = HostPackManager(harness.manager, store)
        PackHost.installForTest(harness.environment, host, harness.registry, store)
        assertSame(host, PackHost.nativeLoadModeReader())
        assertEquals(PackLoadCounts(installed = 1, enabled = 1, needsRestart = 0, loaded = 1), PackHost.resolvedPackCounts())
        assertTrue(PackHost.pendingNativeRestarts(NativeLoadPolicy.AUTO).isEmpty())

        // `set_app_setting` evaluates pendingRestartPacks under the *new* value.
        harness.environment.policy = NativeLoadPolicy.FORCE_MEMFD
        val pending = PackHost.pendingNativeRestarts(NativeLoadPolicy.FORCE_MEMFD)
        assertEquals(1, pending.size)
        assertEquals(NativeRestartKind.RELOADABLE, pending.single().kind)
        assertEquals(currentRef(harness, "host-outlet"), pending.single().ref)

        // The default form reads the current policy from the host source.
        PackHost.installNativeLoadPolicySourceForTest { harness.environment.policy }
        assertEquals(pending, PackHost.pendingNativeRestarts())
    }

    // ------------------------------------------------------------------
    // Settings page and MCP share one key and one set of values
    // ------------------------------------------------------------------

    @Test
    fun settingsPageAndMcpShareOneKeyAndTheSameThreeValues() {
        val values = listOf("auto", "force_file", "force_memfd")

        // Settings page: one ListPreference under the shared key, defaulting to auto.
        val preference = projectDocument("app/src/main/res/xml/pref_config_other.xml")
            .elements("io.legado.app.lib.prefs.NameListPreference")
            .single { it.getAttribute("android:key") == NativeLoadModeSetting.KEY }
        assertEquals("auto", preference.getAttribute("android:defaultValue"))
        assertEquals("@array/native_load_mode_values", preference.getAttribute("app:entryValues"))
        assertEquals("@array/native_load_mode_entries", preference.getAttribute("app:entries"))
        assertTrue(preference.getAttribute("android:title").contains("native_load_mode_title"))
        assertTrue(preference.getAttribute("android:summary").contains("native_load_mode_summary"))

        // The option values are locale-invariant; the labels are translated.
        val english = projectDocument("app/src/main/res/values/strings.xml")
        val chinese = projectDocument("app/src/main/res/values-zh/strings.xml")
        val xmlValues = english
            .elements("string-array")
            .single { it.getAttribute("name") == "native_load_mode_values" }
        assertEquals("false", xmlValues.getAttribute("translatable"))
        assertEquals(values, xmlValues.elements("item").map { it.textContent.trim() })
        val englishEntries = english
            .elements("string-array")
            .single { it.getAttribute("name") == "native_load_mode_entries" }
            .elements("item")
            .map { it.textContent.trim() }
        assertEquals(
            listOf("@string/native_load_mode_auto", "@string/native_load_mode_force_file", "@string/native_load_mode_force_memfd"),
            englishEntries,
        )
        assertEquals(
            englishEntries,
            chinese
                .elements("string-array")
                .single { it.getAttribute("name") == "native_load_mode_entries" }
                .elements("item")
                .map { it.textContent.trim() },
        )
        assertTrue(chinese.elements("string-array").none { it.getAttribute("name") == "native_load_mode_values" })
        for (name in listOf(
            "native_load_mode_title",
            "native_load_mode_summary",
            "native_load_mode_auto",
            "native_load_mode_force_file",
            "native_load_mode_force_memfd",
        )) {
            val englishText = english.elements("string").single { it.getAttribute("name") == name }.textContent.trim()
            val chineseText = chinese.elements("string").single { it.getAttribute("name") == name }.textContent.trim()
            assertTrue("$name is blank in values", englishText.isNotEmpty())
            assertTrue("$name is blank in values-zh", chineseText.isNotEmpty())
            assertFalse("$name is not translated", englishText == chineseText)
        }

        // One key everywhere.
        assertEquals("nativeLoadMode", NativeLoadModeSetting.KEY)
        assertEquals(NativeLoadModeSetting.KEY, McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)
        assertEquals(NativeLoadModeSetting.KEY, McpNativeLoadModePlaceholder.KEY)

        // One set of values everywhere.
        assertEquals(values, NativeLoadModeSetting.VALUES)
        assertEquals(values, McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES.toList())
        assertEquals(values, McpNativeLoadModePlaceholder.VALUES.toList())
        assertEquals(values, NativeLoadPolicy.entries.map { it.wire })
        assertEquals("auto", NativeLoadModeSetting.DEFAULT)
        assertEquals(NativeLoadModeSetting.DEFAULT, McpSettingsCatalog.NATIVE_LOAD_MODE_DEFAULT)
        assertEquals(NativeLoadModeSetting.DEFAULT, McpNativeLoadModePlaceholder.DEFAULT)
        assertEquals(NativeLoadPolicy.AUTO, NativeLoadPolicy.parse(NativeLoadModeSetting.DEFAULT))

        // The MCP catalog projects the value the settings page persisted.
        for (value in values) {
            val row = McpSettingsCatalog
                .project(mapOf(NativeLoadModeSetting.KEY to value), credentialStoreConfigured = false)
                .single { it.key == NativeLoadModeSetting.KEY }
            assertEquals(value, (row.value as JsonPrimitive).content)
            assertEquals(value, NativeLoadModeSetting.normalize(value))
        }
        assertFalse(McpSettingsCatalog.isSensitiveKey(NativeLoadModeSetting.KEY))

        // The MCP write path goes through the one real property (W3-I): the
        // control backend reads `AppConfig.nativeLoadMode` and writes it back,
        // i.e. the same default-preference key the settings page and
        // `AppConfig` use, and `pendingRestartPacks` comes from the host's
        // native load-mode outlet; the placeholder object is no longer a
        // production read/write path.
        val control = projectFile("app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt")
        assertTrue(control.contains("private val nativeLoadModeReader: () -> String = { AppConfig.nativeLoadMode }"))
        assertTrue(control.contains("private val nativeLoadModeWriter: (String) -> Unit = { value ->"))
        assertTrue(control.contains("AppConfig.nativeLoadMode = value"))
        assertTrue(control.contains("pendingRestartProvider: (NativeLoadPolicy) -> List<McpPendingRestartPack> = { policy ->"))
        assertTrue(control.contains("readPendingRestartPacks(policy)"))
        assertTrue(control.contains("readerProvider: () -> NativeLoadModeReader? = { PackHost.nativeLoadModeReader() }"))
        assertTrue(control.contains("reader.pendingNativeRestarts(policy)"))
        assertTrue(control.contains("settingsBackend.pendingRestartPacks(newPolicy)"))
        assertFalse(control.contains("McpNativeLoadModePlaceholder.read"))
        assertFalse(control.contains("McpNativeLoadModePlaceholder.write"))
        assertFalse(control.contains("appCtx.getPrefString(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY)"))
    }

    @Test
    fun missingOrInvalidHistoryValueMeansAutoAndOnlyThreeValuesAreValid() {
        // No history value means auto; there is no migration code to run.
        assertEquals("auto", NativeLoadModeSetting.normalize(null))
        assertEquals("auto", NativeLoadModeSetting.normalize(""))

        // Every legal value is kept exactly.
        for (value in listOf("auto", "force_file", "force_memfd")) {
            assertTrue(NativeLoadModeSetting.isValid(value))
            assertEquals(value, NativeLoadModeSetting.normalize(value))
            assertEquals(value, McpSettingsCatalog.nativeLoadModeValue(value))
        }

        // Illegal values (case variants, unknown words, other types) fall
        // back to auto and are never accepted as a policy.
        for (illegal in listOf("AUTO", "Force_File", "force_file ", " memfd", "memfd", "file", "1", "auto\u0000")) {
            assertFalse("'$illegal' must be invalid", NativeLoadModeSetting.isValid(illegal))
            assertEquals("auto", NativeLoadModeSetting.normalize(illegal))
            assertEquals("auto", McpSettingsCatalog.nativeLoadModeValue(illegal))
            assertNull(NativeLoadPolicy.parse(illegal))
        }
        assertEquals("auto", McpSettingsCatalog.nativeLoadModeValue(null))
        assertEquals("auto", McpSettingsCatalog.nativeLoadModeValue(123))
        assertEquals("auto", NativeLoadModeSetting.normalize(McpSettingsCatalog.NATIVE_LOAD_MODE_DEFAULT))
        assertEquals(listOf("auto", "force_file", "force_memfd"), NativeLoadModeSetting.VALUES)
    }

    @Test
    fun appConfigPropertyUsesTheSharedKeyAndRejectsIllegalValues() {
        val source = projectFile("app/src/main/java/io/legado/app/help/config/AppConfig.kt")
        val start = source.indexOf("var nativeLoadMode: String")
        assertTrue("AppConfig.nativeLoadMode is missing", start >= 0)
        val end = source.indexOf("var jsSourceApiToken", start)
        assertTrue(end > start)
        val property = source.substring(start, end)

        // Reads and writes go to the one default-preference key.
        assertTrue(property.contains("get() = NativeLoadModeSetting.normalize(appCtx.getPrefString(NativeLoadModeSetting.KEY))"))
        assertTrue(property.contains("require(NativeLoadModeSetting.isValid(value))"))
        assertTrue(property.contains("appCtx.putPrefString(NativeLoadModeSetting.KEY, value)"))
        assertEquals(2, Regex("NativeLoadModeSetting\\.KEY").findAll(property).count())
        // The setter is guarded before the write and writes nothing else.
        assertTrue(property.indexOf("require(NativeLoadModeSetting.isValid(value))") < property.indexOf("appCtx.putPrefString("))
        assertFalse(property.contains("PreferKey."))

        // The key is the one the MCP catalog and the settings page use.
        assertEquals(McpSettingsCatalog.NATIVE_LOAD_MODE_KEY, NativeLoadModeSetting.KEY)
        assertEquals("nativeLoadMode", NativeLoadModeSetting.KEY)
    }

    @Test
    fun settingsCatalogProjectsTheRealTrinarySemantics() {
        fun row(raw: Any?): io.legado.app.web.mcp.McpSettingEntry {
            val values = if (raw == Unit) {
                emptyMap<String, Any?>()
            } else {
                mapOf(NativeLoadModeSetting.KEY to raw)
            }
            return McpSettingsCatalog.project(values, credentialStoreConfigured = false)
                .single { it.key == NativeLoadModeSetting.KEY }
        }

        // Each of the three values is projected as it is stored.
        for (value in listOf("auto", "force_file", "force_memfd")) {
            val entry = row(value)
            assertEquals("string", entry.type)
            assertEquals(JsonPrimitive(value), entry.value)
            assertTrue(entry.writable)
            assertFalse(entry.redacted)
            assertNull(entry.reason)
            assertEquals(value, NativeLoadModeSetting.normalize(value))
        }

        // No history value: the row is present with the auto default.
        val missing = row(Unit)
        assertEquals(JsonPrimitive("auto"), missing.value)
        assertEquals("string", missing.type)
        assertTrue(missing.writable)
        assertFalse(missing.redacted)
        assertNull(missing.reason)

        // An invalid history value is reported as auto and flagged, without
        // echoing the stored value anywhere in the serialized row.
        for (invalid in listOf<Any?>("Force_File", "AUTO", "memfd", 123, true)) {
            val entry = row(invalid)
            assertEquals(JsonPrimitive("auto"), entry.value)
            assertEquals("string", entry.type)
            assertTrue(entry.writable)
            assertFalse(entry.redacted)
            assertEquals(McpSettingsCatalog.NATIVE_LOAD_MODE_INVALID_REASON, entry.reason)
            val serialized = entry.toJson().toString()
            assertFalse(serialized.contains("Force_File"))
            assertFalse(serialized.contains("memfd"))
            assertFalse(serialized.contains("123"))
            assertEquals(NativeLoadPolicy.AUTO, McpSettingsCatalog.nativeLoadPolicy(invalid))
        }

        // The typed policy is what the host would apply to the next load.
        assertEquals(NativeLoadPolicy.AUTO, McpSettingsCatalog.nativeLoadPolicy(null))
        assertEquals(NativeLoadPolicy.FORCE_FILE, McpSettingsCatalog.nativeLoadPolicy("force_file"))
        assertEquals(NativeLoadPolicy.FORCE_MEMFD, McpSettingsCatalog.nativeLoadPolicy("force_memfd"))
        assertEquals(
            NativeLoadPolicy.entries.map { it.wire },
            McpSettingsCatalog.NATIVE_LOAD_MODE_VALUES.toList(),
        )
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun Document.elements(tag: String): List<Element> = documentElement.elements(tag)

    private fun Element.elements(tag: String): List<Element> =
        getElementsByTagName(tag).let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as Element }
        }

    private fun projectDocument(path: String): Document =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(projectPath(path))

    /** The project file's text (same lookup as the other source-level contract tests). */
    private fun projectFile(path: String): String = projectPath(path).readText()

    private fun projectPath(path: String): File {
        var root: File? = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate
            root = root?.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }
}
