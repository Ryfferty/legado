package io.legado.app.help.pack

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackId
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackUi
import io.legado.pack.api.PackUiSpec
import io.legado.pack.api.RevisionId
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
import io.legado.pack.registry.RegistrationResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * 渲染时 PackRef 编码与交互期校验（批一复核问题4）：
 * 陈旧界面（升级/卸载重装后 ref 已变化）必须被 resolveRenderedMount 拒绝，
 * 不得重定向到新注册的同 id 条目（docs/pack-spec.md §12 挂载语义）。
 */
class PackUiMountsRefGuardTest {

    private lateinit var registry: PackRegistry
    private lateinit var manager: FakePackManager

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-ui-ref-guard").toFile()
        registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED)
        manager = FakePackManager()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = registry,
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
    }

    @After
    fun tearDown() {
        PackHost.resetForTest()
    }

    private fun uiManifest() = PackFixtures.manifest().copy(
        capabilities = PackFixtures.manifest().capabilities + PackCapability.UI,
        ui = PackUi(
            buttons = listOf(PackUiSpec.Button("btn-open", "打开", "add")),
            pages = listOf(PackUiSpec.Page("page-form", "表单", command = "add")),
        ),
    )

    private fun register(ref: PackRef, manifest: PackManifest = uiManifest()) {
        val applied = registry.replaceAll(listOf(PackRegistration(ref, manifest)))
        require(applied is RegistrationResult.Applied) { "测试注册必须成功" }
    }

    @Test
    fun `resolve accepts the ref it was rendered with and rejects newer revisions`() {
        val packId = PackId.require("demo.pack")
        register(PackRef(packId, PackFixtures.revision, epoch = 1L))
        val rendered = PackUiMounts.findMount("demo.pack", "btn-open")!!
        val encoded = PackUiMounts.encodeMountRef(rendered)
        assertEquals(rendered, PackUiMounts.resolveRenderedMount(encoded))

        // 升级: 同 id 包产生新 revision 与新 epoch
        val upgraded = PackRef(
            packId,
            RevisionId.require("b".repeat(64)),
            epoch = 2L,
        )
        register(upgraded)
        val current = PackUiMounts.findMount("demo.pack", "btn-open")!!
        assertNotEquals(rendered.ref, current.ref)

        // 旧界面的编码失效: 不重定向到新注册
        assertNull(PackUiMounts.resolveRenderedMount(encoded))
        // 新界面的编码可用
        assertEquals(current, PackUiMounts.resolveRenderedMount(PackUiMounts.encodeMountRef(current)))
    }

    @Test
    fun `resolve rejects uninstalled mounts and malformed encodings`() {
        register(PackRef(PackId.require("demo.pack"), PackFixtures.revision, epoch = 1L))
        val encoded = PackUiMounts.encodeMountRef(
            PackUiMounts.findMount("demo.pack", "btn-open")!!
        )

        // 卸载: 条目随注册快照消失
        registry.replaceAll(emptyList())
        assertNull(PackUiMounts.resolveRenderedMount(encoded))

        // 格式拒绝: 段数不对、epoch 非数字、未挂载的 uiId
        assertNull(PackUiMounts.resolveRenderedMount("not-encoded"))
        assertNull(PackUiMounts.resolveRenderedMount(""))
        assertNull(PackUiMounts.resolveRenderedMount("demo.pack|btn-open"))
        assertNull(PackUiMounts.resolveRenderedMount("demo.pack|btn-open|abc|1"))
        assertNull(PackUiMounts.resolveRenderedMount("demo.pack|btn-open|${"a".repeat(64)}|not-a-number"))
        assertNull(PackUiMounts.resolveRenderedMount("demo.pack|missing|${"a".repeat(64)}|1"))
        assertNull(PackUiMounts.resolveRenderedMount("unknown.pack|btn-open|${"a".repeat(64)}|1"))
    }

    @Test
    fun `page network policy only follows the rendered ref and fails closed`() {
        val packId = PackId.require("demo.pack")
        val ref = PackRef(packId, PackFixtures.revision, epoch = 1L)
        val allow = NetworkPolicy.Allowlist(
            listOf(DomainPattern.require("api.example.com")),
        )
        val manifest = uiManifest().copy(network = allow)
        register(ref, manifest)
        manager.add(PackFixtures.info(manifest = manifest, epoch = 1L))

        val entry = PackUiMounts.findMount("demo.pack", "btn-open")!!
        assertEquals(allow, PackUiMounts.networkPolicy(entry))

        // 升级竞态: 管理器已是新 epoch, 界面仍持旧 ref —— 不得继承新修订的声明
        manager.add(PackFixtures.info(manifest = manifest, epoch = 2L))
        assertEquals(NetworkPolicy.None, PackUiMounts.networkPolicy(entry))

        // 包不在管理器: fail-closed 到 None, 不按包 id 猜声明
        manager.infos.clear()
        assertEquals(NetworkPolicy.None, PackUiMounts.networkPolicy(entry))
    }

    @Test
    fun `encoding keeps four unambiguous pipe segments`() {
        register(PackRef(PackId.require("demo.pack"), PackFixtures.revision, epoch = 7L))
        val entry = PackUiMounts.findMount("demo.pack", "btn-open")!!

        val encoded = PackUiMounts.encodeMountRef(entry)
        assertEquals(4, encoded.split('|').size)
        assertEquals("demo.pack", encoded.substringBefore('|'))
        assertEquals("7", encoded.substringAfterLast('|'))
        assertEquals(
            entry.ref.revision.value,
            encoded.split('|')[2],
        )
    }
}
