package io.legado.pack.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * API contract of the deviceProfile models: closed sets, override
 * precedence, undeclared passthrough through host-injected facts, read-only
 * view semantics and the equality surface PackManifest relies on.
 */
class PackDeviceProfileTest {

    private val facts = PackHostDeviceFacts(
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

    @Test
    fun `overrides win and undeclared names pass the real facts through`() {
        val profile = PackDeviceProfile(
            packageName = "io.fake.profile",
            properties = mapOf("ro.product.model" to "FakeModel"),
        )
        val view = PackDeviceView(profile, facts)

        assertEquals("io.fake.profile", view.packageName)
        assertEquals("FakeModel", view.get("ro.product.model"))
        // Undeclared: real device value passthrough (fixture proof).
        assertEquals("/data/user/0/io.legado.app.release/files", view.filesDir)
        assertEquals("/data/user/0/io.legado.app.release", view.dataDir)
        assertEquals("Google", view.get("ro.product.manufacturer"))
        assertEquals("google", view.get("ro.product.brand"))
        assertEquals("16", view.get("ro.build.version.release"))
        assertEquals("36", view.get("ro.build.version.sdk"))
        assertEquals(setOf("packageName", "ro.product.model"), view.overriddenNames)
    }

    @Test
    fun `strict get rejects names outside the closed set with a typed red card`() {
        val view = PackDeviceView(PackDeviceProfile.EMPTY, facts)
        val failure = assertThrows(PackException::class.java) { view.get("imei") }
        assertEquals(PackErrorCode.INVALID_REQUEST, failure.diagnostic.code)
        val nullName = assertThrows(PackException::class.java) { view.get("android_id") }
        assertEquals(PackErrorCode.INVALID_REQUEST, nullName.diagnostic.code)
    }

    @Test
    fun `non-throwing variant returns null for unknown names and missing values`() {
        val view = PackDeviceView(
            PackDeviceProfile(properties = mapOf("ro.product.model" to "FakeModel")),
            PackHostDeviceFacts(properties = mapOf("ro.product.model" to "RealModel")),
        )
        assertNull(view.getOrNull("imei"))
        assertNull(view.getOrNull("ro.product.brand"))
        assertEquals("FakeModel", view.getOrNull("ro.product.model"))
    }

    @Test
    fun `known name without override or fact is null, snapshot keeps fixed order`() {
        val view = PackDeviceView(PackDeviceProfile.EMPTY, PackHostDeviceFacts.NOT_PROVIDED)
        assertNull(view.get("packageName"))
        val snapshot = view.snapshot()
        assertEquals(PackDeviceProfile.ALL_NAMES, snapshot.keys.toList())
        assertTrue(snapshot.values.all { it == null })
    }

    @Test
    fun `snapshot carries every effective value for a full declaration`() {
        val profile = PackDeviceProfile(
            packageName = "p",
            filesDir = "f",
            dataDir = "d",
            properties = mapOf(
                "ro.product.model" to "m",
                "ro.product.manufacturer" to "mf",
                "ro.product.brand" to "b",
                "ro.build.version.release" to "r",
                "ro.build.version.sdk" to "s",
            ),
        )
        val view = PackDeviceView(profile, facts)
        assertEquals(
            mapOf(
                "packageName" to "p",
                "filesDir" to "f",
                "dataDir" to "d",
                "ro.build.version.release" to "r",
                "ro.build.version.sdk" to "s",
                "ro.product.brand" to "b",
                "ro.product.manufacturer" to "mf",
                "ro.product.model" to "m",
            ),
            view.snapshot(),
        )
    }

    @Test
    fun `model validation rejects blank oversized and control-char values`() {
        assertThrows(IllegalArgumentException::class.java) { PackDeviceProfile(packageName = " ") }
        assertThrows(IllegalArgumentException::class.java) {
            PackDeviceProfile(packageName = "a".repeat(257))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackDeviceProfile(packageName = "a" + 7.toChar() + "b")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackDeviceProfile(properties = mapOf("ro.serialno" to "x"))
        }
        // Host facts carry the same closed key set.
        assertThrows(IllegalArgumentException::class.java) {
            PackHostDeviceFacts(properties = mapOf("ro.serialno" to "x"))
        }
    }

    @Test
    fun `value validation accepts boundary length`() {
        val profile = PackDeviceProfile(packageName = "a".repeat(256))
        assertTrue(PackDeviceProfile.isValidValue("x"))
        assertTrue(PackDeviceProfile.isValidValue("a".repeat(256)))
        assertFalse(PackDeviceProfile.isValidValue("a".repeat(257)))
        assertFalse(PackDeviceProfile.isValidValue(" "))
        assertEquals(256, PackDeviceProfile.MAX_VALUE_CHARS)
    }

    @Test
    fun `equality covers all declared fields`() {
        assertEquals(
            PackDeviceProfile("p", "f", "d", mapOf("ro.product.model" to "m")),
            PackDeviceProfile("p", "f", "d", mapOf("ro.product.model" to "m")),
        )
        assertNotEquals(PackDeviceProfile("p"), PackDeviceProfile("q"))
        assertNotEquals(PackDeviceProfile("p"), PackDeviceProfile("p", properties = mapOf("ro.product.model" to "m")))
        assertEquals(
            PackHostDeviceFacts("p", "f", "d", mapOf("ro.product.model" to "m")),
            PackHostDeviceFacts("p", "f", "d", mapOf("ro.product.model" to "m")),
        )
        assertNotEquals(PackHostDeviceFacts("p"), PackHostDeviceFacts("q"))
        // Views compare on their effective values.
        assertEquals(
            PackDeviceView(PackDeviceProfile("p"), facts),
            PackDeviceView(PackDeviceProfile("p"), facts),
        )
        assertNotEquals(
            PackDeviceView(PackDeviceProfile("p"), facts),
            PackDeviceView(PackDeviceProfile("q"), facts),
        )
    }

    @Test
    fun `empty declared section is a mounted pure passthrough`() {
        val profile = PackDeviceProfile.EMPTY
        assertTrue(profile.isEmpty)
        val view = PackDeviceView(profile, facts)
        assertTrue(view.overriddenNames.isEmpty())
        assertEquals(facts.packageName, view.packageName)
        assertEquals(facts.filesDir, view.filesDir)
        assertEquals(facts.dataDir, view.dataDir)
    }

    @Test
    fun `closed allowlist excludes sensitive identifiers`() {
        for (sensitive in listOf("imei", "serial", "android_id", "ro.serialno", "ro.boot.serialno", "deviceId")) {
            assertFalse("'$sensitive' must not be a known device field", PackDeviceProfile.isKnownName(sensitive))
        }
    }
}
