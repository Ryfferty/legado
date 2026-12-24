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
 * - 恢复流程先校验、再恢复前备份、最后才恢复；进入恢复后不可取消，媒体与配置先应用并登记快照，
 *   所有数据表（含封面规则、自动任务规则）在同一事务内写入，事务提交后只做尽力执行的收尾；
 *   恢复出错时已应用的媒体与配置由快照撤销，接口再自动用恢复前备份回滚，失败不破坏现有数据（v2 D3）。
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
        val transactionStart = restore.indexOf("replacedReplaceRules = appDb.withTransaction {")
        val databaseCall = restore.indexOf("restoreDatabase(")
        val databaseStart = restore.indexOf("private suspend fun restoreDatabase(")
        val databaseEnd = restore.indexOf("private inline fun <reified T> fileToListT(")
        val unpackedStart = restore.indexOf("private suspend fun restoreUnpacked(")
        val restoreStart = restore.indexOf("private suspend fun restore(\n")
        val applyStart = restore.indexOf("private fun applyRestoredFiles(")
        val rollbackStart = restore.indexOf("suspend fun rollbackOrThrow(")
        val rollbackEnd = restore.indexOf("private fun extractBackup(")
        assertTrue(transactionStart >= 0)
        assertTrue(databaseCall > transactionStart)
        assertTrue(databaseStart > databaseCall)
        assertTrue(databaseEnd > databaseStart)
        assertTrue(unpackedStart >= 0)
        assertTrue(restoreStart > unpackedStart)
        assertTrue(applyStart > restoreStart)
        assertTrue(rollbackStart >= 0)
        assertTrue(rollbackEnd > rollbackStart)

        // 恢复分三步：应用媒体与配置（登记快照）→ 数据库事务 → 提交后的收尾。
        // 媒体与配置在事务之前应用；它们或事务本身失败时，数据库保持恢复前的状态，
        // 已应用的媒体与配置由快照撤销（RestoreSnapshot.kt）。
        val restoreBody = restore.substring(restoreStart, applyStart)
        assertTrue(restoreBody.contains("restoreWithSnapshot("))
        assertOrder(
            restoreBody,
            "applyNonDatabase = {",
            "applyRestoredFiles(",
            "commitDatabase = { checkCancelled ->",
            "replacedReplaceRules = appDb.withTransaction {",
            "restoreDatabase(",
            "afterCommit = { finishRestore(replacedReplaceRules, notifySuccess) }",
        )
        // 媒体、配置文件、偏好都在 applyRestoredFiles 中应用，并且先登记到快照
        val applyBody = restore.substring(applyStart, restore.indexOf("private fun restoreMediaDirectory("))
        assertOrder(
            applyBody,
            "snapshot.onRollback(\"阅读界面配置\")",
            "restoreMediaDirectory(snapshot, backupRoot, externalFiles, \"covers\", \"封面\")",
            "restoreMediaDirectory(snapshot, backupRoot, externalFiles, readRecordCoverDirectory, \"阅读记录封面\")",
            "restoreMediaDirectory(snapshot, backupRoot, externalFiles, \"bg\", \"阅读背景\")",
            "snapshot.replaceFile(File(ThemeConfig.configFilePath), source)",
            "snapshot.replaceFile(File(ReadBookConfig.configFilePath), source)",
            "snapshot.replaceFile(File(ReadBookConfig.shareConfigFilePath), source)",
            "snapshot.editPreferences(appCtx.defaultSharedPreferences) {",
            "snapshot.editPreferences(\n" +
                "                appCtx.getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE)",
            "ReadBookConfig.normalizeUnderlineConfigAfterRestore()",
        )
        // 替换规则的预览样例存放在偏好而不是数据库：等事务提交后尽力写入，失败只记录日志。
        // 收尾函数排在数据表恢复及其辅助函数之后（与执行顺序一致），区间取到 object 结束后的首个顶层函数之前
        val finishEnd = restore.indexOf("internal fun applyLegacyHighlightStyles(")
        assertTrue(finishEnd > restore.indexOf("private suspend fun finishRestore("))
        val finishBody = restore.substring(
            restore.indexOf("private suspend fun finishRestore("),
            finishEnd,
        )
        assertTrue(finishBody.contains("replacedReplaceRules?.let { (rules, insertedIds) ->"))
        assertTrue(finishBody.contains("ReplacePreviewConfig.saveImportedSamples("))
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
        // 应用内恢复保持可由用户取消：默认参数不改，取消时数据库写入由事务整体撤销，
        // 已应用的媒体与配置由快照恢复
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
    fun `every database write happens inside the single restore transaction`() {
        val restore = projectFile("app/src/main/java/io/legado/app/help/storage/Restore.kt")
        val restoreStart = restore.indexOf("private suspend fun restore(\n")
        val databaseStart = restore.indexOf("private suspend fun restoreDatabase(")
        val databaseEnd = restore.indexOf("private inline fun <reified T> fileToListT(")
        assertTrue(restoreStart >= 0 && databaseStart > restoreStart && databaseEnd > databaseStart)

        // 恢复流程（restore、应用媒体与配置、提交后的收尾）中只允许一处数据库访问：开启事务本身
        val orchestration = restore.substring(restoreStart, databaseStart).withoutComments()
        assertEquals(
            listOf("appDb.withTransaction"),
            Regex("appDb\\.[A-Za-z]+").findAll(orchestration).map { it.value }.toList(),
        )
        // 事务体之后的辅助函数（旧版高亮归属）只读取数据库
        val helpers = restore.substring(databaseEnd)
        assertFalse(Regex("Dao\\.(insert|upsert|update|delete|deleteAll|replaceAll|restore)").containsMatchIn(helpers))
        // 事务体内包含全部数据库写入，包括原先写在事务之外的封面规则（caches 表）与自动任务规则
        val databaseBody = restore.substring(databaseStart, databaseEnd)
        assertTrue(databaseBody.contains("BookCover.saveCoverRule(it)"))
        assertTrue(databaseBody.contains("appDb.autoTaskRuleDao.upsert(*restoredAutoTasks.toTypedArray())"))
        assertTrue(databaseBody.contains("CookieStore.restoreCookie(cookie.url, cookie.cookie)"))
        assertTrue(databaseBody.contains("applyLegacyHighlightOwners(highlights)"))

        // 事务提交之后没有任何数据库写入；收尾步骤全部尽力执行，失败只记录日志。
        // 区间与上一用例相同：收尾函数位于数据表恢复及其辅助函数之后
        val finishEnd = restore.indexOf("internal fun applyLegacyHighlightStyles(")
        assertTrue(finishEnd > restore.indexOf("private suspend fun finishRestore("))
        val finishBody = restore.substring(
            restore.indexOf("private suspend fun finishRestore("),
            finishEnd,
        ).withoutComments()
        assertFalse(Regex("appDb\\.[A-Za-z]").containsMatchIn(finishBody))
        assertFalse(Regex("[A-Za-z]+Dao\\.").containsMatchIn(finishBody))
        assertOrder(
            finishBody,
            "bestEffort(\"保存替换规则预览样例\")",
            "ReplacePreviewConfig.saveImportedSamples(",
            "bestEffort(\"刷新自动任务调度\") { AutoTaskScheduler.refresh(appCtx) }",
            "bestEffort(\"提示恢复成功\")",
            "bestEffort(\"切换应用图标\")",
            "bestEffort(\"同步壁纸主题\") { WallpaperTheme.syncWithPreferences(appCtx) }",
            "bestEffort(\"应用主题\") { ThemeConfig.applyDayNight(appCtx) }",
        )
        // 提交后的步骤一旦抛出异常，由 restoreWithSnapshot 兜底记录而不是向外抛出；
        // 提交阶段整体不响应取消，取消只在事务内的写表之间由 checkCancelled 生效
        val snapshot = projectFile("app/src/main/java/io/legado/app/help/storage/RestoreSnapshot.kt")
        val commitOrder = snapshot.substringAfter("internal suspend fun restoreWithSnapshot(")
        assertOrder(
            commitOrder,
            "applyNonDatabase()",
            "withContext(NonCancellable) {\n" +
                "            commitDatabase { callerContext.ensureActive() }",
            "committed = true",
            "if (!committed)",
            "withContext(NonCancellable) { snapshot.rollback() }",
            "throw cause",
            "withContext(NonCancellable) { finishCommit(snapshot, afterCommit, onAfterCommitFailure) }",
            "snapshot.commit()",
            "afterCommit()",
            "catch (error: Throwable)",
            "onAfterCommitFailure(error)",
        )
        // 事务体内每张表写入之前都检查调用方是否取消；取消只在写表之间生效，不会在提交之后回滚
        assertTrue(databaseBody.contains("checkCancelled: () -> Unit,"))
        assertTrue(Regex("\\n\\s+checkCancelled\\(\\)").findAll(databaseBody).count() >= 20)
        assertTrue(restore.contains("restoredCoverRule,\n                        checkCancelled,\n"))
    }

    @Test
    fun `restore replaces config files atomically and fails loudly instead of losing them`() {
        val restore = projectFile("app/src/main/java/io/legado/app/help/storage/Restore.kt")
        val snapshot = projectFile("app/src/main/java/io/legado/app/help/storage/RestoreSnapshot.kt")

        // 不再“先删除原文件再复制”，主题与阅读界面配置也不再吞掉异常
        assertFalse(restore.contains("FileUtils.delete(ThemeConfig.configFilePath)"))
        assertFalse(restore.contains("FileUtils.delete(ReadBookConfig.configFilePath)"))
        assertFalse(restore.contains("FileUtils.delete(ReadBookConfig.shareConfigFilePath)"))
        val applyBody = restore.substring(
            restore.indexOf("private fun applyRestoredFiles("),
            restore.indexOf("private fun restoreMediaDirectory("),
        )
        listOf(
            "ThemeConfig.configFilePath",
            "ReadBookConfig.configFilePath",
            "ReadBookConfig.shareConfigFilePath",
        ).forEach { pathConstant ->
            val call = "snapshot.replaceFile(File($pathConstant), source)"
            assertTrue("缺少原子替换：$pathConstant", applyBody.contains(call))
            val before = applyBody.substringBefore(call).takeLast(120)
            assertTrue("$pathConstant 的替换包在吞异常的 runCatching 中", !before.contains("runCatching"))
            assertTrue("$pathConstant 必须在备份文件存在时才替换", before.contains("?.let { source ->"))
        }
        // 替换本身先写同目录临时文件再重命名，任何一步失败都不删除原文件
        val atomicWrite = snapshot.substringAfter("private fun writeAtomically(")
            .substringBefore("internal fun restorePreferences(")
        assertTrue(atomicWrite.contains("File.createTempFile("))
        assertTrue(atomicWrite.contains("temporary.renameTo(target)"))
        assertFalse(atomicWrite.contains("target.delete()"))
        // 快照回滚写回原内容、整体恢复偏好、撤销媒体合并与内存缓存
        assertTrue(restore.contains("undoRetainedMediaRestore(externalFiles, directoryName, existed)"))
        assertTrue(restore.contains("discardRetainedMediaRestore(externalFiles, directoryName)"))
        assertTrue(restore.contains("BookCover.clearCoverRuleMemoryCache()"))
        assertTrue(restore.contains("CookieStore.evictCookieMemory(it.url)"))
        assertTrue(restore.contains("ThemeConfig.reloadConfigs()"))
        assertTrue(snapshot.contains("fun editPreferences("))
        assertTrue(snapshot.contains("restorePreferences(preferences, original)"))
    }

    private fun assertOrder(source: String, vararg expected: String) {
        var position = -1
        expected.forEach { text ->
            val next = source.indexOf(text)
            assertTrue("缺少或顺序不对：$text", next > position)
            position = next
        }
    }

    /** 去掉注释行：契约断言只针对代码，注释里提到的方法名不算数 */
    private fun String.withoutComments(): String = lineSequence()
        .filterNot { line ->
            val trimmed = line.trimStart()
            trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
        }
        .joinToString("\n")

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
