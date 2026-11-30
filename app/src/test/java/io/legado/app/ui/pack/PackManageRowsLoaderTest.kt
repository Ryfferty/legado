package io.legado.app.ui.pack

import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackUiIconOutcome
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 管理列表图标解码的时序（批一复核问题3）：
 * 旧列表（含已卸载包）的解码可能晚于卸载后的刷新完成；
 * 代次/取消必须保证旧结果不能把旧行写回列表。
 */
class PackManageRowsLoaderTest {

    private fun info(id: String): PackInfo {
        val manifest = PackFixtures.manifest().copy(id = PackId.require(id))
        return PackInfo(
            ref = PackRef(manifest.id, PackFixtures.revision, 1L),
            manifest = manifest,
            state = PackState.ENABLED,
            installedAtEpochMs = 1L,
        )
    }

    @Test(timeout = 30_000)
    fun `late decoding of an older list cannot overwrite the newer refresh`() = runBlocking {
        val oldDecodeStarted = CountDownLatch(1)
        val releaseOldDecode = CountDownLatch(1)
        val published = CopyOnWriteArrayList<List<PackManageRow>>()
        val oldInfo = info("old.pack")
        val newInfo = info("new.pack")
        val loader = PackManageRowsLoader(
            decodeIcon = { pack ->
                if (pack.ref.id == oldInfo.ref.id) {
                    oldDecodeStarted.countDown()
                    assertTrue(
                        "旧解码未被释放",
                        releaseOldDecode.await(10, TimeUnit.SECONDS),
                    )
                }
                PackUiIconOutcome.None
            },
            publish = { rows -> published += rows },
        )

        // 旧列表先开始解码并阻塞
        val oldLoad = launch(Dispatchers.IO) { loader.load(listOf(oldInfo)) }
        try {
            assertTrue("旧解码未开始", oldDecodeStarted.await(10, TimeUnit.SECONDS))

            // 卸载后的刷新先完成并提交：列表里不再有已卸载包
            loader.load(listOf(newInfo))
            assertEquals(
                listOf("new.pack"),
                published.single().map { it.info.ref.id.value },
            )
        } finally {
            // 旧解码此时才结束；代次已过期，不得再次提交旧列表
            releaseOldDecode.countDown()
            oldLoad.join()
        }

        assertEquals(1, published.size)
        assertEquals(
            listOf("new.pack"),
            published.single().map { it.info.ref.id.value },
        )
    }

    @Test
    fun `manage list cancels the previous decode and commits through the generation gate`() {
        val source = File("src/main/java/io/legado/app/ui/pack/PackManageActivity.kt").readText()
        assertTrue(source.contains("PackManageRowsLoader(publish ="))
        val observeBlock = source.substringAfter("viewModel.packsLiveData.observe(this) { packs ->")
            .substringBefore("viewModel.importBusyLiveData.observe(this)")
        // 新列表通知先取消旧解码任务，再由加载器按刷新代次决定是否提交
        assertTrue(observeBlock.contains("rowsLoadJob?.cancel()"))
        assertTrue(observeBlock.contains("rowsLoader.load(packs)"))
        // 图标解码不再由 Activity 直接启动且无条件提交
        assertTrue(!observeBlock.contains("PackUiMounts.resolveIcon"))
        assertTrue(!observeBlock.contains("adapter.setItems"))
    }
}