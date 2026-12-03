package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.help.DefaultData
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.help.pack.PackDownloadInfo
import io.legado.app.help.pack.PackImportCacheOwner
import io.legado.app.help.pack.PackImportDownloader
import io.legado.app.help.pack.PackImportDownloadPolicy
import io.legado.app.help.pack.PackLanDevelopmentConfirmation
import io.legado.app.utils.FileUtils
import io.legado.app.utils.externalCache
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import splitties.init.appCtx
import java.io.File
import java.util.Locale

class OnLineImportViewModel(app: Application) : BaseAssociationViewModel(app) {

    val readConfigLive = MutableLiveData<ByteArray?>()

    /**
     * 扩展包就绪的本地 URI，以及可选的下载缓存副本所有权与下载摘要。
     *
     * [downloadedCacheFile] 非空表示 [uri] 指向本 ViewModel 刚由
     * [PackImportDownloader] 写入 `cacheDir/pack_import` 的文件；接收方
     * （PackManageActivity -> PackManageViewModel）在 `prepareImport` 完成、
     * 失败或取消后负责删除。`content://`/`file://` 入口没有该字段，接收方
     * 不得删除用户文件。[download] 只在网络下载入口非空，随确认页转交
     * 初始/最终来源与下载字节 SHA-256，供用户在安装前核对。
     */
    data class PackImportSource(
        val uri: Uri,
        val downloadedCacheFile: File?,
        val download: PackDownloadInfo? = null,
    )

    val packImportLive = MutableLiveData<PackImportSource?>()

    /**
     * 下载前「局域网开发用途」确认事件。
     *
     * 深链可以来自任何网页/应用；目标为明文 HTTP 或解析到私网/环回地址时，
     * 必须在发出任何下载请求前由用户显式选择。确认前后端不会自动重试或
     * 静默放行；取消只清除本次待确认状态。
     */
    val lanConfirmationLive = MutableLiveData<PackLanDevelopmentConfirmation?>()
    private var pendingLanDownload: PackLanDevelopmentConfirmation? = null

    var intentHandled = false

    /** 下载副本的页面生命周期所有权; 接收页接手前由本页负责删除。 */
    private val cacheOwner = PackImportCacheOwner()

    /** 页面是否已销毁; 阻塞下载完成后据此回收无人接收的副本。 */
    @Volatile
    private var cleared = false

    fun getText(url: String, success: (text: String) -> Unit) {
        execute {
            okHttpClient.newCallResponseBody {
                if (url.endsWith("#requestWithoutUA")) {
                    url(url.substringBeforeLast("#requestWithoutUA"))
                    header(AppConst.UA_NAME, "null")
                } else {
                    url(url)
                }
            }.decompressed().text("utf-8")
        }.onSuccess {
            success.invoke(it)
        }.onError {
            errorLive.postValue(
                it.localizedMessage ?: context.getString(R.string.unknown_error)
            )
        }
    }

    fun getReadConfig(url: String) {
        execute {
            okHttpClient.newCallResponseBody {
                if (url.endsWith("#requestWithoutUA")) {
                    url(url.substringBeforeLast("#requestWithoutUA"))
                    header(AppConst.UA_NAME, "null")
                } else {
                    url(url)
                }
            }.bytes()
        }.onSuccess {
            readConfigLive.value = it
        }.onError {
            errorLive.postValue(
                it.localizedMessage ?: context.getString(R.string.unknown_error)
            )
        }
    }

    fun importReadConfig() {
        val bytes = readConfigLive.value ?: return
        readConfigLive.value = null
        execute {
            val config = ReadBookConfig.import(bytes)
            applyImportedReadConfig(
                configs = ReadBookConfig.configList,
                imported = config,
                defaultConfigs = { DefaultData.readConfigs },
                save = ReadBookConfig::saveNow,
                transactionLock = ReadBookConfig,
            )
        }.onSuccess {
            successLive.value = "readConfig" to context.getString(R.string.read_config_import_success)
        }.onError {
            errorLive.value =
                it.localizedMessage ?: context.getString(R.string.unknown_error)
        }
    }

    fun cancelReadConfigImport() {
        readConfigLive.value = null
    }

    /**
     * 扩展包深链入口（`legado://import/pack?src=...`）。
     *
     * * `https`/`http` 地址先做下载前预检：目标为明文 HTTP 或解析到私网/
     *   环回地址时，发布 [lanConfirmationLive]，由页面弹出「局域网开发
     *   用途」确认后才调用 [confirmLanDevelopmentDownload] 构造
     *   `allowLanDevelopment = true` 的下载器；公网 HTTPS 直接下载。深链
     *   因此不能借宿主隐式访问本机/局域网服务；
     * * 可选 `sha256` 查询参数与下载结果比对，不符即失败且不留缓存文件；
     * * `content://`/`file://` 地址直接交给既有导入管线，由导入器读取；
     * * 其余协议显式报错，不静默回落。
     *
     * 下载/本地 URI 只用于 `PackManager.prepareImport`（校验与暂存），
     * 不在这里执行任何包代码；确认与授权仍由 PackManageActivity 的
     * 既有流程完成。
     *
     * 下载成功时把缓存文件生命周期绑定到本 ViewModel：下载返回即登记
     * 所有权，[onPackImportHandedOff]（接收页已接手 Intent）释放；
     * 交付失败、下载期间页面销毁或取消由 [onPackImportHandoffFailed]/
     * `onCleared` 立即回收，避免 `cacheDir/pack_import` 累积 64 MiB 级副本。
     */
    fun importPack(url: String, sha256: String? = null) {
        execute {
            val source = url.trim()
            when (Uri.parse(source).scheme?.lowercase(Locale.ROOT)) {
                "http", "https" -> PackImportDownloadPolicy.preflight(source)

                "content", "file" -> PackImportSource(
                    uri = Uri.parse(source),
                    downloadedCacheFile = null,
                )

                else -> throw IllegalArgumentException(
                    context.getString(R.string.pack_import_link_unsupported)
                )
            }
        }.onSuccess { resolution ->
            when (resolution) {
                is PackImportSource -> packImportLive.value = resolution

                is PackImportDownloadPolicy.Preflight.Allowed ->
                    downloadPack(
                        url = resolution.url.toString(),
                        sha256 = sha256,
                        allowLanDevelopment = false,
                    )

                is PackImportDownloadPolicy.Preflight.RequiresLanDevelopment -> {
                    val pending = PackLanDevelopmentConfirmation(
                        url = resolution.url.toString(),
                        sha256 = sha256,
                        host = resolution.url.host,
                        addresses = resolution.addresses,
                        cleartext = resolution.cleartext,
                    )
                    pendingLanDownload = pending
                    lanConfirmationLive.value = pending
                }
            }
        }.onError {
            errorLive.postValue(
                it.localizedMessage ?: context.getString(R.string.unknown_error)
            )
        }
    }

    /** 用户已确认本次来源用于局域网开发用途: 以显式标志重试同一地址。 */
    fun confirmLanDevelopmentDownload() {
        val pending = pendingLanDownload ?: return
        pendingLanDownload = null
        lanConfirmationLive.value = null
        downloadPack(
            url = pending.url,
            sha256 = pending.sha256,
            allowLanDevelopment = true,
        )
    }

    /** 用户取消/关闭局域网确认: 不下载、不保留待确认状态。 */
    fun cancelLanDevelopmentDownload() {
        pendingLanDownload = null
        lanConfirmationLive.value = null
    }

    /**
     * 受限下载并把缓存文件生命周期绑定到本页。
     *
     * [allowLanDevelopment] 只能来自用户对本次来源的显式确认；下载器还会
     * 在每一跳重新解析并校验目标真实地址，不在本方法里做字符串豁免。
     */
    private fun downloadPack(
        url: String,
        sha256: String?,
        allowLanDevelopment: Boolean,
    ) {
        execute {
            val downloader = if (allowLanDevelopment) {
                PackImportDownloader.fromAppCache(allowLanDevelopment = true)
            } else {
                PackImportDownloader.fromAppCache()
            }
            val result = downloader.download(
                urlText = url,
                expectedSha256 = sha256,
            )
            // 下载产物从返回的这一刻起由本页持有; 之后的取消、页面
            // 销毁或交付失败都以该登记为准回收, 不能依赖取消后的
            // onSuccess —— 它不会再被交付。
            cacheOwner.adopt(result.file)
            if (cleared) {
                discardOwnedDownload("页面已销毁")
                throw CancellationException("online import page cleared")
            }
            try {
                PackImportSource(
                    uri = Uri.fromFile(result.file),
                    downloadedCacheFile = result.file,
                    download = PackDownloadInfo.from(result),
                )
            } catch (error: Throwable) {
                discardOwnedDownload("交付失败")
                throw error
            }
        }.onSuccess {
            packImportLive.value = it
        }.onError {
            errorLive.postValue(
                it.localizedMessage ?: context.getString(R.string.unknown_error)
            )
        }
    }

    /**
     * 接收页已通过 Intent 接手缓存副本; 此后本页不再删除它, 由
     * PackManageActivity 在 prepareImport 结束(成功/失败/取消)后清理。
     */
    fun onPackImportHandedOff(source: PackImportSource) {
        source.downloadedCacheFile?.let { cacheOwner.handOff(it) }
    }

    /** Intent 交付失败: 副本仍归本页所有, 立即回收, 避免留在 cacheDir。 */
    fun onPackImportHandoffFailed(source: PackImportSource) {
        source.downloadedCacheFile?.let { file ->
            when (cacheOwner.discardOwned(file)) {
                null,
                PackImportDownloader.CacheFileDeleteResult.DELETED,
                PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING -> Unit

                PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED ->
                    AppLog.put("跳过删除非下载器管理的缓存文件: ${file.name}")

                PackImportDownloader.CacheFileDeleteResult.FAILED ->
                    AppLog.put("删除扩展包下载缓存副本失败: ${file.name}")
            }
        }
    }

    /** 回收尚未交付的下载副本; 删除失败只记日志, 不覆盖流程结果。 */
    private fun discardOwnedDownload(reason: String) {
        when (cacheOwner.discardOwned()) {
            null,
            PackImportDownloader.CacheFileDeleteResult.DELETED,
            PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING -> Unit

            PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED ->
                AppLog.put("跳过删除非下载器管理的缓存副本（$reason）")

            PackImportDownloader.CacheFileDeleteResult.FAILED ->
                AppLog.put("删除下载缓存副本失败（$reason）")
        }
    }

    override fun onCleared() {
        cleared = true
        // 仅完成预检、尚未确认的下载没有缓存文件; 清掉待确认状态,
        // 页面销毁后不会再因旋转/重建恢复出无人对应的确认框。
        pendingLanDownload = null
        lanConfirmationLive.value = null
        // 页面销毁时下载可能仍在阻塞执行; 已完成的副本在此回收, 尚在下载
        // 的会在 download 返回后由 downloadPack 的 cleared 检查回收。
        discardOwnedDownload("页面销毁")
        super.onCleared()
    }

    fun determineType(url: String) {
        execute {
            val rs = okHttpClient.newCallResponseBody {
                if (url.endsWith("#requestWithoutUA")) {
                    url(url.substringBeforeLast("#requestWithoutUA"))
                    header(AppConst.UA_NAME, "null")
                } else {
                    url(url)
                }
            }
            when (rs.contentType()) {
                "application/zip".toMediaType(),
                "application/octet-stream".toMediaType() -> {
                    rs.bytes()
                }
                else -> {
                    val inputStream = rs.byteStream()
                    val file = FileUtils.createFileIfNotExist(
                        appCtx.externalCache,
                        "download",
                        "scheme_import_cache.json"
                    )
                    file.outputStream().use { out ->
                        inputStream.use {
                            it.copyTo(out)
                        }
                    }
                    importJson(file.toUri())
                    null
                }
            }
        }.onSuccess {
            if (it != null) {
                readConfigLive.value = it
            }
        }.onError {
            errorLive.postValue(
                it.localizedMessage ?: context.getString(R.string.unknown_error)
            )
        }
    }

}
