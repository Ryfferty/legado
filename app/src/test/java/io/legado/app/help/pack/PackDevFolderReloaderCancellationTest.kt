package io.legado.app.help.pack

import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManager
import io.legado.pack.api.RevisionId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 项 14 自动重载的真实取消交错回归（非源码文本契约）：
 *
 * `PackDevFolderReloader.reload` 在 `NonCancellable` 块内取得
 * `prepareImport` 的 token。页面销毁使调用协程恰在结果返回前取消时，
 * `withContext` 会丢弃返回值并抛出取消异常——`preview` 变量不会被赋值，
 * prepare 之后才建立的 try/catch 也永远不会执行。因此清理责任必须在 token
 * 产生的那一刻登记，由外层 finally 统一丢弃。
 *
 * 这里用真实协程取消 + 可暂停的 `prepareImport` 确定性复现该窗口；旧实现
 * 会在断言处失败（`.staging/<token>` 无人回收）。
 */
class PackDevFolderReloaderCancellationTest {

    private val workDir: File = Files.createTempDirectory("pack-reload-cancel").toFile()

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test(timeout = 20_000)
    fun `cancellation before preview delivery still discards the staging token`() = runBlocking {
        val info = PackFixtures.info()
        val preview = ImportPreview(
            token = RACE_TOKEN,
            manifest = info.manifest,
            contentSha256 = info.ref.revision,
        )
        val manager = PausablePrepareManager(preview, info)
        val archive = stagedArchive()

        val job = async(Dispatchers.Default) {
            PackDevFolderReloader.reload(
                manager = manager,
                stagedArchive = archive,
                expectedRef = info.ref,
                previousGrant = PackGrant(preview.permissionHash),
            )
        }
        try {
            assertTrue(
                "重载协程未在时限内进入 prepareImport",
                manager.prepareEntered.await(10, TimeUnit.SECONDS),
            )
            // 页面销毁 → viewModelScope 取消重载协程; prepare 仍停在
            // NonCancellable 块内, 随后才返回 token。
            job.cancel()
            manager.releasePrepare.countDown()
            job.join()

            assertTrue("重载协程应已被取消", job.isCancelled)
            assertEquals(
                "取消传播丢弃返回值时仍必须回收已发布的预览暂存",
                listOf(RACE_TOKEN),
                manager.discardedTokens,
            )
        } finally {
            manager.releasePrepare.countDown()
            job.cancel()
        }
    }

    @Test(timeout = 20_000)
    fun `preview handed to confirmation keeps its token ownership`() = runBlocking {
        val info = PackFixtures.info()
        val preview = ImportPreview(
            token = "confirm-token",
            manifest = info.manifest,
            contentSha256 = RevisionId.require("c".repeat(64)),
        )
        val manager = PausablePrepareManager(preview, info).apply {
            releasePrepare.countDown()
        }

        val result = PackDevFolderReloader.reload(
            manager = manager,
            stagedArchive = stagedArchive(),
            expectedRef = info.ref,
            // 故意与预览的权限哈希不同: 走 RequiresConfirmation 交付路径。
            previousGrant = PackGrant("d".repeat(64)),
        )

        assertTrue(
            "expected RequiresConfirmation, got $result",
            result is PackDevFolderReloader.Result.RequiresConfirmation,
        )
        assertTrue(
            "交付给确认框的 token 不得被 reloader 的清理守卫丢弃",
            manager.discardedTokens.isEmpty(),
        )
    }

    @Test(timeout = 20_000)
    fun `successful commit releases ownership without a spurious discard`() = runBlocking {
        val info = PackFixtures.info()
        val newRevision = RevisionId.require("e".repeat(64))
        val preview = ImportPreview(
            token = "commit-token",
            manifest = info.manifest,
            contentSha256 = newRevision,
        )
        val manager = PausablePrepareManager(preview, info).apply {
            releasePrepare.countDown()
        }

        val result = PackDevFolderReloader.reload(
            manager = manager,
            stagedArchive = stagedArchive(),
            expectedRef = info.ref,
            previousGrant = PackGrant(preview.permissionHash),
            commit = { token, _, _ ->
                assertEquals("commit 必须收到 prepare 发布的 token", preview.token, token)
                info.copy(ref = info.ref.copy(revision = newRevision))
            },
        )

        assertTrue(
            "expected Reloaded, got $result",
            result is PackDevFolderReloader.Result.Reloaded,
        )
        assertTrue(
            "提交成功后管理器已消费 token, 不得再被 finally 丢弃",
            manager.discardedTokens.isEmpty(),
        )
    }

    private fun stagedArchive(): File =
        File(workDir, "staged-${System.nanoTime()}.zip").apply { writeText("zip") }

    /**
     * 真实的管理器契约替身: prepareImport 在 [prepareEntered] 后暂停,
     * [releasePrepare] 放行后才发布预览; discardImport 记录实际回收的 token。
     */
    private class PausablePrepareManager(
        private val preview: ImportPreview,
        info: PackInfo,
    ) : PackManager by FakePackManager(listOf(info)) {

        val prepareEntered = CountDownLatch(1)
        val releasePrepare = CountDownLatch(1)
        val discardedTokens = CopyOnWriteArrayList<String>()

        override suspend fun prepareImport(
            input: InputStream,
            hint: PackImportHint,
        ): ImportPreview {
            prepareEntered.countDown()
            releasePrepare.await()
            return preview
        }

        override suspend fun discardImport(previewToken: String) {
            discardedTokens.add(previewToken)
        }
    }

    private companion object {
        const val RACE_TOKEN = "preview-token-race"
    }
}