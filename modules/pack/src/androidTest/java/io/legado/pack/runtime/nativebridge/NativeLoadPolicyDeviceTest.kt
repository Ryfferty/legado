package io.legado.pack.runtime.nativebridge

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadModeAware
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativeLoadPolicyResolver
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.runtime.DeviceRuntimeContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Batch 9, F2-02 (W3-L): the three global native load policies on a real
 * device, mirroring [NativeRuntimeDeviceTest] (checked-in NDK fixtures;
 * a missing asset fails instead of skipping).
 *
 * * `auto` keeps each pack's behaviour: the declared mode wins, a pack that
 *   declares none uses the build default;
 * * `force_file` and `force_memfd` cover *every* pack, including the ones
 *   that declare an explicit mode of their own;
 * * `force_memfd` on a host below API 30 is an explicit UNSUPPORTED red card
 *   with guidance, never a silent fallback to file loading.
 *
 * Not run in the W3-L wave (no device slot); declared for the W4/W5 device
 * gates.
 */
@RunWith(AndroidJUnit4::class)
class NativeLoadPolicyDeviceTest {

    private fun deviceAbi(): NativeAbi = NativeAbi.parse(Build.SUPPORTED_ABIS.first())
        ?: error("device ABI '${Build.SUPPORTED_ABIS.first()}' is not a declared pack ABI")

    private fun context(root: File, declaredMode: String?): DeviceRuntimeContext {
        val abi = deviceAbi()
        val modeField = declaredMode?.let { ",\"mode\":\"$it\"" } ?: ""
        return DeviceRuntimeContext(
            root,
            """{"id":"main","type":"native","path":"entry.so","abi":"${abi.wire}"$modeField,"abiVersion":1}""",
            "entry.so",
            "runtime-fixtures/hello-native-${abi.wire}.so",
        )
    }

    /** [declaredMode] is the pack's own declaration: null, "file" or "memfd". */
    private fun load(
        root: File,
        declaredMode: String?,
        policy: NativeLoadPolicy,
        buildDefault: NativeLoadMode = NativeLoadMode.FILE,
    ): Pair<NativeLoadMode, String> {
        val context = context(root, declaredMode)
        val provider = NativePackRuntimeProvider(buildDefault)
        val component = context.manifest.components.single()
        val instance = provider.load(context.ref, component, context, context.call(), policy)
        return try {
            val mode = (instance as? NativeLoadModeAware)?.loadedNativeLoadMode
                ?: error("the native instance must report the mode it was loaded with")
            // The library answers in both modes: the mapped code is the same
            // hello-native fixture whichever mapping was used.
            mode to instance.invoke("hello", "null", context.call())
        } finally {
            val close = instance.close()
            assertTrue("close not released: ${close.failure?.message}", close.released)
        }
    }

    @Test
    fun autoPolicyLoadsEachPackWithItsDeclaredOrDefaultMode() {
        val root = newRoot()
        try {
            assertEquals(
                NativeLoadMode.FILE,
                load(root, declaredMode = null, policy = NativeLoadPolicy.AUTO).first,
            )
            assertEquals(
                NativeLoadMode.FILE,
                load(root, declaredMode = "file", policy = NativeLoadPolicy.AUTO).first,
            )
            // A pack that declares nothing follows the build default
            // (memfd needs API 30+; below it the auto path is refused, which
            // the fourth case of this class covers through the same gate).
            if (Build.VERSION.SDK_INT >= 30) {
                assertEquals(
                    NativeLoadMode.MEMFD,
                    load(root, declaredMode = null, policy = NativeLoadPolicy.AUTO, buildDefault = NativeLoadMode.MEMFD)
                        .first,
                )
                assertEquals(
                    NativeLoadMode.MEMFD,
                    load(root, declaredMode = "memfd", policy = NativeLoadPolicy.AUTO).first,
                )
            }
            assertEquals(
                "{\"ok\":true,\"runtime\":\"native\",\"abiVersion\":1}",
                load(root, declaredMode = "file", policy = NativeLoadPolicy.AUTO).second,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun forceFilePolicyLoadsEveryPackThroughTheFileMode() {
        val root = newRoot()
        try {
            // Includes the pack that explicitly declares memfd: the forced
            // tier is not overridden by the pack's requestedMode.
            for (declaredMode in listOf(null, "file", "memfd")) {
                val (mode, answer) = load(root, declaredMode, NativeLoadPolicy.FORCE_FILE)
                assertEquals("declared=$declaredMode", NativeLoadMode.FILE, mode)
                assertEquals("declared=$declaredMode", "{\"ok\":true,\"runtime\":\"native\",\"abiVersion\":1}", answer)
            }
            // The build default (memfd on a release build) does not matter either.
            assertEquals(
                NativeLoadMode.FILE,
                load(root, declaredMode = null, policy = NativeLoadPolicy.FORCE_FILE, buildDefault = NativeLoadMode.MEMFD)
                    .first,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun forceMemfdPolicyLoadsEveryPackThroughTheMemfdMode() {
        assumeTrue("MEMFD requires device API 30+", Build.VERSION.SDK_INT >= 30)
        val root = newRoot()
        try {
            // Includes the pack that explicitly declares file.
            for (declaredMode in listOf(null, "file", "memfd")) {
                val (mode, answer) = load(root, declaredMode, NativeLoadPolicy.FORCE_MEMFD)
                assertEquals("declared=$declaredMode", NativeLoadMode.MEMFD, mode)
                assertEquals("declared=$declaredMode", "{\"ok\":true,\"runtime\":\"native\",\"abiVersion\":1}", answer)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun forceMemfdPolicyIsRejectedBelowApi30WithoutFileFallback() {
        // The gate reads the injected platform, never Build: sdkInt 29 is
        // rejected before any library is mapped, whatever the device runs.
        val root = newRoot()
        try {
            val abi = deviceAbi()
            val context = DeviceRuntimeContext(
                root,
                """{"id":"main","type":"native","path":"entry.so","abi":"${abi.wire}","abiVersion":1}""",
                "entry.so",
                "runtime-fixtures/hello-native-${abi.wire}.so",
                PackPlatform(29, setOf(abi), 4096),
            )
            val component = context.manifest.components.single()
            val provider = NativePackRuntimeProvider(NativeLoadMode.FILE)

            // The preflight refuses the tier explicitly.
            val availability = provider.probe(component, context.platform, NativeLoadPolicy.FORCE_MEMFD)
            val failure = (availability as RuntimeAvailability.Unavailable).failure
            assertEquals(PackErrorCode.UNSUPPORTED, failure.code)
            assertEquals(NativeLoadPolicyResolver.FORCE_MEMFD_GUIDANCE, failure.details["guidance"])
            assertEquals("该档需 API≥30", failure.details["guidance"])

            // Reaching load directly yields the same refusal; it never maps
            // the library from a file instead.
            val thrown = runCatching {
                provider.load(context.ref, component, context, context.call(), NativeLoadPolicy.FORCE_MEMFD)
            }.exceptionOrNull()
            assertTrue("expected PackException, got $thrown", thrown is PackException)
            assertEquals(PackErrorCode.UNSUPPORTED, (thrown as PackException).diagnostic.code)
            assertEquals("forbidden", thrown.diagnostic.details["fallback"])
            assertTrue(thrown.diagnostic.message.contains("file fallback is forbidden"))

            // The file tier is a separate, explicit choice on this device and
            // still loads the same library (real platform, real mapping).
            val realContext = context(root, declaredMode = null)
            val realComponent = realContext.manifest.components.single()
            val fileInstance = provider.load(
                realContext.ref,
                realComponent,
                realContext,
                realContext.call(),
                NativeLoadPolicy.FORCE_FILE,
            )
            assertEquals(
                NativeLoadMode.FILE,
                (fileInstance as NativeLoadModeAware).loadedNativeLoadMode,
            )
            assertEquals(
                "{\"ok\":true,\"runtime\":\"native\",\"abiVersion\":1}",
                fileInstance.invoke("hello", "null", realContext.call()),
            )
            assertTrue(fileInstance.close().released)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun newRoot(): File =
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "pack-native-policy-test-${UUID.randomUUID()}")
            .also { check(it.mkdirs()) }
}
