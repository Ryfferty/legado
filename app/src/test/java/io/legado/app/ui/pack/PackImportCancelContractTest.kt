package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 14 导入取消的资源回收契约: 确认对话框取消后, ViewModel 必须把当前
 * 预览 token 交还 [io.legado.pack.api.PackManager.discardImport], 立即回收
 * `.staging/<token>`, 而不是只清 UI 状态后等管理器的 TTL/容量淘汰。
 *
 * 真实暂存目录的回收行为由 `DefaultPackManagerValidateImportTest` 和
 * `PackDevFolderStagerTest`(热重载权限变化路径)用真实文件系统断言; 这里
 * 只钉住 ViewModel 的取消接线, 防止后续改回"只清状态、等过期"。
 */
class PackImportCancelContractTest {

    @Test
    fun `cancel discards the pending preview token instead of waiting for expiry`() {
        val viewModel = projectFile("src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt")
        val cancelBody = viewModel.substringAfter("fun cancelImport()")
            .substringBefore("private fun discardPreview")
        assertTrue("cancelImport 未接线", cancelBody.isNotBlank())
        // token 必须取自当前确认框的预览, 且在清空 UI 状态之前取出。
        val tokenIndex = cancelBody.indexOf("importUiStateLiveData.value?.preview?.token")
        assertTrue("取消时必须读取当前确认框的预览 token", tokenIndex >= 0)
        val clearIndex = cancelBody.indexOf("importUiStateLiveData.postValue(null)")
        assertTrue("取消时仍应关闭确认框", clearIndex >= 0)
        assertTrue("token 必须在清空状态前读取", tokenIndex < clearIndex)
        // 取消必须把 token 交给丢弃流程, 由管理器删除暂存并移除预览表条目。
        assertTrue(
            "取消必须调用 discardPreview(token), 不能只清 UI 状态等 TTL 淘汰",
            cancelBody.contains("discardPreview(previewToken)"),
        )
        val discardBody = viewModel.substringAfter("private fun discardPreview")
            .substringBefore("fun setEnabled(")
        assertTrue(
            "丢弃流程必须调用 manager.discardImport",
            discardBody.contains("manager.discardImport(previewToken)"),
        )
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}