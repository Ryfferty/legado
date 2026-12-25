package io.legado.app.model

import io.legado.app.help.config.AppConfig
import io.legado.app.utils.LogUtils

/** Accept only fixed events, counts and flags. Never pass task data or exceptions to the log. */
internal object AutoTaskDiagnostics {
    enum class Schedule { ACCEPTED, REJECTED, UNAVAILABLE, NO_NEXT_RUN, BUSY, DISABLED }

    private var testEnabled: (() -> Boolean)? = null
    private var testSink: ((String) -> Unit)? = null

    fun scheduled(result: Schedule) = log { "schedule result=$result" }

    fun stopped(retry: Boolean) = log { "stop retry=$retry" }

    fun finished(retry: Boolean, hasMore: Boolean) = log {
        "finish retry=$retry hasMore=$hasMore"
    }

    class Batch {
        private var success = 0
        private var failure = 0
        private var timeout = 0
        private var interruptions = 0

        fun recorded(succeeded: Boolean?) {
            when (succeeded) {
                true -> success++
                false -> failure++
                null -> timeout++
            }
        }

        fun interrupted() {
            interruptions++
        }

        fun finish() = log {
            "batch success=$success failure=$failure timeout=$timeout interrupted=$interruptions"
        }
    }

    inline fun <T> traceBatch(run: (Batch?) -> T): T {
        val summary = if (isEnabled()) Batch() else null
        try {
            return run(summary)
        } finally {
            summary?.finish()
        }
    }

    @PublishedApi
    internal fun isEnabled(): Boolean = testEnabled?.invoke() ?: AppConfig.recordLog

    private inline fun log(message: () -> String) {
        if (!isEnabled()) return
        val sink = testSink
        if (sink != null) {
            runCatching { sink(message()) }
            return
        }
        // Diagnostic delivery must never interfere with completing a job or scheduling its successor.
        runCatching { LogUtils.d("AutoTaskDiag", message) }
    }

    /** 仅 JVM 单测使用（与 PackTaskRunner.installDiagnosticsForTest 相同约定），生产代码不调用。 */
    internal fun installForTest(
        enabled: (() -> Boolean)? = null,
        sink: ((String) -> Unit)? = null,
    ) {
        testEnabled = enabled
        testSink = sink
    }
}
