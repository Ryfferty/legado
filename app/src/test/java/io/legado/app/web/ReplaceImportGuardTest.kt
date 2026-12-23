package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 改写自上游 f1b17afa0（#1465）的 `ReplaceImportGuardTest`。
 * 上游版本以 `ApiRoutes.requiresToken(uri)` 为锚点；fork 保留自己的
 * `PROTECTED_SOURCE_WRITE_ROUTES` / `PROTECTED_HTTP_LOG_READ_ROUTES` 字面锚点，
 * 这里按 fork 的实际实现重新锚定（只做单行断言与索引比较，不依赖缩进）。
 */
class ReplaceImportGuardTest {

    @Test
    fun `saveBookSources parses body before checking replace mode`() {
        val server = server()
        val parseIndex = server.indexOf("session.parseBody(files)")
        val guardIndex = server.indexOf("WebDangerousOps.replaceImportError(")

        assertTrue(parseIndex >= 0)
        assertTrue(guardIndex > parseIndex)
        assertTrue(server.contains("BookSourceController.saveSources("))
        // 调用点把 replace 标志传给控制器（紧跟 postData 之后），而不是在路由里写死
        val call = server.indexOf("BookSourceController.saveSources(")
        val flag = server.indexOf("replaceImport,", call)
        assertTrue(flag > call)
        assertTrue(flag - call < 160)
    }

    @Test
    fun `cheap token check runs before reading the body`() {
        val server = server()
        val protectedCheck = server.indexOf("uri in PROTECTED_SOURCE_WRITE_ROUTES")
        val dangerousCheck = server.indexOf("uri in WebDangerousOps.dangerousPostRoutes")
        val parseIndex = server.indexOf("session.parseBody(files)")

        assertTrue(protectedCheck >= 0)
        assertTrue(dangerousCheck >= 0)
        assertTrue(parseIndex >= 0)
        assertTrue(protectedCheck < parseIndex)
        assertTrue(dangerousCheck < parseIndex)
        // 严格令牌（危险路由）在常规令牌之前判定
        assertTrue(dangerousCheck < protectedCheck)
        assertTrue(server.contains("PostBodyGuard.check("))
        assertTrue(server.contains("bodySize"))
    }

    @Test
    fun `strict token is independent of the protection switch`() {
        val server = server()
        val strict = server.indexOf("private fun hasValidTokenStrict(headers: Map<String, String>): Boolean")
        assertTrue(strict >= 0)
        val body = server.substring(strict, minOf(server.length, strict + 400))
        assertTrue(body.contains("AppConfig.jsSourceApiToken,"))
        // 第三个实参恒为 true：不受「访问令牌保护」开关影响
        assertTrue(body.contains("true,"))
        assertFalse(body.contains("jsSourceApiTokenRequired"))
    }

    @Test
    fun `replace mode is computed once and reused`() {
        val server = server()
        assertEquals(1, server.split("isReplaceImport(session)").size - 1)
        assertEquals(1, server.split("BookSourceImport.isReplace(").size - 1)
    }

    @Test
    fun `default merge import keeps the per item behaviour`() {
        val controller = projectFile(
            "app/src/main/java/io/legado/app/api/controller/BookSourceController.kt"
        )
        assertTrue(controller.contains("fun saveSources(postData: String?, replace: Boolean = false)"))
        assertTrue(controller.contains("okSources.forEach { appDb.bookSourceDao.insert(it) }"))
        assertTrue(controller.contains("SourceHelp.replaceBookSources(okSources)"))
        val reject = controller.indexOf("没有可导入的书源（名称和 URL 不能为空）")
        val success = controller.indexOf("ReturnData().setData(okSources)")
        assertTrue(reject >= 0)
        assertTrue(success > reject)
        // 全部条目非法时必须先报错，不能返回成功的空数组
        assertEquals(1, controller.split("ReturnData().setData(okSources)").size - 1)
    }

    private fun server(): String =
        projectFile("app/src/main/java/io/legado/app/web/HttpServer.kt")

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
