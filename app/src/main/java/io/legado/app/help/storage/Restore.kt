package io.legado.app.help.storage

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.graphics.Typeface
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import com.google.gson.JsonElement
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.constant.AppConst.androidId
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookHighlight
import io.legado.app.data.entities.BookMemo
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.HighlightRule
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.mergeRestoredReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppCacheManager
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.HighlightStyle
import io.legado.app.help.LauncherIconHelp
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.normalizeLegacyPersistedCover
import io.legado.app.help.book.upType
import io.legado.app.help.config.BookshelfReadProgressMode
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ReplacePreviewConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.help.http.CookieStore
import io.legado.app.lib.theme.WallpaperTheme
import io.legado.app.model.VideoPlay.VIDEO_PREF_NAME
import io.legado.app.model.BookCover
import io.legado.app.model.localBook.LocalBook
import io.legado.app.service.AutoTaskScheduler
import io.legado.app.ui.font.installFontFile
import io.legado.app.utils.ACache
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.LogUtils
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalFiles
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.openInputStream
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.util.UUID

internal fun parseCookieBackup(json: String): List<Cookie> {
    return GSONStrict.fromJsonArray<JsonElement>(json).getOrThrow().map { element ->
        require(element.isJsonObject)
        val url = element.asJsonObject.get("url")
        val cookie = element.asJsonObject.get("cookie")
        require(url != null && url.isJsonPrimitive && url.asJsonPrimitive.isString)
        require(cookie != null && cookie.isJsonPrimitive && cookie.asJsonPrimitive.isString)
        Cookie(url.asString.also { require(it.isNotBlank()) }, cookie.asString)
    }
}

private val runtimeSourceCachePrefixes = arrayOf(
    "v_",
    "userInfo_",
    "loginHeader_",
    "sourceVariable_",
    "infoMap_",
)

internal fun isRuntimeSourceCacheKey(key: String): Boolean {
    return runtimeSourceCachePrefixes.any { prefix ->
        key.startsWith(prefix) && key.length > prefix.length
    }
}

internal fun parseRuntimeSourceCacheBackup(json: String): List<Cache> {
    val latestByKey = linkedMapOf<String, Cache>()
    GSONStrict.fromJsonArray<JsonElement>(json).getOrThrow().forEach { element ->
        require(element.isJsonObject)
        val objectElement = element.asJsonObject
        val keyElement = objectElement.get("key")
        require(keyElement != null && keyElement.isJsonPrimitive && keyElement.asJsonPrimitive.isString)
        val key = keyElement.asString
        require(isRuntimeSourceCacheKey(key))

        val valueElement = objectElement.get("value")
        require(
            valueElement != null && (valueElement.isJsonNull ||
                (valueElement.isJsonPrimitive && valueElement.asJsonPrimitive.isString))
        )
        val deadlineElement = objectElement.get("deadline")
        require(
            deadlineElement != null && deadlineElement.isJsonPrimitive &&
                deadlineElement.asJsonPrimitive.isNumber
        )
        val deadline = deadlineElement.asJsonPrimitive.asString.toLongOrNull()
            ?: throw IllegalArgumentException("deadline must be an integer")
        require(deadline >= 0L)
        latestByKey[key] = Cache(
            key = key,
            value = if (valueElement.isJsonNull) null else valueElement.asString,
            deadline = deadline,
        )
    }
    return latestByKey.values.toList()
}

/**
 * 恢复
 */
object Restore {

    private const val TAG = "Restore"

    /**
     * 应用内恢复（可由用户取消）。与 [restoreOrThrow] 使用同一套解包规则（解压上限、
     * 按本机忽略项跳过本地书籍副本），失败时提示原因；解包目录在恢复结束后清理，
     * 不留副本。
     */
    suspend fun restore(context: Context, uri: Uri): Unit = backupRestoreMutex.withLock {
        LogUtils.d(TAG, "开始恢复备份 uri:$uri")
        try {
            kotlin.runCatching {
                extractBackup(context, uri, Backup.backupPath, lanTransfer = false)
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.put("复制解压文件出错\n${it.localizedMessage}", it)
                return
            }
            kotlin.runCatching {
                restoreUnpacked(Backup.backupPath)
            }.onFailure {
                if (it is CancellationException) throw it
                appCtx.toastOnUi("恢复备份出错\n${it.localizedMessage}")
                AppLog.put("恢复备份出错\n${it.localizedMessage}", it)
            }
        } finally {
            FileUtils.delete(Backup.backupPath)
        }
    }

    /**
     * 恢复备份，失败时抛出异常（已在等待锁时被取消的恢复不会执行）。
     *
     * 数据表在同一个数据库事务内写入；媒体、配置文件与偏好在事务之前应用并登记快照，
     * 事务提交之前失败或被取消时，数据库与这些非数据库数据都保持恢复前的状态（见 [restore]）。
     * 事务提交之后只剩尽力执行的收尾，不再抛出异常。
     *
     * @param uncancellable 进入恢复后不再响应协程取消：Web 恢复接口使用，
     *   客户端断开也不能让恢复半途而废。应用内恢复保持可由用户取消：取消在数据库事务的写表之间生效，
     *   此时数据库写入由 [restore] 中的事务整体撤销，已应用的媒体与配置由快照恢复；
     *   最后一张表开始写入后不再中止，恢复会完整提交。
     * @param notifySuccess 恢复成功后是否提示“恢复成功”，自动回滚时为 false。
     */
    suspend fun restoreOrThrow(
        context: Context,
        uri: Uri,
        lanTransfer: Boolean = false,
        uncancellable: Boolean = false,
        notifySuccess: Boolean = true,
    ) = backupRestoreMutex.withLock {
        LogUtils.d(TAG, "开始恢复备份 uri:$uri")
        val restorePath = if (lanTransfer) {
            File(context.cacheDir, "lan_backup/restore/${UUID.randomUUID()}").absolutePath
        } else {
            Backup.backupPath
        }
        // 解包目录可能含有恢复出的本地书籍副本，无论成败都在恢复结束后清理。
        try {
            extractBackup(context, uri, restorePath, lanTransfer)
            restoreUnpacked(restorePath, lanTransfer, uncancellable, notifySuccess)
        } finally {
            FileUtils.delete(restorePath)
        }
    }

    /**
     * 恢复失败后的自动回滚：用恢复前备份把数据恢复到恢复前的状态。
     *
     * 等待锁与执行回滚都不响应取消（调用方断开后回滚仍要完成），不提示“恢复成功”，
     * 也不改写“上次备份时间”。
     */
    suspend fun rollbackOrThrow(
        context: Context,
        uri: Uri,
        lanTransfer: Boolean = false,
    ) {
        val lastBackup = LocalConfig.lastBackup
        try {
            restoreOrThrow(
                context,
                uri,
                lanTransfer = lanTransfer,
                uncancellable = true,
                notifySuccess = false,
            )
        } finally {
            LocalConfig.lastBackup = lastBackup
        }
    }

    /**
     * 解包备份到 [targetPath]。解压后的总字节数受目标分区剩余空间限制（局域网恢复另受
     * 传输上限约束），条目数也有限制；本机忽略本地书时不解出 `localBooks/` 下的副本。
     * 路径穿越由 [ZipUtils] 的条目校验拒绝。
     */
    private fun extractBackup(
        context: Context,
        uri: Uri,
        targetPath: String = Backup.backupPath,
        lanTransfer: Boolean = false,
    ) {
        FileUtils.delete(targetPath)
        val directory = File(targetPath)
        check(directory.mkdirs() || directory.isDirectory)
        val available = directory.usableSpace - MIN_FREE_SPACE_BYTES
        require(available > 0) { "恢复空间不足" }
        val ignoreBooks = BackupConfig.ignoreLocalBook
        val input = if (uri.isContentScheme()) {
            DocumentFile.fromSingleUri(context, uri)!!.openInputStream()!!
        } else {
            File(uri.path!!).inputStream()
        }
        input.use {
            ZipUtils.unZipBackup(
                it, directory,
                if (lanTransfer) minOf(available, LAN_BACKUP_MAX_UNCOMPRESSED_BYTES) else available,
                if (lanTransfer) LAN_BACKUP_MAX_ENTRIES else Int.MAX_VALUE
            ) { entry -> !ignoreBooks || !entry.startsWith("$localBookBackupDirectory/") }
        }
    }

    suspend fun restoreLocked(path: String, lanTransfer: Boolean = false) {
        backupRestoreMutex.withLock {
            restoreUnpacked(path, lanTransfer)
        }
    }

    private suspend fun restoreUnpacked(
        path: String,
        lanTransfer: Boolean = false,
        uncancellable: Boolean = false,
        notifySuccess: Boolean = true,
    ) {
        // 进入恢复前确认调用方没有取消：排队期间被取消的恢复不执行。
        currentCoroutineContext().ensureActive()
        // 局域网恢复与带本地书籍副本的恢复需要额外的外部存储空间，空间不足时在改动任何数据之前失败。
        val root = File(path)
        val bookBytes = localBookRestoreBytes(root)
        if (lanTransfer || bookBytes != 0L) {
            LanBackupTransfer.requireRestoreMediaSpace(
                appCtx, root, includeBackgrounds = !BackupConfig.ignoreReadConfig, extraBytes = bookBytes
            )
        }
        if (lanTransfer || uncancellable) {
            // 恢复一旦开始就必须跑完：局域网恢复与 Web 恢复都不因调用方被取消而半途而废。
            withContext(NonCancellable) {
                restore(path, lanTransfer, notifySuccess)
            }
        } else {
            restore(path, lanTransfer, notifySuccess)
        }
        // 数据表已经提交，更新“上次备份时间”只是收尾：失败也只记录日志，不作为恢复失败处理。
        runCatching {
            LocalConfig.lastBackup = System.currentTimeMillis()
        }.onFailure {
            AppLog.put("更新上次备份时间出错，已忽略\n${it.localizedMessage}", it)
        }
    }

    private suspend fun restore(
        path: String,
        lanTransfer: Boolean = false,
        notifySuccess: Boolean = true,
    ) {
        val password = LocalConfig.password
        val aes = BackupAES(password)
        val backupRoot = File(path)
        val restoredPreferences = readPreferenceSnapshot(appCtx, path, "config")
        val restoredVideoPreferences = readPreferenceSnapshot(appCtx, path, "videoConfig")
        val restoredCookies = if (!lanTransfer && !BackupConfig.ignoreCookies) {
            File(path, BackupConfig.cookieFileName).takeIf { it.exists() }?.let { file ->
                if (password.isNullOrBlank()) {
                    throw NoStackTraceException(
                        appCtx.getString(R.string.cookie_backup_password_required)
                    )
                }
                parseCookieBackup(aes.decryptStr(file.readText()))
            }
        } else {
            null
        }
        val restoredRuntimeSourceCaches = if (!lanTransfer &&
            !BackupConfig.ignoreSourceVariables
        ) {
            File(path, BackupConfig.runtimeSourceCacheFileName).takeIf { it.exists() }?.let { file ->
                if (password.isNullOrBlank()) {
                    throw NoStackTraceException(
                        appCtx.getString(R.string.source_variables_backup_password_required)
                    )
                }
                val raw = file.readText()
                val json = if (raw.isJsonArray()) {
                    raw
                } else {
                    aes.decryptStr(raw)
                }
                parseRuntimeSourceCacheBackup(json)
            }
        } else {
            null
        }
        val restoredAutoTasks = fileToListT<AutoTaskRule>(path, "autoTask.json")
        val restoredCoverRule = File(path, BookCover.configFileName).takeIf { it.exists() }?.let { file ->
            kotlin.runCatching { file.readText() }
                .onFailure { AppLog.put("恢复封面规则出错\n${it.localizedMessage}", it) }
                .getOrNull()
        }
        // 封面规则与 Cookie 的内存副本会在数据表事务内被改写；事务撤销后这些内存副本需要一并失效。
        val snapshot = RestoreStateSnapshot { message, error -> AppLog.put(message, error) }
        restoredCoverRule?.let {
            snapshot.onRollback("封面规则内存缓存") { BookCover.clearCoverRuleMemoryCache() }
        }
        restoredCookies
            ?.filter { cookie -> cookie.url.isNotBlank() && '|' !in cookie.url }
            ?.takeIf { it.isNotEmpty() }
            ?.let { cookies ->
                snapshot.onRollback("Cookie 内存缓存") {
                    cookies.forEach { CookieStore.evictCookieMemory(it.url) }
                }
            }
        var replacedReplaceRules: Pair<List<ReplaceRule>, List<Long>>? = null
        var restoredFontPaths: Map<String, String> = emptyMap()
        // 第二步应用媒体、配置文件与偏好，每一处改动都先登记到快照、可以撤销；
        // 第三步在同一个数据库事务内写入全部数据表。事务提交之前任何一步失败或被取消时，
        // 数据库保持恢复前的状态（事务未提交或已撤销），非数据库数据由快照恢复到恢复前的状态；
        // 事务提交之后只剩下尽力执行的收尾，不会再触发调用方的回滚。
        restoreWithSnapshot(
            snapshot = snapshot,
            applyNonDatabase = {
                restoredFontPaths = applyRestoredFiles(
                    path,
                    lanTransfer,
                    aes,
                    snapshot,
                    restoredPreferences,
                    restoredVideoPreferences,
                )
            },
            commitDatabase = { checkCancelled ->
                replacedReplaceRules = appDb.withTransaction {
                    restoreDatabase(
                        path,
                        backupRoot,
                        lanTransfer,
                        aes,
                        restoredCookies,
                        restoredRuntimeSourceCaches,
                        restoredAutoTasks,
                        restoredFontPaths,
                        restoredCoverRule,
                        checkCancelled,
                        snapshot,
                    )
                }
            },
            afterCommit = { finishRestore(replacedReplaceRules, notifySuccess) },
            onAfterCommitFailure = {
                AppLog.put("恢复收尾出错，已忽略\n${it.localizedMessage}", it)
            },
        )
    }

    /**
     * 应用媒体、配置文件与偏好，所有改动都先登记到 [snapshot]。
     *
     * 本函数不挂起，调用方被取消也不会停在两步之间。这里的任何失败、以及随后数据表事务的失败，
     * 都会由 [RestoreStateSnapshot.rollback] 把已应用的改动撤销，然后原样抛出原因。
     */
    private fun applyRestoredFiles(
        path: String,
        lanTransfer: Boolean,
        aes: BackupAES,
        snapshot: RestoreStateSnapshot,
        restoredPreferences: Map<String, *>?,
        restoredVideoPreferences: Map<String, *>?,
    ): Map<String, String> {
        val backupRoot = File(path)
        val externalFiles = appCtx.externalFiles
        // 回滚按登记的逆序执行。“重新加载到内存”要读回恢复前的文件与偏好，
        // 所以必须先于对应的文件、偏好改动登记，回滚时才会排在它们之后。
        if (!BackupConfig.ignoreReadConfig || restoredPreferences != null) {
            snapshot.onRollback("阅读界面配置") {
                ReadBookConfig.initConfigs()
                ReadBookConfig.initShareConfig()
                ReadBookConfig.apply {
                    comicStyleSelect = appCtx.getPrefInt(PreferKey.comicStyleSelect)
                    readStyleSelect = appCtx.getPrefInt(PreferKey.readStyleSelect)
                    shareLayout = appCtx.getPrefBoolean(PreferKey.shareLayout)
                    hideStatusBar = appCtx.getPrefBoolean(PreferKey.hideStatusBar)
                    hideNavigationBar = appCtx.getPrefBoolean(PreferKey.hideNavigationBar)
                    autoReadSpeed = appCtx.getPrefInt(PreferKey.autoReadSpeed, 46)
                }
            }
        }
        File(backupRoot, ThemeConfig.configFileName).takeIf { it.exists() }?.let {
            snapshot.onRollback("主题配置") { ThemeConfig.reloadConfigs() }
        }
        // 封面、阅读记录封面与阅读背景先于数据表恢复：合并前的原目录保留到数据表事务提交，
        // 事务失败时由 [undoRetainedMediaRestore] 换回。
        restoreMediaDirectory(snapshot, backupRoot, externalFiles, "covers", "封面")
        restoreMediaDirectory(snapshot, backupRoot, externalFiles, readRecordCoverDirectory, "阅读记录封面")
        if (!BackupConfig.ignoreReadConfig) {
            restoreMediaDirectory(snapshot, backupRoot, externalFiles, "bg", "阅读背景")
        }
        // 阅读字体在事务之前安装并登记回滚，恢复失败时恢复到恢复前的字体文件。
        val fontPaths = if (BackupConfig.ignoreReadConfig) {
            emptyMap()
        } else {
            restoreReadingFontsWithSnapshot(snapshot, backupRoot, externalFiles)
        }
        File(backupRoot, DirectLinkUpload.ruleFileName).takeIf {
            !lanTransfer && it.exists()
        }?.let { file ->
            runCatching {
                val cache = ACache.get(cacheDir = false)
                val previous = cache.getAsString(DirectLinkUpload.ruleFileName)
                val json = file.readText()
                snapshot.onRollback("直链上传规则") {
                    if (previous == null) {
                        cache.remove(DirectLinkUpload.ruleFileName)
                    } else {
                        cache.put(DirectLinkUpload.ruleFileName, previous)
                    }
                }
                cache.put(DirectLinkUpload.ruleFileName, json)
            }.onFailure {
                AppLog.put("恢复直链上传出错\n${it.localizedMessage}", it)
            }
        }
        //恢复主题配置：先把备份文件复制到临时文件再替换，失败时原文件保持不变并向外抛出
        File(backupRoot, ThemeConfig.configFileName).takeIf {
            it.exists()
        }?.let { source ->
            snapshot.replaceFile(File(ThemeConfig.configFilePath), source)
            ThemeConfig.upConfig()
        }
        if (!BackupConfig.ignoreReadConfig) {
            //恢复阅读界面配置：同主题配置，失败时原文件保持不变并向外抛出
            File(backupRoot, ReadBookConfig.configFileName).takeIf {
                it.exists()
            }?.let { source ->
                remapReadingFontFile(source, fontPaths)
                snapshot.replaceFile(File(ReadBookConfig.configFilePath), source)
                ReadBookConfig.initConfigs()
            }
            File(backupRoot, ReadBookConfig.shareConfigFileName).takeIf {
                it.exists()
            }?.let { source ->
                remapReadingFontFile(source, fontPaths)
                snapshot.replaceFile(File(ReadBookConfig.shareConfigFilePath), source)
                // The restored readStyleSelect preference is applied below.
                // Normalize only after that preference is available so a
                // previous device's selected style cannot overwrite every
                // style's underline settings during restore.
                ReadBookConfig.initShareConfig(normalizeUnderline = false)
            }
        }
        //AppWebDav.downBgs()
        restoredPreferences?.let { map ->
            snapshot.editPreferences(appCtx.defaultSharedPreferences) {
                // lambda 的接收者就是 SharedPreferences.Editor；沿用上游的变量名 edit 调用各写方法，
                // 便于与上游 Restore.kt 逐行对照（上游契约测试按 edit.putX(...) 定位恢复默认值）。
                val edit = this
                map.forEach { (key, value) ->
                    if (BackupConfig.keyIsNotIgnore(key) &&
                        (!lanTransfer || key !in lanTransferIgnoredPrefKeys)
                    ) {
                        when (key) {
                            "readRecordSort" -> (value as? Int)?.let {
                                snapshot.editPreferences(LocalConfig) {
                                    putInt(key, it.coerceIn(0, 2))
                                }
                            }
                            PreferKey.readRecordCover,
                            PreferKey.readRecordCoverDark -> {
                                val coverPath = (value as? String)?.let {
                                    remapRestoredCoverPath(it, File(path), appCtx.externalFiles)
                                }
                                if (coverPath == null) edit.remove(key) else edit.putString(key, coverPath)
                            }
                            PreferKey.coverFont -> {
                                val fontBackup = File(path, BookCover.fontBackupFileName)
                                val fontDirectory = File(appCtx.externalFiles, "font")
                                val fontPath = if (value is String && value.isNotBlank() && fontBackup.isFile) {
                                    val installedBefore = fontDirectory.list()?.toSet()
                                    fontBackup.inputStream().use { input ->
                                        installFontFile(input, BookCover.fontBackupFileName, fontDirectory) {
                                            runCatching { Typeface.createFromFile(it) }.isSuccess
                                        }.absolutePath
                                    }.also { installed ->
                                        // 本次新安装的字体文件在回滚时删除
                                        snapshot.deleteOnRollback(File(installed), installedBefore)
                                    }
                                } else (value as? String).orEmpty().takeIf { File(it).isFile }.orEmpty()
                                edit.putString(key, fontPath)
                            }
                            PreferKey.webDavPassword -> {
                                kotlin.runCatching {
                                    aes.decryptStr(value.toString())
                                }.getOrNull()?.let {
                                    edit.putString(key, it)
                                } ?: let {
                                    if (appCtx.getPrefString(PreferKey.webDavPassword)
                                            .isNullOrBlank()
                                    ) {
                                        edit.putString(key, value.toString())
                                    }
                                }
                            }

                            else -> when (value) {
                                is Int -> edit.putInt(key, value)
                                is Boolean -> edit.putBoolean(key, value)
                                is Long -> edit.putLong(key, value)
                                is Float -> edit.putFloat(key, value)
                                is String -> edit.putString(key, value)
                                is Set<*> -> {
                                    @Suppress("UNCHECKED_CAST")
                                    edit.putStringSet(key, value as Set<String>)
                                }
                            }
                        }
                    }
                }
                if (PreferKey.bookshelfReadProgressMode !in map &&
                    PreferKey.showBookshelfReadProgress in map
                ) {
                    val legacyEnabled = when (val value = map[PreferKey.showBookshelfReadProgress]) {
                        is Boolean -> value
                        is String -> value.toBooleanStrictOrNull()
                        else -> null
                    }
                    legacyEnabled?.let { enabled ->
                        edit.putInt(
                            PreferKey.bookshelfReadProgressMode,
                            if (enabled) {
                                BookshelfReadProgressMode.STANDARD
                            } else {
                                BookshelfReadProgressMode.HIDDEN
                            },
                        )
                    }
                }
                if (!BackupConfig.ignoreReadConfig &&
                    PreferKey.showReadTitleChapterNameOnly !in map
                ) {
                    edit.putBoolean(PreferKey.showReadTitleChapterNameOnly, false)
                }
                if (PreferKey.showExploreCategories !in map) {
                    edit.putBoolean(PreferKey.showExploreCategories, false)
                }
                if (BackupConfig.keyIsNotIgnore(PreferKey.coverTitleAdaptive) &&
                    PreferKey.coverTitleAdaptive !in map
                ) {
                    edit.putBoolean(PreferKey.coverTitleAdaptive, true)
                }
                if (BackupConfig.keyIsNotIgnore(PreferKey.coverCustomFontSize) &&
                    PreferKey.coverCustomFontSize !in map
                ) {
                    edit.putBoolean(PreferKey.coverCustomFontSize, false)
                }
                if (BackupConfig.keyIsNotIgnore(PreferKey.coverFont) && PreferKey.coverFont !in map) {
                    edit.remove(PreferKey.coverFont)
                }
                if (PreferKey.myMoreItems !in map) edit.remove(PreferKey.myMoreItems)
                if (PreferKey.autoBackup !in map) edit.putBoolean(PreferKey.autoBackup, true)
                if (PreferKey.autoBackupWebDav !in map) edit.putBoolean(PreferKey.autoBackupWebDav, true)
                if (PreferKey.autoBackupIntervalDays !in map) edit.putInt(PreferKey.autoBackupIntervalDays, 1)
                if ("readRecordSimpleLayout" !in map) edit.putBoolean("readRecordSimpleLayout", true)
                if ("readRecordUseDays" !in map) edit.putBoolean("readRecordUseDays", false)
                if ("readRecordShowSeconds" !in map) edit.putBoolean("readRecordShowSeconds", true)
                if ("readRecordFixedCard" !in map) edit.putBoolean("readRecordFixedCard", true)
                for (key in listOf(PreferKey.readRecordCover, PreferKey.readRecordCoverDark)) {
                    if (key !in map && BackupConfig.keyIsNotIgnore(key)) edit.remove(key)
                }
                if (!BackupConfig.ignoreReadConfig && PreferKey.mangaRightToLeft !in map) {
                    edit.putBoolean(PreferKey.mangaRightToLeft, false)
                }
            }
        }
        restoredVideoPreferences?.let { map ->
            snapshot.editPreferences(
                appCtx.getSharedPreferences(VIDEO_PREF_NAME, Context.MODE_PRIVATE)
            ) {
                map.forEach { (key, value) ->
                    when (value) {
                        is Int -> putInt(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                        is String -> putString(key, value)
                        is Set<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            putStringSet(key, value as Set<String>)
                        }
                    }
                }
            }
        }
        // 备份选项勾选状态只在数据表事务提交后应用，失败回滚时保持本机原选择。
        restoredPreferences?.let { map ->
            snapshot.onCommit { BackupConfig.restoreContentSelection(map) }
        }
        ReadBookConfig.apply {
            comicStyleSelect = appCtx.getPrefInt(PreferKey.comicStyleSelect)
            readStyleSelect = appCtx.getPrefInt(PreferKey.readStyleSelect)
            shareLayout = appCtx.getPrefBoolean(PreferKey.shareLayout)
            hideStatusBar = appCtx.getPrefBoolean(PreferKey.hideStatusBar)
            hideNavigationBar = appCtx.getPrefBoolean(PreferKey.hideNavigationBar)
            autoReadSpeed = appCtx.getPrefInt(PreferKey.autoReadSpeed, 46)
        }
        if (!BackupConfig.ignoreReadConfig) {
            ReadBookConfig.normalizeUnderlineConfigAfterRestore()
        }
        return fontPaths
    }

    /**
     * 合并一个媒体目录，并把它登记到 [snapshot]：
     * 已有目录被合并时，合并前的原目录保留到事务提交（提交后删除，失败时换回）；
     * 原本没有的目录由本次恢复新建，失败时删除。
     */
    private fun restoreMediaDirectory(
        snapshot: RestoreStateSnapshot,
        backupRoot: File,
        externalFiles: File,
        directoryName: String,
        label: String,
    ) {
        val existed = File(externalFiles, directoryName).exists()
        val merged = restoreBackupMediaDirectory(backupRoot, externalFiles, directoryName, keepPrevious = true)
            .onFailure {
                AppLog.put("恢复${label}图片出错\n${it.localizedMessage}", it)
            }
            .getOrThrow()
        val previousKept = File(externalFiles, ".$directoryName.previous").exists()
        if (previousKept || (merged && !existed)) {
            snapshot.onRollback("$label 目录") {
                undoRetainedMediaRestore(externalFiles, directoryName, existed)
            }
        }
        if (previousKept) {
            snapshot.onCommit { discardRetainedMediaRestore(externalFiles, directoryName) }
        }
    }

    /**
     * 恢复全部数据表，必须在 [appDb] 的数据库事务内调用（见 [restore]）。
     *
     * 只做数据库写入与读取，不切换调度器；其中唯一的挂起调用是 `keyboardAssistsDao.deleteAll()`，
     * Room 在事务线程上直接执行它，不会脱离当前事务。
     *
     * [checkCancelled] 在每张表写入之前检查调用方是否已取消（应用内恢复可由用户取消）。
     * 取消时它抛出的异常会让事务整体撤销，调用方随后用快照还原媒体与配置；
     * 最后一张表写入之后不再检查，因此事务一旦开始写完就会完整提交。
     *
     * [snapshot] 用于登记本地书籍副本恢复产生的非数据库改动（新建的副本、本机映射），
     * 事务提交之前失败或被取消时由快照撤销。
     *
     * 返回替换规则及其插入后的 id，供事务提交后保存预览样例；备份中没有替换规则时返回 null。
     */
    private suspend fun restoreDatabase(
        path: String,
        backupRoot: File,
        lanTransfer: Boolean,
        aes: BackupAES,
        restoredCookies: List<Cookie>?,
        restoredRuntimeSourceCaches: List<Cache>?,
        restoredAutoTasks: List<AutoTaskRule>?,
        fontPaths: Map<String, String>,
        restoredCoverRule: String?,
        checkCancelled: () -> Unit,
        snapshot: RestoreStateSnapshot,
    ): Pair<List<ReplaceRule>, List<Long>>? {
        val restoredBookUrls = hashSetOf<String>()
        checkCancelled()
        fileToListT<Book>(path, "bookshelf.json")?.let {
            it.forEach { book ->
                if (lanTransfer) book.variable = null
                book.upType()
                book.normalizeLegacyPersistedCover()
                book.customCoverUrl = book.customCoverUrl?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
                book.persistedCoverUrl = book.persistedCoverUrl?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
            }
            it.filter { book -> book.isLocal }
                .forEach { book ->
                    book.coverUrl = LocalBook.getCoverPath(book)
                }
            val newBooks = arrayListOf<Book>()
            val ignoreLocalBook = BackupConfig.ignoreLocalBook
            // 备份中的本地书籍副本先校验再安装：冲突或无效副本在这里失败，书架尚未写入；
            // 新建的副本与本机映射已登记到快照，事务失败时一并撤销。
            if (!ignoreLocalBook) restoreLocalBooks(it, backupRoot, snapshot)
            it.forEach { book ->
                if (ignoreLocalBook && book.isLocal) {
                    return@forEach
                }
                restoredBookUrls.add(book.bookUrl)
                if (lanTransfer) {
                    appDb.bookDao.upsertPreservingVariable(book)
                    return@forEach
                }
                if (appDb.bookDao.has(book.bookUrl)) {
                    try {
                        appDb.bookDao.update(book)
                    } catch (_: SQLiteConstraintException) {
                        appDb.bookDao.insert(book)
                    }
                } else {
                    newBooks.add(book)
                }
            }
            appDb.bookDao.insert(*newBooks.toTypedArray())
        }
        checkCancelled()
        fileToListT<BookMemo>(path, "bookMemo.json")?.let { memos ->
            appDb.bookMemoDao.restore(memos.filter { it.bookUrl in restoredBookUrls })
        }
        checkCancelled()
        fileToListT<Bookmark>(path, "bookmark.json")?.let {
            appDb.bookmarkDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<BookHighlight>(path, "highlight.json")?.let { highlights ->
            kotlin.runCatching {
                applyLegacyHighlightStyles(File(path, "highlight.json").readText(), highlights)
                if (fontPaths.isNotEmpty()) {
                    highlights.forEach { it.style = remapReadingFonts(it.style.orEmpty(), fontPaths) }
                }
                applyLegacyHighlightOwners(highlights)
                appDb.bookHighlightDao.insert(*highlights.toTypedArray())
            }.onFailure {
                AppLog.put("恢复高亮出错\n${it.localizedMessage}", it)
            }
        }
        checkCancelled()
        fileToListT<HighlightRule>(path, "highlightRule.json")?.let { rules ->
            kotlin.runCatching {
                if (fontPaths.isNotEmpty()) {
                    rules.forEach { it.style = remapReadingFonts(it.style.orEmpty(), fontPaths) }
                }
                appDb.highlightRuleDao.replaceAll(rules.map(HighlightRule::normalizeForRestore))
            }.onFailure {
                AppLog.put("恢复高亮规则出错\n${it.localizedMessage}", it)
            }
        }
        checkCancelled()
        fileToListT<BookGroup>(path, "bookGroup.json")?.let { groups ->
            groups.forEach { group ->
                group.cover = group.cover?.let { coverPath ->
                    remapRestoredCoverPath(coverPath, backupRoot, appCtx.externalFiles)
                }
            }
            appDb.bookGroupDao.insert(*groups.toTypedArray())
        }
        checkCancelled()
        fileToListT<BookSource>(path, "bookSource.json")?.let {
            appDb.bookSourceDao.insert(*it.toTypedArray())
        } ?: run {
            val bookSourceFile = File(path, "bookSource.json")
            if (bookSourceFile.exists()) {
                val json = bookSourceFile.readText()
                ImportOldData.importOldSource(json)
            }
        }
        checkCancelled()
        fileToListT<RssSource>(path, "rssSources.json")?.let {
            appDb.rssSourceDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<RssStar>(path, "rssStar.json")?.let {
            appDb.rssStarDao.insert(*it.toTypedArray())
        }
        var replacedReplaceRules: Pair<List<ReplaceRule>, List<Long>>? = null
        checkCancelled()
        fileToListT<ReplaceRule>(path, "replaceRule.json")?.let {
            val insertedIds = appDb.replaceRuleDao.insert(*it.toTypedArray())
            replacedReplaceRules = it to insertedIds
        }
        checkCancelled()
        fileToListT<SearchKeyword>(path, "searchHistory.json")?.let {
            appDb.searchKeywordDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<RuleSub>(path, "sourceSub.json")?.let {
            appDb.ruleSubDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<TxtTocRule>(path, "txtTocRule.json")?.let {
            appDb.txtTocRuleDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<HttpTTS>(path, "httpTTS.json")?.let {
            appDb.httpTTSDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<DictRule>(path, "dictRule.json")?.let {
            appDb.dictRuleDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<KeyboardAssist>(path, "keyboardAssists.json")?.let {
            appDb.keyboardAssistsDao.deleteAll() //先删除所有,保证和备份数据一样
            appDb.keyboardAssistsDao.insert(*it.toTypedArray())
        }
        checkCancelled()
        fileToListT<ReadRecord>(path, "readRecord.json")?.let {
            it.forEach { readRecord ->
                checkCancelled()
                // Older backups omitted the device id; treat them as local records.
                val normalizedRecord = if (readRecord.deviceId.isBlank()) {
                    readRecord.copy(deviceId = androidId)
                } else {
                    readRecord
                }
                val restoredRecord = normalizedRecord.copy(coverUrl = remapReadRecordCover(
                    normalizedRecord.coverUrl?.let { remapRestoredCoverPath(it, File(path), appCtx.externalFiles) },
                    File(path), appCtx.externalFiles,
                ))
                appDb.runInTransaction {
                    val current = appDb.readRecordDao.getRecord(restoredRecord.deviceId, restoredRecord.bookName, restoredRecord.author)
                    appDb.readRecordDao.insert(mergeRestoredReadRecord(
                        current, restoredRecord, restoredRecord.deviceId == androidId,
                    ))
                }
            }
        }
        checkCancelled()
        File(path, "servers.json").takeIf {
            !lanTransfer && it.exists()
        }?.runCatching {
            var json = readText()
            if (!json.isJsonArray()) {
                json = aes.decryptStr(json)
            }
            GSON.fromJsonArray<Server>(json).getOrNull()?.let {
                appDb.serverDao.insert(*it.toTypedArray())
            }
        }?.onFailure {
            AppLog.put("恢复服务器配置出错\n${it.localizedMessage}", it)
        }
        checkCancelled()
        restoredCookies?.filter { cookie -> cookie.url.isNotBlank() }?.forEach { cookie ->
            if ('|' in cookie.url) {
                appDb.cookieDao.insert(cookie)
            } else {
                CookieStore.restoreCookie(cookie.url, cookie.cookie)
            }
        }
        checkCancelled()
        restoredRuntimeSourceCaches?.takeIf { it.isNotEmpty() }?.let { caches ->
            // REPLACE updates matching keys while leaving local-only runtime entries intact.
            appDb.cacheDao.insert(*caches.toTypedArray())
            AppCacheManager.clearSourceVariables()
        }
        // 封面规则保存在 caches 表、自动任务规则保存在 auto_task_rules 表：
        // 与上面的数据表在同一个事务内写入，任一写入失败时一并撤销。
        checkCancelled()
        restoredCoverRule?.let { BookCover.saveCoverRule(it) }
        checkCancelled()
        if (!restoredAutoTasks.isNullOrEmpty()) {
            appDb.autoTaskRuleDao.upsert(*restoredAutoTasks.toTypedArray())
        }
        return replacedReplaceRules
    }

    private inline fun <reified T> fileToListT(path: String, fileName: String): List<T>? {
        try {
            val file = File(path, fileName)
            if (file.exists()) {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件大小 ${file.length()}")
                FileInputStream(file).use {
                    return GSON.fromJsonArray<T>(it).getOrThrow().also { list ->
                        LogUtils.d(TAG, "阅读恢复备份 $fileName 列表大小 ${list.size}")
                    }
                }
            } else {
                LogUtils.d(TAG, "阅读恢复备份 $fileName 文件不存在")
            }
        } catch (e: Exception) {
            AppLog.put("$fileName\n读取解析出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi("$fileName\n读取文件出错\n${e.localizedMessage}")
        }
        return null
    }

    private fun applyLegacyHighlightOwners(highlights: List<BookHighlight>) {
        highlights.forEach { highlight ->
            val bookUrl = highlight.bookUrl.ifBlank {
                appDb.bookDao.getBook(highlight.bookName, highlight.bookAuthor)?.bookUrl.orEmpty()
            }
            val chapterUrl = highlight.chapterUrl.ifBlank {
                appDb.bookChapterDao.getChapter(bookUrl, highlight.chapterIndex)
                    ?.takeIf { it.title == highlight.chapterName }
                    ?.url
                    .orEmpty()
            }
            highlight.bindLegacyOwner(bookUrl, chapterUrl)
        }
    }

    /**
     * 事务提交后的收尾。数据库、媒体与配置此时已经恢复完成，这里的步骤一律尽力执行：
     * 任何一步失败都只记录日志、不再向外抛出，因此不会进入调用方的失败回滚。
     *
     * 定义位置排在数据表恢复之后，与执行顺序一致：自动任务规则先随 [restoreDatabase] 的事务写入，
     * 提交后才在这里刷新调度（上游契约测试 AutoTaskPersistenceContractTest 按此文本顺序校验）。
     */
    private suspend fun finishRestore(
        replacedReplaceRules: Pair<List<ReplaceRule>, List<Long>>?,
        notifySuccess: Boolean,
    ) {
        // 替换规则的预览样例存放在偏好而不是数据库：预览样例只是本地示例，随收尾尽力写入，
        // 失败不影响已提交的替换规则。
        bestEffort("保存替换规则预览样例") {
            replacedReplaceRules?.let { (rules, insertedIds) ->
                ReplacePreviewConfig.saveImportedSamples(rules, insertedIds, clearMissing = true)
            }
        }
        // 自动任务规则已经随数据表提交，这里只重新计算调度时间。
        bestEffort("刷新自动任务调度") { AutoTaskScheduler.refresh(appCtx) }
        bestEffort("提示恢复成功") {
            if (notifySuccess) appCtx.toastOnUi(R.string.restore_success)
        }
        runCatching {
            withContext(Main) {
                delay(100)
                bestEffort("切换应用图标") {
                    if (!BuildConfig.DEBUG) {
                        LauncherIconHelp.changeIcon(appCtx.getPrefString(PreferKey.launcherIcon))
                    }
                }
                bestEffort("同步壁纸主题") { WallpaperTheme.syncWithPreferences(appCtx) }
                bestEffort("应用主题") { ThemeConfig.applyDayNight(appCtx) }
            }
        }.onFailure {
            AppLog.put("恢复后刷新界面出错，已忽略\n${it.localizedMessage}", it)
        }
    }

    private inline fun bestEffort(step: String, block: () -> Unit) {
        runCatching(block).onFailure {
            AppLog.put("恢复收尾（$step）出错，已忽略\n${it.localizedMessage}", it)
        }
    }

}

internal fun applyLegacyHighlightStyles(json: String, highlights: List<BookHighlight>) {
    val legacy = GSON.fromJsonObject<List<Map<String, Any?>>>(json).getOrNull()
    highlights.forEachIndexed { index, highlight ->
        if (highlight.style.isNullOrBlank()) {
            val raw = legacy?.getOrNull(index)
            val fill = (raw?.get("bgColor") as? Number)?.toInt() ?: 0
            val textColor = (raw?.get("textColor") as? Number)?.toInt() ?: 0
            if (fill != 0 || textColor != 0) {
                highlight.applyStyle(HighlightStyle(fill = fill, textColor = textColor))
            }
        }
    }
}
