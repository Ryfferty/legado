package io.legado.app.model

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutoTaskDiagnosticsTest {

    @After
    fun tearDown() {
        AutoTaskDiagnostics.installForTest()
    }

    @Test
    fun eventsAndBatchSummaryUseOnlyFixedTextAndCounts() {
        val lines = mutableListOf<String>()
        AutoTaskDiagnostics.installForTest(enabled = { true }, sink = { lines += it })

        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.DISABLED)
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.UNAVAILABLE)
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.NO_NEXT_RUN)
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.BUSY)
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.REJECTED)
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.ACCEPTED)
        AutoTaskDiagnostics.stopped(false)
        AutoTaskDiagnostics.finished(retry = true, hasMore = false)
        val batch = AutoTaskDiagnostics.Batch()
        batch.recorded(true)
        batch.recorded(true)
        batch.recorded(false)
        batch.recorded(null)
        batch.interrupted()
        batch.interrupted()
        batch.finish()

        assertEquals(
            listOf(
                "schedule result=DISABLED",
                "schedule result=UNAVAILABLE",
                "schedule result=NO_NEXT_RUN",
                "schedule result=BUSY",
                "schedule result=REJECTED",
                "schedule result=ACCEPTED",
                "stop retry=false",
                "finish retry=true hasMore=false",
                "batch success=2 failure=1 timeout=1 interrupted=2",
            ),
            lines,
        )
    }

    @Test
    fun switchOffPassesNullBatchAndWritesNothing() {
        val lines = mutableListOf<String>()
        AutoTaskDiagnostics.installForTest(enabled = { false }, sink = { lines += it })
        assertFalse(AutoTaskDiagnostics.isEnabled())
        AutoTaskDiagnostics.scheduled(AutoTaskDiagnostics.Schedule.ACCEPTED)
        AutoTaskDiagnostics.stopped(true)
        AutoTaskDiagnostics.finished(true, true)
        var sawBatch = true
        val result = AutoTaskDiagnostics.traceBatch { batch ->
            sawBatch = batch != null
            "ok"
        }
        assertEquals("ok", result)
        assertFalse(sawBatch)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun traceBatchFinishesAndNeverLeaksFailureDetails() {
        val lines = mutableListOf<String>()
        AutoTaskDiagnostics.installForTest(enabled = { true }, sink = { lines += it })
        val failure = assertThrows(IllegalStateException::class.java) {
            AutoTaskDiagnostics.traceBatch { batch ->
                batch!!.recorded(true)
                batch.interrupted()
                throw IllegalStateException("https://private.example/token=secret")
            }
        }
        assertEquals("https://private.example/token=secret", failure.message)
        assertEquals(
            listOf("batch success=1 failure=0 timeout=0 interrupted=1"),
            lines,
        )
    }

    @Test
    fun diagnosticSinkFailureNeverInterruptsTheBatch() {
        AutoTaskDiagnostics.installForTest(
            enabled = { true },
            sink = { throw IllegalStateException("sink failed") },
        )
        val result = AutoTaskDiagnostics.traceBatch { batch ->
            batch!!.recorded(true)
            "completed"
        }
        assertEquals("completed", result)
    }

    @Test
    fun diagnosticsSourceAcceptsOnlyFixedEventsCountsAndFlags() {
        val source = projectFile("src/main/java/io/legado/app/model/AutoTaskDiagnostics.kt")
        assertTrue(
            source.contains(
                "enum class Schedule { ACCEPTED, REJECTED, UNAVAILABLE, NO_NEXT_RUN, BUSY, DISABLED }"
            )
        )
        assertTrue(source.contains("\"schedule result=\$result\""))
        assertTrue(source.contains("\"stop retry=\$retry\""))
        assertTrue(source.contains("\"finish retry=\$retry hasMore=\$hasMore\""))
        assertTrue(
            source.contains(
                "\"batch success=\$success failure=\$failure timeout=\$timeout interrupted=\$interruptions\""
            )
        )
        assertTrue(source.contains("if (!isEnabled()) return"))
        assertTrue(source.contains("?: AppConfig.recordLog"))
        assertTrue(source.contains("runCatching { LogUtils.d(\"AutoTaskDiag\", message) }"))
        listOf(
            "Throwable",
            "localizedMessage",
            "stackTrace",
            "task.",
            "taskName",
            "script",
            "http",
            "token",
            "credential",
            "cookie",
            "bookSource",
        ).forEach { forbidden ->
            assertFalse("AutoTaskDiagnostics must not reference $forbidden", source.contains(forbidden))
        }
    }

    @Test
    fun schedulerRunnerAndServiceOnlyPassFixedDiagnosticInputs() {
        val scheduler = projectFile("src/main/java/io/legado/app/service/AutoTaskScheduler.kt")
        val runner = projectFile("src/main/java/io/legado/app/model/AutoTaskRunner.kt")
        val service = projectFile("src/main/java/io/legado/app/service/AutoTaskJobService.kt")
        val batch = projectFile("src/main/java/io/legado/app/model/AutoTaskBatch.kt")

        // 调度器：扩展包投影仍在总开关之前，诊断只记录固定枚举。
        assertTrue(
            scheduler.indexOf("PackTaskSync.sync()") <
                scheduler.indexOf("getPrefBoolean(PreferKey.autoTaskService)")
        )
        assertTrue(scheduler.contains("AutoTaskDiagnostics.scheduled(Schedule.DISABLED)"))
        assertTrue(scheduler.contains("AutoTaskDiagnostics.scheduled(Schedule.UNAVAILABLE)"))
        assertTrue(scheduler.contains("AutoTaskDiagnostics.scheduled(Schedule.NO_NEXT_RUN)"))
        assertTrue(scheduler.contains("AutoTaskDiagnostics.scheduled(Schedule.BUSY)"))
        assertTrue(
            scheduler.contains(
                "AutoTaskDiagnostics.scheduled(if (scheduled) Schedule.ACCEPTED else Schedule.REJECTED)"
            )
        )
        assertEquals(
            5,
            Regex("AutoTaskDiagnostics\\.scheduled\\(").findAll(scheduler).count(),
        )
        // 批次：保留 90/120 秒预算、续跑与包任务单写点，只传计数对象。
        assertTrue(batch.contains("private val taskTimeoutMs: Long = 90_000"))
        assertTrue(batch.contains("private val batchBudgetMs: Long = 120_000"))
        assertTrue(batch.contains("private val diagnostics: AutoTaskDiagnostics.Batch? = null"))
        assertTrue(batch.contains("diagnostics?.interrupted()"))
        assertTrue(batch.contains("diagnostics?.recorded(result?.success)"))
        assertFalse(batch.contains("diagnostics?.recorded(task"))
        // 运行器：保留包任务接线与唯一落库点，只把 Batch 传入。
        assertTrue(runner.contains("AutoTaskDiagnostics.traceBatch { diagnostics ->"))
        assertTrue(runner.contains("AutoTaskBatch(diagnostics = diagnostics).run("))
        assertTrue(runner.contains("execute = { runTask(context, it, persistPackRunState = true) }"))
        assertTrue(runner.contains("record = { task, result -> recordBatchResult(task, result) }"))
        assertFalse(runner.contains("AutoTaskDiagnostics.scheduled("))
        // 服务：作业完成/停止只传布尔值，保留原重试判定表达式。
        val jobFinished = service.indexOf("jobFinished(params, retry)")
        val finished = service.indexOf("AutoTaskDiagnostics.finished(retry, hasMore)")
        assertTrue(jobFinished >= 0)
        assertTrue(finished > jobFinished)
        assertTrue(
            service.contains("return AutoTaskScheduler.shouldRetry(this).also(AutoTaskDiagnostics::stopped)")
        )
        // 帮助文档保留扩展包任务说明并补充诊断入口，不宣称记录敏感内容。
        val help = projectFile("src/main/assets/web/help/md/autoTaskHelp.md")
        assertTrue(help.contains("扩展包声明的任务"))
        assertTrue(help.contains("## 排查任务未执行"))
        assertTrue(help.contains("AutoTaskDiag"))
        assertTrue(help.contains("logs.zip"))
        assertTrue(help.contains("这些诊断行不含任务名称、脚本、返回值、扩展包代码或凭据"))
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}
