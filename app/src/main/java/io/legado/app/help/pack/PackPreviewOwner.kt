package io.legado.app.help.pack

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 未提交导入预览 token 的页面生命周期所有权。
 *
 * `PackManager.prepareImport` 返回后, `.staging/<token>` 只有在
 * `commitImport` 成功或 `discardImport` 时才会消失; 管理器的容量/一小时
 * TTL 淘汰与 `close()` 都不能替代页面自己的回收责任。本类把 token 的持有
 * 与回收绑定到页面生命周期:
 *
 * * [register] 在预览交付确认框时登记为该 token 的持有者; 页面已销毁
 *   ([dispose])时返回 false, 调用方必须立即丢弃该 token;
 * * [release] 在 `commitImport` 成功后释放(管理器已消费 token);
 * * [take] 由取消/替换路径取走 token 交给调用方丢弃;
 * * [dispose] 由 `onCleared` 调用, 用独立于 `viewModelScope` 的后台作用域
 *   回收 —— ViewModel 清理时 `viewModelScope` 已经取消, 不能再用它执行
 *   suspend 的 `discardImport`。
 *
 * 页面销毁与 prepare 完成可能并发: [register] 与 [dispose] 用同一把锁
 * 判定先后, 因此 token 不会既被登记又无人回收。
 */
internal class PackPreviewOwner(
    private val discard: suspend (String) -> Unit,
    private val onDiscardError: (Throwable) -> Unit = {},
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val lock = Any()

    private var token: String? = null

    /** 页面是否已销毁; 供 prepare 完成时判断是否还能登记。 */
    @Volatile
    private var disposed = false

    val isDisposed: Boolean
        get() = disposed

    /**
     * 页面尚未销毁时登记新 token; 返回 false 表示页面已销毁, 调用方必须
     * 立即(在非取消上下文中)丢弃该 token。
     */
    fun register(newToken: String): Boolean = synchronized(lock) {
        if (disposed) {
            false
        } else {
            token = newToken
            true
        }
    }

    /** 取走当前 token; 调用方负责在可靠(非 viewModelScope)的作用域里丢弃。 */
    fun take(): String? = synchronized(lock) { token.also { token = null } }

    /** `commitImport` 成功后释放; 只清除同一个 token。 */
    fun release(committedToken: String) {
        synchronized(lock) {
            if (token == committedToken) token = null
        }
    }

    /** 页面销毁: 拒绝后续登记, 并把当前 token 交给独立作用域丢弃。 */
    fun dispose(): Job? {
        val pending = synchronized(lock) {
            disposed = true
            token.also { token = null }
        } ?: return null
        return discardAsync(pending)
    }

    /** 在清理作用域异步丢弃一个 token; 失败只上报, 不覆盖调用方结果。 */
    fun discardAsync(previewToken: String): Job =
        cleanupScope.launch {
            runCatching { discard(previewToken) }.onFailure(onDiscardError)
        }

    /** 在调用方提供的非取消上下文中立即丢弃(用于 prepare 后才发现页面已销毁)。 */
    suspend fun discardNow(previewToken: String) {
        runCatching { discard(previewToken) }.onFailure(onDiscardError)
    }
}