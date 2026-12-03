package io.legado.app.ui.pack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 项 14 开发模式入口的源码契约: 管理页菜单提供独立的目录选择入口,
 * 目录交给 [io.legado.app.help.pack.PackDevFolderStager] 打成临时 ZIP 后,
 * 汇入既有 prepareImport 预览 + 确认对话框 + 授权 + commitImport 管线;
 * 提交成功后由 [io.legado.app.help.pack.PackDevFolderWatcher] 在进程内监听,
 * 文件变化时经 [io.legado.app.help.pack.PackDevFolderReloader] 自动重载。
 *
 * 目录内容到 revision 的真实行为由 PackDevFolderStagerTest 用真实管理器断言;
 * 这里只钉住接线位置, 防止后续改动把开发模式接成绕过确认的旁路安装,
 * 或把自动重载接成不经授权的静默扩权。
 */
class PackDevFolderEntryContractTest {

    @Test
    fun `menu exposes the dev folder entry`() {
        val menu = projectFile("src/main/res/menu/pack_manage.xml")
        assertTrue(menu.contains("@+id/menu_pack_import_dev_folder"))
        assertTrue(menu.contains("@string/pack_import_dev_folder"))
    }

    @Test
    fun `activity selects a directory and forwards it to the view model`() {
        val activity = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageActivity.kt"
        )
        assertTrue(
            activity.contains(
                "private val importDevFolder = registerForActivityResult(HandleFileContract())"
            )
        )
        assertTrue(activity.contains("viewModel.prepareDevImport(uri)"))
        assertTrue(activity.contains("R.id.menu_pack_import_dev_folder -> importDevFolder.launch"))
        assertTrue(activity.contains("mode = HandleFileContract.DIR"))
        assertTrue(activity.contains("R.string.pack_import_dev_folder_title"))
    }

    @Test
    fun `view model stages the folder then reuses the ordinary import pipeline`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"
        )
        val block = viewModel.substringAfter("fun prepareDevImport(uri: Uri)")
            .substringBefore("fun importFromText")
        assertTrue("prepareDevImport 未接线", block.isNotBlank())
        assertTrue(block.contains("startImport {"))
        assertTrue(block.contains("PackDevFolderFingerprint.ofUri(context, uri, PackHost.limits)"))
        assertTrue(block.contains("PackDevFolderStager.stage(context, uri, PackHost.limits)"))
        assertTrue(block.contains("prepareImportBlocking(Uri.fromFile(staged.archive), null)"))
        // 临时 ZIP 只服务预览, 无论成败都在 finally 删除并检查结果。
        val prepareIndex = block.indexOf("prepareImportBlocking(")
        assertTrue(block.indexOf("} finally {") > prepareIndex)
        assertTrue(block.contains("deleteDevArchive(staged.archive)"))
        // 预览与进度仍发布到管理页既有 LiveData (startImport), 不另开安装入口。
        assertTrue(viewModel.contains("importUiStateLiveData.postValue(state)"))
    }

    @Test
    fun `view model watches the dev folder and auto reloads through the same manager`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"
        )
        // 提交成功后启动进程内监听; 监听器用内容指纹而不是“再次选择目录”。
        assertTrue(viewModel.contains("PackDevFolderWatcher("))
        assertTrue(viewModel.contains("PackDevFolderFingerprint.ofUri(context, session.uri, PackHost.limits)"))
        assertTrue(viewModel.contains("startDevWatch("))
        assertTrue(viewModel.contains("stopDevWatch()"))
        // 自动重载仍走 prepareImport/commitImport 管线, 权限变化保留预览交确认框。
        assertTrue(viewModel.contains("PackDevFolderReloader.reload("))
        assertTrue(viewModel.contains("PackDevFolderReloader.Result.RequiresConfirmation"))
        assertTrue(viewModel.contains("importUiStateLiveData.postValue("))
        // 重载提交必须走宿主的原子迁移入口: 写工具授权不按重载开始时的
        // grant 快照播种, prepare 期间用户关闭的写工具不得被复活。
        assertTrue(
            "自动重载提交必须经 PackHost.commitDevReloadImport 原子迁移写授权",
            viewModel.contains("PackHost.commitDevReloadImport"),
        )
        // 页面/ViewModel 销毁时停止监听, 不留下后台线程。
        assertTrue(viewModel.contains("override fun onCleared()"))
    }

    @Test
    fun `ordinary reinstall of the same id retires the dev session`() {
        val viewModel = projectFile(
            "src/main/java/io/legado/app/ui/pack/PackManageViewModel.kt"
        )
        val commitBlock = viewModel
            .substringAfter("fun commitImport(grant: PackGrant)")
            .substringBefore("fun cancelImport()")
        assertTrue(
            "同 id 的非开发导入接管安装后必须终止旧开发会话",
            commitBlock.contains("devSession?.packId == info.ref.id"),
        )
        assertTrue(commitBlock.contains("stopDevWatch()"))
        // 自动重载按会话对应的安装 ref(revision+epoch)校验, 不再只比内容
        // 哈希或权限哈希; 工具授权按当前安装声明的工具重新合并。
        assertTrue(viewModel.contains("expectedRef = session.ref"))
        assertTrue(viewModel.contains("mergeReloadGrant("))
    }

    @Test
    fun `dev folder strings exist in both locales`() {
        val names = listOf(
            "pack_import_dev_folder",
            "pack_import_dev_folder_title",
            "pack_dev_reload_success",
            "pack_dev_reload_stopped",
        )
        val english = projectFile("src/main/res/values/strings_pack.xml")
        val chinese = projectFile("src/main/res/values-zh/strings_pack.xml")
        names.forEach { name ->
            assertTrue("values/strings_pack.xml missing $name", english.contains("name=\"$name\""))
            assertTrue(
                "values-zh/strings_pack.xml missing $name",
                chinese.contains("name=\"$name\""),
            )
        }
    }

    private fun projectFile(pathInApp: String): String =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?: error("Missing project file: $pathInApp")
}