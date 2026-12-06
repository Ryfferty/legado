package io.legado.pack.manifest

import io.legado.pack.TestPacks
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.TaskSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `tasks` 段的 manifest 契约：结构、能力门、命令交叉引用、cron 形状与单文件头。
 * 这些测试只验证框架侧解析；真正的周期触发与宿主执行门由 app 侧 JVM 测试覆盖。
 */
class PackManifestTasksTest {

    private fun manifestWithTasks(
        tasks: String,
        capabilities: String = """["SOURCE_COMMANDS","SCHEDULER"]""",
    ) = TestPacks.parseValid(
        TestPacks.manifestJson(capabilities = capabilities, tasks = tasks),
    )

    @Test
    fun `tasks parse with their capability and command cross reference`() {
        val manifest = manifestWithTasks(
            """[
                {"name":"tick","command":"hello","cron":"*/15 * * * *","description":"定期心跳"},
                {"name":"daily","command":"hello","cron":"0 8 * * 1-5"}
            ]""",
        )

        assertEquals(2, manifest.tasks.size)
        assertEquals(
            TaskSpec("tick", "hello", "*/15 * * * *", "定期心跳"),
            manifest.tasks[0],
        )
        assertEquals(TaskSpec("daily", "hello", "0 8 * * 1-5", ""), manifest.tasks[1])
        assertTrue(PackCapability.SCHEDULER in manifest.capabilities)
    }

    @Test
    fun `tasks require the scheduler capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"* * * * *"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.capabilities" && it.message.contains("SCHEDULER")
            },
        )
    }

    @Test
    fun `task must reference a declared command`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"ghost","cron":"* * * * *"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.tasks[0].command" && it.message.contains("missing command")
            },
        )
    }

    @Test
    fun `duplicate task names and unknown fields are rejected`() {
        val duplicate = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[
                    {"name":"tick","command":"hello","cron":"* * * * *"},
                    {"name":"tick","command":"hello","cron":"0 * * * *"}
                ]""",
            ),
        )
        assertTrue(
            duplicate.any {
                it.path == "$.tasks[1].name" && it.message.contains("duplicate scheduled task")
            },
        )

        val unknown = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"* * * * *","at":"x"}]""",
            ),
        )
        assertTrue(unknown.any { it.path == "$.tasks[0].at" })

        val notArray = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """{"name":"tick"}""",
            ),
        )
        assertTrue(notArray.any { it.path == "$.tasks" })
    }

    @Test
    fun `task count is capped at the declared limit`() {
        val entries = (1..(TaskSpec.MAX_PER_PACK + 1)).joinToString(",") { index ->
            """{"name":"task$index","command":"hello","cron":"* * * * *"}"""
        }

        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = "[$entries]",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.tasks" && it.message.contains("at most ${TaskSpec.MAX_PER_PACK}")
            },
        )
    }

    @Test
    fun `cron must be five fields with the host token grammar`() {
        val fourFields = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"* * * *"}]""",
            ),
        )
        assertTrue(fourFields.any { it.path == "$.tasks[0].cron" })

        val names = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"0 0 * * MON"}]""",
            ),
        )
        assertTrue(names.any { it.path == "$.tasks[0].cron" })

        val question = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"0 0 ? * *"}]""",
            ),
        )
        assertTrue(question.any { it.path == "$.tasks[0].cron" })

        val blank = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"tick","command":"hello","cron":"   "}]""",
            ),
        )
        assertTrue(blank.any { it.path == "$.tasks[0].cron" })
    }

    @Test
    fun `task name must use the lowercase id grammar`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","SCHEDULER"]""",
                tasks = """[{"name":"Tick","command":"hello","cron":"* * * * *"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.tasks[0].name" })
    }

    @Test
    fun `cron shape accepts lists ranges and steps`() {
        assertTrue(TaskSpec.isValidCron("*/15 * * * *"))
        assertTrue(TaskSpec.isValidCron("0,30 8-18 * * 1-5"))
        assertTrue(TaskSpec.isValidCron("5/10 * * * *"))
        assertTrue(TaskSpec.isValidCron("0 0 31 2 *"))
        assertFalse(TaskSpec.isValidCron("* * * *"))
        assertFalse(TaskSpec.isValidCron("* * * * * *"))
        assertFalse(TaskSpec.isValidCron("@daily"))
        assertFalse(TaskSpec.isValidCron("0 0 * * MON"))
        assertFalse(TaskSpec.isValidCron("0 0 * * ?"))
        assertFalse(TaskSpec.isValidCron("0".repeat(65) + " * * * *"))
    }

    @Test
    fun `manifest without tasks keeps an empty list`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())
        assertTrue(manifest.tasks.isEmpty())

        val emptyArray = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS"]""",
                tasks = "[]",
            ),
        )
        assertTrue(emptyArray.tasks.isEmpty())
    }

    @Test
    fun `direct construction still enforces the task capability`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        assertThrows(IllegalArgumentException::class.java) {
            manifest.copy(
                capabilities = setOf(PackCapability.SOURCE_COMMANDS),
                tasks = listOf(TaskSpec("tick", "hello", "* * * * *")),
            )
        }
    }

    private val header = """
        // ==Pack==
        // @id hello-js
        // @name Hello JS
        // @version 1.0.0
        // @versionCode 1
        // @packLib >=1.0.0 <2.0.0
        // @capability SOURCE_COMMANDS
        // @capability SCHEDULER
        // @network none
        // @command hello source
        // @task tick hello */15 * * * *
        // ==/Pack==
    """.trimIndent()

    @Test
    fun `single file header can declare a scheduled task`() {
        val result = PackManifestParser().parseUserScript(
            header + "\n\nfunction hello() { return 1; }\n",
        ) as? ManifestParseResult.Valid
            ?: throw AssertionError("expected valid header")

        assertEquals(
            listOf(TaskSpec("tick", "hello", "*/15 * * * *")),
            result.manifest.tasks,
        )
    }

    @Test
    fun `single file header rejects a malformed task cron`() {
        val result = PackManifestParser().parseUserScript(
            header.replace("*/15 * * * *", "*/15 * * *") +
                "\n\nfunction hello() { return 1; }\n",
        ) as? ManifestParseResult.Invalid
            ?: throw AssertionError("expected invalid header")

        assertEquals(PackErrorCode.MANIFEST_INVALID, result.diagnostics.first().code)
        assertTrue(result.diagnostics.any { it.message.contains("@task cron") })
    }
}