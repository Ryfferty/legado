package io.legado.app.help.pack

import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.model.AutoTaskSchedulePolicy
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackState
import io.legado.pack.api.TaskSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 扩展包 tasks → 既有 AutoTaskRule 投影的纯函数契约：
 * * 行 id 走保留命名空间，用户手工规则永不被删/改；
 * * 导入/启用幂等创建，用户停用与手改 cron 在同步时保留；
 * * 包停用保留行（执行门拦截），卸载删行；manifest 改 cron 时只在
 *   用户没有手改过的情况下跟进。
 */
class PackTaskProjectionTest {

    private val packId = PackId.require("demo.pack")

    private fun manifest(
        id: String = "demo.pack",
        name: String = "Demo Pack",
        tasks: List<TaskSpec> = listOf(TaskSpec("tick", "add", "*/15 * * * *")),
    ): PackManifest = PackFixtures.manifest().copy(
        id = PackId.require(id),
        name = name,
        capabilities = PackFixtures.manifest().capabilities + PackCapability.SCHEDULER,
        tasks = tasks,
    )

    private fun info(
        manifest: PackManifest = manifest(),
        state: PackState = PackState.ENABLED,
    ): PackInfo = PackFixtures.info(manifest = manifest, state = state)

    private fun marker(
        pack: String = "demo.pack",
        task: String = "tick",
        cron: String = "*/15 * * * *",
    ): String = GSON.toJson(PackTaskMarker(pack = pack, task = task, cron = cron))

    private fun taskId(pack: String = "demo.pack", task: String = "tick"): String =
        "pack_task:$pack:$task"

    @Test
    fun `cron the host cannot schedule becomes a visible stopped red card`() {
        val plan = PackTaskProjection.plan(
            listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "*/0 * * * *"))))),
            emptyList(),
        )

        val row = plan.upserts.single()
        assertFalse(row.enable)
        assertEquals("*/0 * * * *", row.cron)
        assertTrue(row.lastError!!.contains("[MANIFEST_INVALID]"))
        assertTrue(row.lastLog!!.contains("无法被宿主调度解析"))
    }

    @Test
    fun `impossible calendar schedule is a red card`() {
        val plan = PackTaskProjection.plan(
            listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "0 0 31 2 *"))))),
            emptyList(),
        )

        val row = plan.upserts.single()
        assertFalse(row.enable)
        assertTrue(row.lastError!!.contains("[MANIFEST_INVALID]"))
    }

    @Test
    fun `a broken cron fixed by the pack stays stopped until the user re-enables it`() {
        val broken = PackTaskProjection.plan(
            listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "*/0 * * * *"))))),
            emptyList(),
        ).upserts.single()

        val fixed = PackTaskProjection.plan(
            listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "0 8 * * *"))))),
            listOf(broken),
        ).upserts.single()

        assertEquals("0 8 * * *", fixed.cron)
        assertFalse(fixed.enable)
    }

    @Test
    fun `stopped projected row is not due while an enabled row is`() {
        val enabled = PackTaskProjection.plan(listOf(info()), emptyList()).upserts.single()
        val stopped = enabled.copy(enable = false)
        val utc = ZoneId.of("UTC")
        val now = ZonedDateTime.of(2026, 6, 1, 12, 3, 0, 0, utc)
            .toInstant()
            .toEpochMilli()

        assertTrue(
            AutoTaskSchedulePolicy.dueRules(listOf(enabled), now, utc)
                .any { it.id == enabled.id },
        )
        assertTrue(AutoTaskSchedulePolicy.dueRules(listOf(stopped), now, utc).isEmpty())
    }

    @Test
    fun `no packs and no rows produce an empty plan`() {
        assertTrue(PackTaskProjection.plan(emptyList(), emptyList()).isEmpty)
    }

    @Test
    fun `declared task is projected with the reserved id and host name`() {
        val plan = PackTaskProjection.plan(listOf(info()), emptyList())

        val row = plan.upserts.single()
        assertEquals(taskId(), row.id)
        assertEquals("Demo Pack · tick", row.name)
        assertEquals("*/15 * * * *", row.cron)
        assertTrue(row.enable)
        assertEquals("pack:demo.pack", row.comment)
        assertEquals("pack_task", markerOf(row.script).type)
        assertEquals("*/15 * * * *", markerOf(row.script).cron)
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `existing stopped row keeps its switch state`() {
        val declared = TaskSpec("tick", "add", "*/15 * * * *")
        val previous = AutoTaskRule(
            id = taskId(),
            name = "Demo Pack · tick",
            enable = false,
            cron = declared.cron,
            script = marker(cron = declared.cron),
        )

        val plan = PackTaskProjection.plan(listOf(info(manifest(tasks = listOf(declared)))), listOf(previous))

        assertTrue(plan.upserts.isEmpty())
        assertTrue(plan.deletes.isEmpty())
    }

    @Test
    fun `user edited cron is preserved when the manifest cron changes`() {
        val previous = AutoTaskRule(
            id = taskId(),
            name = "Demo Pack · tick",
            enable = true,
            cron = "0 3 * * *",
            script = marker(cron = "*/15 * * * *"),
        )

        val row = PackTaskProjection
            .plan(
                listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "0 8 * * *"))))),
                listOf(previous),
            )
            .upserts
            .single()

        assertEquals("0 3 * * *", row.cron)
        assertEquals("0 8 * * *", markerOf(row.script).cron)
    }

    @Test
    fun `unchanged row with a user cron is not rewritten`() {
        val previous = AutoTaskRule(
            id = taskId(),
            name = "Demo Pack · tick",
            enable = true,
            cron = "0 3 * * *",
            script = marker(cron = "*/15 * * * *"),
        )

        val plan = PackTaskProjection.plan(listOf(info()), listOf(previous))

        assertTrue(plan.upserts.isEmpty())
        assertEquals("0 3 * * *", previous.cron)
    }

    @Test
    fun `manifest cron change updates an untouched row`() {
        val previous = AutoTaskRule(
            id = taskId(),
            name = "Demo Pack · tick",
            enable = true,
            cron = "*/15 * * * *",
            script = marker(cron = "*/15 * * * *"),
        )

        val row = PackTaskProjection
            .plan(
                listOf(info(manifest(tasks = listOf(TaskSpec("tick", "add", "0 8 * * *"))))),
                listOf(previous),
            )
            .upserts
            .single()

        assertEquals("0 8 * * *", row.cron)
    }

    @Test
    fun `disabled pack keeps its projected rows for the execution gate`() {
        val enabled = info()
        val row = PackTaskProjection.plan(listOf(enabled), emptyList()).upserts.single()

        val plan = PackTaskProjection.plan(listOf(enabled.copy(state = PackState.DISABLED)), listOf(row))

        assertTrue(plan.isEmpty)
    }

    @Test
    fun `uninstalled pack deletes its projected rows`() {
        val row = PackTaskProjection.plan(listOf(info()), emptyList()).upserts.single()

        val plan = PackTaskProjection.plan(emptyList(), listOf(row))

        assertEquals(listOf(taskId()), plan.deletes)
        assertTrue(plan.upserts.isEmpty())
    }

    @Test
    fun `removed task deletes only that row`() {
        val row = PackTaskProjection.plan(listOf(info()), emptyList()).upserts.single()
        val other = AutoTaskRule(id = "user-task", name = "User", cron = "* * * * *", script = "1")

        val plan = PackTaskProjection.plan(
            listOf(info(manifest(tasks = listOf(TaskSpec("other", "add", "0 * * * *"))))),
            listOf(row, other),
        )

        assertEquals(listOf(taskId()), plan.deletes)
        assertEquals(taskId(task = "other"), plan.upserts.single().id)
    }

    @Test
    fun `user rows are never touched`() {
        val userRow = AutoTaskRule(id = "user-task", name = "User", cron = "* * * * *", script = "1")

        val withPack = PackTaskProjection.plan(listOf(info()), listOf(userRow))
        assertTrue(withPack.deletes.isEmpty())
        assertEquals(listOf(taskId()), withPack.upserts.map { it.id })

        val withoutPack = PackTaskProjection.plan(emptyList(), listOf(userRow))
        assertTrue(withoutPack.isEmpty)
    }

    @Test
    fun `pack tasks are projected in stable pack id order`() {
        val first = info(manifest(id = "aaa.pack", name = "A"))
        val second = info(manifest(id = "zzz.pack", name = "Z"))

        val ids = PackTaskProjection.plan(listOf(second, first), emptyList()).upserts.map { it.id }

        assertEquals(listOf("pack_task:aaa.pack:tick", "pack_task:zzz.pack:tick"), ids)
    }

    @Test
    fun `pack task ids parse strictly`() {
        assertEquals(
            PackTaskIdentity(packId, "tick"),
            PackTaskId.parse("pack_task:demo.pack:tick"),
        )
        assertNull(PackTaskId.parse("pack_task:demo.pack"))
        assertNull(PackTaskId.parse("pack_task::tick"))
        assertNull(PackTaskId.parse("pack_task:demo.pack:"))
        assertNull(PackTaskId.parse("pack_task:Bad:PACK:tick"))
        assertNull(PackTaskId.parse("task-id"))
        assertFalse(PackTaskId.isPackTaskId("task-id"))
    }

    private fun markerOf(script: String?): PackTaskMarker =
        requireNotNull(GSON.fromJsonObject<PackTaskMarker>(script).getOrNull())
}