package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 14 开发模式忙碌期变更的接线契约:
 *
 * * watcher 只把“接收方空闲”时的稳定变化确认为新 baseline;
 * * ViewModel 在导入/确认进行中登记待重载标记, 并在流程结束后补跑;
 * * 取消与提交成功都必须触发补跑, 不能等下一次文件变化。
 *
 * watcher 的忙碌期行为由 PackDevFolderWatcherTest 真实驱动轮询断言。
 */
class PackDevFolderBusyChangeContractTest {

    @Test
    fun `watcher can only confirm a change while the import pipeline is idle`() {
        val viewModel = viewModelSource()
        val watchBlock = viewModel
            .substringAfter("private fun startDevWatch(session: DevWatchSession)")
            .substringBefore("private fun stopDevWatch")
        assertTrue(watchBlock.isNotBlank())
        assertTrue(watchBlock.contains("canAcceptChange = { !importPipelineBusy() }"))

        val changedBlock = viewModel
            .substringAfter("private fun onDevFolderChanged()")
            .substringBefore("private fun retryDeferredDevReload")
        assertTrue("忙碌时必须登记待重载标记", changedBlock.contains("if (importPipelineBusy())"))
        assertTrue(changedBlock.contains("devReloadDeferred = true"))
        assertTrue(
            "禁止回到“忙碌时直接 return、随后永不重载”的旧行为",
            !changedBlock.contains("跳过"),
        )

        assertTrue(viewModel.contains("private fun retryDeferredDevReload()"))
        val retryBlock = viewModel
            .substringAfter("private fun retryDeferredDevReload()")
            .substringBefore("private suspend fun reloadDevFolder")
        assertTrue(retryBlock.contains("if (importPipelineBusy()) return"))
        assertTrue(retryBlock.contains("devReloadDeferred = false"))
        assertTrue(retryBlock.contains("onDevFolderChanged()"))
    }

    @Test
    fun `deferred reload is retried when import flows end`() {
        val viewModel = viewModelSource()
        val startBlock = viewModel
            .substringAfter("private fun startImport")
            .substringBefore("private data class PreparedImport")
        assertTrue("prepare 失败后也要补跑延后的重载", startBlock.contains("retryDeferredDevReload()"))

        val cancelBlock = viewModel
            .substringAfter("fun cancelImport()")
            .substringBefore("private fun discardPreview")
        assertTrue("取消确认后必须补跑延后的重载", cancelBlock.contains("retryDeferredDevReload()"))

        val commitBlock = viewModel
            .substringAfter("fun commitImport(grant: PackGrant)")
            .substringBefore("fun cancelImport()")
        assertTrue("提交成功后必须补跑延后的重载", commitBlock.contains("retryDeferredDevReload()"))
    }

    private fun viewModelSource(): String =
        sequenceOf(
            File("src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"),
            File("app/src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"),
        ).firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing PackManageViewModel.kt")
}