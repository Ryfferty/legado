package io.legado.app.help.pack

import io.legado.app.data.entities.AutoTaskRule
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import io.legado.pack.api.TaskSpec
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * 包任务执行门与调用契约：
 * * 非保留 id 返回 null，原脚本路径完全不受影响；
 * * 包必须安装且 ENABLED/BROKEN，DISABLED/NEEDS_RESTART 是显式红牌且不调用包；
 * * 调用固定为 `PackCaller.Host` + `DirectCommand(task.command)` + `argJson=""`；
 * * 包返回错误按既有错误码进入 lastError 文本。
 *
 * 这里用 FakePackManager 验证准入与参数；真实超时/配额/红牌由包 worker 与
 * 波二的设备定时包验收，不在本轮 JVM 自测声明内。
 */
class PackTaskRunnerTest {

    private lateinit var manager: FakePackManager
    private val diagnostics = mutableListOf<String>()
    private var recorded: PackInvocation? = null

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-task-runner").toFile()
        manager = FakePackManager()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        PackTaskRunner.installDiagnosticsForTest { message, _ ->
            diagnostics += message
        }
    }

    @After
    fun tearDown() {
        PackTaskRunner.installDiagnosticsForTest(null)
        PackHost.resetForTest()
    }

    private fun manifest(
        tasks: List<TaskSpec> = listOf(TaskSpec("tick", "add", "*/15 * * * *")),
    ): PackManifest = PackFixtures.manifest().copy(
        capabilities = PackFixtures.manifest().capabilities + PackCapability.SCHEDULER,
        tasks = tasks,
    )

    private fun info(
        manifest: PackManifest = manifest(),
        state: PackState = PackState.ENABLED,
    ): PackInfo = PackFixtures.info(manifest = manifest, state = state)

    private fun task(id: String = "pack_task:demo.pack:tick"): AutoTaskRule = AutoTaskRule(
        id = id,
        name = "Demo Pack · tick",
        cron = "*/15 * * * *",
        script = """{"type":"pack_task"}""",
    )

    @Test
    fun `non pack task ids are left to the legacy script path`() = runBlocking {
        val result = PackTaskRunner.run(task(id = "task-id"), persist = false)

        assertNull(result)
        assertNull(manager.lastBlockingInvocation)
    }

    @Test
    fun `successful run invokes the declared command as host direct command`() = runBlocking {
        manager.add(info())
        manager.resultFactory = { invocation ->
            recorded = invocation
            PackResult.ok("task", """{"done":true}""", 5L)
        }

        val result = PackTaskRunner.run(task(), persist = false)

        assertTrue(result!!.success)
        assertEquals("""{"done":true}""", result.result)
        assertTrue(result.log.contains("[OK]"))
        val invocation = requireNotNull(recorded)
        assertEquals(PackFixtures.ref(), invocation.expectedRef)
        assertEquals(PackEntryPoint.DirectCommand("add"), invocation.entry)
        assertEquals(PackCaller.Host, invocation.caller)
        assertEquals("", invocation.argJson)
        assertTrue(diagnostics.single().contains("completed"))
    }

    @Test
    fun `broken pack is admitted so a successful run can self heal`() = runBlocking {
        manager.add(info(state = PackState.BROKEN))

        val result = PackTaskRunner.run(task(), persist = false)

        assertTrue(result!!.success)
    }

    @Test
    fun `disabled pack is a red card and never invokes the pack`() = runBlocking {
        manager.add(info(state = PackState.DISABLED))

        val result = PackTaskRunner.run(task(), persist = false)

        assertFalse(result!!.success)
        assertTrue(result.error!!.contains("PACK_DISABLED"))
        assertNull(manager.lastBlockingInvocation)
        assertTrue(diagnostics.single().contains("failed"))
    }

    @Test
    fun `needs restart pack is an explicit failure`() = runBlocking {
        manager.add(info(state = PackState.NEEDS_RESTART))

        val result = PackTaskRunner.run(task(), persist = false)

        assertFalse(result!!.success)
        assertTrue(result.error!!.contains("NEEDS_RESTART"))
        assertNull(manager.lastBlockingInvocation)
    }

    @Test
    fun `uninstalled pack is a red card`() = runBlocking {
        val result = PackTaskRunner.run(task(), persist = false)

        assertFalse(result!!.success)
        assertTrue(result.error!!.contains("PACK_NOT_FOUND"))
    }

    @Test
    fun `task removed from the manifest is a red card`() = runBlocking {
        manager.add(info(manifest(tasks = emptyList())))

        val result = PackTaskRunner.run(task(), persist = false)

        assertFalse(result!!.success)
        assertTrue(result.error!!.contains("COMMAND_NOT_FOUND"))
        assertNull(manager.lastBlockingInvocation)
    }

    @Test
    fun `pack error keeps its stable code in the stored failure`() = runBlocking {
        manager.add(info())
        manager.resultFactory = {
            PackResult.failure(
                "task",
                PackDiagnostic(PackErrorCode.TIMEOUT, "pack call timed out"),
                10L,
            )
        }

        val result = PackTaskRunner.run(task(), persist = false)

        assertFalse(result!!.success)
        assertTrue(result.error!!.contains("[TIMEOUT] pack call timed out"))
    }
}