package io.legado.app.web

import io.legado.app.help.pack.HostMcpToolNames

/**
 * Web 服务对外接口的契约表（方法、路径、参数、鉴权、是否危险操作）。
 *
 * 移植自上游 f1b17afa0（#1465）的 `ApiRoutes`，按 fork 适配：
 * - 鉴权分三档：[Auth.NONE]、[Auth.TOKEN]（跟随「访问令牌保护」开关）、
 *   [Auth.STRICT]（无论开关都必须携带正确令牌）；
 * - [Route.requiresDangerousOps] 标出受「危险操作开关」保护的路由，与 [WebDangerousOps] 一致；
 * - `GET /llms.txt` 由本表与 fork 真实的端口、MCP 工具清单生成（见 [renderLlmsTxt]），
 *   只描述 fork 的稳定 `X-Legado-Token` 令牌，不包含上游的自动轮换、外置令牌文件等文案。
 *
 * 这里只描述「契约」，实际执行仍由 `HttpServer` 分派；`ApiRoutesContractTest` 保证两边不漂移。
 */
object ApiRoutes {

    enum class Method { GET, POST }

    /** 鉴权要求。TOKEN 表示必须提供 `X-Legado-Token`（保护开关开启时）；STRICT 表示无论开关都必须提供。 */
    enum class Auth { NONE, TOKEN, STRICT }

    data class Param(
        val name: String,
        val required: Boolean,
        val description: String,
    )

    data class Route(
        val method: Method,
        val path: String,
        val summary: String,
        val params: List<Param> = emptyList(),
        val auth: Auth = Auth.NONE,
        /** 会删除或覆盖数据的接口 */
        val dangerous: Boolean = false,
        /** 需要开启「危险操作开关」 */
        val requiresDangerousOps: Boolean = false,
    )

    /** `/llms.txt` 中列出的动态扩展包 MCP 工具 */
    data class PackToolDoc(
        val packId: String,
        val name: String,
        val description: String,
        val isWrite: Boolean,
    )

    private fun required(name: String, description: String) = Param(name, true, description)

    private fun optional(name: String, description: String) = Param(name, false, description)

    private val sourceUrl = required("url", "书源地址，即 bookSourceUrl")

    val routes: List<Route> = listOf(
        // ---- 文档 ----
        Route(
            method = Method.GET,
            path = "/llms.txt",
            summary = "本文件：接口说明（纯文本）",
        ),

        // ---- 阅读 ----
        Route(
            method = Method.GET,
            path = "/getBookshelf",
            summary = "获取书架列表（含阅读进度）",
        ),
        Route(
            method = Method.GET,
            path = "/searchBook",
            summary = "多源搜索书籍（同步等待，超时返回部分结果）",
            params = listOf(
                required("key", "搜索关键词"),
                optional("limit", "返回条数上限，默认 100"),
                optional("timeoutSec", "超时秒数，默认 40，范围 10-120"),
                optional("threadCount", "并发书源数，默认 6，范围 1-16"),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getChapterList",
            summary = "获取某本书的目录",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.GET,
            path = "/refreshToc",
            summary = "刷新某本书的目录（走网络）",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.GET,
            path = "/getBookContent",
            summary = "获取章节正文",
            params = listOf(
                sourceUrl,
                required("index", "章节在目录中的下标"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/cover",
            summary = "获取封面图（PNG）",
            params = listOf(
                required("path", "书籍在设备上的封面路径"),
                optional("width", "期望宽度，默认 640"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/image",
            summary = "获取正文内图片",
            params = listOf(
                sourceUrl,
                optional("path", "图片原始地址或缓存路径"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/getReadConfig",
            summary = "获取网页阅读配置",
        ),
        Route(
            method = Method.POST,
            path = "/saveBook",
            summary = "加入书架 / 保存书籍信息",
            params = listOf(required("postData", "Book JSON")),
        ),
        Route(
            method = Method.POST,
            path = "/saveBookProgress",
            summary = "保存阅读进度",
            params = listOf(required("postData", "BookProgress JSON")),
        ),
        Route(
            method = Method.POST,
            path = "/deleteBook",
            summary = "从书架删除书籍",
            params = listOf(required("postData", "Book JSON")),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/addLocalBook",
            summary = "导入本地书籍（multipart 文件）",
        ),
        Route(
            method = Method.POST,
            path = "/saveReadConfig",
            summary = "保存网页阅读配置",
            params = listOf(required("postData", "配置 JSON")),
        ),

        // ---- 书源 ----
        Route(
            method = Method.GET,
            path = "/getBookSources",
            summary = "获取全部书源",
        ),
        Route(
            method = Method.GET,
            path = "/getBookSource",
            summary = "获取单个书源",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.POST,
            path = "/saveBookSource",
            summary = "保存单个书源",
            params = listOf(required("postData", "BookSource JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveBookSources",
            summary = "批量保存书源（导入）；mode=replace 为覆盖式导入",
            params = listOf(
                required("postData", "BookSource JSON 数组（请求体上限 32MB）"),
                optional(
                    "mode",
                    "（query 或表单字段，query 优先）merge（默认）或 replace（先清空再导入，需危险开关）"
                ),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveJsSource",
            summary = "保存纯 JavaScript 单文件书源",
            params = listOf(
                required("postData", "JS 脚本原文"),
                optional("openedSourceUrl", "正在编辑的书源地址，用于保留排序/分组"),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteBookSources",
            summary = "批量删除书源",
            params = listOf(required("postData", "BookSource JSON 数组")),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.GET,
            path = "/getBookSourcesForManagement",
            summary = "获取书源管理页数据",
            params = listOf(optional("urls", "只取指定书源，逗号分隔")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/startBookSourceCheck",
            summary = "开始批量校验书源",
            params = listOf(required("postData", "StartRequest JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/stopBookSourceCheck",
            summary = "停止批量校验书源",
            params = listOf(required("postData", "StopRequest JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getBookSourceCheckStates",
            summary = "获取书源校验状态",
            auth = Auth.TOKEN,
        ),

        // ---- 订阅源 ----
        Route(
            method = Method.GET,
            path = "/getRssSources",
            summary = "获取全部订阅源",
        ),
        Route(
            method = Method.GET,
            path = "/getRssSource",
            summary = "获取单个订阅源",
            params = listOf(required("url", "订阅源地址")),
        ),
        Route(
            method = Method.POST,
            path = "/saveRssSource",
            summary = "保存单个订阅源",
            params = listOf(required("postData", "RssSource JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveRssSources",
            summary = "批量保存订阅源",
            params = listOf(required("postData", "RssSource JSON 数组")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteRssSources",
            summary = "批量删除订阅源",
            params = listOf(required("postData", "RssSource JSON 数组")),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),

        // ---- 替换规则 ----
        Route(
            method = Method.GET,
            path = "/getReplaceRules",
            summary = "获取全部替换规则",
        ),
        Route(
            method = Method.POST,
            path = "/saveReplaceRule",
            summary = "保存替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteReplaceRule",
            summary = "删除替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/testReplaceRule",
            summary = "测试替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.TOKEN,
        ),

        // ---- 调试 / 日志 ----
        Route(
            method = Method.GET,
            path = "/getHttpLogs",
            summary = "获取 HTTP 调试日志列表",
            params = listOf(optional("limit", "条数上限")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getHttpLog",
            summary = "获取单条 HTTP 调试日志",
            params = listOf(required("id", "日志 id")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getJsSourceApiTokenRequired",
            summary = "查询是否开启了访问令牌保护",
        ),

        // ---- 评论 ----
        Route(
            method = Method.GET,
            path = "/getReviewSummary",
            summary = "书评摘要（参数沿用网页端）",
        ),
        Route(
            method = Method.GET,
            path = "/getReviewDetail",
            summary = "书评详情（参数沿用网页端）",
        ),
        Route(
            method = Method.GET,
            path = "/getReviewReplies",
            summary = "书评回复（参数沿用网页端）",
        ),
        Route(
            method = Method.POST,
            path = "/openLegacyReview",
            summary = "打开旧版评论会话",
            params = listOf(required("postData", "会话参数 JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/runLegacyReview",
            summary = "执行旧版评论操作",
            params = listOf(required("postData", "操作 JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/legacyReviewPage",
            summary = "旧版评论页面（HTML，非 JSON）",
        ),

        // ---- 备份 / 恢复 ----
        Route(
            method = Method.GET,
            path = "/backup",
            summary = "生成并下载备份（zip，严格令牌 + 危险开关）",
            auth = Auth.STRICT,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/restoreBackup",
            summary = "用上传的 zip 恢复备份（会先自动备份当前数据）",
            params = listOf(
                required("body", "application/octet-stream 的 zip 内容"),
                optional("restart", "（query）传 1 时尽力自动重启；应用在后台或 MCP 服务在线时不会重启"),
                optional("mode", "（query）lan（默认，与 /backup 一致）或 full（完整备份）"),
            ),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/restoreBackupFromUrl",
            summary = "让设备从 URL 拉取 zip 并恢复（NAS 场景）",
            params = listOf(
                required(
                    "postData",
                    "{\"url\":\"http://.../backup.zip\",\"restart\":false,\"mode\":\"lan\"}"
                ),
            ),
            auth = Auth.STRICT,
            dangerous = true,
            requiresDangerousOps = true,
        ),
    )

    private val byPath: Map<String, Route> = routes.associateBy { it.path }

    fun requiresToken(path: String): Boolean =
        byPath[path]?.auth?.let { it != Auth.NONE } == true

    /** 无论「访问令牌保护」是否开启都必须携带令牌的路由 */
    fun requiresStrictToken(path: String): Boolean =
        byPath[path]?.auth == Auth.STRICT

    fun requiresDangerousOps(path: String): Boolean =
        byPath[path]?.requiresDangerousOps == true

    /**
     * 生成 `GET /llms.txt`。只写入 fork 的真实契约：
     * - 端口取自当前配置（Web 默认 1122，MCP 默认 1236，路径 `/mcp`）；
     * - 令牌是用户在「设置 → 其它设置」配置的稳定令牌，覆盖安装、重启后保持不变；
     * - MCP 工具为 50 个宿主静态工具 + 已安装扩展包声明的动态工具。
     */
    fun renderLlmsTxt(
        tokenRequired: Boolean,
        webPort: Int,
        mcpPort: Int,
        mcpIdleTimeoutMinutes: Int,
        packTools: List<PackToolDoc> = emptyList(),
    ): String = buildString {
        appendLine("# 阅读（Legado fork）Web API")
        appendLine()
        appendLine("由应用内路由表生成，与实际分派保持一致。")
        appendLine()
        appendLine("## 连接")
        appendLine("- Web：http://<设备 IP>:$webPort（端口可在「设置 → 其它设置」修改）")
        appendLine("- MCP：http://<设备 IP>:$mcpPort/mcp（SSE / JSON-RPC；端口同样可修改）")
        appendLine("- 本文件：GET /llms.txt")
        appendLine()
        appendLine("## 认证")
        appendLine("- 请求头：`X-Legado-Token: <令牌>`")
        appendLine(
            "- 令牌由用户在「设置 → 其它设置 → Web 与 MCP 访问令牌」配置，是固定值：" +
                "覆盖安装、重启后保持不变，应用不会自动生成或轮换"
        )
        appendLine("- 令牌只保存在应用私有存储，不进入备份，也不会写入外部文件")
        if (tokenRequired) {
            appendLine("- 当前「访问令牌保护」已开启：标了 `[token]` 的接口必须携带令牌；其余接口在局域网内可直接访问")
        } else {
            appendLine("- 当前「访问令牌保护」已关闭：普通接口无需令牌")
        }
        appendLine("- 标了 `[token*]` 的接口无论保护开关是否开启都必须携带正确令牌")
        appendLine("- 开启「访问令牌保护」但尚未配置令牌时，MCP 服务拒绝启动；请先配置令牌")
        appendLine()
        appendLine("## 请求约定")
        appendLine("- 写接口统一用 POST。多数接口为 `application/x-www-form-urlencoded`，JSON 放在 `postData` 字段")
        appendLine("- 例外：`/saveJsSource` 用 `text/plain`（脚本文本）；`/restoreBackup` 用 `application/octet-stream`（原始 zip）；`/addLocalBook` 用 multipart")
        appendLine("- 请求体上限：JSON 接口 32MB，`/addLocalBook` 512MB，`/saveJsSource` 1MiB，`/restoreBackup` 512MB")
        appendLine("- 带请求体时必须提供 `Content-Length`，不支持 `Transfer-Encoding`；超限、非法长度或带请求体但缺少长度会被拒绝并关闭连接")
        appendLine("- 返回：`{\"isSuccess\":true,\"data\":...,\"errorMsg\":\"\"}`")
        appendLine()
        appendLine("## 典型流程")
        appendLine("### 搜书并加入书架")
        appendLine("1. `GET /searchBook?key=<关键词>&limit=20`，从 `data.books` 取一本书")
        appendLine("2. `POST /saveBook`，`postData` 传该书的 JSON")
        appendLine()
        appendLine("### 备份与恢复")
        appendLine("1. `GET /backup` 下载 zip（严格令牌 + 危险开关）")
        appendLine("2. `POST /restoreBackup?restart=1&mode=lan`（body 为 zip）")
        appendLine("3. `/backup` 的 zip 只能用 `mode=lan` 恢复；`full` 仅用于应用内完整备份")
        appendLine("4. 恢复前应用会自动生成一份恢复前备份（保留最近 3 份）；恢复失败或压缩包校验不通过时不会改动现有数据")
        appendLine()
        appendMcpTools(mcpIdleTimeoutMinutes, packTools)
        listOf(Method.GET, Method.POST).forEach { method ->
            appendLine("## ${method.name}")
            routes.filter { it.method == method }.forEach { route ->
                append("- `${route.path}` — ${route.summary}")
                if (route.auth == Auth.TOKEN) append(" `[token]`")
                if (route.auth == Auth.STRICT) append(" `[token*]`")
                if (route.dangerous) append(" `[dangerous]`")
                if (route.requiresDangerousOps) append(" `[危险开关]`")
                appendLine()
                route.params.forEach { param ->
                    val flag = if (param.required) "必填" else "可选"
                    appendLine("  - `${param.name}`（$flag）：${param.description}")
                }
            }
            appendLine()
        }
        appendLine("## 危险操作")
        appendLine("- `[dangerous]` 接口会删除或覆盖数据，调用前请自行备份")
        appendLine("- 标 `[危险开关]` 的接口需要在「设置 → 其它设置 → 危险操作开关」里保持开启（默认开启）")
        appendLine("- 覆盖范围：导出备份、恢复备份、删除书籍/书源/订阅源/替换规则、覆盖式导入（`mode=replace`）")
        appendLine("- `[token*]` 接口无论「访问令牌保护」是否开启，都必须携带令牌；未配置令牌时这些接口不可用")
    }

    private fun StringBuilder.appendMcpTools(
        mcpIdleTimeoutMinutes: Int,
        packTools: List<PackToolDoc>,
    ) {
        appendLine("## MCP（Model Context Protocol）")
        appendLine("- 地址：见上文「连接」；协议为 SSE / JSON-RPC，鉴权同样使用 `X-Legado-Token` 请求头")
        appendLine("- 宿主静态工具共 ${HostMcpToolNames.RESERVED.size} 个，扩展包声明的工具动态追加，不能占用这些名称")
        appendToolGroup("内置书源 / Cookie / 调试工具", HostMcpToolNames.BUILTIN)
        appendToolGroup("扩展包管理工具", HostMcpToolNames.PACK_MANAGEMENT)
        appendToolGroup("只读诊断工具", HostMcpToolNames.READ_DIAGNOSTIC)
        appendToolGroup(
            "控制工具（仅当访问令牌保护开启且令牌匹配的请求可用）",
            HostMcpToolNames.CONTROL,
        )
        appendToolGroup("执行工具", HostMcpToolNames.EXECUTION)
        if (packTools.isEmpty()) {
            appendLine("- 当前没有已安装扩展包声明的动态工具")
        } else {
            appendLine("- 扩展包动态工具：")
            packTools.sortedWith(compareBy({ it.packId }, { it.name })).forEach { tool ->
                appendLine("  - `${tool.name}`（扩展包 `${tool.packId}`，${if (tool.isWrite) "写" else "读"}）")
            }
        }
        appendLine(
            "- 空闲自动停止：${
                if (mcpIdleTimeoutMinutes <= 0) {
                    "已设为常驻（0）"
                } else {
                    "无请求 $mcpIdleTimeoutMinutes 分钟后停止，需在应用内重新打开 MCP 服务"
                }
            }"
        )
        appendLine()
    }

    private fun StringBuilder.appendToolGroup(title: String, names: Collection<String>) {
        appendLine("- $title（${names.size}）：${names.joinToString(" ") { "`$it`" }}")
    }
}
