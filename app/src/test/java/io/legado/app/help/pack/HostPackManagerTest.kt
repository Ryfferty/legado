package io.legado.app.help.pack

import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackState
import io.legado.pack.api.RevisionId
import io.legado.pack.api.ToolSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

class HostPackManagerTest {

    @Test
    fun `uninstall and disable revoke persisted write grants`() = runBlocking {
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val info = PackFixtures.info(manifest)
        val manager = FakePackManager(listOf(info))
        val store = PackToolPermissionStore(
            Files.createTempDirectory("host-pack-manager").resolve("grants.json").toFile()
        )
        val host = HostPackManager(manager, store)
        val ref = PackFixtures.ref(manifest)

        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))
        host.uninstall(PackFixtures.packId)
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))

        manager.add(info)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))
        val disabled = host.setEnabled(PackFixtures.packId, false)
        assertFalse(disabled.isError)
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
    }

    @Test
    fun `commitImport seeds write grants from the confirmed import selection`() = runBlocking {
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val staleGrantInfo = PackFixtures.info(manifest, epoch = 1)
        val importedInfo = PackFixtures.info(manifest, epoch = 2)
        val manager = FakePackManager()
        val store = PackToolPermissionStore(
            Files.createTempDirectory("host-pack-import").resolve("grants.json").toFile()
        )
        val host = HostPackManager(manager, store)

        // A grant left over from an earlier install of the same pack id must
        // not survive a re-import, checked selection or not.
        assertTrue(store.setWriteToolEnabled(staleGrantInfo.ref, manifest, "demo_write", true))

        // Import dialog with the write tool left unchecked: nothing is granted.
        manager.enqueueImport(importedInfo)
        val unchecked = host.commitImport("token-unchecked", PackGrant("a".repeat(64)))
        assertEquals(importedInfo, unchecked)
        assertEquals(importedInfo, manager.info(PackFixtures.packId))
        assertFalse(store.isWriteToolEnabled(staleGrantInfo.ref, manifest, "demo_write"))
        assertFalse(store.isWriteToolEnabled(importedInfo.ref, manifest, "demo_write"))

        // Re-import with the write tool checked: the grant is seeded on.
        manager.enqueueImport(importedInfo)
        host.commitImport(
            "token-checked",
            PackGrant("a".repeat(64), toolPermissions = mapOf("demo_write" to true)),
        )
        assertTrue(store.isWriteToolEnabled(importedInfo.ref, manifest, "demo_write"))
    }

    @Test
    fun `a failing grants-file write does not revive a revoked grant after reinstall and restart`() =
        runBlocking {
            val root = Files.createTempDirectory("host-pack-revoke")
            val grantsFile = root.resolve("grants.json").toFile()
            val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
            // Identical content reinstalled after an uninstall: the framework
            // restarts the admission epoch at 1, so revision, epoch and
            // permission digest all repeat.
            val firstInstall = PackFixtures.info(manifest, epoch = 1)
            val secondInstall = PackFixtures.info(manifest, epoch = 1)
            val manager = FakePackManager()
            val store = PackToolPermissionStore(grantsFile)
            val host = HostPackManager(manager, store)

            manager.enqueueImport(firstInstall)
            host.commitImport(
                "token-first",
                PackGrant("a".repeat(64), toolPermissions = mapOf("demo_write" to true)),
            )
            assertTrue(store.isWriteToolEnabled(firstInstall.ref, manifest, "demo_write"))

            // The grants file can no longer be replaced: its atomic-write tmp
            // path is occupied by a directory. Only the revocation journal in
            // the separate file keeps working.
            val fault = Files.createDirectory(root.resolve("grants.json.tmp"))
            host.uninstall(PackFixtures.packId)
            assertFalse(store.isWriteToolEnabled(firstInstall.ref, manifest, "demo_write"))

            // Same content, write permission left unchecked in the import
            // dialog: nothing is seeded, and the revocation must not be lost.
            manager.enqueueImport(secondInstall)
            val reimported = host.commitImport("token-second", PackGrant("a".repeat(64)))
            assertEquals(secondInstall, reimported)
            assertFalse(store.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"))

            // Process restart: the stale entry is still in the grants file,
            // but its generation is not newer than the durable journal.
            Files.delete(fault)
            val restarted = PackToolPermissionStore(grantsFile)
            assertFalse(restarted.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"))
            assertTrue(restarted.snapshot().isEmpty())

            // Fail closed does not mean bricked: an explicit authorization
            // after the restart grants a fresh generation.
            assertTrue(
                restarted.setWriteToolEnabled(secondInstall.ref, manifest, "demo_write", true)
            )
            assertTrue(restarted.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"))
        }

    @Test
    fun `uninstall attaches a red card when no durable revocation is possible`() = runBlocking {
        val root = Files.createTempDirectory("host-pack-revoke-undurable")
        val grantsFile = root.resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val info = PackFixtures.info(manifest, epoch = 1)
        val manager = FakePackManager(listOf(info))
        val store = PackToolPermissionStore(grantsFile)
        val host = HostPackManager(manager, store)
        assertTrue(store.setWriteToolEnabled(info.ref, manifest, "demo_write", true))

        // Break every durable channel: move the grants directory away and put
        // a regular file in its place, so the journal write, the grants write
        // and the destructive delete all fail.
        Files.move(root, root.parent.resolve(root.fileName.toString() + "-moved"))
        Files.createFile(root)

        val report = host.uninstall(PackFixtures.packId)
        assertEquals(PackErrorCode.IO_FAILED, report.failure?.code)
        assertNotNull(report.failure?.message)
        assertFalse(report.clean)
        // In-process fail closed: the revoked pack is denied until repaired.
        assertFalse(store.isWriteToolEnabled(info.ref, manifest, "demo_write"))
        // A retry (the reinstall path calls removePack again) still red-flags
        // instead of silently returning.
        try {
            store.removePack(PackFixtures.packId)
            fail("expected the undurable revocation to throw")
        } catch (expected: PackException) {
            assertEquals(PackErrorCode.IO_FAILED, expected.diagnostic.code)
        }
    }

    /**
     * 项 14 复核修复: 自动重载提交不按 grant 快照播种写工具。
     *
     * [HostPackManager.commitImportForReload] 的写授权来源是存储的当前状态:
     * grant 里写着开启、宿主实际已关闭的工具保持关闭（这是被复核指出的
     * 复活链路）; grant 里没勾、宿主实际开启的工具保持开启（反向不被重置）。
     * 与确认对话框路径的 [HostPackManager.commitImport]（按勾选播种, 已有
     * 用例覆盖）形成对照。真实并发交错由 PackDevFolderStagerTest 用可暂停
     * 的 prepare 覆盖; 这里钉住提交语义本身。
     */
    @Test
    fun `commitImportForReload migrates write grants from the live store, not the grant`() =
        runBlocking {
            val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
            val firstInstall = PackInfo(
                ref = PackFixtures.ref(manifest, epoch = 1, revision = RevisionId.require("a".repeat(64))),
                manifest = manifest,
                state = PackState.ENABLED,
                installedAtEpochMs = 1L,
            )
            val secondInstall = PackInfo(
                ref = PackFixtures.ref(manifest, epoch = 1, revision = RevisionId.require("b".repeat(64))),
                manifest = manifest,
                state = PackState.ENABLED,
                installedAtEpochMs = 2L,
            )
            val thirdInstall = PackInfo(
                ref = PackFixtures.ref(manifest, epoch = 1, revision = RevisionId.require("c".repeat(64))),
                manifest = manifest,
                state = PackState.ENABLED,
                installedAtEpochMs = 3L,
            )
            val manager = FakePackManager(listOf(firstInstall))
            val store = PackToolPermissionStore(
                Files.createTempDirectory("host-pack-reload").resolve("grants.json").toFile()
            )
            val host = HostPackManager(manager, store)

            // 复核给出的复活链路: 会话快照(grant)仍写着开启, 用户已关闭。
            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "demo_write", true))
            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "demo_write", false))
            manager.enqueueImport(secondInstall)
            host.commitImportForReload(
                "token-revoked",
                PackGrant("a".repeat(64), toolPermissions = mapOf("demo_write" to true)),
                currentInstall = firstInstall,
            )
            assertFalse(
                "撤销后不得被旧 grant 快照复活",
                store.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"),
            )
            // 旧安装身份不再持有授权。
            assertFalse(store.isWriteToolEnabled(firstInstall.ref, manifest, "demo_write"))

            // 反向: grant 快照没勾, 宿主实际开启 → 迁移保留开启。
            assertTrue(store.setWriteToolEnabled(secondInstall.ref, manifest, "demo_write", true))
            manager.enqueueImport(thirdInstall)
            host.commitImportForReload(
                "token-enabled",
                PackGrant("a".repeat(64)),
                currentInstall = secondInstall,
            )
            assertTrue(
                "宿主开启的写工具不得被重载重置",
                store.isWriteToolEnabled(thirdInstall.ref, manifest, "demo_write"),
            )
            assertFalse(store.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"))
        }

    /**
     * 项 14 终态复核: 新安装身份发布与写授权迁移之间的窗口。
     *
     * 复核给出的可成立交错: delegate.commitImport 已发布新 ref（此后
     * info() 能读到新身份）→ 用户经 PackHost.setPackWriteToolEnabled 成功
     * 开启写工具, 授权存储写入新 ref → migrateWriteToolsForReload 仍按
     * previousRef 读取, 因身份不符得到空集, 再撤销刚写入的新授权 → 刚开启
     * 的工具最终保持关闭。
     *
     * 修复后该窗口由 [HostPackManager] 的重载门统一排序: 迁移完成前手动
     * 开关仍解析旧安装身份（生产经 PackHost.setPackWriteToolEnabled →
     * HostPackManager.setWriteToolEnabled, 本用例直接调用同一入口）。
     * [PublicationWindowManager] 把开关确定性地注入发布后的窗口, 不依赖
     * 真实并发时序。
     */
    @Test
    fun `a write tool enabled in the publication window survives the migration`() =
        runBlocking {
            val manifest = twoWriteToolManifest()
            val firstInstall = installOf(manifest, "a".repeat(64), epoch = 1)
            val secondInstall = installOf(manifest, "b".repeat(64), epoch = 2)
            val fake = FakePackManager(listOf(firstInstall))
            val manager = PublicationWindowManager(fake)
            val store = PackToolPermissionStore(
                Files.createTempDirectory("host-pack-window").resolve("grants.json").toFile()
            )
            var host: HostPackManager? = null
            manager.onPublished = {
                // 窗口前提: 替身已发布新安装, 其 info() 已翻转。
                assertEquals(secondInstall, manager.info(PackFixtures.packId))
                // 宿主表面在迁移完成前仍解析旧安装（重载门）。
                assertEquals(firstInstall, host!!.info(PackFixtures.packId))
                assertTrue(host!!.setWriteToolEnabled(PackFixtures.packId, "write_b", true))
            }
            host = HostPackManager(manager, store)

            // 旧安装: write_a 开、write_b 关。
            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "write_a", true))
            fake.enqueueImport(secondInstall)
            host!!.commitImportForReload(
                "token-window",
                PackGrant("a".repeat(64), toolPermissions = mapOf("write_a" to true)),
                currentInstall = firstInstall,
            )
            assertTrue(
                "窗口内开启的写工具不得被迁移撤销",
                store.isWriteToolEnabled(secondInstall.ref, manifest, "write_b"),
            )
            assertTrue(
                "未被触碰的写工具不得因窗口开关丢失",
                store.isWriteToolEnabled(secondInstall.ref, manifest, "write_a"),
            )
            assertFalse(store.isWriteToolEnabled(firstInstall.ref, manifest, "write_a"))
            // 窗口关闭后: info() 恢复新安装, 手动开关作用于新身份。
            assertEquals(secondInstall, host!!.info(PackFixtures.packId))
            assertTrue(host!!.setWriteToolEnabled(PackFixtures.packId, "write_a", false))
            assertFalse(store.isWriteToolEnabled(secondInstall.ref, manifest, "write_a"))
            assertTrue(store.isWriteToolEnabled(secondInstall.ref, manifest, "write_b"))
        }

    /**
     * 窗口内反向开关: 用户关闭的写工具保持关闭, 且开关连带丢失的
     * “另一个工具”必须存活——单工具清单断不出这条丢失路径, 所以用
     * [twoWriteToolManifest]。
     */
    @Test
    fun `a write tool disabled in the publication window stays disabled and the others survive`() =
        runBlocking {
            val manifest = twoWriteToolManifest()
            val firstInstall = installOf(manifest, "a".repeat(64), epoch = 1)
            val secondInstall = installOf(manifest, "b".repeat(64), epoch = 2)
            val fake = FakePackManager(listOf(firstInstall))
            val manager = PublicationWindowManager(fake)
            val store = PackToolPermissionStore(
                Files.createTempDirectory("host-pack-window-off").resolve("grants.json").toFile()
            )
            var host: HostPackManager? = null
            manager.onPublished = {
                assertTrue(host!!.setWriteToolEnabled(PackFixtures.packId, "write_a", false))
            }
            host = HostPackManager(manager, store)

            // 旧安装: 两个写工具都开。
            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "write_a", true))
            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "write_b", true))
            fake.enqueueImport(secondInstall)
            host!!.commitImportForReload(
                "token-window-off",
                PackGrant("a".repeat(64), toolPermissions = mapOf("write_a" to true)),
                currentInstall = firstInstall,
            )
            assertFalse(
                "窗口内关闭的写工具不得被迁移复活",
                store.isWriteToolEnabled(secondInstall.ref, manifest, "write_a"),
            )
            assertTrue(
                "未被触碰的写工具不得因窗口开关丢失",
                store.isWriteToolEnabled(secondInstall.ref, manifest, "write_b"),
            )
        }

    /**
     * 门本身的防御: 同包的重载提交重叠时第二个必须被拒绝（fail-closed）,
     * 而不是覆盖第一个的门登记、让两次迁移互相踩踏。
     */
    @Test
    fun `overlapping reload commits for the same pack are rejected instead of corrupting the gate`() =
        runBlocking {
            val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
            val firstInstall = installOf(manifest, "a".repeat(64), epoch = 1)
            val secondInstall = installOf(manifest, "b".repeat(64), epoch = 2)
            val fake = FakePackManager(listOf(firstInstall))
            val manager = PublicationWindowManager(fake)
            val store = PackToolPermissionStore(
                Files.createTempDirectory("host-pack-overlap").resolve("grants.json").toFile()
            )
            var host: HostPackManager? = null
            manager.onPublished = {
                // 递归的第二次重载提交: 门已被外层武装, 必须被拒绝。
                // （check 在触碰被包裹管理器之前抛出, 不消费导入队列。）
                try {
                    host!!.commitImportForReload(
                        "token-overlap",
                        PackGrant("a".repeat(64)),
                        currentInstall = firstInstall,
                    )
                    fail("expected the overlapping reload commit to be rejected")
                } catch (expected: IllegalStateException) {
                    // 预期: fail-closed, 门登记不被第二个提交覆盖。
                }
            }
            host = HostPackManager(manager, store)

            assertTrue(store.setWriteToolEnabled(firstInstall.ref, manifest, "demo_write", true))
            fake.enqueueImport(secondInstall)
            val committed = host!!.commitImportForReload(
                "token-outer",
                PackGrant("a".repeat(64), toolPermissions = mapOf("demo_write" to true)),
                currentInstall = firstInstall,
            )
            // 外层提交未被递归失败破坏: 迁移照常完成。
            assertEquals(secondInstall, committed)
            assertTrue(store.isWriteToolEnabled(secondInstall.ref, manifest, "demo_write"))
            assertFalse(store.isWriteToolEnabled(firstInstall.ref, manifest, "demo_write"))
            // 门已清空, 下一次重载提交可正常武装。
            val thirdInstall = installOf(manifest, "c".repeat(64), epoch = 3)
            fake.enqueueImport(thirdInstall)
            host!!.commitImportForReload(
                "token-after-overlap",
                PackGrant("a".repeat(64)),
                currentInstall = secondInstall,
            )
            assertTrue(store.isWriteToolEnabled(thirdInstall.ref, manifest, "demo_write"))
        }

    /** 双写工具清单: 窗口开关的“另一个工具”必须存活, 单工具断不出丢失。 */
    private fun twoWriteToolManifest(): PackManifest {
        val base = PackFixtures.manifest(toolName = "write_a", isWrite = true)
        return base.copy(
            mcpTools = base.mcpTools + ToolSpec(
                name = "write_b",
                command = "add",
                description = "demo tool",
                inputSchema = PackFixtures.schema(),
                isWrite = true,
            ),
        )
    }

    private fun installOf(manifest: PackManifest, revisionHex: String, epoch: Long): PackInfo =
        PackInfo(
            ref = PackFixtures.ref(manifest, epoch = epoch, revision = RevisionId.require(revisionHex)),
            manifest = manifest,
            state = PackState.ENABLED,
            installedAtEpochMs = epoch,
        )
}