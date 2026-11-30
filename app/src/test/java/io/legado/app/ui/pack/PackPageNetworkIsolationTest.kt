package io.legado.app.ui.pack

import io.legado.pack.api.DomainPattern
import io.legado.pack.api.NetworkPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 包 WebView 页网络隔离机制的纯函数断言(行为断言, 非源码存在性检查):
 * * 三档 `network` 策略生成不同 CSP: none 保持 `connect-src 'none'`;
 *   patterns 为每个声明域展开 http/https/ws/wss(通配端口)并锁死嵌套文档;
 *   open 用显式网络 scheme 而非 `*`;
 * * CSP meta 注入的位置/编码/字节保真——插入点必须在 `<head>` 之后(次选
 *   doctype 之后, 兜底 BOM 后最前), 不得置于 doctype 之前(会触发怪异模式),
 *   不得把 `<header` 当作 `<head`, 不得落在引号内的 `>` 之后(会插进属性值里
 *   失效);
 * * 原始字节逐字节保留(非法 UTF-8/本地 8 位编码不解码重编码), UTF-16 文档
 *   按字符单元对齐插入, BOM 原样保留——注入不改变页面的编码探测行为;
 * * 只有 html/htm 扩展名按 HTML 文档注入。
 *
 * WebView 运行时的设置态(blockNetworkLoads)与 WS 实际允许/拒绝由
 * `PackWebPageNetworkIsolationDeviceTest` 在设备上断言。
 */
class PackPageNetworkIsolationTest {

    private fun allowlist(vararg patterns: String): NetworkPolicy.Allowlist =
        NetworkPolicy.Allowlist(patterns.map { DomainPattern.require(it) })

    private val meta = PackPageNetworkIsolation.cspMetaTag

    @Test
    fun injectsMetaRightAfterHeadOpenTag() {
        val html = "<html><head><title>t</title></head><body></body></html>"
        assertEquals(
            "<html><head>$meta<title>t</title></head><body></body></html>",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun matchesUppercaseHeadAndKeepsItsAttributes() {
        val html = """<HTML><HEAD LANG="EN"><TITLE>t</TITLE></HEAD></HTML>"""
        assertEquals(
            """<HTML><HEAD LANG="EN">$meta<TITLE>t</TITLE></HEAD></HTML>""",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun doesNotTreatHeaderElementAsHead() {
        val html = "<html><header>x</header><head><title>t</title></head></html>"
        assertEquals(
            "<html><header>x</header><head>$meta<title>t</title></head></html>",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun greaterThanInsideQuotedAttributeIsNotTheTagEnd() {
        val html = """<html><head data-x="a>b"><title>t</title></head></html>"""
        assertEquals(
            """<html><head data-x="a>b">$meta<title>t</title></head></html>""",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun fallsBackToAfterDoctypeWhenHeadIsMissing() {
        val html = "<!DOCTYPE html><html><body>hi</body></html>"
        assertEquals(
            "<!DOCTYPE html>$meta<html><body>hi</body></html>",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun lowercaseDoctypeIsMatchedAsFallback() {
        val html = "<!doctype html><html><body>hi</body></html>"
        assertEquals(
            "<!doctype html>$meta<html><body>hi</body></html>",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun prependsAtStartWhenNoHeadAndNoDoctype() {
        val html = "<p>hi</p>"
        assertEquals(
            "$meta<p>hi</p>",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun fallsBackToPrependWhenHeadTagNeverCloses() {
        // `<head ` 后 600 个字符都没有 `>`: 超出闭括号扫描窗口, 回落到最前注入
        val html = "<head " + "x".repeat(600)
        assertEquals(
            "$meta$html",
            PackPageNetworkIsolation.injectCspMeta(html.toByteArray()).decodeToString(),
        )
    }

    @Test
    fun emptyInputYieldsOnlyTheMetaTag() {
        assertEquals(meta, PackPageNetworkIsolation.injectCspMeta(ByteArray(0)).decodeToString())
    }

    @Test
    fun keepsUtf8BomInFrontAndInjectsAfterHead() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val html = "<html><head><title>t</title></head></html>"
        val input = bom + html.toByteArray()
        val output = PackPageNetworkIsolation.injectCspMeta(input)
        assertEquals(3 + html.length + meta.length, output.size)
        assertArrayEquals(bom, output.copyOf(3))
        assertEquals(
            "<html><head>$meta<title>t</title></head></html>",
            output.copyOfRange(3, output.size).decodeToString(),
        )
    }

    @Test
    fun injectsAlignedInUtf16LittleEndian() {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val html = "<html><head><title>t</title></head><body></body></html>"
        val input = bom + html.toByteArray(Charsets.UTF_16LE)
        val output = PackPageNetworkIsolation.injectCspMeta(input)
        assertEquals(
            "<html><head>$meta<title>t</title></head><body></body></html>",
            String(output, 2, output.size - 2, Charsets.UTF_16LE),
        )
    }

    @Test
    fun injectsAlignedInUtf16BigEndian() {
        val bom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        val html = "<html><head><title>t</title></head><body></body></html>"
        val input = bom + html.toByteArray(Charsets.UTF_16BE)
        val output = PackPageNetworkIsolation.injectCspMeta(input)
        assertEquals(
            "<html><head>$meta<title>t</title></head><body></body></html>",
            String(output, 2, output.size - 2, Charsets.UTF_16BE),
        )
    }

    @Test
    fun utf16WithoutBomIsTreatedAsEightBitAndPrepends() {
        // 无 BOM 的 UTF-16 无法识别编码: 按 8 位编码处理(ASCII 的 <head 匹配
        // 不到交错零字节), 走文档最前注入, 原始字节逐字节保留; 该输入本身
        // 已无法被编码探测正确解码, 注入不改变其"已损坏"状态, 网络层防线仍覆盖
        val html = "<html><head><title>t</title></head></html>"
        val input = html.toByteArray(Charsets.UTF_16LE)
        val output = PackPageNetworkIsolation.injectCspMeta(input)
        assertArrayEquals(meta.toByteArray() + input, output)
    }

    @Test
    fun preservesLegacyEightBitBytesVerbatim() {
        // 0xC3 0x28 是非法 UTF-8 序列(GBK/latin1 场景的代表): 注入只做
        // 字节插入, 不解码重编码, 原始字节必须逐字节保留
        val invalid = byteArrayOf(0xC3.toByte(), 0x28.toByte())
        val input = "<html><head><title>".toByteArray() +
            invalid + "</title></head></html>".toByteArray()
        val output = PackPageNetworkIsolation.injectCspMeta(input)
        val expected = "<html><head>$meta<title>".toByteArray() +
            invalid + "</title></head></html>".toByteArray()
        assertArrayEquals(expected, output)
    }

    @Test
    fun isHtmlDocumentAcceptsOnlyHtmlAndHtm() {
        for (name in listOf("page.html", "PAGE.HTM", "a.b.Html", "x.htm")) {
            assertTrue("应按 HTML 文档注入: $name", PackPageNetworkIsolation.isHtmlDocument(name))
        }
        for (name in listOf("a.xhtml", "a.js", "a.css", "html", ".html.bak", "a.html.txt", "")) {
            assertFalse("不应按 HTML 文档注入: $name", PackPageNetworkIsolation.isHtmlDocument(name))
        }
    }

    @Test
    fun cspMetaTagCarriesHostEnforcedConnectSrcNone() {
        val tag = PackPageNetworkIsolation.cspMetaTag
        assertTrue(tag.contains("http-equiv=\"Content-Security-Policy\""))
        assertTrue(tag.contains("content=\"${PackPageNetworkIsolation.CSP_CONNECT_SRC_NONE}\""))
        assertEquals("connect-src 'none'", PackPageNetworkIsolation.CSP_CONNECT_SRC_NONE)
        // meta 必须纯 ASCII: 8 位本地编码(GBK 等)中 ASCII 区间与编码无关
        assertTrue(tag.toByteArray().all { it.toInt() in 0..0x7F })
    }

    @Test
    fun nonePolicyKeepsTheLegacyConnectSrcNone() {
        assertEquals(
            "connect-src 'none'",
            PackPageNetworkIsolation.cspFor(NetworkPolicy.None),
        )
    }

    @Test
    fun allowlistPolicyExpandsEveryPatternIntoHttpHttpsWsAndWss() {
        val csp = PackPageNetworkIsolation.cspFor(
            allowlist("api.example.com", "*.cdn.example.com"),
        )
        assertTrue("必须含 connect-src", csp.contains("connect-src "))
        assertFalse("白名单页面不能沿用 connect-src 'none'", csp.contains("connect-src 'none'"))
        for (host in listOf("api.example.com", "*.cdn.example.com")) {
            for (scheme in listOf("http", "https", "ws", "wss")) {
                assertTrue(
                    "缺少 $scheme://$host 源: $csp",
                    csp.contains("$scheme://$host:*"),
                )
            }
        }
        // 嵌套文档必须关闭: data:/blob: 子文档不继承 connect-src, 会绕过白名单
        assertTrue(csp.contains("frame-src 'none'"))
        assertTrue(csp.contains("object-src 'none'"))
        // 表单 POST 是导航而非 connect 类(不保证经过 shouldOverrideUrlLoading)
        assertTrue(csp.contains("form-action 'none'"))
        // 本地资源仍允许, 网络子资源不在 script/img 等指令里被放行
        assertTrue(csp.contains("script-src 'self' 'unsafe-inline' 'unsafe-eval' file: blob:"))
        assertFalse(csp.contains("script-src https:"))
    }

    @Test
    fun openPolicyUsesExplicitNetworkSchemesInsteadOfStar() {
        val csp = PackPageNetworkIsolation.cspFor(NetworkPolicy.Open("test"))
        assertTrue(csp.contains("connect-src ws: wss: http: https:"))
        assertFalse("不用 * 以避免各版本 WS 通配语义分歧", csp.contains("connect-src *"))
        assertTrue(csp.contains("frame-src 'none'"))
        assertTrue(csp.contains("object-src 'none'"))
    }

    @Test
    fun allowlistCspIsAsciiAndSafeInsideDoubleQuotedMetaAttribute() {
        val csp = PackPageNetworkIsolation.cspFor(allowlist("api.example.com"))
        assertTrue(csp.toByteArray().all { it.toInt() in 0..0x7F })
        assertFalse(csp.contains('"'))
        assertFalse(csp.contains('<'))
        assertFalse(csp.contains('>'))
        val tag = PackPageNetworkIsolation.metaTag(csp)
        assertTrue(tag.contains("content=\"$csp\""))
    }

    @Test
    fun injectsTheGivenPolicyAfterHeadForDeclaredNetworkPages() {
        val csp = PackPageNetworkIsolation.cspFor(allowlist("api.example.com"))
        val html = "<html><head><title>t</title></head><body></body></html>"
        val injected = PackPageNetworkIsolation.injectCspMeta(html.toByteArray(), csp)
            .decodeToString()
        assertEquals(
            "<html><head>${PackPageNetworkIsolation.metaTag(csp)}" +
                "<title>t</title></head><body></body></html>",
            injected,
        )
        assertTrue(injected.contains("wss://api.example.com:*"))
    }
}
