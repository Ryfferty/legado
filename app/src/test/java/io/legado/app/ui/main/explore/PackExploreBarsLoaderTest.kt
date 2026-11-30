package io.legado.app.ui.main.explore

import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackUiBarParse
import io.legado.pack.api.PackId
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackUiEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 发现页栏位撤销时序（批一终局复核问题2）：
 * 显示 A、B 两个栏时卸载 A，A 必须在收到已发布快照时同步撤下，
 * 不能等待 B 的栏命令返回；被取代的旧刷新也不能把 A 写回。
 */
class PackExploreBarsLoaderTest {

    private fun bar(packId: String, uiId: String): PackUiEntry {
        val manifest = PackFixtures.manifest().copy(id = PackId.require(packId))
        return PackUiEntry(
            ref = PackFixtures.ref(manifest),
            spec = PackUiSpec.Bar(uiId, "Bar $uiId", "demo_add"),
        )
    }

    @Test(timeout = 30_000)
    fun `stale bar withdraws before the remaining bar finishes loading`() = runBlocking {
        val barA = bar("test.a", "bar_a")
        val barB = bar("test.b", "bar_b")
        val withdrawn = CopyOnWriteArrayList<List<PackUiEntry>>()
        val rendered = CopyOnWriteArrayList<List<PackUiEntry>>()
        val slowB = AtomicBoolean(false)
        val bStarted = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val loader = PackExploreBarsLoader(
            loadEntries = { entry ->
                if (entry == barB && slowB.get()) {
                    bStarted.countDown()
                    releaseB.await(10, TimeUnit.SECONDS)
                }
                PackUiBarParse.Entries(emptyList())
            },
            withdraw = { stale -> withdrawn += stale },
            render = { bars -> rendered += bars.map { it.first } },
        )

        // 初始快照: A、B 都渲染完成
        val firstToken = loader.withdrawStale(listOf(barA, barB))
        assertTrue(loader.loadAndRender(listOf(barA, barB), firstToken))
        assertEquals(listOf(listOf(barA, barB)), rendered.toList())

        // 卸载 A 后的已发布快照只剩 B; B 的命令在本次刷新中变慢
        slowB.set(true)
        val refreshToken = loader.withdrawStale(listOf(barB))
        // 同步撤销: B 的取数尚未开始, A 已从视图撤下
        assertEquals(listOf(listOf(barA)), withdrawn.toList())
        // bStarted 尚未被 countDown, CountDownLatch(1) 计数仍为 1
        assertEquals(1L, bStarted.count)

        val refresh = launch(Dispatchers.IO) {
            loader.loadAndRender(listOf(barB), refreshToken)
        }
        assertTrue("B 的取数应已开始", bStarted.await(10, TimeUnit.SECONDS))
        // B 仍在取数时, 旧列表没有被重新渲染回视图
        assertEquals(1, rendered.size)
        releaseB.countDown()
        refresh.join()
        assertEquals(listOf(listOf(barA, barB), listOf(barB)), rendered.toList())
    }

    @Test(timeout = 30_000)
    fun `a superseded refresh cannot restore withdrawn bars`() = runBlocking {
        val barA = bar("test.a", "bar_a")
        val barB = bar("test.b", "bar_b")
        val withdrawn = CopyOnWriteArrayList<List<PackUiEntry>>()
        val rendered = CopyOnWriteArrayList<List<PackUiEntry>>()
        val slowA = AtomicBoolean(false)
        val aStarted = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val loader = PackExploreBarsLoader(
            loadEntries = { entry ->
                if (entry == barA && slowA.get()) {
                    aStarted.countDown()
                    releaseA.await(10, TimeUnit.SECONDS)
                }
                PackUiBarParse.Entries(emptyList())
            },
            withdraw = { stale -> withdrawn += stale },
            render = { bars -> rendered += bars.map { it.first } },
        )

        val initialToken = loader.withdrawStale(listOf(barA))
        assertTrue(loader.loadAndRender(listOf(barA), initialToken))

        // 刷新 1(快照仍为 A)取得旧快照后阻塞在包命令上
        slowA.set(true)
        val refreshAToken = loader.withdrawStale(listOf(barA))
        val refreshA = launch(Dispatchers.IO) {
            loader.loadAndRender(listOf(barA), refreshAToken)
        }
        assertTrue("旧刷新应已开始", aStarted.await(10, TimeUnit.SECONDS))

        // 刷新 2: A 卸载, 只剩 B; A 被立即撤下, 新刷新先完成
        val refreshBToken = loader.withdrawStale(listOf(barB))
        assertEquals(listOf(listOf(barA)), withdrawn.toList())
        assertTrue(loader.loadAndRender(listOf(barB), refreshBToken))

        // 旧刷新此时才返回: 代次过期, 不得把 A 写回
        releaseA.countDown()
        refreshA.join()
        assertEquals(listOf(listOf(barA), listOf(barB)), rendered.toList())
    }
}