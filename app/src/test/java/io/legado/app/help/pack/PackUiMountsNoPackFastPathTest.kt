package io.legado.app.help.pack

import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 无包快速路径（[PackHost.mayHaveInstalledPacks]）的 JVM 契约（终局复核
 * 第 3 轮问题 3）：磁盘上没有任何包目录时，界面挂载首访
 * （[PackUiMounts.awaitSnapshot]，发现页/阅读页/扩展页面的共同入口）不
 * 构造、不访问包管理器——DefaultPackManager 构造即创建 packs 根目录并
 * 执行磁盘恢复扫描；根目录未出现即证明 manager 从未被构造。包目录出现
 * 后见证翻转放行，恢复照常发生，不影响正常挂载初始化。
 */
class PackUiMountsNoPackFastPathTest {

    private lateinit var root: File
    private lateinit var packsRoot: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pack-ui-no-pack").toFile()
        packsRoot = File(root, "packs")
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = null,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
    }

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    @Test
    fun `await snapshot stays empty without touching the manager`() {
        // 未装扩展进入宿主界面（发现页首刷/阅读页首访）与原版一致：
        // 不构造 manager、不做目录扫描，快照恒为空。
        val snapshot = runBlocking { PackUiMounts.awaitSnapshot() }
        assertTrue(snapshot.entries.isEmpty())
        // manager 构造期的第一件事是 ensureRoot() 创建 packs 根目录；
        // 目录未出现即证明 manager 从未被构造、list() 从未被调用。
        assertFalse(packsRoot.exists())
    }

    @Test
    fun `disk witness flips when a pack directory appears`() {
        assertFalse(PackHost.mayHaveInstalledPacks())
        packsRoot.mkdirs()
        File(packsRoot, ".host").mkdirs()
        // 宿主隐藏目录（.host 等）不算包：全部卸载后的残留仍视为无包。
        assertFalse(PackHost.mayHaveInstalledPacks())
        File(packsRoot, "demo.pack").mkdirs()
        assertTrue(PackHost.mayHaveInstalledPacks())
        // 见证只读目录，不会构造 manager（否则 current.json 一类的恢复
        // 产物会出现在包目录里）。
        assertFalse(File(packsRoot, "demo.pack").resolve("current.json").exists())
    }

    @Test
    fun `a leftover pack directory still initializes the manager`() {
        // 见证为真时首访照常走 manager 恢复：杂项目录不构成有效安装，
        // 注册表为空、快照为空，但 manager 已按正常路径初始化（目录由
        // ensureRoot() 保持存在）。
        packsRoot.mkdirs()
        File(packsRoot, "demo.pack").mkdirs()
        val snapshot = runBlocking { PackUiMounts.awaitSnapshot() }
        assertTrue(snapshot.entries.isEmpty())
        assertTrue(packsRoot.isDirectory)
    }
}
