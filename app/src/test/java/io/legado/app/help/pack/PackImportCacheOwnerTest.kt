package io.legado.app.help.pack

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 项 12 深链下载缓存副本的生命周期所有权真实文件断言:
 *
 * * 页面销毁/交付失败时 [PackImportCacheOwner] 删除尚未交付的副本,
 *   `cacheDir/pack_import` 零残留;
 * * 只有接收页接手后才释放所有权, 释放后本页不再删除;
 * * 非下载器管理/非缓存目录内的文件一律不删。
 *
 * 删除仍复用 [PackImportDownloader.deleteManagedCacheFile] 的归属判定,
 * 保证实现与既有下载器规则一致。
 */
class PackImportCacheOwnerTest {

    private val workDir: File = Files.createTempDirectory("pack-import-cache-owner").toFile()
    private val cacheDir: File =
        File(workDir, PackImportDownloader.CACHE_DIR_NAME).apply { mkdirs() }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun `page exit deletes an undelivered download copy with no residue`() {
        val copy = managedCopy("page-exit")
        val owner = PackImportCacheOwner(cacheDir)
        owner.adopt(copy)

        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.DELETED,
            owner.discardOwned(),
        )
        assertFalse("页面销毁后缓存副本必须消失", copy.exists())
        assertTrue("缓存目录不得残留任何副本", cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `handoff releases ownership only after the receiver accepted the copy`() {
        val copy = managedCopy("handoff")
        val other = managedCopy("other")
        val owner = PackImportCacheOwner(cacheDir)
        owner.adopt(copy)

        assertFalse("别的文件不能释放当前所有权", owner.handOff(other))
        assertTrue("同一副本交接成功后才释放所有权", owner.handOff(copy))
        assertNull("已交接的副本不再由本页删除", owner.discardOwned())
        assertTrue(copy.exists())
        // 交接后的删除归接收页; 这里只清理测试文件。
        copy.delete()
        other.delete()
    }

    @Test
    fun `delivery failure discards only the owned managed copy`() {
        val copy = managedCopy("failed")
        val foreign = File(workDir, "pack_import_foreign.download").apply {
            writeText("user file")
        }
        val owner = PackImportCacheOwner(cacheDir)
        owner.adopt(copy)

        assertNull("非当前持有的文件不得删除", owner.discardOwned(foreign))
        assertTrue(foreign.exists())

        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.DELETED,
            owner.discardOwned(copy),
        )
        assertFalse(copy.exists())
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
        foreign.delete()
    }

    @Test
    fun `unmanaged file is never deleted even when adopted`() {
        val unmanaged = File(workDir, "pack_import_user.download").apply {
            writeText("user file")
        }
        val owner = PackImportCacheOwner(cacheDir)
        owner.adopt(unmanaged)

        assertEquals(
            PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED,
            owner.discardOwned(),
        )
        assertTrue("不按任意路径删除用户文件", unmanaged.exists())
    }

    private fun managedCopy(label: String): File =
        File.createTempFile("pack_import_${label}_", ".download", cacheDir).apply {
            writeText("cached bytes")
        }
}