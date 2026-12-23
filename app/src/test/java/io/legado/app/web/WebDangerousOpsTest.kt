package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「严格令牌 × 危险开关」判定矩阵（纯逻辑）。
 * 上游把这段逻辑内联在 `HttpServer.postEarlyError/postGuardError`，fork 抽成可单测的纯函数。
 */
class WebDangerousOpsTest {

    @Test
    fun `dangerous routes require the token first and then the switch`() {
        // 未带正确令牌：无论开关状态一律拒绝（且原因是令牌，不是开关）
        assertEquals(WebDangerousOps.TOKEN_ERROR, WebDangerousOps.dangerousRouteError(false, true)?.errorMsg)
        assertEquals(WebDangerousOps.TOKEN_ERROR, WebDangerousOps.dangerousRouteError(false, false)?.errorMsg)
        // 令牌正确但危险开关关闭：被开关拒绝
        assertEquals(WebDangerousOps.SWITCH_ERROR, WebDangerousOps.dangerousRouteError(true, false)?.errorMsg)
        // 令牌正确且开关开启：放行
        assertNull(WebDangerousOps.dangerousRouteError(true, true))
    }

    @Test
    fun `replace import is gated the same way with its own wording`() {
        assertEquals(WebDangerousOps.REPLACE_TOKEN_ERROR, WebDangerousOps.replaceImportError(false, true)?.errorMsg)
        assertEquals(WebDangerousOps.REPLACE_TOKEN_ERROR, WebDangerousOps.replaceImportError(false, false)?.errorMsg)
        assertEquals(WebDangerousOps.REPLACE_SWITCH_ERROR, WebDangerousOps.replaceImportError(true, false)?.errorMsg)
        assertNull(WebDangerousOps.replaceImportError(true, true))
    }

    @Test
    fun `backup export needs the strict token and the switch`() {
        assertEquals(WebDangerousOps.BACKUP_TOKEN_ERROR, WebDangerousOps.backupExportError(false, true)?.errorMsg)
        assertEquals(WebDangerousOps.BACKUP_TOKEN_ERROR, WebDangerousOps.backupExportError(false, false)?.errorMsg)
        assertEquals(WebDangerousOps.BACKUP_SWITCH_ERROR, WebDangerousOps.backupExportError(true, false)?.errorMsg)
        assertNull(WebDangerousOps.backupExportError(true, true))
    }

    @Test
    fun `the four deletions and both restores are the dangerous posts`() {
        assertEquals(
            setOf(
                "/deleteBook",
                "/deleteBookSources",
                "/deleteRssSources",
                "/deleteReplaceRule",
                "/restoreBackup",
                "/restoreBackupFromUrl",
            ),
            WebDangerousOps.dangerousPostRoutes,
        )
        assertEquals(WebDangerousOps.dangerousPostRoutes + "/backup", WebDangerousOps.switchGatedRoutes)
        // 既有只读接口与普通写接口不因本次移植扩大保护范围（决策 D6）
        listOf(
            "/getBookshelf",
            "/saveBook",
            "/saveBookProgress",
            "/saveReadConfig",
            "/addLocalBook",
            "/saveBookSources",
        ).forEach { path ->
            assertFalsePath(path)
        }
    }

    @Test
    fun `rejections are explicit failures never silent successes`() {
        listOf(
            WebDangerousOps.dangerousRouteError(false, true),
            WebDangerousOps.dangerousRouteError(true, false),
            WebDangerousOps.replaceImportError(false, true),
            WebDangerousOps.replaceImportError(true, false),
            WebDangerousOps.backupExportError(false, true),
            WebDangerousOps.backupExportError(true, false),
        ).forEach { rejection ->
            requireNotNull(rejection)
            assertEquals(false, rejection.isSuccess)
            assertEquals(true, rejection.errorMsg.isNotBlank())
            assertNull(rejection.data)
        }
    }

    private fun assertFalsePath(path: String) {
        check(path !in WebDangerousOps.dangerousPostRoutes && path !in WebDangerousOps.switchGatedRoutes) {
            "$path 不应被列为危险路由"
        }
    }
}
