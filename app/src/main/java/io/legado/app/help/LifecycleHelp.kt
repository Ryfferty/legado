package io.legado.app.help

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.annotation.MainThread
import io.legado.app.base.BaseActivity
import io.legado.app.base.BaseService
import io.legado.app.service.ServiceAutoStart
import io.legado.app.ui.welcome.WelcomeActivity
import io.legado.app.utils.LogUtils
import java.lang.ref.WeakReference

/** Pure value snapshot of one tracked activity (no Activity reference). */
data class LifecycleActivitySnapshot(
    val name: String,
    val state: String,
)

/** Pure value snapshot of one tracked service (no service reference). */
data class LifecycleServiceSnapshot(
    val name: String,
    val running: Boolean,
)

/** Pure value lifecycle snapshot exposed to read-only diagnostics. */
data class LifecycleSnapshot(
    val foreground: Boolean,
    val topActivity: String?,
    val activities: List<LifecycleActivitySnapshot>,
    val services: List<LifecycleServiceSnapshot>,
    val activitiesTruncated: Boolean,
    val servicesTruncated: Boolean,
)

/**
 * Activity管理器,管理项目中Activity的状态
 */
@Suppress("unused")
object LifecycleHelp : Application.ActivityLifecycleCallbacks {

    private const val TAG = "LifecycleHelp"

    private val activities: MutableList<WeakReference<Activity>> = arrayListOf()
    private val resumedActivities: MutableList<WeakReference<Activity>> = arrayListOf()
    private val services: MutableList<WeakReference<BaseService>> = arrayListOf()
    private var appFinishedListener: (() -> Unit)? = null

    private class ActivityStateEntry(
        val activity: WeakReference<Activity>,
        var state: String,
    )

    private val activityStates = ArrayList<ActivityStateEntry>()

    fun activitySize(): Int {
        return activities.size
    }

    /**
     * 判断指定Activity是否存在
     */
    fun isExistActivity(activityClass: Class<*>): Boolean {
        activities.forEach { item ->
            if (item.get()?.javaClass == activityClass) {
                return true
            }
        }
        return false
    }

    /**
     * 关闭指定 activity(class)
     */
    fun finishActivity(vararg activityClasses: Class<*>) {
        val waitFinish = ArrayList<WeakReference<Activity>>()
        for (temp in activities) {
            for (activityClass in activityClasses) {
                if (temp.get()?.javaClass == activityClass) {
                    waitFinish.add(temp)
                    break
                }
            }
        }
        waitFinish.forEach {
            it.get()?.finish()
        }
    }

    @MainThread
    fun recreateActivities() {
        activities.mapNotNull { it.get() }
            .filterNot { it.isFinishing || it.isDestroyed }
            .forEach(Activity::recreate)
    }

    fun setOnAppFinishedListener(appFinishedListener: (() -> Unit)) {
        this.appFinishedListener = appFinishedListener
    }

    @Synchronized
    fun getTopActivity(): Activity? {
        resumedActivities.removeAll {
            val resumedActivity = it.get()
            resumedActivity == null || resumedActivity.isFinishing || resumedActivity.isDestroyed
        }
        return resumedActivities.lastOrNull()?.get()
    }

    @Synchronized
    override fun onActivityPaused(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onPause")
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
        setActivityStateLocked(activity, "paused")
    }

    @Synchronized
    override fun onActivityResumed(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onResume")
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
        resumedActivities.add(WeakReference(activity))
        setActivityStateLocked(activity, "resumed")
        // 冷启动后的首个前台 Activity 只尝试一次自动开启 Web / MCP 服务（上游 #1479，v2 D7）。
        // 放在 fork 的活动状态快照更新之后，不改变既有的活动跟踪逻辑。
        if (activity is BaseActivity<*> && activity !is WelcomeActivity &&
            !activity.isFinishing && !activity.isDestroyed
        ) {
            ServiceAutoStart.process.onForeground(activity)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onStart")
        synchronized(this) { setActivityStateLocked(activity, "started") }
    }

    @Synchronized
    override fun onActivityDestroyed(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onDestroy")
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
        removeActivityStateLocked(activity)
        for (temp in activities) {
            if (temp.get() != null && temp.get() === activity) {
                activities.remove(temp)
                if (services.isEmpty() && activities.isEmpty()) {
                    onAppFinished()
                }
                break
            }
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        LogUtils.d(TAG, "${activity::class.simpleName} onSaveInstanceState")
    }

    override fun onActivityStopped(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onStop")
        synchronized(this) { setActivityStateLocked(activity, "stopped") }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        LogUtils.d(TAG, "${activity::class.simpleName} onCreate")
        synchronized(this) {
            activities.add(WeakReference(activity))
            setActivityStateLocked(activity, "created")
        }
    }

    @Synchronized
    fun onServiceCreate(service: BaseService) {
        LogUtils.d(TAG, "${service::class.simpleName} onCreate")
        services.add(WeakReference(service))
    }

    @Synchronized
    fun onServiceDestroy(service: BaseService) {
        LogUtils.d(TAG, "${service::class.simpleName} onDestroy")
        for (temp in services) {
            if (temp.get() != null && temp.get() === service) {
                services.remove(temp)
                if (services.isEmpty() && activities.isEmpty()) {
                    onAppFinished()
                }
                break
            }
        }
    }

    /**
     * Pure-value snapshot of process-known activities and services for
     * read-only diagnostics. Only class names, lifecycle states and running
     * flags are returned; no Activity/Service reference escapes. Dead weak
     * references are dropped. Lists are capped by the caller-provided bounds
     * and report whether older entries were omitted.
     */
    @Synchronized
    fun snapshot(maxActivities: Int = 128, maxServices: Int = 64): LifecycleSnapshot {
        val top = getTopActivity()
        val topName = top?.let { safeComponentName(it) }
        val activityItems = ArrayList<LifecycleActivitySnapshot>()
        val iterator = activityStates.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val activity = entry.activity.get()
            if (activity == null) {
                iterator.remove()
                continue
            }
            if (activity.isFinishing || activity.isDestroyed) continue
            activityItems.add(LifecycleActivitySnapshot(safeComponentName(activity), entry.state))
        }
        val activitiesTruncated = activityItems.size > maxActivities
        val shownActivities = if (activitiesTruncated) {
            activityItems.subList(0, maxActivities.coerceAtLeast(0)).toList()
        } else {
            activityItems
        }
        services.removeAll { it.get() == null }
        val serviceItems = services.mapNotNull { reference ->
            reference.get()?.let { service ->
                LifecycleServiceSnapshot(safeComponentName(service), true)
            }
        }
        val servicesTruncated = serviceItems.size > maxServices
        val shownServices = if (servicesTruncated) {
            serviceItems.subList(0, maxServices.coerceAtLeast(0)).toList()
        } else {
            serviceItems
        }
        return LifecycleSnapshot(
            foreground = topName != null,
            topActivity = topName,
            activities = shownActivities,
            services = shownServices,
            activitiesTruncated = activitiesTruncated,
            servicesTruncated = servicesTruncated,
        )
    }

    private fun safeComponentName(component: Any): String = component.javaClass.name.take(256)

    private fun setActivityStateLocked(activity: Activity, state: String) {
        val existing = activityStates.firstOrNull { it.activity.get() === activity }
        if (existing != null) {
            existing.state = state
        } else {
            activityStates.add(ActivityStateEntry(WeakReference(activity), state))
        }
    }

    private fun removeActivityStateLocked(activity: Activity) {
        val iterator = activityStates.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val current = entry.activity.get()
            if (current == null || current === activity) {
                iterator.remove()
            }
        }
    }

    private fun onAppFinished() {
        appFinishedListener?.invoke()
    }
}
