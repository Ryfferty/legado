package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 页面模板冷进程恢复的源码契约（批一复核问题7）：
 * 直接恢复顶层扩展页面时注册表要等首次 manager 访问才从磁盘恢复,
 * 创建时必须先 `PackUiMounts.awaitSnapshot()`（IO 线程触发仅元数据恢复）
 * 再判断挂载缺失; 恢复完成前生命周期校验不得误判。
 */
class PackPageColdRestoreSourceTest {

    @Test
    fun formPageWaitsForRegistryRecoveryBeforeMissingVerdict() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackFormPageActivity.kt"
        ).readText()
        val createBlock = source.substringAfter("override fun onActivityCreated(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onResume()")
        val awaitIndex = createBlock.indexOf("PackUiMounts.awaitSnapshot()")
        val resolveIndex = createBlock.indexOf("PackUiMounts.resolveRenderedMount")
        assertTrue("awaitSnapshot 必须先于缺失判定", awaitIndex >= 0 && awaitIndex < resolveIndex)
        assertTrue(createBlock.contains("mountLookupDone = true"))
        // 恢复完成前 onResume/监听校验不得把未恢复的注册表当作挂载缺失
        val resumeBlock = source.substringAfter("override fun onResume() {")
            .substringBefore("override fun onPause()")
        assertTrue(resumeBlock.contains("mountLookupDone && mountRef != null"))
    }

    @Test
    fun webPageWaitsForRegistryRecoveryBeforeMissingVerdict() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackWebPageActivity.kt"
        ).readText()
        val createBlock = source.substringAfter("override fun onActivityCreated(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onResume()")
        val awaitIndex = createBlock.indexOf("PackUiMounts.awaitSnapshot()")
        val resolveIndex = createBlock.indexOf("PackUiMounts.resolveRenderedMount")
        assertTrue("awaitSnapshot 必须先于缺失判定", awaitIndex >= 0 && awaitIndex < resolveIndex)
        assertTrue(createBlock.contains("mountLookupDone = true"))
        val resumeBlock = source.substringAfter("override fun onResume() {")
            .substringBefore("override fun onPause()")
        assertTrue(resumeBlock.contains("mountLookupDone && mountRef != null"))
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
