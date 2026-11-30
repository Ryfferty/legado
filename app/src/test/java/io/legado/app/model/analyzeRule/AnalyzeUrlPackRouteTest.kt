package io.legado.app.model.analyzeRule

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.help.pack.FakePackHostEnvironment
import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackFixtures
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackRoute
import io.legado.app.help.pack.PackSourceIdentity
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.app.help.pack.PackUrlRouter
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackResult
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/**
 * pack:// 路由与 AnalyzeUrl 的集成行为：
 * * 开关开启时路由结果作为文本响应进入既有规则链；
 * * 开关关闭时 URL 分析与请求路径和未引入 pack:// 前完全一致。
 */
class AnalyzeUrlPackRouteTest {

    private lateinit var manager: FakePackManager
    private lateinit var bookSource: BookSource

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-url-route").toFile()
        manager = FakePackManager(listOf(PackFixtures.info()))
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        PackUrlRouter.installSwitchForTest { true }
        bookSource = BookSource(
            bookSourceUrl = "https://example.com/book",
            bookSourceName = "Example",
        )
    }

    @After
    fun tearDown() {
        PackUrlRouter.installSwitchForTest(null)
        PackHost.resetForTest()
    }

    @Test
    fun `pack url response feeds the existing rule chain as text`() {
        manager.resultFactory = { invocation ->
            PackResult.ok(
                invocation.expectedRef.id.value,
                """{"data":[{"name":"书名一"},{"name":"书名二"}]}""",
                1L,
            )
        }
        val analyzeUrl = AnalyzeUrl(
            "pack://demo.pack/source_echo?arg=%7B%22value%22%3A%22hello%22%7D",
            baseUrl = bookSource.bookSourceUrl,
            source = bookSource,
            headerMapF = emptyMap(),
        )
        assertEquals(
            "pack://demo.pack/source_echo?arg=%7B%22value%22%3A%22hello%22%7D",
            analyzeUrl.url,
        )
        val response = runBlocking { analyzeUrl.getStrResponseAwait(useWebView = false) }
        assertEquals("""{"data":[{"name":"书名一"},{"name":"书名二"}]}""", response.body)

        val invocation = manager.lastInvocation!!
        assertEquals(PackEntryPoint.SourceCommand("source_echo"), invocation.entry)
        assertEquals("""{"value":"hello"}""", invocation.argJson)
        val caller = invocation.caller as PackCaller.Source
        assertEquals(PackSourceIdentity.of(bookSource), caller.sourceKey)

        // 响应体进入规则链：JSON 规则直接解析 pack 命令返回的数据
        val analyzeRule = AnalyzeRule(source = bookSource).setContent(response.body)
        assertEquals(listOf("书名一", "书名二"), analyzeRule.getStringList("$.data[*].name"))
    }

    @Test
    fun `switch off keeps the legacy url analysis and request path`() {
        PackUrlRouter.installSwitchForTest { false }
        val rawUrl = "pack://demo.pack/source_echo?arg=%7B%7D"
        val analyzeUrl = AnalyzeUrl(
            rawUrl,
            baseUrl = bookSource.bookSourceUrl,
            source = bookSource,
            headerMapF = emptyMap(),
        )
        // 与原版一致：未知协议经 getAbsoluteURL 原样返回并按普通 GET 解析，
        // 不登记 pack 路由
        assertEquals(rawUrl, analyzeUrl.url)
        assertEquals("pack://demo.pack/source_echo", analyzeUrl.urlNoQuery)
        assertNull(packRouteField(analyzeUrl))

        // 请求仍走网络路径：JVM 上与原版一样无法完成请求（Cookie/数据库
        // 依赖 Android 环境，OkHttp 亦拒绝该 scheme），但包管理器从未被调用
        assertThrows(Exception::class.java) {
            runBlocking { analyzeUrl.getStrResponseAwait(useWebView = false) }
        }
        assertNull(manager.lastInvocation)
    }

    @Test
    fun `non text exits reject pack routes with a red card`() {
        val analyzeUrl = AnalyzeUrl(
            "pack://demo.pack/source_echo",
            source = bookSource,
            headerMapF = emptyMap(),
        )
        assertThrows(IllegalStateException::class.java) {
            runBlocking { analyzeUrl.getByteArrayAwait() }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { analyzeUrl.getInputStreamAwait() }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { analyzeUrl.getResponseAwait() }
        }
        assertThrows(IllegalStateException::class.java) {
            analyzeUrl.getGlideUrl()
        }
        assertNull(manager.lastInvocation)
    }

    @Test
    fun `error responses for pack routes do not mask the original failure`() {
        val analyzeUrl = AnalyzeUrl(
            "pack://demo.pack/source_echo",
            source = bookSource,
            headerMapF = emptyMap(),
        )
        val original = IllegalStateException("[PACK_DISABLED] 扩展包 demo.pack 未启用")
        val response = analyzeUrl.getErrResponse(original)

        assertEquals(500, response.code)
        assertEquals("http://localhost/", response.request.url.toString())
        assertTrue(String(response.body!!.bytes()).contains("[PACK_DISABLED]"))
    }

    @Test
    fun `invalid pack urls surface a red card at dispatch time`() {
        val invalidCommand = AnalyzeUrl(
            "pack://demo.pack/SourceEcho",
            source = bookSource,
            headerMapF = emptyMap(),
        )
        val commandError = assertThrows(IllegalStateException::class.java) {
            runBlocking { invalidCommand.getStrResponseAwait() }
        }
        assertTrue(commandError.message!!.contains("[PACK_ROUTE_INVALID]"))
        assertTrue(commandError.message!!.contains("无效的命令名"))

        val withOptionSuffix = AnalyzeUrl(
            """pack://demo.pack/source_echo,{"webView":true}""",
            source = bookSource,
            headerMapF = emptyMap(),
        )
        val optionError = assertThrows(IllegalStateException::class.java) {
            runBlocking { withOptionSuffix.getStrResponseAwait() }
        }
        assertTrue(optionError.message!!.contains("[PACK_ROUTE_INVALID]"))
        assertTrue(optionError.message!!.contains("URL 选项后缀"))

        assertNull(manager.lastInvocation)
    }

    @Test
    fun `routing reuses the engineCall admission chain`() {
        val notExported = AnalyzeUrl(
            "pack://demo.pack/add?arg=%7B%7D",
            source = bookSource,
            headerMapF = emptyMap(),
        )
        val permissionError = assertThrows(IllegalStateException::class.java) {
            runBlocking { notExported.getStrResponseAwait() }
        }
        assertTrue(permissionError.message!!.contains("[PERMISSION_DENIED]"))
        assertNull(manager.lastInvocation)

        val noSource = AnalyzeUrl(
            "pack://demo.pack/source_echo",
            headerMapF = emptyMap(),
        )
        val sourceError = assertThrows(IllegalStateException::class.java) {
            runBlocking { noSource.getStrResponseAwait() }
        }
        assertTrue(sourceError.message!!.contains("书源或订阅源"))
        assertNull(manager.lastInvocation)
    }

    @Test
    fun `pack url keeps the legacy header initialization order`() {
        // 头规则与原版/开关关闭时一致地在构造期、URL JS 之前执行（终局
        // 复核第 3 轮：pack 路由不再推迟请求头）。分派不携带请求头——
        // PackInvocation 本身没有头通道，headerMap 不会进入包调用；真实
        // BookSource.getHeaderMap 在 JVM 依赖 AppConfig，用探针源规避环境
        // 失败、只验证调用时序。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "pack://demo.pack/source_echo",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertTrue(packRouteField(analyzeUrl) is PackRoute.Command)
    }

    @Test
    fun `switch off keeps the headerMapF copy path unchanged`() {
        PackUrlRouter.installSwitchForTest { false }
        val analyzeUrl = AnalyzeUrl(
            "pack://demo.pack/source_echo",
            baseUrl = bookSource.bookSourceUrl,
            source = bookSource,
            headerMapF = mapOf("X-Direct" to "direct"),
        )
        // 无扩展行为一致性：开关关闭时路由判定恒为 false，headerMapF
        // 拷贝路径与原版一致。
        assertEquals("direct", analyzeUrl.headerMap["X-Direct"])
    }

    @Test
    fun `pack route parse failure still registers the route`() {
        // 带非法 ,{...} 后缀的 pack URL 同样按 pack 路由登记（分派时红牌），
        // 头规则照常按原版时序执行，不会退回 HTTP 头语义。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            """pack://demo.pack/source_echo,{"webView":true}""",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertTrue(packRouteField(analyzeUrl) is PackRoute.Invalid)
    }

    @Test
    fun `js generated pack route keeps the legacy header order`() {
        // 示例书源用 @js:'pack://...' 生成路由（demo.rule-source.json）。
        // 头规则与开关关闭时一致地先执行：pack 分派不携带请求头（调用
        // 协议无头通道），执行头规则不会把书源 Cookie/认证信息带给包。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:'pack://demo.pack/source_echo?arg=%7B%7D'",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertEquals("pack://demo.pack/source_echo?arg=%7B%7D", analyzeUrl.url)
        assertTrue(packRouteField(analyzeUrl) is PackRoute.Command)
    }

    @Test
    fun `js generated normal url still applies source headers`() {
        // 动态 URL 最终不是 pack 路由时，普通 HTTP 的请求头语义必须保留。
        // 规则原文不含 pack:// 字面量，走原版时序（请求头先于 URL JS）。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:'https://example.com/search?q=x'",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertEquals("https://example.com/search?q=x", analyzeUrl.url)
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `plain http url keeps applying source headers at construction`() {
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "https://example.com/search?q=x",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `url js reads the already initialized header map`() {
        // 终局复核探针：普通规则的 URL JS 必须在请求头规则执行之后运行，
        // 规则原文不含 pack:// 时总开关开启也不能改变这一旧时序。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:'https://example.com/search?probe=' + java.getHeaderMap().get('X-Probe')",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("https://example.com/search?probe=applied", analyzeUrl.url)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `url js reads headers supplied by headerMapF`() {
        // 复核探针的 headerMapF 变体：调用方直接给定的请求头同样必须在
        // URL JS 执行前进入 headerMap。
        val analyzeUrl = AnalyzeUrl(
            "@js:'https://example.com/search?probe=' + java.getHeaderMap().get('X-Probe')",
            baseUrl = "https://example.com/book",
            source = BookSource(
                bookSourceUrl = "https://example.com/book",
                bookSourceName = "Example",
            ),
            headerMapF = mapOf("X-Probe" to "from-caller"),
        )
        assertEquals("https://example.com/search?probe=from-caller", analyzeUrl.url)
        assertEquals("from-caller", analyzeUrl.headerMap["X-Probe"])
    }

    @Test
    fun `url js reads variables initialized by the header rule`() {
        // 头规则通过 source.put 初始化的变量必须在 URL JS 执行时已就绪，
        // 与未引入 pack:// 前的执行顺序一致。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:'https://example.com/search?v=' + source.get('probeVar')",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("https://example.com/search?v=ready", analyzeUrl.url)
    }

    @Test
    fun `pack candidate rule that resolves to http still applies source headers`() {
        // 规则文本含 pack:// 字面量、最终 URL 却是普通 HTTP：请求头规则必须
        // 保留，不能因为规则涉及 pack:// 就丢失。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:(function(){var unused='pack://demo.pack/source_echo';" +
                "return 'https://example.com/search?q=x';})()",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertEquals("https://example.com/search?q=x", analyzeUrl.url)
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `pack candidate url js reads the headers during execution`() {
        // 终局复核回归探针（第 3 轮问题 1）：规则原文只是暂存/拼接了
        // pack:// 字面量、URL JS 最终返回普通 HTTP 时，URL JS 执行期间就
        // 必须能读到请求头规则已初始化的 headerMap（原版时序），而不是
        // 构造结束后才补做。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:(function(){var unused='pack://demo.pack/source_echo';" +
                "return 'https://example.com/search?probe=' + " +
                "java.getHeaderMap().get('X-Probe');})()",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("https://example.com/search?probe=applied", analyzeUrl.url)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `pack candidate url js reads header rule variables during execution`() {
        // 同一回归的 source 变量变体：头规则通过 source.put 初始化的变量在
        // pack 候选路径的 URL JS 执行时必须已就绪。
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:(function(){var unused='pack://demo.pack/source_echo';" +
                "return 'https://example.com/search?v=' + source.get('probeVar');})()",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("https://example.com/search?v=ready", analyzeUrl.url)
        assertNull(packRouteField(analyzeUrl))
    }

    @Test
    fun `switch off keeps the legacy header before url js order`() {
        // 复核探针原文：未装包、路由开关关闭时，headerMapF 的 X-Probe
        // 必须在 URL JS 执行时已可读，不能退化为 null。
        PackUrlRouter.installSwitchForTest { false }
        val analyzeUrl = AnalyzeUrl(
            "@js:'https://example.com/search?probe=' + java.getHeaderMap().get('X-Probe')",
            baseUrl = "https://example.com/book",
            source = BookSource(
                bookSourceUrl = "https://example.com/book",
                bookSourceName = "Example",
            ),
            headerMapF = mapOf("X-Probe" to "from-caller"),
        )
        assertEquals("https://example.com/search?probe=from-caller", analyzeUrl.url)
        assertEquals("from-caller", analyzeUrl.headerMap["X-Probe"])
    }

    @Test
    fun `js generated pack route with the switch off keeps legacy headers`() {
        // 总开关关闭时 pack:// 不再是路由，AnalyzeUrl 与原版一致地执行
        // 请求头规则并走普通 URL 分析。
        PackUrlRouter.installSwitchForTest { false }
        val source = HeaderProbeSource()
        val analyzeUrl = AnalyzeUrl(
            "@js:'pack://demo.pack/source_echo'",
            baseUrl = "https://example.com/book",
            source = source,
        )
        assertEquals(1, source.headerMapCalls)
        assertEquals("applied", analyzeUrl.headerMap["X-Probe"])
        assertNull(packRouteField(analyzeUrl))
    }

    /**
     * 请求头探针: 覆盖 getHeaderMap 记录调用次数，避免 JVM 上真实
     * AppConfig/CacheManager 依赖 appCtx 的路径掩盖调用事实。
     */
    private class HeaderProbeSource : BaseSource by BookSource(
        bookSourceUrl = "https://example.com/book",
        bookSourceName = "Example",
    ) {
        var headerMapCalls: Int = 0
            private set
        private val variables = mutableMapOf<String, String>()

        override fun getHeaderMap(hasLoginHeader: Boolean): HashMap<String, String> {
            headerMapCalls++
            put("probeVar", "ready")
            return hashMapOf("X-Probe" to "applied")
        }

        override fun put(key: String, value: String): String {
            variables[key] = value
            return value
        }

        override fun get(key: String): String = variables[key] ?: ""
    }

    private fun packRouteField(analyzeUrl: AnalyzeUrl): Any? {
        return AnalyzeUrl::class.java.getDeclaredField("packRoute").apply {
            isAccessible = true
        }.get(analyzeUrl)
    }
}
