package io.legado.app.ui.association

import android.app.Application
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.RequiredPackIssue
import io.legado.app.help.pack.requiredPackIds
import io.legado.app.help.pack.resolveRequiredPackIssues
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.ReadBook
import io.legado.app.model.RuleUpdate
import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isUri
import io.legado.app.utils.runCatchingCancellable
import io.legado.app.utils.splitNotBlank
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext


internal data class ImportBookSourceStatus(
    val isNew: Boolean,
    val isUpdate: Boolean,
) {
    val shouldSelect: Boolean
        get() = isNew || isUpdate
}

internal fun resolveImportBookSourceStatus(
    importedLastUpdateTime: Long,
    localLastUpdateTime: Long?,
): ImportBookSourceStatus {
    return ImportBookSourceStatus(
        isNew = localLastUpdateTime == null,
        isUpdate = localLastUpdateTime != null && localLastUpdateTime < importedLastUpdateTime,
    )
}

internal fun resolveImportSourceSelection(
    status: ImportBookSourceStatus,
    manualSelection: Boolean?,
    selectExisting: Boolean = false,
): Boolean {
    return manualSelection ?: (selectExisting || status.shouldSelect)
}

private data class ImportSourceUpdate(
    val candidate: BookSourceImportCandidate,
    val localSource: BookSourcePart?,
    val status: ImportBookSourceStatus,
    val requiredPackIssues: List<List<RequiredPackIssue>>,
)

class ImportBookSourceViewModel(app: Application) : BaseViewModel(app) {
    var isAddGroup = AppConfig.importRememberGroup && AppConfig.importLastGroupAdd
    var groupName: String? = AppConfig.importLastGroup.takeIf { AppConfig.importRememberGroup }
    var searchQuery = ""
    val errorLiveData = MutableLiveData<String>()
    val successLiveData = MutableLiveData<Int>()
    val sourceUpdatePending = MutableLiveData(false)
    val importFinished = MutableLiveData(false)
    private var reimportBookUrl: String? = null
    private var reimportSourceUrl: String? = null

    val allSources = arrayListOf<BookSource>()
    private val sourceCandidates = arrayListOf<BookSourceImportCandidate>()
    val checkSources = arrayListOf<BookSourcePart?>()
    /** 与 [allSources] 索引对齐的 requiredPacks 提示；空列表表示该源无需提示。 */
    internal val requiredPackIssues = arrayListOf<List<RequiredPackIssue>>()
    val selectStatus = arrayListOf<Boolean>()
    val newSourceStatus = arrayListOf<Boolean>()
    val updateSourceStatus = arrayListOf<Boolean>()
    private val manualSelections = arrayListOf<Boolean?>()
    private var importStarted = false
    var automaticSourceReplacement = AppConfig.importReplaceSource
        private set
    private val manualRuleIds = hashMapOf<Int, List<Long>>()
    val useSourceReplacement: Boolean
        get() = automaticSourceReplacement || manualRuleIds.isNotEmpty()

    val isSelectAll: Boolean
        get() {
            selectStatus.forEachIndexed { index, selected ->
                if (canImportSource(index) && !selected) {
                    return false
                }
            }
            return true
        }

    val isSelectAllNew: Boolean
        get() {
            newSourceStatus.forEachIndexed { index, b ->
                if (b && canImportSource(index) && !selectStatus[index]) {
                    return false
                }
            }
            return true
        }

    val isSelectAllUpdate: Boolean
        get() {
            updateSourceStatus.forEachIndexed { index, b ->
                if (b && canImportSource(index) && !selectStatus[index]) {
                    return false
                }
            }
            return true
        }

    val selectCount: Int
        get() {
            var count = 0
            selectStatus.forEach {
                if (it) {
                    count++
                }
            }
            return count
        }

    fun importSelect(finally: () -> Unit = {}) {
        if (sourceUpdatePending.value == true || importFinished.value == true) return
        sourceUpdatePending.value = true
        execute {
            val group = groupName?.trim()
            val keepName = AppConfig.importKeepName
            val keepGroup = AppConfig.importKeepGroup
            val keepEnable = AppConfig.importKeepEnable
            val selectSource = arrayListOf<BookSource>()
            selectStatus.forEachIndexed { index, b ->
                if (b && canImportSource(index)) {
                    val source = allSources[index]
                    checkSources[index]?.let {
                        if (keepName) {
                            source.bookSourceName = it.bookSourceName
                        }
                        if (keepGroup) {
                            source.bookSourceGroup = it.bookSourceGroup
                        }
                        if (keepEnable) {
                            source.enabled = it.enabled
                            source.enabledExplore = it.enabledExplore
                        }
                        source.customOrder = it.customOrder
                    }
                    if (!group.isNullOrEmpty()) {
                        if (isAddGroup) {
                            val groups = linkedSetOf<String>()
                            source.bookSourceGroup?.splitNotBlank(AppPattern.splitGroupRegex)?.let {
                                groups.addAll(it)
                            }
                            groups.add(group)
                            source.bookSourceGroup = groups.joinToString(",")
                        } else {
                            source.bookSourceGroup = group
                        }
                    }
                    selectSource.add(source)
                }
            }
            // Once confirmed, finish publication even if the dialog is destroyed after the DB write.
            withContext(NonCancellable) {
                SourceHelp.insertBookSource(*selectSource.toTypedArray())
                ContentProcessor.upReplaceRules()
                val source = reimportSourceUrl?.takeIf { url ->
                    selectSource.any { it.bookSourceUrl == url }
                }?.let { appDb.bookSourceDao.getBookSource(it) }
                withContext(Main) {
                    val current = ReadBook.book
                    if (source != null && current != null && current.bookUrl == reimportBookUrl &&
                        current.origin == reimportSourceUrl) {
                        ReadBook.bookSource = source
                    }
                    importFinished.value = true
                }
            }
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            sourceUpdatePending.value = false
            finally.invoke()
        }
    }

    fun importSource(text: String, reimportBookUrl: String? = null, reimportSourceUrl: String? = null) {
        if (importStarted) return
        importStarted = true
        this.reimportBookUrl = reimportBookUrl
        this.reimportSourceUrl = reimportSourceUrl
        executeLazy {
            val mText = text.trim()
            when {
                mText.isJsonObject() || mText.isJsonArray() ->
                    importBookSourceJson(parseBookSourceJson(mText))

                mText.isAbsUrl() -> {
                    importSourceUrl(mText)
                }

                mText.isUri() -> {
                    val uri = Uri.parse(mText)
                    uri.inputStream(context).getOrThrow().use { inputS ->
                        importSourceText(inputS.bufferedReader().readText())
                    }
                }

                else -> runCatchingCancellable {
                    allSources.add(JsSourceConfig.extract(mText, coroutineContext))
                }.getOrElse {
                    throw NoStackTraceException(
                        "${context.getString(R.string.wrong_format)}\n${it.localizedMessage}"
                    )
                }
            }
        }.onError {
            errorLiveData.postValue("ImportError:${it.localizedMessage}")
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onSuccess {
            prepareSourceCandidates()
        }.start()
    }

    private fun prepareSourceCandidates() {
        executeLazy {
            val rules = appDb.replaceRuleDao.findEnabledBySourceScope()
            allSources.mapIndexed { index, source ->
                prepareBookSourceImportCandidate(source, selectedRules(index, rules))
            }
        }.onSuccess { candidates ->
            sourceCandidates.clear()
            sourceCandidates.addAll(candidates)
            applyCandidateSources()
            comparisonSource()
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.start()
    }

    private fun applyCandidateSources() {
        allSources.clear()
        allSources.addAll(sourceCandidates.map { it.source(useSourceReplacement) })
    }

    fun setUseSourceReplacement(enabled: Boolean) {
        if (enabled == automaticSourceReplacement) return
        refreshSourceReplacements(automatic = enabled)
    }

    private suspend fun importSourceUrl(url: String) {
        RuleUpdate.cacheBookSourceMap[url]?.also {
            allSources.addAll(it)
            RuleUpdate.cacheBookSourceMap.remove(url)
            return
        }
        okHttpClient.newCallResponseBody {
            if (url.endsWith("#requestWithoutUA")) {
                url(url.substringBeforeLast("#requestWithoutUA"))
                header(AppConst.UA_NAME, "null")
            } else {
                url(url)
            }
        }.decompressed().byteStream().use {
            importSourceText(it.bufferedReader().readText())
        }
    }

    private suspend fun importSourceText(text: String) {
        val content = text.trim()
        when {
            content.isJsonArray() || content.isJsonObject() ->
                importBookSourceJson(parseBookSourceJson(content, allowSourceUrls = false))

            else -> allSources.add(JsSourceConfig.extract(content, coroutineContext))
        }
    }

    private suspend fun importBookSourceJson(importJson: BookSourceImportJson) {
        when (importJson) {
            is BookSourceImportJson.Sources -> allSources.addAll(importJson.items)
            is BookSourceImportJson.SourceUrls -> importJson.items.forEach {
                importSourceUrl(it)
            }
        }
    }

    private fun comparisonSource(
        preserveManualSelections: Boolean = false,
        onError: () -> Unit = {},
        finally: () -> Unit = {},
    ) {
        val savedManualSelections = manualSelections.toList()
        executeLazy {
            val comparisons = allSources.map { source ->
                val localSource = appDb.bookSourceDao.getBookSourcePart(source.bookSourceUrl)
                val status = resolveImportBookSourceStatus(
                    source.lastUpdateTime,
                    localSource?.lastUpdateTime,
                )
                localSource to status
            }
            comparisons to resolveRequiredPackIssueRows()
        }.onSuccess { (comparisons, packIssues) ->
            checkSources.clear()
            selectStatus.clear()
            newSourceStatus.clear()
            updateSourceStatus.clear()
            manualSelections.clear()
            comparisons.forEachIndexed { index, (localSource, status) ->
                val manualSelection = if (preserveManualSelections) {
                    savedManualSelections.getOrNull(index)
                } else {
                    null
                }
                checkSources.add(localSource)
                selectStatus.add(
                    canImportSource(index) &&
                        resolveImportSourceSelection(status, manualSelection,
                            selectExisting = reimportSourceUrl == allSources[index].bookSourceUrl)
                )
                newSourceStatus.add(status.isNew)
                updateSourceStatus.add(status.isUpdate)
                manualSelections.add(manualSelection)
            }
            applyRequiredPackIssues(packIssues)
            successLiveData.value = allSources.size
        }.onError {
            onError()
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            finally()
        }.start()
    }

    /**
     * 按当前 [allSources]（已应用源替换后的最终对象）计算 requiredPacks 提示。
     * 只在存在声明时才访问 [PackHost]，无依赖的普通书源导入不会初始化扩展包子系统。
     * 必须在后台协程（executeLazy 的 block）内调用。
     */
    private fun resolveRequiredPackIssueRows(
        overrideIndex: Int = -1,
        overrideSource: BookSource? = null,
    ): List<List<RequiredPackIssue>> {
        val sources = if (overrideIndex in allSources.indices && overrideSource != null) {
            allSources.mapIndexed { index, source ->
                if (index == overrideIndex) overrideSource else source
            }
        } else {
            allSources
        }
        if (sources.none { it.requiredPackIds().isNotEmpty() }) return emptyList()
        val listing = runCatching { PackHost.manager.list() }
        val installedPacks = listing.getOrNull()
            ?.associateBy { it.ref.id.value }
            .orEmpty()
        return sources.map { source ->
            resolveRequiredPackIssues(
                source.requiredPackIds(),
                installedPacks,
                statusUnavailable = listing.isFailure,
            )
        }
    }

    private fun applyRequiredPackIssues(issues: List<List<RequiredPackIssue>>) {
        requiredPackIssues.clear()
        requiredPackIssues.addAll(issues)
    }

    /**
     * 用户从扩展包管理安装/启用后返回时重新读取依赖状态。
     * 列表尚未就绪（导入/对比未完成）时直接跳过，避免读取未对齐的状态数组。
     */
    fun refreshRequiredPackStatuses() {
        if (sourceUpdatePending.value == true) return
        if (allSources.isEmpty() || allSources.size != selectStatus.size) return
        executeLazy {
            resolveRequiredPackIssueRows()
        }.onSuccess { issues ->
            applyRequiredPackIssues(issues)
            successLiveData.value = allSources.size
        }.onError {
            AppLog.put("RequiredPacksError:${it.localizedMessage}", it)
        }.start()
    }

    fun setSelection(index: Int, selected: Boolean) {
        if (index !in selectStatus.indices || index !in manualSelections.indices) return
        if (sourceUpdatePending.value == true || !canImportSource(index)) return
        selectStatus[index] = selected
        manualSelections[index] = selected
    }

    fun updateSource(index: Int, source: BookSource) {
        if (sourceUpdatePending.value == true) return
        sourceUpdatePending.value = true
        executeLazy {
            val rules = appDb.replaceRuleDao.findEnabledBySourceScope()
            val candidate = prepareBookSourceImportCandidate(source, selectedRules(index, rules))
            val activeSource = candidate.source(useSourceReplacement)
            val localSource = appDb.bookSourceDao.getBookSourcePart(activeSource.bookSourceUrl)
            val editedStatus = resolveImportBookSourceStatus(
                activeSource.lastUpdateTime,
                localSource?.lastUpdateTime,
            )
            ImportSourceUpdate(
                candidate,
                localSource,
                editedStatus,
                resolveRequiredPackIssueRows(index, activeSource),
            )
        }.onSuccess { update ->
            if (index !in allSources.indices) return@onSuccess
            sourceCandidates[index] = update.candidate
            allSources[index] = update.candidate.source(useSourceReplacement)
            checkSources[index] = update.localSource
            selectStatus[index] = canImportSource(index) &&
                resolveImportSourceSelection(update.status, manualSelections[index],
                    selectExisting = reimportSourceUrl == allSources[index].bookSourceUrl)
            newSourceStatus[index] = update.status.isNew
            updateSourceStatus[index] = update.status.isUpdate
            applyRequiredPackIssues(update.requiredPackIssues)
            successLiveData.value = allSources.size
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
        }.onFinally {
            sourceUpdatePending.value = false
        }.start()
    }

    var pendingReplacementDialog: Pair<Boolean, Int>? = null

    fun refreshSourceReplacements(
        index: Int = -1,
        source: BookSource? = null,
        ids: List<Long>? = null,
        openDialog: Boolean? = null,
        automatic: Boolean = automaticSourceReplacement,
    ): Boolean {
        if (sourceUpdatePending.value == true || (index != -1 && index !in sourceCandidates.indices)) return false
        if (automatic && (ids != null || openDialog == true)) return false
        val previousCandidates = sourceCandidates.toList()
        val previousIds = manualRuleIds.toMap()
        val previousMode = automaticSourceReplacement
        automaticSourceReplacement = automatic
        fun restorePreviousState() {
            automaticSourceReplacement = previousMode
            sourceCandidates.clear()
            sourceCandidates.addAll(previousCandidates)
            manualRuleIds.clear()
            manualRuleIds.putAll(previousIds)
            applyCandidateSources()
        }
        if (ids != null) {
            if (index == -1) sourceCandidates.indices.forEach { manualRuleIds[it] = ids }
            else manualRuleIds[index] = ids
        }
        val selectedIds = manualRuleIds.toMap().takeUnless { automatic }
        sourceUpdatePending.value = true
        executeLazy {
            refreshBookSourceImportCandidates(
                previousCandidates,
                index,
                source,
                appDb.replaceRuleDao.findEnabledBySourceScope(),
                selectedIds,
            )
        }.onSuccess { candidates ->
            var comparisonSucceeded = true
            sourceCandidates.clear()
            sourceCandidates.addAll(candidates)
            applyCandidateSources()
            comparisonSource(
                preserveManualSelections = true,
                onError = {
                    comparisonSucceeded = false
                    restorePreviousState()
                },
            ) {
                if (comparisonSucceeded) {
                    AppConfig.importReplaceSource = automatic
                    if (openDialog != null) pendingReplacementDialog = openDialog to index
                }
                sourceUpdatePending.value = false
            }
        }.onError {
            errorLiveData.value = "ImportError:${it.localizedMessage}"
            AppLog.put("ImportError:${it.localizedMessage}", it)
            restorePreviousState()
            sourceUpdatePending.value = false
        }.start()
        return true
    }

    private fun selectedRules(index: Int, rules: List<io.legado.app.data.entities.ReplaceRule>) =
        if (automaticSourceReplacement) rules else rules.filter { it.id in manualRuleIds[index].orEmpty() }

    fun selectedManualRuleIds(index: Int = -1): List<Long> = if (index >= 0) manualRuleIds[index].orEmpty()
        else sourceCandidates.indices.map { manualRuleIds[it].orEmpty().toSet() }
            .reduceOrNull { all, ids -> all.intersect(ids) }?.toList().orEmpty()

    fun effectiveRuleIds(index: Int = -1): List<Long> = if (!useSourceReplacement) emptyList() else
        (if (index >= 0) listOfNotNull(sourceCandidates.getOrNull(index)) else sourceCandidates)
            .flatMap { it.effectiveRuleIds }.distinct()

    fun canImportSource(index: Int): Boolean =
        sourceCandidates.getOrNull(index)?.canImport(useSourceReplacement) != false

    fun originalSourceJson(index: Int): String? =
        sourceCandidates.getOrNull(index)?.originalJson

    fun replacedSourceJson(index: Int): String? =
        sourceCandidates.getOrNull(index)?.replacedJson

    fun sourceReplacementError(index: Int): String? =
        sourceCandidates.getOrNull(index)?.replacementError

}
