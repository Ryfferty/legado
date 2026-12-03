package io.legado.app.help.pack

import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PackToolPermissionStoreTest {

    @Test
    fun `write tools are denied by default and grants persist`() {
        val file = Files.createTempDirectory("pack-permissions").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)

        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))
        assertTrue(store.isWriteToolEnabled(ref, manifest, "demo_write"))

        val reloaded = PackToolPermissionStore(file)
        assertTrue(reloaded.isWriteToolEnabled(ref, manifest, "demo_write"))
    }

    @Test
    fun `a different revision or permission digest invalidates an old grant`() {
        val file = Files.createTempDirectory("pack-permissions").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        val nextRevision = PackRef(
            id = ref.id,
            revision = RevisionId.require("b".repeat(64)),
            epoch = ref.epoch + 1,
        )
        assertFalse(store.isWriteToolEnabled(nextRevision, manifest, "demo_write"))

        val changedManifest = manifest.copy(
            capabilities = manifest.capabilities - io.legado.pack.api.PackCapability.CRYPTO,
        )
        assertFalse(store.isWriteToolEnabled(ref, changedManifest, "demo_write"))
    }

    @Test
    fun `read tools cannot be promoted through the write grant API`() {
        val file = Files.createTempDirectory("pack-permissions").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_read", isWrite = false)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)

        assertFalse(store.setWriteToolEnabled(ref, manifest, "demo_read", true))
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_read"))
    }

    /**
     * 自动重载的原子迁移契约（项 14 复核修复）:
     *
     * * 旧安装仍开启的写工具按新安装身份重新播种, 旧身份立即失效;
     * * 新清单不再声明为写工具的名字不迁移;
     * * 旧安装已关闭(或从未开启)的工具在新安装同样关闭——迁移读的是存储
     *   的当前状态, 不是任何重载开始时的快照;
     * * 播种后的 generation 覆盖撤销记录, 且落盘可被重启后的新实例读到。
     */
    @Test
    fun `reload migration reseeds the live write-tool set under the new identity`() {
        val file = Files.createTempDirectory("pack-permissions-reload").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val oldRef = PackFixtures.ref(manifest, revision = RevisionId.require("a".repeat(64)))
        val newRef = PackFixtures.ref(
            manifest,
            revision = RevisionId.require("b".repeat(64)),
            epoch = oldRef.epoch + 1,
        )
        val store = PackToolPermissionStore(file)

        // 旧安装: 一个开启的写工具 + 一个从未开启的读工具同清单。
        assertTrue(store.setWriteToolEnabled(oldRef, manifest, "demo_write", true))
        assertTrue(store.isWriteToolEnabled(oldRef, manifest, "demo_write"))

        val migrated = store.migrateWriteToolsForReload(oldRef, manifest, newRef, manifest)
        assertEquals(setOf("demo_write"), migrated)
        assertTrue(store.isWriteToolEnabled(newRef, manifest, "demo_write"))
        assertFalse("旧安装身份立即失效", store.isWriteToolEnabled(oldRef, manifest, "demo_write"))

        // 新清单把该工具改为读工具: 权限摘要随 writeTools 集合变化, 旧绑定
        // 整体失效（读工具也不能经开关 API 授权）, 迁移结果为空。
        val readToolManifest = PackFixtures.manifest(toolName = "demo_write", isWrite = false)
        val thirdRef = PackFixtures.ref(
            readToolManifest,
            revision = RevisionId.require("c".repeat(64)),
            epoch = newRef.epoch + 1,
        )
        assertFalse("读工具不能经写授权 API 开启", store.setWriteToolEnabled(newRef, readToolManifest, "demo_write", true))

        val readMigrated = store.migrateWriteToolsForReload(newRef, readToolManifest, thirdRef, readToolManifest)
        assertTrue("绑定失效后不得迁移任何工具", readMigrated.isEmpty())
        assertFalse(store.isWriteToolEnabled(thirdRef, readToolManifest, "demo_write"))

        // 关闭后的迁移: 旧安装已关闭 → 新安装保持关闭。
        val writeManifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val enabledRef = PackFixtures.ref(
            writeManifest,
            revision = RevisionId.require("d".repeat(64)),
            epoch = thirdRef.epoch + 1,
        )
        assertTrue(store.setWriteToolEnabled(enabledRef, writeManifest, "demo_write", true))
        assertTrue(store.setWriteToolEnabled(enabledRef, writeManifest, "demo_write", false))
        val disabledRef = PackFixtures.ref(
            writeManifest,
            revision = RevisionId.require("e".repeat(64)),
            epoch = enabledRef.epoch + 1,
        )
        assertTrue(
            "旧安装已关闭的工具不得迁移",
            store.migrateWriteToolsForReload(enabledRef, writeManifest, disabledRef, writeManifest).isEmpty(),
        )
        assertFalse(store.isWriteToolEnabled(disabledRef, writeManifest, "demo_write"))

        // 播种落盘: 重启后按新身份继续可读。
        val restarted = PackToolPermissionStore(file)
        assertFalse(restarted.isWriteToolEnabled(oldRef, manifest, "demo_write"))
        assertFalse(restarted.isWriteToolEnabled(newRef, manifest, "demo_write"))
        assertFalse(restarted.isWriteToolEnabled(disabledRef, writeManifest, "demo_write"))
    }

    @Test
    fun `reload migration refuses to cross pack ids`() {
        val file = Files.createTempDirectory("pack-permissions-reload-id").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val store = PackToolPermissionStore(file)
        val otherIdRef = PackRef(
            id = PackId.require("other.pack"),
            revision = RevisionId.require("a".repeat(64)),
            epoch = 1L,
        )
        assertThrows(IllegalArgumentException::class.java) {
            store.migrateWriteToolsForReload(PackFixtures.ref(manifest), manifest, otherIdRef, manifest)
        }
    }

    @Test
    fun `uninstall removes the persisted grant`() {
        val file = Files.createTempDirectory("pack-permissions").resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        store.removePack(PackId.require("demo.pack"))

        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(PackToolPermissionStore(file).snapshot().isEmpty())
    }

    @Test
    fun `a revocation that cannot be written falls back to deleting the grants file`() {
        val dir = Files.createTempDirectory("pack-permissions")
        val file = dir.resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        // Block both atomic-write channels; deleting the grants file is the
        // remaining fail-closed escape.
        Files.createDirectory(dir.resolve("grants.json.tmp"))
        Files.createDirectory(dir.resolve("grants-revocations.json.tmp"))

        store.removePack(PackId.require("demo.pack"))

        assertFalse(file.exists())
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertFalse(PackToolPermissionStore(file).isWriteToolEnabled(ref, manifest, "demo_write"))
    }

    @Test
    fun `a revocation that can neither be journalled nor deleted persists a tombstone`() {
        val dir = Files.createTempDirectory("pack-permissions")
        val file = dir.resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        // The stale grant content a restart would otherwise revive.
        val staleGrants = file.readText(Charsets.UTF_8)

        // Block both atomic-write channels, and occupy the grants path with a
        // non-empty directory so the destructive delete fails as well.
        Files.createDirectory(dir.resolve("grants.json.tmp"))
        Files.createDirectory(dir.resolve("grants-revocations.json.tmp"))
        file.delete()
        Files.createDirectory(file.toPath())
        Files.write(dir.resolve("grants.json/occupied"), byteArrayOf(1))

        // Creating a fresh file still works, so the tombstone channel makes
        // the revocation durable instead of leaving a process-local poison.
        store.removePack(PackId.require("demo.pack"))

        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(dir.resolve("grants-undurable.json").toFile().isFile)

        // Restart with the stale grants file restored next to the tombstone:
        // the journal never recorded this revocation, so the stale entry's
        // generation is still ahead and only the tombstone keeps it dead —
        // even if a reinstall repeats the same admission epoch.
        Files.delete(dir.resolve("grants.json/occupied"))
        Files.delete(file.toPath())
        Files.delete(dir.resolve("grants.json.tmp"))
        Files.delete(dir.resolve("grants-revocations.json.tmp"))
        file.writeText(staleGrants, Charsets.UTF_8)
        val restarted = PackToolPermissionStore(file)
        assertFalse(restarted.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(restarted.snapshot().isEmpty())

        // Fail closed does not mean bricked: an explicit re-grant clears the
        // tombstone entry and survives yet another restart.
        assertTrue(restarted.setWriteToolEnabled(ref, manifest, "demo_write", true))
        assertTrue(restarted.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertTrue(PackToolPermissionStore(file).isWriteToolEnabled(ref, manifest, "demo_write"))
    }

    @Test
    fun `a revocation with no writable record at all throws and denies in-process`() {
        val dir = Files.createTempDirectory("pack-permissions")
        val file = dir.resolve("grants.json").toFile()
        val manifest = PackFixtures.manifest(toolName = "demo_write", isWrite = true)
        val ref = PackFixtures.ref(manifest)
        val store = PackToolPermissionStore(file)
        assertTrue(store.setWriteToolEnabled(ref, manifest, "demo_write", true))

        // Block every channel: both atomic writes, the grants-file delete
        // (non-empty directory in its place) and the fresh tombstone file.
        Files.createDirectory(dir.resolve("grants.json.tmp"))
        Files.createDirectory(dir.resolve("grants-revocations.json.tmp"))
        Files.createDirectory(dir.resolve("grants-undurable.json.tmp"))
        file.delete()
        Files.createDirectory(file.toPath())
        Files.write(dir.resolve("grants.json/occupied"), byteArrayOf(1))

        assertThrows(PackException::class.java) {
            store.removePack(PackId.require("demo.pack"))
        }
        assertFalse(store.isWriteToolEnabled(ref, manifest, "demo_write"))
        assertFalse(dir.resolve("grants-undurable.json").toFile().isFile)
    }
}