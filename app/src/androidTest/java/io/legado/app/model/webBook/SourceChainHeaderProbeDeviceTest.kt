package io.legado.app.model.webBook

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.api.controller.ReviewController
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.ReviewRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.CacheManager
import io.legado.app.model.analyzeRule.ReviewRuleParser
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID

/**
 * 批八 §5.4「真无安装包、无 manager 快路」设备对照探针。
 *
 * 在测试进程内起本地 mock HTTP 服务，用规则源与纯 JS 源各驱动
 * 搜索 → 详情 → 目录（含目录分页）→ 正文（含正文分页）→ 评论（段评统计），
 * 由 mock 服务端逐请求记录路径、UA、Cookie、登录相关头（是否存在、是否为
 * 夹具假值）与头规则求值计数；同时测试侧按跳读取头规则 JS 的 cache 累加
 * 副作用，得到每跳的真实求值次数。
 *
 * 求值计数来自书源头规则本身：header 是一段 `@js:` 表达式，每次被求值都会
 * 把 cache 计数器 +1，并把当前值写入请求头 `X-W57-Header-Eval`，服务端记录
 * 该值；因此计数不是用例按请求数自算的，而是产品代码真实执行 header 规则的
 * 副作用。用例只做自检断言（各跳到达、计数为正、每次请求 HTTP 响应成功、
 * 逐跳返回内容的数量与数据字段符合夹具预期、停服后服务端全量请求与五跳
 * 拼接逐条对账、逐跳请求路径序列与次数符合预期、段评业务成功、无夹具污染），
 * 两树（基准 b0adec296 与
 * 最终树）的数值差异由分析代理比较，本用例不写死任何批八行为期望。
 *
 * Cookie 隔离：每条链使用含完整 runId 和链标记的 localhost 域名；启动 mock
 * 服务前只读确认没有 DB/会话/WebView Cookie，也没有同 URL 书源/书籍/章节。
 * 域已占用、无法绑定或全套冲突检查不通过时，在修改任何应用数据之前退出。
 * 规则链与 JS 链的全部冲突与占用检查（书源、书库记录、缓存键、Cookie 域、登录头键）
 * 先在各自的预检阶段一次做完，两条链全部通过后才开始任何夹具写入；自检写入前还会再次核对计数键
 * 两层仍无记录（包括 DB 值为 null 的行），发现既存记录即停止且不启动
 * 自检写入与清理。每一跳请求前都核对计数键当前值与
 * 上一跳结束时已知的写入值，不一致立即停止、不继续累加。清理只删除当前值
 * 等于本次写入值的条目（计数期望值取头规则自身发出的 X-W57-Header-Eval，
 * Cookie 仅在夹具搜索响应已发出后按层核对；计数／登录头／Cookie 的内存层
 * 与应用直写路径（CacheManager.putMemory、WebCacheManager.putMemory、
 * CookieStore.saveCookie）在同一把 LruCache 锁内完成读回—比对—删除，
 * 比较保留原始 Any?：只有原值本身是 String 且与夹具字符串精确相等才删除，
 * 整数等其他非空类型一律按冲突保留并记错；登录头查空与写入也在这两把锁
 * （CacheManager 监视器 + LruCache 锁）内完成；反射取不到锁时保留并记错；
 * 会话层清理必须使用带完整 runId 的本次写入 Cookie 快照；书源/书籍/章节
 * 按插入事务内回读的整行快照逐字段比对，并在删除事务内回读确认目标不存在；
 * DB/缓存记录值为 null 一律视为已被改动、保留并记入清理失败清单；失败信息
 * 不写外部原值。
 * 不再保存或恢复设备上原有的 Cookie。
 *
 * 报告只写已知夹具常量或脱敏标记，不写任何原始请求头；Cookie 只接受与预期
 * 那一个 `name=value` 完全一致的原串。非夹具值不会原样写入 JSON：一旦出现
 * 即以 item/reason 固定代码记入 fixtureViolations 并报错。测试失败时报告仅
 * 保留结构化失败记录（item 数据类别、reason 原因两个固定代码），不写运行
 * 标识、夹具正文、网址、书名、缓存键或任何实际内容；测试通过时的报告保持原样。
 *
 * 全部值均为夹具假值，不涉及真实账号或令牌；只监听回环地址，不访问外网。
 * 逐跳记录写入 targetContext.filesDir/w57-header-probe.json（每次覆盖），
 * 用例结束只删除本次确认创建的书源/书籍/章节/登录头/Cookie/cache 计数，
 * mock 服务停止失败也会记入清理失败清单。
 */
@RunWith(AndroidJUnit4::class)
class SourceChainHeaderProbeDeviceTest {

    @Test
    fun ruleAndJsSourcesRecordPerHopHeaderEvaluationsAndLoginSemantics() = runBlocking {
        val runId = newRunId()
        val report = JSONObject()
            .put("probe", "batch8-w57-header-probe")
            .put("runId", runId)
            .put("status", "started")
            .put("generatedAt", System.currentTimeMillis())
            .put("fixtures", fixtureJson(runId))
        val chains = JSONArray()
        report.put("chains", chains)
        val chainFailures = JSONArray()
        val cleanupFailures = JSONArray()
        val fixtureViolations = JSONArray()
        // 先落一个 started 桩，避免上一轮残留文件在失败时被误读成本轮证据。
        writeReport(report, runId, create = true)

        var failure: Throwable? = null
        try {
            // 预检先行：规则链与 JS 链的全部只读冲突/占用检查（书源、书库
            // 记录、缓存键、Cookie 域、登录头键）必须先在各自 prepareChain
            // 中完成；预检阶段只启动本地 mock 服务、构造内存书源对象，
            // 不写任何应用数据。两条链全部通过后才开始写入。
            val pending = ArrayList<PreparedChain>()
            var inPreflight = true
            try {
                pending.add(prepareChain("rule", runId, cleanupFailures))
                pending.add(prepareChain("js", runId, cleanupFailures))
                inPreflight = false
                // 计划一旦移出列表即移交所有权：recordPreparedChain 的 finally
                // 负责停止它自己的 mock 服务并清理本次写入的夹具。
                while (pending.isNotEmpty()) {
                    val plan = pending.removeAt(0)
                    recordPreparedChain(
                        plan,
                        runId,
                        chains,
                        chainFailures,
                        cleanupFailures,
                        fixtureViolations,
                    )
                }
            } catch (error: Throwable) {
                if (inPreflight) {
                    // 预检阶段失败：只记录固定的数据类别与原因，不写域名、URL 等夹具内容。
                    chainFailures.putFailure(
                        ITEM_PREFLIGHT,
                        fixedReasonFor(error, REASON_PREFLIGHT_FAILED),
                        "预检失败: ${error.javaClass.simpleName}",
                    )
                }
                throw error
            } finally {
                // 预检未全部通过、或前一条链失败导致后一条链尚未开跑时，
                // 在这里停止尚未移交的 mock 服务；此阶段没有任何夹具写入。
                pending.forEach { plan ->
                    recordStopFailure(
                        plan.server,
                        "预检中止后停止mock服务(${plan.server.host})",
                        cleanupFailures,
                    )
                }
            }
        } catch (error: Throwable) {
            if (chainFailures.length() == 0) {
                // 兜底：主流程异常尚未记入链路失败记录时补记固定代码。
                chainFailures.putFailure(
                    ITEM_CHAIN,
                    fixedReasonFor(error, REASON_CHECK_FAILED),
                    "主流程异常: ${error.javaClass.simpleName}",
                )
            }
            failure = error
        }
        var validationFailed = false
        if (failure == null && cleanupFailures.length() == 0 && fixtureViolations.length() == 0) {
            try {
                validate(chains)
            } catch (_: Throwable) {
                // validate 中可能抛出 JSON/映射等任意异常；报告只保留固定错误码，
                // 不让异常消息或夹具内容进入外层报告。
                validationFailed = true
                chainFailures.putFailure(
                    ITEM_RESULT_VALIDATION,
                    REASON_VALIDATION_FAILED,
                    "结果校验失败",
                )
            }
        }
        val failed = failure != null || validationFailed ||
            cleanupFailures.length() > 0 || fixtureViolations.length() > 0
        if (failed) {
            // 失败报告只写固定代码：运行标识与夹具整体脱敏；chains 改为本次实际
            // 发生的链路失败记录，原始链路明细含夹具内容不写入失败报告；
            // cleanupFailures 与 fixtureViolations 保留本次实际记录的结构化条目，
            // 不再清空明细后统一改写成一个代码。
            report.put("runId", "REDACTED")
            report.put("fixtures", JSONObject().put("code", "FIXTURE_DATA_REDACTED"))
            report.put("chains", chainFailures)
        }
        report.put("cleanupFailures", cleanupFailures)
        report.put("fixtureViolations", fixtureViolations)
        report.put(
            "status",
            when {
                // 清理失败优先于主流程 error：只要 cleanupFailures 非空，
                // 结果就体现清理状态；原始 error 仍写入下方 error 字段。
                cleanupFailures.length() > 0 -> "cleanup-failure"
                failure != null || validationFailed -> "error"
                fixtureViolations.length() > 0 -> "fixture-violation"
                else -> "completed"
            }
        )
        if (failure != null || validationFailed) report.put("error", "PROBE_FAILED")
        report.put("finishedAt", System.currentTimeMillis())
        writeReport(report, runId, create = false)

        // 抛出顺序与 status 的判定优先级保持一致：
        // 清理失败 > 主流程异常 > 数据校验失败 > 结果校验失败。
        if (cleanupFailures.length() > 0) {
            throw IllegalStateException("PROBE_FAILED: cleanup")
        }
        failure?.let { throw IllegalStateException("PROBE_FAILED: execution") }
        if (fixtureViolations.length() > 0) {
            throw IllegalStateException("PROBE_FAILED: fixture")
        }
        if (validationFailed) {
            throw IllegalStateException("PROBE_FAILED: validation")
        }
    }

    // ---------------------------------------------------------------------
    // 链路驱动
    // ---------------------------------------------------------------------

    /**
     * 一条链的预检结果：只含本地 mock 服务与内存中的书源对象。
     * 预检阶段不做任何应用数据写入。
     */
    private class PreparedChain(
        val sourceType: String,
        val counterKey: String,
        val fixture: String,
        val ua: String,
        val cookieName: String,
        val cookieValue: String,
        val bookName: String,
        val bookAuthor: String,
        val hostCandidate: Int,
        val server: ProbeServer,
        val source: BookSource,
    )

    /**
     * 预检阶段：启动本地 mock 服务、构造书源并完成全部只读冲突与占用
     * 检查（书源、书库记录、缓存键、Cookie 域、登录头键）。本阶段不写
     * 任何应用数据；任何一项不通过都停止本阶段启动的 mock 服务后抛出，
     * 调用方据此在写入之前终止。
     */
    private fun prepareChain(
        sourceType: String,
        runId: String,
        cleanupFailures: JSONArray,
    ): PreparedChain {
        val counterKey =
            (if (sourceType == "rule") COUNTER_RULE_PREFIX else COUNTER_JS_PREFIX) + runId
        val fixture = if (sourceType == "rule") "$FIXTURE_RULE_PREFIX-$runId" else "$FIXTURE_JS_PREFIX-$runId"
        val ua = if (sourceType == "rule") UA_RULE else UA_JS
        val hostSuffix = if (sourceType == "rule") 1 else 2
        val candidates = listOf(hostForRun(runId, hostSuffix))
        probeCheck(NetworkUtils.getSubDomain("http://${candidates.single()}").contains(runId)) {
            "$sourceType Cookie域未包含完整runId，停止且不写入"
        }
        val cookieName = if (sourceType == "rule") "${COOKIE_NAME_RULE}_$runId" else "${COOKIE_NAME_JS}_$runId"
        val cookieValue = if (sourceType == "rule") "${COOKIE_VALUE_RULE}_$runId" else "${COOKIE_VALUE_JS}_$runId"
        val bookName = if (sourceType == "rule") "W57规则书-$runId" else "W57 JS书-$runId"
        val bookAuthor = if (sourceType == "rule") "W57规则作者-$runId" else "W57 JS作者-$runId"
        // 预检与写入共用这一对键：书名/作者都必须带本次运行唯一标识，保证
        // 不会与设备上既有书库记录同名同作者。
        probeCheck(bookName.contains(runId) && bookAuthor.contains(runId)) {
            "$sourceType 夹具书名/作者缺少本次运行唯一标识"
        }
        if (appDb.bookDao.getBook(bookName, bookAuthor) != null) {
            throw ProbeFailure("$sourceType 同名同作者书籍已存在，停止且不改动既有记录")
        }
        // 资源获取与全部只读检查都在本函数内；此时尚未写入任何应用数据。
        val opened = openServerOnCleanHost(
            candidates = candidates,
            kind = sourceType,
            runId = runId,
            fixture = fixture,
            fixtureUa = ua,
            cookieName = cookieName,
            cookieValue = cookieValue,
            bookName = bookName,
            bookAuthor = bookAuthor,
            cleanupFailures = cleanupFailures,
        )
        val server = opened.first
        try {
            // 排序序号取当前最大值之后的两个不同值，避免与设备上已有书源排序
            // 重复，从而触发应用在启动时重排全部书源的 customOrder。
            val fixtureOrder = appDb.bookSourceDao.maxOrder + 1 +
                (if (sourceType == "rule") 0 else 1)
            val source = if (sourceType == "rule") {
                ruleSource(server.baseUrl, runId, headerRule(counterKey, ua, fixture), fixtureOrder)
            } else {
                jsSource(server.baseUrl, runId, headerRule(counterKey, ua, fixture), fixtureOrder)
            }
            probeCheck(source.getKey().contains(runId)) {
                "$sourceType 登录头键未包含完整runId，停止且不写入"
            }
            probeCheck(NetworkUtils.getSubDomain(server.baseUrl).contains(runId)) {
                "$sourceType 实际Cookie域未包含完整runId，停止且不写入"
            }
            probeCheck(source.requiredPacks.isNullOrEmpty()) { "探针书源不得声明扩展包依赖" }
            probeCheck(source.bookSourceName.contains(runId)) {
                "$sourceType 书源名缺少本次运行唯一标识"
            }
            // 所有冲突与占用检查（书源、书库记录、缓存键、Cookie 域、登录头键）
            // 必须在任何写入之前全部完成并通过；任一键或域上已有既存数据即
            // 在写入之前停止，绝不覆盖或删除既有数据。
            assertProbeTargetsFree(
                sourceType = sourceType,
                host = server.host,
                source = source,
                counterKey = counterKey,
                bookName = bookName,
                bookAuthor = bookAuthor,
            )
            return PreparedChain(
                sourceType = sourceType,
                counterKey = counterKey,
                fixture = fixture,
                ua = ua,
                cookieName = cookieName,
                cookieValue = cookieValue,
                bookName = bookName,
                bookAuthor = bookAuthor,
                hostCandidate = opened.second,
                server = server,
                source = source,
            )
        } catch (error: Throwable) {
            // 预检失败：本阶段启动的 mock 服务在这里停止；此前的检查全部
            // 只读，尚未写入任何应用数据。
            recordStopFailure(server, "预检失败后停止mock服务(${server.host})", cleanupFailures)
            throw error
        }
    }

    private suspend fun recordPreparedChain(
        plan: PreparedChain,
        runId: String,
        chains: JSONArray,
        chainFailures: JSONArray,
        cleanupFailures: JSONArray,
        fixtureViolations: JSONArray,
    ) {
        val sourceType = plan.sourceType
        val counterKey = plan.counterKey
        val fixture = plan.fixture
        val ua = plan.ua
        val cookieName = plan.cookieName
        val cookieValue = plan.cookieValue
        val bookName = plan.bookName
        val bookAuthor = plan.bookAuthor
        val server = plan.server
        val source = plan.source
        val sourceBase = server.baseUrl
        var book: Book? = null
        var sourceInserted = false
        // 插入事务内立即回读的行快照：清理时必须当前整行仍等于该快照才删。
        var insertedSourceRow: BookSource? = null
        var loginHeaderAttempted = false
        var insertedLoginHeaderRow: Cache? = null
        var insertedLoginHeaderMemory: Any? = null
        var sessionCookieSnapshot: Any? = null
        var sessionCookieSnapshotCaptured = false
        var bookInserted = false
        var insertedBookRow: Book? = null
        var chaptersInserted = false
        var insertedChapterRow: BookChapter? = null
        var completed = false
        var chainJson: JSONObject? = null
        var allRequests: List<Seen>? = null
        // 计数写入是否已开始、最近一次读回的本次写入值：冲突或占用检查发现
        // 既存数据而中止时不得触碰该键；自检失败时只删除自检刚写入的值。
        var counterWriteStarted = false
        var counterWrittenValue: Int? = null
        var counterStateForCleanup: CounterState? = null
        // 自检清零失败、自检写入前发现既存记录或内存写入锁不可用时置位：
        // 此时不会再有安全删除，finally 不重复处理同一冲突。
        var selfCheckResetFailed = false
        var counterSelfCheckDbSnapshot: Cache? = null
        // 逐跳记录放在 try 外：finally 需要按最后一跳的计数终值核对清理。
        val hops = JSONArray()
        // 链路失败记录的数据类别：只写固定代码，不写异常消息里的夹具内容。
        var failureItem = ITEM_CHAIN
        try {
            failureItem = ITEM_SELF_CHECK_COUNTER
            // 夹具自检：头规则 JS 必须真的执行并返回夹具头；计一次后立即
            // 清零，不进入逐跳计数。失败消息只写字段名与原因，不写头值。
            // 本次写入值取自定义头规则自己返回的 X-W57-Header-Eval，而不是
            // 缓存回读值：回读值可能已被其他写入覆盖，不能作为删除依据。
            //
            // 自检写入前重新核对两层仍无记录：两条链的预检全部通过后才进入
            // 写入，且 JS 链自检要等规则链结束，这期间可能出现同键记录
            // （包括 DB 值为 null 的行）。头规则 cache.put 会替换该记录，
            // 随后的按值清零又把它删掉；跳前核对发生在自检之后，来不及报告
            // 这次冲突。发现既存记录时停止：不启动自检写入，也不做任何清零。
            //
            // 双锁：产品头规则 cache.get/cache.put 是 CacheManager 的
            // @Synchronized；而 CacheManager.putMemory、WebCacheManager.putMemory
            // 与 CookieStore.saveCookie 只持有 memoryLruCache 的内部锁，可写
            // 任意键且不经过监视器。因此“复查—求值写入—内存清零”必须同时
            // 持有 CacheManager 监视器与 LruCache 锁；反射取不到 LruCache 锁
            // 时不启动自检写入与清理。锁序：监视器 → LruCache → DB，DB 事务
            // 内不获取监视器或内存锁。
            var probeHeaders: Map<String, String>? = null
            val selfCheckResetFailures = ArrayList<FailureRecord>()
            val memoryLock = cacheMemoryWriteLock()
            if (memoryLock == null) {
                selfCheckResetFailures.add(
                    FailureRecord(
                        ITEM_SELF_CHECK_COUNTER,
                        REASON_LOCK_UNAVAILABLE,
                        "无法取得缓存内存写入锁，未启动自检写入与清理($counterKey)",
                    )
                )
            } else {
                synchronized(CacheManager) {
                    synchronized(memoryLock) {
                        val existingDbRow = appDb.cacheDao.get(counterKey)
                        val existingMemory = CacheManager.getFromMemory(counterKey)
                        if (existingDbRow != null || existingMemory != null) {
                            selfCheckResetFailures.add(
                                FailureRecord(
                                    ITEM_SELF_CHECK_COUNTER,
                                    REASON_PRE_EXISTING_RECORD,
                                    "计数键在自检写入前已出现既存记录" +
                                        "（DB=${existingDbRow != null}，" +
                                        "内存=${existingMemory != null}），未启动自检写入与清理($counterKey)",
                                )
                            )
                        } else {
                            counterWriteStarted = true
                            appDb.runInTransaction {
                                probeHeaders = source.getHeaderMap()
                                counterWrittenValue =
                                    probeHeaders?.get("X-W57-Header-Eval")?.toIntOrNull()
                                // 与头规则实际写入处于同一 Room 事务中捕获完整 Cache 行，
                                // 包含 deadline；清理不得使用事务外后取的归属快照。
                                counterSelfCheckDbSnapshot = appDb.cacheDao.get(counterKey)?.copy()
                            }
                            resetCounterMemoryLocked(counterKey, counterWrittenValue)?.let {
                                selfCheckResetFailures.add(it)
                            }
                        }
                    }
                    if (counterWriteStarted) {
                        // DB 层在监视器内单独清零；此时已释放内存锁，事务内
                        // 不等待任何缓存锁。
                        resetCounterDbLocked(
                            counterKey,
                            counterSelfCheckDbSnapshot,
                            counterWrittenValue,
                        )?.let { selfCheckResetFailures.add(it) }
                    }
                }
            }
            selfCheckResetFailures.forEach { cleanupFailures.putFailure(it) }
            if (selfCheckResetFailures.isNotEmpty()) {
                selfCheckResetFailed = true
            }
            val selfCheckResetFailure = selfCheckResetFailures
                .joinToString("；") { it.detail }
                .ifEmpty { null }
            val headers = probeHeaders
                ?: throw ProbeFailure(
                    selfCheckResetFailure ?: "$sourceType 头规则求值未返回头映射"
                )
            probeCheck(headers["X-W57-Fixture"] == fixture) {
                "$sourceType 头规则 JS 未生成夹具头（字段 X-W57-Fixture）"
            }
            probeCheck(headers["User-Agent"] == ua) {
                "$sourceType 头规则 JS 未生成夹具 UA（字段 User-Agent）"
            }
            // 清零点只删当前值等于自检写入值的层；值被其他写入改变时保留
            // 并记入 cleanupFailures，同时停止本链，避免后续头规则求值再
            // 覆盖该键上出现的其他写入。
            probeCheck(!selfCheckResetFailed) {
                "$sourceType 计数键自检清理未通过，停止以避免覆盖其他写入"
            }
            // 自检计数已清零，此后清理的“本次写入值”以最后一跳求值计数为准。
            counterWrittenValue = null
            failureItem = ITEM_SOURCE
            // 预查与 REPLACE 插入放在同一事务：若该 URL 的书源在预查后出现，
            // 冲突即停止，绝不覆盖；成功后才认为本次书源已创建。
            var sourceConflict = false
            appDb.runInTransaction {
                if (appDb.bookSourceDao.getBookSource(source.bookSourceUrl) != null) {
                    sourceConflict = true
                } else {
                    appDb.bookSourceDao.insertSources(source)
                    // 同一事务内回读本次写入的整行快照，清理时逐字段比对。
                    insertedSourceRow = appDb.bookSourceDao.getBookSource(source.bookSourceUrl)
                }
            }
            if (sourceConflict) {
                throw ProbeFailure("$sourceType 书源 URL 已存在，停止且不改动既有书源")
            }
            sourceInserted = true
            failureItem = ITEM_LOGIN_HEADER
            // 登录头写入放在全部冲突与占用检查以及书源插入之后：检查未通过
            // 或书源冲突时尚未写入任何登录头。占用检查（DB 行与内存）与
            // 写入放在同一事务，内存部分在同一 CacheManager 监视器内完成；
            // 检查发现既存值即停止且不写，写入后再核对本次夹具值确实是
            // 当前值。记录“曾尝试写入”仍保留：基准 putLoginHeader 先写 DB
            // 再写内存，中途抛错时库里可能已有夹具行；finally 必须直查
            // DB/内存决定是否清理，不能用 getLoginHeader() 回读（它会再次
            // 执行可能失败的内存写入，把真实 DB 状态掩盖掉）。
            // 锁顺序：CacheManager 监视器 → 内存 LruCache 锁 → Room 写事务。
            // 产品 CacheManager.put 为 @Synchronized，但 CacheManager.putMemory、
            // WebCacheManager.putMemory 等直写路径只持有 memoryLruCache 内部锁、
            // 不经过监视器且可写任意键；若查空与写入之间不持续持有该锁，直写
            // 可在两者之间插入同键新值，随后被 putLoginHeader 的
            // CacheManager.put 替换。取不到 LruCache 锁时停止，不写登录头。
            // 事务内不获取 CacheManager 监视器（先取监视器、再开事务）。
            val loginHeaderKey = "loginHeader_${source.getKey()}"
            var loginHeaderConflict = false
            val loginHeaderMemoryLock = cacheMemoryWriteLock()
            if (loginHeaderMemoryLock == null) {
                throw ProbeFailure(
                    "$sourceType 无法取得缓存内存写入锁，未写入登录头，停止"
                )
            }
            synchronized(CacheManager) {
                synchronized(loginHeaderMemoryLock) {
                    appDb.runInTransaction {
                        if (appDb.cacheDao.get(loginHeaderKey) != null ||
                            CacheManager.getFromMemory(loginHeaderKey) != null
                        ) {
                            loginHeaderConflict = true
                        } else {
                            loginHeaderAttempted = true
                            source.putLoginHeader(loginHeaderFixture(runId))
                            insertedLoginHeaderRow = appDb.cacheDao.get(loginHeaderKey)?.copy()
                            insertedLoginHeaderMemory = CacheManager.getFromMemory(loginHeaderKey)
                        }
                    }
                }
            }
            if (loginHeaderConflict) {
                throw ProbeFailure("$sourceType 登录头键在写入前已有既存数据，停止且不改动既有数据")
            }
            probeCheck(insertedLoginHeaderRow?.value == loginHeaderFixture(runId)) {
                "$sourceType 登录头DB写入后与本次夹具值不一致，停止"
            }
            probeCheck(insertedLoginHeaderMemory == loginHeaderFixture(runId)) {
                "$sourceType 登录头内存写入后与本次夹具值不一致，停止"
            }

            val chain = JSONObject()
                .put("sourceType", sourceType)
                .put("sourceName", source.bookSourceName)
                .put("bookName", bookName)
                .put("bookAuthor", bookAuthor)
                .put("fixtureHeader", fixture)
                .put("headerRuleCounterKey", counterKey)
                .put("serverHost", server.host)
                .put("hostCandidate", plan.hostCandidate)
                .put("hops", hops)
            chainJson = chain
            chains.put(chain)
            failureItem = ITEM_SEARCH

            // 逐跳已知写入值：自检清零后计数键应为无记录状态（按 0 计）。
            // runHop 在每跳请求之前核对当前计数仍等于该值，不一致立即停止。
            val counterState = CounterState(0)
            counterStateForCleanup = counterState
            val search = runHop(
                server, hops, "search", counterKey, counterState, fixtureViolations,
            ) {
                WebBook.searchBookAwait(source, "fixture")
            }
            if (server.fixtureCookieSent) {
                val sessionDomain = NetworkUtils.getSubDomain(server.baseUrl)
                val sessionKey = "${sessionDomain}_session_cookie"
                val sessionLock = cacheMemoryWriteLock()
                if (sessionLock == null) {
                    cleanupFailures.putFailure(
                        ITEM_SESSION_COOKIE,
                        REASON_LOCK_UNAVAILABLE,
                        "无法取得Cookie会话内存写入锁，未确认本次会话写入(${server.host})",
                    )
                } else {
                    synchronized(sessionLock) {
                        val current = CacheManager.getFromMemory(sessionKey)
                        if (current is String && current == "$cookieName=$cookieValue") {
                            sessionCookieSnapshot = current
                            sessionCookieSnapshotCaptured = true
                        } else {
                            cleanupFailures.putFailure(
                                ITEM_SESSION_COOKIE,
                                REASON_RECORD_MISMATCH,
                                "Cookie会话写入值与本次夹具不符，保留且未确认归属(${server.host})",
                            )
                        }
                    }
                }
            }
            probeCheck(search.size == 1) { "$sourceType 搜索夹具应返回 1 条" }
            val searchBook = search.single()
            probeCheck(searchBook.name == bookName) {
                "$sourceType/search 返回书名不符：预期 $bookName，实际 ${searchBook.name}"
            }
            probeCheck(searchBook.author == bookAuthor) {
                "$sourceType/search 返回作者不符：预期 $bookAuthor，实际 ${searchBook.author}"
            }
            val expectedBookUrl = "$sourceBase/w57/$sourceType/book/1"
            probeCheck(searchBook.bookUrl == expectedBookUrl) {
                "$sourceType/search 返回书籍 URL 不符：预期 $expectedBookUrl，实际 ${searchBook.bookUrl}"
            }
            val searched = searchBook.toBook()
            book = searched
            failureItem = ITEM_BOOK_INFO

            val bookInfo = runHop(
                server, hops, "bookInfo", counterKey, counterState, fixtureViolations,
            ) {
                WebBook.getBookInfoAwait(source, searched)
            }
            probeCheck(bookInfo.name == bookName) {
                "$sourceType/bookInfo 返回书名不符：预期 $bookName，实际 ${bookInfo.name}"
            }
            probeCheck(bookInfo.author == bookAuthor) {
                "$sourceType/bookInfo 返回作者不符：预期 $bookAuthor，实际 ${bookInfo.author}"
            }
            val expectedTocUrl = "$sourceBase/w57/$sourceType/toc/1"
            probeCheck(bookInfo.tocUrl == expectedTocUrl) {
                "$sourceType/bookInfo 返回目录 URL 不符：预期 $expectedTocUrl，实际 ${bookInfo.tocUrl}"
            }
            failureItem = ITEM_TOC

            val chapters = runHop(
                server, hops, "toc", counterKey, counterState, fixtureViolations,
            ) {
                WebBook.getChapterListAwait(source, searched).getOrThrow()
            }
            probeCheck(chapters.size >= 2) { "$sourceType 目录夹具至少两章" }
            val expectedTitles = expectedTocTitles(sourceType)
            probeCheck(chapters.map { it.title } == expectedTitles) {
                "$sourceType/toc 章节标题不符：预期 $expectedTitles，实际 ${chapters.map { it.title }}"
            }
            val expectedChapterUrls = expectedTocChapterUrls(sourceBase, sourceType)
            val actualChapterUrls = chapters.map { it.getAbsoluteURL() }
            probeCheck(actualChapterUrls == expectedChapterUrls) {
                "$sourceType/toc 章节 URL 不符：预期 $expectedChapterUrls，实际 $actualChapterUrls"
            }
            val chapter = chapters.first()
            failureItem = ITEM_CONTENT

            val content = runHop(
                server, hops, "content", counterKey, counterState, fixtureViolations,
            ) {
                WebBook.getContentAwait(
                    source,
                    searched,
                    chapter,
                    chapters.getOrNull(1)?.getAbsoluteURL(),
                    needSave = false,
                )
            }
            val expectedContentText = expectedContent(sourceType)
            probeCheck(content == expectedContentText) {
                "$sourceType/content 返回内容不符：预期 «$expectedContentText»，实际 «$content»"
            }

            // 段评统计走 ReviewController 的真实入口：规则源经 AnalyzeUrl，
            // JS 源经书源 JS 的 java.ajax；两者都会执行书源 header 规则。
            // ReviewController 以 DB 章节的 url 作为相对规则的 baseUrl，规则源
            // 目录里的 href 可能是相对路径；这里给 DB 夹具放一份绝对 URL 副本，
            // 不改动书源解析本身（正文/目录链路仍用原章节对象）。
            failureItem = ITEM_CHAPTER
            val reviewChapter = chapter.copy(url = chapter.getAbsoluteURL())
            probeCheck(reviewChapter.bookUrl == searched.bookUrl) {
                "$sourceType 章节父书归属核对失败，未写入章节"
            }
            failureItem = ITEM_BOOK
            // 实际写入键必须与预检键来自同一处定义：books 的唯一键是
            // (name, author)，BookDao.insert 是 REPLACE 写入。解析结果先逐字
            // 核对等于夹具定义（均带本次 runId），再按该实际键确认库中不
            // 存在同键记录；写入改用遇冲突不写的 insertIgnore，任何冲突都
            // 停止且不改动既有记录，绝不覆盖。
            probeCheck(searched.name == bookName) {
                "$sourceType 搜索解析书名与预检键不一致（预期本次 runId 夹具书名）"
            }
            probeCheck(searched.author == bookAuthor) {
                "$sourceType 搜索解析作者与预检键不一致（预期本次 runId 夹具作者）"
            }
            probeCheck(searched.name.contains(runId) && searched.author.contains(runId)) {
                "$sourceType 实际写入书名/作者缺少本次运行唯一标识"
            }
            if (appDb.bookDao.getBook(searched.name, searched.author) != null) {
                throw ProbeFailure("$sourceType 同书名同作者书籍已存在，停止且不改动既有记录")
            }
            // 只删除能确认由本次创建的记录：插入前再次确认不存在同 URL
            // 书籍/章节，存在即停止，不覆盖。
            if (appDb.bookDao.getBook(searched.bookUrl) != null) {
                throw ProbeFailure("$sourceType 同 URL 书籍已存在，停止且不改动既有记录")
            }
            if (appDb.bookChapterDao.getChapterCount(searched.bookUrl) > 0) {
                throw ProbeFailure("$sourceType 同 URL 章节已存在，停止且不改动既有记录")
            }
            var insertedRowId = -1L
            appDb.runInTransaction {
                insertedRowId = appDb.bookDao.insertIgnore(searched)
                if (insertedRowId >= 0) {
                    // 同一事务内回读本次写入的整行快照，清理时逐字段比对。
                    insertedBookRow = appDb.bookDao.getBook(searched.bookUrl)
                }
            }
            probeCheck(insertedRowId >= 0) {
                "$sourceType 书籍写入遭遇同键冲突（BookDao.insertIgnore 返回 " +
                    "$insertedRowId），停止且不改动既有记录"
            }
            bookInserted = true
            // 章节预查与 REPLACE 插入放在同一事务，并在同一事务内复核父书
            // 仍是本次插入的身份；任一项冲突即停止，绝不覆盖或挂到他人书下。
            var chapterConflict: String? = null
            appDb.runInTransaction {
                val storedBook = appDb.bookDao.getBook(searched.bookUrl)
                if (storedBook == null || storedBook.name != searched.name ||
                    storedBook.author != searched.author ||
                    storedBook.origin != searched.origin
                ) {
                    chapterConflict = "父书归属在写入章节前发生变化"
                    return@runInTransaction
                }
                if (appDb.bookChapterDao.getChapterCount(searched.bookUrl) > 0) {
                    chapterConflict = "同 URL 章节已存在"
                    return@runInTransaction
                }
                appDb.bookChapterDao.insert(reviewChapter)
                // 同一事务内回读本次写入的整行快照，清理时逐字段比对。
                insertedChapterRow =
                    appDb.bookChapterDao.getChapterList(searched.bookUrl).singleOrNull()
            }
            chapterConflict?.let {
                throw ProbeFailure("$sourceType $it，停止且不改动既有记录")
            }
            chaptersInserted = true
            failureItem = ITEM_REVIEW
            val reviewResult = runHop(
                server, hops, "reviewSummary", counterKey, counterState, fixtureViolations,
            ) {
                ReviewController.getSummary(
                    mapOf(
                        "url" to listOf(searched.bookUrl),
                        "index" to listOf(reviewChapter.index.toString()),
                    )
                )
            }
            val reviewHop = hops.getJSONObject(hops.length() - 1)
            reviewHop.put("reviewSuccess", reviewResult.isSuccess)
            // HTTP 2xx 之后 ReviewController 仍可能在解析阶段抛错并返回
            // 失败业务对象，因此段评成功本身也要硬断言，不能只记录标记。
            probeCheck(reviewResult.isSuccess) {
                "$sourceType/reviewSummary 段评业务结果为失败（预期 isSuccess=true，实际 false）"
            }
            // 200 且业务成功也可能是空统计：段评解析在内容为空时同样返回
            // 成功对象，所以必须核对返回的段评统计与夹具逐字段一致。
            val summary = reviewResult.data as? ReviewRuleParser.SummaryResult
                ?: throw ProbeFailure(
                    "$sourceType/reviewSummary 段评返回类型不符：预期 SummaryResult，实际 " +
                        (reviewResult.data?.javaClass?.simpleName ?: "null")
                )
            val expectedReviewCounts = mapOf(1 to 2)
            val expectedReviewKeys = mapOf(1 to "1")
            probeCheck(summary.counts == expectedReviewCounts) {
                "$sourceType/reviewSummary 段评数量不符：" +
                    "预期 $expectedReviewCounts，实际 ${summary.counts}"
            }
            probeCheck(summary.keys == expectedReviewKeys) {
                "$sourceType/reviewSummary 段评数据字段不符：" +
                    "预期 $expectedReviewKeys，实际 ${summary.keys}"
            }
            probeCheck(reviewHop.getJSONArray("requests").length() > 0) {
                "$sourceType 评论跳未发出请求"
            }
            probeCheck(reviewHop.getInt("headerRuleEvaluations") > 0) {
                "$sourceType 评论跳头规则未求值"
            }
            completed = true
        } catch (error: Throwable) {
            // 主流程失败：只记录固定代码，不把异常消息里的 URL、书名等内容写进报告。
            chainFailures.putFailure(
                failureItem,
                fixedReasonFor(error, REASON_CHECK_FAILED),
                "链路执行失败: ${error.javaClass.simpleName}",
            )
            throw error
        } finally {
            // 逐项尝试清理；只清理本次确认创建的资源。任何一项失败都记入
            // cleanupFailures，随后由调用方报错，绝不把清理失败当作 completed。
            cleanupBookAndChapters(
                book = book,
                bookInserted = bookInserted,
                insertedBookRow = insertedBookRow,
                insertedChapterRow = insertedChapterRow,
                chaptersInserted = chaptersInserted,
                cleanupFailures = cleanupFailures,
            )
            if (sourceInserted) {
                val failureRecords = ArrayList<FailureRecord>()
                try {
                    // 同一事务内回读当前整行，与插入时快照逐字段比对；
                    // 只有当前值仍等于本次写入值才按主键删除。不匹配时
                    // 只记字段名与原因，不写外部行里的任何原值。
                    appDb.runInTransaction {
                        val stored = appDb.bookSourceDao.getBookSource(source.bookSourceUrl)
                        if (stored == null) {
                            failureRecords.add(
                                FailureRecord(
                                    ITEM_SOURCE,
                                    REASON_MISSING,
                                    "已确认插入的书源当前缺失，无法确认清理归属(${source.bookSourceUrl})",
                                )
                            )
                            return@runInTransaction
                        }
                        val snapshot = insertedSourceRow
                        if (snapshot == null) {
                            failureRecords.add(
                                FailureRecord(
                                    ITEM_SOURCE,
                                    REASON_SNAPSHOT_MISSING,
                                    "无法确认本次书源归属，未删除(${source.bookSourceUrl})：" +
                                        "缺少本次写入快照",
                                )
                            )
                            return@runInTransaction
                        }
                        // 应用启动时 SourceHelp.adjustSortNumber() 会在排序序号重复时
                        // 对所有书源重新编号；customOrder 由应用统一调整，不纳入本次写入
                        // 归属比对，其余字段仍逐字段比对。
                        val diff = differingFields(
                            stored.copy(customOrder = 0),
                            snapshot.copy(customOrder = 0),
                        )
                        if (diff.isNotEmpty()) {
                            failureRecords.add(
                                FailureRecord(
                                    ITEM_SOURCE,
                                    REASON_RECORD_MISMATCH,
                                    "书源当前值与本次写入不一致，未删除(${source.bookSourceUrl})：" +
                                        "字段 ${diff.joinToString()}",
                                    diff,
                                )
                            )
                            return@runInTransaction
                        }
                        appDb.bookSourceDao.delete(stored)
                        if (appDb.bookSourceDao.getBookSource(source.bookSourceUrl) != null) {
                            failureRecords.add(
                                FailureRecord(
                                    ITEM_SOURCE,
                                    REASON_REMAINS_AFTER_DELETE,
                                    "本次书源删除后仍可读到目标记录(${source.bookSourceUrl})",
                                )
                            )
                        }
                    }
                    failureRecords.forEach { cleanupFailures.putFailure(it) }
                } catch (error: Throwable) {
                    cleanupFailures.putFailure(
                        ITEM_SOURCE,
                        REASON_DELETE_FAILED,
                        cleanupLabel("删除本次书源(${source.bookSourceUrl})", error),
                    )
                }
            }
            if (loginHeaderAttempted) {
                cleanupFixtureLoginHeader(
                    key = "loginHeader_${source.getKey()}",
                    fixtureValue = loginHeaderFixture(runId),
                    expectedDbRecord = insertedLoginHeaderRow,
                    expectedMemoryRecord = insertedLoginHeaderMemory,
                    cleanupFailures = cleanupFailures,
                )
            }
            // 删除前逐层读回比对：只删当前值等于本次写入夹具 Cookie 的域。
            cleanupFixtureCookie(
                host = server.host,
                baseUrl = server.baseUrl,
                expectedCookie = "$cookieName=$cookieValue",
                fixtureCookieSent = server.fixtureCookieSent,
                expectedSessionSnapshot = sessionCookieSnapshot,
                sessionSnapshotCaptured = sessionCookieSnapshotCaptured,
                cleanupFailures = cleanupFailures,
            )
            recordStopFailure(server, "停止mock服务(${server.host})", cleanupFailures)
            // 停服后再取服务端全量记录，才能覆盖两跳快照之间以及末跳
            // 快照之后到达的请求；随后与五跳拼接结果逐条对账。
            allRequests = server.requestsSince(0)
            // 自检写入前冲突、内存写入锁不可用或自检清零失败时已记录精确
            // 原因，且不会再安全删除任何一层；这里不重复处理，避免同一
            // 冲突记两条。
            if (counterWriteStarted && !selfCheckResetFailed) {
                cleanupCounterKey(
                    counterKey = counterKey,
                    // 本次写入的计数终值取自定义头规则实际发出的最后一次
                    // 求值计数（服务端逐请求记录的 X-W57-Header-Eval），
                    // 而不是缓存回读值；没有任何请求时用自检返回的写入值。
                    expectedValue = lastObservedCounterValue(hops) ?: counterWrittenValue,
                    expectedDbSnapshot = counterStateForCleanup?.dbSnapshot,
                    expectedMemorySnapshot = counterStateForCleanup?.memorySnapshot,
                    snapshotCaptured = counterStateForCleanup?.snapshotCaptured == true,
                    cleanupFailures = cleanupFailures,
                )
            }
        }
        if (completed) {
            try {
                val chain = chainJson
                    ?: throw ProbeFailure("$sourceType 缺少链路报告，无法完成服务端全量请求对账")
                val requests = allRequests
                    ?: throw ProbeFailure("$sourceType 缺少服务端全量请求记录，无法完成对账")
                reconcileAllRequests(sourceType, chain.getJSONArray("hops"), requests)
            } catch (error: Throwable) {
                chainFailures.putFailure(
                    ITEM_REQUEST_RECONCILE,
                    fixedReasonFor(error, REASON_CHECK_FAILED),
                    "服务端全量请求对账失败: ${error.javaClass.simpleName}",
                )
                throw error
            }
        }
    }

    /**
     * 逐字段比较两个实体（Gson 树，属性名即字段名），返回不一致的属性名。
     * 只用于决定是否删除与记录字段名，不输出任何字段原值。
     */
    private fun differingFields(actual: Any, expected: Any): List<String> {
        val actualObject = GSON.toJsonTree(actual).asJsonObject
        val expectedObject = GSON.toJsonTree(expected).asJsonObject
        return (actualObject.keySet() + expectedObject.keySet())
            .filter { actualObject.get(it) != expectedObject.get(it) }
            .sorted()
    }

    /**
     * 在同一事务内把当前书籍/章节整行与插入时回读的快照逐字段比对，
     * 只有当前值仍等于本次写入值时才删除：
     * - 章节快照缺失、数量不为 1 或任一字段不符时保留父书及其章节；
     * - 父书快照缺失或任一字段不符时也保留父书及其章节；
     * - 只有本次章节已确认并从父书删除后，才在同一事务内删除父书。
     * 失败信息只记字段名与原因，不写外部行里的原值。
     * BookChapter 的 FK 是 ON DELETE CASCADE，先核验再删父书可避免把
     * 非本次章节随父书级联删除。
     */
    private fun cleanupBookAndChapters(
        book: Book?,
        bookInserted: Boolean,
        insertedBookRow: Book?,
        insertedChapterRow: BookChapter?,
        chaptersInserted: Boolean,
        cleanupFailures: JSONArray,
    ) {
        if (!bookInserted && !chaptersInserted) return
        val item = book
        if (item == null) {
            cleanupFailures.putFailure(
                ITEM_BOOK_AND_CHAPTER,
                REASON_MISSING,
                "无法确认本次书籍/章节归属：缺少本次书籍对象",
            )
            return
        }
        val failureRecords = ArrayList<FailureRecord>()
        try {
            appDb.runInTransaction {
                val storedBook = appDb.bookDao.getBook(item.bookUrl)
                var bookToDelete: Book? = null
                if (bookInserted) {
                    val snapshot = insertedBookRow
                    if (storedBook == null || snapshot == null) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_BOOK,
                                if (storedBook == null) REASON_MISSING else REASON_SNAPSHOT_MISSING,
                                "无法确认本次书籍归属，未删除父书及其章节(${item.bookUrl})：" +
                                    "回读为空或缺少本次写入快照",
                            )
                        )
                        return@runInTransaction
                    }
                    val diff = differingFields(storedBook, snapshot)
                    if (diff.isNotEmpty()) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_BOOK,
                                REASON_RECORD_MISMATCH,
                                "书籍当前值与本次写入不一致，未删除父书及其章节" +
                                    "(${item.bookUrl})：字段 ${diff.joinToString()}",
                                diff,
                            )
                        )
                        return@runInTransaction
                    }
                    bookToDelete = storedBook
                }
                if (chaptersInserted) {
                    val snapshot = insertedChapterRow
                    val storedChapters = appDb.bookChapterDao.getChapterList(item.bookUrl)
                    val stored = storedChapters.singleOrNull()
                    if (snapshot == null || stored == null) {
                        val reason = when {
                            snapshot == null -> REASON_SNAPSHOT_MISSING
                            storedChapters.isEmpty() -> REASON_MISSING
                            else -> REASON_COUNT_MISMATCH
                        }
                        failureRecords.add(
                            FailureRecord(
                                ITEM_CHAPTER,
                                reason,
                                "无法确认本次章节归属，未删除父书及其章节" +
                                    "(${item.bookUrl})：实际章节数=${storedChapters.size}，预期=1",
                            )
                        )
                        return@runInTransaction
                    }
                    val diff = differingFields(stored, snapshot)
                    if (diff.isNotEmpty()) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_CHAPTER,
                                REASON_RECORD_MISMATCH,
                                "章节当前值与本次写入不一致，未删除父书及其章节" +
                                    "(${item.bookUrl})：字段 ${diff.joinToString()}",
                                diff,
                            )
                        )
                        return@runInTransaction
                    }
                    appDb.bookChapterDao.delByBook(item.bookUrl)
                    if (appDb.bookChapterDao.getChapterList(item.bookUrl).isNotEmpty()) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_CHAPTER,
                                REASON_REMAINS_AFTER_DELETE,
                                "本次章节删除后仍可读到目标记录(${item.bookUrl})",
                            )
                        )
                        return@runInTransaction
                    }
                } else if (bookInserted) {
                    val storedChapters = appDb.bookChapterDao.getChapterList(item.bookUrl)
                    if (storedChapters.isNotEmpty()) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_CHAPTER,
                                REASON_COUNT_MISMATCH,
                                "检测到非本次章节，保留父书及其章节(${item.bookUrl})：" +
                                    "实际章节数=${storedChapters.size}，预期=0",
                            )
                        )
                        return@runInTransaction
                    }
                }
                if (bookToDelete != null) {
                    appDb.bookDao.deleteRows(bookToDelete)
                    val remainingBook = appDb.bookDao.getBook(item.bookUrl)
                    val remainingChapters = appDb.bookChapterDao.getChapterList(item.bookUrl)
                    if (remainingBook != null) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_BOOK,
                                REASON_REMAINS_AFTER_DELETE,
                                "本次书籍删除后仍可读到目标记录(${item.bookUrl})",
                            )
                        )
                    }
                    if (remainingChapters.isNotEmpty()) {
                        failureRecords.add(
                            FailureRecord(
                                ITEM_CHAPTER,
                                REASON_REMAINS_AFTER_DELETE,
                                "本次章节删除后仍可读到目标记录(${item.bookUrl})",
                            )
                        )
                    }
                } else if (chaptersInserted &&
                    appDb.bookChapterDao.getChapterList(item.bookUrl).isNotEmpty()
                ) {
                    failureRecords.add(
                        FailureRecord(
                            ITEM_CHAPTER,
                            REASON_REMAINS_AFTER_DELETE,
                            "本次章节删除后仍可读到目标记录(${item.bookUrl})",
                        )
                    )
                }
            }
            failureRecords.forEach { cleanupFailures.putFailure(it) }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_BOOK_AND_CHAPTER,
                REASON_DELETE_FAILED,
                cleanupLabel("删除本次书籍/章节(${item.bookUrl})", error),
            )
        }
    }

    private data class ExpectedRequest(
        val hop: String,
        val indexInHop: Int,
        val seq: Int,
        val path: String,
        val httpStatus: Int?,
    )

    /**
     * 停服后把服务端全量请求与五跳拼接结果逐条对账。每跳快照只覆盖
     * “本跳起点请求数到本跳结束”，两跳之间或末跳之后到达的重复请求不会
     * 进入任何快照；这里用停服后的全量记录补上该缺口，并核对序号连续。
     * 失败信息只写跳名、请求序号、路径与状态码，不写任何原始请求头。
     */
    private fun reconcileAllRequests(
        sourceType: String,
        hops: JSONArray,
        allRequests: List<Seen>,
    ) {
        val expected = ArrayList<ExpectedRequest>()
        for (hopIndex in 0 until hops.length()) {
            val hop = hops.getJSONObject(hopIndex)
            val hopName = hop.getString("hop")
            val requests = hop.getJSONArray("requests")
            for (requestIndex in 0 until requests.length()) {
                val request = requests.getJSONObject(requestIndex)
                expected.add(
                    ExpectedRequest(
                        hop = hopName,
                        indexInHop = requestIndex + 1,
                        seq = request.getInt("seq"),
                        path = request.getString("path"),
                        httpStatus = if (request.isNull("httpStatus")) {
                            null
                        } else {
                            request.getInt("httpStatus")
                        },
                    )
                )
            }
        }
        allRequests.forEachIndexed { index, seen ->
            probeCheck(seen.seq == index) {
                "$sourceType 服务端请求序号不连续：第 ${index + 1} 条 seq=${seen.seq}，预期 $index"
            }
        }
        val total = maxOf(allRequests.size, expected.size)
        for (index in 0 until total) {
            val actual = allRequests.getOrNull(index)
            val expectedItem = expected.getOrNull(index)
            if (actual == null) {
                val missing = expectedItem ?: throw ProbeFailure(
                    "$sourceType 全量请求对账内部状态异常（第 ${index + 1} 条缺失）"
                )
                throw ProbeFailure(
                    "$sourceType 全量请求对账：五跳拼接第 ${index + 1} 条" +
                        "（${missing.hop} 第 ${missing.indexInHop} 个请求 ${missing.path}）" +
                        "在服务端缺失；服务端共 ${allRequests.size} 条，" +
                        "拼接共 ${expected.size} 条"
                )
            }
            if (expectedItem == null) {
                throw ProbeFailure(
                    "$sourceType 全量请求对账：服务端第 ${index + 1} 条 " +
                        "seq=${actual.seq} ${actual.path}（HTTP ${actual.httpStatus ?: "未知"}）" +
                        "未归入任何一跳；服务端共 ${allRequests.size} 条，" +
                        "拼接共 ${expected.size} 条"
                )
            }
            probeCheck(actual.seq == expectedItem.seq && actual.path == expectedItem.path) {
                "$sourceType 全量请求对账不一致：第 ${index + 1} 条实际 " +
                    "seq=${actual.seq} ${actual.path}，预期 ${expectedItem.hop} 第 " +
                    "${expectedItem.indexInHop} 个请求 seq=${expectedItem.seq} ${expectedItem.path}"
            }
            val status = actual.httpStatus
            probeCheck(status != null && status in 200..299) {
                "$sourceType 全量请求对账：${expectedItem.hop} 第 ${expectedItem.indexInHop} 个请求 " +
                    "${actual.path} 的 HTTP 响应为 ${status ?: "未知"}，预期 2xx"
            }
            probeCheck(actual.httpStatus == expectedItem.httpStatus) {
                "$sourceType 全量请求对账状态不一致：${expectedItem.hop} 第 " +
                    "${expectedItem.indexInHop} 个请求 ${actual.path} 实际 " +
                    "${actual.httpStatus ?: "未知"}，跳内快照 ${expectedItem.httpStatus ?: "未知"}"
            }
        }
    }

    /** 逐跳计数核对用的已知写入值；每跳结束由 runHop 更新。 */
    private class CounterState(var known: Int) {
        var dbSnapshot: Cache? = null
        var memorySnapshot: Any? = null
        var snapshotCaptured: Boolean = false
    }

    private suspend fun <T> runHop(
        server: ProbeServer,
        hops: JSONArray,
        hop: String,
        counterKey: String,
        counterState: CounterState,
        fixtureViolations: JSONArray,
        block: suspend () -> T,
    ): T {
        val startIndex = server.requestCount()
        // 跳前核对：当前计数必须等于上一跳结束时已知的写入值；不一致说明
        // 计数键在跳间被其他写入覆盖，立即停止，绝不在外部值上继续累加。
        val before = checkCounterBeforeHop(server.kind, hop, counterKey, counterState.known)
        val outcome = try {
            Result.success(block())
        } catch (error: Throwable) {
            Result.failure<T>(error)
        }
        val after = readCounter(counterKey)
        val requests = server.requestsSince(startIndex)
        // 先在跳记录里写入每个请求自己发出的求值计数；即使后续硬断言失败，
        // finally 也能按本跳实际写入值核对清理，而不是按缓存回读值。
        val requestArray = JSONArray()
        requests.forEach { requestArray.put(server.toJson(it, hop, fixtureViolations)) }
        hops.put(
            JSONObject()
                .put("hop", hop)
                .put("headerRuleCounterKey", counterKey)
                .put("headerRuleEvalBefore", before)
                .put("headerRuleEvalAfter", after)
                .put("headerRuleEvaluations", (after - before).coerceAtLeast(0))
                .put("requests", requestArray)
        )
        // 对本次跳内每一次请求硬断言 HTTP 响应成功；失败信息只写跳名、
        // 请求序号、路径与状态码，不写任何原始请求头。
        requests.forEachIndexed { index, seen ->
            val status = seen.httpStatus
            probeCheck(status != null && status in 200..299) {
                "${server.kind}/$hop 第 ${index + 1} 个请求 ${seen.path} 的 " +
                    "HTTP 响应为 ${status ?: "未知"}，预期 2xx"
            }
        }
        // 计数归属硬断言：本跳结束后的缓存值必须等于本跳最后一个请求
        // 自己发出的 X-W57-Header-Eval；没有请求时必须等于跳前值。
        // 不一致说明计数键被其他写入覆盖，立即停止：既避免后续求值再
        // 覆盖该值，也让 finally 保留非本次写入值而不删除。
        // 仅在块本身成功时检查，避免掩盖原始失败；块失败时链已停止，
        // 清理仍按已记录的本次写入值核对，不会删除其他写入值。
        if (outcome.isSuccess) {
            if (requests.isEmpty()) {
                probeCheck(after == before) {
                    "${server.kind}/$hop 无请求但计数键被改变（可能被其他写入覆盖），停止"
                }
                counterState.known = before
            } else {
                val lastWritten = requests.last().header("x-w57-header-eval")?.toIntOrNull()
                probeCheck(lastWritten != null && after == lastWritten) {
                    "${server.kind}/$hop 计数键当前值与本次请求写入值不一致" +
                        "（可能被其他写入覆盖），停止"
                }
                if (lastWritten != null) {
                    // 本跳结束后的已知写入值：下一跳请求前据此核对。
                    counterState.known = lastWritten
                }
            }
        }
        if (outcome.isSuccess && requests.isNotEmpty()) {
            val expectedText = requests.last().header("x-w57-header-eval")
                ?: throw ProbeFailure("${server.kind}/$hop 计数写入快照缺少本次求值值")
            // headerRule 的 cache.put(key, String(n)) 不传 saveTime；CacheManager.put
            // 默认生成 deadline=0 的完整 Cache 行。将这一确定的写入行作为快照，
            // 再在 CacheManager 监视器、LruCache 锁和 DB 事务保护下验证当前行；
            // 若 deadline 或其它字段已在读取前变化，则不保存快照、抛错并留待清理保留。
            val expectedDbSnapshot = Cache(counterKey, expectedText, 0L)
            val memoryLock = cacheMemoryWriteLock()
                ?: throw ProbeFailure("${server.kind}/$hop 无法取得计数内存写入锁，未确认快照")
            synchronized(CacheManager) {
                synchronized(memoryLock) {
                    var dbSnapshot: Cache? = null
                    appDb.runInTransaction {
                        dbSnapshot = appDb.cacheDao.get(counterKey)?.copy()
                    }
                    probeCheck(dbSnapshot == expectedDbSnapshot) {
                        "${server.kind}/$hop 计数DB完整 Cache 写入快照不符"
                    }
                    val memoryRecord = CacheManager.getFromMemory(counterKey)
                    probeCheck(memoryRecord is String && memoryRecord == expectedText) {
                        "${server.kind}/$hop 计数内存写入快照不符"
                    }
                    counterState.dbSnapshot = dbSnapshot
                    counterState.memorySnapshot = memoryRecord
                    counterState.snapshotCaptured = true
                }
            }
        }
        return outcome.getOrThrow()
    }

    /**
     * 缓存回读只用于报告跳前/跳后读数与一致性断言；它不是本次写入值的
     * 归属依据（回读值可能已被其他写入覆盖），清理期望值取头规则自己
     * 发出的 X-W57-Header-Eval。
     * 只读且不写内存：内存值只接受 String；内存为其他非空类型时返回 0，
     * 不读取 DB（调用方的相等断言据此停止），避免 CacheManager.get 在
     * 内存值不是 String 时回落到 DB 并把 DB 值回填内存、覆盖并发写入的
     * 非 String 值；内存为空时用 CacheManager.get(key, true) 只读磁盘，
     * 同样不回填。
     */
    private fun readCounter(counterKey: String): Int {
        val raw = CacheManager.getFromMemory(counterKey)
        return when {
            raw is String -> raw.toIntOrNull() ?: 0
            raw != null -> 0
            else -> CacheManager.get(counterKey, true)?.toIntOrNull() ?: 0
        }
    }

    /**
     * 跳前计数核对：内存条目与 DB 行分开读取，把“记录不存在”、
     * “记录值为 null”和具体值区分开，要求当前计数等于上一跳结束时已知的
     * 写入值；任何不一致都立即抛 ProbeFailure，报告冲突并停止，绝不继续
     * 在外部值上累加。内存保留原始 Any?：只有原值本身是 String 才按整数
     * 解析，其他非空类型（如整数 7）即使 toString 与已知值相同也视为被
     * 其他写入覆盖；发现类型不符时在读取产品级值之前即停止，避免
     * CacheManager.get 回落 DB 并把 DB 值回填内存、覆盖该非 String 值。
     */
    private fun checkCounterBeforeHop(
        kind: String,
        hop: String,
        counterKey: String,
        knownValue: Int,
    ): Int {
        fun conflict(reason: String): Nothing = throw ProbeFailure(
            "$kind/$hop 跳前计数与上一跳结束时已知写入值 $knownValue 不一致" +
                "（$reason），计数键可能被其他写入覆盖，停止且不继续累加"
        )
        val memoryRaw = try {
            CacheManager.getFromMemory(counterKey)
        } catch (error: Throwable) {
            conflict("内存读取失败 ${error.javaClass.simpleName}")
        }
        val memoryText = when (memoryRaw) {
            null -> null
            is String -> memoryRaw
            else -> conflict(
                "内存值类型为 ${memoryRaw.javaClass.simpleName}，不是字符串，记录已被其他写入覆盖"
            )
        }
        val dbRow = try {
            appDb.cacheDao.get(counterKey)
        } catch (error: Throwable) {
            conflict("DB 读取失败 ${error.javaClass.simpleName}")
        }
        if (dbRow != null && dbRow.value == null) {
            conflict("DB 记录值为 null，记录已被改动")
        }
        val memoryValue = memoryText?.toIntOrNull()
        if (memoryText != null && memoryValue == null) {
            conflict("内存值不是整数")
        }
        val dbValue = dbRow?.value?.toIntOrNull()
        if (dbRow?.value != null && dbValue == null) {
            conflict("DB 值不是整数")
        }
        if (knownValue == 0) {
            // 自检清零后计数键应为无记录状态（按 0 计）；出现任何记录
            // （包括值为 "0" 的记录）都说明有外部写入，不能再累加。
            if (memoryText != null || dbRow != null) {
                conflict("上一跳结束时应为无记录状态，实际仍存在计数记录")
            }
        } else {
            if (memoryText == null && dbRow == null) {
                conflict("本次写入值已不存在")
            }
            if (memoryValue != null && memoryValue != knownValue) {
                conflict("内存值 $memoryValue 与已知写入值不同")
            }
            if (dbValue != null && dbValue != knownValue) {
                conflict("DB 值 $dbValue 与已知写入值不同")
            }
        }
        val productValue = readCounter(counterKey)
        if (productValue != knownValue) {
            conflict("产品级读取值 $productValue 与已知写入值不同")
        }
        return productValue
    }

    /**
     * 本次运行自己写入的最后一个计数：取服务端逐请求记录的
     * X-W57-Header-Eval（头规则 JS 自己返回的 n），不是缓存回读值。
     */
    private fun lastObservedCounterValue(hops: JSONArray): Int? {
        if (hops.length() == 0) return null
        for (hopIndex in hops.length() - 1 downTo 0) {
            val requests = hops.getJSONObject(hopIndex).getJSONArray("requests")
            if (requests.length() == 0) continue
            for (requestIndex in requests.length() - 1 downTo 0) {
                val request = requests.getJSONObject(requestIndex)
                if (!request.isNull("headerRuleEvalObserved")) {
                    return request.getInt("headerRuleEvalObserved")
                }
            }
        }
        return null
    }

    /**
     * 清零自检写入的计数内存层，返回失败信息（成功返回 null）。
     * 调用方必须已持有 CacheManager 监视器与内存 LruCache 锁：头规则
     * cache.get/cache.put 是 CacheManager 的 @Synchronized 方法，而
     * CacheManager.putMemory、WebCacheManager.putMemory 与 CookieStore
     * 保存 Cookie 的直写路径只持有 memoryLruCache 的内部锁、不经过监视器，
     * 且可写任意键。两把锁都持有时，“求值写入—读回—按值删除”之间不会
     * 插入任何应用写入。只删除原始值本身是 String 且精确等于头规则自检
     * 自己返回的求值计数的那一项；其他非空类型（如整数）即使 toString()
     * 相同也按冲突保留并返回失败。LruCache 不允许存 null 值，读回 null
     * 即记录不存在。
     * 本函数内部再次确认 LruCache 锁可用（与调用方持有的锁可重入），
     * 取不到锁时保留值并返回失败。
     */
    private fun resetCounterMemoryLocked(
        counterKey: String,
        expectedValue: Int?,
    ): FailureRecord? {
        val expected = expectedValue?.toString()
        val memoryLock = cacheMemoryWriteLock()
            ?: return FailureRecord(
                ITEM_SELF_CHECK_COUNTER_MEMORY,
                REASON_LOCK_UNAVAILABLE,
                "计数内存写入锁不可用，未删除($counterKey)",
            )
        return synchronized(memoryLock) {
            val memoryCurrent = CacheManager.getFromMemory(counterKey)
            when {
                memoryCurrent == null -> null
                memoryCurrent !is String ->
                    FailureRecord(
                        ITEM_SELF_CHECK_COUNTER_MEMORY,
                        REASON_TYPE_CHANGED,
                        "计数内存值类型为 ${memoryCurrent.javaClass.simpleName}（不是字符串），" +
                            "已被其他写入覆盖，未删除($counterKey)",
                    )
                expected != null && memoryCurrent == expected -> {
                    CacheManager.deleteMemory(counterKey)
                    null
                }
                else ->
                    FailureRecord(
                        ITEM_SELF_CHECK_COUNTER_MEMORY,
                        REASON_RECORD_MISMATCH,
                        "计数内存在自检后被其他写入改变或无法确认本次写入值，未删除($counterKey)",
                    )
            }
        }
    }

    /**
     * 清零自检写入的计数 DB 层，返回失败信息（成功返回 null）。写入完整
     * Cache 行快照在头规则写入的同一事务中捕获；清理事务同时要求当前整行
     *（包含 deadline）等于该快照且 value 等于本次夹具值，删除后确认行不存在。
     * 调用方必须已持有 CacheManager 监视器：产品 CacheManager.put 为
     * @Synchronized，读回与删除之间不会被产品写入插入。事务内不获取
     * CacheManager 监视器或内存锁（先持监视器、再开事务，与产品锁序
     * 一致），“记录不存在”与“记录值为 null”分开处理：值为 null 视为
     * 已被改动，不删除。失败信息只记字段/原因；不调用 CacheManager.delete，
     * 避免连带删除 ACache 文件缓存。
     */
    private fun resetCounterDbLocked(
        counterKey: String,
        counterWriteRowSnapshot: Cache?,
        expectedValue: Int?,
    ): FailureRecord? {
        val expected = expectedValue?.toString()
        var failure: FailureRecord? = null
        try {
            appDb.runInTransaction {
                val row = appDb.cacheDao.get(counterKey)
                when {
                    row == null && counterWriteRowSnapshot == null -> Unit
                    row == null -> failure = FailureRecord(
                        ITEM_SELF_CHECK_COUNTER_DB,
                        REASON_MISSING,
                        "计数DB自检写入后当前缺失，未删除($counterKey)",
                    )
                    counterWriteRowSnapshot == null -> failure = FailureRecord(
                        ITEM_SELF_CHECK_COUNTER_DB,
                        REASON_SNAPSHOT_MISSING,
                        "计数DB自检写入快照缺失，未删除($counterKey)",
                    )
                    row.value == null -> failure = FailureRecord(
                        ITEM_SELF_CHECK_COUNTER_DB,
                        REASON_NULL_VALUE,
                        "计数DB记录值为 null（已被改动），未删除($counterKey)",
                    )
                    row != counterWriteRowSnapshot || row.value != expected ->
                        failure = FailureRecord(
                            ITEM_SELF_CHECK_COUNTER_DB,
                            if (row.value == expected && row.deadline != counterWriteRowSnapshot?.deadline) {
                                REASON_EXPIRY_CHANGED
                            } else {
                                REASON_RECORD_MISMATCH
                            },
                            "计数DB在自检后整行或写入值已变化，未删除($counterKey)",
                        )
                    else -> {
                        appDb.cacheDao.delete(counterKey)
                        if (appDb.cacheDao.get(counterKey) != null) {
                            failure = FailureRecord(
                                ITEM_SELF_CHECK_COUNTER_DB,
                                REASON_REMAINS_AFTER_DELETE,
                                "计数DB自检写入删除后仍有记录($counterKey)",
                            )
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            failure = FailureRecord(
                ITEM_SELF_CHECK_COUNTER_DB,
                REASON_DELETE_FAILED,
                cleanupLabel("清理自检计数DB($counterKey)", error),
            )
        }
        return failure
    }

    /**
     * 只删除当前值等于本次运行自己写入终值的计数键：
     * - DB 在事务内读回比对后删除，区分“记录不存在”（无需处理）与
     *   “记录值为 null”（视为已被改动，不删除并记入清理失败）。
     * - 内存在应用写入所用的 LruCache 内部锁内读回比对后删除：
     *   CacheManager.putMemory、WebCacheManager.putMemory 等直写路径不经过
     *   CacheManager 监视器，只持有该 LruCache 锁且可写任意键；只有持有同一
     *   把锁，“读回—比对—删除”之间才不会插入应用写入。锁不可用时保留值
     *   并记入清理失败。删除条件是原始值本身为 String 且与期望字符串精确
     *   相等；其他非空类型（如整数 7）即使 toString() 相同也按冲突保留并
     *   记错。LruCache 不允许存 null 值，内存读回 null 即记录不存在。
     * 期望值来自头规则实际发出的求值计数（X-W57-Header-Eval），不是缓存
     * 回读值；清理失败信息只记字段/原因，删除后再复核无残留。
     */
    private fun cleanupCounterKey(
        counterKey: String,
        expectedValue: Int?,
        expectedDbSnapshot: Cache?,
        expectedMemorySnapshot: Any?,
        snapshotCaptured: Boolean,
        cleanupFailures: JSONArray,
    ) {
        val expected = expectedValue?.toString()
        var dbReason: String? = null
        var dbNullRecord = false
        var dbError = false
        try {
            appDb.runInTransaction {
                val row = appDb.cacheDao.get(counterKey)
                when {
                    row == null && expectedDbSnapshot == null -> Unit
                    row == null -> dbReason = REASON_MISSING
                    expectedDbSnapshot == null -> dbReason = REASON_SNAPSHOT_MISSING
                    row.value == null -> dbNullRecord = true
                    row == expectedDbSnapshot && row.value == expected -> {
                        appDb.cacheDao.delete(counterKey)
                        if (appDb.cacheDao.get(counterKey) != null) {
                            dbReason = REASON_REMAINS_AFTER_DELETE
                        }
                    }
                    else -> dbReason =
                        if (row.value == expected && row.deadline != expectedDbSnapshot?.deadline) {
                            REASON_EXPIRY_CHANGED
                        } else {
                            REASON_RECORD_MISMATCH
                        }
                }
            }
        } catch (error: Throwable) {
            dbError = true
            cleanupFailures.putFailure(
                ITEM_HOP_COUNTER_DB,
                REASON_DELETE_FAILED,
                cleanupLabel("删除本次计数DB($counterKey)", error),
            )
        }
        when {
            dbNullRecord ->
                cleanupFailures.putFailure(
                    ITEM_HOP_COUNTER_DB,
                    REASON_NULL_VALUE,
                    "计数DB记录值为 null（已被改动），未删除($counterKey)",
                )
            dbReason != null ->
                cleanupFailures.putFailure(
                    ITEM_HOP_COUNTER_DB,
                    dbReason!!,
                    "计数DB当前值与本次写入值不一致，未删除($counterKey)",
                )
            !dbError -> verifyCounterDb(counterKey, expected, cleanupFailures)
        }

        var memoryReason: String? = null
        var memoryError = false
        var memoryTypeMismatch: String? = null
        val memoryLock = cacheMemoryWriteLock()
        if (memoryLock == null) {
            memoryError = true
            cleanupFailures.putFailure(
                ITEM_HOP_COUNTER_MEMORY,
                REASON_LOCK_UNAVAILABLE,
                "无法取得计数内存写入锁，未删除($counterKey)",
            )
        } else {
            try {
                // 直写路径（CacheManager.putMemory、WebCacheManager.putMemory）
                // 只持有 memoryLruCache 的内部锁，不经过 CacheManager 监视器；
                // 读回—比对—删除必须持有同一把锁，否则应用写入可能插在
                // 读与删之间，被误删。比较保留原始 Any?：只有原值是 String
                // 且精确等于期望字符串才删除，其他非空类型按冲突保留。
                synchronized(memoryLock) {
                    val current = CacheManager.getFromMemory(counterKey)
                    when {
                        current == null && expectedMemorySnapshot == null -> Unit
                        current == null -> memoryReason = REASON_MISSING
                        expectedMemorySnapshot == null -> memoryReason = REASON_SNAPSHOT_MISSING
                        current !is String ->
                            memoryTypeMismatch = current.javaClass.simpleName
                        current == expectedMemorySnapshot && current == expected ->
                            CacheManager.deleteMemory(counterKey)
                        else -> memoryReason = REASON_RECORD_MISMATCH
                    }
                }
            } catch (error: Throwable) {
                memoryError = true
                cleanupFailures.putFailure(
                    ITEM_HOP_COUNTER_MEMORY,
                    REASON_DELETE_FAILED,
                    cleanupLabel("删除本次计数内存($counterKey)", error),
                )
            }
        }
        val typeMismatch = memoryTypeMismatch
        when {
            typeMismatch != null ->
                cleanupFailures.putFailure(
                    ITEM_HOP_COUNTER_MEMORY,
                    REASON_TYPE_CHANGED,
                    "计数内存值类型为 $typeMismatch（不是字符串），" +
                        "已被其他写入覆盖，未删除($counterKey)",
                )
            memoryReason != null ->
                cleanupFailures.putFailure(
                    ITEM_HOP_COUNTER_MEMORY,
                    memoryReason!!,
                    "计数内存当前值与本次写入值不一致，未删除($counterKey)",
                )
            !memoryError -> verifyCounterMemory(counterKey, expected, cleanupFailures)
        }
    }

    /**
     * 登录头清理只依据 DB/内存直查结果，不依据“回读是否抛异常”：基准
     * putLoginHeader 先写 DB 再写内存，回读可能再次执行失败的内存写入。
     * DB 与内存两层分别判断、分别清理、分别复核：
     * - DB 在事务内读回比对后删行，区分“记录不存在”与“记录值为 null”
     *   （值为 null 视为已被改动，不删除并记入清理失败）。
     * - 内存在应用写入所用的 LruCache 内部锁内读回比对后删内存：
     *   CacheManager.putMemory、WebCacheManager.putMemory 等直写路径不经过
     *   CacheManager 监视器，只持有该 LruCache 锁且可写任意键；持有同一把
     *   锁才能保证读与删之间不会插入应用写入。锁不可用时保留值并记入
     *   清理失败。删除条件是原始值本身为 String 且与夹具字符串精确相等；
     *   其他非空类型（如整数）即使 toString() 相同也按冲突保留并记错。
     * 不使用会连带删除 ACache 文件缓存的 CacheManager.delete；未知侧与
     * 非夹具/已变化侧一律保留并记入 cleanupFailures。
     */
    private fun cleanupFixtureLoginHeader(
        key: String,
        fixtureValue: String,
        expectedDbRecord: Cache?,
        expectedMemoryRecord: Any?,
        cleanupFailures: JSONArray,
    ) {
        var dbReason: String? = null
        var dbNullRecord = false
        var dbError = false
        try {
            // 只删 DB 行；CacheManager.delete 还会按 key hashCode 删除
            // ACache 文件缓存，可能误删非本用例数据。读回比对与删除放在
            // 同一事务：删除前值已变化（含记录值为 null）则保留不删。
            appDb.runInTransaction {
                val row = appDb.cacheDao.get(key)
                val value = row?.value
                when {
                    row == null && expectedDbRecord == null -> Unit
                    row == null -> dbReason = REASON_MISSING
                    expectedDbRecord == null -> dbReason = REASON_SNAPSHOT_MISSING
                    value == null -> dbNullRecord = true
                    row == expectedDbRecord && value == fixtureValue -> {
                        appDb.cacheDao.delete(key)
                        if (appDb.cacheDao.get(key) != null) {
                            dbReason = REASON_REMAINS_AFTER_DELETE
                        }
                    }
                    else -> dbReason =
                        if (value == fixtureValue && row.deadline != expectedDbRecord?.deadline) {
                            REASON_EXPIRY_CHANGED
                        } else {
                            REASON_RECORD_MISMATCH
                        }
                }
            }
        } catch (error: Throwable) {
            dbError = true
            cleanupFailures.putFailure(
                ITEM_LOGIN_HEADER_DB,
                REASON_DELETE_FAILED,
                cleanupLabel("删除本次登录头DB($key)", error),
            )
        }
        when {
            dbNullRecord ->
                cleanupFailures.putFailure(
                    ITEM_LOGIN_HEADER_DB,
                    REASON_NULL_VALUE,
                    "登录头DB记录值为 null（已被改动），未删除($key)",
                )
            dbReason != null ->
                cleanupFailures.putFailure(
                    ITEM_LOGIN_HEADER_DB,
                    dbReason!!,
                    "登录头DB为非夹具值或已变化，未删除($key)",
                )
            !dbError -> verifyLoginHeaderDb(key, fixtureValue, cleanupFailures)
        }

        var memoryReason: String? = null
        var memoryError = false
        var memoryTypeMismatch: String? = null
        val memoryLock = cacheMemoryWriteLock()
        if (memoryLock == null) {
            memoryError = true
            cleanupFailures.putFailure(
                ITEM_LOGIN_HEADER_MEMORY,
                REASON_LOCK_UNAVAILABLE,
                "无法取得登录头内存写入锁，未删除($key)",
            )
        } else {
            try {
                // 直写路径（CacheManager.putMemory、WebCacheManager.putMemory）
                // 只持有 memoryLruCache 的内部锁，不经过 CacheManager 监视器；
                // 读回—比对—删除必须在同一把锁内完成。比较保留原始 Any?：
                // 只有原值是 String 且精确等于夹具字符串才删除，其他非空
                // 类型按冲突保留。LruCache 不允许存 null 值，读回 null 即
                // 记录不存在。
                synchronized(memoryLock) {
                    val current = CacheManager.getFromMemory(key)
                    when {
                        current == null && expectedMemoryRecord == null -> Unit
                        current == null -> memoryReason = REASON_MISSING
                        expectedMemoryRecord == null -> memoryReason = REASON_SNAPSHOT_MISSING
                        current !is String ->
                            memoryTypeMismatch = current.javaClass.simpleName
                        current == expectedMemoryRecord && current == fixtureValue ->
                            CacheManager.deleteMemory(key)
                        else -> memoryReason = REASON_RECORD_MISMATCH
                    }
                }
            } catch (error: Throwable) {
                memoryError = true
                cleanupFailures.putFailure(
                    ITEM_LOGIN_HEADER_MEMORY,
                    REASON_DELETE_FAILED,
                    cleanupLabel("删除本次登录头内存($key)", error),
                )
            }
        }
        val typeMismatch = memoryTypeMismatch
        when {
            typeMismatch != null ->
                cleanupFailures.putFailure(
                    ITEM_LOGIN_HEADER_MEMORY,
                    REASON_TYPE_CHANGED,
                    "登录头内存值类型为 $typeMismatch（不是字符串），" +
                        "已被其他写入覆盖，未删除($key)",
                )
            memoryReason != null ->
                cleanupFailures.putFailure(
                    ITEM_LOGIN_HEADER_MEMORY,
                    memoryReason!!,
                    "登录头内存当前值与本次写入值不一致，未删除($key)",
                )
            !memoryError -> verifyLoginHeaderMemory(key, fixtureValue, cleanupFailures)
        }
    }

    /**
     * 只删除本次搜索响应确实设置过、且当前值等于夹具 Cookie 的层。
     * mock 只在搜索响应设置夹具 Cookie；该响应尚未由服务端发出时（例如
     * 选域后的占用检查失败），一律不删，避免把选域后出现的同值既存
     * Cookie 当成本次写入。
     * - DB 在事务内读回比对后删行；Cookie.cookie 为非空列，行不存在与
     *   值为 null 不会混淆。
     * - Cookie 内存由 CookieStore.saveCookie 直接调用 CacheManager.putMemory
     *   写入，不经过 CacheManager 的监视器；putMemory 只同步在其内部
     *   LruCache 实例的锁上，所以清理的“读回—比对—删除”必须持有同一把
     *   LruCache 锁，否则应用的写入可能插到读与删之间。锁取不到时保留值
     *   并记入清理失败。删除条件是原始值本身为 String 且与夹具 Cookie
     *   字符串精确相等；其他非空类型按冲突保留并记错。
     * - 会话层：本次响应会用含完整 runId 的同名夹具 Cookie 同时写入持久层与
     *   会话层；只在搜索响应已发出后于内存锁内捕获精确会话快照，清理时再次
     *   在该锁内核对完整快照及夹具值，删除后回读确认目标键不存在。
     * WebView 层本次链路不写入，只核对不删除。清理失败信息只记层名/字段
     * 与原因，不写任何原值。
     */
    private fun cleanupFixtureCookie(
        host: String,
        baseUrl: String,
        expectedCookie: String,
        fixtureCookieSent: Boolean,
        expectedSessionSnapshot: Any?,
        sessionSnapshotCaptured: Boolean,
        cleanupFailures: JSONArray,
    ) {
        if (!fixtureCookieSent) {
            // 本次还没有发出设置夹具 Cookie 的搜索响应，不删除任何 Cookie。
            return
        }
        val domain = NetworkUtils.getSubDomain(baseUrl)
        var dbMismatch = false
        var dbError = false
        try {
            appDb.runInTransaction {
                val row = appDb.cookieDao.get(domain)
                when {
                    row == null -> Unit
                    row.cookie == expectedCookie -> appDb.cookieDao.delete(domain)
                    else -> dbMismatch = true
                }
            }
        } catch (error: Throwable) {
            dbError = true
            cleanupFailures.putFailure(
                ITEM_COOKIE_DB,
                REASON_DELETE_FAILED,
                cleanupLabel("删除本次Cookie DB($host)", error),
            )
        }
        if (dbMismatch) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_DB,
                REASON_RECORD_MISMATCH,
                "Cookie DB 当前值与本次写入值不一致，未删除($host)",
            )
        } else if (!dbError) {
            verifyCookieDb(domain, expectedCookie, cleanupFailures)
        }

        val memoryMonitor = cacheMemoryWriteLock()
        if (memoryMonitor == null) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_MEMORY,
                REASON_LOCK_UNAVAILABLE,
                "无法取得Cookie内存写入锁，未删除($host)",
            )
        } else {
            val memoryKey = "${domain}_cookie"
            var memoryMismatch = false
            var memoryError = false
            var memoryTypeMismatch: String? = null
            try {
                synchronized(memoryMonitor) {
                    val current = CacheManager.getFromMemory(memoryKey)
                    when {
                        // LruCache 不允许存 null 值：读回 null 即记录不存在。
                        current == null -> Unit
                        current !is String ->
                            memoryTypeMismatch = current.javaClass.simpleName
                        current == expectedCookie -> CacheManager.deleteMemory(memoryKey)
                        else -> memoryMismatch = true
                    }
                }
            } catch (error: Throwable) {
                memoryError = true
                cleanupFailures.putFailure(
                    ITEM_COOKIE_MEMORY,
                    REASON_DELETE_FAILED,
                    cleanupLabel("删除本次Cookie内存($host)", error),
                )
            }
            val typeMismatch = memoryTypeMismatch
            when {
                typeMismatch != null ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_MEMORY,
                        REASON_TYPE_CHANGED,
                        "Cookie 内存值类型为 $typeMismatch（不是字符串），" +
                            "已被其他写入覆盖，未删除($host)",
                    )
                memoryMismatch ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_MEMORY,
                        REASON_RECORD_MISMATCH,
                        "Cookie 内存当前值与本次写入值不一致，未删除($host)",
                    )
                !memoryError -> verifyCookieMemory(domain, expectedCookie, cleanupFailures)
            }
        }

        // 会话层：本次搜索响应会带持久与非持久的同名夹具 Cookie；CookieJar
        // 将非持久项写入 `${domain}_session_cookie`。写入值含完整 runId；
        // 清理前已在写入锁内捕获精确快照，清理时仍须在同一锁内同时匹配快照和值。
        cleanupFixtureSessionCookie(
            host = host,
            domain = domain,
            expectedValue = expectedCookie,
            expectedSnapshot = expectedSessionSnapshot,
            snapshotCaptured = sessionSnapshotCaptured,
            fixtureCookieSent = fixtureCookieSent,
            cleanupFailures = cleanupFailures,
        )

        val webValue = try {
            android.webkit.CookieManager.getInstance().getCookie(baseUrl)
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_WEBVIEW,
                REASON_READ_FAILED,
                cleanupLabel("核对本次Cookie WebView($host)", error),
            )
            return
        }
        if (!webValue.isNullOrBlank()) {
            // 本次链路只走 HTTP，不写 WebView Cookie；出现非空值保留不删。
            cleanupFailures.putFailure(
                ITEM_COOKIE_WEBVIEW,
                REASON_UNEXPECTED_RECORD,
                "Cookie WebView 层非本次写入，未删除($host)",
            )
        }
    }

    /**
     * 会话层写入值包含完整 runId；只在捕获到本次精确写入快照后，在
     * CookieManager 写入所用的同一把 LruCache 锁内比较快照和值、删除并回读确认。
     */
    private fun cleanupFixtureSessionCookie(
        host: String,
        domain: String,
        expectedValue: String,
        expectedSnapshot: Any?,
        snapshotCaptured: Boolean,
        fixtureCookieSent: Boolean,
        cleanupFailures: JSONArray,
    ) {
        if (!fixtureCookieSent) return
        if (!snapshotCaptured || expectedSnapshot == null) {
            cleanupFailures.putFailure(
                ITEM_SESSION_COOKIE,
                REASON_SNAPSHOT_MISSING,
                "无法确认本次Cookie会话写入快照，保留未删除($host)",
            )
            return
        }
        val memoryLock = cacheMemoryWriteLock()
        if (memoryLock == null) {
            cleanupFailures.putFailure(
                ITEM_SESSION_COOKIE,
                REASON_LOCK_UNAVAILABLE,
                "无法取得Cookie会话内存写入锁，未删除($host)",
            )
            return
        }
        val key = "${domain}_session_cookie"
        var failure: FailureRecord? = null
        try {
            synchronized(memoryLock) {
                val current = CacheManager.getFromMemory(key)
                when {
                    current == null ->
                        failure = FailureRecord(
                            ITEM_SESSION_COOKIE,
                            REASON_MISSING,
                            "Cookie会话当前条目缺失，保留未删除($host)",
                        )
                    current !is String ->
                        failure = FailureRecord(
                            ITEM_SESSION_COOKIE,
                            REASON_TYPE_CHANGED,
                            "Cookie会话当前条目类型变化，保留未删除($host)",
                        )
                    current != expectedSnapshot || current != expectedValue ->
                        failure = FailureRecord(
                            ITEM_SESSION_COOKIE,
                            REASON_RECORD_MISMATCH,
                            "Cookie会话整条快照或本次写入值已变化，保留未删除($host)",
                        )
                    else -> {
                        CacheManager.deleteMemory(key)
                        if (CacheManager.getFromMemory(key) != null) {
                            failure = FailureRecord(
                                ITEM_SESSION_COOKIE,
                                REASON_REMAINS_AFTER_DELETE,
                                "Cookie会话清理后仍可读到目标记录($host)",
                            )
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            failure = FailureRecord(
                ITEM_SESSION_COOKIE,
                REASON_DELETE_FAILED,
                cleanupLabel("删除/复核本次Cookie会话($host)", error),
            )
        }
        failure?.let { cleanupFailures.putFailure(it) }
    }

    /**
     * 返回产品写入 Cookie 内存缓存时实际持有的 LruCache 锁对象。
     * CacheManager.kt 顶层私有的 memoryLruCache 是 androidx.collection.LruCache；
     * 其 get/put/remove 都在内部私有 lock 实例上 synchronized，而 putMemory
     * 本身没有 CacheManager 级同步。清理时只有持有同一把 lock，“读回—比对—
     * 删除”才不会被应用写入插入。反射失败（字段被裁剪或版本变化）时返回
     * null，调用方保留值并记入清理失败，绝不退化为非原子删除。
     */
    private fun cacheMemoryWriteLock(): Any? = try {
        val cacheField = Class.forName("io.legado.app.help.CacheManagerKt")
            .getDeclaredField("memoryLruCache")
        cacheField.isAccessible = true
        val lruCache = cacheField.get(null)
        var clazz: Class<*>? = lruCache.javaClass
        var lock: Any? = null
        while (clazz != null) {
            val current: Class<*> = clazz
            lock = try {
                val field = current.getDeclaredField("lock")
                field.isAccessible = true
                field.get(lruCache)
            } catch (ignored: NoSuchFieldException) {
                null
            }
            if (lock != null) {
                break
            }
            clazz = current.superclass
        }
        lock
    } catch (error: Throwable) {
        null
    }

    private fun verifyCookieDb(
        domain: String,
        expectedCookie: String,
        cleanupFailures: JSONArray,
    ) {
        try {
            val after = appDb.cookieDao.get(domain)?.cookie
            when {
                after == null -> Unit
                after == expectedCookie ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_DB,
                        REASON_REMAINS_AFTER_DELETE,
                        "Cookie DB 夹具值清理后残留($domain)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_DB,
                        REASON_UNEXPECTED_RECORD,
                        "Cookie DB 清理后出现非本次写入值($domain)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_DB,
                REASON_READ_FAILED,
                cleanupLabel("Cookie DB 清理后复核未知($domain)", error),
            )
        }
    }

    private fun verifyCookieMemory(
        domain: String,
        expectedCookie: String,
        cleanupFailures: JSONArray,
    ) {
        val monitor = cacheMemoryWriteLock()
        if (monitor == null) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_MEMORY,
                REASON_LOCK_UNAVAILABLE,
                "Cookie 内存清理结果无法复核：无法取得写入锁($domain)",
            )
            return
        }
        try {
            val after = synchronized(monitor) {
                CacheManager.getFromMemory("${domain}_cookie")
            }
            when {
                // LruCache 不允许存 null 值：读回 null 即记录不存在。
                after == null -> Unit
                after == expectedCookie ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_MEMORY,
                        REASON_REMAINS_AFTER_DELETE,
                        "Cookie 内存夹具值清理后残留($domain)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_COOKIE_MEMORY,
                        REASON_UNEXPECTED_RECORD,
                        "Cookie 内存清理后出现非本次写入值($domain)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_COOKIE_MEMORY,
                REASON_READ_FAILED,
                cleanupLabel("Cookie 内存清理后复核未知($domain)", error),
            )
        }
    }

    private fun verifyLoginHeaderDb(
        key: String,
        fixtureValue: String,
        cleanupFailures: JSONArray,
    ) {
        try {
            val row = appDb.cacheDao.get(key)
            val value = row?.value
            when {
                row == null -> Unit
                value == null ->
                    cleanupFailures.putFailure(
                        ITEM_LOGIN_HEADER_DB,
                        REASON_NULL_VALUE,
                        "登录头DB清理后出现值为 null 的记录($key)",
                    )
                value == fixtureValue ->
                    cleanupFailures.putFailure(
                        ITEM_LOGIN_HEADER_DB,
                        REASON_REMAINS_AFTER_DELETE,
                        "登录头DB夹具值清理后残留($key)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_LOGIN_HEADER_DB,
                        REASON_UNEXPECTED_RECORD,
                        "登录头DB清理后出现非夹具值($key)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_LOGIN_HEADER_DB,
                REASON_READ_FAILED,
                cleanupLabel("登录头DB清理后复核未知($key)", error),
            )
        }
    }

    private fun verifyLoginHeaderMemory(
        key: String,
        fixtureValue: String,
        cleanupFailures: JSONArray,
    ) {
        try {
            // 复核读取原始 Any?：只有原值本身是 String 且等于夹具字符串
            // 才按“夹具残留”报告；其他类型一律按非夹具值报告。
            // LruCache 不允许存 null 值，读回 null 即不存在。
            val after = synchronized(CacheManager) {
                CacheManager.getFromMemory(key)
            }
            when {
                after == null -> Unit
                after == fixtureValue ->
                    cleanupFailures.putFailure(
                        ITEM_LOGIN_HEADER_MEMORY,
                        REASON_REMAINS_AFTER_DELETE,
                        "登录头内存夹具值清理后残留($key)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_LOGIN_HEADER_MEMORY,
                        REASON_UNEXPECTED_RECORD,
                        "登录头内存清理后出现非夹具值($key)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_LOGIN_HEADER_MEMORY,
                REASON_READ_FAILED,
                cleanupLabel("登录头内存清理后复核未知($key)", error),
            )
        }
    }

    private fun verifyCounterDb(
        counterKey: String,
        expected: String?,
        cleanupFailures: JSONArray,
    ) {
        try {
            val row = appDb.cacheDao.get(counterKey)
            val value = row?.value
            when {
                row == null -> Unit
                value == null ->
                    cleanupFailures.putFailure(
                        ITEM_HOP_COUNTER_DB,
                        REASON_NULL_VALUE,
                        "计数DB清理后出现值为 null 的记录($counterKey)",
                    )
                value == expected ->
                    cleanupFailures.putFailure(
                        ITEM_HOP_COUNTER_DB,
                        REASON_REMAINS_AFTER_DELETE,
                        "计数DB夹具值清理后残留($counterKey)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_HOP_COUNTER_DB,
                        REASON_UNEXPECTED_RECORD,
                        "计数DB清理后出现非本次写入值($counterKey)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_HOP_COUNTER_DB,
                REASON_READ_FAILED,
                cleanupLabel("计数DB清理后复核未知($counterKey)", error),
            )
        }
    }

    private fun verifyCounterMemory(
        counterKey: String,
        expected: String?,
        cleanupFailures: JSONArray,
    ) {
        try {
            // 复核读取原始 Any?：只有原值本身是 String 且等于期望字符串
            // 才按“夹具残留”报告；其他类型一律按非本次写入值报告。
            // LruCache 不允许存 null 值，读回 null 即不存在。
            val after = synchronized(CacheManager) {
                CacheManager.getFromMemory(counterKey)
            }
            when {
                after == null -> Unit
                after == expected ->
                    cleanupFailures.putFailure(
                        ITEM_HOP_COUNTER_MEMORY,
                        REASON_REMAINS_AFTER_DELETE,
                        "计数内存夹具值清理后残留($counterKey)",
                    )
                else ->
                    cleanupFailures.putFailure(
                        ITEM_HOP_COUNTER_MEMORY,
                        REASON_UNEXPECTED_RECORD,
                        "计数内存清理后出现非本次写入值($counterKey)",
                    )
            }
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_HOP_COUNTER_MEMORY,
                REASON_READ_FAILED,
                cleanupLabel("计数内存清理后复核未知($counterKey)", error),
            )
        }
    }

    // ---------------------------------------------------------------------
    // 独立测试域选择（只读检查，不做 Cookie 保存/恢复）
    // ---------------------------------------------------------------------

    /**
     * 选一个事前只读确认没有任何既有 Cookie/书源/书籍/章节数据的回环域，
     * 并在该域上启动 mock 服务。被占用就换下一个候选；全部不可用则抛
     * ProbeFailure，此时尚未写入任何应用数据。启动失败后停止服务的失败
     * 也会记入 cleanupFailures。
     */
    private fun openServerOnCleanHost(
        candidates: List<String>,
        kind: String,
        runId: String,
        fixture: String,
        fixtureUa: String,
        cookieName: String,
        cookieValue: String,
        bookName: String,
        bookAuthor: String,
        cleanupFailures: JSONArray,
    ): Pair<ProbeServer, Int> {
        var lastBindFailure: Throwable? = null
        for ((index, host) in candidates.withIndex()) {
            if (hostHasExistingCookieData(host)) continue
            val server = ProbeServer(
                host = host,
                kind = kind,
                runId = runId,
                ruleCounterKey = COUNTER_RULE_PREFIX + runId,
                jsCounterKey = COUNTER_JS_PREFIX + runId,
                fixture = fixture,
                fixtureUa = fixtureUa,
                cookieName = cookieName,
                cookieValue = cookieValue,
                bookName = bookName,
                bookAuthor = bookAuthor,
            )
            try {
                server.start()
            } catch (error: Throwable) {
                lastBindFailure = error
                recordStopFailure(server, "启动失败后停止mock服务($host)", cleanupFailures)
                if (error !is IOException) throw error
                continue
            }
            // 已启动但尚未移交给调用方的服务必须在这里关闭：后续 DAO/缓存
            // 查询（书库、登录头）任一抛错或占用都会走 finally 停止并记录
            // 停止失败，避免服务残留。
            var handedOver = false
            try {
                val base = server.baseUrl
                if (hostHasExistingLibraryData(base, kind) ||
                    hostHasExistingLoginHeader(base)
                ) {
                    continue
                }
                handedOver = true
                return server to (index + 1)
            } finally {
                if (!handedOver) {
                    recordStopFailure(server, "候选未移交停止mock服务($host)", cleanupFailures)
                }
            }
        }
        throw ProbeFailure(
            "无可用独立测试域（候选 ${candidates.size} 个均已占用或绑定失败，" +
                "最后绑定失败=${lastBindFailure?.javaClass?.simpleName ?: "无"}）"
        )
    }

    /**
     * 只读检查：该回环域在 DB Cookie、Cookie 内存缓存、会话 Cookie 或
     * WebView Cookie 中是否已有任何数据。不读取、不修改、不恢复任何值。
     *
     * 不能只用 getCookieNoSession：基准实现在内存命中时直接返回、不查 DB，
     * 内存为空串而 DB 仍有行时会被误判为空；这里独立查询
     * appDb.cookieDao.get(domain)（CookieStore 保存的持久层正是该行）。
     * 会话层必须按原始内存条目判断占用：getSessionCookie 会把空串与
     * “无条目”都视为无会话值，但启用 CookieJar 的响应在只有持久 Cookie 时
     * 也会把原键写成空串；已存在的空串同样属于既有数据，必须先换域。
     */
    private fun hostHasExistingCookieData(host: String): Boolean {
        val url = "http://$host"
        val domain = NetworkUtils.getSubDomain(url)
        val dbRow = appDb.cookieDao.get(domain)
        val memoryValue = CacheManager.getFromMemory("${domain}_cookie")
        val sessionEntry = CacheManager.getFromMemory("${domain}_session_cookie")
        val webValue = android.webkit.CookieManager.getInstance().getCookie(url)
        return dbRow != null ||
            memoryValue != null ||
            sessionEntry != null ||
            !webValue.isNullOrBlank()
    }

    /**
     * 只读检查：该 mock 域下是否已有同 URL 的书源/书籍/章节。存在则换域，
     * 绝不覆盖或删除。
     */
    private fun hostHasExistingLibraryData(baseUrl: String, kind: String): Boolean {
        val bookUrl = "$baseUrl/w57/$kind/book/1"
        return appDb.bookSourceDao.getBookSource(baseUrl) != null ||
            appDb.bookDao.getBook(bookUrl) != null ||
            appDb.bookChapterDao.getChapterCount(bookUrl) > 0
    }

    /**
     * 只读检查：该候选书源 URL 的登录头缓存键是否已有数据。
     * 基准实现按 `loginHeader_<完整书源URL>` 存储，putLoginHeader 会替换旧值，
     * removeLoginHeader/cleanup 会删除该键；因此候选地址+端口复用时必须先
     * 查 DB 行（含过期行，get(key) 不带 deadline 过滤）与内存缓存，占用即
     * 换域，绝不覆盖或删除既有登录头。
     */
    private fun hostHasExistingLoginHeader(sourceBase: String): Boolean {
        val key = "loginHeader_$sourceBase"
        return appDb.cacheDao.get(key) != null || CacheManager.getFromMemory(key) != null
    }

    /**
     * 写入前的全套冲突与占用检查：书源、书库记录、缓存键、Cookie 域、
     * 登录头键任一已有既存数据就立即停止。本函数只读，通过之后才允许
     * 测试开始任何应用数据写入。
     */
    private fun assertProbeTargetsFree(
        sourceType: String,
        host: String,
        source: BookSource,
        counterKey: String,
        bookName: String,
        bookAuthor: String,
    ) {
        val baseUrl = source.bookSourceUrl
        probeCheck(appDb.bookSourceDao.getBookSource(baseUrl) == null) {
            "$sourceType 书源 URL 已有既存书源，停止且不改动既有记录"
        }
        probeCheck(appDb.bookDao.getBook(bookName, bookAuthor) == null) {
            "$sourceType 同名同作者书籍已存在，停止且不改动既有记录"
        }
        val fixtureBookUrl = "$baseUrl/w57/$sourceType/book/1"
        probeCheck(appDb.bookDao.getBook(fixtureBookUrl) == null) {
            "$sourceType 同 URL 书籍已存在，停止且不改动既有记录"
        }
        probeCheck(appDb.bookChapterDao.getChapterCount(fixtureBookUrl) == 0) {
            "$sourceType 同 URL 章节已存在，停止且不改动既有记录"
        }
        probeCheck(
            appDb.cacheDao.get(counterKey) == null &&
                CacheManager.getFromMemory(counterKey) == null
        ) {
            "$sourceType 计数缓存键已有既存数据，停止且不改动既有数据"
        }
        probeCheck(!hostHasExistingCookieData(host)) {
            "$sourceType Cookie 域已有既存数据，停止且不改动既有数据"
        }
        probeCheck(!hostHasExistingLoginHeader(baseUrl)) {
            "$sourceType 登录头键已有既存数据，停止且不改动既有数据"
        }
    }

    private fun recordStopFailure(
        server: ProbeServer,
        step: String,
        cleanupFailures: JSONArray,
    ) {
        try {
            server.stop()
        } catch (error: Throwable) {
            cleanupFailures.putFailure(
                ITEM_MOCK_SERVER,
                REASON_STOP_FAILED,
                cleanupLabel(step, error),
            )
        }
    }

    // ---------------------------------------------------------------------
    // 夹具
    // ---------------------------------------------------------------------

    private fun ruleSource(
        baseUrl: String,
        runId: String,
        header: String,
        customOrder: Int,
    ): BookSource = BookSource(
        bookSourceUrl = baseUrl,
        bookSourceName = "W57-规则链探针-$runId",
        customOrder = customOrder,
        enabledCookieJar = true,
        header = header,
        searchUrl = "/w57/rule/search?key={{key}}",
        ruleSearch = SearchRule(
            bookList = "article",
            name = "h2@text",
            author = "p@text",
            bookUrl = "a@href",
        ),
        ruleBookInfo = BookInfoRule(
            name = "h1@text",
            author = "p@text",
            tocUrl = "class.toc@href",
        ),
        ruleToc = TocRule(
            chapterList = "li",
            chapterName = "a@text",
            chapterUrl = "a@href",
            nextTocUrl = "class.next@href",
        ),
        ruleContent = ContentRule(
            content = "class.content@text",
            nextContentUrl = "class.next@href",
        ),
        ruleReview = ReviewRule(
            enabled = true,
            reviewSummaryUrl = "/w57/rule/reviewSummary",
            summaryListRule = "class.w57review",
            summaryParagraphIndexRule = "class.idx@text",
            summaryParagraphDataRule = "class.idx@text",
            summaryCountRule = "class.cnt@text",
        ),
    )

    private fun jsSource(
        baseUrl: String,
        runId: String,
        header: String,
        customOrder: Int,
    ): BookSource = BookSource(
        bookSourceUrl = baseUrl,
        bookSourceName = "W57-JS链探针-$runId",
        customOrder = customOrder,
        enabledCookieJar = true,
        header = header,
        mainJs = """
            function search(key, page) {
                return java.ajax(baseUrl + '/w57/js/search?key=' +
                    encodeURIComponent(key) + '&page=' + page);
            }
            function getBookInfo(book) {
                return java.ajax(book.bookUrl);
            }
            function getChapters(book) {
                var all = [];
                var url = book.tocUrl;
                for (var i = 0; i < 4 && url; i++) {
                    var page = JSON.parse(java.ajax(url));
                    all = all.concat(page.chapters || []);
                    url = page.next || '';
                }
                return all;
            }
            function getContent(chapter, book, nextChapterUrl) {
                var text = '';
                var url = chapter.url;
                for (var i = 0; i < 4 && url; i++) {
                    var page = JSON.parse(java.ajax(url));
                    text += page.content || '';
                    url = page.next || '';
                }
                return text;
            }
            function getReviewSummary(chapter, book) {
                return java.ajax(baseUrl + '/w57/js/reviewSummary');
            }
        """.trimIndent(),
    )

    /**
     * 求值副作用探针：每次 header 规则被执行都会把 cache 计数 +1，并把
     * 当前值作为请求头 X-W57-Header-Eval 发出，mock 服务端按请求记录。
     */
    private fun headerRule(counterKey: String, ua: String, fixture: String): String = """
        @js:(function(){
          var prevStr = String(cache.get('$counterKey') || '0');
          var n = parseInt(prevStr, 10) || 0;
          n = n + 1;
          cache.put('$counterKey', String(n));
          return JSON.stringify({
            'User-Agent': '$ua',
            'X-W57-Fixture': '$fixture',
            'X-W57-Header-Eval': String(n)
          });
        })()
    """.trimIndent()

    private fun fixtureJson(runId: String): JSONObject {
        val authorization = "$FIXTURE_AUTHORIZATION_PREFIX-$runId"
        val loginFlag = "$FIXTURE_X_W57_LOGIN_PREFIX-$runId"
        return JSONObject()
            .put("userAgent", JSONObject().put("rule", UA_RULE).put("js", UA_JS))
            .put(
                "loginHeader",
                JSONObject().put("authorization", authorization).put("x-w57-login", loginFlag)
            )
            .put("fixtureHeader", JSONObject().put("rule", "$FIXTURE_RULE_PREFIX-$runId")
                .put("js", "$FIXTURE_JS_PREFIX-$runId"))
            .put(
                "cookie",
                JSONObject()
                    .put("rule", "${COOKIE_NAME_RULE}_$runId=${COOKIE_VALUE_RULE}_$runId")
                    .put("js", "${COOKIE_NAME_JS}_$runId=${COOKIE_VALUE_JS}_$runId")
            )
    }

    private fun loginHeaderFixture(runId: String): String =
        """{"Authorization":"$FIXTURE_AUTHORIZATION_PREFIX-$runId","X-W57-Login":"$FIXTURE_X_W57_LOGIN_PREFIX-$runId"}"""

    // ---------------------------------------------------------------------
    // 报告与自检
    // ---------------------------------------------------------------------

    private fun reportFile(runId: String): File =
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "$REPORT_PREFIX-$runId.json")

    private fun writeReport(report: JSONObject, runId: String, create: Boolean) {
        try {
            val file = reportFile(runId)
            file.parentFile?.mkdirs()
            if (create) {
                if (!file.createNewFile()) {
                    throw IllegalStateException("PROBE_FAILED: report-create")
                }
            } else if (!file.isFile) {
                throw IllegalStateException("PROBE_FAILED: report-missing")
            }
            file.writeText(report.toString(2), Charsets.UTF_8)
        } catch (error: Throwable) {
            if (error is IllegalStateException &&
                (error.message == "PROBE_FAILED: report-create" ||
                    error.message == "PROBE_FAILED: report-missing")
            ) {
                throw error
            }
            throw IllegalStateException("PROBE_FAILED: report-write")
        }
    }

    private fun validate(chains: JSONArray) {
        probeCheck(chains.length() == 2) { "应记录规则源与 JS 源两条链，实际 ${chains.length()}" }
        val expectedHops = listOf("search", "bookInfo", "toc", "content", "reviewSummary")
        for (chainIndex in 0 until chains.length()) {
            val chain = chains.getJSONObject(chainIndex)
            val sourceType = chain.getString("sourceType")
            val hops = chain.getJSONArray("hops")
            probeCheck(hops.length() == expectedHops.size) {
                "$sourceType 链应记录 ${expectedHops.size} 跳，实际 ${hops.length()}"
            }
            for (hopIndex in 0 until hops.length()) {
                val hop = hops.getJSONObject(hopIndex)
                probeCheck(hop.getString("hop") == expectedHops[hopIndex]) {
                    "$sourceType 第 $hopIndex 跳应为 ${expectedHops[hopIndex]}，" +
                        "实际 ${hop.getString("hop")}"
                }
                probeCheck(hop.getJSONArray("requests").length() > 0) {
                    "$sourceType/${hop.getString("hop")} 跳没有到达任何请求"
                }
                probeCheck(hop.getInt("headerRuleEvaluations") > 0) {
                    "$sourceType/${hop.getString("hop")} 跳头规则求值次数应为正"
                }
            }
            val expectedPerHop = expectedHopPaths(sourceType)
            for (hopIndex in 0 until hops.length()) {
                val hop = hops.getJSONObject(hopIndex)
                val hopName = hop.getString("hop")
                val requests = hop.getJSONArray("requests")
                val actualPaths = (0 until requests.length()).map {
                    requests.getJSONObject(it).getString("path")
                }
                // 逐跳按预期顺序核对完整请求路径序列：既不能少、不能多，
                // 也不能重复或走错跳。失败信息只写跳名与路径，不写请求头。
                val expected = expectedPerHop.getValue(hopName)
                probeCheck(actualPaths == expected) {
                    "$sourceType/$hopName 跳请求路径序列不符：预期 $expected，实际 $actualPaths"
                }
                expected.groupingBy { it }.eachCount().forEach { (path, expectedCount) ->
                    val actualCount = actualPaths.count { it == path }
                    probeCheck(actualCount == expectedCount) {
                        "$sourceType/$hopName 跳请求 $path 次数不符：" +
                            "预期 $expectedCount，实际 $actualCount"
                    }
                }
            }
        }
    }

    private fun expectedHopPaths(sourceType: String): Map<String, List<String>> =
        if (sourceType == "rule") {
            mapOf(
                "search" to listOf("/w57/rule/search"),
                "bookInfo" to listOf("/w57/rule/book/1"),
                "toc" to listOf("/w57/rule/toc/1", "/w57/rule/toc/2"),
                "content" to listOf("/w57/rule/chapter/1", "/w57/rule/chapter/1/page2"),
                "reviewSummary" to listOf("/w57/rule/reviewSummary"),
            )
        } else {
            mapOf(
                "search" to listOf("/w57/js/search"),
                "bookInfo" to listOf("/w57/js/book/1"),
                "toc" to listOf("/w57/js/toc/1", "/w57/js/toc/2"),
                "content" to listOf("/w57/js/chapter/1", "/w57/js/chapter/1/page2"),
                "reviewSummary" to listOf("/w57/js/reviewSummary"),
            )
        }

    private fun expectedTocTitles(sourceType: String): List<String> =
        if (sourceType == "rule") {
            listOf("第一章", "第二章", "第三章")
        } else {
            listOf("JS第一章", "JS第二章")
        }

    private fun expectedTocChapterUrls(baseUrl: String, sourceType: String): List<String> =
        if (sourceType == "rule") {
            listOf(
                "$baseUrl/w57/rule/chapter/1",
                "$baseUrl/w57/rule/chapter/2",
                "$baseUrl/w57/rule/chapter/3",
            )
        } else {
            listOf(
                "$baseUrl/w57/js/chapter/1",
                "$baseUrl/w57/js/chapter/2",
            )
        }

    private fun expectedContent(sourceType: String): String =
        if (sourceType == "rule") "规则第一页\n规则第二页" else "JS第一页JS第二页"

    private fun summarize(array: JSONArray): String {
        val count = array.length()
        val shown = (0 until minOf(count, 5)).joinToString("; ") { array.get(it).toString() }
        return if (count > 5) "$shown; ...($count 项)" else shown
    }

    /**
     * 失败记录的内部结构。detail 可保留中文描述与异常类型供代码内部调试，
     * 不得进入报告；写入报告时仅序列化 item（数据类别）与 reason（原因）两个固定代码，
     * RECORD_MISMATCH 时另输出可选字段 fields（仅 differingFields 得到的字段名，
     * 不含任何字段值或其他实际内容）。
     */
    private data class FailureRecord(
        val item: String,
        val reason: String,
        val detail: String,
        val fields: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject {
            val json = JSONObject().put("item", item).put("reason", reason)
            if (reason == REASON_RECORD_MISMATCH && fields.isNotEmpty()) {
                val array = JSONArray()
                fields.forEach { array.put(it) }
                json.put("fields", array)
            }
            return json
        }
    }

    private fun JSONArray.putFailure(record: FailureRecord) {
        put(record.toJson())
    }

    private fun JSONArray.putFailure(item: String, reason: String, detail: String) {
        put(FailureRecord(item, reason, detail).toJson())
    }

    /**
     * 只把内部中文异常消息归类为固定原因代码，不把消息文本或其包含的任何
     * 夹具内容写入报告。只用于归一主流程断言/预检失败的 reason。
     */
    private fun fixedReasonFor(error: Throwable, fallback: String): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("已存在") || message.contains("已有既存") ||
                message.contains("同键冲突") -> REASON_NAME_OCCUPIED
            message.contains("写入后与本次夹具值不一致") -> REASON_WRITE_FAILED
            message.contains("数量不符") || message.contains("应返回 1 条") ||
                message.contains("至少两章") || message.contains("次数不符") ||
                message.contains("序号不连续") -> REASON_COUNT_MISMATCH
            message.contains("读取失败") -> REASON_READ_FAILED
            message.contains("不是字符串") || message.contains("类型为") -> REASON_TYPE_CHANGED
            message.contains("已不存在") || message.contains("当前缺失") ||
                message.contains("缺失") -> REASON_MISSING
            message.contains("runId") || message.contains("本次运行唯一标识") ||
                message.contains("扩展包") -> REASON_INVALID
            message.contains("未归入任何一跳") -> REASON_UNEXPECTED_RECORD
            message.contains("锁不可用") ||
                message.contains("无法取得") && message.contains("锁") ->
                REASON_LOCK_UNAVAILABLE
            message.contains("不一致") || message.contains("不符") ||
                message.contains("已变化") -> REASON_RECORD_MISMATCH
            else -> fallback
        }
    }

    private fun cleanupLabel(step: String, error: Throwable): String =
        "$step: ${error.javaClass.simpleName}"

    private fun safeError(error: Throwable): String =
        if (error is ProbeFailure) error.message ?: "probe-failure" else error.javaClass.simpleName

    private fun probeCheck(condition: Boolean, message: () -> String) {
        if (!condition) throw ProbeFailure(message())
    }

    private fun newRunId(): String = UUID.randomUUID().toString()

    private fun hostForRun(runId: String, chain: Int): String = "$runId-$chain.localhost"

    private class ProbeFailure(message: String) : IllegalStateException(message)

    // ---------------------------------------------------------------------
    // 本地 mock 服务
    // ---------------------------------------------------------------------

    private data class Seen(
        val seq: Int,
        val path: String,
        val query: String,
        val method: String,
        val headers: Map<String, String>,
        val ruleCounterAtServe: Int?,
        val jsCounterAtServe: Int?,
    ) {
        // 服务端返回响应后回填；跨线程读取（测试线程在请求完成后读取）。
        @Volatile
        var httpStatus: Int? = null

        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private inner class ProbeServer(
        val host: String,
        val kind: String,
        private val runId: String,
        private val ruleCounterKey: String,
        private val jsCounterKey: String,
        val fixture: String,
        val fixtureUa: String,
        private val cookieName: String,
        private val cookieValue: String,
        private val bookName: String,
        private val bookAuthor: String,
    ) : NanoHTTPD("127.0.0.1", 0) {

        private val requests: MutableList<Seen> = Collections.synchronizedList(mutableListOf())

        /** 本服务是否已发出设置夹具 Cookie 的搜索响应（跨线程读取）。 */
        @Volatile
        var fixtureCookieSent: Boolean = false
            private set

        val baseUrl: String
            get() = "http://$host:$listeningPort"

        fun requestCount(): Int = synchronized(requests) { requests.size }

        fun requestsSince(index: Int): List<Seen> = synchronized(requests) { requests.drop(index) }

        /**
         * 逐请求展开记录：只写已知夹具常量或脱敏标记，不写任何原始请求头；
         * 非夹具值只记录字段名/原因，不写原值。
         */
        fun toJson(seen: Seen, hop: String, violations: JSONArray): JSONObject {
            val ua = seen.header("user-agent")
            val uaMatches = ua == fixtureUa
            if (!uaMatches) {
                violations.put(
                    violation(
                        ITEM_REQUEST_USER_AGENT,
                        if (ua == null) REASON_MISSING else REASON_NON_FIXTURE,
                    )
                )
            }
            val expectedCookie = "$cookieName=$cookieValue"
            val rawCookie = seen.header("cookie")
            // 只按原始字符串判定：要么没有 Cookie 头（搜索首请求的合法状态），
            // 要么与唯一预期的夹具 Cookie 原串完全一致；其余（包括解析后看似
            // 只剩夹具值、原串仍含其他内容的合并串）一律记违规，绝不先做
            // Map 解析再判定。缺失本身按 null 记录，交由两树分析代理比较，
            // 不在用例里当作夹具违规。
            val cookieAbsent = rawCookie == null
            val cookieExactFixture = rawCookie == expectedCookie
            if (!cookieAbsent && !cookieExactFixture) {
                violations.put(violation(ITEM_REQUEST_COOKIE, REASON_NON_FIXTURE_OR_MERGED))
            } else if (cookieExactFixture && hop == "search") {
                violations.put(violation(ITEM_REQUEST_COOKIE, REASON_PRESENT_ON_FIRST_REQUEST))
            }
            val authorization = seen.header("authorization")
            val expectedAuthorization = "$FIXTURE_AUTHORIZATION_PREFIX-$runId"
            if (authorization != null && authorization != expectedAuthorization) {
                violations.put(violation(ITEM_REQUEST_AUTHORIZATION, REASON_NON_FIXTURE))
            }
            val loginFlag = seen.header("x-w57-login")
            val expectedLoginFlag = "$FIXTURE_X_W57_LOGIN_PREFIX-$runId"
            if (loginFlag != null && loginFlag != expectedLoginFlag) {
                violations.put(violation(ITEM_REQUEST_LOGIN_FLAG, REASON_NON_FIXTURE))
            }
            val fixtureHeaderValue = seen.header("x-w57-fixture")
            val fixtureHeaderMatches = fixtureHeaderValue == fixture
            if (!fixtureHeaderMatches) {
                violations.put(
                    violation(
                        ITEM_REQUEST_FIXTURE_HEADER,
                        if (fixtureHeaderValue == null) REASON_MISSING else REASON_NON_FIXTURE,
                    )
                )
            }
            val evalRaw = seen.header("x-w57-header-eval")
            val evalValue = evalRaw?.toIntOrNull()?.takeIf { it > 0 }
            if (evalValue == null) {
                violations.put(
                    violation(
                        ITEM_REQUEST_EVAL_HEADER,
                        if (evalRaw == null) REASON_MISSING else REASON_INVALID,
                    )
                )
            }
            return JSONObject()
                .put("seq", seen.seq)
                .put("path", seen.path)
                .put("query", seen.query)
                .put("method", seen.method)
                .put("httpStatus", seen.httpStatus ?: JSONObject.NULL)
                .put("userAgent", if (uaMatches) fixtureUa else REDACTED)
                .put("userAgentMatchesFixture", uaMatches)
                .put(
                    "cookie",
                    when {
                        cookieAbsent -> JSONObject.NULL
                        cookieExactFixture -> expectedCookie
                        else -> REDACTED
                    }
                )
                .put("cookieAbsent", cookieAbsent)
                .put("cookieExactFixture", cookieExactFixture)
                .put("cookieMatchesFixture", cookieAbsent || cookieExactFixture)
                .put(
                    "fixtureHeader",
                    when {
                        fixtureHeaderMatches -> fixture
                        fixtureHeaderValue == null -> JSONObject.NULL
                        else -> REDACTED
                    }
                )
                .put("headerRuleEvalObserved", evalValue ?: JSONObject.NULL)
                .put(
                    "loginHeaders",
                    JSONObject()
                        .put("authorization", loginHeaderJson(authorization, "$FIXTURE_AUTHORIZATION_PREFIX-$runId"))
                        .put("x-w57-login", loginHeaderJson(loginFlag, "$FIXTURE_X_W57_LOGIN_PREFIX-$runId"))
                )
                .put("ruleCounterAtServe", seen.ruleCounterAtServe ?: JSONObject.NULL)
                .put("jsCounterAtServe", seen.jsCounterAtServe ?: JSONObject.NULL)
        }

        private fun loginHeaderJson(value: String?, fixtureValue: String): JSONObject =
            JSONObject()
                .put("present", value != null)
                .put("isFixture", value == fixtureValue)
                .put(
                    "value",
                    when {
                        value == null -> JSONObject.NULL
                        value == fixtureValue -> fixtureValue
                        else -> REDACTED
                    }
                )

        private fun violation(item: String, reason: String): JSONObject =
            JSONObject()
                .put("item", item)
                .put("reason", reason)

        override fun serve(session: IHTTPSession): Response {
            val path = session.uri ?: "/"
            val hostHeader = session.headers.entries
                .firstOrNull { it.key.equals("host", ignoreCase = true) }
                ?.value
                ?: "$host:$listeningPort"
            val base = "http://$hostHeader"
            val seen = Seen(
                seq = -1,
                path = path,
                query = session.queryParameterString.orEmpty(),
                method = session.method.name,
                headers = HashMap(session.headers),
                ruleCounterAtServe = if (kind == "rule") {
                    counterSnapshot(ruleCounterKey)
                } else {
                    // 只读本链自己的键：读另一条链的键会把既存 DB 值回填到
                    // 内存，在另一条链的占用检查之前产生写入。
                    null
                },
                jsCounterAtServe = if (kind == "js") {
                    counterSnapshot(jsCounterKey)
                } else {
                    null
                },
            )
            val recorded = synchronized(requests) {
                val item = seen.copy(seq = requests.size)
                requests.add(item)
                item
            }
            val response = if (kind == "rule") serveRule(path, base) else serveJs(path, base)
            recorded.httpStatus = response.status.requestStatus
            return response
        }

        /**
         * 按本轮计数键读取快照；找不到返回 null。只读且不写内存：内存值
         * 只接受 String，其他非空类型返回 null，避免 CacheManager.get 在
         * 内存值不是 String 时回落 DB 并把 DB 值回填内存、覆盖并发写入的
         * 非 String 值；内存为空时用 CacheManager.get(key, true) 只读磁盘。
         */
        private fun counterSnapshot(key: String): Int? =
            runCatching {
                val raw = CacheManager.getFromMemory(key)
                when {
                    raw is String -> raw.toIntOrNull()
                    raw != null -> null
                    else -> CacheManager.get(key, true)?.toIntOrNull()
                }
            }.getOrNull()

        private fun serveRule(path: String, base: String): Response = when (path) {
            "/w57/rule/search" -> html(
                """
                <html><body>
                <article><h2>$bookName</h2><p>$bookAuthor</p>
                <a href="/w57/rule/book/1">详情</a></article>
                </body></html>
                """.trimIndent()
            ).apply {
                addHeader("Set-Cookie", "$cookieName=$cookieValue; Max-Age=3600; Path=/")
                addHeader("Set-Cookie", "$cookieName=$cookieValue; Path=/")
                fixtureCookieSent = true
            }

            "/w57/rule/book/1" -> html(
                """
                <html><body><h1>$bookName</h1><p>$bookAuthor</p>
                <a class="toc" href="/w57/rule/toc/1">目录</a></body></html>
                """.trimIndent()
            )

            "/w57/rule/toc/1" -> html(
                """
                <html><body><ul>
                <li><a href="/w57/rule/chapter/1">第一章</a></li>
                <li><a href="/w57/rule/chapter/2">第二章</a></li>
                </ul><a class="next" href="/w57/rule/toc/2">下一页</a></body></html>
                """.trimIndent()
            )

            "/w57/rule/toc/2" -> html(
                """<html><body><ul><li><a href="/w57/rule/chapter/3">第三章</a></li></ul></body></html>"""
            )

            "/w57/rule/chapter/1" -> html(
                """
                <html><body><div class="content">规则第一页</div>
                <a class="next" href="/w57/rule/chapter/1/page2">下一页</a></body></html>
                """.trimIndent()
            )

            "/w57/rule/chapter/1/page2" -> html(
                """<html><body><div class="content">规则第二页</div></body></html>"""
            )

            "/w57/rule/reviewSummary" -> html(
                """
                <html><body>
                <div class="w57review"><span class="idx">1</span><span class="cnt">2</span></div>
                </body></html>
                """.trimIndent()
            )

            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not-found:$path")
        }

        private fun serveJs(path: String, base: String): Response = when (path) {
            "/w57/js/search" -> json(
                """[{"name":"$bookName","author":"$bookAuthor","bookUrl":"$base/w57/js/book/1"}]"""
            ).apply {
                addHeader("Set-Cookie", "$cookieName=$cookieValue; Max-Age=3600; Path=/")
                addHeader("Set-Cookie", "$cookieName=$cookieValue; Path=/")
                fixtureCookieSent = true
            }

            "/w57/js/book/1" -> json(
                """{"name":"$bookName","author":"$bookAuthor","tocUrl":"$base/w57/js/toc/1"}"""
            )

            "/w57/js/toc/1" -> json(
                """{"chapters":[{"title":"JS第一章","url":"$base/w57/js/chapter/1"}],"next":"$base/w57/js/toc/2"}"""
            )

            "/w57/js/toc/2" -> json(
                """{"chapters":[{"title":"JS第二章","url":"$base/w57/js/chapter/2"}],"next":""}"""
            )

            "/w57/js/chapter/1" -> json(
                """{"content":"JS第一页","next":"$base/w57/js/chapter/1/page2"}"""
            )

            "/w57/js/chapter/1/page2" -> json(
                """{"content":"JS第二页","next":""}"""
            )

            "/w57/js/reviewSummary" -> json(
                """[{"paraIndex":1,"count":2,"paraData":"1"}]"""
            )

            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not-found:$path")
        }

        private fun html(body: String): Response =
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", body)

        private fun json(body: String): Response =
            newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
    }

    private companion object {
        const val REPORT_PREFIX = "w57-header-probe"
        const val COUNTER_RULE_PREFIX = "w57_header_rule_evals_"
        const val COUNTER_JS_PREFIX = "w57_header_js_evals_"
        const val FIXTURE_RULE_PREFIX = "w57-rule-fixture"
        const val FIXTURE_JS_PREFIX = "w57-js-fixture"
        const val UA_RULE = "W57-FIXTURE-UA-RULE/1.0"
        const val UA_JS = "W57-FIXTURE-UA-JS/1.0"
        const val FIXTURE_AUTHORIZATION_PREFIX = "Bearer-W57-FIXTURE-LOGIN-AUTHORIZATION"
        const val FIXTURE_X_W57_LOGIN_PREFIX = "W57-FIXTURE-LOGIN-FLAG"
        const val COOKIE_NAME_RULE = "w57rule_chain"
        const val COOKIE_VALUE_RULE = "w57-fix-cookie-rule"
        const val COOKIE_NAME_JS = "w57js_chain"
        const val COOKIE_VALUE_JS = "w57-fix-cookie-js"
        const val REDACTED = "<redacted-non-fixture>"

        // ---- 失败记录固定代码：item（数据类别） ----
        const val ITEM_PREFLIGHT = "PREFLIGHT"
        const val ITEM_CHAIN = "CHAIN"
        const val ITEM_SELF_CHECK_COUNTER = "SELF_CHECK_COUNTER"
        const val ITEM_SELF_CHECK_COUNTER_DB = "SELF_CHECK_COUNTER_DB"
        const val ITEM_SELF_CHECK_COUNTER_MEMORY = "SELF_CHECK_COUNTER_MEMORY"
        const val ITEM_SOURCE = "SOURCE"
        const val ITEM_BOOK = "BOOK"
        const val ITEM_CHAPTER = "CHAPTER"
        const val ITEM_BOOK_AND_CHAPTER = "BOOK_AND_CHAPTER"
        const val ITEM_LOGIN_HEADER = "LOGIN_HEADER"
        const val ITEM_LOGIN_HEADER_DB = "LOGIN_HEADER_DB"
        const val ITEM_LOGIN_HEADER_MEMORY = "LOGIN_HEADER_MEMORY"
        const val ITEM_COOKIE_DB = "COOKIE_DB"
        const val ITEM_COOKIE_MEMORY = "COOKIE_MEMORY"
        const val ITEM_COOKIE_WEBVIEW = "COOKIE_WEBVIEW"
        const val ITEM_SESSION_COOKIE = "SESSION_COOKIE"
        const val ITEM_HOP_COUNTER_DB = "HOP_COUNTER_DB"
        const val ITEM_HOP_COUNTER_MEMORY = "HOP_COUNTER_MEMORY"
        const val ITEM_MOCK_SERVER = "MOCK_SERVER"
        const val ITEM_SEARCH = "SEARCH"
        const val ITEM_BOOK_INFO = "BOOK_INFO"
        const val ITEM_TOC = "TOC"
        const val ITEM_CONTENT = "CONTENT"
        const val ITEM_REVIEW = "REVIEW_SUMMARY"
        const val ITEM_REQUEST_RECONCILE = "REQUEST_RECONCILE"
        const val ITEM_RESULT_VALIDATION = "RESULT_VALIDATION"
        const val ITEM_REQUEST_USER_AGENT = "REQUEST_USER_AGENT"
        const val ITEM_REQUEST_COOKIE = "REQUEST_COOKIE"
        const val ITEM_REQUEST_AUTHORIZATION = "REQUEST_AUTHORIZATION"
        const val ITEM_REQUEST_LOGIN_FLAG = "REQUEST_X_W57_LOGIN"
        const val ITEM_REQUEST_FIXTURE_HEADER = "REQUEST_X_W57_FIXTURE"
        const val ITEM_REQUEST_EVAL_HEADER = "REQUEST_X_W57_HEADER_EVAL"

        // ---- 失败记录固定代码：reason（原因） ----
        const val REASON_MISSING = "MISSING"
        const val REASON_RECORD_MISMATCH = "RECORD_MISMATCH"
        const val REASON_TYPE_CHANGED = "TYPE_CHANGED"
        const val REASON_EXPIRY_CHANGED = "EXPIRY_CHANGED"
        const val REASON_READ_FAILED = "READ_FAILED"
        const val REASON_WRITE_FAILED = "WRITE_FAILED"
        const val REASON_DELETE_FAILED = "DELETE_FAILED"
        const val REASON_REMAINS_AFTER_DELETE = "REMAINS_AFTER_DELETE"
        const val REASON_NAME_OCCUPIED = "NAME_OCCUPIED"
        const val REASON_COUNT_MISMATCH = "COUNT_MISMATCH"
        const val REASON_STOP_FAILED = "STOP_FAILED"
        const val REASON_LOCK_UNAVAILABLE = "LOCK_UNAVAILABLE"
        const val REASON_SNAPSHOT_MISSING = "SNAPSHOT_MISSING"
        const val REASON_PRE_EXISTING_RECORD = "PRE_EXISTING_RECORD"
        const val REASON_UNEXPECTED_RECORD = "UNEXPECTED_RECORD"
        const val REASON_NULL_VALUE = "NULL_VALUE"
        const val REASON_PREFLIGHT_FAILED = "PREFLIGHT_FAILED"
        const val REASON_CHECK_FAILED = "CHECK_FAILED"
        const val REASON_VALIDATION_FAILED = "VALIDATION_FAILED"
        const val REASON_NON_FIXTURE = "NON_FIXTURE"
        const val REASON_NON_FIXTURE_OR_MERGED = "NON_FIXTURE_OR_MERGED"
        const val REASON_PRESENT_ON_FIRST_REQUEST = "PRESENT_ON_FIRST_REQUEST"
        const val REASON_INVALID = "INVALID"
    }
}
