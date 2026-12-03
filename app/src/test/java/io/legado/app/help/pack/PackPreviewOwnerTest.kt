package io.legado.app.help.pack

import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackLibVersion
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

/**
 * 项 13/14 预览 token 生命周期的真实文件系统断言:
 *
 * * prepareImport 已发布 `.staging/<token>` 后页面退出, [PackPreviewOwner.dispose]
 *   必须把 token 交还管理器并删除暂存, 不能等一小时 TTL/容量淘汰;
 * * prepare 在页面销毁后才完成时, 所有权登记被拒绝, 调用方立即丢弃;
 * * 丢弃后 token 失效, 提交被拒绝, 不会读到残留暂存。
 *
 * 管理器与暂存器都是 modules:pack 的真实实现, 不依赖 Android/Robolectric。
 */
class PackPreviewOwnerTest {

    private lateinit var workDir: File
    private lateinit var packsRoot: File
    private lateinit var registry: PackRegistry
    private lateinit var manager: DefaultPackManager

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("pack-preview-owner").toFile()
        packsRoot = File(workDir, "packs")
        registry = PackRegistry()
        manager = DefaultPackManager(
            FakePackHostEnvironment(
                packsRoot = packsRoot,
                frameworkPackLibVersion = PackLibVersion(1, 0, 0),
            ),
            registry,
        )
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
        runCatching { workDir.deleteRecursively() }
    }

    @Test
    fun `page exit discards the owned preview staging with no residue`() = runBlocking {
        val preview = prepare()
        val staging = stagingDir(preview.token)
        assertTrue("预览阶段应已创建 .staging/<token>", staging.isDirectory)

        val owner = PackPreviewOwner(discard = { token -> manager.discardImport(token) })
        assertTrue(owner.register(preview.token))
        // 模拟 onCleared: 此时 viewModelScope 已取消, dispose 用独立作用域回收。
        owner.dispose()?.join()

        assertFalse("页面退出后 .staging/<token> 必须消失", staging.exists())
        assertTrue("不应残留任何暂存", staging.parentFile?.listFiles().isNullOrEmpty())
        // token 已失效: 提交必须被拒绝, 而不是读到残留暂存或触发安装。
        try {
            manager.commitImport(preview.token, PackGrant(preview.permissionHash))
            fail("expected INVALID_REQUEST after page exit discard")
        } catch (e: PackException) {
            assertEquals(PackErrorCode.INVALID_REQUEST, e.diagnostic.code)
        }
        assertTrue(manager.list().isEmpty())
    }

    @Test
    fun `prepare finishing after page disposal is rejected and reclaimed immediately`() =
        runBlocking {
            val preview = prepare()
            val staging = stagingDir(preview.token)
            val owner = PackPreviewOwner(discard = { token -> manager.discardImport(token) })
            // 页面先销毁, prepare 之后才带着 token 回来。
            owner.dispose()

            assertFalse("页面销毁后不得再登记新预览", owner.register(preview.token))
            // prepareImportBlocking 在 NonCancellable 中丢弃该 token 后继续传播取消。
            owner.discardNow(preview.token)

            assertFalse("后到的预览也必须立即回收", staging.exists())
            assertTrue("不应残留任何暂存", staging.parentFile?.listFiles().isNullOrEmpty())
        }

    private suspend fun prepare(): ImportPreview {
        val root = File(workDir, "src").apply { mkdirs() }
        File(root, "pack.json").writeText(manifestJson())
        File(root, "main.js").writeText("// main\n")
        val staged = PackDevFolderStager.stageDirectory(root, File(workDir, "preview.zip"))
        return FileInputStream(staged.archive).use { manager.prepareImport(it) }
    }

    private fun stagingDir(token: String): File =
        File(File(packsRoot, "$PACK_ID/.staging"), token)

    private fun manifestJson(): String = """
        {
            "schemaVersion": 1,
            "id": "$PACK_ID",
            "name": "Preview Owner Demo",
            "version": "1.0.0",
            "versionCode": 1,
            "packLib": ">=1.0.0 <2.0.0",
            "description": "preview owner lifecycle",
            "capabilities": ["SOURCE_COMMANDS"],
            "components": [{"id": "main", "type": "js", "entry": "main.js"}],
            "commands": [{"name": "hello", "component": "main", "source": true}]
        }
    """.trimIndent()

    private companion object {
        const val PACK_ID = "preview-owner-demo"
    }
}