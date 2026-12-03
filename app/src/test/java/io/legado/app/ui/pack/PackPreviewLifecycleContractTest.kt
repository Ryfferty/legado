package io.legado.app.ui.pack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 13/14 预览 token 页面生命周期接线的源码契约:
 *
 * * prepare 返回后立即登记所有权, 用 NonCancellable 防止“页面销毁恰逢
 *   结果未交付”时 token 无人回收;
 * * 取消、commit 成功与 onCleared 都维护同一份所有权;
 * * onCleared 不使用已取消的 viewModelScope, 而走独立清理作用域;
 * * 热重载的权限变化预览同样登记, 且 reloader 在失败/取消路径丢弃 token。
 *
 * 真实 `.staging/<token>` 删除由 PackPreviewOwnerTest 用真实管理器断言;
 * 这里只钉住 ViewModel 的接线位置, 防止后续改回“只清 UI、等 TTL”。
 */
class PackPreviewLifecycleContractTest {

    @Test
    fun `prepare tracks the preview token before any delivery`() {
        val viewModel = viewModelSource()
        val prepareBlock = viewModel
            .substringAfter("private suspend fun prepareImportBlocking")
            .substringBefore("private fun openImportStream")
        assertTrue("prepare 未接线", prepareBlock.isNotBlank())
        assertTrue(
            "prepare 必须用 NonCancellable 防止取消检查吞掉已发布的 token",
            prepareBlock.contains("withContext(NonCancellable + Dispatchers.IO)"),
        )
        assertTrue(
            "prepare 返回后必须立即记录在途 token",
            prepareBlock.contains("inFlightPreviewToken = preview.token"),
        )
        assertTrue(
            "页面已销毁时必须立即丢弃 token",
            prepareBlock.contains("previewOwner.isDisposed"),
        )
        assertTrue(
            "页面已销毁时必须立即丢弃 token",
            prepareBlock.contains("previewOwner.discardNow(preview.token)"),
        )
    }

    @Test
    fun `cancel commit success and page clear all maintain the same ownership`() {
        val viewModel = viewModelSource()
        val startBlock = viewModel
            .substringAfter("private fun startImport")
            .substringBefore("private data class PreparedImport")
        assertTrue(startBlock.contains("previewOwner.take()"))
        assertTrue(startBlock.contains("previewOwner.register(previewToken)"))
        assertTrue(startBlock.contains("previewOwner.discardAsync(previewToken)"))

        val commitBlock = viewModel
            .substringAfter("fun commitImport(grant: PackGrant)")
            .substringBefore("fun cancelImport()")
        assertTrue(
            "commit 成功后管理器已消费 token, 页面必须释放所有权",
            commitBlock.contains("previewOwner.release(previewToken)"),
        )

        val cancelBlock = viewModel
            .substringAfter("fun cancelImport()")
            .substringBefore("private fun discardPreview")
        assertTrue(cancelBlock.isNotBlank())
        assertTrue(cancelBlock.contains("previewOwner.release(previewToken)"))
        assertTrue(cancelBlock.contains("discardPreview(previewToken)"))

        val clearedBlock = viewModel
            .substringAfter("override fun onCleared()")
            .substringBefore("private fun errorText")
        assertTrue(
            "onCleared 必须把未提交预览交给独立作用域回收",
            clearedBlock.contains("previewOwner.dispose()"),
        )
        assertTrue(
            "onCleared 也必须回收 prepare 刚返回、尚未交付的在途 token",
            clearedBlock.contains("previewOwner.discardAsync(inFlight)"),
        )
        assertFalse(
            "onCleared 不能再用已取消的 viewModelScope 执行回收",
            clearedBlock.contains("execute {"),
        )
    }

    @Test
    fun `permission change preview registers and reloader discards on failure`() {
        val viewModel = viewModelSource()
        val reloadBlock = viewModel
            .substringAfter("private suspend fun reloadDevFolder(session: DevWatchSession)")
            .substringBefore("private fun reloadGrant")
        assertTrue(
            "热重载权限变化预览必须登记生命周期所有权",
            reloadBlock.contains("previewOwner.register(previewToken)"),
        )
        assertTrue(
            "页面已销毁时权限变化预览也必须立即回收",
            reloadBlock.contains("previewOwner.discardAsync(previewToken)"),
        )

        val watcher = projectFile("src/main/java/io/legado/app/help/pack/PackDevFolderWatcher.kt")
        assertTrue(
            "reloader 的 prepare 必须用 NonCancellable 保护 token 交付",
            watcher.contains("withContext(NonCancellable + Dispatchers.IO)"),
        )
        assertTrue(
            "token 清理责任必须在 prepare 结果返回前(仍在 NonCancellable 块内)登记",
            watcher.contains("tokenOwnership.set(prepared.token)"),
        )
        assertTrue(
            "取消/异常路径必须由外层 finally 统一丢弃 token",
            watcher.contains("tokenOwnership.getAndSet(null)?.let { token ->") &&
                watcher.contains("discardPreview(manager, token)"),
        )
        assertTrue(
            "RequiresConfirmation 交付后不得再被 finally 丢弃",
            watcher.contains("tokenOwnership.compareAndSet(preview.token, null)"),
        )
        // 真实取消交错行为由 PackDevFolderReloaderCancellationTest 断言,
        // 本契约只钉住接线位置。
    }

    private fun viewModelSource(): String =
        projectFile("src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt")

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}