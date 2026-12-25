# 阅读[API](/app/src/main/java/io/legado/app/api/controller)

## 对于[Web](/app/src/main/java/io/legado/app/web/)的配置

您需要先在设置中启用"Web 服务"。Web 服务与 MCP 服务默认不会随应用启动自动开启；可在“我的 → 其它设置”分别打开“自动开启 Web 服务”和“自动开启 MCP 服务”（默认关闭，授权仅保存在本机、不随备份）：只在每次冷启动后首个前台界面尝试一次，需已同意隐私政策；手动开启、手动关闭或空闲停止后，本次运行不再自动开启；不注册开机广播。MCP 的自动开启还要求「访问令牌保护」已关闭或已配置非空令牌，不会自动生成或写入令牌。

> Web 服务默认监听手机网络接口，多数接口不提供身份认证，请仅在可信局域网中启用，使用后及时关闭。“访问令牌保护”默认开启，保护书源写入、搜索、调试、HTTP 日志和 MCP 接口；关闭后这些接口均可不带令牌访问，仅应在可信网络中使用。例外：`GET /backup`、恢复接口（`POST /restoreBackup`、`POST /restoreBackupFromUrl`）、4 条危险删除接口（`POST /deleteBook`、`POST /deleteBookSources`、`POST /deleteRssSources`、`POST /deleteReplaceRule`）以及覆盖式导入（`POST /saveBookSources?mode=replace`）无论该开关是否开启，都必须先配置并携带正确的 `X-Legado-Token`，并且还需要开启「危险操作开关」（默认开启，见下文「危险操作开关与严格令牌」）。

本 fork 的访问令牌由用户自行配置：在“我的 → 其它设置 → Web 与 MCP 访问令牌”中填写，Web 与 MCP 共用同一个令牌。令牌是固定值——覆盖安装、冷重启后保持不变，应用不会自动生成令牌，也不会在每次服务启动时更换令牌，更不会写入外部文件；它只保存在应用私有存储中，不随备份导出，恢复备份或更换设备后需要重新配置。开启「访问令牌保护」但令牌为空时，MCP 服务拒绝启动并提示先配置令牌；Web 服务仍可启动，但受保护接口会返回“Web 书源访问令牌未配置或不正确”。

保护开启时，旧 JSON 书源写入接口也必须通过 `X-Legado-Token` 提供令牌。搜索和调试 WebSocket 在 Upgrade 握手时使用 `Sec-WebSocket-Protocol: legado, legado.token.<令牌 UTF-8 字节的 base64url，无填充>`；固定协议必须位于第一项，服务端会在读取任何 WebSocket 帧前完成验证。浏览器同源状态不作为身份凭据；Web 页面中的令牌只保存在当前浏览器标签页会话中，关闭标签页或切换服务地址后需要重新输入。关闭访问令牌保护时，WebSocket 只需使用固定协议 `legado`。

## 使用

所有 POST 请求体都有上限：普通 JSON 接口 32MB，`/addLocalBook` 512MB，`/saveJsSource` 1MiB，`/restoreBackup` 512MB。带请求体时必须提供 `Content-Length`，不支持 `Transfer-Encoding`；超限、`Content-Length` 非法，或带了请求体却缺少长度都会被直接拒绝并关闭连接。`/packs/` 扩展包接口在通用 POST 路径之前分派，沿用扩展包自身的请求体边界。

### Web

以下说明假设您的操作在本机进行。本 fork 的 Web 服务默认端口为 **1122**（`AppConfig.webPort`），MCP 服务默认端口为 **1236**；WebSocket 监听 Web 端口 + 1（默认 **1123**）。端口可在“我的 → 其它设置”中修改（“Web 端口”/“MCP 端口”），请按实际设置替换。  
如果您要从远程计算机访问[阅读]()，请将`127.0.0.1`替换成手机IP。

#### 插入单个书源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = http://127.0.0.1:1122/saveBookSource
Method = POST
```

#### 插入纯 JavaScript 单文件书源

请求 BODY 为纯 JavaScript 书源脚本文本，`Content-Type` 使用 `text/plain; charset=utf-8`，最大 1 MiB，并且必须提供正确的 `Content-Length`。HTTP 层会去除脚本文本首尾空白，应用随后复用编辑器的提取、校验和保存逻辑；等待其他保存和解析脚本各自最多 30 秒。

访问令牌保护开启时，请先在“我的 → 其它设置 → Web 与 MCP 访问令牌”中配置令牌，并通过 `X-Legado-Token` 请求头提供完全相同的值。令牌是固定值（覆盖安装、重启后保持不变，应用不会自动生成或更换令牌），验证会在读取请求体之前完成。令牌不会进入应用备份，恢复或更换设备后需要重新配置。关闭保护后可省略令牌；使用明文 HTTP 时仍只能在可信网络中使用。

覆盖已有书源时会保留启用状态、发现开关、排序、权重、响应时间，以及脚本未声明时的原分组。书源有实质变化时会更新时间并回写脚本中的 `lastUpdateTime`；内容未变化时保留原时间。

接口按脚本声明的 `bookSourceUrl` 新建或覆盖。编辑已有脚本时可通过 `openedSourceUrl` 查询参数传入原书源 URL，以获得与应用内编辑器一致的改名和冲突检查语义。

```
URL = http://127.0.0.1:1122/saveJsSource?openedSourceUrl=原书源URL（可选）
Method = POST
Content-Type = text/plain; charset=utf-8
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

#### 插入多个书源or订阅源

请求 BODY 内容为 `JSON` 字符串（原始 JSON 请求体，如 `Content-Type: application/json`），
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。名称或 URL 为空的条目会被忽略；如果没有任何合法条目，接口直接返回错误。`postData` 只从请求体读取，不接受 query/表单参数回退。

`mode=merge`（默认）逐条按 `bookSourceUrl` 写入或覆盖；`mode=replace` 会先清空现有书源再导入，属于危险操作：无论「访问令牌保护」是否开启，都必须携带正确的 `X-Legado-Token`，并且「危险操作开关」需要保持开启（默认开启）。`mode` 请通过 query 传入（如 `?mode=replace`）；服务端读取的参数映射也识别表单参数中的 `mode`，同时出现时以 query 为准。`mode` 忽略大小写和首尾空白，只有显式 `replace` 才触发覆盖式导入（其他值按 merge 处理）。该接口请求体上限 32MB，且不支持 `Transfer-Encoding`。

合并导入（默认，不带 `mode` 即为 merge）：

```
URL = http://127.0.0.1:1122/saveBookSources
URL = http://127.0.0.1:1122/saveRssSources
Method = POST
```

覆盖式导入（仅 `/saveBookSources` 支持 `mode=replace`）：清空旧书源与写入新书源在同一个数据库事务内完成，随后清理旧书源的源配置与源变量；接口返回成功导入的书源数组。

```
URL = http://127.0.0.1:1122/saveBookSources?mode=replace
Method = POST
Headers = X-Legado-Token: <令牌>
```

#### 获取书源

```
URL = http://127.0.0.1:1122/getBookSource?url=xxx
URL = http://127.0.0.1:1122/getRssSource?url=xxx
Method = GET
``` 

#### 获取所有书源or订阅源

```
URL = http://127.0.0.1:1122/getBookSources
URL = http://127.0.0.1:1122/getRssSources
Method = GET
```

#### 删除多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

`/deleteBookSources`、`/deleteRssSources` 属于危险删除接口：无论「访问令牌保护」是否开启，都必须先配置并携带正确的 `X-Legado-Token`，且「危险操作开关」必须开启（默认开启；关闭后直接拒绝）。

```text
URL = http://127.0.0.1:1122/deleteBookSources
URL = http://127.0.0.1:1122/deleteRssSources
Method = POST
Headers = X-Legado-Token: <令牌>
```

#### 调试源

key为书源搜索关键词，tag为源链接

```
URL = ws://127.0.0.1:1123/bookSourceDebug
URL = ws://127.0.0.1:1123/rssSourceDebug
Message = { key: [String], tag: [String] }
```

#### HTTP 请求日志

HTTP 日志仅在设置中启用“记录 HTTP 日志”后写入内存，最多保留最近 50 条；请求和响应正文单次最多记录 8 KiB，
记录会在写入时脱敏认证信息、Cookie 和常见密钥字段。完整日志仍可能包含敏感业务数据，因此访问令牌保护开启时，
两个接口都要求通过 `X-Legado-Token` 提供访问令牌；关闭保护后也只应在可信局域网中使用。

```text
URL = http://127.0.0.1:1122/getHttpLogs?limit=50
URL = http://127.0.0.1:1122/getHttpLog?id=1
Method = GET
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

`getHttpLogs` 返回 `{ recording, logs }`，其中 `logs` 为摘要列表；`getHttpLog` 按 id 返回完整的已脱敏记录。

#### MCP 服务

应用可直接提供 Streamable HTTP MCP 服务，默认端口为 `1236`，端点为 `/mcp`（Web 服务默认端口为 `1122`，两者相互独立）。服务与 Web 服务相互独立，
并复用“Web 与 MCP 访问令牌”。令牌是用户配置的固定值：覆盖安装、冷重启后保持不变，应用不会自动生成令牌，也不会在每次服务启动时更换令牌，更不会写入外部文件。访问令牌保护开启时，启动前必须先配置非空令牌，所有 MCP 请求都必须携带 `X-Legado-Token`，缺失或错误时在 JSON-RPC 解析与任何工具派发前返回 HTTP 401；关闭保护后 MCP 可在未配置令牌时启动，请求也可省略该请求头。
无论是否开启令牌保护，服务都保留 SDK 的 Host 和 Origin 校验，只允许本机地址与设备当前局域网地址（不合法返回 HTTP 403）。服务只应在可信局域网中使用。
端点面向可设置自定义请求头的本地或桌面客户端，不提供浏览器跨域 CORS 预检。

通用 HTTP MCP 客户端可按以下字段配置：

```json
{
  "url": "http://<设备IP>:1236/mcp",
  "headers": {
    "X-Legado-Token": "设置中配置的令牌（关闭访问令牌保护时可省略）"
  }
}
```

服务按需运行：启动后若连续 30 分钟没有新的 MCP 请求且没有正在处理的请求，会自动停止，
效果与手动关闭一致；之后需要重新打开“MCP 服务”开关才能再次连接。空闲时间可在
“我的 → 其它设置 → MCP 空闲自动停止”中调整，设为 0 表示常驻、不自动停止。
请求处理期间（包括 `debug_source`、`eval_js`、`check_source` 等长任务）不会触发自动停止；
GET 事件流连接只刷新活动时间，不计为正在处理的请求，保持打开也不会阻止空闲停止；
未通过 `X-Legado-Token` 校验的请求也不会延长空闲时间。MCP 服务默认不随系统开机启动；可选的“自动开启 MCP 服务”及其放行条件见上文「对于 Web 的配置」。

服务静态注册 **50** 个宿主工具（= 旧 26 + 批九新增 24；另有扩展包 manifest `mcpTools` 声明的动态工具，动态工具另计）：

- **旧内置 17 个**：书源与调试相关 13 个——`save_source`、`debug_source`、`list_sources`、`get_source`、
  `delete_sources`、`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、
  `clear_cookies`、`eval_js`、`check_source`；书架与阅读只读 4 个——`get_bookshelf`、`get_reading_progress`、
  `search_books`、`get_book_content`。
- **旧宿主扩展包管理/自检 9 个**：`pack_list`、`pack_info`、`pack_selftest`、`pack_selftest_report`、
  `pack_tool_permissions`、`pack_set_write_tool`、`pack_set_enabled`、`pack_uninstall`、`pack_metrics`（批八只读计量快照）。
- **批九新增 24 个**：13 个 R 只读内省/观测——`get_app_state`、`get_database_stats`、`get_storage_stats`、
  `get_app_settings`、`get_update_state`、`get_app_logs`、`get_crash_logs`、`get_pack_events`、
  `get_read_aloud_state`、`get_mcp_permissions`、`subscribe_app_events`、`unsubscribe_app_events`、`get_app_events`；
  10 个 C 控制——`pack_import_prepare`、`pack_import_commit`、`pack_import_discard`、`check_app_update`、
  `navigate_app`、`set_app_setting`、`control_app_service`、`control_read_aloud`、`set_reading_progress`、
  `set_mcp_tool_enabled`；1 个 E 执行——`pack_call`。完整 input/output JSON Schema、授权矩阵、错误枚举、SSE 事件契约与示例见 **`docs/mcp-debug.md`**；50 静态工具总表与保留名见 **`docs/pack-mcp.md`**。
- 全部工具（旧内置、包管理、24 新工具与动态包工具）同样受 `X-Legado-Token` 保护；动态包工具名不得命中 50 个宿主保留名（大小写不敏感）。

**批九鉴权矩阵（摘要，逐格说明见 `docs/mcp-debug.md` §1.3）**：

| 工具层 | 范围 | 保护开启 + 有效令牌 | 保护关闭（即使携带 token 头） | 附加门 |
| --- | --- | --- | --- | --- |
| `LEGACY` | 旧 26 中除四数据写外的 22 个 + 动态包工具 | 放行（原全局校验） | 放行（原语义） | 无新增控制锁；动态工具仍走 isWrite 与包授权 |
| `LEGACY_O7` | `save_source`、`delete_sources`、`set_cookie`、`clear_cookies` | 开关默认关 → `TOOL_DISABLED`；UI/强令牌管理启用后放行 | UI 已启用时仍按既有 LEGACY 规则放行；未启用仍 `TOOL_DISABLED` | 宿主内置权限开关（四键初始 false，坏盘 fail-closed） |
| `READ_DIAGNOSTIC` | 13 个新 R 工具 | 放行 | 放行（可信局域网只读面；仍过 Host/Origin 与脱敏） | 无逐工具授权门 |
| `CONTROL` / `EXECUTION` | 10 个新 C + `pack_call` | 放行（需请求级认证证明且 token 代次匹配） | **`CONTROL_LAYER_LOCKED`**（`reason=TOKEN_PROTECTION_REQUIRED`；任何请求头不能豁免） | `pack_call` 另过宿主命令授权/包门；`set_mcp_tool_enabled` 可管理四开关但不能开启令牌保护 |

- `tool.annotations`（`readOnlyHint` 等）只是提示，不是授权依据；`eval_js`、`debug_source`、`check_source`、`pack_selftest` 等旧入口不默认关、不套新控制锁。`set_mcp_tool_enabled`、`get_mcp_permissions` 的返回值与错误见 `docs/mcp-debug.md` §3.10/§4.10。
- 书源写入、删除、调试、日志开关、Cookie 持久层写入和清理、脚本求值及批量校验均可能修改应用状态；`check_source` 按当前应用校验配置执行校验，结果只写回
`book_source_check_states` 中的校验状态、错误详情与校验时间，以及 `book_sources.respondTime`，
不修改书源分组或备注。校验期间若书源被删除或重新保存，该项会标记为未完成，旧校验结果不会覆盖新记录。
客户端取消 MCP 请求不会中止已经启动的应用内校验，可在应用的校验通知中手动停止。
全部内置工具、宿主扩展包管理工具、24 新工具与扩展包工具使用同一个结构化封套：
结果同时放在 `content` 文本块（整条 JSON 字符串）和
`structuredContent` 中，形如 `{"code":"OK","data":null,"message":"...","isError":false}`。成功时 `code` 为
`OK`、`isError` 为 `false`；失败时 `isError` 为 `true`，`code` 为稳定错误码：旧工具沿用 `INVALID_REQUEST`（参数缺失或非法）、
`NOT_FOUND`（书源或记录不存在）、`BUSY`（调试或校验通道被占用）、`SERVICE_UNAVAILABLE`（校验服务未启动）、
`TIMEOUT`（脚本求值或书源调试超时）、`SCRIPT_ERROR`（脚本执行抛错）、`INTERNAL`（其他内部错误）；批九新工具另有 `CONTROL_LAYER_LOCKED`、`TOOL_DISABLED`、`DIAGNOSTICS_UNAVAILABLE`、`CURSOR_EXPIRED`、`SUBSCRIPTION_LIMIT`、`SUBSCRIPTION_NOT_FOUND`、`IMPORT_PREVIEW_EXPIRED`、`IMPORT_CONFIRMATION_MISMATCH`、`PRECONDITION_FAILED` 等，失败 `data` 统一 `{schemaVersion:1,reason,guidance}`（`docs/mcp-debug.md` §2）。`message` 保留原有
可读说明；书源与调试相关 13 个工具暂不填充 `data`（固定为 `null`），书架与阅读工具在 `data` 中返回结构化对象。
旧包工具与 `pack_call` 的 `PackResult` 结果另含 `requestId` 与 `elapsedMs`（`pack_call` 准入前失败不含）。旧版返回纯文本的客户端需要改为读取封套，`content[0].text`
现在是整条 JSON。
书源全文、未脱敏 Cookie 与已脱敏 HTTP 日志仍可能包含敏感业务数据，请只向可信客户端开放服务。
`debug_source` 返回的调试输出不会脱敏，也可能包含请求参数、书源正文或其他敏感内容。
调试期间会发送 `notifications/message` 日志；请求 `_meta.progressToken` 时还会同步发送
`notifications/progress`。通知超时或客户端不支持通知不会影响最终的完整有界日志结果。
调试达到超时时间时工具返回 `TIMEOUT`（`isError=true`），`message` 中保留已收到的有界部分日志，不会伪装成成功。
`check_source` 也会在每个书源得到明确结果后发送日志和可选进度通知，最终汇总仍以该次校验会话的结果快照为准。
调试通道锁按 MCP 客户端会话隔离：同一会话内 `debug_source`、`eval_js`、`check_source` 共用一条通道并保持互斥，
并发调用的后来者立即返回 `BUSY`；不同会话各自持有独立通道，一个会话的调试不会再让其他会话收到 `BUSY`。
应用内 `Debug` 调试引擎同样按会话隔离：每个 MCP 客户端会话拥有独立的调试运行，两个会话的
`debug_source`/`eval_js` 可以真正同时执行；日志按书源 URL 路由，不同书源的并发调试日志互不干扰。
同一书源（包括都未绑定书源 URL 的 `eval_js`）被多个会话同时调试时，该书的普通日志行会同时送达这些会话；
但调试的终止信号（解析完成或解析出错的日志行）只定向送达产生该事件的会话本身：一个会话的调试结束或失败，
不会提前完成或取消另一会话仍在执行的调试，后者会继续运行到自身的完成事件，或超时后按超时契约返回
`TIMEOUT` 与已收到的部分日志。应用内不经调试会话发出的完成/失败信号（例如自动任务在书源上跑完时发出的完成
日志行）同样不会送达任何 MCP 会话的调试运行，即使书源相同；这类信号只会送达正在查看同源的应用自身调试界面
（与历史单通道引擎的投递一致），因此自动任务与 MCP 调试互不干扰。
应用自身的调试入口（书源/RSS 调试界面、调试 WebSocket）仍占用唯一的旧通道：任一 MCP 会话调试运行期间，
应用自身调试入口返回“占用中”；反之，应用自身调试运行期间 MCP 调试返回 `BUSY`。自动任务不注册调试运行、
不占用调试通道，只按上述规则发出日志行。
通道按需创建、调用结束即释放，获取不等待，因此没有跨会话排队造成的死锁或饿死。
`check_source` 受应用校验服务本身限制，同一时刻只运行一批校验（另一批进行中返回 `BUSY`），
但允许与 MCP 会话的调试运行并存（应用自身调试运行期间仍返回 `BUSY`），不再因其他 MCP 会话正在调试而返回 `BUSY`。
`get_cookies` 返回持久层与会话层合并后的未脱敏 Cookie；`set_cookie` 只合并写入持久层，
同名会话 Cookie 在当前会话中仍优先；`clear_cookies` 会同时清理持久层、会话层和 WebView Cookie。
`eval_js` 可在应用书源环境执行任意 JavaScript，令牌等同于书源脚本执行权限；求值结果和 `java.log`
输出不会脱敏，也可能访问网络、Cookie、缓存及已绑定书源的数据。传入书源 URL 只绑定其运行时身份，
不会自动执行该书源的 `mainJs`。

扩展包 manifest `mcpTools` 动态注册的工具也支持进度：请求携带 `_meta.progressToken` 时，每次调用会发送
开始和结束两条 `notifications/message`（logger 为 `legado.pack_tool`）以及对应的 `notifications/progress`
（`progress` 依次为 1、2，`total` 为 2，`message` 与日志行相同）；未携带 `progressToken` 时不会产生
任何额外通知。当前扩展包运行时没有逐行进度事件，因此进度只表示调用开始和结束，最终结果仍以工具返回的
`{code,data,message,isError}` 封套为准；通知超时或丢失不影响包工具的执行与返回值。

后 4 个书架与阅读工具是严格本地只读工具：只查询 Room 数据库和本地章节缓存，不访问在线书源、
不写数据库、不修改书架、阅读进度或搜索缓存，返回统一为 `{code,data,message,isError}` 结构化封套。
`get_bookshelf` 只列书架上非临时书，支持 `search`、`limit`（1..200，默认 50）和 `offset`；
`get_reading_progress` 省略 `url` 时取书架最近阅读的书，返回持久化章节位置、按
`max(totalChapterNum, 本地章节数)` 计算的 `progressPercent`、本机累计阅读时长 `readTimeMs` 与阅读记录开关状态；
`search_books` 省略 `url` 时匹配书架书名/作者，提供 `url` 时匹配该书本地章节目录标题，
不做在线书源搜索；`get_book_content` 只返回已持久化的章节缓存，缓存未命中返回 `NOT_FOUND` 且不联网抓取。
它只读取缓存文件本身，不修复 EPUB 缓存、不物化本地书章节，也不触发 WebDAV 或远端书籍恢复下载；
本地书章节只有在已有缓存文件时才可读取（EPUB 在应用内阅读时会自动物化缓存），工具不会主动生成缓存。
这 4 个工具是单次本地查询，不发送进度通知；它们只在 MCP 服务启动后随服务注册，未启动时不暴露。

服务还会将应用内置 Markdown 帮助文档（`app/src/main/assets/web/help/md/*.md`，包括 `mcpHelp.md`）作为只读 resources 暴露，URI 格式为 `legado://help/<文件名>`，
例如 `legado://help/appHelp`、`legado://help/mcpHelp`、`legado://help/jsHelp` 和 `legado://help/ruleHelp`。客户端可先列出 resources，再按 URI 读取；
返回内容使用 UTF-8 和 `text/markdown`，不会修改应用状态。`legado://help/mcpHelp` 是当前 MCP 工具分组与权限边界的帮助文档。

MCP 不新增 WebSocket 通道：该端点本身是 Streamable HTTP，进度与日志通知经 SDK 的 SSE 事件流下发；
另开 WS 会形成第二套握手鉴权面，并绕开现有的 Host/Origin 校验。上文
`ws://127.0.0.1:1123/bookSourceDebug` 等 WebSocket 属于 Web 服务（监听 Web 端口 + 1，默认 1123），
与 MCP 端口（默认 `1236`）、`/mcp` 路径和 `X-Legado-Token` 鉴权相互独立，不承载 MCP 通知。
客户端需要保持 GET SSE 事件流才能实时收到 `notifications/progress`；事件流不可用时以工具结果为准。
批九新增的事件订阅（`subscribe_app_events` / `unsubscribe_app_events` / `get_app_events`）复用同一 SSE 事件流，
以 SDK `notifications/message`（logger=`legado.app_events`，data 含 `subscriptionId` 与 `event` 或 `gap`）推送；
覆盖范围与明确不覆盖项（WebView、独立下载器、native socket）见 `docs/mcp-debug.md` §5；事件订阅不刷新空闲停服计时，也不新增遥测、空闲轮询或 WebSocket。

#### 获取替换规则

```
URL = http://127.0.0.1:1122/getReplaceRules
Method = GET
```

#### 替换规则管理

请求BODY内容为`JSON`字符串，  
替换规则参考[这个文件](/app/src/main/java/io/legado/app/data/entities/ReplaceRule.kt)。

##### 删除

`/deleteReplaceRule` 属于危险删除接口：无论「访问令牌保护」是否开启，都必须携带正确的 `X-Legado-Token`，且「危险操作开关」必须开启（默认开启；关闭后直接拒绝）。

```
URL = http://127.0.0.1:1122/deleteReplaceRule
Method = POST
Headers = X-Legado-Token: <令牌>
Body = [ReplaceRule]
```
##### 插入

```
URL = http://127.0.0.1:1122/saveReplaceRule
Method = POST
Body = [ReplaceRule]
```

##### 测试

返回测试文本text替换结果

```
URL = http://127.0.0.1:1122/testReplaceRule
Method = POST
Body = { rule: [ReplaceRule], text: [String] }
```

#### 搜索在线书籍

若想获取对应的书籍的目录正文 请先**插入书籍**以启用缓存，如果试读后决定不添加到书籍，请**删除书籍**

```
URL = ws://127.0.0.1:1123/searchBook
Message = { key: [String] }
```

#### 搜索在线书籍（HTTP）

与上面的 WebSocket 搜索使用同一套引擎，区别是同步等待结果（超时返回最近一次完整结果），适合脚本或 AI 调用。访问令牌保护开启时必须携带 `X-Legado-Token`（与既有搜索/书源写入同一保护规则，不会扩大到既有只读接口）；关闭保护后可在可信局域网内直接访问。

```
URL = http://127.0.0.1:1122/searchBook?key=剑来&limit=100&timeoutSec=40&threadCount=6
Method = GET
Headers = X-Legado-Token: <令牌>
```

参数：`key` 必填（为空直接报错）；`limit` 默认 100（范围 1–500）；`timeoutSec` 默认 40（范围 10–120）；`threadCount` 默认 6（范围 1–16）。只搜索已启用且位于当前搜索范围内的书源。

返回 `{key,total,returned,timedOut,books}`，`books` 为 `SearchBook` 数组，可直接作为 `saveBook` 的输入。超时会把 `timedOut` 置为 `true` 并返回最近一次完整结果；尚无任何结果且搜索出错时返回错误信息。

#### 插入书籍

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = http://127.0.0.1:1122/saveBook
Method = POST
```

#### 删除书籍

`/deleteBook` 属于危险删除接口：无论「访问令牌保护」是否开启，都必须携带正确的 `X-Legado-Token`，且「危险操作开关」必须开启（默认开启；关闭后直接拒绝）。

```text
URL = http://127.0.0.1:1122/deleteBook
Method = POST
Headers = X-Legado-Token: <令牌>
Body = Book JSON（格式参考 Book.kt）
```

Web 页面删除书籍（含搜索试读后选择“不加入”）时也会按同样规则索取令牌。搜索试读的书在打开前已经写入书架，离开阅读页时会询问是否放入书架：选择“放入书架”不删除；选择“不加入”会请求删除，若未保存令牌会先弹出令牌输入框。**取消令牌输入或关闭令牌弹窗不会删除书籍**（书籍保留在书架）且导航正常完成，不会停留在阅读页；删除被服务端拒绝时弹窗会显示原因，可选择“重试移除”或“保留现状并退出”，选择“保留现状并退出”后离开页面，直接关闭该提示弹窗则留在阅读页继续阅读。

#### 获取所有书籍

```
URL = http://127.0.0.1:1122/getBookshelf
Method = GET
```

获取APP内的所有书籍。

#### 获取书籍章节列表

```
URL = http://127.0.0.1:1122/getChapterList?url=xxx
Method = GET
```

获取指定图书的章节列表。

#### 获取书籍内容

```
URL = http://127.0.0.1:1122/getBookContent?url=xxx&index=1
Method = GET
```

获取指定图书的第`index`章节的文本内容。

#### 获取封面

```
URL = http://127.0.0.1:1122/cover?path=xxxxx
Method = GET
```

#### 获取正文图片

```
URL = http://127.0.0.1:1122/image?url=${bookUrl}&path=${picUrl}&width=${width}
Method = GET
```

#### 保存书籍进度

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookProgress.kt)。

```
URL = http://127.0.0.1:1122/saveBookProgress
Method = POST
```

#### 典型流程

**搜书并加入书架**

1. `GET /searchBook?key=关键词&limit=20`，从 `data.books` 取一本书
2. `POST /saveBook`，`postData` 传该书的 JSON

**备份与恢复**

1. `GET /backup` 下载 zip
2. `POST /restoreBackup?restart=1&mode=lan`（body 为 zip）

#### 接口清单 `/llms.txt`

`GET /llms.txt` 不需要访问令牌，返回由应用内路由表实时生成的纯文本接口说明（UTF-8，`text/plain; charset=utf-8`，`Cache-Control: no-store`），可直接交给 AI 或脚本解析。内容包括：

- 当前 Web 端口（默认 `1122`）、MCP 端口（默认 `1236`）与 `/mcp` 地址；
- 令牌的配置位置与固定值说明、当前「访问令牌保护」的开关状态（不包含令牌值）；
- 请求约定、各接口请求体上限与 `[token]` / `[token*]` / `[dangerous]` / `[危险开关]` 标记；
- 50 个宿主静态 MCP 工具的分组与工具名、已安装扩展包声明的动态工具（只读注册表快照，不执行包代码），以及当前空闲自动停止设置；
- 全部 GET/POST 路由的方法、路径、参数与说明。

```
URL = http://127.0.0.1:1122/llms.txt
Method = GET
```

**`/saveBookSources` 的标记限制**：`/llms.txt` 的路由标记按固定路由元数据生成；覆盖式导入不是独立路由，而是 `/saveBookSources` 在 `mode=replace` 时的条件分支，所以 `/saveBookSources` 的路由行只标 `[token]`，没有在路由行上给出 `[token*]` 或 `[危险开关]`（`mode` 参数说明里写了 `replace` 需危险开关，文末「危险操作」也把覆盖式导入列入 `[危险开关]` 覆盖范围）。这与实际行为并不完全等价：按上文「插入多个书源or订阅源」，`mode=replace` 无论「访问令牌保护」是否开启都必须携带正确的 `X-Legado-Token`，且「危险操作开关」需开启；`mode=merge`（默认）只按 `[token]` 规则。客户端或脚本解析 `/llms.txt` 时，不要仅凭 `/saveBookSources` 行的 `[token]` 推断 `mode=replace` 的鉴权要求，请以本节说明和上文「插入多个书源or订阅源」「危险操作开关与严格令牌」为准。

#### 备份与恢复

`GET /backup` 生成并下载备份 zip（`application/zip`，带 `Content-Disposition` 文件名）。它使用与“局域网发送”相同的内容与语义（按当前备份内容选项导出）：不包含已保存的 Cookie、登录信息、源/书籍变量、WebDAV/远程服务器设置、直链上传设置、缓存；本地阅读字体与本地书籍原文件默认不包含，只有在“备份内容”中单独勾选后才会按所选导出（本地书籍还要求勾选“书架与分组”，且仅收录应用管理目录内、书架上的本地书，其它目录不会读取）。扩展包目录、MCP 权限数据、访问令牌、「访问令牌保护」「危险操作开关」以及 Web/MCP 自动开启授权等本机私有设置也不在导出或恢复范围内。临时导出目录在响应发送完毕后立即删除。

`GET /backup` 受严格令牌与危险操作开关保护：无论「访问令牌保护」是否开启，都必须携带正确的 `X-Legado-Token`，且「危险操作开关」需要开启（默认开启）。

```text
URL = http://127.0.0.1:1122/backup
Method = GET
Headers = X-Legado-Token: <令牌>
```

恢复有两种投递方式。两者同样必须携带正确的 `X-Legado-Token`（不受「访问令牌保护」开关影响）并开启「危险操作开关」，单次上传/下载上限 512 MB：

```text
# 直接上传 zip（restart/mode 是 query 参数，body 是原始 zip）
URL = http://127.0.0.1:1122/restoreBackup?restart=1&mode=lan
Method = POST
Headers = X-Legado-Token: <令牌>
Content-Type = application/octet-stream
Body = zip 二进制

# 让设备自行下载（JSON 请求体；也接受 postData=<JSON> 形式的原始请求体）
URL = http://127.0.0.1:1122/restoreBackupFromUrl
Method = POST
Headers = X-Legado-Token: <令牌>
Content-Type = application/json
Body = {"url":"http://nas/backup.zip","restart":false,"mode":"lan"}
```

- `mode`：`lan`（默认，与 `GET /backup` 的产出一致）或 `full`（应用内“备份”生成的完整备份，包含 Cookie/服务器配置等，可能需要先设置备份密码）；未知取值直接报错。**`GET /backup` 下载的 zip 应使用默认的 `mode=lan` 恢复**；对局域网备份使用 `mode=full` 会按完整备份语义恢复，书籍变量等可能被覆盖为空。
- `POST /restoreBackupFromUrl` 的 `url` 必填且只接受 `http`/`https`；下载连接超时 15 秒、读取超时 60 秒、跟随重定向，总大小超过 512MB 会中止；临时文件在请求结束后删除。
- 恢复顺序固定：先校验压缩包（zip 结构、条目数上限 50000、解压后总大小上限 2GB、路径穿越防护）并检查剩余空间，校验不通过不触碰现有数据；再自动生成一份恢复前备份（保留最近 3 份，位于 `files/web_restore/pre/`；`mode=full` 时优先完整备份，缺少备份密码等导致完整备份失败时回退为局域网语义，响应中的 `preRestoreMode` 会标明），生成失败则取消恢复；最后才与应用内恢复共用同一把锁和同一套恢复逻辑执行恢复。校验、空间检查或恢复前备份失败时直接返回错误，不执行恢复。
- 恢复开始后不会中途停止：请求方断开连接或超时不会打断已开始的恢复。执行顺序固定为：① 只读取并解析备份内容，不改动任何现有数据；② 应用封面/背景等媒体、阅读设置与主题等配置文件、偏好，每一处改动在执行前先登记撤销动作（配置文件的原内容、偏好在应用前的全部键值、媒体目录合并前的副本）；③ 所有数据表（书架、书源、订阅源、阅读进度、书签/高亮、替换规则、搜索历史、Cookie、封面规则、自动任务规则等）在**同一个数据库事务**内写入；④ 事务提交后只做收尾。主题与阅读界面配置文件先复制到临时文件、再替换原文件，复制失败时原文件保持不变并作为恢复失败处理。
- 恢复失败时（②、③ 任一步出错，或应用内恢复被用户取消）的状态：数据库事务未提交或已被撤销，数据库保持恢复前的状态；② 已应用的媒体、配置文件与偏好按登记的撤销动作恢复——被替换的配置文件写回原内容、原本不存在的文件被删除，偏好整体恢复为应用备份配置前的键值（备份新增的键被移除、被备份删掉的键被写回），被合并的媒体目录换回合并前的目录。
- 恢复执行出错时，接口在上述状态之下还会自动用恢复前备份回滚一次，作为第二道保险，然后返回 `isSuccess:false`，`errorMsg` 以“恢复出错：”开头并注明“已用恢复前备份回滚”及备份所在目录。这次回滚是合并写入（恢复前备份中存在的条目被写回原值，备份中没有的条目不会被删除）；此时数据已经回到恢复前的状态，回滚不改变这一结果。回滚本身失败时，`errorMsg` 注明“自动回滚未完成”并给出恢复前备份的完整路径，此时应立即用该文件（`POST /restoreBackup`，`mode` 与响应中的 `preRestoreMode` 对应：`full` 用 `mode=full`，其余用 `mode=lan`）手动恢复。
- 事务提交之后的收尾一律尽力执行，失败只写入应用日志，不视为恢复失败，也不触发回滚：保存替换规则的本地预览样例、重新计算自动任务调度时间、提示“恢复成功”、切换桌面图标、壁纸与主题刷新、更新“上次备份时间”。因此收尾失败时接口仍返回成功，界面主题可能要重启应用后才更新。
- 不在上述保证范围内的情况：(1) 恢复进行中进程被系统结束或设备断电——撤销动作只保存在内存中，来不及执行的会丢失；数据库由事务保证仍处于恢复前或已完整提交的状态，媒体目录在下一次恢复时会接续处理被中断的合并，但配置文件与偏好可能停留在已写入的备份内容，此时请用恢复前备份手动恢复。(2) 直链上传规则文件读取或写入失败只记录日志，不影响恢复结果。(3) `preRestoreMode` 为 `lan` 或 `lan_fallback` 时，恢复前备份不含 WebDAV 设置，也不含用户在“备份内容”中关闭的项目，自动回滚按恢复前备份重新写入时同样不包含它们。(4) 访问令牌、「访问令牌保护」「危险操作开关」、扩展包目录与 MCP 权限数据不在恢复或回滚的写入范围内。
- 备份中带有本地阅读字体或本地书籍副本时：阅读字体在数据库事务前安装并同步改写阅读配置中的字体路径；本地书籍副本在写入书架前先校验与现有书架的路径、同名同作者冲突及文件有效性，冲突或无效时本次恢复失败，不写入书架也不覆盖现有文件。若本机在“恢复忽略列表”中勾选了“本地书籍”，恢复时不解出压缩包中的 `localBooks/` 副本并跳过本地书。
- 恢复会覆盖书源、书架、阅读进度、阅读设置等数据；`mode=lan` 不恢复 Cookie、服务器设置、源/书籍变量等（备份中实际包含的本地阅读字体与本地书籍副本仍会按上一项恢复）。访问令牌、访问令牌保护、危险操作开关、扩展包目录与 MCP 权限数据不会被恢复覆盖。
- `restart`：`POST /restoreBackup` 的 query 传 `1` 或 `true`（不区分大小写），或 `POST /restoreBackupFromUrl` 的 JSON 中 `"restart":true`，恢复成功后会尽力重启应用；只有应用在前台且 MCP 服务未运行才会调度（延迟约 3 秒）。应用在后台时返回 `restartScheduled:false`、`restartSkipped:"app_in_background"`；MCP 服务正在运行时 fork 不会结束进程，返回 `restartSkipped:"mcp_service_running"`，需要调用方自行重启。
- 成功响应 `data` 形如 `{restored:true,needRestart:true,restartScheduled:<bool>,mode:"lan"|"full",preRestoreMode:"lan"|"full"|"lan_fallback",preRestoreBackupDir:"..."}`；请求重启但被跳过时另含 `restartSkipped`。

#### 危险操作开关与严格令牌

「我的 → 其它设置 → 危险操作开关」（`AppConfig.webDangerousOps`）在本 fork **默认开启**，可在设置中关闭。关闭时以下接口直接拒绝（不执行任何修改）：

- `GET /backup`（导出备份）
- `POST /restoreBackup`、`POST /restoreBackupFromUrl`
- `POST /deleteBook`、`POST /deleteBookSources`、`POST /deleteRssSources`、`POST /deleteReplaceRule`
- `POST /saveBookSources?mode=replace`（覆盖式导入）

以上接口无论「访问令牌保护」是否开启，都必须先配置并携带正确的 `X-Legado-Token`；未配置令牌时这些接口不可用。拒绝时返回的 `errorMsg` 会说明是令牌问题还是危险操作开关未开启（例如“危险操作必须携带正确的访问令牌（不受访问令牌保护开关影响）”“危险操作开关未开启（设置 → 其它设置 → 危险操作开关）”）。「危险操作开关」和「访问令牌保护」都是本机私有设置，不随备份导出或恢复。

保护范围不会因此扩大到其他接口：既有只读接口（如 `/getBookshelf`、`/getBookSources`、`/getChapterList` 等）和普通写接口（如 `/saveBook`、`/saveRssSource` 等）保持原有规则，仅受「访问令牌保护」开关控制，不需要危险操作开关。

### [Content Provider](/app/src/main/java/io/legado/app/api/ReaderProvider.kt)


* 本 fork 的 applicationId 为 `io.legado.ryz`；`providerHost` 为 `<应用包名>.readerProvider`（Manifest 中 `android:authorities="${applicationId}.readerProvider"`），即 `io.legado.ryz.readerProvider`，不同安装包（改包名构建）的地址随包名变化
* Manifest 中该 Provider 为 `android:exported="true"`，未声明自定义读写权限
* 以下出现的`providerHost`请自行替换

#### 插入单个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = content://providerHost/bookSource/insert
URL = content://providerHost/rssSource/insert
Method = insert
```

#### 插入多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/insert
URL = content://providerHost/rssSources/insert
Method = insert
```

#### 获取书源or订阅源

获取指定URL对应的书源信息。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSource/query?url=xxx
URL = content://providerHost/rssSource/query?url=xxx
Method = query
```

#### 获取所有书源or订阅源

获取APP内的所有订阅源。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSources/query
URL = content://providerHost/rssSources/query
Method = query
```

#### 删除多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/delete
URL = content://providerHost/rssSources/delete
Method = delete
```

#### 插入书籍

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = content://providerHost/book/insert
Method = insert
```

#### 获取所有书籍

获取APP内的所有书籍。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/books/query
Method = query
```

#### 获取书籍章节列表

获取指定图书的章节列表。   
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/chapter/query?url=xxx
Method = query
```

#### 获取书籍内容

获取指定图书的第`index`章节的文本内容。     
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/content/query?url=xxx&index=1
Method = query
```

#### 获取封面

```
URL = content://providerHost/book/cover/query?path=xxxx
Method = query
```
