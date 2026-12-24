package io.legado.app.model

import android.annotation.SuppressLint
import android.util.Log
import io.legado.app.BuildConfig
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.*
import io.legado.app.help.book.isWebFile
import io.legado.app.help.coroutine.CompositeCoroutine
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.source.getBookType
import io.legado.app.help.source.sortUrls
import io.legado.app.model.rss.Rss
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.HtmlFormatter
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.*

enum class CheckSourceStatus {
    PASSED,
    FAILED,
    UNCHECKABLE,
    NOT_COMPLETED,
}

data class CheckSourceResult(
    val status: CheckSourceStatus,
    val detail: String = "",
)

data class CheckSourceSnapshot(
    val messages: Map<String, String>,
    val results: Map<String, CheckSourceResult>,
)

object Debug {
    private const val MAX_FINISHED_CHECK_SESSIONS = 4

    /** Run-terminating debug states: -1 (failed) and 1000 (completed). */
    private const val STATE_ERROR = -1
    private const val STATE_COMPLETED = 1000

    /**
     * One active debug run. The app's own debuggers (source/RSS editor, debug
     * WebSocket) take the single [legacy] slot so their mutual exclusion is
     * unchanged; every MCP client session gets its own run, which lets
     * independent sessions debug concurrently. The auto task runner registers
     * no run at all and only emits log lines. Plain log lines are routed
     * to the runs whose [sourceUrl] matches the logged source; the
     * completion/failure state of a run is delivered to that run only
     * (matched by [sessionId]), and a terminal state emitted outside any
     * debug run (the auto task runner logs its outcome that way) reaches
     * legacy runs watching the same source only, so neither another
     * session's nor a task's outcome is delivered to a session still
     * executing.
     */
    private class DebugRun(
        val id: Long,
        val owner: Callback,
        val legacy: Boolean,
    ) {
        var sourceUrl: String? = null
        var sessionId: Long = 0L
        var startTime: Long = System.currentTimeMillis()
        val tasks: CompositeCoroutine = CompositeCoroutine()
    }

    private val debugRuns = LinkedHashMap<Long, DebugRun>()
    private var nextDebugRunId = 0L
    private var debugSessionIdCounter = 0L

    /**
     * Owner of the newest active debug run, or null when no debug is running.
     * Read-only view for callers that only need "is any debug active" (idle
     * watchdog, explore JSON logging).
     */
    @get:Synchronized
    val callback: Callback?
        get() = debugRuns.values.lastOrNull()?.owner

    val debugMessageMap = HashMap<String, String>()
    private val debugTimeMap = HashMap<String, Long>()
    private var nextCheckSessionId = 0L
    private var activeCheckSessionId: Long? = null
    private var startedCheckSessionId: Long? = null
    private val activeCheckSourceUrls = HashSet<String>()
    private val activeCheckResults = HashMap<String, CheckSourceResult>()
    private val finishedCheckSnapshots = LinkedHashMap<Long, CheckSourceSnapshot>()
    @get:Synchronized
    var isChecking: Boolean = false
        private set

    @SuppressLint("ConstantLocale")
    private val debugTimeFormat = SimpleDateFormat("[mm:ss.SSS]", Locale.getDefault())

    @Synchronized
    fun log(
        sourceUrl: String?,
        msg: String = "",
        print: Boolean = true,
        isHtml: Boolean = false,
        showTime: Boolean = true,
        state: Int = 1,
        originSessionId: Long = 0L,
    ) {
        if (BuildConfig.DEBUG) {
            Log.d("sourceDebug", msg)
        }
        //调试信息始终要执行
        if (print) {
            // Snapshot first: a callback may release its own run (e.g. on the
            // completion state) while it is being notified.
            // A completion/failure state carries the identity of the run that
            // produced it ([originSessionId]): it is delivered to that run
            // only, so another session debugging the same source is neither
            // finished nor cancelled by this session's outcome. A terminal
            // state emitted outside any debug run (originSessionId == 0, e.g.
            // the auto task runner's outcome lines) never reaches an MCP
            // session run: a completion that run did not produce must not
            // finish or cancel it. Such a state still reaches the app's own
            // legacy debuggers watching the same source, matching the
            // delivery the former single-callback engine gave them. Plain
            // log lines keep the sourceUrl-shared delivery.
            val isTerminal = state == STATE_ERROR || state == STATE_COMPLETED
            val targets = when {
                isTerminal && originSessionId != 0L ->
                    debugRuns.values.filter { it.sessionId == originSessionId }

                isTerminal ->
                    debugRuns.values.filter { it.legacy && it.sourceUrl == sourceUrl }

                else ->
                    debugRuns.values.filter { it.sourceUrl == sourceUrl }
            }
            targets.forEach { run ->
                var printMsg = msg
                if (isHtml) {
                    printMsg = HtmlFormatter.format(msg)
                }
                if (showTime) {
                    val time = debugTimeFormat.format(
                        Date(System.currentTimeMillis() - run.startTime)
                    )
                    printMsg = "$time $printMsg"
                }
                run.owner.printLog(state, printMsg)
            }
        }
        if (isChecking && sourceUrl != null && (msg).length < 30) {
            var printMsg = msg
            if (isHtml) {
                printMsg = HtmlFormatter.format(msg)
            }
            if (showTime && debugTimeMap[sourceUrl] != null) {
                val time =
                    debugTimeFormat.format(Date(System.currentTimeMillis() - debugTimeMap[sourceUrl]!!))
                printMsg = printMsg.replace(AppPattern.debugMessageSymbolRegex, "")

                debugMessageMap[sourceUrl] = "$time $printMsg"
            }
        }
    }

    @Synchronized
    internal fun isDebugging(sourceUrl: String): Boolean {
        return debugRuns.values.any { it.sourceUrl == sourceUrl }
    }

    /**
     * Legacy admission for the app's own debuggers: one global run at a time,
     * mutually exclusive with a running source check (unchanged behavior).
     */
    @Synchronized
    fun tryAcquireCallback(owner: Callback): Boolean {
        if (isChecking) return false
        val current = debugRuns.values.firstOrNull { it.owner === owner }
        if (current != null) return true
        if (debugRuns.isNotEmpty()) return false
        addDebugRun(owner, legacy = true)
        return true
    }

    /**
     * MCP session-scoped admission: a run owned by another MCP session (or an
     * in-flight source check) does not turn this call away, so different
     * sessions execute concurrently. The app's legacy debug run still
     * excludes it.
     */
    @Synchronized
    internal fun tryAcquireSessionCallback(owner: Callback): Boolean {
        if (debugRuns.values.any { it.legacy }) return false
        val current = debugRuns.values.firstOrNull { it.owner === owner }
        if (current != null) return true
        addDebugRun(owner, legacy = false)
        return true
    }

    private fun addDebugRun(owner: Callback, legacy: Boolean): DebugRun {
        val run = DebugRun(++nextDebugRunId, owner, legacy)
        debugRuns[run.id] = run
        return run
    }

    @Synchronized
    fun cancelDebug(owner: Callback): Boolean {
        val run = debugRuns.values.firstOrNull { it.owner === owner } ?: return false
        debugRuns.remove(run.id)
        run.tasks.clear()
        return true
    }

    @Synchronized
    fun log(msg: String?) {
        val message = msg ?: ""
        // Deliver once per active source. Iterating runs and logging each
        // run's source would fan the line out once per same-source run and
        // duplicate it in every callback, so collapse the source list first.
        val sourceUrls = debugRuns.values.mapNotNull { it.sourceUrl }.distinct()
        sourceUrls.forEach { log(it, message, true) }
    }

    @Synchronized
    private fun beginDebugSession(sourceUrl: String, owner: Callback?): Long? {
        val run = if (owner != null) {
            debugRuns.values.firstOrNull { it.owner === owner }
        } else {
            // Legacy callers that did not pass an owner only ever run alone.
            debugRuns.values.singleOrNull()
        } ?: return null
        run.tasks.clear()
        run.sessionId = ++debugSessionIdCounter
        run.sourceUrl = sourceUrl
        run.startTime = System.currentTimeMillis()
        return run.sessionId
    }

    @Synchronized
    fun startSimpleDebug(owner: Callback, sourceUrl: String): Boolean {
        if (!tryAcquireCallback(owner)) return false
        return beginDebugSession(sourceUrl, owner) != null
    }

    /**
     * Session-scoped variant used by MCP `eval_js`: unlike [startSimpleDebug]
     * it admits one run per MCP session, so another session's debug does not
     * reject this call. The legacy app debug slot still excludes it.
     */
    @Synchronized
    internal fun startSessionDebug(owner: Callback, sourceUrl: String): Boolean {
        if (!tryAcquireSessionCallback(owner)) return false
        return beginDebugSession(sourceUrl, owner) != null
    }

    /**
     * [startSessionDebug] variant that also hands back the debug session id,
     * so a caller can address this run's own completion events with
     * [log]'s `originSessionId` (directed terminal delivery).
     */
    @Synchronized
    internal fun startSessionDebugRun(owner: Callback, sourceUrl: String): Long? {
        if (!tryAcquireSessionCallback(owner)) return null
        return beginDebugSession(sourceUrl, owner)
    }

    private inline fun withActiveDebugSession(sessionId: Long, block: (String) -> Unit) {
        val sourceUrl = synchronized(this) {
            debugRuns.values
                .firstOrNull { it.sessionId == sessionId && it.sourceUrl != null }
                ?.sourceUrl
        }
        if (sourceUrl != null) {
            block(sourceUrl)
        }
    }

    private fun trackDebugTask(sessionId: Long, task: Coroutine<*>) {
        val accepted = synchronized(this) {
            val run = debugRuns.values
                .firstOrNull { it.sessionId == sessionId && it.sourceUrl != null }
            if (run != null) {
                run.tasks.add(task)
                true
            } else {
                false
            }
        }
        if (!accepted) {
            task.cancel()
        }
    }

    /**
     * Starts a source check session.
     *
     * @param allowConcurrentDebug when true (MCP `check_source`), debug runs
     * owned by MCP sessions may stay active; the check is still exclusive with
     * the app's own legacy debug run and with another check.
     */
    @Synchronized
    fun tryStartCheckSession(allowConcurrentDebug: Boolean = false): Long? {
        if (isChecking) return null
        if (!allowConcurrentDebug && debugRuns.isNotEmpty()) return null
        if (allowConcurrentDebug && debugRuns.values.any { it.legacy }) return null
        val sessionId = ++nextCheckSessionId
        activeCheckSessionId = sessionId
        startedCheckSessionId = null
        activeCheckSourceUrls.clear()
        activeCheckResults.clear()
        isChecking = true
        return sessionId
    }

    fun tryStartChecking(): Boolean = tryStartCheckSession() != null

    @Synchronized
    fun markCheckServiceStarted(sessionId: Long): Boolean {
        if (!isChecking || activeCheckSessionId != sessionId) return false
        startedCheckSessionId = sessionId
        return true
    }

    @Synchronized
    fun isCheckServiceStarted(sessionId: Long): Boolean =
        startedCheckSessionId == sessionId || finishedCheckSnapshots.containsKey(sessionId)

    @Synchronized
    fun isChecking(sessionId: Long): Boolean =
        isChecking && activeCheckSessionId == sessionId

    @Synchronized
    fun currentCheckSession(): Long? = activeCheckSessionId.takeIf { isChecking }

    @Synchronized
    fun prepareCheckSession(sessionId: Long, sourceUrls: Collection<String>) {
        if (activeCheckSessionId != sessionId) return
        activeCheckSourceUrls.clear()
        activeCheckSourceUrls.addAll(sourceUrls)
        activeCheckResults.clear()
        sourceUrls.forEach {
            debugMessageMap.remove(it)
            debugTimeMap.remove(it)
        }
    }

    @Synchronized
    fun getCheckSnapshot(
        sessionId: Long,
        sourceUrls: Collection<String>,
    ): CheckSourceSnapshot {
        val snapshot = if (activeCheckSessionId == sessionId) {
            CheckSourceSnapshot(debugMessageMap, activeCheckResults)
        } else {
            finishedCheckSnapshots[sessionId] ?: CheckSourceSnapshot(emptyMap(), emptyMap())
        }
        return CheckSourceSnapshot(
            messages = sourceUrls.associateWith { snapshot.messages[it].orEmpty() },
            results = sourceUrls.mapNotNull { url ->
                snapshot.results[url]?.let { url to it }
            }.toMap(),
        )
    }

    @Synchronized
    fun takeCheckSnapshot(
        sessionId: Long,
        sourceUrls: Collection<String>,
    ): CheckSourceSnapshot {
        val snapshot = getCheckSnapshot(sessionId, sourceUrls)
        if (activeCheckSessionId != sessionId) {
            finishedCheckSnapshots.remove(sessionId)
        }
        return snapshot
    }

    @Synchronized
    fun recordCheckResult(sessionId: Long, sourceUrl: String, result: CheckSourceResult) {
        if (activeCheckSessionId != sessionId) return
        activeCheckResults[sourceUrl] = result
    }

    @Synchronized
    fun startChecking(sessionId: Long, source: BookSource) {
        if (!isChecking || activeCheckSessionId != sessionId) return
        debugTimeMap[source.bookSourceUrl] = System.currentTimeMillis()
        debugMessageMap[source.bookSourceUrl] = "${debugTimeFormat.format(Date(0))} 开始校验"
    }

    @Synchronized
    fun finishChecking(sessionId: Long): Boolean {
        if (!isChecking || activeCheckSessionId != sessionId) return false
        if (startedCheckSessionId == sessionId) {
            finishedCheckSnapshots[sessionId] = CheckSourceSnapshot(
                messages = activeCheckSourceUrls.associateWith { debugMessageMap[it].orEmpty() },
                results = activeCheckSourceUrls.mapNotNull { url ->
                    activeCheckResults[url]?.let { url to it }
                }.toMap(),
            )
        }
        while (finishedCheckSnapshots.size > MAX_FINISHED_CHECK_SESSIONS) {
            finishedCheckSnapshots.remove(finishedCheckSnapshots.keys.first())
        }
        isChecking = false
        activeCheckSessionId = null
        startedCheckSessionId = null
        activeCheckSourceUrls.clear()
        activeCheckResults.clear()
        return true
    }

    @Synchronized
    fun finishChecking() {
        activeCheckSessionId?.let { finishChecking(it) }
    }

    @Synchronized
    fun getRespondTime(sessionId: Long, sourceUrl: String, succeeded: Boolean): Long {
        if (activeCheckSessionId != sessionId) return CheckSource.timeout
        val startTime = debugTimeMap[sourceUrl] ?: return CheckSource.timeout
        val spendingTime = System.currentTimeMillis() - startTime
        return if (succeeded) spendingTime else CheckSource.timeout + spendingTime
    }

    @Synchronized
    fun updateFinalMessage(sessionId: Long, sourceUrl: String, state: String) {
        if (activeCheckSessionId != sessionId) return
        updateFinalMessage(sourceUrl, state)
    }

    @Synchronized
    fun updateFinalMessage(sourceUrl: String, state: String) {
        if (debugTimeMap[sourceUrl] != null && debugMessageMap[sourceUrl] != null) {
            val spendingTime = System.currentTimeMillis() - debugTimeMap[sourceUrl]!!
            debugTimeMap[sourceUrl] =
                if (state == "校验成功" || state.startsWith("无法校验")) {
                    spendingTime
                } else {
                    CheckSource.timeout + spendingTime
                }
            val printTime = debugTimeFormat.format(Date(spendingTime))
            debugMessageMap[sourceUrl] = "$printTime $state"
        }
    }

    @Synchronized
    fun updateCheckMessage(sessionId: Long, sourceUrl: String, state: String) {
        if (activeCheckSessionId != sessionId) return
        val printTime = debugMessageMap[sourceUrl]?.substringBefore(' ') ?: return
        debugMessageMap[sourceUrl] = "$printTime $state"
    }

    suspend fun startDebug(scope: CoroutineScope, rssSource: RssSource) {
        val sessionId = beginDebugSession(rssSource.sourceUrl, scope as? Callback) ?: return
        withActiveDebugSession(sessionId) { sourceUrl ->
            log(sourceUrl, "︾开始解析")
        }
        val sort = rssSource.sortUrls().firstOrNull() ?: ("" to rssSource.sourceUrl)
        val articles = Rss.getArticles(scope, sort.first, sort.second, rssSource, 1)
            .onSuccess {
                withActiveDebugSession(sessionId) { sourceUrl ->
                    if (it.first.isEmpty()) {
                        log(sourceUrl, "⇒列表页解析成功，为空")
                        log(sourceUrl, "︽解析完成", state = 1000, originSessionId = sessionId)
                    } else {
                        val ruleContent = rssSource.ruleContent
                        if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                            log(sourceUrl, "︽列表页解析完成")
                            log(sourceUrl, showTime = false)
                            if (ruleContent.isNullOrEmpty()) {
                                log(
                                    sourceUrl,
                                    "⇒内容规则为空，默认获取整个网页",
                                    state = 1000,
                                    originSessionId = sessionId,
                                )
                            } else {
                                rssContentDebug(
                                    scope,
                                    it.first[0],
                                    ruleContent,
                                    rssSource,
                                    sourceUrl,
                                    sessionId,
                                )
                            }
                        } else {
                            log(sourceUrl, "⇒存在描述规则，不解析内容页")
                            log(
                                sourceUrl,
                                "︽解析完成",
                                state = 1000,
                                originSessionId = sessionId,
                            )
                        }
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { sourceUrl ->
                    log(
                        sourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, articles)
    }

    fun startDebug(scope: CoroutineScope, rssSource: RssSource, key: String) {
        val sessionId = beginDebugSession(rssSource.sourceUrl, scope as? Callback) ?: return
        withActiveDebugSession(sessionId) { sourceUrl ->
            when {
                key.contains("::") -> {
                    val name = key.substringBefore("::")
                    val url = key.substringAfter("::")
                    log(sourceUrl, "⇒开始访问分类页:$url")
                    log(sourceUrl, "︾开始解析分类页")
                    sortDebug(scope, rssSource, name, url, sourceUrl, sessionId = sessionId)
                }

                key.isAbsUrl() -> {
                    val ruleContent = rssSource.ruleContent
                    if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                        if (ruleContent.isNullOrEmpty()) {
                            log(
                                sourceUrl,
                                "⇒内容规则为空，默认获取整个网页",
                                state = 1000,
                                originSessionId = sessionId,
                            )
                        } else {
                            val rssArticle = RssArticle()
                            rssArticle.origin = rssSource.sourceUrl
                            rssArticle.link = key
                            log(sourceUrl, "⇒开始访问内容页:$key")
                            rssContentDebug(
                                scope,
                                rssArticle,
                                ruleContent,
                                rssSource,
                                sourceUrl,
                                sessionId,
                            )
                        }
                    } else {
                        log(sourceUrl, "⇒存在描述规则，不解析内容页")
                        log(sourceUrl, "︽解析完成", state = 1000, originSessionId = sessionId)
                    }
                }

                else -> {
                    val searchUrl = rssSource.searchUrl
                    if (searchUrl.isNullOrEmpty()) {
                        log(sourceUrl, "⇒搜索URL为空", state = -1, originSessionId = sessionId)
                        return@withActiveDebugSession
                    }
                    log(sourceUrl, "⇒开始搜索关键字:$key")
                    log(sourceUrl, "︾开始解析搜索页")
                    sortDebug(scope, rssSource, "搜索", searchUrl, sourceUrl, key, sessionId)
                }
            }
        }
    }

    private fun sortDebug(
        scope: CoroutineScope,
        rssSource: RssSource,
        name: String,
        url: String,
        sourceUrl: String,
        key: String? = null,
        sessionId: Long,
    ) {
        val articles = Rss.getArticles(scope, name, url, rssSource, 1, key)
            .onSuccess {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    if (it.first.isEmpty()) {
                        log(activeSourceUrl, "⇒列表页解析成功，为空")
                        log(
                            activeSourceUrl,
                            "︽解析完成",
                            state = 1000,
                            originSessionId = sessionId,
                        )
                    } else {
                        val ruleContent = rssSource.ruleContent
                        if (!rssSource.ruleArticles.isNullOrBlank() && rssSource.ruleDescription.isNullOrBlank()) {
                            log(activeSourceUrl, "︽列表页解析完成")
                            log(activeSourceUrl, showTime = false)
                            if (ruleContent.isNullOrEmpty()) {
                                log(
                                    activeSourceUrl,
                                    "⇒内容规则为空，默认获取整个网页",
                                    state = 1000,
                                    originSessionId = sessionId,
                                )
                            } else {
                                rssContentDebug(
                                    scope,
                                    it.first[0],
                                    ruleContent,
                                    rssSource,
                                    activeSourceUrl,
                                    sessionId,
                                )
                            }
                        } else {
                            log(activeSourceUrl, "⇒存在描述规则，不解析内容页")
                            log(
                                activeSourceUrl,
                                "︽解析完成",
                                state = 1000,
                                originSessionId = sessionId,
                            )
                        }
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, articles)
    }

    private fun rssContentDebug(
        scope: CoroutineScope,
        rssArticle: RssArticle,
        ruleContent: String,
        rssSource: RssSource,
        sourceUrl: String,
        sessionId: Long,
    ) {
        log(sourceUrl, "︾开始解析内容页")
        val content = Rss.getContent(scope, rssArticle, ruleContent, rssSource)
            .onSuccess {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(activeSourceUrl, it)
                    log(
                        activeSourceUrl,
                        "︽内容页解析完成",
                        state = 1000,
                        originSessionId = sessionId,
                    )
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, content)
    }

    /**
     * 「++目录地址」「--正文地址」直接调试所需的书籍/章节上下文。
     *
     * 纯函数：只根据书源与调试关键字构造，不读写任何调试运行状态；每次调用
     * 返回新的 Book/BookChapter，由 [startDebug] 交给当前调试会话
     * （debugRuns 多会话模型，一个 MCP 会话一个 run）独占使用，互不串扰。
     */
    internal class DirectBookDebug(val book: Book, val chapter: BookChapter?)

    internal fun directBookDebug(source: BookSource, key: String): DirectBookDebug? {
        val content = key.startsWith("--")
        if (!content && !key.startsWith("++")) return null

        val url = key.substring(2)
        val book = Book(origin = source.bookSourceUrl)
        // JS 源直接调试时没有搜索、详情页提供书籍信息。规则源沿用原来的地址拼接方式。
        if (source.isJsSource()) {
            book.bookUrl = url
            book.tocUrl = url
            book.originName = source.bookSourceName
            book.originOrder = source.customOrder
            book.name = "调试"
            book.type = source.getBookType()
        } else if (!content) {
            book.tocUrl = url
        }
        val chapter = if (content) {
            BookChapter(url = url, title = "调试", baseUrl = book.tocUrl, bookUrl = book.bookUrl)
        } else null
        return DirectBookDebug(book, chapter)
    }

    fun startDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        key: String,
        owner: Callback? = null,
    ) {
        val sessionId = beginDebugSession(
            bookSource.bookSourceUrl,
            owner ?: scope as? Callback,
        ) ?: return
        withActiveDebugSession(sessionId) { sourceUrl ->
            val direct = directBookDebug(bookSource, key)
            when {
                // 直接调试前缀优先于「::」发现页与绝对地址判定：
                // 如 --https://[::1]/chapter/1 含双冒号，以前会被误判为发现页。
                direct != null -> {
                    val chapter = direct.chapter
                    if (chapter == null) {
                        log(sourceUrl, "⇒开始访问目录页:${direct.book.tocUrl}")
                        tocDebug(scope, bookSource, direct.book, sourceUrl, sessionId)
                    } else {
                        log(sourceUrl, "⇒开始访问正文页:${chapter.url}")
                        contentDebug(
                            scope,
                            bookSource,
                            direct.book,
                            chapter,
                            null,
                            sourceUrl,
                            sessionId
                        )
                    }
                }

                key.isAbsUrl() -> {
                    val book = Book()
                    book.origin = bookSource.bookSourceUrl
                    book.bookUrl = key
                    log(sourceUrl, "⇒开始访问详情页:$key")
                    infoDebug(scope, bookSource, book, sourceUrl, sessionId)
                }

                key.contains("::") -> {
                    val url = key.substringAfter("::")
                    log(sourceUrl, "⇒开始访问发现页:$url")
                    exploreDebug(scope, bookSource, url, sourceUrl, sessionId)
                }

                else -> {
                    log(sourceUrl, "⇒开始搜索关键字:$key")
                    searchDebug(scope, bookSource, key, sourceUrl, sessionId)
                }
            }
        }
    }

    private fun exploreDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        url: String,
        sourceUrl: String,
        sessionId: Long,
    ) {
        log(sourceUrl, "︾开始解析发现页")
        val explore = WebBook.exploreBook(scope, bookSource, url, 1)
            .onSuccess { exploreBooks ->
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    if (exploreBooks.isNotEmpty()) {
                        log(activeSourceUrl, "︽发现页解析完成")
                        log(activeSourceUrl, showTime = false)
                        infoDebug(
                            scope,
                            bookSource,
                            exploreBooks[0].toBook(),
                            activeSourceUrl,
                            sessionId,
                        )
                    } else {
                        log(
                            activeSourceUrl,
                            "︽未获取到书籍",
                            state = -1,
                            originSessionId = sessionId,
                        )
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, explore)
    }

    private fun searchDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        key: String,
        sourceUrl: String,
        sessionId: Long,
    ) {
        log(sourceUrl, "︾开始解析搜索页")
        val search = WebBook.searchBook(scope, bookSource, key, 1)
            .onSuccess { searchBooks ->
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    if (searchBooks.isNotEmpty()) {
                        log(activeSourceUrl, "︽搜索页解析完成")
                        log(activeSourceUrl, showTime = false)
                        infoDebug(
                            scope,
                            bookSource,
                            searchBooks[0].toBook(),
                            activeSourceUrl,
                            sessionId,
                        )
                    } else {
                        log(
                            activeSourceUrl,
                            "︽未获取到书籍",
                            state = -1,
                            originSessionId = sessionId,
                        )
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, search)
    }

    private fun infoDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        sourceUrl: String,
        sessionId: Long,
    ) {
        if (book.tocUrl.isNotBlank()) {
            log(sourceUrl, "≡已获取目录链接,跳过详情页")
            log(sourceUrl, showTime = false)
            tocDebug(scope, bookSource, book, sourceUrl, sessionId)
            return
        }
        log(sourceUrl, "︾开始解析详情页")
        val info = WebBook.getBookInfo(scope, bookSource, book)
            .onSuccess {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(activeSourceUrl, "︽详情页解析完成")
                    log(activeSourceUrl, showTime = false)
                    if (!book.isWebFile) {
                        tocDebug(scope, bookSource, book, activeSourceUrl, sessionId)
                    } else {
                        log(
                            activeSourceUrl,
                            "≡文件类书源跳过解析目录",
                            state = 1000,
                            originSessionId = sessionId,
                        )
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, info)
    }

    private fun tocDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        sourceUrl: String,
        sessionId: Long,
    ) {
        log(sourceUrl, "︾开始解析目录页")
        val chapterList = WebBook.getChapterList(scope, bookSource, book)
            .onSuccess { chapters ->
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(activeSourceUrl, "︽目录页解析完成")
                    log(activeSourceUrl, showTime = false)
                    val toc = chapters.filter { !(it.isVolume && it.url.startsWith(it.title)) }
                    if (toc.isEmpty()) {
                        log(
                            activeSourceUrl,
                            "≡没有正文章节", state = -1,
                            originSessionId = sessionId,
                        )
                    } else {
                        val nextChapterUrl = toc.getOrNull(1)?.url ?: toc.first().url
                        contentDebug(
                            scope,
                            bookSource,
                            book,
                            toc.first(),
                            nextChapterUrl,
                            activeSourceUrl,
                            sessionId,
                        )
                    }
                }
            }
            .onError {
                withActiveDebugSession(sessionId) { activeSourceUrl ->
                    log(
                        activeSourceUrl,
                        it.stackTraceStr,
                        state = -1,
                        originSessionId = sessionId,
                    )
                }
            }
        trackDebugTask(sessionId, chapterList)
    }

    private fun contentDebug(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        nextChapterUrl: String?,
        sourceUrl: String,
        sessionId: Long,
    ) {
        log(sourceUrl, "︾开始解析正文页")
        // 调试链接可能与书架章节相同，避免脚本用临时章节的元数据覆盖书架记录。
        if (bookSource.isJsSource()) bookChapter.deferUpdates = true
        val content = WebBook.getContent(
            scope = scope,
            bookSource = bookSource,
            book = book,
            bookChapter = bookChapter,
            nextChapterUrl = nextChapterUrl,
            needSave = false
        ).onSuccess {
            withActiveDebugSession(sessionId) { activeSourceUrl ->
                log(
                    activeSourceUrl,
                    "︽正文页解析完成",
                    state = 1000,
                    originSessionId = sessionId,
                )
            }
        }.onError {
            withActiveDebugSession(sessionId) { activeSourceUrl ->
                log(
                    activeSourceUrl,
                    it.stackTraceStr,
                    state = -1,
                    originSessionId = sessionId,
                )
            }
        }
        trackDebugTask(sessionId, content)
    }

    interface Callback {
        fun printLog(state: Int, msg: String)
    }
}