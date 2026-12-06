package io.legado.app.help.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 17 的接线契约（源码级）：deviceProfile 的可见性兜底与真值注入分层。
 *
 * * 导入/更新确认（importSummary → manifestSummary）与已装包详情都明示
 *   deviceProfile 声明与覆盖值；显示以「段存在」为准（空对象也算声明）；
 * * 真值只在宿主 app 层读取（AndroidPackHostEnvironment 注入 Build/appCtx
 *   映射），框架模块 modules/pack 不读 `android.os.Build`；
 * * 权限摘要 pack-permissions/v2 不含 deviceProfile（不入 digest，存量授权
 *   不失效），闭合键集由框架常量约束。
 */
class PackDeviceProfileWiringContractTest {

    private val root = repositoryRoot()

    private fun file(path: String) = File(root, path)

    @Test
    fun `import confirmation and installed detail show the declared overrides`() {
        val text = file("app/src/main/java/io/legado/app/ui/pack/PackTextFormat.kt").readText()
        val summary = text.substringAfter("private fun manifestSummary(")
            .substringBefore("fun permissionDiffText(")

        // Section presence (not emptiness) drives the display, matching the
        // runtime mount gate.
        assertTrue(summary.contains("val deviceProfile = manifest.deviceProfile"))
        assertTrue(summary.contains("if (deviceProfile != null)"))
        assertTrue(text.contains("R.string.pack_field_device_profile"))
        assertTrue(text.contains("profile.packageName?.let"))
        assertTrue(text.contains("profile.properties.forEach"))
        assertTrue(text.contains("R.string.pack_device_profile_undeclared_passthrough"))
    }

    @Test
    fun `device profile strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = file("app/src/main/res/$locale/strings_pack.xml").readText()
            assertTrue(strings.contains("pack_field_device_profile"))
            assertTrue(strings.contains("pack_device_profile_passthrough_only"))
            assertTrue(strings.contains("pack_device_profile_undeclared_passthrough"))
        }
    }

    @Test
    fun `real facts are injected only by the app layer never by the framework module`() {
        val host = file("app/src/main/java/io/legado/app/help/pack/PackHost.kt").readText()
        val injection = host.substringAfter("internal class AndroidPackHostEnvironment")
        assertTrue(injection.contains("deviceFacts = PackHostDeviceFacts("))
        assertTrue(injection.contains("\"ro.product.model\" to Build.MODEL.orEmpty()"))
        assertTrue(injection.contains("appCtx.packageName"))

        // The framework API file never imports Build; the reads live only in
        // the app host environment above. (The framework file's KDoc mentions
        // Build by name, so the import statement is the real contract.)
        val framework = file("modules/pack/src/main/java/io/legado/pack/api/PackDeviceProfile.kt").readText()
        assertTrue(!framework.contains("import android.os.Build"))
    }

    @Test
    fun `device profile stays out of the permission digest`() {
        val permissions = file("modules/pack/src/main/java/io/legado/pack/api/PackPermissions.kt").readText()
        assertTrue(!permissions.contains("deviceProfile"))
        val profile = file("modules/pack/src/main/java/io/legado/pack/api/PackDeviceProfile.kt").readText()
        // Sensitive identifiers never enter the closed key set.
        for (sensitive in listOf("imei", "serial", "android_id")) {
            assertTrue(profile.lowercase().indexOf("\"$sensitive\"") < 0)
        }
    }

    private fun repositoryRoot(): File {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        return generateSequence(userDirectory) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
    }
}
