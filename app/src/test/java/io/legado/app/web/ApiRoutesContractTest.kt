package io.legado.app.web

import io.legado.app.help.pack.HostMcpToolNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 改写自上游 f1b17afa0（#1465）的 `ApiRoutesContractTest`。
 * 上游用 `ApiRoutes.requiresToken(uri)` 取代 fork 的 `PROTECTED_*_ROUTES`；fork 保留两者并在此
 * 断言它们一致，同时锁定 `/llms.txt` 只描述 fork 的真实契约（1122/1236、50 个静态工具、稳定令牌）。
 */
class ApiRoutesContractTest {

    private val server = projectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")
    private val handledOutsideDispatch = setOf(
        "/llms.txt",
        "/legacyReviewPage",
        "/backup",
        "/restoreBackup",
        "/searchBook",
    )

    @Test
    fun `HttpServer dispatches every documented route`() {
        ApiRoutes.routes.forEach { route ->
            val dispatched = server.contains("\"${route.path}\" ->")
            val handledEarly = server.contains("uri == \"${route.path}\"")
            assertTrue(
                "HttpServer 缺少分派：${route.path}",
                dispatched || handledEarly,
            )
            assertEquals(route.path in handledOutsideDispatch, handledEarly && !dispatched)
        }
    }

    @Test
    fun `every dispatched path is documented`() {
        val dispatched = Regex("\"(/[A-Za-z0-9_]+)\"\\s*->")
            .findAll(server)
            .map { it.groupValues[1] }
            .toSet()
        val handledEarly = Regex("uri == \"(/[A-Za-z0-9_]+)\"")
            .findAll(server)
            .map { it.groupValues[1] }
            .toSet()
        val documented = ApiRoutes.routes.map { it.path }.toSet()

        assertEquals(emptySet<String>(), (dispatched + handledEarly) - documented)
    }

    @Test
    fun `token protection matches the fork protected route sets`() {
        val protectedWrites = routeSet("PROTECTED_SOURCE_WRITE_ROUTES")
        val protectedReads = routeSet("PROTECTED_HTTP_LOG_READ_ROUTES")
        val token = ApiRoutes.routes
            .filter { it.auth == ApiRoutes.Auth.TOKEN }
            .map { it.path }
            .toSet()
        val strict = ApiRoutes.routes
            .filter { it.auth == ApiRoutes.Auth.STRICT }
            .map { it.path }
            .toSet()

        // 两组 fork 既有受保护集合保持互斥，规模不变
        assertEquals(13, protectedWrites.size)
        assertEquals(4, protectedReads.size)
        assertTrue(protectedWrites.intersect(protectedReads).isEmpty())
        // 三条既有删除路由升级为严格令牌（危险分支先于常规令牌判定）；/deleteBook 原本不在受保护集合，
        // 本次补上（F-01）；两条恢复路由是新增的严格令牌路由
        assertEquals(
            setOf("/deleteBookSources", "/deleteRssSources", "/deleteReplaceRule"),
            protectedWrites.intersect(strict),
        )
        assertFalse("/deleteBook" in protectedWrites)
        // 有效鉴权 =（受保护写集合 − 已升级为严格令牌的路由）∪ 受保护读集合 ∪ 搜索与 JS 书源
        val writeTokenOnly = protectedWrites - strict
        assertEquals(
            writeTokenOnly + protectedReads + setOf("/searchBook", "/saveJsSource"),
            token,
        )
        assertEquals(ApiRoutes.routes.map { it.path }.toSet(), token + strict + ApiRoutes.routes.filter { it.auth == ApiRoutes.Auth.NONE }.map { it.path })
    }

    @Test
    fun `strict token routes are the dangerous posts plus backup export`() {
        val strict = ApiRoutes.routes
            .filter { it.auth == ApiRoutes.Auth.STRICT }
            .map { it.path }
            .toSet()

        assertEquals(WebDangerousOps.dangerousPostRoutes + "/backup", strict)
        strict.forEach { path ->
            assertTrue("strict route must be marked: $path", ApiRoutes.requiresStrictToken(path))
        }
        assertFalse(ApiRoutes.requiresStrictToken("/getBookshelf"))
        assertFalse(ApiRoutes.requiresToken("/getBookshelf"))
        assertFalse(ApiRoutes.requiresToken("/llms.txt"))
        assertTrue(ApiRoutes.requiresToken("/saveBookSource"))
    }

    @Test
    fun `dangerous routes are explicitly marked`() {
        val dangerous = ApiRoutes.routes.filter { it.dangerous }.map { it.path }.toSet()
        val expected = setOf(
            "/deleteBook",
            "/deleteBookSources",
            "/deleteRssSources",
            "/deleteReplaceRule",
            "/restoreBackup",
            "/restoreBackupFromUrl",
        )

        assertEquals(expected, dangerous)
        assertEquals(expected, WebDangerousOps.dangerousPostRoutes)
    }

    @Test
    fun `routes behind the dangerous switch are marked and match the guard`() {
        val gated = ApiRoutes.routes
            .filter { it.requiresDangerousOps }
            .map { it.path }
            .toSet()

        assertEquals(
            setOf(
                "/backup",
                "/restoreBackup",
                "/restoreBackupFromUrl",
                "/deleteBook",
                "/deleteBookSources",
                "/deleteRssSources",
                "/deleteReplaceRule",
            ),
            gated,
        )
        assertEquals(gated, WebDangerousOps.switchGatedRoutes)
        gated.forEach { path -> assertTrue(ApiRoutes.requiresDangerousOps(path)) }
        // 覆盖式导入不是独立路由，由 /saveBookSources 的 mode 参数触发
        assertFalse(ApiRoutes.requiresDangerousOps("/saveBookSources"))
    }

    @Test
    fun `every route keeps the method the server dispatches it with`() {
        ApiRoutes.routes.filter { it.method == ApiRoutes.Method.POST }.forEach { route ->
            // /restoreBackup 读取原始 zip，走 `if (uri == ...)` 而不是 when 分派
            val expected = if (route.path == "/restoreBackup") {
                "if (uri == \"/restoreBackup\")"
            } else {
                "\"${route.path}\" ->"
            }
            assertTrue("POST 路由必须在 POST 分派中：${route.path}", server.contains(expected))
        }
        ApiRoutes.routes.filter { it.method == ApiRoutes.Method.GET }.forEach { route ->
            val expected = if (route.path in handledOutsideDispatch) {
                "uri == \"${route.path}\""
            } else {
                "\"${route.path}\" ->"
            }
            assertTrue("GET 路由必须在 GET 分派中：${route.path}", server.contains(expected))
        }
    }

    @Test
    fun `route paths are unique`() {
        val paths = ApiRoutes.routes.map { it.path }

        assertEquals(paths.size, paths.toSet().size)
        assertEquals(45, paths.size)
    }

    @Test
    fun `llms txt documents every route and the fork connection facts`() {
        val text = ApiRoutes.renderLlmsTxt(tokenRequired = true, webPort = 1122, mcpPort = 1236, mcpIdleTimeoutMinutes = 30)

        ApiRoutes.routes.forEach { route ->
            assertTrue("llms.txt 缺少 ${route.path}", text.contains(route.path))
        }
        assertTrue(text.contains("X-Legado-Token"))
        assertTrue(text.contains(":1122"))
        assertTrue(text.contains(":1236/mcp"))
        assertTrue(text.contains("当前「访问令牌保护」已开启"))
        assertTrue(text.contains("30 分钟后停止"))
        assertTrue(text.contains("危险开关"))
    }

    @Test
    fun `llms txt follows the configured ports and protection state`() {
        val text = ApiRoutes.renderLlmsTxt(
            tokenRequired = false,
            webPort = 8080,
            mcpPort = 9000,
            mcpIdleTimeoutMinutes = 0,
        )

        assertTrue(text.contains(":8080"))
        assertTrue(text.contains(":9000/mcp"))
        assertFalse(text.contains(":1122"))
        assertFalse(text.contains(":1236"))
        assertTrue(text.contains("当前「访问令牌保护」已关闭"))
        assertTrue(text.contains("已设为常驻（0）"))
    }

    @Test
    fun `llms txt lists the fifty host tools by group and appends pack tools`() {
        val text = ApiRoutes.renderLlmsTxt(
            tokenRequired = true,
            webPort = 1122,
            mcpPort = 1236,
            mcpIdleTimeoutMinutes = 30,
            packTools = listOf(
                ApiRoutes.PackToolDoc("zeta.pack", "z_tool", "", isWrite = true),
                ApiRoutes.PackToolDoc("alpha.pack", "a_tool", "", isWrite = false),
            ),
        )

        assertEquals(50, HostMcpToolNames.RESERVED.size)
        assertTrue(text.contains("宿主静态工具共 50 个"))
        HostMcpToolNames.RESERVED.forEach { name ->
            assertTrue("llms.txt 缺少宿主工具 $name", text.contains("`${name}`"))
        }
        // 分组计数与 HostMcpToolNames 一致
        assertTrue(text.contains("内置书源 / Cookie / 调试工具（17）"))
        assertTrue(text.contains("扩展包管理工具（9）"))
        assertTrue(text.contains("只读诊断工具（13）"))
        assertTrue(text.contains("控制工具（仅当访问令牌保护开启且令牌匹配的请求可用）（10）"))
        assertTrue(text.contains("执行工具（1）"))
        assertTrue(text.contains("`a_tool`（扩展包 `alpha.pack`，读）"))
        assertTrue(text.contains("`z_tool`（扩展包 `zeta.pack`，写）"))
        assertTrue(text.indexOf("`a_tool`") < text.indexOf("`z_tool`"))
    }

    @Test
    fun `llms txt never leaks the upstream token model or tool counts`() {
        val text = ApiRoutes.renderLlmsTxt(tokenRequired = true, webPort = 1122, mcpPort = 1236, mcpIdleTimeoutMinutes = 30)

        listOf(
            "api_token.txt",
            "每次启动自动轮换",
            "自动轮换时",
            "留空则每次启动",
            "Keystore",
            "手动访问令牌",
            "复制当前令牌",
            "13 个",
            "26 个",
            "1234",
        ).forEach { forbidden ->
            assertFalse("llms.txt 不得包含上游文案：$forbidden", text.contains(forbidden))
        }
        // fork 的稳定令牌契约
        assertTrue(text.contains("覆盖安装、重启后保持不变"))
    }

    @Test
    fun `llms txt documents the body limits and the dangerous switch default`() {
        val text = ApiRoutes.renderLlmsTxt(tokenRequired = true, webPort = 1122, mcpPort = 1236, mcpIdleTimeoutMinutes = 30)

        assertTrue(text.contains("JSON 接口 32MB"))
        assertTrue(text.contains("`/addLocalBook` 512MB"))
        assertTrue(text.contains("`/saveJsSource` 1MiB"))
        assertTrue(text.contains("`/restoreBackup` 512MB"))
        assertTrue(text.contains("不支持 `Transfer-Encoding`"))
        assertTrue(text.contains("默认开启"))
    }

    /** 从 HttpServer 源码里解析 `private val NAME = setOf("...", ...)` */
    private fun routeSet(name: String): Set<String> {
        val block = server.substringAfter("private val $name = setOf(")
            .substringBefore(')')
        return Regex("\"(/[A-Za-z0-9_]+)\"").findAll(block).map { it.groupValues[1] }.toSet()
    }

    private fun projectFile(path: String): String {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val repositoryRoot = generateSequence(userDirectory) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(repositoryRoot) { "Repository root not found from $userDirectory" }
        val file = File(repositoryRoot, path)
        require(file.isFile) { "Project file not found: $file" }
        return file.readText().replace("\r\n", "\n")
    }
}
