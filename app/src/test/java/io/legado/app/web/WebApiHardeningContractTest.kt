package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 上游 f1b17afa0（#1465）服务端移植的 fork 契约：
 * - `webDangerousOps` 默认开启（决策 D2），且不随备份导出/恢复；
 * - 上游的令牌轮换 / 外置令牌文件 / Keystore 手动令牌 / 启动调用一律不得进入 fork（决策 D5）；
 * - 新接口 `/backup`、`/restoreBackup*`、`/searchBook`、`/llms.txt` 的守卫与顺序；
 * - 恢复流程先校验、再恢复前备份、最后才恢复；进入恢复后不可取消，所有数据表在同一事务内写入，
 *   恢复出错时自动用恢复前备份回滚，失败不破坏现有数据（v2 D3）。
 */
class WebApiHardeningContractTest {

    @Test
    fun `web dangerous ops defaults to on and stays on this device`() {
        val appConfig = projectFile("app/src/main/java/io/legado/app/help/config/AppConfig.kt")
        val keys = projectFile("app/src/main/java/io/legado/app/constant/PreferKey.kt")
        val preferences = projectFile("app/src/main/res/xml/pref_config_other.xml")
        val backupConfig = projectFile("app/src/main/java/io/legado/app/help/storage/BackupConfig.kt")

        assertTrue(keys.contains("const val webDangerousOps = \"webDangerousOps\""))
        assertTrue(appConfig.contains("val webDangerousOps: Boolean"))
        assertTrue(
            appConfig.contains("getPrefBoolean(PreferKey.webDangerousOps, true)")
        )

        val switch = preferences.substringAfter("android:key=\"webDangerousOps\"")
            .substringBefore("/>")
        // 同一个 SwitchPreference 元素内（往前找）必须是默认开启
        val element = preferences.substringBefore("android:key=\"webDangerousOps\"")
            .substringAfterLast("<io.legado.app.lib.prefs.SwitchPreference")
        assertTrue(element.contains("android:defaultValue=\"true\""))
        assertTrue(switch.contains("android:summary=\"@string/web_dangerous_ops_summary\""))
        assertTrue(switch.contains("android:title=\"@string/web_dangerous_ops\""))
        // 不得插在访问令牌保护开关与令牌输入框之间
        assertTrue(
            preferences.indexOf("android:key=\"webDangerousOps\"") <
                preferences.indexOf("android:key=\"jsSourceApiTokenRequired\"")
        )

        val ignored = backupConfig.substringAfter("private val ignorePrefKeys = arrayOf(")
            .substringBefore(')')
        assertTrue(ignored.contains("PreferKey.jsSourceApiTokenRequired"))
        assertTrue(ignored.contains("PreferKey.webDangerousOps"))
        assertTrue(ignored.contains("PreferKey.jsSourceApiToken,"))
    }

    @Test
    fun `dangerous switch has titles in both maintained locales`() {
        val en = projectFile("app/src/main/res/values/strings.xml")
        val zh = projectFile("app/src/main/res/values-zh/strings.xml")

        assertTrue(en.contains("<string name=\"web_dangerous_ops\">"))
        assertTrue(en.contains("<string name=\"web_dangerous_ops_summary\">"))
        assertTrue(zh.contains("<string name=\"web_dangerous_ops\">"))
        assertTrue(zh.contains("<string name=\"web_dangerous_ops_summary\">"))
    }

    @Test
    fun `upstream token rotation and external token file are not ported`() {
        val forbidden = listOf(
            "onServiceStartToken",
            "ensureJsSourceApiToken",
            "regenerateJsSourceApiToken",
            "mirrorJsSourceApiToken",
            "syncTokenMirror",
            "setManualJsSourceApiToken",
            "manualJsSourceApiToken",
            "ApiTokenCipher",
            "ApiTokenKeyStore",
            "api_token.txt",
            "webTokenMirror",
            "jsSourceApiTokenManual",
            "jsSourceApiTokenCopy",
        )
        val sources = projectPath("app/src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
        val hits = sources.flatMap { file ->
            val text = file.readText()
            forbidden.filter { it in text }.map { marker -> "${file.name}: $marker" }
        }.toList()

        assertEquals(emptyList<String>(), hits)
        // fork 的稳定令牌仍是用户显式配置的值：服务启动不生成、不轮换
        val mcpService = projectFile("app/src/main/java/io/legado/app/service/McpService.kt")
        val webService = projectFile("app/src/main/java/io/legado/app/service/WebService.kt")
        assertTrue(
            mcpService.indexOf("AppConfig.jsSourceApiTokenRequired && token.isNullOrBlank()") <
                mcpService.indexOf("embeddedServer(")
        )
        assertFalse(webService.contains("AppConfig.jsSourceApiToken ="))
        assertFalse(mcpService.contains("AppConfig.jsSourceApiToken ="))
    }

    @Test
    fun `backup export is gated before any backup work`() {
        val body = function("private fun backupResponse(session: NanoHTTPD.IHTTPSession): Response")
        val guard = body.indexOf("WebDangerousOps.backupExportError(")
        val backup = body.indexOf("Backup.backupForLanTransferLocked(appCtx)")

        assertTrue(guard >= 0)
        assertTrue(backup > guard)
        // 令牌必须是严格令牌：不受访问令牌保护开关影响
        assertTrue(body.indexOf("hasValidTokenStrict(session.headers)") in guard until backup)
        // 导出的备份包含凭据：发送完毕即删除临时目录，并清理陈旧导出目录
        assertTrue(body.contains("DeleteDirectoryOnCloseInputStream(zip)"))
        assertTrue(body.contains("STALE_EXPORT_DIR_MILLIS"))
        assertTrue(body.contains("application/zip"))
    }

    @Test
    fun `search book requires the source api token before searching`() {
        val body = function("private fun searchBookResponse(session: NanoHTTPD.IHTTPSession): Response")
        val guard = body.indexOf("BookSourceController.hasValidJsSourceApiToken(session.headers)")
        val search = body.indexOf("SearchController.search(")

        assertTrue(guard >= 0)
        assertTrue(search > guard)
        assertTrue(body.contains("closeConnection = true"))
    }

    @Test
    fun `llms txt is public documentation and never carries the token value`() {
        val body = function("private fun llmsTxtResponse(origin: String?, uri: String): Response")

        // 只暴露“保护是否开启”，不读取令牌本身
        assertTrue(body.contains("AppConfig.jsSourceApiTokenRequired"))
        assertFalse(body.contains("AppConfig.jsSourceApiToken,"))
        assertFalse(body.contains("AppConfig.jsSourceApiToken)"))
        assertTrue(body.contains("AppConfig.webPort"))
        assertTrue(body.contains("AppConfig.mcpPort"))
        assertTrue(body.contains("AppConfig.mcpIdleTimeoutMinutes"))
        assertTrue(body.contains("packMcpToolDocs()"))
        assertTrue(body.contains("text/plain; charset=utf-8"))
        assertTrue(body.contains("addHeader(\"Cache-Control\", \"no-store\")"))
    }

    @Test
    fun `restore routes are dangerous posts gated before the body is read`() {
        val post = server().substringAfter("Method.POST ->").substringBefore("Method.GET ->")
        val gate = post.indexOf("uri in WebDangerousOps.dangerousPostRoutes")
        val parse = post.indexOf("preparePostBody(uri, session, files)")

        assertTrue(gate >= 0)
        assertTrue(parse > gate)
        assertTrue(post.contains("WebDangerousOps.dangerousRouteError("))
        // 恢复上传读取原始流，不经过 parseBody；其余 POST 仍走统一的请求体边界
        assertTrue(post.contains("postBodyGuardError(uri, session)"))
        assertTrue(post.contains("if (uri == \"/restoreBackup\")"))
        // 无论成败都关闭连接
        assertTrue(post.contains("shouldCloseConnection = true"))
    }

    @Test
    fun `restore validates the archive and takes a pre-restore backup before restoring`() {
        val body = function("private suspend fun restoreZip(zip: File, restart: Boolean, lanTransfer: Boolean): ReturnData")
        val validate = body.indexOf("LanBackupTransfer.validateBackupArchive(")
        val space = body.indexOf("LanBackupTransfer.requireRestoreSpace(")
        val preBackup = body.indexOf("createPreRestoreBackup(preDir, lanTransfer)")
        val restore = body.indexOf("Restore.restoreOrThrow(appCtx, Uri.fromFile(zip), lanTransfer = lanTransfer, uncancellable = true)")

        assertTrue(validate >= 0)
        assertTrue(space > validate)
        assertTrue(preBackup > space)
        assertTrue(restore > preBackup)
        // 校验或恢复前备份失败：直接返回错误，位于恢复调用之前
        val beforeRestore = body.substring(0, restore)
        assertTrue(beforeRestore.contains("备份文件校验失败，未执行恢复"))
        assertTrue(beforeRestore.contains("恢复空间不足，未执行恢复"))
        assertTrue(beforeRestore.contains("恢复前备份失败，已取消恢复"))
        // 校验沿用局域网恢复已有的路径穿越防护，并限制解压体积
        assertTrue(body.contains("maxEntries = WEB_RESTORE_MAX_ENTRIES"))
        assertTrue(body.contains("maxBytes = WEB_RESTORE_MAX_UNCOMPRESSED_BYTES"))
        // 恢复与应用内恢复共用同一入口（同一把 backupRestoreMutex）
        assertTrue(body.contains("PRE_RESTORE_KEEP"))
        // Web 恢复一旦开始不可取消：客户端断开也不能让恢复半途而废
        assertTrue(body.contains("uncancellable = true"))
        // 清理旧备份时排除本次生成的恢复前备份——它是失败后自动回滚的依据
        assertTrue(body.contains("?.filter { it != preRestore.file }"))
        assertTrue(body.contains("?.drop(PRE_RESTORE_KEEP - 1)"))
    }

    @Test
    fun `a failed restore rolls back from the pre-restore backup`() {
        val body = function("private suspend fun restoreZip(zip: File, restart: Boolean, lanTransfer: Boolean): ReturnData")
        val restore = body.indexOf("Restore.restoreOrThrow(")
        val rollback = body.indexOf("return rollbackFailedRestore(preRestore, e)")

        // 恢复执行抛出的非取消异常一律转入自动回滚，不再只返回备份路径
        assertTrue(restore >= 0)
        assertTrue(rollback > restore)
        assertFalse(body.contains("恢复前备份位于 ${'$'}{preDir.absolutePath}\""))

        val rollbackBody = function(
            "private suspend fun rollbackFailedRestore(preRestore: PreRestoreBackup, cause: Exception): ReturnData"
        )
        // 回滚用恢复前备份，按其生成语义（lan / lan_fallback 走局域网语义，full 走完整语义）
        assertTrue(rollbackBody.contains("Restore.rollbackOrThrow("))
        assertTrue(rollbackBody.contains("Uri.fromFile(preRestore.file)"))
        assertTrue(rollbackBody.contains("lanTransfer = preRestore.lanMode"))
        // 等待锁与执行回滚都不响应取消
        assertTrue(rollbackBody.contains("withContext(NonCancellable)"))
        assertTrue(rollbackBody.contains("catch (e: CancellationException)"))
        // 两种结果都给出恢复前备份的路径；回滚失败必须明确告知需要手动恢复
        assertTrue(rollbackBody.contains("已用恢复前备份回滚"))
        assertTrue(rollbackBody.contains("自动回滚未完成"))
        assertTrue(rollbackBody.contains("请立即用恢复前备份手动恢复"))
        assertTrue(rollbackBody.contains("preRestore.file.absolutePath"))
    }

    @Test
    fun `restore from url only accepts http and https and caps the download`() {
        val body = function("private suspend fun restoreFromUrl(postData: String?): ReturnData")

        assertTrue(body.contains("parsed.scheme !in setOf(\"http\", \"https\")"))
        assertTrue(body.contains("RestoreRequest.parse(postData)"))
        assertTrue(body.contains("restoreZip(zip, request.restart == true, lanTransfer)"))
        // 临时文件在 finally 中删除
        val download = function("private fun downloadZip(url: String, target: File)")
        assertTrue(download.contains("check(total <= MAX_RESTORE_BYTES)"))
        assertTrue(download.contains("connectTimeout = 15_000"))
        assertTrue(download.contains("readTimeout = 60_000"))
    }

    @Test
    fun `restore upload reads exactly the declared length and cleans up`() {
        val body = function("private suspend fun restoreFromUpload(session: NanoHTTPD.IHTTPSession): ReturnData")

        assertTrue(body.contains("while (remaining > 0L)"))
        assertTrue(body.contains("if (read < 0) break"))
        assertTrue(body.contains("isIncompleteUpload(zip, contentLength)"))
        assertTrue(body.contains("上传不完整"))
        assertTrue(body.contains("请求体为空，请上传 zip"))
        // 不能关闭 socket 输入流，否则响应发不出去
        assertFalse(body.contains("input.close()"))
        assertTrue(body.contains("zip.delete()"))
    }

    @Test
    fun `fork private data is neither backed up nor restored by the restore flow`() {
        val backup = projectFile("app/src/main/java/io/legado/app/help/storage/Backup.kt")
        val restore = projectFile("app/src/main/java/io/legado/app/help/storage/Restore.kt")
        listOf(backup, restore).forEach { text ->
            // 扩展包目录、MCP 权限文件、访问令牌偏好文件都不在备份/恢复范围内
            assertFalse(text.contains("PACKS_DIR_NAME"))
            assertFalse(text.contains("\"packs\""))
            assertFalse(text.contains("builtin-tool-permissions"))
            assertFalse(text.contains("js_source_api_credentials"))
            assertFalse(text.contains("JS_SOURCE_API_PREFS"))
        }
        // 恢复偏好时仍按 ignorePrefKeys 过滤
        assertTrue(restore.contains("BackupConfig.keyIsNotIgnore(key)"))
    }

    @Test
    fun `restore writes every table in one transaction and rollback reuses the restore path`() {
        val restore = projectFile("app/src/main/java/io/legado/app/help/storage/Restore.kt")
        val transactionStart = restore.indexOf("val replacedReplaceRules = appDb.withTransaction {")
        val databaseCall = restore.indexOf("restoreDatabase(")
        val databaseStart = restore.indexOf("private suspend fun restoreDatabase(")
        val databaseEnd = restore.indexOf("private inline fun <reified T> fileToListT(")
        val unpackedStart = restore.indexOf("private suspend fun restoreUnpacked(")
        val restoreStart = restore.indexOf("private suspend fun restore(\n")
        val rollbackStart = restore.indexOf("suspend fun rollbackOrThrow(")
        val rollbackEnd = restore.indexOf("private fun extractBackup(")
        assertTrue(transactionStart >= 0)
        assertTrue(databaseCall > transactionStart)
        assertTrue(databaseStart > databaseCall)
        assertTrue(databaseEnd > databaseStart)
        assertTrue(unpackedStart >= 0)
        assertTrue(restoreStart > unpackedStart)
        assertTrue(rollbackStart >= 0)
        assertTrue(rollbackEnd > rollbackStart)

        // 所有数据表在同一个数据库事务内写入：任一表写入失败、或事务开始前被取消时整体回滚
        val restoreBody = restore.substring(restoreStart, databaseStart)
        assertTrue(restoreBody.indexOf("appDb.withTransaction {") >= 0)
        // 替换规则的预览样例存放在偏好而不是数据库：等事务提交后再写，回滚时不留下孤儿样例
        assertTrue(restoreBody.contains("replacedReplaceRules?.let { (rules, insertedIds) ->"))
        assertTrue(restoreBody.indexOf("ReplacePreviewConfig.saveImportedSamples(") > restoreBody.indexOf("appDb.withTransaction {"))
        // 媒体与偏好配置先于数据表恢复：它们出错时数据库尚未被改动，事务失败时也不会留下已写入的表
        val transactionAt = restoreBody.indexOf("appDb.withTransaction {")
        assertTrue(restoreBody.indexOf("restoreBackupMediaDirectory(File(path), appCtx.externalFiles, \"covers\")") in 0 until transactionAt)
        assertTrue(restoreBody.indexOf("backgroundRestoreResult?.getOrThrow()") in 0 until transactionAt)
        assertTrue(restoreBody.indexOf("edit.apply()") in 0 until transactionAt)
        // 数据库阶段是挂起函数但不切换调度器：唯一的挂起 DAO 调用由 Room 在事务线程上直接执行，
        // 保证所有表写入落在同一个事务里
        val databaseBody = restore.substring(databaseStart, databaseEnd)
        assertTrue(databaseStart >= 0 && restore.substring(databaseStart, databaseStart + 40).startsWith("private suspend fun restoreDatabase("))
        assertTrue(databaseBody.contains("val restoredBookUrls = hashSetOf<String>()"))
        assertTrue(databaseBody.contains("replacedReplaceRules = it to insertedIds"))
        assertFalse(databaseBody.contains("saveImportedSamples("))
        assertFalse(databaseBody.contains("withContext"))
        // 进入恢复前确认调用方未取消；局域网恢复与 Web 恢复开始后都不响应取消
        val unpackedBody = restore.substring(unpackedStart, restoreStart)
        assertTrue(unpackedBody.indexOf("currentCoroutineContext().ensureActive()") >= 0)
        assertTrue(unpackedBody.indexOf("currentCoroutineContext().ensureActive()") < unpackedBody.indexOf("withContext(NonCancellable)"))
        assertTrue(unpackedBody.contains("if (lanTransfer || uncancellable)"))
        // 应用内恢复保持可由用户取消：默认参数不改，取消时数据库写入由事务整体回滚
        assertTrue(restore.contains("uncancellable: Boolean = false,"))
        assertTrue(restore.contains("notifySuccess: Boolean = true,"))
        assertTrue(restore.contains("restoreUnpacked(Backup.backupPath)"))
        // 成功提示受 notifySuccess 控制
        assertTrue(restore.contains("if (notifySuccess) appCtx.toastOnUi(R.string.restore_success)"))
        // 回滚入口：不可取消、不提示“恢复成功”、不改写上次备份时间
        val rollbackBody = restore.substring(rollbackStart, rollbackEnd)
        assertTrue(rollbackBody.contains("uncancellable = true"))
        assertTrue(rollbackBody.contains("notifySuccess = false"))
        assertTrue(rollbackBody.contains("LocalConfig.lastBackup = lastBackup"))
        assertTrue(rollbackBody.contains("restoreOrThrow("))
    }

    @Test
    fun `restart after restore is opt in and reuses the app restart path`() {
        val body = function("private suspend fun restoreZip(zip: File, restart: Boolean, lanTransfer: Boolean): ReturnData")
        val decision = body.indexOf("RestoreRequest.restartSkipReason(")
        val schedule = body.indexOf("scheduleRestart()")

        assertTrue(decision >= 0)
        assertTrue(schedule > decision)
        assertTrue(body.contains("requested = restart"))
        assertTrue(body.contains("mcpServiceRunning = McpService.isRun"))
        assertTrue(body.contains("data[\"restartSkipped\"]"))

        val scheduler = function("private fun scheduleRestart(): Boolean")
        assertTrue(scheduler.contains("LifecycleHelp.getTopActivity() == null || McpService.isRun"))
        assertTrue(scheduler.contains("appCtx.restart()"))
        assertFalse(scheduler.contains("exitProcess"))
    }

    @Test
    fun `pack routes still run before the generic post path reads a body`() {
        val server = server()
        val pack = server.indexOf("PackRoutes.isPackPath(uri)) {")
        val post = server.indexOf("Method.POST ->")
        val parse = server.indexOf("session.parseBody(files)")

        assertTrue(pack >= 0)
        assertTrue(post > pack)
        assertTrue(parse > post)
        assertTrue(server.contains("return servePackRequest(session)"))
    }

    @Test
    fun `ordinary post routes keep their behaviour`() {
        val server = server()
        val post = server.substringAfter("Method.POST ->").substringBefore("Method.GET ->")

        // postData 仍只来自请求体；不引入上游“query 里的 postData 也可以”的回退
        assertTrue(post.contains("val postData = files[\"postData\"]"))
        assertFalse(post.contains("session.parameters[\"postData\"]"))
        // 既有分派原样保留
        listOf(
            "\"/saveBookSource\" -> BookSourceController.saveSource(postData)",
            "\"/saveBook\" -> BookController.saveBook(postData)",
            "\"/saveBookProgress\" -> BookController.saveBookProgress(postData)",
            "\"/saveReadConfig\" -> BookController.saveWebReadConfig(postData)",
            "\"/saveRssSource\" -> RssSourceController.saveSource(postData)",
            "\"/testReplaceRule\" -> ReplaceRuleController.testRule(postData)",
        ).forEach { assertTrue("缺少既有分派：$it", post.contains(it)) }
        // 普通写接口未被纳入严格令牌/危险开关（决策 D6）
        assertFalse(post.contains("uri == \"/saveBook\" ->"))
    }

    private fun server(): String = projectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")

    /** 截取 HttpServer 中某个成员函数的正文（从签名到下一个同级成员声明或 companion object） */
    private fun function(signature: String): String {
        val server = server()
        val start = server.indexOf(signature)
        require(start >= 0) { "HttpServer 缺少 $signature" }
        val from = start + signature.length
        val boundaries = listOf("\n    private ", "\n    companion object ")
            .map { marker -> server.indexOf(marker, from) }
            .filter { it >= 0 }
        val next = boundaries.minOrNull()
        return if (next == null) server.substring(start) else server.substring(start, next)
    }

    private fun projectFile(path: String): String = projectPath(path).readText().replace("\r\n", "\n")

    private fun projectPath(path: String): File {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val repositoryRoot = generateSequence(userDirectory) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(repositoryRoot) { "Repository root not found from $userDirectory" }
        return File(repositoryRoot, path)
    }
}
