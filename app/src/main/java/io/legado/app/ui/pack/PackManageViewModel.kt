package io.legado.app.ui.pack

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.help.pack.PackDevFolderFingerprint
import io.legado.app.help.pack.PackDevFolderReloader
import io.legado.app.help.pack.PackDevFolderStager
import io.legado.app.help.pack.PackDevFolderWatcher
import io.legado.app.help.pack.PackDownloadInfo
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackImportDownloader
import io.legado.app.help.pack.PackImportDownloadPolicy
import io.legado.app.help.pack.PackImportInput
import io.legado.app.help.pack.PackLanDevelopmentConfirmation
import io.legado.app.help.pack.PackPreviewOwner
import io.legado.app.help.pack.mergeReloadGrant
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.UninstallReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * 扩展包管理界面状态。
 *
 * 所有对 PackManager 的调用都在后台协程执行, ViewModel 只持有
 * 应用级 Context, 不引用 Activity, 旋转/退出不会泄漏界面实例;
 * 界面通过 LiveData 订阅结果。导入/启停/卸载只发布元数据,
 * 不触发任何包代码执行(自检除外, 自检只由用户显式触发)。
 *
 * 开发模式(local folder direct load)只影响导入输入的来源: 目录由
 * PackDevFolderStager 打成临时 ZIP 后, 汇入与普通文件导入完全相同的
 * prepareImport 预览、确认对话框、授权与 commitImport 覆盖提交管线。
 * 首次提交成功后, 本 ViewModel 在进程内用 PackDevFolderWatcher 监听该
 * 目录: 文件变化后自动重新暂存, 包 id 与权限哈希不变、且当前安装仍是本会话
 * 最后一次提交的那次安装(revision+epoch 匹配)时沿用上次 grant 覆盖提交
 * (不弹二次确认、不执行包代码), 权限/包 id 变化或安装被同 id 的非开发导入
 * 接管则停止并要求重新确认, 不静默扩权。写工具授权在提交时经
 * PackHost.commitDevReloadImport 在写授权存储的临界区内按宿主当前状态
 * 原子迁移, 用户在重载期间于管理页关闭的写工具不会被旧 grant 复活。
 * 目录 URI 只保存在内存中, 页面/进程
 * 结束即停止。
 */
class PackManageViewModel(application: Application) : BaseViewModel(application) {

    data class ImportUiState(
        val preview: ImportPreview,
        val existing: PackInfo?,
        /**
         * 网络/深链/粘贴/扫码入口的下载来源与原始字节摘要；本地文件、
         * 开发模式为 null。确认对话框据此分栏展示下载字节 SHA-256，
         * 与 [ImportPreview.contentSha256] 的框架内容树摘要区分口径。
         */
        val download: PackDownloadInfo? = null,
    )

    /** 写操作工具授权状态(管理面对话框展示)。 */
    data class WriteToolsUiState(
        val packId: PackId,
        val packName: String,
        val tools: List<PackHost.PackToolStatus>,
    )

    private val manager: PackManager
        get() = PackHost.manager

    val packsLiveData = MutableLiveData<List<PackInfo>>()
    val importBusyLiveData = MutableLiveData(false)
    val importUiStateLiveData = MutableLiveData<ImportUiState?>(null)

    /**
     * 下载前「局域网开发用途」确认事件（网络/粘贴/扫码入口共用）。
     *
     * 目标为明文 HTTP 或解析到私网/环回地址时，必须先由用户显式选择；
     * 确认前不发起任何下载请求，取消只清除待确认状态。
     */
    val lanConfirmationLive = MutableLiveData<PackLanDevelopmentConfirmation?>(null)
    @Volatile
    private var pendingLanDownload: PackLanDevelopmentConfirmation? = null
    val commitErrorLiveData = MutableLiveData<String?>(null)
    val validateBusyLiveData = MutableLiveData(false)
    val validationReportEvent = MutableLiveData<PackUiEvent<PackValidationReport>>(null)
    val messageEvent = MutableLiveData<PackUiEvent<String>>(null)
    val selfTestBusyLiveData = MutableLiveData(false)
    val selfTestReportEvent = MutableLiveData<PackUiEvent<SelfTestReport>>(null)
    val uninstallBusyLiveData = MutableLiveData(false)
    val uninstallReportEvent = MutableLiveData<PackUiEvent<UninstallReport>>(null)
    val writeToolsLiveData = MutableLiveData<WriteToolsUiState?>(null)

    var importSelection: PackGrantSelection? = null
        private set

    /** 一次开发模式暂存时的目录 URI 与内容指纹(仅内存, 不落盘)。 */
    private data class DevFolderStamp(
        val uri: Uri,
        val fingerprint: String,
    )

    private data class DevWatchSession(
        val uri: Uri,
        val packId: PackId,
        val grant: PackGrant,
        /**
         * 本会话最后一次提交的安装身份（revision + epoch）。自动重载据此
         * 确认当前安装仍属于本会话, 而不是被普通导入/其它入口重装接管。
         */
        val ref: PackRef,
        val fingerprint: String,
    )

    @Volatile
    private var devWatcher: PackDevFolderWatcher? = null
    @Volatile
    private var devSession: DevWatchSession? = null
    @Volatile
    private var pendingDev: DevFolderStamp? = null
    @Volatile
    private var devReloadBusy = false
    @Volatile
    private var devReloadDeferred = false

    /** 本次 prepare/导入流程(含下载与暂存)是否仍在执行。 */
    @Volatile
    private var importWorkInFlight = false

    /** 确认对话框是否仍展示一份未提交预览(含热重载权限变化预览)。 */
    @Volatile
    private var previewAwaitingConfirmation = false

    /**
     * 正在 prepare、尚未交付给确认框的预览 token。它与
     * [previewOwner] 分开保存, 避免新导入失败时覆盖/丢弃仍有效的旧预览;
     * 页面销毁时两者都要回收。
     */
    @Volatile
    private var inFlightPreviewToken: String? = null

    /** 回收任务必须独立于 viewModelScope: onCleared 时后者已经取消。 */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 确认框持有的未提交预览 token 的页面生命周期所有权: 预览交付确认框
     * 时登记, commit 成功才释放, 取消/页面销毁时由管理器立即删除
     * `.staging/<token>`。在途 prepare 的 token 由 [inFlightPreviewToken]
     * 单独跟踪, 两者在 onCleared 统一回收。
     */
    private val previewOwner = PackPreviewOwner(
        discard = { previewToken -> manager.discardImport(previewToken) },
        onDiscardError = { AppLog.put("回收未提交的扩展包预览失败", it) },
        cleanupScope = cleanupScope,
    )

    fun refreshPacks() {
        execute {
            manager.list()
        }.onSuccess {
            packsLiveData.postValue(it)
        }.onError {
            AppLog.put("读取扩展包列表出错", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_list_load_failed, errorText(it)))
            )
        }
    }

    /**
     * 文件导入第一步: 后台读取 ContentResolver 输入流并调用
     * prepareImport。此阶段只校验和暂存, 不执行包代码;
     * 成功后由确认对话框展示 manifest 与权限, 等待用户确认。
     *
     * @param deleteDownloadedCache 深链下载入口转交的缓存副本所有权。为 true
     *   时在 prepareImport 完成、失败或取消后删除该副本；删除前用
     *   [PackImportDownloader.isManagedCacheFile] 确认文件确由下载器在
     *   `cacheDir/pack_import` 创建，绝不按任意 URI 删除用户文件。
     * @param download 深链下载入口转交的来源与原始字节摘要；本地文件导入为
     *   null。原样带入确认状态，确认页据此展示初始/最终来源主机与下载
     *   字节 SHA-256。
     */
    fun prepareImport(
        uri: Uri,
        deleteDownloadedCache: Boolean = false,
        download: PackDownloadInfo? = null,
    ) {
        // 非开发模式的导入开始后, 之前未提交的开发预览不再拥有评审权。
        pendingDev = null
        // 新的文件/深链导入开始时, 之前未确认的局域网下载不再有接收人。
        clearPendingLanDownload()
        startImport {
            try {
                PreparedImport(prepareImportBlocking(uri, fileNameHint(uri)), download)
            } finally {
                if (deleteDownloadedCache) deleteDownloadedCacheFile(uri)
            }
        }
    }

    /**
     * 开发模式: 把所选本地文件夹原样打成临时 ZIP, 再走与普通文件导入
     * 完全相同的 prepareImport 预览 + 确认对话框 + 授权 + commitImport
     * 管线(首次装载以及权限/包 id 变化时都必须确认)。
     *
     * 临时 ZIP 只在预览阶段使用, 无论成败都会删除并检查删除结果; 提交读的是
     * 导入器自己的暂存树, 不依赖该 ZIP。提交成功后由 [commitImport] 启动
     * 进程内目录监听, 文件变化时自动覆盖同一包 id; 包 id/权限变化不会自动
     * 提交, 必须重新确认。
     */
    fun prepareDevImport(uri: Uri) {
        clearPendingLanDownload()
        startImport {
            val fingerprint = PackDevFolderFingerprint.ofUri(context, uri, PackHost.limits)
            val staged = PackDevFolderStager.stage(context, uri, PackHost.limits)
            try {
                PreparedImport(
                    preview = prepareImportBlocking(Uri.fromFile(staged.archive), null),
                    download = null,
                    devFolder = DevFolderStamp(uri, fingerprint),
                )
            } finally {
                deleteDevArchive(staged.archive)
            }
        }
    }

    /**
     * 网络导入/粘贴导入/扫码导入三个文本入口的统一导入流。
     *
     * 文本先经 [PackImportInput] 分流: `http(s)` 地址与扩展包深链先做
     * [PackImportDownloadPolicy.preflight]，明文/私网/环回目标必须经用户
     * 显式选择「局域网开发用途」后才交给 [PackImportDownloader] 受限下载；
     * `content://`/`file://` 直接读取。下载副本只用于 prepareImport
     * 校验/暂存, 预览结束后立即删除; 进度与错误复用管理页既有 LiveData,
     * 确认与授权仍由 PackImportConfirmDialog 完成, 不绕过。
     */
    fun importFromText(text: String) {
        pendingDev = null
        clearPendingLanDownload()
        when (val input = PackImportInput.parse(text)) {
            is PackImportInput.Invalid -> messageEvent.postValue(
                PackUiEvent(context.getString(invalidMessageRes(input.reason)))
            )

            is PackImportInput.Download -> preflightDownload(input.url, input.sha256)

            is PackImportInput.LocalUri -> {
                val uri = Uri.parse(input.uri)
                startImport {
                    PreparedImport(prepareImportBlocking(uri, fileNameHint(uri)), null)
                }
            }
        }
    }

    /**
     * 下载前预检：明文中只有局域网地址、HTTPS 只有解析到私网/环回才需要
     * 用户确认；预检本身只做 DNS 解析，不发起 HTTP 请求。
     */
    private fun preflightDownload(url: String, sha256: String?) {
        execute {
            PackImportDownloadPolicy.preflight(url)
        }.onSuccess { preflight ->
            when (preflight) {
                is PackImportDownloadPolicy.Preflight.Allowed ->
                    startDownload(
                        url = preflight.url.toString(),
                        sha256 = sha256,
                        allowLanDevelopment = false,
                    )

                is PackImportDownloadPolicy.Preflight.RequiresLanDevelopment -> {
                    val pending = PackLanDevelopmentConfirmation(
                        url = preflight.url.toString(),
                        sha256 = sha256,
                        host = preflight.url.host,
                        addresses = preflight.addresses,
                        cleartext = preflight.cleartext,
                    )
                    pendingLanDownload = pending
                    // 与确认/取消同一主线程: 同步更新, 避免旋转期间重新
                    // 弹出一份已经开始下载的旧确认。
                    lanConfirmationLive.value = pending
                }
            }
        }.onError {
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_import_failed) + "\n" + errorText(it))
            )
        }
    }

    /** 用户已确认本次来源用于局域网开发用途: 以显式标志下载同一地址。 */
    fun confirmLanDevelopmentDownload() {
        val pending = pendingLanDownload ?: return
        pendingLanDownload = null
        lanConfirmationLive.value = null
        startDownload(
            url = pending.url,
            sha256 = pending.sha256,
            allowLanDevelopment = true,
        )
    }

    /** 用户取消/关闭局域网确认: 不下载、不保留待确认状态。 */
    fun cancelLanDevelopmentDownload() {
        clearPendingLanDownload()
    }

    private fun clearPendingLanDownload() {
        pendingLanDownload = null
        lanConfirmationLive.value = null
    }

    /**
     * 网络/粘贴/扫码入口的下载 + 预览准备。
     *
     * [allowLanDevelopment] 只来自用户对本次来源的显式确认；下载器仍会
     * 逐跳按解析后真实地址校验，不在本方法做字符串豁免。
     */
    private fun startDownload(url: String, sha256: String?, allowLanDevelopment: Boolean) {
        startImport {
            val downloader = if (allowLanDevelopment) {
                PackImportDownloader.fromAppCache(allowLanDevelopment = true)
            } else {
                PackImportDownloader.fromAppCache()
            }
            val downloaded = downloader.download(
                urlText = url,
                expectedSha256 = sha256,
            )
            try {
                PreparedImport(
                    preview = prepareImportBlocking(
                        uri = Uri.fromFile(downloaded.file),
                        fileName = downloaded.suggestedFileName,
                    ),
                    // 原始下载字节摘要随预览进入确认状态；框架内容树
                    // 摘要仍由 preview.contentSha256 提供，两者分栏展示。
                    download = PackDownloadInfo.from(downloaded),
                )
            } finally {
                // 导入器已把内容复制到自己的暂存区; 缓存副本不再需要。
                deleteDownloadCopy(downloaded.file)
            }
        }
    }

    /** 三类入口共用: 后台准备预览并发布既有确认对话框状态。 */
    private fun startImport(block: suspend () -> PreparedImport) {
        importWorkInFlight = true
        importBusyLiveData.postValue(true)
        commitErrorLiveData.postValue(null)
        execute {
            block()
        }.onSuccess { prepared ->
            val previewToken = prepared.preview.token
            if (inFlightPreviewToken == previewToken) {
                inFlightPreviewToken = null
            }
            // prepareImportBlocking 已在 token 返回的第一时间记录在途归属;
            // 这里把确认框的持有权从旧预览替换为本次预览, 旧预览立即交还
            // 管理器, 新预览在 onCleared 时由 previewOwner 统一回收。
            val previousToken = previewOwner.take()
            if (!previewOwner.register(previewToken)) {
                // 页面在 prepare 完成与回调交付之间销毁: 新预览无人确认,
                // 交给独立作用域回收; success 的 UI 更新不再发布。
                importWorkInFlight = false
                previewOwner.discardAsync(previewToken)
                if (previousToken != null && previousToken != previewToken) {
                    discardPreview(previousToken)
                }
                return@onSuccess
            }
            if (previousToken != null && previousToken != previewToken) {
                discardPreview(previousToken)
            }
            // 只允许本次成功预览的目录/文件获得提交后的监听权; 先置位确认
            // 归属, 再撤"执行中"标志, watcher 才不会在两者缝隙里启动重载。
            pendingDev = prepared.devFolder
            previewAwaitingConfirmation = true
            importWorkInFlight = false
            importBusyLiveData.postValue(false)
            val preview = prepared.preview
            val state = ImportUiState(
                preview = preview,
                existing = manager.info(preview.manifest.id),
                download = prepared.download,
            )
            importSelection = PackGrantPolicy.defaultSelection(preview.permissions)
            importUiStateLiveData.postValue(state)
        }.onError {
            importWorkInFlight = false
            // prepare 成功但后续步骤失败时可能留在途 token; 它从未交付给
            // 确认框, 立即回收。确认框里的旧预览(owner)不受影响。
            val inFlight = inFlightPreviewToken
            inFlightPreviewToken = null
            if (inFlight != null) {
                discardPreview(inFlight)
            }
            if (!previewAwaitingConfirmation) {
                previewOwner.take()?.let { discardPreview(it) }
            }
            importBusyLiveData.postValue(false)
            AppLog.put("导入扩展包失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_import_failed) + "\n" + errorText(it))
            )
            retryDeferredDevReload()
        }
    }

    /**
     * 一次预览准备的产物：预览本身，以及（仅下载入口）来源与原始字节
     * 摘要。确认状态必须保留后者，否则确认页无法核对重定向前后来源与
     * 下载字节 SHA-256。
     */
    private data class PreparedImport(
        val preview: ImportPreview,
        val download: PackDownloadInfo?,
        /** 开发模式入口附加的目录 URI 与暂存时指纹; 其他入口为 null。 */
        val devFolder: DevFolderStamp? = null,
    )

    /**
     * 仅验证: 走与导入完全相同的校验/暂存流程, 但管理器在返回报告前
     * 丢弃暂存, 不登记预览、不写安装记录、不注册任何工具/路由。
     * 报告逐项列出 通过/失败(含错误码)/未执行, 清理失败也是红牌。
     */
    fun validateImport(uri: Uri) {
        validateBusyLiveData.postValue(true)
        execute {
            openImportStream(uri).use { stream ->
                manager.validateImport(stream, PackImportHint(fileName = fileNameHint(uri)))
            }
        }.onSuccess { report ->
            validateBusyLiveData.postValue(false)
            validationReportEvent.postValue(PackUiEvent(report))
        }.onError {
            validateBusyLiveData.postValue(false)
            AppLog.put("仅验证扩展包失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_import_failed) + "\n" + errorText(it))
            )
        }
    }

    /**
     * 读取并暂存输入流。prepareImport 用 [NonCancellable] 保护: 页面销毁
     * (viewModelScope 取消) 可能恰好发生在管理器发布预览之后、结果交付
     * 之前; 若此时丢弃返回值, token 与 `.staging/<token>` 将无人回收。
     * 因此这里总是拿到 token, 先放入在途槽位, 再检查页面是否已销毁;
     * 已销毁则立即丢弃, 再让取消继续向上传播。在途槽位与
     * [previewOwner] 分开, 新导入失败时不会覆盖仍有效的旧预览。
     */
    private suspend fun prepareImportBlocking(uri: Uri, fileName: String?): ImportPreview =
        withContext(NonCancellable + Dispatchers.IO) {
            val preview = openImportStream(uri).use { stream ->
                manager.prepareImport(stream, PackImportHint(fileName = fileName))
            }
            inFlightPreviewToken = preview.token
            if (previewOwner.isDisposed) {
                inFlightPreviewToken = null
                previewOwner.discardNow(preview.token)
                throw CancellationException("pack manage page disposed")
            }
            preview
        }

    private fun openImportStream(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri)
            ?: throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = context.getString(R.string.pack_import_open_stream_failed),
                )
            )

    /**
     * 只删除下载器创建并明确转交所有权的缓存副本。导入器在 prepareImport
     * 中已把内容复制到自己的暂存区，此后缓存副本不再被读取；删除失败只记
     * 日志，不覆盖导入结果。`content://`/普通 `file://` 一律不删。
     */
    private fun deleteDownloadedCacheFile(uri: Uri) {
        if (uri.scheme != "file") return
        val path = uri.path ?: return
        val file = File(path)
        if (!PackImportDownloader.isManagedCacheFile(file)) return
        deleteDownloadCopy(file)
    }

    /** 删除下载缓存副本并把保留/删除失败写进日志; 绝不删除非下载器文件。 */
    private fun deleteDownloadCopy(file: File) {
        when (PackImportDownloader.deleteManagedCacheFile(file)) {
            PackImportDownloader.CacheFileDeleteResult.DELETED,
            PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING -> Unit

            PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED ->
                AppLog.put("跳过删除非下载器管理的缓存文件: ${file.name}")

            PackImportDownloader.CacheFileDeleteResult.FAILED ->
                AppLog.put("删除扩展包下载缓存副本失败: ${file.name}")
        }
    }

    /** 删除开发模式临时 ZIP 并检查结果; 失败只记日志, 不覆盖导入结果。 */
    private fun deleteDevArchive(archive: File) {
        val cacheDir = File(context.cacheDir, PackDevFolderStager.CACHE_DIR_NAME)
        when (PackDevFolderStager.deleteArchive(archive, cacheDir)) {
            PackDevFolderStager.ArchiveDeleteResult.DELETED,
            PackDevFolderStager.ArchiveDeleteResult.ALREADY_MISSING -> Unit

            PackDevFolderStager.ArchiveDeleteResult.NOT_MANAGED ->
                AppLog.put("跳过删除非开发模式暂存的 ZIP: ${archive.name}")

            PackDevFolderStager.ArchiveDeleteResult.FAILED ->
                AppLog.put("删除开发模式临时 ZIP 失败: ${archive.name}")
        }
    }

    /**
     * 启动开发目录的进程内监听。只在一次开发模式导入提交成功后调用;
     * 监听器随 ViewModel/页面销毁而停止, 不落盘目录 URI。
     */
    private fun startDevWatch(session: DevWatchSession) {
        stopDevWatch()
        devSession = session
        val watcher = PackDevFolderWatcher(
            fingerprint = { PackDevFolderFingerprint.ofUri(context, session.uri, PackHost.limits) },
            onChanged = { onDevFolderChanged() },
            onError = { AppLog.put("开发模式目录监听失败", it) },
            // 导入/确认流程进行中不确认新 baseline: 变化保持待处理, 空闲后
            // 的下一轮轮询会重新触发, 不会出现“本次跳过, 以后永远不重载”。
            canAcceptChange = { !importPipelineBusy() },
        )
        devWatcher = watcher
        watcher.start(session.fingerprint)
    }

    private fun stopDevWatch() {
        devWatcher?.close()
        devWatcher = null
        devSession = null
        devReloadBusy = false
        devReloadDeferred = false
    }

    /** 是否有导入/确认/重载流程占用管理页(watcher 只在空闲时确认变化)。 */
    private fun importPipelineBusy(): Boolean =
        importWorkInFlight ||
            previewAwaitingConfirmation ||
            pendingDev != null ||
            pendingLanDownload != null ||
            devReloadBusy

    /**
     * 监听线程发现目录稳定变化后触发。串行化重载; 已有导入/确认流程时
     * 登记待重载标记, 等流程结束([retryDeferredDevReload])后补跑, 不丢变化。
     */
    private fun onDevFolderChanged() {
        val session = devSession ?: return
        if (importPipelineBusy()) {
            if (!devReloadDeferred) {
                AppLog.put("开发模式自动重载延后: 导入/确认流程进行中")
            }
            devReloadDeferred = true
            return
        }
        devReloadBusy = true
        execute {
            reloadDevFolder(session)
        }.onSuccess {
            devReloadBusy = false
            retryDeferredDevReload()
        }.onError {
            devReloadBusy = false
            AppLog.put("开发模式自动重载失败", it)
            retryDeferredDevReload()
        }
    }

    /**
     * 导入/确认流程结束后补跑被延后的目录变化。
     *
     * watcher 在接收方忙碌时不会推进 baseline; 这里额外覆盖“忙碌状态恰好
     * 出现在回调之后”的窗口: 标记待重载, 等本次流程结束立即补跑。
     */
    private fun retryDeferredDevReload() {
        if (!devReloadDeferred) return
        if (importPipelineBusy()) return
        devReloadDeferred = false
        onDevFolderChanged()
    }

    /**
     * 重新暂存目录并交给 [PackDevFolderReloader]:
     * * 包 id/权限不变: 自动覆盖提交并刷新列表；
     * * 权限变化: 发布既有确认对话框, 停止自动监听, 等用户重新授权;
     * * 当前安装已被普通导入/其它入口替换: 停止自动监听, 不提交;
     * * 包 id 变化/已卸载: 停止自动监听, 不提交。
     */
    private suspend fun reloadDevFolder(session: DevWatchSession) {
        if (devSession !== session) return
        val fingerprint = try {
            PackDevFolderFingerprint.ofUri(context, session.uri, PackHost.limits)
        } catch (error: Throwable) {
            AppLog.put("读取开发目录内容失败", error)
            return
        }
        if (devSession !== session) return
        val staged = PackDevFolderStager.stage(context, session.uri, PackHost.limits)
        try {
            when (val result = PackDevFolderReloader.reload(
                manager = manager,
                stagedArchive = staged.archive,
                expectedRef = session.ref,
                previousGrant = reloadGrant(session),
                // 写工具授权不在重载开始时快照: 提交由宿主在与手动开关
                // 共用的同一临界区内按当前状态原子迁移, prepare 期间用户
                // 关闭的写工具不会被旧 grant 复活(见 commitDevReloadImport)。
                commit = { previewToken, grant, currentInstall ->
                    PackHost.commitDevReloadImport(previewToken, grant, currentInstall)
                },
            )) {
                is PackDevFolderReloader.Result.Unchanged -> Unit

                is PackDevFolderReloader.Result.Reloaded -> {
                    if (devSession === session) {
                        devSession = session.copy(
                            ref = result.info.ref,
                            fingerprint = fingerprint,
                        )
                        refreshPacks()
                        messageEvent.postValue(
                            PackUiEvent(
                                context.getString(
                                    R.string.pack_dev_reload_success,
                                    result.info.manifest.name,
                                )
                            )
                        )
                    }
                }

                is PackDevFolderReloader.Result.RequiresConfirmation -> {
                    val previewToken = result.preview.token
                    if (devSession !== session) {
                        // 监听已被其他操作终止: 不保留无人确认的暂存。
                        withContext(NonCancellable) {
                            previewOwner.discardNow(previewToken)
                        }
                        return
                    }
                    // 热重载权限变化同样产出一份待确认预览; 它必须和普通
                    // 导入一样受页面生命周期所有权约束, 页面销毁时可靠回收。
                    val previousToken = previewOwner.take()
                    if (!previewOwner.register(previewToken)) {
                        previewOwner.discardAsync(previewToken)
                        if (previousToken != null && previousToken != previewToken) {
                            discardPreview(previousToken)
                        }
                        return
                    }
                    if (previousToken != null && previousToken != previewToken) {
                        discardPreview(previousToken)
                    }
                    stopDevWatch()
                    pendingDev = DevFolderStamp(session.uri, fingerprint)
                    previewAwaitingConfirmation = true
                    importSelection =
                        PackGrantPolicy.defaultSelection(result.preview.permissions)
                    commitErrorLiveData.postValue(null)
                    importUiStateLiveData.postValue(
                        ImportUiState(
                            preview = result.preview,
                            existing = manager.info(result.preview.manifest.id),
                        )
                    )
                }

                is PackDevFolderReloader.Result.Rejected -> {
                    if (devSession === session) stopDevWatch()
                    messageEvent.postValue(
                        PackUiEvent(context.getString(R.string.pack_dev_reload_stopped))
                    )
                }
            }
        } finally {
            deleteDevArchive(staged.archive)
        }
    }

    /**
     * 自动重载沿用上次 grant 的权限哈希与读工具授权（[mergeReloadGrant]）;
     * 写工具不沿用这里的快照——提交走 [PackHost.commitDevReloadImport], 在
     * 写授权存储与手动开关共用的同一临界区内按宿主当前状态原子迁移,
     * prepare 期间用户在管理页关闭的写工具不会被复活、开启的不会被重置。
     * 当前安装没有任何 MCP 工具时, 旧 grant 的工具许可整体作废, 不能借
     * 旧授权把已移除的写工具带进新安装; 见 [mergeReloadGrant]。
     */
    private fun reloadGrant(session: DevWatchSession): PackGrant =
        mergeReloadGrant(session.grant, PackHost.declaredTools(session.packId))

    private fun invalidMessageRes(reason: PackImportInput.Reason): Int = when (reason) {
        PackImportInput.Reason.EMPTY -> R.string.pack_import_url_required
        PackImportInput.Reason.MISSING_SRC -> R.string.pack_import_link_missing_src
        PackImportInput.Reason.UNSUPPORTED_LINK -> R.string.pack_import_link_unsupported
    }

    fun commitImport(grant: PackGrant) {
        val state = importUiStateLiveData.value ?: return
        val previewToken = state.preview.token
        val devFolder = pendingDev
        pendingDev = null
        importBusyLiveData.postValue(true)
        commitErrorLiveData.postValue(null)
        execute {
            manager.commitImport(previewToken, grant)
        }.onSuccess { info ->
            importBusyLiveData.postValue(false)
            // 管理器已消费 token; 页面不再持有任何待回收暂存。
            previewOwner.release(previewToken)
            previewAwaitingConfirmation = false
            importSelection = null
            importUiStateLiveData.postValue(null)
            // 写工具授权由 HostPackManager.commitImport 按勾选结果播种,
            // 此处不再重复同步, 见 PackHost.kt。
            refreshPacks()
            if (devFolder != null) {
                startDevWatch(
                    DevWatchSession(
                        uri = devFolder.uri,
                        packId = info.ref.id,
                        grant = grant,
                        ref = info.ref,
                        fingerprint = devFolder.fingerprint,
                    )
                )
            } else if (devSession?.packId == info.ref.id) {
                // 同 id 的非开发导入已接管安装（revision/epoch 都已变化）:
                // 旧开发会话的 grant 不再对应当前安装, 必须终止监听, 不能
                // 让后续目录改动沿旧授权自动覆盖新安装。
                stopDevWatch()
            }
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_import_success, info.manifest.name))
            )
            retryDeferredDevReload()
        }.onError {
            // 失败时保留开发预览归属, 用户修正勾选后可重试并启动监听。
            pendingDev = devFolder
            importBusyLiveData.postValue(false)
            // 保留预览, 用户修正勾选后可重试
            AppLog.put("安装扩展包失败", it)
            commitErrorLiveData.postValue(errorText(it))
        }
    }

    /**
     * 用户取消导入: 丢弃当前预览 token、勾选状态与暂存区。
     *
     * 取消是对未提交预览的最终处置: token 立即交还管理器, 由
     * [PackManager.discardImport] 删除 `.staging/<token>` 并从预览表移除,
     * 不再等后续 prepare 的 TTL/容量淘汰。热重载因权限变化弹出的确认框也
     * 走这里, 取消后不会留下无人确认的暂存。回收失败由管理器记录 IO 红牌
     * 并抛出, 这里只补一条日志, 不让取消操作本身显示错误。
     */
    fun cancelImport() {
        // 先取 token 再清 UI 状态: postValue 的状态更新是异步的, 但丢弃必须
        // 针对点击时展示的那一份预览; 管理器对重复丢弃幂等。
        val previewToken = importUiStateLiveData.value?.preview?.token
        previewAwaitingConfirmation = false
        if (pendingDev != null) {
            pendingDev = null
            // 开发模式预览被取消: 不保留自动重载监听。
            stopDevWatch()
        }
        importSelection = null
        importUiStateLiveData.postValue(null)
        commitErrorLiveData.postValue(null)
        if (previewToken != null) {
            previewOwner.release(previewToken)
            discardPreview(previewToken)
        } else {
            // 确认状态尚未发布时也不能让已登记的 token 失去回收人。
            previewOwner.take()?.let { discardPreview(it) }
        }
        // 导入/确认流程结束, 补跑期间被延后的开发目录变化。
        retryDeferredDevReload()
    }

    /**
     * 后台丢弃一个未提交预览的暂存。管理器对未知/已提交 token 幂等,
     * 重复调用无副作用; 真正失败时管理器已记红牌, 这里只补日志。
     *
     * 回收作用域独立于 viewModelScope: 取消与页面销毁可能紧邻发生,
     * 不能让回收任务随 ViewModel 一起被取消。
     */
    private fun discardPreview(previewToken: String) {
        execute(scope = cleanupScope) {
            manager.discardImport(previewToken)
        }.onError {
            AppLog.put("取消导入时回收预览暂存失败", it)
        }
    }

    fun setEnabled(id: PackId, enabled: Boolean) {
        execute {
            manager.setEnabled(id, enabled)
        }.onSuccess { result ->
            refreshPacks()
            // 启停会推进安装 epoch（内容 revision 不变）。让开发会话跟随当前
            // 安装 ref, 否则下一次自动重载会把同一次安装误判为“已被接管”；
            // 若 revision 也已变化（期间被重装），则以当前安装为准停止监听。
            val session = devSession
            if (session != null && session.packId == id) {
                val info = manager.info(id)
                if (info != null && info.ref.revision == session.ref.revision) {
                    devSession = session.copy(ref = info.ref)
                } else {
                    stopDevWatch()
                }
            }
            if (result.isError) {
                result.error?.let { error ->
                    messageEvent.postValue(
                        PackUiEvent(context.getString(R.string.pack_enable_failed, errorTextOf(error)))
                    )
                }
            }
        }.onError {
            refreshPacks()
            AppLog.put("扩展包启停失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_enable_failed, errorText(it)))
            )
        }
    }

    /** 用户显式触发的自检: 运行并返回带 runId 的报告。 */
    fun runSelfTest(id: PackId) {
        selfTestBusyLiveData.postValue(true)
        execute {
            manager.selfTest(id)
        }.onSuccess { report ->
            selfTestBusyLiveData.postValue(false)
            selfTestReportEvent.postValue(PackUiEvent(report))
        }.onError {
            selfTestBusyLiveData.postValue(false)
            AppLog.put("运行扩展包自检失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_self_test_failed, errorText(it)))
            )
        }
    }

    /** 读取既有自检报告(runId 为空时取最新), 不执行任何包代码。 */
    fun loadSelfTestReport(id: PackId, runId: String? = null) {
        execute {
            manager.selfTestReport(id, runId)
        }.onSuccess { report ->
            if (report == null) {
                messageEvent.postValue(PackUiEvent(context.getString(R.string.pack_self_test_none)))
            } else {
                selfTestReportEvent.postValue(PackUiEvent(report))
            }
        }.onError {
            AppLog.put("读取扩展包自检报告失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_self_test_failed, errorText(it)))
            )
        }
    }

    fun uninstall(id: PackId) {
        uninstallBusyLiveData.postValue(true)
        execute {
            manager.uninstall(id)
        }.onSuccess { report ->
            uninstallBusyLiveData.postValue(false)
            if (devSession?.packId == id) stopDevWatch()
            refreshPacks()
            uninstallReportEvent.postValue(PackUiEvent(report))
            if (report.clean) {
                messageEvent.postValue(PackUiEvent(context.getString(R.string.pack_uninstall_done)))
            } else {
                messageEvent.postValue(PackUiEvent(context.getString(R.string.pack_uninstall_not_clean)))
            }
        }.onError {
            uninstallBusyLiveData.postValue(false)
            refreshPacks()
            AppLog.put("卸载扩展包失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_uninstall_failed_error, errorText(it)))
            )
        }
    }

    fun upImportSelection(selection: PackGrantSelection) {
        importSelection = selection
    }

    /** 加载某包声明的写工具及当前授权状态(默认全关)。 */
    fun loadWriteTools(id: PackId) {
        execute {
            val info = PackHost.manager.info(id)
                ?: throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.PACK_NOT_FOUND,
                        message = context.getString(R.string.pack_not_found),
                    )
                )
            WriteToolsUiState(
                packId = id,
                packName = info.manifest.name,
                tools = PackHost.declaredTools(id).filter { it.tool.isWrite },
            )
        }.onSuccess { state ->
            writeToolsLiveData.postValue(state)
        }.onError {
            AppLog.put("读取写工具授权状态失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_write_tools_load_failed, errorText(it)))
            )
        }
    }

    fun setWriteToolEnabled(id: PackId, toolName: String, enabled: Boolean) {
        execute {
            PackHost.setPackWriteToolEnabled(id, toolName, enabled)
        }.onSuccess { accepted ->
            if (!accepted) {
                messageEvent.postValue(
                    PackUiEvent(context.getString(R.string.pack_write_tool_rejected, toolName))
                )
            }
            loadWriteTools(id)
        }.onError {
            AppLog.put("写工具授权修改失败", it)
            messageEvent.postValue(
                PackUiEvent(context.getString(R.string.pack_write_tools_load_failed, errorText(it)))
            )
        }
    }

    fun dismissWriteTools() {
        writeToolsLiveData.postValue(null)
    }

    override fun onCleared() {
        stopDevWatch()
        // 仅通过预检、尚未确认的下载不持有缓存文件; 清掉待确认状态,
        // 页面销毁后不会留下无人处理的局域网确认。
        pendingLanDownload = null
        // 页面退出时确认框里可能还有一份未提交预览(含热重载权限变化预览),
        // 也可能有一份 prepare 刚返回、还没交付的预览。此时 viewModelScope
        // 已取消, 由 previewOwner 用独立作用域把 token 交还管理器, 立即删除
        // `.staging/<token>`, 不等 TTL/容量淘汰。
        //
        // 先标记销毁再读在途槽位: prepare 与 onCleared 并发时, 无论它先写
        // 槽位还是先看到 isDisposed, 两者至少有一方负责回收该 token。
        previewOwner.dispose()
        val inFlight = inFlightPreviewToken
        inFlightPreviewToken = null
        if (inFlight != null) {
            previewOwner.discardAsync(inFlight)
        }
        super.onCleared()
    }

    private fun errorText(throwable: Throwable): String {
        val diagnostic = (throwable as? PackException)?.diagnostic
        return if (diagnostic != null) {
            PackTextFormat.diagnosticText(context, diagnostic)
        } else {
            throwable.message ?: throwable.javaClass.simpleName
        }
    }

    private fun errorTextOf(diagnostic: PackDiagnostic): String =
        PackTextFormat.diagnosticText(context, diagnostic)

    private fun fileNameHint(uri: Uri): String? {
        val raw = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        if (raw.isNullOrBlank()) return null
        val clean = raw.take(255).filterNot { it.isISOControl() || it == '/' || it == '\\' }
        return clean.ifBlank { null }
    }
}
