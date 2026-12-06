package io.legado.pack.api

import android.content.pm.ApplicationInfo

/**
 * Manifest `deviceProfile` section: declared override values for a closed set
 * of host semantics.
 *
 * The section is a declaration, not a grant: every value only flows back to
 * the declaring pack's own code (JS `device.get()`, the DEX `PackContext`
 * device view, the native host property callback). It never changes what the
 * host, other packs or stored book sources observe, and it is not part of
 * [PackPermissionSet]. A pack without this section gets no device surface at
 * all — [io.legado.pack.api.PackContext.device] is null, `__packApi` has no
 * `device` member and the native host API's property callback stays NULL.
 *
 * Values are plain display strings. `filesDir`/`dataDir` are NOT validated as
 * paths and never redirect real storage: the pack's actual files remain in its
 * private `data/` directory through [PackStorage]. Wrapping host semantics for
 * trusted in-process DEX/native code is a compatibility facade, not a security
 * isolation; JS keeps its sandbox.
 */
class PackDeviceProfile(
    val packageName: String? = null,
    val filesDir: String? = null,
    val dataDir: String? = null,
    properties: Map<String, String> = emptyMap(),
) {
    val properties: Map<String, String> = immutableMap(properties)

    init {
        packageName?.let { requireValidValue(it, "packageName") }
        filesDir?.let { requireValidValue(it, "filesDir") }
        dataDir?.let { requireValidValue(it, "dataDir") }
        require(properties.keys.all { it in PROPERTY_KEYS }) {
            "deviceProfile properties key outside the closed allowlist"
        }
        properties.forEach { (key, value) -> requireValidValue(value, "properties.$key") }
    }

    /** True when the pack declared no override at all (section present but empty). */
    val isEmpty: Boolean
        get() = packageName == null && filesDir == null && dataDir == null && properties.isEmpty()

    /** Fixed iteration order for snapshots and canonical encoding. */
    fun declaredNames(): List<String> = buildList {
        if (packageName != null) add(KEY_PACKAGE_NAME)
        if (filesDir != null) add(KEY_FILES_DIR)
        if (dataDir != null) add(KEY_DATA_DIR)
        addAll(properties.keys)
    }

    override fun equals(other: Any?): Boolean =
        other is PackDeviceProfile &&
            packageName == other.packageName &&
            filesDir == other.filesDir &&
            dataDir == other.dataDir &&
            properties == other.properties

    override fun hashCode(): Int {
        var result = packageName?.hashCode() ?: 0
        result = 31 * result + (filesDir?.hashCode() ?: 0)
        result = 31 * result + (dataDir?.hashCode() ?: 0)
        result = 31 * result + properties.hashCode()
        return result
    }

    override fun toString(): String =
        "PackDeviceProfile(overrides=${declaredNames().size})"

    companion object {
        const val KEY_PACKAGE_NAME: String = "packageName"
        const val KEY_FILES_DIR: String = "filesDir"
        const val KEY_DATA_DIR: String = "dataDir"

        /**
         * Closed allowlist of system-property keys. The framework plan's
         * device-profile fields only; deliberately excludes identifiers such
         * as IMEI/serial/android_id. Host real values map from
         * `android.os.Build` in the app layer — the framework module never
         * reads `Build`.
         */
        val PROPERTY_KEYS: Set<String> = immutableSet(
            setOf(
                "ro.product.model",
                "ro.product.manufacturer",
                "ro.product.brand",
                "ro.build.version.release",
                "ro.build.version.sdk",
            ),
        )

        /** One flat closed name space shared by JS, DEX and native. */
        val ALL_NAMES: List<String> = listOf(KEY_PACKAGE_NAME, KEY_FILES_DIR, KEY_DATA_DIR) +
            PROPERTY_KEYS.sorted()

        const val MAX_VALUE_CHARS: Int = 256

        fun isKnownName(name: String): Boolean =
            name == KEY_PACKAGE_NAME || name == KEY_FILES_DIR || name == KEY_DATA_DIR ||
                name in PROPERTY_KEYS

        fun isValidValue(value: String): Boolean =
            value.isNotBlank() &&
                value.length <= MAX_VALUE_CHARS &&
                value.none { it.isISOControl() }

        private fun requireValidValue(value: String, field: String) {
            require(isValidValue(value)) {
                "deviceProfile.$field must be non-blank, <= $MAX_VALUE_CHARS chars and control-char free"
            }
        }

        /** Section present but empty: mounts the read-only passthrough surface. */
        val EMPTY: PackDeviceProfile = PackDeviceProfile()
    }
}

/**
 * Real host device facts injected by the host app layer. The framework module
 * never reads `android.os.Build` or an Android Context; production wiring
 * happens in the app's host environment so JVM tests can inject fixture
 * values (the "real device" side of passthrough).
 */
class PackHostDeviceFacts(
    val packageName: String? = null,
    val filesDir: String? = null,
    val dataDir: String? = null,
    properties: Map<String, String> = emptyMap(),
) {
    val properties: Map<String, String> = immutableMap(properties)

    init {
        require(properties.keys.all { it in PackDeviceProfile.PROPERTY_KEYS }) {
            "host device facts property key outside the closed allowlist"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is PackHostDeviceFacts &&
            packageName == other.packageName &&
            filesDir == other.filesDir &&
            dataDir == other.dataDir &&
            properties == other.properties

    override fun hashCode(): Int {
        var result = packageName?.hashCode() ?: 0
        result = 31 * result + (filesDir?.hashCode() ?: 0)
        result = 31 * result + (dataDir?.hashCode() ?: 0)
        result = 31 * result + properties.hashCode()
        return result
    }

    override fun toString(): String = "PackHostDeviceFacts(known=${PackDeviceProfile.ALL_NAMES.size})"

    companion object {
        /** Fallback for hosts that do not inject facts: every passthrough is null. */
        val NOT_PROVIDED: PackHostDeviceFacts = PackHostDeviceFacts()
    }
}

/**
 * Effective read-only view: declared overrides win, undeclared names pass
 * through the host-injected real facts. Handed to the pack through
 * [PackContext.device] only when the manifest declares a `deviceProfile`
 * section; it is otherwise null and every runtime keeps its exact previous
 * surface.
 */
class PackDeviceView(
    private val profile: PackDeviceProfile,
    private val facts: PackHostDeviceFacts,
) {
    val packageName: String? get() = profile.packageName ?: facts.packageName
    val filesDir: String? get() = profile.filesDir ?: facts.filesDir
    val dataDir: String? get() = profile.dataDir ?: facts.dataDir

    /** Names whose effective value comes from the declared override. */
    val overriddenNames: Set<String> = immutableSet(profile.declaredNames().toSet())

    /**
     * Strict lookup over the closed name set. A name outside
     * [PackDeviceProfile.ALL_NAMES] is a typed INVALID_REQUEST red card, never
     * a silent null; a known name with no override and no host fact returns
     * null.
     */
    fun get(name: String): String? {
        if (!PackDeviceProfile.isKnownName(name)) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "unknown device field: '$name'",
                    path = "deviceProfile",
                ),
            )
        }
        return getOrNull(name)
    }

    /** Non-throwing variant for the native JNI callback path (unknown -> null). */
    fun getOrNull(name: String): String? = when (name) {
        PackDeviceProfile.KEY_PACKAGE_NAME -> packageName
        PackDeviceProfile.KEY_FILES_DIR -> filesDir
        PackDeviceProfile.KEY_DATA_DIR -> dataDir
        else -> profile.properties[name] ?: facts.properties[name]
    }

    /** All closed-set names in fixed order with their effective values. */
    fun snapshot(): Map<String, String?> = buildMap {
        for (name in PackDeviceProfile.ALL_NAMES) {
            put(name, getOrNull(name))
        }
    }

    /**
     * Fake [ApplicationInfo] carrying the wrapped host semantics (Shadow-style
     * compatibility facade for DEX entry code). Only `packageName`/`dataDir`
     * exist as real ApplicationInfo fields; `filesDir` is a Context-level
     * semantic, so DEX code reads it from this view instead. The object is a
     * plain data carrier: it is not attached to any Context/PackageManager and
     * grants no host capability. Trivial values only — device code path, never
     * exercised by JVM unit tests (mockable android.jar).
     */
    fun applicationInfo(): ApplicationInfo = ApplicationInfo().apply {
        packageName = this@PackDeviceView.packageName
        dataDir = this@PackDeviceView.dataDir
    }

    override fun equals(other: Any?): Boolean =
        other is PackDeviceView && snapshot() == other.snapshot()

    override fun hashCode(): Int = snapshot().hashCode()

    override fun toString(): String =
        "PackDeviceView(overridden=${overriddenNames.size})"
}
