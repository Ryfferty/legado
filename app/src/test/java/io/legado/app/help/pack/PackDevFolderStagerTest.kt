package io.legado.app.help.pack

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 项 14 开发模式(本地文件夹直载)的真实 JVM 断言:
 *
 * * 目录经 [PackDevFolderStager] 写成 ZIP 后, 走 [DefaultPackManager] 的
 *   普通 prepareImport/commitImport 管线注册, 预览阶段不注册任何东西;
 * * 同一份目录内容重复直载得到同一 revision, 且只保留一个注册;
* * 修改组件文件或 pack.json 后重载得到新 revision, 提交覆盖同一包 id
*   (列表与注册表都只有一个条目), 新 revision 生效且旧 revision 目录被删除;
* * `PackDevFolderWatcher` 检测到 main.js 内容变化后, `PackDevFolderReloader`
*   会在 id/权限哈希不变时自动覆盖提交; 权限变化必须回到确认框, 不自动扩权;
* * 隐藏条目/`__MACOSX` 被忽略, 根目录缺少 `pack.json`、非法路径、符号链接
*   与 canonical 解析失败都是红牌。
 *
 * 本测试只使用纯 JVM 的 `stageDirectory` 与 modules:pack 的管理器实现,
 * 不需要 Android Context/Robolectric, 因而可在 `app` 的 JVM 单测里真跑。
 */
class PackDevFolderStagerTest {

    private lateinit var workDir: File
    private lateinit var packsRoot: File
    private lateinit var registry: PackRegistry
    private lateinit var manager: DefaultPackManager

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("pack-dev-folder").toFile()
        packsRoot = File(workDir, "packs")
        registry = PackRegistry()
        manager = DefaultPackManager(DevFolderEnvironment(packsRoot), registry)
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
        runCatching { workDir.deleteRecursively() }
    }

    @Test
    fun `dev folder import registers through the ordinary preview and commit pipeline`() =
        runBlocking {
            val root = devFolder("v1\n")
            assertTrue(manager.list().isEmpty())
            assertTrue(registry.snapshot().registrations.isEmpty())

            val staged = PackDevFolderStager.stageDirectory(root, File(workDir, "first.zip"))
            assertEquals(3, staged.fileCount)
            assertEquals(0, staged.ignoredEntries)
            assertTrue(staged.archive.isFile)

            val preview = prepare(staged.archive)
            // 预览阶段不得注册: 确认对话框尚未展示, 更未提交授权。
            assertTrue(manager.list().isEmpty())
            assertTrue(registry.snapshot().registrations.isEmpty())
            assertEquals(PackId.require(PACK_ID), preview.manifest.id)
            // 目录内容哈希 = revision: 独立复算 pack-content/v1 摘要必须一致。
            assertEquals(directorySha256(root), preview.contentSha256.value)

            val info = commit(preview)
            // 预览里的内容 SHA-256 就是安装 revision, 即目录内容哈希。
            assertEquals(preview.contentSha256, info.ref.revision)
            assertEquals(1, manager.list().size)
            assertEquals(setOf(preview.manifest.id), registry.snapshot().registrations.keys)
            val installed = revisionDir(info)
            assertTrue(File(installed, "pack.json").isFile)
            assertEquals("v1\n", File(installed, "main.js").readText())
            assertEquals("// extra\n", File(installed, "js/extra.js").readText())
        }

    @Test
    fun `reloading unchanged folder keeps the same revision and a single registration`() =
        runBlocking {
            val root = devFolder("v1\n")
            val (firstPreview, firstInfo) = install(root, "first.zip")
            val (secondPreview, secondInfo) = install(root, "second.zip")

            assertEquals(firstPreview.contentSha256, secondPreview.contentSha256)
            assertEquals(firstInfo.ref.revision, secondInfo.ref.revision)
            assertEquals(1, manager.list().size)
            assertEquals(1, registry.snapshot().registrations.size)
        }

    @Test
    fun `editing the folder changes the revision and overwrite replaces the same pack`() =
        runBlocking {
            val root = devFolder("v1\n")
            val (firstPreview, firstInfo) = install(root, "v1.zip")
            val oldRevision = revisionDir(firstInfo)
            assertTrue(oldRevision.isDirectory)

            // 组件文件变化: 必须产生新 revision, 覆盖同一包 id。
            File(root, "main.js").writeText("v2\n")
            val (componentPreview, secondInfo) = install(root, "v2.zip")
            assertNotEquals(firstPreview.contentSha256, componentPreview.contentSha256)
            assertEquals(componentPreview.contentSha256, secondInfo.ref.revision)
            assertEquals(1, manager.list().size)
            assertEquals(1, registry.snapshot().registrations.size)
            assertEquals(
                "v2\n",
                File(revisionDir(secondInfo), "main.js").readText(),
            )
            assertFalse("覆盖提交成功后旧 revision 目录应被删除", oldRevision.exists())

            // manifest 也在哈希内: 只改 pack.json 同样必须产生新 revision,
            // 且覆盖仍不产生第二个注册。
            File(root, "pack.json").writeText(manifestJson(description = "changed description"))
            val (manifestPreview, thirdInfo) = install(root, "v3.zip")
            assertNotEquals(componentPreview.contentSha256, manifestPreview.contentSha256)
            assertEquals(manifestPreview.contentSha256, thirdInfo.ref.revision)
            assertEquals(1, manager.list().size)
            assertEquals(1, registry.snapshot().registrations.size)
            assertEquals(
                setOf(PackId.require(PACK_ID)),
                registry.snapshot().registrations.keys,
            )
        }

    @Test
    fun `metadata entries are ignored while invalid roots and paths are red cards`() {
        val root = devFolder("v1\n")
        File(root, ".DS_Store").writeText("junk")
        File(root, ".git").mkdirs()
        File(root, ".git/HEAD").writeText("ref: refs/heads/main")
        File(root, "__MACOSX").mkdirs()
        File(root, "__MACOSX/junk").writeText("junk")

        val staged = PackDevFolderStager.stageDirectory(root, File(workDir, "ignored.zip"))
        assertEquals(3, staged.fileCount)
        // 忽略的是三个顶层条目; 被忽略目录的子树不再计入。
        assertEquals(3, staged.ignoredEntries)

        val nested = File(workDir, "nested-root").apply { mkdirs() }
        File(nested, "sub").mkdirs()
        File(nested, "sub/pack.json").writeText(manifestJson())
        val missingManifest = expectFailure {
            PackDevFolderStager.stageDirectory(nested, File(workDir, "nested.zip"))
        }
        assertEquals(PackErrorCode.MANIFEST_INVALID, missingManifest.diagnostic.code)
        assertFalse("暂存失败不得留下临时 ZIP", File(workDir, "nested.zip").exists())

        val invalidPath = File(workDir, "invalid-path").apply { mkdirs() }
        File(invalidPath, "pack.json").writeText(manifestJson())
        File(invalidPath, "bad name.js").writeText("x")
        val invalid = expectFailure {
            PackDevFolderStager.stageDirectory(invalidPath, File(workDir, "invalid.zip"))
        }
        assertEquals(PackErrorCode.MANIFEST_INVALID, invalid.diagnostic.code)
        assertTrue(invalid.diagnostic.path == "bad name.js")
        assertFalse("非法路径红牌后不得留下临时 ZIP", File(workDir, "invalid.zip").exists())
    }

    @Test
    fun `watcher detects a main js edit and reloads the installed pack`() {
        val root = devFolder("v1\n")
        val (firstPreview, firstInfo) = runBlocking { install(root, "first.zip") }
        var reloadCount = 0
        val watcher = PackDevFolderWatcher(
            fingerprint = { PackDevFolderFingerprint.ofFileTree(root) },
            onChanged = {
                runBlocking {
                    val staged = PackDevFolderStager.stageDirectory(
                        root,
                        File(workDir, "reload-${reloadCount}.zip"),
                    )
                    try {
                        val result = PackDevFolderReloader.reload(
                            manager = manager,
                            stagedArchive = staged.archive,
                            expectedRef = firstInfo.ref,
                            previousGrant = PackGrant(firstPreview.permissionHash),
                        )
                        assertTrue(
                            "expected auto reload to commit, got $result",
                            result is PackDevFolderReloader.Result.Reloaded,
                        )
                        reloadCount++
                    } finally {
                        staged.archive.delete()
                    }
                }
            },
            pollIntervalMs = 60_000,
        )
        watcher.start(PackDevFolderFingerprint.ofFileTree(root))
        try {
            File(root, "main.js").writeText("v2\n")
            // 第一次只记录候选指纹, 第二次稳定后才触发回调。
            assertFalse(watcher.pollOnce())
            assertTrue(watcher.pollOnce())

            val updated = manager.info(firstInfo.ref.id)!!
            assertNotEquals(firstInfo.ref.revision, updated.ref.revision)
            assertEquals("v2\n", File(revisionDir(updated), "main.js").readText())
            assertEquals(1, manager.list().size)
            assertEquals(1, registry.snapshot().registrations.size)
            assertEquals(1, reloadCount)
        } finally {
            watcher.close()
        }
    }

    @Test
    fun `auto reload discards unchanged content and requires confirmation on permission change`() =
        runBlocking {
            val root = devFolder("v1\n")
            val (firstPreview, firstInfo) = install(root, "first.zip")
            val grant = PackGrant(firstPreview.permissionHash)

            val unchanged = PackDevFolderStager.stageDirectory(root, File(workDir, "same.zip"))
            try {
                val result = PackDevFolderReloader.reload(
                    manager = manager,
                    stagedArchive = unchanged.archive,
                    expectedRef = firstInfo.ref,
                    previousGrant = grant,
                )
                assertTrue(result is PackDevFolderReloader.Result.Unchanged)
                assertEquals(firstInfo.ref.revision, manager.info(firstInfo.ref.id)!!.ref.revision)
            } finally {
                unchanged.archive.delete()
            }

            // 增加一条 source 命令会改变权限哈希: 不得自动提交, 必须保留预览
            // 交回既有确认对话框重新授权。
            File(root, "pack.json").writeText(
                manifestJson(description = "changed", extraSourceCommand = true)
            )
            val changed = PackDevFolderStager.stageDirectory(root, File(workDir, "perm.zip"))
            try {
                val result = PackDevFolderReloader.reload(
                    manager = manager,
                    stagedArchive = changed.archive,
                    expectedRef = firstInfo.ref,
                    previousGrant = grant,
                )
                assertTrue(result is PackDevFolderReloader.Result.RequiresConfirmation)
                val preview = (result as PackDevFolderReloader.Result.RequiresConfirmation).preview
                assertNotEquals(grant.permissionHash, preview.permissionHash)
                assertEquals(firstInfo.ref.revision, manager.info(firstInfo.ref.id)!!.ref.revision)
                // 权限变化预览在确认前占用真实暂存目录; 用户取消时
                // ViewModel 用同一个 discardImport 立即回收, 不能留给
                // 1 小时 TTL / 16 个容量上限的后续 prepare 淘汰。
                val stagingRoot = File(File(packsRoot, firstInfo.ref.id.value), ".staging")
                val staging = File(stagingRoot, preview.token)
                assertTrue("权限变化预览应已暂存", staging.isDirectory)
                manager.discardImport(preview.token)
                assertFalse("丢弃后 .staging/<token> 必须消失", staging.exists())
                assertTrue("丢弃后不应残留其他暂存", stagingRoot.listFiles().isNullOrEmpty())
                // token 已从管理器预览表移除: 再用它提交必须被拒绝, 而不是
                // 读到残留暂存或触发第二次安装。
                try {
                    manager.commitImport(preview.token, PackGrant(preview.permissionHash))
                    fail("expected INVALID_REQUEST after cancel discard")
                } catch (e: PackException) {
                    assertEquals(PackErrorCode.INVALID_REQUEST, e.diagnostic.code)
                }
                // 取消不改变已安装 revision, 也不产生第二个注册。
                assertEquals(firstInfo.ref.revision, manager.info(firstInfo.ref.id)!!.ref.revision)
                assertEquals(1, manager.list().size)
                assertEquals(1, registry.snapshot().registrations.size)
            } finally {
                changed.archive.delete()
            }
        }

    @Test
    fun `auto reload rejects a changed pack id without installing it`() = runBlocking {
        val root = devFolder("v1\n")
        val (firstPreview, firstInfo) = install(root, "first.zip")
        File(root, "pack.json").writeText(manifestJson(id = OTHER_PACK_ID))
        val staged = PackDevFolderStager.stageDirectory(root, File(workDir, "other-id.zip"))
        try {
            val result = PackDevFolderReloader.reload(
                manager = manager,
                stagedArchive = staged.archive,
                expectedRef = firstInfo.ref,
                previousGrant = PackGrant(firstPreview.permissionHash),
            )
            assertTrue(result is PackDevFolderReloader.Result.Rejected)
            assertEquals(
                PackDevFolderReloader.Reason.PACK_ID_CHANGED,
                (result as PackDevFolderReloader.Result.Rejected).reason,
            )
            // 原包装载记录不变, 新 id 不会被静默安装/注册。
            assertEquals(firstInfo.ref.revision, manager.info(firstInfo.ref.id)!!.ref.revision)
            assertTrue(manager.info(PackId.require(OTHER_PACK_ID)) == null)
            assertEquals(setOf(firstInfo.ref.id), registry.snapshot().registrations.keys)
        } finally {
            staged.archive.delete()
        }
    }

    /**
     * 安装身份包含 epoch: 普通导入同 id、完全相同的内容时 revision 不变,
     * 但安装 epoch 已推进。此时若目录内容暂时回到已安装内容, 旧实现会先命中
     * “内容未变”返回 Unchanged 并让旧会话继续存活, 下一次编辑就会带旧 grant
     * 提交。ref 校验必须先于内容哈希比较, 直接拒绝并停止会话。
     */
    @Test
    fun `auto reload rejects a reinstall even when the content revision repeats`() = runBlocking {
        val root = devFolder("v1\n")
        val (firstPreview, firstInfo) = install(root, "first.zip")
        // 普通导入同 id、相同内容: revision 重复, epoch 推进。
        val (_, secondInfo) = install(root, "second.zip")
        assertEquals(firstInfo.ref.revision, secondInfo.ref.revision)
        assertNotEquals(firstInfo.ref.epoch, secondInfo.ref.epoch)

        val staged = PackDevFolderStager.stageDirectory(root, File(workDir, "epoch.zip"))
        try {
            val result = PackDevFolderReloader.reload(
                manager = manager,
                stagedArchive = staged.archive,
                expectedRef = firstInfo.ref,
                previousGrant = PackGrant(firstPreview.permissionHash),
            )
            assertTrue(
                "同内容重装也必须让旧会话失效, got $result",
                result is PackDevFolderReloader.Result.Rejected,
            )
            assertEquals(
                PackDevFolderReloader.Reason.INSTALL_CHANGED,
                (result as PackDevFolderReloader.Result.Rejected).reason,
            )
            assertEquals(secondInfo.ref, manager.info(firstInfo.ref.id)!!.ref)
        } finally {
            staged.archive.delete()
        }
    }

    /**
     * 回归（项 14／项 12 授权铁律）: 普通重装同 id 包接管安装后, 旧开发会话
     * 不得用旧 grant 自动覆盖新安装, 也不得让已移除的写工具授权复活。
     *
     * 与复核给出的可成立顺序一致:
     * 1. 开发模式导入 A（声明写工具），确认框勾选该工具 → 宿主写授权开启；
     * 2. 普通导入同 id 的 B（移除全部 MCP 工具）→ 安装与写授权都被接管/撤销；
     * 3. 修改旧开发目录 → 旧会话携带 A 的 grant 与安装 ref 触发重载，必须因
     *    当前安装 ref 变化被拒绝；B 的内容与授权状态原样保留。
     *
     * 这里用真实的 [DefaultPackManager] + [HostPackManager] + 写授权存储跑完整
     * 提交管线, 不是源码契约断言。特别地, 重载内容 A 的权限哈希与旧 grant
     * 相同: 若只比较权限哈希或内容哈希, 这次重载会走到自动提交。
     */
    @Test
    fun `ordinary reinstall retires the dev session and write grants do not revive`() = runBlocking {
        val store = PackToolPermissionStore(File(workDir, "host/grants.json"))
        val host = HostPackManager(manager, store)
        val devRoot = packFolder("dev-src", "v1\n", writeTool = true)
        val normalRoot = packFolder("normal-src", "normal\n", writeTool = false)

        // 1. 开发模式首次导入: 勾选写工具, HostPackManager 播种写授权。
        val stagedDev = PackDevFolderStager.stageDirectory(devRoot, File(workDir, "dev-first.zip"))
        val previewA = FileInputStream(stagedDev.archive).use { host.prepareImport(it) }
        val grantA = PackGrant(
            previewA.permissionHash,
            toolPermissions = mapOf(WRITE_TOOL to true),
        )
        val infoA = host.commitImport(previewA.token, grantA)
        assertTrue(
            "开发导入勾选写工具后宿主必须开启该授权",
            store.isWriteToolEnabled(infoA.ref, infoA.manifest, WRITE_TOOL),
        )

        // 2. 普通导入同 id、已移除全部 MCP 工具的 B: 写授权必须被撤销。
        val stagedNormal = PackDevFolderStager.stageDirectory(
            normalRoot,
            File(workDir, "normal.zip"),
        )
        val previewB = FileInputStream(stagedNormal.archive).use { host.prepareImport(it) }
        val infoB = host.commitImport(previewB.token, PackGrant(previewB.permissionHash))
        assertEquals("普通重装必须仍是同一个包 id", infoA.ref.id, infoB.ref.id)
        assertNotEquals("普通重装必须产生新的安装 revision", infoA.ref.revision, infoB.ref.revision)
        assertNotEquals("普通重装必须推进安装 epoch", infoA.ref, infoB.ref)
        assertFalse(
            "普通重装后旧写授权必须已撤销",
            store.snapshot().containsKey(PACK_ID),
        )

        // 3. 修改旧开发目录: 旧会话仍持有 A 的 grant（含写工具）与 A 的安装 ref。
        File(devRoot, "main.js").writeText("v2\n")
        val stagedReload = PackDevFolderStager.stageDirectory(
            devRoot,
            File(workDir, "dev-reload.zip"),
        )
        try {
            val result = PackDevFolderReloader.reload(
                manager = host,
                stagedArchive = stagedReload.archive,
                expectedRef = infoA.ref,
                previousGrant = grantA,
            )
            assertTrue(
                "普通重装后旧会话不得自动提交, got $result",
                result is PackDevFolderReloader.Result.Rejected,
            )
            assertEquals(
                PackDevFolderReloader.Reason.INSTALL_CHANGED,
                (result as PackDevFolderReloader.Result.Rejected).reason,
            )
        } finally {
            stagedReload.archive.delete()
        }

        // 新安装 B 原样保留: 内容、ref 与注册都未被旧会话覆盖。
        val stillB = manager.info(infoA.ref.id)!!
        assertEquals(infoB.ref, stillB.ref)
        assertEquals("normal\n", File(revisionDir(stillB), "main.js").readText())
        assertEquals(1, manager.list().size)
        assertEquals(1, registry.snapshot().registrations.size)
        assertEquals(infoB.ref, registry.snapshot().registrations[infoB.ref.id]?.ref)
        assertFalse(
            "旧开发目录的写工具不得重新出现在注册表",
            WRITE_TOOL in registry.snapshot().toolNames,
        )
        // 写授权没有复活: 旧 ref 与新 ref 都未获得写工具。
        assertFalse(store.isWriteToolEnabled(infoA.ref, infoA.manifest, WRITE_TOOL))
        assertFalse(store.isWriteToolEnabled(stillB.ref, stillB.manifest, WRITE_TOOL))
        assertFalse(store.snapshot().containsKey(PACK_ID))
        // 被拒绝的重载预览不得留下暂存。
        val stagingRoot = File(File(packsRoot, PACK_ID), ".staging")
        assertTrue("被拒绝的重载不得留下 .staging 残留", stagingRoot.listFiles().isNullOrEmpty())
    }

    /**
     * 真实交错回归（项 14 终局复核 P1）: 自动重载的授权迁移不能复活用户
     * 刚撤销的写授权。
     *
     * 复核给出的可成立顺序: reload 开始时 grant 快照读到写工具开启 →
     * prepare 期间用户在管理页关闭该工具（只改权限存储, 不推进安装 ref,
     * ref 校验拦不住）→ 自动重载按旧 grant 提交, HostPackManager 重新播种
     * true, 撤销被静默覆盖。
     *
     * 这里用真实 DefaultPackManager + HostPackManager + PackToolPermissionStore
     * 跑完整提交管线, 只在 [PausablePrepareManager] 把 prepareImport 暂停
     * 在真实管理器内部, 暂停期间走与生产完全相同的
     * [PackHost.setPackWriteToolEnabled] / [PackHost.commitDevReloadImport]
     * 路径。三个用例分别断言: 撤销保持撤销（复核要求的主用例）、无开关
     * 时开启保持开启、prepare 期间新开启保持开启——写工具授权以宿主当前
     * 状态为准, 两个方向都不能被重载静默改写。
     */
    @Test
    fun `a write tool revoked while reload prepare is paused stays revoked after the reload`() = runBlocking {
        assertFalse(
            "prepare 期间撤销的写工具不得被自动重载复活",
            reloadWithMidPrepareToggle(
                initialGrantPermitsTool = true,
                toggleDuringPrepare = false,
            ),
        )
    }

    @Test
    fun `an untouched write tool grant survives the reload`() = runBlocking {
        assertTrue(
            "无开关变化时开启的写工具应保持开启",
            reloadWithMidPrepareToggle(
                initialGrantPermitsTool = true,
                toggleDuringPrepare = null,
            ),
        )
    }

    @Test
    fun `a write tool enabled while reload prepare is paused stays enabled after the reload`() = runBlocking {
        assertTrue(
            "prepare 期间开启的写工具不得被自动重载重置",
            reloadWithMidPrepareToggle(
                initialGrantPermitsTool = false,
                toggleDuringPrepare = true,
            ),
        )
    }

    /**
     * 项 14 终态复核（发布窗口）: 真实 [DefaultPackManager] +
     * [HostPackManager] + [PackToolPermissionStore] 的完整管线。用户开关经
     * 生产同一条 [PackHost.setPackWriteToolEnabled] 路径, 由
     * [PublicationWindowManager] 确定性注入“新 ref 已发布、写授权迁移未
     * 开始”的窗口:
     *
     * * 修复前: 开关按 info() 读到的新 ref 写入授权, 迁移仍按
     *   previousRef 读取, 身份不符得到空集后把刚写入的新授权当作旧授权
     *   撤销, 刚开启的工具被清空;
     * * 修复后: 重载门让开关在迁移完成前仍解析旧安装身份, 迁移读到的
     *   实时开关集包含它, 新安装下保持开启。
     *
     * 与 [reloadWithMidPrepareToggle]（prepare 阶段暂停）互补: 这里覆盖的
     * 是发布之后、迁移之前的窗口, 注入点确定, 不依赖门闩或真实并发。
     */
    @Test
    fun `a write tool enabled in the publication window survives the reload`() = runBlocking {
        val localRoot = File(workDir, "window-${System.nanoTime()}").apply { mkdirs() }
        val localPacksRoot = File(localRoot, "packs")
        val localRegistry = PackRegistry()
        val store = PackToolPermissionStore(File(localRoot, "host/grants.json"))
        val base = DefaultPackManager(
            DevFolderEnvironment(localPacksRoot),
            localRegistry,
            // 与 PackHost.manager 相同的接线: 写工具运行时授权实时读存储。
            dynamicWriteToolGrant = { ref, manifest, toolName ->
                store.isWriteToolEnabled(ref, manifest, toolName)
            },
        )
        val window = PublicationWindowManager(base)
        val host = HostPackManager(window, store)
        PackHost.installForTest(
            environment = DevFolderEnvironment(localPacksRoot),
            manager = host,
            registry = localRegistry,
            toolPermissions = store,
        )
        try {
            // 1. 开发导入: 写工具未勾选 → 初始关闭（首装不经过注入器）。
            val devRoot = packFolder("window-src-${System.nanoTime()}", "v1\n", writeTool = true)
            val stagedFirst = PackDevFolderStager.stageDirectory(devRoot, File(localRoot, "first.zip"))
            val preview = FileInputStream(stagedFirst.archive).use { base.prepareImport(it) }
            val sessionGrant = PackGrant(preview.permissionHash)
            val info1 = host.commitImport(preview.token, sessionGrant)
            assertFalse(store.isWriteToolEnabled(info1.ref, info1.manifest, WRITE_TOOL))

            // 2. 目录变化 → 自动重载; 用户开关确定性注入发布窗口。
            File(devRoot, "main.js").writeText("v2\n")
            val stagedReload = PackDevFolderStager.stageDirectory(devRoot, File(localRoot, "reload.zip"))
            try {
                window.onPublished = { published ->
                    // 窗口前提: 真实管理器已发布新安装, base.info() 已翻转。
                    assertEquals(published, base.info(published.ref.id))
                    // 宿主表面在迁移完成前仍解析旧安装（重载门）。
                    assertEquals(info1, host.info(published.ref.id))
                    assertTrue(
                        "发布窗口内经生产路径开启写工具必须成功",
                        PackHost.setPackWriteToolEnabled(published.ref.id, WRITE_TOOL, true),
                    )
                }
                val result = PackDevFolderReloader.reload(
                    manager = host,
                    stagedArchive = stagedReload.archive,
                    expectedRef = info1.ref,
                    // 会话快照停留在导入时的勾选结果（未勾选写工具）。
                    previousGrant = sessionGrant,
                    // 生产接线: 提交走宿主的原子迁移入口。
                    commit = { previewToken, grant, currentInstall ->
                        PackHost.commitDevReloadImport(previewToken, grant, currentInstall)
                    },
                )
                assertTrue(
                    "expected the reload to commit, got $result",
                    result is PackDevFolderReloader.Result.Reloaded,
                )
                val info2 = base.info(info1.ref.id)!!
                assertNotEquals(info1.ref.revision, info2.ref.revision)
                assertTrue(
                    "发布窗口内开启的写工具不得被迁移撤销",
                    store.isWriteToolEnabled(info2.ref, info2.manifest, WRITE_TOOL),
                )
                // 窗口关闭后宿主表面恢复新安装, 手动开关作用于新身份。
                assertEquals(info2, host.info(info1.ref.id))
                assertTrue(PackHost.setPackWriteToolEnabled(info2.ref.id, WRITE_TOOL, false))
                assertFalse(store.isWriteToolEnabled(info2.ref, info2.manifest, WRITE_TOOL))
            } finally {
                stagedReload.archive.delete()
            }
        } finally {
            PackHost.resetForTest()
            runCatching { base.close() }
            runCatching { localRegistry.close() }
        }
    }

    /**
     * 完整交错场景驱动器: 开发导入(勾选状态由 [initialGrantPermitsTool]
     * 决定) → 修改目录 → 启动自动重载(暂停在 prepareImport 内部) → 可选在
     * 暂停期间经 [PackHost.setPackWriteToolEnabled] 翻转写工具([toggleDuringPrepare],
     * null 表示不动) → 恢复并等待重载完成 → 返回新安装下该写工具的开关状态。
     */
    private suspend fun reloadWithMidPrepareToggle(
        initialGrantPermitsTool: Boolean,
        toggleDuringPrepare: Boolean?,
    ): Boolean {
        val localRoot = File(workDir, "race-${System.nanoTime()}").apply { mkdirs() }
        val localPacksRoot = File(localRoot, "packs")
        val localRegistry = PackRegistry()
        val store = PackToolPermissionStore(File(localRoot, "host/grants.json"))
        val base = DefaultPackManager(
            DevFolderEnvironment(localPacksRoot),
            localRegistry,
            // 与 PackHost.manager 相同的接线: 写工具运行时授权实时读存储。
            dynamicWriteToolGrant = { ref, manifest, toolName ->
                store.isWriteToolEnabled(ref, manifest, toolName)
            },
        )
        val prepareEntered = CountDownLatch(1)
        val releasePrepare = CountDownLatch(1)
        val host = HostPackManager(PausablePrepareManager(base, prepareEntered, releasePrepare), store)
        PackHost.installForTest(
            environment = DevFolderEnvironment(localPacksRoot),
            manager = host,
            registry = localRegistry,
            toolPermissions = store,
        )
        try {
            // 1. 开发模式首次导入: 确认框勾选状态决定初始写授权。首装不走
            // 暂停点(门闩为一次性, 且生产首装本就在监听启动之前), 直接驱动
            // 真实管理器, 提交仍经 host 的播种路径。
            val devRoot = packFolder("race-src-${System.nanoTime()}", "v1\n", writeTool = true)
            val stagedFirst = PackDevFolderStager.stageDirectory(devRoot, File(localRoot, "first.zip"))
            val preview = FileInputStream(stagedFirst.archive).use { base.prepareImport(it) }
            val sessionGrant = PackGrant(
                preview.permissionHash,
                toolPermissions = if (initialGrantPermitsTool) mapOf(WRITE_TOOL to true) else emptyMap(),
            )
            val info1 = host.commitImport(preview.token, sessionGrant)
            assertEquals(initialGrantPermitsTool, store.isWriteToolEnabled(info1.ref, info1.manifest, WRITE_TOOL))

            // 2. 目录变化 → 自动重载, prepare 暂停在真实管理器内部。重载在
            // 独立调度器上运行; 本协程在暂停期间扮演管理页用户。
            File(devRoot, "main.js").writeText("v2\n")
            val stagedReload = PackDevFolderStager.stageDirectory(devRoot, File(localRoot, "reload.zip"))
            val enabledAfterReload = coroutineScope {
                val reload = async(Dispatchers.IO) {
                    PackDevFolderReloader.reload(
                        manager = host,
                        stagedArchive = stagedReload.archive,
                        expectedRef = info1.ref,
                        // 会话快照: 停留在导入时的勾选结果(复核链路的“旧 grant”)。
                        previousGrant = sessionGrant,
                        // 生产接线: 提交走宿主的原子迁移入口。
                        commit = { previewToken, grant, currentInstall ->
                            PackHost.commitDevReloadImport(previewToken, grant, currentInstall)
                        },
                    )
                }
                var committed = false
                try {
                    val enteredInTime = prepareEntered.await(10, TimeUnit.SECONDS)
                    if (!enteredInTime) {
                        fail("重载协程未在时限内进入 prepareImport")
                    }
                    // 3. prepare 期间: 用户在管理页翻转写工具(生产同一条
                    // PackHost 路径), 只改写授权存储, 不推进安装 ref。
                    if (toggleDuringPrepare != null) {
                        assertTrue(
                            PackHost.setPackWriteToolEnabled(
                                info1.ref.id,
                                WRITE_TOOL,
                                toggleDuringPrepare,
                            )
                        )
                        assertEquals(
                            toggleDuringPrepare,
                            store.isWriteToolEnabled(info1.ref, info1.manifest, WRITE_TOOL),
                        )
                    }
                    // 4. 恢复重载: 提交必须完成。
                    releasePrepare.countDown()
                    val result = reload.await()
                    committed = true
                    assertTrue(
                        "expected the reload to commit, got $result",
                        result is PackDevFolderReloader.Result.Reloaded,
                    )
                    val info2 = base.info(info1.ref.id)!!
                    assertNotEquals(info1.ref.revision, info2.ref.revision)
                    store.isWriteToolEnabled(info2.ref, info2.manifest, WRITE_TOOL)
                } finally {
                    // prepare 暂停在 NonCancellable 块内的普通门闩上, 协程取消
                    // 打不断它: 先放行再等它退出, 最后才删暂存 ZIP, 任何失败
                    // 路径都不悬挂后台线程或让重载读到已删除/已关闭的资源。
                    releasePrepare.countDown()
                    if (!committed) runCatching { reload.await() }
                    stagedReload.archive.delete()
                }
            }
            return enabledAfterReload
        } finally {
            PackHost.resetForTest()
            runCatching { base.close() }
            runCatching { localRegistry.close() }
        }
    }

    /** 把 [prepareImport] 暂停在外部门闩上, 其余全部委托真实管理器。 */
    private class PausablePrepareManager(
        private val delegate: PackManager,
        private val prepareEntered: CountDownLatch,
        private val releasePrepare: CountDownLatch,
    ) : PackManager by delegate {

        override suspend fun prepareImport(
            input: InputStream,
            hint: PackImportHint,
        ): ImportPreview {
            prepareEntered.countDown()
            releasePrepare.await()
            return delegate.prepareImport(input, hint)
        }
    }

    /**
     * 符号链接 fail-closed: 不依赖宿主能否创建真实链接, 避免平台差异。
     *
     * 判定逻辑（`ensureNotSymbolicLink`）比较"父目录 canonical + 文件名"与
     * 条目自身 canonical: 相等才是普通文件。Android/Linux 的 canonical 会把
     * 符号链接解析到目标; Windows JVM 的 `File.getCanonicalPath` 不解析
     * reparse point（JDK 21 实测对文件/目录符号链接与 junction 均返回链接
     * 自身路径）, 所以在 Windows 上"先建真链接再断言红牌"只会走到普通文件
     * 路径——这正是此前用例在 Windows 上失败的根因, 也与运行账户有无
     * SeCreateSymbolicLink 权限无关。
     *
     * 这里用生产代码已提供的 canonical 解析注入点（默认值即
     * `File.getCanonicalPath`, `stage()`/`ofUri()` 等生产调用不受影响）
     * 精确模拟 Android/Linux 的解析结果: 目录中的普通文件 `linked.js`
     * 被解析到包外的 `outside.js`。断言仍完整走暂存器与指纹的真实遍历、
     * 真实判定与真实红牌路径, 并检查不留临时 ZIP。
     */
    @Test
    fun `symbolic links are fail-closed red cards`() {
        val root = devFolder("v1\n")
        val outside = File(workDir, "outside.js").apply { writeText("outside") }
        val linked = File(root, "linked.js").apply { writeText("outside") }
        val resolveAsSymlink: (File) -> String = { file ->
            if (file.canonicalFile == linked.canonicalFile) {
                outside.canonicalPath
            } else {
                file.canonicalPath
            }
        }

        val staged = expectFailure {
            PackDevFolderStager.stageDirectory(
                root = root,
                target = File(workDir, "symlink.zip"),
                canonicalPath = resolveAsSymlink,
            )
        }
        assertEquals(PackErrorCode.UNSUPPORTED, staged.diagnostic.code)
        assertTrue(staged.diagnostic.message.contains("符号链接"))
        assertFalse("符号链接红牌后不得留下临时 ZIP", File(workDir, "symlink.zip").exists())

        // 指纹遍历使用同一判定, 不会在监听侧静默跟随。
        val fingerprint = expectFailure {
            PackDevFolderFingerprint.ofFileTree(root, canonicalPath = resolveAsSymlink)
        }
        assertEquals(PackErrorCode.UNSUPPORTED, fingerprint.diagnostic.code)
        assertTrue(fingerprint.diagnostic.message.contains("符号链接"))
    }

    @Test
    fun `canonical resolution failure fails closed`() {
        // canonical 解析失败必须直接红牌, 而不是返回“非链接”后继续遍历。
        val canonicalFailure = expectFailure {
            PackDevFolderStager.ensureNotSymbolicLink(File(workDir, "pack.json"), "pack.json") {
                throw IOException("canonical failed")
            }
        }
        assertEquals(PackErrorCode.UNSUPPORTED, canonicalFailure.diagnostic.code)
        assertTrue(canonicalFailure.diagnostic.message.contains("符号链接"))
    }

    @Test
    fun `dev archive deletion reports ownership and leaves no residue`() {
        val cacheDir = File(workDir, PackDevFolderStager.CACHE_DIR_NAME).apply { mkdirs() }
        val root = devFolder("v1\n")
        val archive = File(cacheDir, "pack_dev_0123456789.zip")
        PackDevFolderStager.stageDirectory(root, archive)
        assertTrue(archive.isFile)

        assertEquals(
            PackDevFolderStager.ArchiveDeleteResult.DELETED,
            PackDevFolderStager.deleteArchive(archive, cacheDir),
        )
        assertFalse(archive.exists())
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
        assertEquals(
            PackDevFolderStager.ArchiveDeleteResult.ALREADY_MISSING,
            PackDevFolderStager.deleteArchive(archive, cacheDir),
        )

        val unmanaged = File(workDir, "pack_dev_unmanaged.zip").apply { writeText("x") }
        assertEquals(
            PackDevFolderStager.ArchiveDeleteResult.NOT_MANAGED,
            PackDevFolderStager.deleteArchive(unmanaged, cacheDir),
        )
        assertTrue(unmanaged.exists())
    }

    private suspend fun install(root: File, zipName: String): Pair<ImportPreview, PackInfo> {
        val staged = PackDevFolderStager.stageDirectory(root, File(workDir, zipName))
        val preview = prepare(staged.archive)
        return preview to commit(preview)
    }

    private suspend fun prepare(archive: File): ImportPreview =
        FileInputStream(archive).use { manager.prepareImport(it) }

    private suspend fun commit(preview: ImportPreview): PackInfo =
        manager.commitImport(preview.token, PackGrant(preview.permissionHash))

    private fun revisionDir(info: PackInfo): File =
        File(packsRoot, "${info.ref.id.value}/code/${info.ref.revision.value}")

    private fun devFolder(body: String): File {
        val root = File(workDir, "src-$PACK_ID").apply { mkdirs() }
        File(root, "pack.json").writeText(manifestJson())
        File(root, "main.js").writeText(body)
        File(root, "js").mkdirs()
        File(root, "js/extra.js").writeText("// extra\n")
        return root
    }

    /** 独立的包目录; [writeTool] 为 true 时声明一个写 MCP 工具。 */
    private fun packFolder(name: String, body: String, writeTool: Boolean): File {
        val root = File(workDir, name).apply { mkdirs() }
        File(root, "pack.json").writeText(manifestJson(mcpWriteTool = writeTool))
        File(root, "main.js").writeText(body)
        File(root, "js").mkdirs()
        File(root, "js/extra.js").writeText("// extra\n")
        return root
    }

    private fun manifestJson(
        description: String = "dev folder direct load",
        extraSourceCommand: Boolean = false,
        id: String = PACK_ID,
        mcpWriteTool: Boolean = false,
    ): String {
        val commands = buildString {
            append("""{"name": "hello", "component": "main", "source": true}""")
            if (extraSourceCommand) {
                append(""",
                    {"name": "hello2", "component": "main", "source": true}""")
            }
            if (mcpWriteTool) {
                append(""",
                    {"name": "$WRITE_COMMAND", "component": "main"}""")
            }
        }
        val capabilities = if (mcpWriteTool) {
            """["SOURCE_COMMANDS", "MCP_TOOLS"]"""
        } else {
            """["SOURCE_COMMANDS"]"""
        }
        val tools = if (mcpWriteTool) {
            """,
                "mcpTools": [
                    {"name": "$WRITE_TOOL", "command": "$WRITE_COMMAND",
                     "description": "demo write", "write": true}
                ]"""
        } else {
            ""
        }
        return """
            {
                "schemaVersion": 1,
                "id": "$id",
                "name": "Dev Folder Demo",
                "version": "1.0.0",
                "versionCode": 1,
                "packLib": ">=1.0.0 <2.0.0",
                "description": "$description",
                "capabilities": $capabilities,
                "components": [{"id": "main", "type": "js", "entry": "main.js"}],
                "commands": [$commands]$tools
            }
        """.trimIndent()
    }

    /**
     * 独立复算"目录内容哈希", 与框架 `ContentHasher.digestDirectory` 的
     * framing 相同(该类是 modules:pack 的 internal 实现, app 测试不能直接
     * 调用): 前缀 `pack-content/v1\n`, 文件按相对路径排序, 每项依次写入
     * 相对名 + 0 + 十进制长度 + 0 + 字节 + 0。忽略规则与暂存器一致。
     */
    private fun directorySha256(root: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(bytes: ByteArray) = digest.update(bytes)
        update("pack-content/v1\n".toByteArray(Charsets.UTF_8))
        val files = ArrayList<Pair<String, File>>()
        fun walk(directory: File, prefix: String) {
            directory.listFiles()?.sortedBy { it.name }?.forEach { child ->
                val name = child.name
                if (name.startsWith('.') || name == "__MACOSX") return@forEach
                val relative = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    walk(child, relative)
                } else {
                    files += relative to child
                }
            }
        }
        walk(root, "")
        files.sortedBy { it.first }.forEach { (relative, file) ->
            update(relative.toByteArray(Charsets.UTF_8))
            update(byteArrayOf(0))
            update(file.length().toString().toByteArray(Charsets.UTF_8))
            update(byteArrayOf(0))
            update(file.readBytes())
            update(byteArrayOf(0))
        }
        return digest.digest().joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun expectFailure(block: () -> Unit): PackException {
        try {
            block()
        } catch (expected: PackException) {
            return expected
        }
        fail("expected a typed PackException red card")
        throw AssertionError("unreachable")
    }

    private class DevFolderEnvironment(
        override val packsRoot: File,
    ) : PackHostEnvironment {
        override val platform = PackPlatform(
            sdkInt = 34,
            supportedAbis = setOf(NativeAbi.ARM64_V8A, NativeAbi.ARMEABI_V7A),
            pageSizeBytes = 4096,
        )
        override val frameworkPackLibVersion = PackLibVersion(1, 0, 0)
        override val defaultNativeLoadMode: NativeLoadMode = NativeLoadMode.FILE

        override fun runtimeProvider(kind: ComponentKind): PackRuntimeProvider? = null
    }

    private companion object {
        const val PACK_ID = "dev-folder-demo"
        const val OTHER_PACK_ID = "other-folder-demo"
        const val WRITE_TOOL = "demo_write"
        const val WRITE_COMMAND = "write_demo"
    }
}