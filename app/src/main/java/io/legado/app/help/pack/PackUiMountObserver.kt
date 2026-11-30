package io.legado.app.help.pack

import io.legado.app.utils.postOnUI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 已发布 UI 快照变化的宿主侧观察器（前台挂载即时撤销）：
 * 后台导入/停用/卸载/升级经 `PackRegistry.replaceAll` 发布原子注册快照时
 * 通知监听器，使前台挂载面（表单页、WebView 页、发现页栏位、扩展页面
 * 列表）即时撤下，不必等待 onResume。
 *
 * 时序约束：
 * * 订阅的是 [PackHost.uiRegistry] 的已发布快照，而不是向 `PackRegistry`
 *   另外注册 sink。`PackUiRegistry` 先替换 `current` 再回调，因此通知到达
 *   时 [PackUiMounts.snapshot] 已是同一（或更新）版本，不受 sink 注册顺序
 *   影响，不会消费到“卸载前”的旧快照；
 * * 回调一律异步投递主线程（[postOnUI]），不用 [io.legado.app.utils.runOnUI]：
 *   后者在主线程会直接执行，而通知发生在源注册表锁内，直接执行会把界面
 *   撤销/取数带进锁内；
 * * 监听器回调里只允许做只读快照查询与界面撤销/刷新；
 * * 监听器持有的 lambda 必须以同一实例 add/remove（字段引用）。
 */
object PackUiMountObserver {

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var attachment: AutoCloseable? = null

    /** 测试注入的主线程投递器；生产环境用 [postOnUI]。 */
    @Volatile
    private var dispatcherForTest: ((() -> Unit) -> Unit)? = null

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
        try {
            ensureAttached()
        } catch (failure: Throwable) {
            listeners.remove(listener)
            throw failure
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun ensureAttached() {
        if (attachment != null) return
        synchronized(this) {
            if (attachment != null) return
            // addListener 会先投递一次当前已发布快照（监听器做幂等的版本
            // 比较即可），之后每次 replaceAll 在 UI 快照发布后通知一次。
            attachment = PackHost.uiRegistry.addListener {
                // 普通 for 循环遍历 CopyOnWriteArrayList：避免成员 forEach 解析到
                // API 24 的 Iterable#forEach(Consumer)，与 PackUiRegistry 一致。
                dispatch {
                    for (listener in listeners) {
                        listener()
                    }
                }
            }
        }
    }

    private fun dispatch(block: () -> Unit) {
        val dispatcher = dispatcherForTest
        if (dispatcher != null) {
            dispatcher(block)
        } else {
            postOnUI(block)
        }
    }

    /** 测试入口：替换主线程投递，确定性地控制“发布后、回调前”的交错。 */
    internal fun installDispatcherForTest(dispatcher: ((() -> Unit) -> Unit)?) {
        dispatcherForTest = dispatcher
    }

    /** 测试入口：解除订阅并清空监听器/测试投递器。 */
    internal fun resetForTest() {
        attachment?.close()
        attachment = null
        listeners.clear()
        dispatcherForTest = null
    }
}