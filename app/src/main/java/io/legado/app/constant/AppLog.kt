package io.legado.app.constant

import android.util.Log
import io.legado.app.BuildConfig
import io.legado.app.help.config.AppConfig
import io.legado.app.utils.LogUtils
import io.legado.app.utils.postEvent
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Optional best-effort observer of new in-memory app log entries. It is
 * invoked after the in-memory log lock is released, so listeners may redact
 * and bound the copied values (never the stored entries) without holding the
 * AppLog monitor. Listener failures are swallowed and never affect logging.
 */
fun interface AppLogEventListener {
    fun onAppLog(atEpochMs: Long, message: String, throwable: Throwable?)
}

object AppLog {

    private val mLogs = arrayListOf<Triple<Long, String, Throwable?>>()

    /**
     * Observer used by the MCP event broker while at least one subscription
     * is active. Null means no subscription work is attached.
     */
    @Volatile
    var eventListener: AppLogEventListener? = null

    val logs
        @Synchronized get() = mLogs.toList()

    fun put(message: String?, throwable: Throwable? = null, toast: Boolean = false) {
        message ?: return
        if (toast) {
            appCtx.toastOnUi(message)
        }
        var timestamp = 0L
        synchronized(this) {
            timestamp = System.currentTimeMillis()
            if (mLogs.size >= 100) {
                mLogs.removeLastOrNull()
            }
            if (throwable == null) {
                LogUtils.d("AppLog", message)
            } else {
                LogUtils.d("AppLog", "$message\n${throwable.stackTraceToString()}")
            }
            mLogs.add(0, Triple(timestamp, message, throwable))
            runCatching { postEvent(EventBus.APP_LOG_UPDATED, true) }
            if (BuildConfig.DEBUG) {
                runCatching {
                    val stackTrace = Thread.currentThread().stackTrace
                    Log.e(stackTrace[3].className, message, throwable)
                }
            }
        }
        notifyEventListener(timestamp, message, throwable)
    }

    fun putNotSave(message: String?, throwable: Throwable? = null, toast: Boolean = false) {
        message ?: return
        if (toast) {
            appCtx.toastOnUi(message)
        }
        var timestamp = 0L
        synchronized(this) {
            timestamp = System.currentTimeMillis()
            if (mLogs.size >= 100) {
                mLogs.removeLastOrNull()
            }
            mLogs.add(0, Triple(timestamp, message, throwable))
            runCatching { postEvent(EventBus.APP_LOG_UPDATED, true) }
            if (BuildConfig.DEBUG) {
                runCatching {
                    val stackTrace = Thread.currentThread().stackTrace
                    Log.e(stackTrace[3].className, message, throwable)
                }
            }
        }
        notifyEventListener(timestamp, message, throwable)
    }

    private fun notifyEventListener(timestamp: Long, message: String, throwable: Throwable?) {
        val listener = eventListener ?: return
        runCatching { listener.onAppLog(timestamp, message, throwable) }
    }

    @Synchronized
    fun clear() {
        mLogs.clear()
    }

    fun exportText(entries: List<Triple<Long, String, Throwable?>>): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
        return buildString {
            entries.asReversed().forEach { (time, message, throwable) ->
                append(dateFormat.format(Date(time)))
                append(' ')
                appendLine(message)
                throwable?.let {
                    appendLine(it.stackTraceToString().trimEnd().prependIndent("    "))
                }
            }
        }
    }

    fun putDebug(message: String?, throwable: Throwable? = null) {
        if (AppConfig.recordLog) {
            put(message, throwable)
        }
    }

}
