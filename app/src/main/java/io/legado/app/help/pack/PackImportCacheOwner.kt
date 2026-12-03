package io.legado.app.help.pack

import splitties.init.appCtx
import java.io.File

/**
 * 深链/在线导入下载副本的页面生命周期所有权。
 *
 * [PackImportDownloader.download] 的产物位于 `cacheDir/pack_import`, 下载
 * 返回后必须有人负责删除: 接收页接手时由接收页的 `prepareImport` 结束路径
 * 删除, 否则由本页在页面销毁/交付失败时回收。本类只登记所有权, 不复制
 * 下载器规则:
 *
 * * [adopt] 在下载返回的第一刻登记; 取消后的 `onSuccess` 不会再交付结果,
 *   之后的任何回收都以该登记为准;
 * * [handOff] 只在接收页真正接手(Intent 已成功发出)后释放, 释放后本页
 *   不再删除该副本;
 * * [discardOwned] 用于页面销毁/交付失败, 只删除父目录为下载缓存目录且
 *   文件名符合下载器生成规则的文件, 绝不按任意 URI/路径删除用户文件。
 */
internal class PackImportCacheOwner(
    private val cacheDir: File = File(appCtx.cacheDir, PackImportDownloader.CACHE_DIR_NAME),
) {

    private val lock = Any()
    private var owned: File? = null

    /** 下载返回的第一刻登记; 半成品由下载器自己的失败路径清理。 */
    fun adopt(downloaded: File) {
        synchronized(lock) { owned = downloaded }
    }

    /** 接收页接手(Intent 已成功发出)后释放所有权; 只释放同一文件。 */
    fun handOff(downloaded: File): Boolean = synchronized(lock) {
        val current = owned
        if (current != null && current.path == downloaded.path) {
            owned = null
            true
        } else {
            false
        }
    }

    /** 页面销毁: 取走并删除尚未交付的副本; 没有持有则返回 null。 */
    fun discardOwned(): PackImportDownloader.CacheFileDeleteResult? {
        val pending = synchronized(lock) { owned.also { owned = null } } ?: return null
        return PackImportDownloader.deleteManagedCacheFile(pending, cacheDir)
    }

    /** 交付失败: 只有该文件仍由本页持有时才删除。 */
    fun discardOwned(downloaded: File): PackImportDownloader.CacheFileDeleteResult? {
        val removed = synchronized(lock) {
            if (owned?.path == downloaded.path) {
                owned = null
                true
            } else {
                false
            }
        }
        if (!removed) return null
        return PackImportDownloader.deleteManagedCacheFile(downloaded, cacheDir)
    }
}