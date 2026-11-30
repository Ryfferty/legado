package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 前台挂载即时撤销与栏位版本绑定 View 的源码契约（批一复核问题5/6）：
 * 后台停用/卸载/升级不经过 onResume，前台挂载面必须经注册快照监听即时
 * 撤销；发现页栏位版本只在成功渲染到当前 View 后记录, View 销毁即作废。
 */
class PackUiMountImmediateWithdrawSourceTest {

    @Test
    fun observerFollowsThePublishedUiSnapshotAndPostsOutsideTheRegistryLock() {
        val source = projectFile(
            "src/main/java/io/legado/app/help/pack/PackUiMountObserver.kt"
        ).readText()
        // 不再作为注册表 sink 注册（sink 按注册顺序通知，可能先于 UI 快照发布）
        assertTrue(!source.contains("PackHost.registry.attach"))
        // 订阅已发布 UI 快照，且始终异步投递（runOnUI 在主线程会直接执行于锁内）
        assertTrue(source.contains("PackHost.uiRegistry.addListener"))
        assertTrue(source.contains("postOnUI(block)"))
        assertTrue(!source.contains("runOnUI {"))
    }

    @Test
    fun formPageWithdrawsImmediatelyWhileShown() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackFormPageActivity.kt"
        ).readText()
        val listenerBlock = source.substringAfter("private val mountsChangedListener = {")
            .substringBefore("override fun onActivityCreated")
        assertTrue(listenerBlock.contains("PackUiMounts.resolveRenderedMount"))
        assertTrue(listenerBlock.contains("finish()"))
        val resumeBlock = source.substringAfter("override fun onResume() {")
            .substringBefore("override fun onPause()")
        assertTrue(resumeBlock.contains("PackUiMountObserver.addListener(mountsChangedListener)"))
        val pauseBlock = source.substringAfter("override fun onPause() {")
            .substringBefore("private fun loadSchema(")
        assertTrue(pauseBlock.contains("PackUiMountObserver.removeListener(mountsChangedListener)"))
    }

    @Test
    fun webPageWithdrawsImmediatelyWhileShown() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackWebPageActivity.kt"
        ).readText()
        val listenerBlock = source.substringAfter("private val mountsChangedListener = {")
            .substringBefore("override fun onActivityCreated")
        assertTrue(listenerBlock.contains("PackUiMounts.resolveRenderedMount"))
        assertTrue(listenerBlock.contains("finish()"))
        val resumeBlock = source.substringAfter("override fun onResume() {")
            .substringBefore("override fun onPause()")
        assertTrue(resumeBlock.contains("PackUiMountObserver.addListener(mountsChangedListener)"))
        val pauseBlock = source.substringAfter("override fun onPause() {")
            .substringBefore("override fun onDestroy()")
        assertTrue(pauseBlock.contains("PackUiMountObserver.removeListener(mountsChangedListener)"))
    }

    @Test
    fun pagesListRefreshesImmediatelyWhileShown() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackPagesActivity.kt"
        ).readText()
        val resumeBlock = source.substringAfter("override fun onResume() {")
            .substringBefore("override fun onPause()")
        assertTrue(resumeBlock.contains("PackUiMountObserver.addListener(mountsChangedListener)"))
        assertTrue(resumeBlock.contains("reloadPages()"))
        val pauseBlock = source.substringAfter("override fun onPause() {")
            .substringBefore("private fun toRow(")
        assertTrue(pauseBlock.contains("PackUiMountObserver.removeListener(mountsChangedListener)"))
    }

    @Test
    fun exploreBarVersionIsBoundToTheRenderedView() {
        val source = projectFile(
            "src/main/java/io/legado/app/ui/main/explore/ExploreFragment.kt"
        ).readText()
        // 快照变化先同步撤下失效栏(不进入协程/不等待 IO), 再异步取数渲染;
        // 版本只在最新代次成功渲染到当前 View 之后记录, 旧代次不记录
        val loadBlock = source.substringAfter("private fun upPackBarsIfStale() {")
            .substringBefore("private suspend fun loadBarEntries(")
        val withdrawIndex = loadBlock.indexOf("withdrawStale(")
        val awaitIndex = loadBlock.indexOf("awaitSnapshot()")
        assertTrue(
            "withdrawStale 必须在 awaitSnapshot 之前同步执行",
            withdrawIndex in 0 until awaitIndex,
        )
        val loadIndex = loadBlock.indexOf("packBarsLoader.loadAndRender(")
        val versionIndex = loadBlock.indexOf("packBarsVersion = snapshot.version")
        assertTrue("loadAndRender 必须先于版本记录", loadIndex in 0 until versionIndex)
        // onFragmentCreated 注册监听, View 销毁注销并作废版本/已渲染记录
        val createdBlock = source.substringAfter("override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {")
            .substringBefore("override fun onCompatCreateOptionsMenu(")
        assertTrue(createdBlock.contains("PackUiMountObserver.addListener(packBarsChangedListener)"))
        val destroyBlock = source.substringAfter("override fun onDestroyView() {")
            .substringBefore("private fun upGroupsMenu(")
        assertTrue(destroyBlock.contains("packBarsVersion = Long.MIN_VALUE"))
        assertTrue(destroyBlock.contains("packBarsLoader.reset()"))
        assertTrue(destroyBlock.contains("PackUiMountObserver.removeListener(packBarsChangedListener)"))
    }

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
