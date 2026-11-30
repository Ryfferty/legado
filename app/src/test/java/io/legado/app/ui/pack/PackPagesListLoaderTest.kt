package io.legado.app.ui.pack

import io.legado.app.help.pack.PackFixtures
import io.legado.pack.api.PackId
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import io.legado.pack.registry.PackUiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 扩展页面列表刷新的时序（批一终局复核问题3）：
 * 旧刷新取得含已卸载包 A 的快照后暂停，新刷新先提交卸载后的列表；
 * 旧任务随后恢复时不得把 A 行写回。
 */
class PackPagesListLoaderTest {

    private fun pageEntry(packId: String, uiId: String): PackUiEntry {
        val manifest = PackFixtures.manifest().copy(id = PackId.require(packId))
        return PackUiEntry(
            ref = PackFixtures.ref(manifest),
            spec = PackUiSpec.Page(uiId, "Page $uiId", command = "demo_add"),
        )
    }

    @Test(timeout = 30_000)
    fun `late snapshot from an older refresh cannot overwrite the newer list`() = runBlocking {
        val oldPage = pageEntry("old.pack", "page_a")
        val newPage = pageEntry("new.pack", "page_b")
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val published = CopyOnWriteArrayList<List<PackUiEntry>>()
        val calls = AtomicInteger(0)
        val loader = PackPagesListLoader(
            loadSnapshot = {
                when (calls.getAndIncrement()) {
                    0 -> {
                        // 取得含旧包 A 的快照后暂停
                        oldStarted.countDown()
                        releaseOld.await(10, TimeUnit.SECONDS)
                        PackUiSnapshot(1L, listOf(oldPage))
                    }

                    else -> PackUiSnapshot(2L, listOf(newPage))
                }
            },
            latestVersion = { 2L },
            publish = { entries -> published += entries },
        )

        val oldToken = loader.beginRefresh()
        val oldRefresh = launch(Dispatchers.IO) { loader.loadAndPublish(oldToken) }
        assertTrue("旧刷新应已开始", oldStarted.await(10, TimeUnit.SECONDS))

        // 卸载 A 后的刷新先完成并提交: 列表只剩 B
        val newToken = loader.beginRefresh()
        assertTrue(loader.loadAndPublish(newToken))
        assertEquals(listOf(listOf(newPage)), published.toList())

        // 旧刷新此时才返回: 代次过期, 不得提交含 A 的旧列表
        releaseOld.countDown()
        oldRefresh.join()
        assertEquals(listOf(listOf(newPage)), published.toList())
        assertEquals(1, published.size)
    }

    @Test(timeout = 30_000)
    fun `snapshot that is no longer current is not committed`() = runBlocking {
        val stalePage = pageEntry("stale.pack", "page_a")
        val published = CopyOnWriteArrayList<List<PackUiEntry>>()
        var currentVersion = 2L
        val loader = PackPagesListLoader(
            loadSnapshot = { PackUiSnapshot(1L, listOf(stalePage)) },
            latestVersion = { currentVersion },
            publish = { entries -> published += entries },
        )

        // 快照版本 1 已被版本 2 取代(发布更新但通知尚未到达): 丢弃
        assertFalse(loader.loadAndPublish(loader.beginRefresh()))
        assertTrue(published.isEmpty())

        // 版本一致时正常提交
        currentVersion = 1L
        assertTrue(loader.loadAndPublish(loader.beginRefresh()))
        assertEquals(listOf(listOf(stalePage)), published.toList())
    }

    @Test
    fun `pages list cancels the previous reload and commits through the generation gate`() {
        val source = listOf(
            File("src/main/java/io/legado/app/ui/pack/PackPagesActivity.kt"),
            File("app/src/main/java/io/legado/app/ui/pack/PackPagesActivity.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("PackPagesActivity.kt not found")
        val reloadBlock = source.substringAfter("private fun reloadPages() {")
            .substringBefore("private fun applyPageEntries(")
        // 新通知先取消旧任务, 再由加载器按代次/快照版本决定是否提交
        assertTrue(reloadBlock.contains("pagesLoader.beginRefresh()"))
        assertTrue(reloadBlock.contains("reloadJob?.cancel()"))
        assertTrue(reloadBlock.contains("pagesLoader.loadAndPublish(token)"))
        // 列表提交不再由无保护的协程直接 setItems
        assertTrue(!reloadBlock.contains("adapter.setItems"))
        assertTrue(!reloadBlock.contains("awaitSnapshot()"))
    }
}