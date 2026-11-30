package io.legado.app.help.pack

import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackUi
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
import io.legado.pack.registry.RegistrationResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * 前台挂载即时撤销的时序（批一复核问题2）：通知必须由已发布的 UI 快照
 * 触发，并异步投递到主线程。这里用注入的投递器把“发布完成后、主线程
 * 回调执行前”的交错固定下来，不依赖线程调度。
 */
class PackUiMountObserverTest {

    private lateinit var registry: PackRegistry

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-ui-observer").toFile()
        registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED)
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = FakePackManager(),
            registry = registry,
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
    }

    @After
    fun tearDown() {
        PackUiMountObserver.resetForTest()
        PackHost.resetForTest()
    }

    private fun registration(): PackRegistration {
        val manifest = PackFixtures.manifest().copy(
            capabilities = PackFixtures.manifest().capabilities + PackCapability.UI,
            ui = PackUi(bars = listOf(PackUiSpec.Bar("bar-find", "发现", "add"))),
        )
        return PackRegistration(PackRef(manifest.id, PackFixtures.revision, 1L), manifest)
    }

    @Test
    fun `notifications are delivered only after the ui snapshot is published`() {
        val pending = ArrayDeque<() -> Unit>()
        PackUiMountObserver.installDispatcherForTest { pending.addLast(it) }
        val observedVersions = mutableListOf<Long>()
        val observedBars = mutableListOf<Int>()
        PackUiMountObserver.addListener {
            val snapshot = PackUiMounts.snapshot()
            observedVersions += snapshot.version
            observedBars += snapshot.byKind(PackUiKind.BAR).size
        }
        // 首次订阅只投递一次当前（空）快照，且尚未执行
        assertEquals(1, pending.size)
        assertTrue(observedVersions.isEmpty())

        val applied = registry.replaceAll(listOf(registration())) as RegistrationResult.Applied

        // 回调仍在“主线程队列”里，但 UI 快照已经先发布：此刻读取必是新版本
        assertEquals(2, pending.size)
        assertEquals(applied.snapshot.version, PackUiMounts.snapshot().version)
        assertEquals(1, PackUiMounts.snapshot().byKind(PackUiKind.BAR).size)

        while (pending.isNotEmpty()) pending.removeFirst().invoke()
        assertEquals(
            listOf(applied.snapshot.version, applied.snapshot.version),
            observedVersions,
        )
        assertEquals(listOf(1, 1), observedBars)
    }

    @Test
    fun `uninstall callback cannot consume the pre-uninstall snapshot`() {
        val pending = ArrayDeque<() -> Unit>()
        PackUiMountObserver.installDispatcherForTest { pending.addLast(it) }
        val observed = mutableListOf<Pair<Long, Int>>()
        PackUiMountObserver.addListener {
            val snapshot = PackUiMounts.snapshot()
            observed += snapshot.version to snapshot.byKind(PackUiKind.BAR).size
        }
        registry.replaceAll(listOf(registration()))
        while (pending.isNotEmpty()) pending.removeFirst().invoke()
        val installedVersion = PackUiMounts.snapshot().version

        registry.replaceAll(emptyList())

        // 卸载发布完成：UI 快照版本前进、挂载消失，然后才轮到主线程回调。
        // 旧实现作为注册表 sink 可能先于 UI 快照发布执行，读到
        // “版本未变 + 旧挂载”而直接 return，页面/发现栏继续显示。
        assertEquals(installedVersion + 1, PackUiMounts.snapshot().version)
        assertEquals(0, PackUiMounts.snapshot().byKind(PackUiKind.BAR).size)
        assertTrue(pending.isNotEmpty())

        while (pending.isNotEmpty()) pending.removeFirst().invoke()
        assertEquals(0, observed.last().second)
        assertEquals(PackUiMounts.snapshot().version, observed.last().first)
    }
}