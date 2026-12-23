package io.legado.app.web

import io.legado.app.api.ReturnData

/**
 * Web 危险操作的访问判定（纯逻辑，便于对「令牌 × 危险开关」矩阵做单元测试）。
 *
 * 移植自上游 f1b17afa0（#1465）的 `postEarlyError` / `postGuardError`，按 fork 决策适配：
 * - 无论「访问令牌保护」是否开启，这些接口都必须携带正确令牌（严格令牌）；
 * - 还必须开启「危险操作开关」（`AppConfig.webDangerousOps`，fork 默认开启，决策 D2）；
 * - fork 在上游六条路由之外，把导出整库备份的 `GET /backup` 也接入危险开关：
 *   备份包内含 Cookie、WebDAV 口令等凭据，导出与恢复、删除同级对待。
 */
internal object WebDangerousOps {

    const val TOKEN_ERROR = "危险操作必须携带正确的访问令牌（不受访问令牌保护开关影响）"
    const val SWITCH_ERROR = "危险操作开关未开启（设置 → 其它设置 → 危险操作开关）"
    const val REPLACE_TOKEN_ERROR = "覆盖式导入必须携带正确的访问令牌（不受访问令牌保护开关影响）"
    const val REPLACE_SWITCH_ERROR = "覆盖式导入需要开启危险操作开关（设置 → 其它设置 → 危险操作开关）"

    /** 严格令牌 + 危险开关的 POST 路由：四条删除 + 两条恢复 */
    val dangerousPostRoutes: Set<String> = setOf(
        "/deleteBook",
        "/deleteBookSources",
        "/deleteRssSources",
        "/deleteReplaceRule",
        "/restoreBackup",
        "/restoreBackupFromUrl",
    )

    /** 所有受危险开关保护的路由（含 GET /backup 导出） */
    val switchGatedRoutes: Set<String> = dangerousPostRoutes + "/backup"

    /** 删除/恢复类危险路由：先令牌后开关，两者任一不满足即拒绝 */
    fun dangerousRouteError(
        tokenValid: Boolean,
        dangerousOpsEnabled: Boolean,
    ): ReturnData? = when {
        !tokenValid -> ReturnData().setErrorMsg(TOKEN_ERROR)
        !dangerousOpsEnabled -> ReturnData().setErrorMsg(SWITCH_ERROR)
        else -> null
    }

    /** 覆盖式导入（`/saveBookSources?mode=replace`）：同样的两道闸，文案点明是覆盖式导入 */
    fun replaceImportError(
        tokenValid: Boolean,
        dangerousOpsEnabled: Boolean,
    ): ReturnData? = when {
        !tokenValid -> ReturnData().setErrorMsg(REPLACE_TOKEN_ERROR)
        !dangerousOpsEnabled -> ReturnData().setErrorMsg(REPLACE_SWITCH_ERROR)
        else -> null
    }

    /** `/backup` 导出：严格令牌 + 危险开关 */
    fun backupExportError(
        tokenValid: Boolean,
        dangerousOpsEnabled: Boolean,
    ): ReturnData? = when {
        !tokenValid -> ReturnData().setErrorMsg(BACKUP_TOKEN_ERROR)
        !dangerousOpsEnabled -> ReturnData().setErrorMsg(BACKUP_SWITCH_ERROR)
        else -> null
    }

    const val BACKUP_TOKEN_ERROR = "备份接口必须携带正确的访问令牌"
    const val BACKUP_SWITCH_ERROR = "导出备份需要开启危险操作开关（设置 → 其它设置 → 危险操作开关）"
}
