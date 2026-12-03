package io.legado.app.help.pack

import io.legado.pack.api.PackGrant
import io.legado.pack.api.ToolSpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 项 14 开发目录监听的忙碌期行为断言:
 *
 * * 稳定变化只有在接收方([PackDevFolderWatcher.canAcceptChange])可接受时才
 *   触发回调并推进 baseline;
 * * 接收方忙碌时出现的变化不得被消费: 空闲后的下一轮轮询必须补触发,
 *   且只触发一次;
 * * 忙碌期间目录改回已安装内容时, 该变化被正确丢弃, 不产生多余重载。
 *
 * 这里直接驱动指纹轮询, 不依赖线程时序; 真实重载行为由
 * PackDevFolderStagerTest 用真实管理器覆盖。
 */
class PackDevFolderWatcherTest {

    private val workDir: File = Files.createTempDirectory("pack-dev-watcher").toFile()

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun `a stable change while the receiver is busy is not consumed and is retried`() {
        val root = sourceFolder("v1\n")
        var accepting = false
        var reloads = 0
        val watcher = PackDevFolderWatcher(
            fingerprint = { PackDevFolderFingerprint.ofFileTree(root) },
            onChanged = { reloads++ },
            canAcceptChange = { accepting },
            pollIntervalMs = 60_000,
        )
        watcher.start(PackDevFolderFingerprint.ofFileTree(root))
        try {
            File(root, "main.js").writeText("v2\n")

            // 第一次只记录候选指纹, 第二次稳定; 接收方忙碌时不得消费。
            assertFalse(watcher.pollOnce())
            assertFalse("接收方忙碌时不得触发重载", watcher.pollOnce())
            assertFalse("忙碌状态持续时仍不得触发", watcher.pollOnce())
            assertEquals("忙碌期间不得推进 baseline", 0, reloads)

            accepting = true
            assertTrue("接收方空闲后必须补触发同一次稳定变化", watcher.pollOnce())
            assertEquals(1, reloads)
            // 成功接收后才确认 baseline: 同一内容不再重复触发。
            assertFalse(watcher.pollOnce())
            assertEquals(1, reloads)
        } finally {
            watcher.close()
        }
    }

    @Test
    fun `reverting a deferred change back to baseline produces no reload`() {
        val root = sourceFolder("v1\n")
        var accepting = false
        var reloads = 0
        val watcher = PackDevFolderWatcher(
            fingerprint = { PackDevFolderFingerprint.ofFileTree(root) },
            onChanged = { reloads++ },
            canAcceptChange = { accepting },
            pollIntervalMs = 60_000,
        )
        watcher.start(PackDevFolderFingerprint.ofFileTree(root))
        try {
            File(root, "main.js").writeText("v2\n")
            assertFalse(watcher.pollOnce())
            assertFalse(watcher.pollOnce())

            // 忙碌期间恢复为已安装内容: 待处理变化应被清除。
            File(root, "main.js").writeText("v1\n")
            accepting = true
            assertFalse(watcher.pollOnce())
            assertEquals(0, reloads)
        } finally {
            watcher.close()
        }
    }

    @Test
    fun `stable change is delivered exactly once when the receiver always accepts`() {
        val root = sourceFolder("v1\n")
        var reloads = 0
        val watcher = PackDevFolderWatcher(
            fingerprint = { PackDevFolderFingerprint.ofFileTree(root) },
            onChanged = { reloads++ },
            pollIntervalMs = 60_000,
        )
        watcher.start(PackDevFolderFingerprint.ofFileTree(root))
        try {
            File(root, "main.js").writeText("v2\n")
            assertFalse(watcher.pollOnce())
            assertTrue(watcher.pollOnce())
            assertEquals(1, reloads)
            assertFalse(watcher.pollOnce())
            assertEquals(1, reloads)
        } finally {
            watcher.close()
        }
    }

    /**
     * 自动重载的 grant 合并规则: 工具许可只能来自当前安装仍然声明的工具。
     * 当前安装没有 MCP 工具时, 旧 grant 的写工具许可必须整体作废, 不能
     * 借自动重载复活; 声明的写工具取宿主当前开关, 读工具维持上次确认。
     */
    @Test
    fun `reload grant follows the currently declared tool set`() {
        val grant = PackGrant(
            "b".repeat(64),
            toolPermissions = mapOf("demo_write" to true, "demo_read" to true),
            routePermissions = mapOf("echo" to true),
        )

        val noTools = mergeReloadGrant(grant, emptyList())
        assertFalse("当前安装无 MCP 工具时不得沿用旧写授权", noTools.permitsTool("demo_write"))
        assertFalse("当前安装无 MCP 工具时不得沿用旧读授权", noTools.permitsTool("demo_read"))
        assertEquals("权限哈希不能被工具裁剪改变", grant.permissionHash, noTools.permissionHash)
        assertTrue("路由授权与工具清单无关, 原样保留", noTools.permitsRoute("echo"))

        val declared = listOf(
            PackHost.PackToolStatus(
                ToolSpec("demo_write", "write_demo", isWrite = true),
                writeEnabled = false,
            ),
            PackHost.PackToolStatus(
                ToolSpec("demo_read", "read_demo"),
                writeEnabled = false,
            ),
        )
        val merged = mergeReloadGrant(grant, declared)
        assertFalse("宿主已关闭的写工具不得被旧 grant 复活", merged.permitsTool("demo_write"))
        assertTrue("已声明的读工具维持上次确认", merged.permitsTool("demo_read"))

        val writeOn = mergeReloadGrant(
            grant,
            listOf(
                PackHost.PackToolStatus(
                    ToolSpec("demo_write", "write_demo", isWrite = true),
                    writeEnabled = true,
                ),
            ),
        )
        assertTrue("宿主当前开启的写工具可以继续授权", writeOn.permitsTool("demo_write"))
        assertFalse("旧清单里未再声明的工具不得沿用", writeOn.permitsTool("demo_read"))
    }

    private fun sourceFolder(body: String): File =
        File(workDir, "src-${System.nanoTime()}").apply {
            mkdirs()
            File(this, "main.js").writeText(body)
        }
}