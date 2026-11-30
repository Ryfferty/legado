package io.legado.app.ui.book.read

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 无扩展包时的网络恢复行为回归断言(批一复核问题1):
 * 网络恢复回调必须保持原版 sureNewProgress 路径——含旧对话框关闭与朗读跟随解除,
 * 不得换成 sureSyncProgress(反向提示且缺少这两步), 与是否安装扩展包无关。
 */
class NetworkRestoreProgressSourceTest {

    @Test
    fun networkRestoreKeepsOriginalSureNewProgressCallback() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt"
        ).readText()
        val listenerBlock = source.substringAfter("networkChangedListener.onNetworkChanged = {")
            .substringBefore("syncPackUiMounts()")
        val syncCall = listenerBlock.substringAfter("ReadBook.syncProgress(")
            .substringBefore("})")
        assertTrue(syncCall.contains("sureNewProgress"))
        assertFalse(syncCall.contains("sureSyncProgress"))
    }

    @Test
    fun sureNewProgressStillDismissesOldDialogAndDetachesReadAloudFollow() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt"
        ).readText()
        val callbackBlock = source.substringAfter("override fun sureNewProgress(")
            .substringBefore("override fun finish()")
        assertTrue(callbackBlock.contains("syncDialog?.dismiss()"))
        assertTrue(callbackBlock.contains("ReadAloud.detachReadAloudFollow()"))
        assertTrue(callbackBlock.contains("ReadBook.setProgress(progress)"))
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
