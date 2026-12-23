# 阅读[API](/app/src/main/java/io/legado/app/api/controller)

## 对于[Web](/app/src/main/java/io/legado/app/web/)的配置

您需要先在设置中启用"Web 服务"。

> Web 服务默认监听手机网络接口，多数接口不提供身份认证，请仅在可信局域网中启用，使用后及时关闭。“访问令牌保护”默认开启，保护书源写入、搜索、调试、HTTP 日志和 MCP 接口；关闭后这些接口均可不带令牌访问，仅应在可信网络中使用。

保护开启时，旧 JSON 书源写入接口也必须通过 `X-Legado-Token` 提供令牌。搜索和调试 WebSocket 在 Upgrade 握手时使用 `Sec-WebSocket-Protocol: legado, legado.token.<令牌 UTF-8 字节的 base64url，无填充>`；固定协议必须位于第一项，服务端会在读取任何 WebSocket 帧前完成验证。浏览器同源状态不作为身份凭据；Web 页面中的令牌只保存在当前浏览器标签页会话中，关闭标签页或切换服务地址后需要重新输入。关闭访问令牌保护时，WebSocket 只需使用固定协议 `legado`。

## 使用

### Web

以下说明假设您的操作在本机进行。本 fork 的 Web 服务默认端口为 **1122**（`AppConfig.webPort`），MCP 服务默认端口为 **1236**；下面请求示例沿用的 **1234** 是上游历史示例端口，实际请替换为应用设置中的端口。  
如果您要从远程计算机访问[阅读]()，请将`127.0.0.1`替换成手机IP。

#### 插入单个书源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = http://127.0.0.1:1234/saveBookSource
Method = POST
```

#### 插入纯 JavaScript 单文件书源

请求 BODY 为纯 JavaScript 书源脚本文本，`Content-Type` 使用 `text/plain; charset=utf-8`，最大 1 MiB，并且必须提供正确的 `Content-Length`。HTTP 层会去除脚本文本首尾空白，应用随后复用编辑器的提取、校验和保存逻辑；等待其他保存和解析脚本各自最多 30 秒。

访问令牌保护开启时，请先在“设置 > 其他设置 > Web 与 MCP 访问令牌”中配置令牌，并通过 `X-Legado-Token` 请求头提供完全相同的值。令牌验证会在读取请求体之前完成。令牌不会进入应用备份，恢复或更换设备后需要重新配置。关闭保护后可省略令牌；使用明文 HTTP 时仍只能在可信网络中使用。

覆盖已有书源时会保留启用状态、发现开关、排序、权重、响应时间，以及脚本未声明时的原分组。书源有实质变化时会更新时间并回写脚本中的 `lastUpdateTime`；内容未变化时保留原时间。

接口按脚本声明的 `bookSourceUrl` 新建或覆盖。编辑已有脚本时可通过 `openedSourceUrl` 查询参数传入原书源 URL，以获得与应用内编辑器一致的改名和冲突检查语义。

```
URL = http://127.0.0.1:1234/saveJsSource?openedSourceUrl=原书源URL（可选）
Method = POST
Content-Type = text/plain; charset=utf-8
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

#### 插入多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1234/saveBookSources
URL = http://127.0.0.1:1234/saveRssSources
Method = POST
```

#### 获取书源

```
URL = http://127.0.0.1:1234/getBookSource?url=xxx
URL = http://127.0.0.1:1234/getRssSource?url=xxx
Method = GET
``` 

#### 获取所有书源or订阅源

```
URL = http://127.0.0.1:1234/getBookSources
URL = http://127.0.0.1:1234/getRssSources
Method = GET
```

#### 删除多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1234/deleteBookSources
URL = http://127.0.0.1:1234/deleteRssSources
Method = POST
```

#### 调试源

key为书源搜索关键词，tag为源链接

```
URL = ws://127.0.0.1:1235/bookSourceDebug
URL = ws://127.0.0.1:1235/rssSourceDebug
Message = { key: [String], tag: [String] }
```

#### HTTP 请求日志

HTTP 日志仅在设置中启用“记录 HTTP 日志”后写入内存，最多保留最近 50 条；请求和响应正文单次最多记录 8 KiB，
记录会在写入时脱敏认证信息、Cookie 和常见密钥字段。完整日志仍可能包含敏感业务数据，因此访问令牌保护开启时，
两个接口都要求通过 `X-Legado-Token` 提供访问令牌；关闭保护后也只应在可信局域网中使用。

```text
URL = http://127.0.0.1:1234/getHttpLogs?limit=50
URL = http://127.0.0.1:1234/getHttpLog?id=1
Method = GET
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

`getHttpLogs` 返回 `{ recording, logs }`，其中 `logs` 为摘要列表；`getHttpLog` 按 id 返回完整的已脱敏记录。

#### MCP 服务

应用可直接提供 Streamable HTTP MCP 服务，默认端口为 `1236`，端点为 `/mcp`（Web 服务默认端口为 `1122`，两者相互独立；旧文档/示例中的 `1234` 为历史端口示例）。服务与 Web 服务相互独立，
并复用“Web 与 MCP 访问令牌”。访问令牌保护开启时，启动前必须先配置非空令牌，所有 MCP 请求都必须携带 `X-Legado-Token`，缺失或错误时在 JSON-RPC 解析与任何工具派发前返回 HTTP 401；关闭保护后 MCP 可在未配置令牌时启动，请求也可省略该请求头。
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
“设置 > 其他设置 > MCP 空闲自动停止”中调整，设为 0 表示常驻、不自动停止。
请求处理期间（包括 `debug_source`、`eval_js`、`check_source` 等长任务）不会触发自动停止；
GET 事件流连接只刷新活动时间，不计为正在处理的请求，保持打开也不会阻止空闲停止；
未通过 `X-Legado-Token` 校验的请求也不会延长空闲时间。应用不会在系统开机时自动启动 MCP 服务。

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

服务还会将应用内置 Markdown 帮助文档作为只读 resources 暴露，URI 格式为 `legado://help/<文件名>`，
例如 `legado://help/jsHelp` 和 `legado://help/ruleHelp`。客户端可先列出 resources，再按 URI 读取；
返回内容使用 UTF-8 和 `text/markdown`，不会修改应用状态。

MCP 不新增 WebSocket 通道：该端点本身是 Streamable HTTP，进度与日志通知经 SDK 的 SSE 事件流下发；
另开 WS 会形成第二套握手鉴权面，并绕开现有的 Host/Origin 校验。上文
`ws://127.0.0.1:1235/bookSourceDebug` 等 WebSocket 属于 Web 服务（监听 Web 端口 + 1；Web 默认 1122 时为 1123，示例 1235 对应历史 Web 端口 1234），
与 MCP 端口（默认 `1236`）、`/mcp` 路径和 `X-Legado-Token` 鉴权相互独立，不承载 MCP 通知。
客户端需要保持 GET SSE 事件流才能实时收到 `notifications/progress`；事件流不可用时以工具结果为准。
批九新增的事件订阅（`subscribe_app_events` / `unsubscribe_app_events` / `get_app_events`）复用同一 SSE 事件流，
以 SDK `notifications/message`（logger=`legado.app_events`，data 含 `subscriptionId` 与 `event` 或 `gap`）推送；
覆盖范围与明确不覆盖项（WebView、独立下载器、native socket）见 `docs/mcp-debug.md` §5；事件订阅不刷新空闲停服计时，也不新增遥测、空闲轮询或 WebSocket。

#### 获取替换规则

```
URL = http://127.0.0.1:1234/getReplaceRules
Method = GET
```

#### 替换规则管理

请求BODY内容为`JSON`字符串，  
替换规则参考[这个文件](/app/src/main/java/io/legado/app/data/entities/ReplaceRule.kt)。

##### 删除

```
URL = http://127.0.0.1:1234/deleteReplaceRule
Method = POST
Body = [ReplaceRule]
```
##### 插入

```
URL = http://127.0.0.1:1234/saveReplaceRule
Method = POST
Body = [ReplaceRule]
```

##### 测试

返回测试文本text替换结果

```
URL = http://127.0.0.1:1234/testReplaceRule
Method = POST
Body = { rule: [ReplaceRule], text: [String] }
```

#### 搜索在线书籍

若想获取对应的书籍的目录正文 请先**插入书籍**以启用缓存，如果试读后决定不添加到书籍，请**删除书籍**

```
URL = ws://127.0.0.1:1235/searchBook
Message = { key: [String] }
```

#### 插入书籍

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = http://127.0.0.1:1234/saveBook
Method = POST
```

#### 删除书籍

```
URL = http://127.0.0.1:1234/deleteBook
Method = POST
```

#### 获取所有书籍

```
URL = http://127.0.0.1:1234/getBookshelf
Method = GET
```

获取APP内的所有书籍。

#### 获取书籍章节列表

```
URL = http://127.0.0.1:1234/getChapterList?url=xxx
Method = GET
```

获取指定图书的章节列表。

#### 获取书籍内容

```
URL = http://127.0.0.1:1234/getBookContent?url=xxx&index=1
Method = GET
```

获取指定图书的第`index`章节的文本内容。

#### 获取封面

```
URL = http://127.0.0.1:1234/cover?path=xxxxx
Method = GET
```

#### 获取正文图片

```
URL = http://127.0.0.1:1234/image?url=${bookUrl}&path=${picUrl}&width=${width}
Method = GET
```

#### 保存书籍进度

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookProgress.kt)。

```
URL = http://127.0.0.1:1234/saveBookProgress
Method = POST
```

### [Content Provider](/app/src/main/java/io/legado/app/api/ReaderProvider.kt)


* 需声明`io.legado.READ_WRITE`权限
* `providerHost`为`包名.readerProvider`, 如`io.legado.app.release.readerProvider`,不同包的地址不同,防止冲突安装失败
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
