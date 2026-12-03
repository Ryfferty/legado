package io.legado.app.ui.pack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 13「仅验证不安装」的接线契约：管理页菜单 -> 文件选择 -> ViewModel ->
 * `PackManager.validateImport` -> TextDialog 报告。真正的零副作用断言在
 * `modules/pack` 的 `DefaultPackManagerValidateImportTest`；这里只钉住
 * 界面入口不会落回安装确认框。
 */
class PackValidateEntryContractTest {

    @Test
    fun `menu exposes the validate only entry`() {
        val menu = projectFile("src/main/res/menu/pack_manage.xml")
        assertTrue(menu.contains("@+id/menu_pack_validate_local"))
        assertTrue(menu.contains("@string/pack_validate_local"))
    }

    @Test
    fun `activity shows the validation report through TextDialog`() {
        val activity = projectFile("src/main/java/io/legado/app/ui/pack/PackManageActivity.kt")
        assertTrue(activity.contains("R.id.menu_pack_validate_local -> validateDoc.launch {"))
        assertTrue(activity.contains("viewModel.validateImport(uri)"))
        assertTrue(activity.contains("PackTextFormat.validationReportText(this, report)"))
        assertTrue(activity.contains("getString(R.string.pack_validate_title)"))
    }

    @Test
    fun `view model validates without opening the install confirm dialog`() {
        val viewModel = projectFile("src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt")
        val block = viewModel.substringAfter("fun validateImport(uri: Uri)")
            .substringBefore("private suspend fun prepareImportBlocking")
        assertTrue("validateImport 未接线", block.isNotBlank())
        assertTrue(block.contains("manager.validateImport(stream"))
        assertTrue(block.contains("validationReportEvent.postValue(PackUiEvent(report))"))
        // 仅验证不发布预览/确认框状态，也不走 prepareImport 的安装管线。
        assertFalse(block.contains("importUiStateLiveData"))
        assertFalse(block.contains("manager.prepareImport"))
    }

    @Test
    fun `validate strings exist in both locales`() {
        val names = listOf(
            "pack_validate_local",
            "pack_validate_select_title",
            "pack_validate_running",
            "pack_validate_title",
            "pack_validate_result_title",
            "pack_validate_item_line",
            "pack_validate_status_pass",
            "pack_validate_status_fail",
            "pack_validate_status_not_run",
            "pack_validate_step_input",
            "pack_validate_step_format",
            "pack_validate_step_archive_structure",
            "pack_validate_step_archive_manifest",
            "pack_validate_step_manifest",
            "pack_validate_step_archive_extract",
            "pack_validate_step_userscript",
            "pack_validate_step_components",
            "pack_validate_step_ui",
            "pack_validate_step_content_digest",
            "pack_validate_step_staging_cleanup",
            "pack_validate_summary_pass",
            "pack_validate_summary_fail",
            "pack_validate_not_covered",
        )
        val english = projectFile("src/main/res/values/strings_pack.xml")
        val chinese = projectFile("src/main/res/values-zh/strings_pack.xml")
        names.forEach { name ->
            assertTrue("values/strings_pack.xml missing $name", english.contains("name=\"$name\""))
            assertTrue(
                "values-zh/strings_pack.xml missing $name",
                chinese.contains("name=\"$name\""),
            )
        }
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}