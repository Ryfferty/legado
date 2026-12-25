# MCP 工具说明

连接步骤见“我的”→“帮助”（右上角帮助按钮）→“MCP 服务与 Web 接口”。请只在可信局域网内连接可信客户端，并保留默认开启的“访问令牌保护”。书源全文、书架内容、调试输出、HTTP 日志与 Cookie 可能包含敏感信息；覆盖或删除书源、恢复备份前请先备份。

## 连接、令牌与协议

- 默认端点：`http://<设备 IP>:1236/mcp`（Streamable HTTP，路径以 `/mcp` 结尾）；端口可在“我的”→“其它设置”→“MCP 端口”修改。
- 令牌请求头：`X-Legado-Token`。在“我的”→“其它设置”→“Web 与 MCP 访问令牌”中填写。令牌是固定值：覆盖安装、冷重启后保持不变，应用不会自动生成令牌，也不会在每次服务启动时更换令牌，更不会写入外部文件；令牌只保存在应用私有存储中，不随备份导出，恢复备份或更换设备后需要重新配置。
- 开启“访问令牌保护”时必须先配置非空令牌，否则 MCP 服务拒绝启动并提示“请先配置 Web 与 MCP 访问令牌”。保护开启时，缺少或错误的令牌会在 JSON-RPC 解析与工具派发前返回 HTTP 401；关闭保护后可在未配置令牌时启动，请求也可省略令牌头。
- 无论是否开启令牌保护，服务始终校验 Host 与 Origin，只允许本机地址与设备当前局域网地址（不合法返回 HTTP 403），也不提供浏览器 CORS 预检。请只连接可信客户端。
- 空闲自动停止：默认连续 30 分钟没有新的 MCP 请求且没有正在处理的请求时自动停止，效果与手动关闭一致，之后需重新打开“MCP 服务”；可在“其它设置”→“MCP 空闲自动停止”调整，设为 0 表示常驻。应用不会随系统开机自动启动；可在“其它设置”打开“自动开启 MCP 服务”（默认关闭，仅本机生效，不随备份）：需已同意隐私政策，且只在每次冷启动后首个前台尝试一次，手动关闭或空闲停止后本次运行不再自动开启；“访问令牌保护”开启时还需已配置非空令牌，不会自动生成令牌。
- 所有工具结果都使用统一封套 `{code,data,message,isError}`：成功 `code="OK"`、`isError=false`；失败 `isError=true` 并携带稳定错误码（旧工具如 `INVALID_REQUEST`、`NOT_FOUND`、`BUSY`、`TIMEOUT`、`SCRIPT_ERROR`，新工具另有 `CONTROL_LAYER_LOCKED`、`TOOL_DISABLED` 等）。完整错误枚举与字段见仓库文档 `docs/mcp-debug.md`。

## 静态工具（50 个，按 17 + 9 + 13 + 10 + 1 分组）

本 fork 的宿主静态注册 **50** 个工具；扩展包 manifest 声明的动态工具另行追加，不计入这 50 个。令牌保护开启时，全部工具（含动态包工具）都受全局 `X-Legado-Token` 约束；无论是否开启令牌保护，Host/Origin 校验始终生效，动态包工具另受包授权约束。`tool.annotations` 只是提示，不是授权依据。

### 书源、调试、Cookie 与阅读（17）

书源、调试与 Cookie 相关（13 个）：`save_source`、`debug_source`、`list_sources`、`get_source`、`delete_sources`、`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、`clear_cookies`、`eval_js`、`check_source`。

- `list_sources`：列出书源摘要，可用 `search` 按名称或 URL 筛选。
- `get_source`：读取指定 `url` 的书源 JSON，超长内容会截断。
- `save_source`：保存单个书源（同地址覆盖），`source` 接受 JS 脚本原文或声明式书源 JSON 字符串。
- `delete_sources`：按 `urls` 数组删除一个或多个书源。
- `debug_source`、`eval_js`、`check_source` 共用调试通道：同一 MCP 会话内并发调用会返回 `BUSY`，不同会话的调试运行互相独立。`debug_source` 用 `url` 指定书源、`key` 传入搜索词或调试入口；`check_source` 按 `urls` 批量校验（单批最多 50 个），应用同一时刻只运行一批校验，取消已启动的校验请在应用的校验通知中操作；`eval_js` 在应用书源环境执行 JavaScript，传入 `url` 只绑定运行时身份，不会自动执行 `mainJs`。调试输出、求值结果与 `java.log` 不会脱敏。
- HTTP 日志：`set_http_log_recording` 开关记录（关闭后保留已有记录），`get_http_logs` 列出最近摘要（最多 50 条），`get_http_log` 按 `id` 查看单条已脱敏详情。
- Cookie：`get_cookies` 返回持久层与会话层合并后的未脱敏 Cookie；`set_cookie` 合并写入持久层（同名会话 Cookie 仍优先）；`clear_cookies` 同时清理持久层、会话层和 WebView Cookie，可能导致退出登录。

书架与阅读（4 个，严格本地只读，不访问在线书源、不写数据库）：

- `get_bookshelf`：列出书架上非临时书，支持 `search`、`limit`（1–200，默认 50）和 `offset`。
- `get_reading_progress`：省略 `url` 时取书架最近阅读的书，返回持久化章节位置、`progressPercent`、本机累计阅读时长 `readTimeMs` 与阅读记录开关状态。
- `search_books`：省略 `url` 时匹配书架书名/作者，提供 `url` 时匹配该书本地章节目录标题；不做在线书源搜索。
- `get_book_content`：只返回已持久化的章节缓存，缓存未命中返回 `NOT_FOUND`，不联网抓取、不主动生成缓存。

其中 `save_source`、`delete_sources`、`set_cookie`、`clear_cookies` 四个内置写工具默认关闭（调用返回 `TOOL_DISABLED`），可在“我的”→“其它设置”中分别开启（“允许 MCP save_source”“允许 MCP delete_sources”“允许 MCP set_cookie”“允许 MCP clear_cookies”）。

### 扩展包管理（9）

`pack_list`、`pack_info`、`pack_selftest`、`pack_selftest_report`、`pack_tool_permissions`、`pack_set_write_tool`、`pack_set_enabled`、`pack_uninstall`、`pack_metrics`。

- `pack_list` 列出已安装扩展包、启用与写授权状态；`pack_info` 只读读取单包 manifest 元数据（不执行包代码）。
- `pack_selftest` 执行包声明的自检，`pack_selftest_report` 只读查询既有报告，`pack_metrics` 提供只读计量快照。
- `pack_tool_permissions` 查看包的声明工具与写入授权状态，`pack_set_write_tool` 显式启停写工具（`write:true` 的包工具默认不授权）；`pack_set_enabled` 启停包，禁用时立即撤销 MCP 工具注册；`pack_uninstall` 卸载并撤销注册，返回残留文件与 `NEEDS_RESTART` 状态（有残留时返回 `RESIDUAL_FILES` 错误）。

### 只读诊断（13）

`get_app_state`、`get_database_stats`、`get_storage_stats`、`get_app_settings`、`get_update_state`、`get_app_logs`、`get_crash_logs`、`get_pack_events`、`get_read_aloud_state`、`get_mcp_permissions`、`subscribe_app_events`、`unsubscribe_app_events`、`get_app_events`。

- 只读内省与观测工具，不检查控制锁；仍继承全局令牌、Host/Origin 校验与脱敏。
- `subscribe_app_events`、`unsubscribe_app_events`、`get_app_events` 通过同一 SSE 事件流（`notifications/message`，logger=`legado.app_events`，含 `subscriptionId` 与 `event` 或 `gap`）推送应用事件；事件订阅不刷新空闲停服计时。

### 控制（10）

`pack_import_prepare`、`pack_import_commit`、`pack_import_discard`、`check_app_update`、`navigate_app`、`set_app_setting`、`control_app_service`、`control_read_aloud`、`set_reading_progress`、`set_mcp_tool_enabled`。

- 需要同时满足：开启“访问令牌保护”、配置非空令牌、请求携带 `X-Legado-Token` 且请求级认证证明与当前认证代次匹配；否则返回 `CONTROL_LAYER_LOCKED`（`reason=TOKEN_PROTECTION_REQUIRED`）。保护关闭时任何请求头都不能豁免。
- `set_mcp_tool_enabled` 可管理上述四个内置写工具开关或包命令授权，但不能开启访问令牌保护，也不能修改令牌。

### 执行（1）

`pack_call`：调用扩展包声明的命令入口。与控制层使用同一准入门（保护开启、有效令牌、请求级认证证明），并额外经过宿主命令授权与包权限门（包是否安装、启用，工具/命令是否被授权）。

## 动态扩展包工具

已安装且启用的扩展包可以在 manifest 的 `mcpTools` 中声明动态工具，由宿主注册到同一个 MCP 服务（工具名不得命中 50 个宿主保留名，大小写不敏感）。

- 动态工具统一走既有 `LEGACY` 授权语义：令牌保护开启时仍受全局 `X-Legado-Token` 约束，无论是否开启令牌保护都受 Host/Origin 校验与包授权约束；声明为写的工具默认不授权，需要 `pack_set_write_tool` 显式开启，并遵循包自身的隔离与权限模型。
- 禁用、卸载或升级扩展包会立即撤销对应工具注册；动态包工具的调用结果除统一封套外还含 `requestId` 与 `elapsedMs`。
- 请求携带 `_meta.progressToken` 时，动态工具每次调用发送开始/结束两条日志（logger=`legado.pack_tool`）与进度通知；当前没有逐行进度事件。

## 只读帮助资源

`app/src/main/assets/web/help/md/*.md` 下的帮助文档都会自动注册为只读 resources，URI 格式为 `legado://help/<文件名>`，返回 UTF-8 `text/markdown`，不修改应用状态。例如：

- `legado://help/appHelp`：应用帮助（含 MCP 连接步骤）。
- `legado://help/mcpHelp`：本说明。
- `legado://help/jsHelp`、`legado://help/ruleHelp`、`legado://help/debugHelp`：JS 书源、书源规则与调试指南。
- `legado://help/SourceMBookHelp`、`legado://help/SourceMRssHelp`、`legado://help/rssRuleHelp`、`legado://help/xpathHelp`、`legado://help/regexHelp`、`legado://help/readMenuHelp`、`legado://help/autoTaskHelp` 等其他内置帮助。

Web 服务的 `GET /llms.txt`（默认端口 1122，无需令牌）也提供路由清单、端口、令牌说明、工具分组与动态工具列表，便于客户端或 AI 直接读取。

## 权限与敏感数据边界

- 令牌等同于书源脚本执行权限：`eval_js` 可执行任意 JavaScript 并访问网络、Cookie、缓存及已绑定书源的数据；`debug_source` 输出、`get_cookies` 结果与 HTTP 日志可能包含未脱敏的敏感内容。请只向可信客户端开放，用完关闭 MCP 服务。
- 覆盖或删除书源、写入/清理 Cookie、执行控制或扩展包工具前，请先备份。Web 接口的备份导出/恢复、删除书籍/书源/订阅源/替换规则与覆盖式导入另受“危险操作开关”（默认开启）和严格 `X-Legado-Token` 保护。
- 工具层授权矩阵、错误枚举与批九新工具的完整输入/输出 Schema 见仓库文档 `docs/mcp-debug.md`；50 个静态工具总表、保留名与扩展包 MCP 协议见 `docs/pack-mcp.md`；扩展包自身规范见 `docs/pack-spec.md` 与 `docs/pack-api.md`。
