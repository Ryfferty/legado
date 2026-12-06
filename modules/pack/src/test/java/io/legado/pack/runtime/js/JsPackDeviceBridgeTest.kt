package io.legado.pack.runtime.js

import io.legado.pack.TestPacks
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackComponentInvoker
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackCrypto
import io.legado.pack.api.PackDeviceProfile
import io.legado.pack.api.PackDeviceView
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackHostDeviceFacts
import io.legado.pack.api.PackHttpClient
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackKeyValueStore
import io.legado.pack.api.PackLogger
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorage
import io.legado.pack.runtime.RuntimeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deviceProfile surface of the fixed `__packApi` bridge: mounting is gated by
 * manifest section presence, declared values are readable, undeclared names
 * pass through host-injected fixture facts ("real device" passthrough proof
 * on the JVM), and the surface is read-only copies.
 */
class JsPackDeviceBridgeTest {
    private val provider = JsPackRuntimeProvider()

    /** Fixture "real device" facts: the passthrough side of the proof. */
    private val realFacts = PackHostDeviceFacts(
        packageName = "io.legado.app.release",
        filesDir = "/data/user/0/io.legado.app.release/files",
        dataDir = "/data/user/0/io.legado.app.release",
        properties = mapOf(
            "ro.product.model" to "Pixel 9 Pro",
            "ro.product.manufacturer" to "Google",
            "ro.product.brand" to "google",
            "ro.build.version.release" to "16",
            "ro.build.version.sdk" to "36",
        ),
    )

    private class DeviceJsTestContext(
        source: String,
        deviceProfileJson: String?,
        facts: PackHostDeviceFacts,
    ) : PackContext {
        private val base = RuntimeTestContext(source)

        override val manifest: PackManifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                extra = deviceProfileJson?.let { "\"deviceProfile\":$it" },
            ),
        )
        override val ref: PackRef = base.ref
        override val platform: PackPlatform = base.platform
        override val storage: PackStorage = base.storage
        override val kv: PackKeyValueStore = base.kv
        override val http: PackHttpClient = base.http
        override val crypto: PackCrypto = base.crypto
        override val logger: PackLogger = base.logger
        override val components: PackComponentInvoker = base.components
        override val limits: PackResourceLimits = base.limits

        /** Same mount gate as the manager: only a declared section gets a view. */
        override val device: PackDeviceView? =
            manifest.deviceProfile?.let { PackDeviceView(it, facts) }

        fun call(): PackCallContext = base.call()
    }

    private fun load(
        context: DeviceJsTestContext,
    ): PackInstance = provider.load(
        context.ref,
        context.manifest.components.single(),
        context,
        context.call(),
    )

    @Test
    fun declaredOverrideIsReadableAndUndeclaredPassesRealFactsThrough() {
        val context = DeviceJsTestContext(
            source = """
                globalThis.__packExports = { hello: function() {
                    return {
                        pkg: __packApi.device.get("packageName"),
                        files: __packApi.device.get("filesDir"),
                        data: __packApi.device.get("dataDir"),
                        model: __packApi.device.get("ro.product.model"),
                        sdk: __packApi.device.get("ro.build.version.sdk")
                    };
                } };
            """.trimIndent(),
            deviceProfileJson = """
                {"packageName":"io.fake.profile","filesDir":"/override/files"}
            """.trimIndent(),
            facts = realFacts,
        )
        val instance = load(context)
        val json = instance.invoke("hello", "null", context.call())
        assertEquals(
            "{" +
                "\"pkg\":\"io.fake.profile\"," +
                "\"files\":\"/override/files\"," +
                "\"data\":\"/data/user/0/io.legado.app.release\"," +
                "\"model\":\"Pixel 9 Pro\"," +
                "\"sdk\":\"36\"" +
                "}",
            json,
        )
        instance.close()
    }

    @Test
    fun snapshotReturnsAllClosedNamesAsAPlainEncodableCopy() {
        val context = DeviceJsTestContext(
            source = "globalThis.__packExports = { hello: function() { return __packApi.device.get(); } };",
            deviceProfileJson = """{"properties":{"ro.product.model":"FakeModel"}}""",
            facts = realFacts,
        )
        val instance = load(context)
        val json = instance.invoke("hello", "null", context.call())
        // Fixed closed-name order, override wins for the declared key, every
        // other key passes the fixture real fact through.
        assertEquals(
            "{" +
                "\"packageName\":\"io.legado.app.release\"," +
                "\"filesDir\":\"/data/user/0/io.legado.app.release/files\"," +
                "\"dataDir\":\"/data/user/0/io.legado.app.release\"," +
                "\"ro.build.version.release\":\"16\"," +
                "\"ro.build.version.sdk\":\"36\"," +
                "\"ro.product.brand\":\"google\"," +
                "\"ro.product.manufacturer\":\"Google\"," +
                "\"ro.product.model\":\"FakeModel\"" +
                "}",
            json,
        )
        instance.close()
    }

    @Test
    fun snapshotMutationNeverLeaksBackIntoTheHostView() {
        val mounted = DeviceJsTestContext(
            source = """
                globalThis.__packExports = { hello: function() {
                    var rejected = false;
                    try {
                        var first = __packApi.device.get();
                        first.packageName = 'mutated';
                        delete first.filesDir;
                    } catch (e) {
                        rejected = true;
                    }
                    var second = __packApi.device.get();
                    return [rejected, second.packageName, second.filesDir];
                } };
            """.trimIndent(),
            // Empty declared section: mounts pure passthrough.
            deviceProfileJson = "{}",
            facts = realFacts,
        )
        val instance = load(mounted)
        val json = instance.invoke("hello", "null", mounted.call())
        // This Rhino build rejects writes/deletes on the sealed snapshot with
        // a JS error (caught here by the script), and a fresh read is in no
        // way affected: no path exists for a mutation to reach the host view.
        assertEquals(
            "[true,\"io.legado.app.release\",\"/data/user/0/io.legado.app.release/files\"]",
            json,
        )
        instance.close()
    }

    @Test
    fun packWithoutDeviceProfileSectionHasNoDeviceMemberAtAll() {
        val context = DeviceJsTestContext(
            source = "globalThis.__packExports = { hello: function() { return typeof __packApi.device; } };",
            deviceProfileJson = null,
            facts = realFacts,
        )
        assertEquals(null, context.manifest.deviceProfile)
        assertNull(context.device)
        val instance = load(context)
        assertEquals("\"undefined\"", instance.invoke("hello", "null", context.call()))
        instance.close()
    }

    @Test
    fun unknownDeviceNameIsATypedRedCardNotASilentNull() {
        val context = DeviceJsTestContext(
            source = "globalThis.__packExports = { hello: function() { return __packApi.device.get('imei'); } };",
            deviceProfileJson = "{}",
            facts = realFacts,
        )
        val instance = load(context)
        val failure = assertThrows(PackException::class.java) {
            instance.invoke("hello", "null", context.call())
        }
        assertEquals(PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
        instance.close()
    }

    @Test
    fun knownNameWithoutOverrideOrFactReturnsNull() {
        val context = DeviceJsTestContext(
            source = """
                globalThis.__packExports = { hello: function() {
                    var v = __packApi.device.get('ro.product.brand');
                    return [v === null, __packApi.device.get('ro.product.model')];
                } };
            """.trimIndent(),
            deviceProfileJson = """{"properties":{"ro.product.model":"OnlyModel"}}""",
            facts = PackHostDeviceFacts(
                // No ro.product.brand fact: the known name resolves to null.
                properties = mapOf("ro.product.model" to "RealModel"),
            ),
        )
        val instance = load(context)
        assertEquals("[true,\"OnlyModel\"]", instance.invoke("hello", "null", context.call()))
        instance.close()
    }

    @Test
    fun facadeLevelAccessWithoutMountIsPermissionDenied() {
        // Defense in depth: even if a bridge function reached the facade for a
        // pack whose manifest has no section, the facade red-cards it.
        val primitives = ContextPrimitives(
            DeviceJsTestContext(
                source = "globalThis.__packExports = { hello: function() { return {}; } };",
                deviceProfileJson = null,
                facts = realFacts,
            ),
        )
        val failure = assertThrows(PackException::class.java) { primitives.deviceGet("packageName") }
        assertEquals(PackErrorCode.PERMISSION_DENIED, failure.diagnostic.code)
        val snapshotFailure = assertThrows(PackException::class.java) { primitives.deviceAll() }
        assertEquals(PackErrorCode.PERMISSION_DENIED, snapshotFailure.diagnostic.code)
    }

    @Test
    fun closedNameSetCoversThreeSemanticFieldsAndFivePropertyKeys() {
        assertEquals(
            listOf("packageName", "filesDir", "dataDir") +
                listOf(
                    "ro.product.brand",
                    "ro.product.manufacturer",
                    "ro.product.model",
                    "ro.build.version.release",
                    "ro.build.version.sdk",
                ).sorted(),
            PackDeviceProfile.ALL_NAMES,
        )
        assertTrue(PackDeviceProfile.isKnownName("packageName"))
        assertTrue(PackDeviceProfile.isKnownName("ro.build.version.sdk"))
        assertEquals(false, PackDeviceProfile.isKnownName("imei"))
        assertEquals(false, PackDeviceProfile.isKnownName("android_id"))
    }
}
