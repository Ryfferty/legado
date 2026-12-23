package io.legado.app.model.analyzeRule

import android.annotation.SuppressLint
import android.util.Base64
import androidx.annotation.Keep
import androidx.media3.common.MediaItem
import cn.hutool.core.codec.PercentCodec
import cn.hutool.core.net.RFC3986
import cn.hutool.core.util.HexUtil
import com.bumptech.glide.load.model.GlideUrl
import com.google.gson.annotations.SerializedName
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppConst.UA_NAME
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.CacheManager
import io.legado.app.help.ConcurrentRateLimiter
import io.legado.app.help.JsExtensions
import io.legado.app.help.config.AppConfig
import io.legado.app.help.exoplayer.ExoPlayerHelper
import io.legado.app.help.glide.GlideHeaders
import io.legado.app.help.http.BackstageWebView
import io.legado.app.help.http.CookieManager
import io.legado.app.help.http.CookieManager.mergeCookies
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.Cronet
import io.legado.app.help.http.RequestMethod
import io.legado.app.help.http.StrResponse
import io.legado.app.help.http.addHeaders
import io.legado.app.help.http.get
import io.legado.app.help.http.getProxyClient
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.postForm
import io.legado.app.help.http.postJson
import io.legado.app.help.http.postMultipart
import io.legado.app.help.pack.PackRoute
import io.legado.app.help.pack.PackSourceBridge
import io.legado.app.help.pack.PackSourceNetworkContext
import io.legado.app.help.pack.PackUrlRouter
import io.legado.app.help.source.getShareScope
import io.legado.app.help.source.getSharedGlobalStateKey
import io.legado.app.model.Debug
import io.legado.app.model.SharedJsScope
import io.legado.app.utils.EncoderUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.get
import io.legado.app.utils.isJson
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isPackUrl
import io.legado.app.utils.isXml
import io.legado.app.utils.stackTraceStr
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackRuntimeNetwork
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.regex.Pattern
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.max

/**
 * Created by GKF on 2018/1/24.
 * 搜索URL规则解析
 */
@Suppress("unused", "MemberVisibilityCanBePrivate")
@Keep
@SuppressLint("DefaultLocale")
class AnalyzeUrl(
    private val mUrl: String,
    private val key: String? = null,
    private val page: Int? = null,
    private val speakText: String? = null,
    private val speakSpeed: Int? = null,
    private var baseUrl: String = "",
    private val source: BaseSource? = null,
    private val ruleData: RuleDataInterface? = null,
    private val chapter: BookChapter? = null,
    private val readTimeout: Long? = null,
    private val callTimeout: Long? = null,
    private var coroutineContext: CoroutineContext = EmptyCoroutineContext,
    private val headerMapF: Map<String, String>? = null,
    private val hasLoginHeader: Boolean = true,
    private val infoMap: MutableMap<String, String>? = null,
    private val extraParams: Map<String, String>? = null
) : JsExtensions {
    constructor(mUrl: String) : this(mUrl, null)

    var ruleUrl = ""
        private set
    var url: String = ""
        private set
    var type: String? = null
        private set
    val headerMap = LinkedHashMap<String, String>()
    private var body: String? = null
    var urlNoQuery: String = ""
        private set

    /**
     * 总开关开启时在 analyzeUrl() 登记的 pack:// 路由。识别只登记，
     * 不执行包代码、不进入 UrlOption/query 编码；执行发生在
     * getStrResponseAwait()，首次调用才运行包代码。请求头规则不受路由
     * 影响：始终按原版时序先执行，只是结果不进入 pack 分派。
     */
    private var packRoute: PackRoute? = null
    private var encodedForm: String? = null
    private var encodedQuery: String? = null
    private var charset: String? = null
    private var method = RequestMethod.GET
    private var proxy: String? = null
    private var readTimeoutMs: Long? = readTimeout
    private var callTimeoutMs: Long? = callTimeout
    private var urlTimeoutConfigured: Boolean = false
    private var followRedirects: Boolean? = null
    private var retry: Int = 0
    private var useWebView: Boolean = false
    private var webJs: String? = null
    private var bodyJs: String? = null
    private var dnsIp: String? = null
    private val enabledCookieJar = source?.enabledCookieJar == true
    private val domain: String
    private var webViewDelayTime: Long = 0
    private val concurrentRateLimiter = ConcurrentRateLimiter(source)

    // 服务器ID
    var serverID: Long? = null
        private set

    init {
        coroutineContext = coroutineContext.minusKey(ContinuationInterceptor)
        val urlMatcher = paramPattern.matcher(baseUrl)
        if (urlMatcher.find()) baseUrl = baseUrl.substring(0, urlMatcher.start())
        // 纯增量时序：与原版完全一致——先执行请求头规则（header JSON/
        // header JS/登录头），再执行 URL JS 与 URL 分析。任何规则（含只是
        // 暂存/拼接了 pack:// 字面量、最终返回普通 HTTP 的 @js）的 URL JS
        // 读到的 headerMap/source 变量都与未引入 pack:// 前相同。pack://
        // 只影响 analyzeUrl() 的路由登记与请求阶段：命中路由不归一化、不进
        // UrlOption，分派不携带请求头（头规则照常执行但结果不进入调用）。
        applySourceHeaders()
        initUrl()
        val sourceKey = source?.getKey()
        domain = sourceKey?.takeIf { NetworkUtils.getBaseUrl(it) == null }
            ?: NetworkUtils.getSubDomain(url)
    }

    /**
     * 书源 HTTP 头初始化：headerMapF 直接覆盖时只做拷贝，否则执行
     * getHeaderMap（含 header JS 与登录头副作用）。与原版一致在构造期、
     * URL JS 之前执行一次。
     *
     * 批八 D2：仅 JS 求值分支外包「动态头正在求值」护栏（纯拷贝无 JS，
     * 不设置）；时序与原版逐点一致，只多一个 ThreadLocal 标记。头内再
     * engineCall 时由护栏截断递归，不回落 Direct。
     */
    private fun applySourceHeaders() {
        val fixedHeaders = headerMapF
        if (fixedHeaders != null) {
            applyHeaderOverrides(fixedHeaders)
            return
        }
        val sourceKey = source?.let { io.legado.app.help.pack.PackSourceIdentity.of(it) }
        if (sourceKey != null) {
            PackSourceNetworkContext.beginHeaderEvaluation(sourceKey)
        }
        try {
            val evaluated = runScriptWithContext(coroutineContext) {
                source?.getHeaderMap(hasLoginHeader && isLoginHeaderSite(mUrl))
            }
            applyHeaderOverrides(evaluated)
        } finally {
            if (sourceKey != null) {
                PackSourceNetworkContext.endHeaderEvaluation(sourceKey)
            }
        }
    }

    /**
     * 合并初始请求头并提取内部代理选项（上游 #1509 / 41b52cc60）。
     *
     * 键名 trim 后大小写不敏感等于 `proxy` 的项是内部选项而非请求头：
     * 值 trim 后作为代理配置，任何大小写/空白形态的 proxy 键都不会写入
     * [headerMap]，代理地址因此不会作为 `Proxy` 请求头发往目标站。
     * 多个 proxy 键 trim 后取值不一致时抛 [IllegalArgumentException]，
     * 文案固定为 `Conflicting proxy options`，不回显取值（可能含代理凭证）；
     * 取值全为空白视为未配置代理。传入的 map 不被修改。
     *
     * fork 适配：上游把 [proxy] 改为 `val` 并内联在 init 中；fork 的赋值点在
     * 本函数内（批八代理旁载要求 [proxy] 保持 `private var`，由
     * [applySourceHeaders] 的固定头与 JS 求值两个分支汇入此处），故只改本函数。
     */
    private fun applyHeaderOverrides(headers: Map<String, String>?) {
        headers ?: return
        var proxyOption: String? = null
        headers.forEach { (name, value) ->
            if (name.trim().equals("proxy", ignoreCase = true)) {
                // 声明类型为非空 String，但 getHeaderMap() 经 Gson 解析，
                // 书源写成 {"proxy": null} 时仍可能放入 null 值。
                val option = value.orEmpty().trim()
                require(proxyOption == null || proxyOption == option) {
                    "Conflicting proxy options"
                }
                proxyOption = option
            } else {
                headerMap[name] = value
            }
        }
        proxy = proxyOption?.takeIf { it.isNotEmpty() }
    }

    /**
     * 登录头(token/Authorization 等认证信息)只发送给书源同站请求。
     * 封面等资源常托管在第三方 CDN,跨域携带认证头会被对方风控拦截;
     * 与 cookie 的域处理保持同一粒度(按二级域名对齐)。
     * 相对链接按 baseUrl 判定;无法判定域名时保持原有行为(仍附加登录头)。
     * 注意:此处以初始 URL 判定,@js 重写后的跨域跳转不在此保护范围内,
     * 需要跨域携带认证头的场景可经 urlOption headers 显式指定。
     */
    private fun isLoginHeaderSite(url: String): Boolean {
        val source = this.source ?: return true
        val sourceDomain = NetworkUtils.getSubDomainOrNull(source.getKey()) ?: return true
        val target = url.takeIf { it.startsWith("http", true) }
            ?: baseUrl.takeIf { it.isNotBlank() }
            ?: return true
        val targetDomain = NetworkUtils.getSubDomainOrNull(target) ?: return true
        return targetDomain.equals(sourceDomain, ignoreCase = true)
    }

    /**
     * 处理url
     */
    fun initUrl() {
        ruleUrl = mUrl
        //执行@js,<js></js>
        analyzeJs()
        //替换参数
        replaceKeyPageJs()
        //处理URL
        analyzeUrl()
    }

    /**
     * 执行@js,<js></js>
     */
    private fun analyzeJs() {
        var start = 0
        val jsMatcher = AppPattern.JS_PATTERN.matcher(ruleUrl)
        var result = ruleUrl
        while (jsMatcher.find()) {
            if (jsMatcher.start() > start) {
                ruleUrl.substring(start, jsMatcher.start()).trim().let {
                    if (it.isNotEmpty()) {
                        result = it.replace("@result", result)
                    }
                }
            }
            result = evalJS(jsMatcher.group(2) ?: jsMatcher.group(1), result).toString()
            start = jsMatcher.end()
        }
        if (ruleUrl.length > start) {
            ruleUrl.substring(start).trim().let {
                if (it.isNotEmpty()) {
                    result = it.replace("@result", result)
                }
            }
        }
        ruleUrl = result
    }

    /**
     * 替换关键字,页数,JS
     */
    private fun replaceKeyPageJs() { //先替换内嵌规则再替换页数规则，避免内嵌规则中存在大于小于号时，规则被切错
        //js
        if (ruleUrl.contains("{{") && ruleUrl.contains("}}")) {
            val analyze = RuleAnalyzer(ruleUrl) //创建解析
            //替换所有内嵌{{js}}
            val url = analyze.innerRule("{{", "}}") {
                val jsEval = evalJS(it) ?: ""
                when (jsEval) {
                    is String -> jsEval
                    is Double if jsEval % 1.0 == 0.0 -> String.format("%.0f", jsEval)
                    else -> jsEval.toString()
                }
            }
            if (url.isNotEmpty()) ruleUrl = url
        }
        //page
        page?.let {
            val matcher = pagePattern.matcher(ruleUrl)
            while (matcher.find()) {
                val pages = matcher.group(1)!!.split(",")
                ruleUrl = if (page < pages.size) { //pages[pages.size - 1]等同于pages.last()
                    ruleUrl.replace(matcher.group(), pages[page - 1].trim { it <= ' ' })
                } else {
                    ruleUrl.replace(matcher.group(), pages.last().trim { it <= ' ' })
                }
            }
        }
    }

    /**
     * 解析Url
     */
    private fun analyzeUrl() {
        //replaceKeyPageJs已经替换掉额外内容，此处url是基础形式，可以直接切首个‘,’之前字符串。
        val urlMatcher = paramPattern.matcher(ruleUrl)
        val urlNoOption =
            if (urlMatcher.find()) ruleUrl.substring(0, urlMatcher.start()) else ruleUrl
        // pack:// 路由：总开关开启时只登记路由并原样保留 URL，不进入
        // getAbsoluteURL 归一化、UrlOption 与 query 编码，也不执行包代码；
        // 执行推迟到 getStrResponseAwait()。开关关闭时短路跳过，行为不变。
        packRoute = null
        if (urlNoOption.isPackUrl() && PackUrlRouter.isRouteEnabled()) {
            packRoute = PackUrlRouter.parse(
                urlNoOption,
                hasUrlOptionSuffix = urlNoOption.length != ruleUrl.length,
            )
            url = urlNoOption.trim()
            urlNoQuery = url
            return
        }
        // 最终 URL 不是 pack 路由：请求头规则已在构造期按原版时序执行，
        // headerMap（含 header JS/登录头）语义与原版一致。
        url = NetworkUtils.getAbsoluteURL(baseUrl, urlNoOption)
        NetworkUtils.getBaseUrl(url)?.let {
            baseUrl = it
        }
        if (urlNoOption.length != ruleUrl.length) {
            val urlOptionStr = ruleUrl.substring(urlMatcher.end())
            var urlOption = GSONStrict.fromJsonObject<UrlOption>(urlOptionStr).getOrNull()
            if (urlOption == null) {
                urlOption = GSON.fromJsonObject<UrlOption>(urlOptionStr).getOrNull()
                if (urlOption != null) {
                    log("链接参数 JSON 格式不规范，请改为规范格式")
                }
            }
            urlOption?.let { option ->
                option.getMethod()?.let {
                    method = when (it.uppercase()) {
                        "POST" -> RequestMethod.POST
                        "HEAD" -> RequestMethod.HEAD
                        else -> RequestMethod.GET
                    }
                }
                option.getHeaderMap()?.forEach { entry ->
                    headerMap[entry.key.toString()] = entry.value.toString()
                }
                option.getBody()?.let {
                    body = it
                }
                type = option.getType()
                charset = option.getCharset()
                retry = option.getRetry()
                useWebView = option.useWebView()
                webJs = option.getWebJs()
                bodyJs = option.getBodyJs()
                option.getTimeout()?.let {
                    readTimeoutMs = it
                    urlTimeoutConfigured = true
                }
                followRedirects = option.getFollowRedirects()
                dnsIp = option.getDnsIp()
                option.getJs()?.let { jsStr ->
                    evalJS(jsStr, url)?.toString()?.let {
                        url = it
                    }
                }
                serverID = option.getServerID()
                webViewDelayTime = max(0, option.getWebViewDelayTime() ?: 0)
            }
        }
        urlNoQuery = url
        when (method) {
            RequestMethod.POST -> body?.let {
                if (!it.isJson() && !it.isXml() && headerMap["Content-Type"].isNullOrEmpty()) {
                    analyzeFields(it)
                }
            }

            else -> {
                val pos = url.indexOf('?')
                if (pos != -1) {
                    analyzeQuery(url.substring(pos + 1))
                    urlNoQuery = url.substring(0, pos)
                }
            }
        }
    }

    /**
     * 解析QueryMap <key>=<value>
     * name=
     * name=name
     * name=<BASE64> eg name=bmFtZQ==
     */
    private fun analyzeFields(fieldsTxt: String) {
        encodedForm = encodeParams(fieldsTxt, charset, false)
    }

    private fun analyzeQuery(query: String) {
        encodedQuery = encodeParams(query, charset, true)
    }

    private fun encodeParams(params: String, charset: String?, isQuery: Boolean): String {
        val checkEncoded = charset.isNullOrEmpty()
        val charset = when {
            charset.isNullOrEmpty() -> Charsets.UTF_8
            charset == "escape" -> null
            else -> charset(charset)
        }
        if (isQuery && charset != null) {
            if (NetworkUtils.encodedQuery(params)) {
                return params
            }
            return queryEncoder.encode(params, charset)
        }
        val len = params.length
        val sb = StringBuilder()
        var pos = 0
        while (pos <= len) {
            if (sb.isNotEmpty()) {
                sb.append("&")
            }
            var ampOffset = params.indexOf("&", pos)
            if (ampOffset == -1) {
                ampOffset = len
            }
            val eqOffset = params.indexOf("=", pos)
            val key: String
            val value: String?
            if (eqOffset == -1 || eqOffset > ampOffset) {
                key = params.substring(pos, ampOffset)
                value = null
            } else {
                key = params.substring(pos, eqOffset)
                value = params.substring(eqOffset + 1, ampOffset)
            }
            sb.appendEncoded(key, checkEncoded, charset)
            if (value != null) {
                sb.append("=")
                sb.appendEncoded(value, checkEncoded, charset)
            }
            pos = ampOffset + 1
        }
        return sb.toString()
    }

    private fun StringBuilder.appendEncoded(
        value: String,
        checkEncoded: Boolean,
        charset: Charset?
    ) {
        if (checkEncoded && NetworkUtils.encodedForm(value)) {
            append(value)
        } else if (charset == null) {
            append(EncoderUtils.escape(value))
        } else {
            append(URLEncoder.encode(value, charset))
        }
    }


    /**
     * 执行JS
     */
    fun evalJS(jsStr: String, result: Any? = null): Any? {
        val bindings = buildScriptBindings { bindings ->
            bindings["java"] = this
            bindings["baseUrl"] = baseUrl
            bindings["cookie"] = CookieStore
            bindings["cache"] = CacheManager
            bindings["page"] = page
            bindings["key"] = key
            bindings["speakText"] = speakText
            bindings["speakSpeed"] = speakSpeed
            bindings["book"] = ruleData as? Book
            bindings["source"] = source
            bindings["result"] = result
            extraParams?.forEach { (name, value) ->
                bindings[name] = if (name == "page") value.toIntOrNull() ?: value else value
            }
            bindings["infoMap"] = infoMap
        }
        val sharedGlobalStateKey = source?.getSharedGlobalStateKey()
        val sharedScope = source?.getShareScope(coroutineContext)
            ?: SharedJsScope.getCryptoScope(source ?: this, coroutineContext)
        val scope = if (sharedScope == null) {
            RhinoScriptEngine.getRuntimeScope(bindings)
        } else {
            bindings.apply {
                chainTo(sharedScope, sharedGlobalStateKey)
            }
        }
        return RhinoScriptEngine.eval(jsStr, scope, coroutineContext)
    }

    /**
     * 批八 D2 路径 2：AnalyzeUrl 脚本上下文内的 `java.engineCall` 复用本类
     * 已求值的 private proxy/dnsIp 快照，不重跑 getHeaderMap、不新增脚本可
     * 调用的 proxy 参数或公共 getter。头 JS 求值期间（护栏命中）返回
     * PROXY_CONTEXT_UNAVAILABLE——纯 crypto/KV 命令仍成功，HTTP 命令在
     * 原语处显式失败，绝不借递归切回 Direct。
     *
     * 二参入口在 [JsExtensions] 继续委托三参，因此自动命中本 override；
     * 旧三参签名与返回值不变。
     */
    override fun engineCall(pack: String, cmd: String, arg: String?): String? =
        PackSourceBridge.engineCallBlocking(
            pack,
            cmd,
            arg,
            source,
            network = runtimeNetworkSnapshot(),
        )

    private fun runtimeNetworkSnapshot(): PackRuntimeNetwork {
        val sourceKey = source?.let { io.legado.app.help.pack.PackSourceIdentity.of(it) }
        if (PackSourceNetworkContext.isEvaluating(sourceKey)) {
            return PackRuntimeNetwork.Unavailable(
                PackDiagnostic(
                    code = PackErrorCode.PROXY_CONTEXT_UNAVAILABLE,
                    message = "动态头求值中，网络上下文不可用",
                    path = "http.proxy",
                ),
            )
        }
        return PackSourceNetworkContext.fromResolvedProxy(proxy, dnsIp)
    }

    fun put(key: String, value: String): String {
        if (key == "bookName" || key == "title") {
            Debug.log("≡变量 $key 在特定情况下会被覆盖，建议使用其他键名")
        }
        chapter?.putVariable(key, value)
            ?: ruleData?.putVariable(key, value)
        return value
    }

    fun get(key: String): String {
        extraParams?.get(key)?.let { return it }
        when (key) {
            "bookName" -> (ruleData as? Book)?.let {
                return it.name
            }

            "title" -> chapter?.let {
                return it.title
            }
        }
        return chapter?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ruleData?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    /**
     * 访问网站,返回StrResponse
     */
    suspend fun getStrResponseAwait(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
        isTest: Boolean = false,
        skipRateLimit: Boolean = false
    ): StrResponse {
        packRoute?.let { route ->
            // pack:// 一期只做文本路由：调用结果直接作为响应体进入规则链，
            // 不经过 Cookie/登录头/WebView/OkHttp，也不向包传递请求头；
            // 失败显式抛红牌，不静默降级。
            // 批八：把构造期已经求值的 proxy/dnsIp 快照作为调用级网络旁载，
            // 不重跑 getHeaderMap、不改 header→URL JS 时序。
            return StrResponse(
                url,
                PackUrlRouter.dispatch(
                    route,
                    source,
                    network = PackSourceNetworkContext.fromResolvedProxy(proxy, dnsIp),
                ),
            )
        }
        if (type != null) {
            return StrResponse(url, HexUtil.encodeHexStr(getByteArrayAwait()))
        }
        if (skipRateLimit) {
            return executeStrRequest(jsStr, sourceRegex, useWebView, isTest)
        }
        concurrentRateLimiter.withLimit {
            return executeStrRequest(jsStr, sourceRegex, useWebView, isTest)
        }
    }

    private suspend fun executeStrRequest(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
        isTest: Boolean = false
    ): StrResponse {
        setCookie()
        val startTime = System.currentTimeMillis()
        val strResponse: StrResponse
        try {
            if (this.useWebView && useWebView) {
                strResponse = when (method) {
                    RequestMethod.POST -> {
                        val res = getClient().newCallStrResponse(retry) {
                            addHeaders(headerMap)
                            url(urlNoQuery)
                            if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                                postForm(encodedForm ?: "")
                            } else {
                                postJson(body)
                            }
                        }
                        if (shouldReturnRedirectBeforeWebView(followRedirects, res.raw.code)) {
                            res
                        } else {
                            BackstageWebView(
                                url = res.url,
                                html = res.body,
                                tag = source?.getKey(),
                                javaScript = webJs ?: jsStr,
                                sourceRegex = sourceRegex,
                                headerMap = headerMap,
                                delayTime = webViewDelayTime
                            ).getStrResponse()
                        }
                    }

                    else -> BackstageWebView(
                        url = url,
                        tag = source?.getKey(),
                        javaScript = webJs ?: jsStr,
                        sourceRegex = sourceRegex,
                        headerMap = headerMap,
                        delayTime = webViewDelayTime
                    ).getStrResponse()
                }
            } else {
                strResponse = getClient().newCallStrResponse(retry) {
                    addHeaders(headerMap)
                    when (method) {
                        RequestMethod.POST -> {
                            url(urlNoQuery)
                            val contentType = headerMap["Content-Type"]
                            val body = body
                            if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                                postForm(encodedForm ?: "")
                            } else if (!contentType.isNullOrBlank()) {
                                val requestBody = body.toRequestBody(contentType.toMediaType())
                                post(requestBody)
                            } else {
                                postJson(body)
                            }
                        }

                        RequestMethod.HEAD -> {
                            get(urlNoQuery, encodedQuery)
                            head()
                        }

                        else -> get(urlNoQuery, encodedQuery)
                    }
                }.let {
                    val isXml = it.raw.body.contentType()?.toString()
                        ?.matches(AppPattern.xmlContentTypeRegex) == true
                    if (isXml && it.body?.trim()?.startsWith("<?xml", true) == false) {
                        StrResponse(it.raw, "<?xml version=\"1.0\"?>" + it.body)
                    } else if (bodyJs != null) {
                        val body = evalJS(bodyJs!!, it.body).toString()
                        StrResponse(it.raw, body)
                    } else it
                }
            }
            val connectionTime = System.currentTimeMillis() - startTime
            strResponse.putCallTime(connectionTime.toInt())
            return strResponse
        } catch (e: Exception) {
            if (!isTest) {
                throw e
            }
            val errorCode = when (e) {
                is java.net.SocketTimeoutException -> -2  // 超时错误
                is java.net.UnknownHostException -> -3   // 未找到域名
                is java.net.ConnectException -> -4       // 连接被拒绝
                is java.net.SocketException -> -5        // Socket错误（包括连接重置）
                is javax.net.ssl.SSLException -> -6      // SSL证书或握手错误
                is java.io.InterruptedIOException -> {
                    if (e.message?.contains("timeout") == true) {
                        -1  // 超过设定时间
                    } else -7
                }
                else -> -7  // 其它错误
            }
            return StrResponse(url, e.message).apply {
                putCallTime(errorCode)
            }
        }
    }

    @JvmOverloads
    fun getStrResponse(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
    ): StrResponse {
        return runBlocking(coroutineContext) {
            getStrResponseAwait(jsStr, sourceRegex, useWebView)
        }
    }

    /**
     * pack:// 路由一期仅支持文本响应；二进制/上传等绕过 getStrResponseAwait
     * 的出口在此显式红牌，不回落 OkHttp 的 unexpected url。
     */
    private fun checkPackRouteTextOnly() {
        if (packRoute != null) {
            throw IllegalStateException(
                "[PACK_ROUTE_TEXT_ONLY] pack:// 路由当前仅支持文本响应（getStrResponseAwait）"
            )
        }
    }

    /**
     * 访问网站,返回Response
     */
    suspend fun getResponseAwait(): Response {
        checkPackRouteTextOnly()
        concurrentRateLimiter.withLimit {
            setCookie()
            val response = getClient().newCallResponse(retry) {
                addHeaders(headerMap)
                when (method) {
                    RequestMethod.POST -> {
                        url(urlNoQuery)
                        val contentType = headerMap["Content-Type"]
                        val body = body
                        if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                            postForm(encodedForm ?: "")
                        } else if (!contentType.isNullOrBlank()) {
                            val requestBody = body.toRequestBody(contentType.toMediaType())
                            post(requestBody)
                        } else {
                            postJson(body)
                        }
                    }

                    else -> get(urlNoQuery, encodedQuery)
                }
            }
            return response
        }
    }

    /**
     * 返回一个errResponse
     */
    fun getErrResponse(e: Throwable): Response {
        // pack:// 不是合法 HTTP URL，直接构造 Request 会抛出二次异常并掩蔽
        // 原始错误；与 StrResponse 的降级一致改用占位 URL，保留原始异常文本。
        val requestUrl = if (packRoute != null) "http://localhost/" else url
        return Response.Builder()
            .request(Request.Builder().url(requestUrl).build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(500)
            .message(e.message ?: "Error Response")
            .body(e.stackTraceStr.toResponseBody(null))
            .build()
    }

    /**
     * 返回一个errStrResponse
     */
    fun getErrStrResponse(e: Throwable): StrResponse =
        StrResponse(getErrResponse(e), e.stackTraceStr)

    private fun getClient(): OkHttpClient {
        validateDnsIpProxyCompatibility(proxy, dnsIp)
        val client = getProxyClient(proxy)
        if (
            readTimeoutMs == null &&
            callTimeoutMs == null &&
            followRedirects == null &&
            dnsIp == null
        ) {
            return client
        }
        val dnsAddresses = dnsIp?.let(::parseDnsIpAddresses)
        val targetHost = dnsAddresses?.let {
            urlNoQuery.toHttpUrlOrNull()?.host
                ?: throw IllegalArgumentException("dnsIp requires a valid HTTP URL")
        }
        val cronetInterceptor = if (
            urlTimeoutConfigured || followRedirects != null || dnsAddresses != null
        ) {
            Cronet.interceptor
        } else {
            null
        }
        return buildRequestClient(
            baseClient = client,
            readTimeoutMillis = readTimeoutMs,
            callTimeoutMillis = callTimeoutMs,
            followRedirects = followRedirects,
            targetHost = targetHost,
            dnsAddresses = dnsAddresses,
            interceptorToRemove = cronetInterceptor,
        )
    }

    private fun extractHostFromUrl(url: String): String? {
        return AppPattern.domainRegex.find(url)?.groupValues?.getOrNull(1)
    }


    fun getResponse(): Response {
        return runBlocking(coroutineContext) {
            getResponseAwait()
        }
    }

    private fun getByteArrayIfDataUri(): ByteArray? {
        if (!urlNoQuery.startsWith("data:")) {
            return null
        }
        val dataUriFindResult = AppPattern.dataUriRegex.find(urlNoQuery)
        if (dataUriFindResult != null) {
            val dataUriBase64 = dataUriFindResult.groupValues[1]
            val byteArray = Base64.decode(dataUriBase64, Base64.DEFAULT)
            return byteArray
        }
        return null
    }

    /**
     * 访问网站,返回ByteArray
     */
    suspend fun getByteArrayAwait(): ByteArray {
        checkPackRouteTextOnly()
        getByteArrayIfDataUri()?.let {
            return it
        }
        return getResponseAwait().body.bytes()
    }

    fun getByteArray(): ByteArray {
        return runBlocking(coroutineContext) {
            getByteArrayAwait()
        }
    }

    /**
     * 访问网站,返回InputStream
     */
    suspend fun getInputStreamAwait(): InputStream {
        checkPackRouteTextOnly()
        getByteArrayIfDataUri()?.let {
            return ByteArrayInputStream(it)
        }
        return getResponseAwait().body.byteStream()
    }

    fun getInputStream(): InputStream {
        return runBlocking(coroutineContext) {
            getInputStreamAwait()
        }
    }

    /**
     * 上传文件
     */
    suspend fun upload(fileName: String, file: Any, contentType: String): StrResponse {
        checkPackRouteTextOnly()
        return getClient().newCallStrResponse(retry) {
            url(urlNoQuery)
            val bodyMap = GSON.fromJsonObject<HashMap<String, Any>>(body).getOrNull()!!
            bodyMap.forEach { entry ->
                if (entry.value.toString() == "fileRequest") {
                    bodyMap[entry.key] = mapOf(
                        Pair("fileName", fileName),
                        Pair("file", file),
                        Pair("contentType", contentType)
                    )
                }
            }
            postMultipart(type, bodyMap)
        }
    }

    /**
     * 设置cookie 优先级
     * urlOption临时cookie > 数据库cookie
     */
    private fun setCookie() {
        val cookie = kotlin.run {
            /* 每次调用getXX cookieJar已经保存过了
            if (enabledCookieJar) {
                val key = "${domain}_cookieJar"
                CacheManager.getFromMemory(key)?.let {
                    return@run it
                }
            }
            */
            CookieStore.getCookie(domain)
        }
        if (cookie.isNotEmpty()) {
            mergeCookies(cookie, headerMap["Cookie"])?.let {
                headerMap.put("Cookie", it)
            }
        }
        if (enabledCookieJar) {
            headerMap[CookieManager.cookieJarHeader] = "1"
        } else {
            headerMap.remove(CookieManager.cookieJarHeader)
        }
    }

    /**
     * 保存cookieJar中的cookie在访问结束时就保存,不等到下次访问
     */
    private fun saveCookie() {
        //书源启用保存cookie时 添加内存中的cookie到数据库
        if (enabledCookieJar) {
            val key = "${domain}_cookieJar"
            CacheManager.getFromMemory(key)?.let {
                if (it is String) {
                    CookieStore.replaceCookie(domain, it)
                    CacheManager.deleteMemory(key)
                }
            }
        }
    }

    /**
     *获取处理过阅读定义的urlOption和cookie的GlideUrl
     */
    fun getGlideUrl(): GlideUrl {
        checkPackRouteTextOnly()
        setCookie()
        return GlideUrl(url, GlideHeaders(headerMap))
    }

    fun getUserAgent(): String {
        return headerMap.get(UA_NAME, true) ?: AppConfig.userAgent
    }

    fun isPost(): Boolean {
        return method == RequestMethod.POST
    }

    override fun getSource(): BaseSource? {
        return source
    }

    override fun getTag(): String? {
        return source?.getTag()
    }

    companion object {
        val paramPattern: Pattern = Pattern.compile("\\s*,\\s*(?=\\{)")
        private val pagePattern = Pattern.compile("<(.*?)>")
        private val queryEncoder =
            RFC3986.UNRESERVED.orNew(PercentCodec.of("!$%&()*+,/:;=?@[\\]^`{|}"))
        fun AnalyzeUrl.getMediaItem(): MediaItem {
            checkPackRouteTextOnly()
            setCookie()
            return ExoPlayerHelper.createMediaItem(url, headerMap)
        }

    }

    @Keep
    data class UrlOption(
        private var method: String? = null,
        private var charset: String? = null,
        private var headers: Any? = null,
        private var body: Any? = null,
        /**
         * 源Url
         **/
        private var origin: String? = null,
        /**
         * 重试次数
         **/
        private var retry: Int? = null,
        /**
         * 类型
         **/
        private var type: String? = null,
        /**
         * 是否使用webView
         **/
        private var webView: Any? = null,
        /**
         * webView中执行的js
         **/
        private var webJs: String? = null,
        /**
         * 读取超时（毫秒）
         **/
        private var timeout: Any? = null,
        /**
         * 是否跟随重定向
         **/
        private var followRedirects: Any? = null,
        /**
         * 自定义的域名ip
         **/
        @SerializedName(value = "dnsIp", alternate = ["resolveIp"])
        private var dnsIp: String? = null,
        /**
         * 解析完url参数时执行的js
         * 执行结果会赋值给url
         */
        private var js: String? = null,
        /**
         * 得到访问结果后执行的js,对结果进行二次处理
         * 执行结果返回为body
         */
        private var bodyJs: String? = null,
        /**
         * 服务器id
         */
        private var serverID: Long? = null,
        /**
         * webview等待页面加载完毕的延迟时间（毫秒）
         */
        private var webViewDelayTime: Long? = null,
    ) {
        fun setMethod(value: String?) {
            method = if (value.isNullOrBlank()) null else value
        }

        fun getMethod(): String? {
            return method
        }

        fun setCharset(value: String?) {
            charset = if (value.isNullOrBlank()) null else value
        }

        fun getCharset(): String? {
            return charset
        }

        fun setOrigin(value: String?) {
            origin = if (value.isNullOrBlank()) null else value
        }

        fun getOrigin(): String? {
            return origin
        }

        fun setRetry(value: String?) {
            retry = if (value.isNullOrEmpty()) null else value.toIntOrNull()
        }

        fun getRetry(): Int {
            return retry ?: 0
        }

        fun setType(value: String?) {
            type = if (value.isNullOrBlank()) null else value
        }

        fun getType(): String? {
            return type
        }

        fun useWebView(): Boolean {
            return when (webView) {
                null, "", false, "false" -> false
                else -> true
            }
        }

        fun useWebView(boolean: Boolean) {
            webView = if (boolean) true else null
        }

        fun setHeaders(value: String?) {
            headers = if (value.isNullOrBlank()) {
                null
            } else {
                GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
            }
        }

        fun getHeaderMap(): Map<*, *>? {
            return when (val value = headers) {
                is Map<*, *> -> value
                is String -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                else -> null
            }
        }

        fun setBody(value: String?) {
            body = when {
                value.isNullOrBlank() -> null
                value.isJsonObject() -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                value.isJsonArray() -> GSON.fromJsonArray<Map<String, Any>>(value).getOrNull()
                else -> value
            }
        }

        fun getBody(): String? {
            return body?.let {
                it as? String ?: GSON.toJson(it)
            }
        }

        fun setWebJs(value: String?) {
            webJs = if (value.isNullOrBlank()) null else value
        }

        fun getWebJs(): String? {
            return webJs
        }

        fun setTimeout(value: String?) {
            timeout = value
        }

        fun getTimeout(): Long? {
            return parseRequestTimeoutMillis(timeout)
        }

        fun setFollowRedirects(value: String?) {
            followRedirects = value
        }

        fun getFollowRedirects(): Boolean? {
            return parseBooleanOption(followRedirects)
        }

        fun setDnsIp(value: String?) {
            dnsIp = if (value.isNullOrBlank()) null else value.trim()
        }

        fun getDnsIp(): String? {
            return dnsIp
        }

        fun setJs(value: String?) {
            js = if (value.isNullOrBlank()) null else value
        }

        fun getJs(): String? {
            return js
        }

        fun setBodyJs(value: String?) {
            bodyJs = if (value.isNullOrBlank()) null else value
        }

        fun getBodyJs(): String? {
            return bodyJs
        }

        fun setServerID(value: String?) {
            serverID = if (value.isNullOrBlank()) null else value.toLong()
        }

        fun getServerID(): Long? {
            return serverID
        }

        fun setWebViewDelayTime(value: String?) {
            webViewDelayTime = if (value.isNullOrBlank()) null else value.toLong()
        }

        fun getWebViewDelayTime(): Long? {
            return webViewDelayTime
        }
    }

    data class ConcurrentRecord(
        /**
         * 开始访问时间
         */
        var time: Long,
        /**
         * 限制次数
         */
        var accessLimit : Int,
        /**
         * 间隔时间
         */
        var interval : Int,
        /**
         * 正在访问的个数
         */
        var frequency: Int
    )

}
