# 扩展包 MCP 协议（pack-mcp）

本文描述扩展包在宿主 MCP 服务上的对外协议。依据源码：

- 宿主管理工具：`app/src/main/java/io/legado/app/web/mcp/McpPackTools.kt`
- 包工具投影：`app/src/main/java/io/legado/app/web/mcp/PackMcpBridge.kt`
- 响应封套：`app/src/main/java/io/legado/app/web/mcp/PackMcpJson.kt`、`app/src/main/java/io/legado/app/help/pack/PackJson.kt`
- 保留名与统一注册：`app/src/main/java/io/legado/app/help/pack/HostMcpToolNames.kt`、`app/src/main/java/io/legado/app/web/mcp/McpToolDescriptor.kt`、`McpToolRegistry.kt`、`McpLayerPolicy.kt`
- 批九 24 新工具完整 schema／授权矩阵／边界／示例：`docs/mcp-debug.md`（O8 交付；与本文互引）
- 自检报告：`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportStore.kt`、`modules/pack/src/main/java/io/legado/pack/api/PackResults.kt`、`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportProjector.kt`、`app/src/main/java/io/legado/app/help/pack/PackLogExport.kt`（契约断言：`app/src/test/java/io/legado/app/web/mcp/PackSelfTestJsonContractTest.kt`）

## 1. 端点与鉴权

- MCP 默认端口 **1236**、路径 `/mcp`、令牌头 `X-Legado-Token`（`AppConfig.mcpPort` 缺省 1236、`McpService.kt`、`McpAccess.kt` `TOKEN_HEADER`；路径 `/mcp` 依据 `McpAccess.PATH`）。
- Web 服务默认端口 **1122**（`AppConfig.webPort` 缺省 1122），与 MCP 服务相互独立；`docs`/`api.md` 中的 **1234** 端口是历史示例/旧文档示例，不是本 fork 默认值。
- 所有工具（宿主管理工具、批九 24 新工具与动态包工具）一律受全局 `X-Legado-Token` 保护（保护开启时缺/错令牌 HTTP 401，在 JSON-RPC 解析前）；**包工具不豁免**。
- 新 C/E 工具另有控制层准入，见 §7 与 `docs/mcp-debug.md` §1。
- 应用内帮助资源：`legado://help/mcpHelp`（MCP 工具说明）与 `legado://help/appHelp`（“MCP 服务与 Web 接口”连接步骤）；端点、令牌与空闲停止另见 `api.md`「MCP 服务」。
- 自动开启（可选，默认关闭）：可在“我的 → 其它设置”打开“自动开启 MCP 服务”，授权仅保存在本机、不随备份；需已同意隐私政策，只在每次冷启动后首个前台尝试一次，手动关闭或空闲停止后本次不再自动开启；访问令牌保护开启时还需已配置非空令牌，不会自动生成令牌；不注册开机广播（`docs/mcp-debug.md` §1.1）。

## 2. 响应封套

每个工具结果同时以文本与 `structuredContent` 携带同一对象（`PackMcpJson.fromPayload`）：

```json
{ "code": "OK", "data": { ... }, "message": null, "isError": false }
```

- 成功：`code = "OK"`、`isError = false`（`PackJson.kt`）。
- 旧 26 工具失败：`code` 为 `PackErrorCode` wire 值（如 `PACK_NOT_FOUND`、`INVALID_REQUEST`）或 `REPORT_NOT_FOUND`，`isError = true`；诊断失败时 `data` 为完整 `PackDiagnostic` 对象（code/message/path/details）。
- 批九 24 新工具失败：`code` 可为新增 MCP 码 `CONTROL_LAYER_LOCKED`、`TOOL_DISABLED`、`DIAGNOSTICS_UNAVAILABLE`、`CURSOR_EXPIRED`、`SUBSCRIPTION_LIMIT`、`SUBSCRIPTION_NOT_FOUND`、`IMPORT_PREVIEW_EXPIRED`、`IMPORT_CONFIRMATION_MISMATCH`、`PRECONDITION_FAILED` 或沿用码；`data` 统一 `{"schemaVersion":1,"reason":"<≤128 字节>","guidance":"<string|null>"}`，`message` 非空。完整枚举见 `docs/mcp-debug.md` §2.2。
- `pack_call`（E）经包运行时得到的成功/失败结果沿用 `PackJson.result` 六键 `{code,data,message,isError,requestId,elapsedMs}`；准入前失败使用上面的新失败封套（不伪造 `requestId`）。
- 超时/取消映射为 `TIMEOUT`/`CANCELLED`，不会伪装成成功。
- 宿主内置工具也使用同一封套：`McpToolServer` 的 13 个书源/调试工具和 `McpReadTools` 的 4 个阅读工具。
  内置工具另有 `NOT_FOUND`、`BUSY`、`SERVICE_UNAVAILABLE`、`SCRIPT_ERROR` 错误码。

## 3. 宿主管理工具（`McpPackTools.register`）

这些工具属于宿主，不受包授权管理，但同样需要令牌：

| 工具 | 入参 | 语义 |
| --- | --- | --- |
| `pack_list` | 无 | 列出已安装包、启用状态、声明工具/路由/自检、写授权状态、注册告警 |
| `pack_info` | `id`（必填） | 单包 manifest 元数据；**不执行包代码** |
| `pack_selftest` | `id`（必填） | 执行声明的自检，返回绑定 runId 的完整报告 |
| `pack_selftest_report` | `id` 必填、`runId` 可选 | 只读查询既有报告；runId 省略取最新；不存在时报 `REPORT_NOT_FOUND` |
| `pack_tool_permissions` | `id`（必填） | 列出声明工具与当前写入授权状态 |
| `pack_set_write_tool` | `id`、`tool`、`enabled`（均必填） | 显式启停写工具；仅 manifest 标记 `write` 的工具可授权 |
| `pack_set_enabled` | `id`、`enabled`（必填） | 启停包；禁用立即撤销 MCP 工具注册，已登记回调带 epoch 校验 |
| `pack_uninstall` | `id`（必填） | 卸载并撤销注册，返回残留文件与 `NEEDS_RESTART` 状态；有残留时返回 `RESIDUAL_FILES` 错误 |
| `pack_metrics` | `id`（必填） | 只读查询该包的进程内计量快照；不执行包代码、不触发加载/恢复/自检，字段见 §3.1 |

### 3.1 `pack_metrics`（只读计量快照）

`pack_metrics` 是批八新增的**唯一**只读计量工具（注册于 `McpPackTools.kt`，`readOnlyHint=true`）：

- 入参只有 `id`（必填）；任何未知参数（包括 `reset`/`interval`/`watch`）都返回 `INVALID_REQUEST`。不支持重置、轮询或订阅。
- 不执行包代码、不触发 provider/worker/scope 懒加载、不触发恢复或自检，也不改变计数器；读不到 manager 时显式失败，不伪造空 0。
- 错误与封套：reader 未解析（manager 不在本进程或未实现）→ `METRICS_UNAVAILABLE`（裸 string code，不是 `PackErrorCode` wire）；未知包 → `PACK_NOT_FOUND`；参数/id 格式非法 → `INVALID_REQUEST`；读取期间包换代/卸载 → `CANCELLED`；KV 目录不可列等读失败 → `IO_FAILED`。成功时 `text` 与 `structuredContent` 是同一个 `{code:"OK",data,...}` 对象。

成功 `data` 的字段（`PackJson.metricsSnapshot` / `PackMetricsSnapshot.kt`）：

| 字段 | 类型 | 语义 |
| --- | --- | --- |
| `schemaVersion` | integer | 固定 `1` |
| `pack` | object | `{id, revision(64 位小写 hex), epoch(integer≥0)}`，读取结束时已核对仍为同一代 |
| `counters.elapsedMs` | integer 或 decimal-string | 该 record 生命周期内框架中介的累计耗时（毫秒） |
| `counters.workerCpuMs` | integer/decimal-string 或 `null` | 仅 pack worker **当前线程** CPU；无时钟/采样失败/尚未采样为 `null`，不伪填 0；原因见 `notes` |
| `counters.networkBytesIn` | integer 或 decimal-string | 框架 HTTP 原语累计入站字节 |
| `counters.networkBytesOut` | integer 或 decimal-string | 框架 HTTP 原语累计出站字节 |
| `counters.logBytes` | integer 或 decimal-string | 框架日志累计字节 |
| `counters.queueRejectedCount` | integer 或 decimal-string | worker 队列满导致的拒绝次数（关闭/停用不混计） |
| `counters.timeoutCount` | integer 或 decimal-string | 每 requestId 至多一次的排队/运行/NEEDS_RESTART/迟到超时合计 |
| `kv.usedBytes` | integer 或 decimal-string | 已提交 `.kv` 文件总长（含 key/格式头，不含 tmp/bak） |
| `kv.limitBytes` | integer 或 decimal-string | 固定 `67108864`（64 MiB） |
| `kv.basis` | string | 固定 `"committed-kv-file-bytes"` |
| `worker.queueDepth` / `worker.queueCapacity` | integer | 无 worker 时为 `0/0`，读取不新建线程 |
| `worker.running` / `worker.quarantined` | boolean | 当前是否运行 / 是否处于需重启隔离态 |
| `caches.http.scope` | string | 固定 `"pack-epoch"` |
| `caches.http.proxyClientCount` / `proxyClientLimit` | integer | 当前 (id,revision,epoch) 的代理客户端键数 / 上限 `32` |
| `caches.http.directClientCreated` | boolean | Direct 惰性槽是否已创建 |
| `caches.http.namedJarCount` | integer | 命名 Cookie 罐派生客户端数（不列出罐名/代理/凭证） |
| `caches.http.reason` | string，可选 | scope 未创建时 `"scope-not-initialized"`（数值全 0 的 known-empty） |
| `caches.js` | object 或 `null` | 宿主级共享 JS 编译缓存：`{scope:"host-provider", entries, sourceChars, maxEntries:32, maxSourceChars:8388608, reason?}`；字符数不是内存字节，不归属本包 |
| `caches.dex` | object 或 `null` | 宿主级共享 DEX loader 缓存：`{scope:"host-provider", loaders, maxLoaders:32, evictable:false, reason?}`；不声称已卸载或实际堆占用 |
| `lifetime.counters` | string | 固定 `"current-record-in-process"` |
| `lifetime.generation` | integer | manager 作用域内 record 替换代数；进程重启归零 |
| `lifetime.measurementEpoch` | integer | 当前 `pack.epoch`，与 generation 一起标识计量生命周期 |
| `notes` | array<string> | 状态注记：`counter-overflow`、`cpu-clock-unavailable`、`cpu-sample-failed`、`cpu-not-sampled`、`cpuIncomplete` 等；空数组合法 |
| `limitations` | array<string> | 固定限制说明（可信 DEX/native 可绕过原语、CPU 只含 worker 当前线程、JS/DEX 缓存宿主共享、快照子项非全局原子）；宿主运行时统计缺失时追加 `caches.js=null: host-runtime-metrics-unavailable` 等 |

- **大整数编码**：所有计数/字节字段为非负整数；≤ `2^53-1` 输出 JSON number，超过时输出十进制字符串，绝不静默丢精度。客户端应按 `integer | decimal-string` 解析。
- **生命周期**：计数属于当前进程内 record，不持久化、无时序采样；reimport 换代时 generation 自增并归零计数，disable/enable 保留当前 record 计数。快照各子项在各自锁/文件系统下读取，非全局原子；读取期间换代以 `CANCELLED` 失败，不把两代数据拼在一起。
- **范围**：只覆盖框架中介路径。可信 DEX/native 自开 socket/线程可绕过计数；`caches.js`/`caches.dex` 是宿主共享 provider 状态，不是本包独占占用；HTTP 缓存用量是客户端条目数，不是连接池字节。
- **版本边界**：`pack_metrics` 自宿主 `3.26121801`（versionCode `38551`）起提供。更早的宿主没有该工具（`tools/list` 不出现，按未知工具失败）；既有 `pack_selftest`/`pack_selftest_report` 报告 schema 不因本工具改变，X3 计量字段只出现在 `pack_metrics` 的 `data` 中。

### 3.2 静态 50 工具总表（26 旧 + 24 新）与动态包工具

宿主静态工具共 **50** 个（全部由 `McpToolRegistry` 的 `McpToolDescriptor` 派生，无第二份硬编码名单；动态包工具另计）：

| 组 | 数量 | 工具名 | 授权层 | 默认门 / 说明 |
| --- | --- | --- | --- | --- |
| 旧内置（`McpToolServer` 13 + `McpReadTools` 4） | 17 | `save_source` `debug_source` `list_sources` `get_source` `delete_sources` `get_http_logs` `get_http_log` `set_http_log_recording` `get_cookies` `set_cookie` `clear_cookies` `eval_js` `check_source` `get_bookshelf` `get_reading_progress` `search_books` `get_book_content` | 四数据写 `save_source`/`delete_sources`/`set_cookie`/`clear_cookies` 为 `LEGACY_O7`；其余 13 为 `LEGACY` | 仅四件默认关（`TOOL_DISABLED`）；其余保持既有全局令牌语义，不套新控制锁 |
| 旧包管理（`McpPackTools`） | 9 | `pack_list` `pack_info` `pack_selftest` `pack_selftest_report` `pack_tool_permissions` `pack_set_write_tool` `pack_set_enabled` `pack_uninstall` `pack_metrics` | 全部 `LEGACY` | 不套 O7/控制锁；`pack_metrics` 为批八只读计量快照 |
| 批九 R 只读内省/观测 | 13 | `get_app_state` `get_database_stats` `get_storage_stats` `get_app_settings` `get_update_state` `get_app_logs` `get_crash_logs` `get_pack_events` `get_read_aloud_state` `get_mcp_permissions` `subscribe_app_events` `unsubscribe_app_events` `get_app_events` | 全部 `READ_DIAGNOSTIC` | 无逐工具授权门、不检查控制锁；仍继承全局令牌与 Host/Origin；`annotations.readOnlyHint=true, openWorldHint=false` |
| 批九 C 控制 | 10 | `pack_import_prepare` `pack_import_commit` `pack_import_discard` `check_app_update` `navigate_app` `set_app_setting` `control_app_service` `control_read_aloud` `set_reading_progress` `set_mcp_tool_enabled` | 全部 `CONTROL` | 保护开启 + 非空令牌 + 请求级认证证明（代次匹配）才放行；否则 `CONTROL_LAYER_LOCKED`；`pack_import_prepare` 的 `openWorldHint=true`，其余 `false` |
| 批九 E 执行 | 1 | `pack_call` | `EXECUTION` | 同控制层门 + 宿主命令授权/包门；`readOnlyHint=false, openWorldHint=true` |
| 动态包工具 | 另计 | manifest `mcpTools` 声明的裸名工具（如 `demo_add`）经 `PackMcpBridge` 安装，`owner=PACK` + `packRef` | 全部 `LEGACY` | 不得命中 50 个保留名（大小写不敏感）；`write:true` 默认不授权；禁用/卸载/升级即时撤销注册 |

**50 静态工具合计**：17 + 9 + 13 + 10 + 1 = **50**（= 旧 26 + 新 24）。批九 24 新工具的完整 input/output JSON Schema、授权矩阵、错误枚举、SSE 契约与示例见 **`docs/mcp-debug.md`**；旧 26 工具的详细信息见 `api.md`（17 内置）与本文 §3（9 包管理）。

**版本边界**：批九 24 新工具（含 G2 `pack_call` 与 O7 四数据写开关 `set_mcp_tool_enabled`/`LEGACY_O7` 默认关语义）自宿主 `3.26122313`（versionCode `38553`）起提供；更早的宿主 `tools/list` 不出现这些新工具，旧 26 工具保持既有行为。`packLib` 保持 `1.0.0`，manifest 版本门不变。

## 4. 自检报告结构（MCP data / 磁盘 JSON / logs.zip 投影）

自检报告有三层投影，字段不同，不能互相冒充：

| 层 | 产生位置 | 读者 |
| --- | --- | --- |
| MCP `data` | `PackJson.report`（`app/src/main/java/io/legado/app/help/pack/PackJson.kt`），由 `McpPackTools.selftestResult`／`McpPackTools.reportResult` 包进 `PackMcpJson` 封套 | `pack_selftest`、`pack_selftest_report` 的 `structuredContent.data` |
| 磁盘 codec | `SelfTestCodec.encode`／`SelfTestCodec.decode`（`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportStore.kt`） | `<packs>/<packId>/self-tests/<runId>.json` 与 `latest` 指针（`PackStorageLayout.selfTestDir`） |
| logs.zip 投影 | `SelfTestReportProjector.project`（`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportProjector.kt`） | `logs.zip` 内 `pack-reports/<packId>/<runId>.json`（`PackLogExport.stage`） |

**MCP `data` 不是磁盘文件原样读取。** `pack_selftest` 执行自检后投影；`pack_selftest_report` 只读取既有报告（`McpPackTools.reportResult`，`runId` 省略取最新，不执行自检）。内部数据类为 `SelfTestReport`／`SelfTestCaseResult`／`PackMetrics`（`modules/pack/src/main/java/io/legado/pack/api/PackResults.kt`）。

### 4.1 顶层字段对照

| 含义 | MCP `data` | 磁盘 codec | logs.zip 投影 | 类型与语义 |
| --- | --- | --- | --- | --- |
| 运行标识 | `runId` | `runId` | `runId` | string；`[A-Za-z0-9_-]{1,64}`（`PackRoutes.isValidRunId`）；实际由 `DefaultPackManager.newRunId` 生成，形如 16 位时间戳 hex + `-` + 16 位随机 hex |
| 包引用 | `pack` | `packRef` | `ref` | object：`id`(string)、`revision`(64 位小写 hex)、`epoch`(integer≥0)；三者子字段同形，仅键名不同 |
| 开始时间 | `startedAtEpochMs` | `startedAtEpochMs` | `startedAt` | integer，Unix 毫秒 |
| 结束时间 | `finishedAtEpochMs` | `finishedAtEpochMs` | `finishedAt` | integer，Unix 毫秒；`finished ≥ started`（`SelfTestReport` 构造约束） |
| 总判定 | `passed` | 不序列化（派生） | `status`：`"passed"`／`"failed"` | MCP boolean；投影是 string，不是同名字段 |
| 指标 | `metrics` | `metrics` | `metrics` | object，六字段见 4.2 |
| 用例 | `cases` | `cases` | `cases` | array，元素见 4.3 |
| 诊断 | `diagnostics` | `diagnostics` | `diagnostics` | array，元素见 4.4 |
| 红牌 | `redCards` | 不序列化（派生） | 无 | array<diagnostic>，`diagnostics` 中 `severity=RED_CARD` 的子集 |
| 失败用例名 | `failedCases` | 不序列化（派生） | 无 | array<string>；非 PASS 且非 SKIP 的 case 名 |
| 导出摘要 | 无 | 无 | `summary` | object，固定 `{"kind":"self_test"}` |

派生值由 `SelfTestReport` 计算（`SelfTestReport.passed`／`redCards`／`failedCases`，`PackResults.kt`）：

- `passed = cases 非空 && 所有 case 状态为 PASS && 没有红牌`。**含 SKIP 的报告一定 `passed=false`**，即使没有 FAIL/ERROR/TIMEOUT。
- `redCards = diagnostics.filter { severity == RED_CARD }`；severity 由 `PackErrorCode.severity` 决定（`PackDiagnostic.severity` 由 code 派生，`PackErrors.kt`），客户端不能自行降级或猜码。
- `failedCases = cases.filter { status != PASS && status != SKIP }`；SKIP 不出现在该数组，但仍使 `passed=false`。

### 4.2 metrics 六字段

| 字段 | 三层是否同名 | 类型 | 语义 |
| --- | --- | --- | --- |
| `elapsedMs` | 是 | integer≥0 | 自检前后 metrics 差量的耗时，不等同墙钟 `finished-start`（`PackMetricsTracker.delta`） |
| `workerCpuMs` | 是 | integer≥0 或 `null` | 无法计量、采样失败或换代时必须是 `null`，不得伪填 0；批八起自检差量在同一 measurementEpoch 且前后采样有效时给出整数毫秒（仅 worker 当前线程 CPU，不含排队/HTTP 等待），否则 `null` 并在 notes 说明原因 |
| `networkBytesIn` | 是 | integer≥0 | 框架网络原语计量，不是进程全流量 |
| `networkBytesOut` | 是 | integer≥0 | 同上 |
| `logBytes` | 是 | integer≥0 | 框架日志计量 |
| `notes` | 是 | array<string>，可为空 | 说明 trusted DEX/native 可绕过原语，指标不代表完整审计（`PackMetrics` 类注释、`DefaultPackManager.trustNotes`）。空数组合法 |

logs.zip 投影在超限时会省略 notes **内容**为空数组（键仍在），见 4.6。

### 4.3 cases 五字段

| 含义 | MCP `data.cases[]` | 磁盘 `cases[]` | logs.zip `cases[]` |
| --- | --- | --- | --- |
| 名称 | `name` | `name` | `name`（自由文本，经安全处理） |
| 状态 | `status` | `status` | `status` |
| 消息 | `message`：string 或 `null` | 同左 | 同左（自由文本，经安全处理） |
| 输出数据 | `data`：任意 JSON 值或 `null` | `dataJson`：**JSON 文本 string 或 `null`，不是嵌套对象** | `dataJson`：同磁盘，经安全处理 |
| 耗时 | `elapsedMs`：integer≥0 | 同左 | 同左 |

- `status` 精确枚举 `PASS/FAIL/ERROR/TIMEOUT/SKIP`（`SelfTestStatus`，`PackResults.kt`）；磁盘 decode 遇未知状态报 `MANIFEST_INVALID`（`SelfTestCodec.decode`）。
- MCP 的 `data` 由磁盘 `dataJson` 解析而来（`PackJson.dataElement`，由 `PackJson.report` 对每个用例调用）：合法 JSON 转为对应值；空白/null 转为 `null`；非法 JSON 保留为原文字符串，封套仍合法。
- `dataJson` 来自自检命令结果 JSON，沿命令结果上限 `PackJsProtocol.MAX_JSON_CHARS = 1,048,576`（`DefaultPackManager.runPlan` 对命令结果、`DefaultPackManager.invokeComponentOnWorker` 对组件结果做上限校验，超限报 `IMPORT_LIMIT_EXCEEDED`）；报告 codec 不再二次裁剪。

### 4.4 diagnostics 差异

| 字段 | MCP `diagnostics[]`／`redCards[]` | 磁盘 `diagnostics[]` | logs.zip `diagnostics[]` |
| --- | --- | --- | --- |
| `code` | string（wire） | string（wire）；decode 校验必须是已知 `PackErrorCode`（`SelfTestCodec.decodeDiagnostic` 按 `PackErrorCode.wire` 反查） | string（wire） |
| `message` | string | string | string（经安全处理） |
| `path` | string 或 `null`（键始终存在） | 仅非 null 时写出；null 时**省略该键**（`SelfTestCodec.appendDiagnostic`） | string 或 `null`（键始终存在） |
| `severity` | `INFO`／`WARNING`／`RED_CARD`，由 code 派生（`PackErrorCode.severity`／`PackDiagnostic.severity`） | 不写；decode 由 code 重建 | 不写 |
| `redCard` | boolean，等于 `severity == RED_CARD` | 不写 | 不写 |
| `details` | object<string,string> | object<string,string>，空为 `{}` | object<string,string>，敏感键/值经安全处理 |

MCP 的 `redCards` 是 `diagnostics` 的过滤副本，不是第二份独立数据。磁盘把 severity/redCard 视为派生值，不落盘；客户端由 wire code 映射 severity 时必须与 `PackErrorCode` 一致。

### 4.5 持久化语义

- 路径：`<packs>/<packId>/self-tests/<runId>.json`，另加 `latest` 指针文件（`PackStorageLayout.selfTestDir`、`SelfTestReportStore.LATEST_FILE`）。
- 保存：先原子写 `<runId>.json`，再原子写 `latest`（`SelfTestReportStore.save`）。两步**各自**通过 `tmp + fsync + rename` 原子替换（`AtomicFiles.writeBytes`／`AtomicFiles.writeText`），但不宣称两步是一个事务：进程在两次写之间退出时可能只有报告文件、没有指针，读取会走文件名降序回退。
- 保留：每次保存后按 `lastModified` 从旧到新清理，**每包最多 20 份**报告（当前写入的一份保留），`latest` 不计入（`SelfTestReportStore.prune`、`SelfTestReportStore.MAX_REPORTS`）。
- 读取：`runId` 给出时只读该文件；缺省时先读 `latest`（指针读取上限 128 字节），指针无效或报告损坏时按文件名降序找首份可解码报告，**不保证**按 `finishedAt` 全局最大（`SelfTestReportStore.load`）。
- 读上限：单文件 **16 MiB bytes**（`SelfTestReportStore.MAX_REPORT_BYTES`），JSON 解析另限 **16 Mi 字符**（`SelfTestCodec.MAX_REPORT_CHARS`）。超限、损坏或文件名与 runId 不符时读取失败：`onStorageFailure` 收到 `IO_FAILED` 诊断，`load` 返回 `null`（`SelfTestReportStore.loadFile`）。**这是读取上限，不是截断**：encode 没有等量裁剪逻辑，超长报告无法被读取，而不是被部分解析。
- 管理器边界：`DefaultPackManager` 只在包引用仍是当前代次时保存；包已换代/移除时报告追加 `CANCELLED` 诊断且不落盘；保存失败追加 `IO_FAILED` 诊断（`DefaultPackManager.selfTestBlocking`）。因此 `pack_selftest` 返回的报告**不保证**已持久化。
- `pack_selftest_report` 的 `runId` 缺省只读既有最新报告，不运行自检（`McpPackTools.reportResult`）；runId 格式非法返回 `INVALID_REQUEST`，查不到返回 `REPORT_NOT_FOUND`（同在 `McpPackTools.reportResult`）。

### 4.6 logs.zip 安全投影与裁剪

logs.zip 的扩展分支每包只导出**一份**既有报告：优先管理器返回的 latest 指针报告，否则取 `finishedAt` 最大者（同值按 `runId` 稳定排序）（`SelfTestReportProjector.selectLatest`）。该投影的既有断言在 `modules/pack/src/test/java/io/legado/pack/diagnostics/PackSupportSnapshotTest.kt`。

- 单包上限 **128 KiB**（`SelfTestReportProjector.MAX_PROJECTED_BYTES`；`PackLogExport.MAX_REPORT_BYTES_PER_PACK`）；写入 `pack-reports/<packId>/<runId>.json`（`PackLogExport.stage`）。
- 分级省略（`SelfTestReportProjector.project`）：先尝试完整投影（cases + diagnostics + notes）；超过 128 KiB 时省略 cases/diagnostics 明细（两键保留为空数组），保留头部与 metrics/notes；仍超限时再把 notes 内容省略为空数组。头部（runId、ref、status、startedAt、finishedAt、metrics、summary.kind）始终保留。
- 自由文本走既有安全处理：4 KiB 字段上限、敏感键省略、URL/PEM 处理、嵌套 JSON 有界展开（`PackDiagnosticsRedaction.MAX_FIELD_BYTES`；`SelfTestReportProjector.project`）。
- 若省略后仍超过 128 KiB，`PackLogExport` **跳过该报告**并在 `export-summary.txt` 写 `pack-report-skipped:<packId>:over-budget` 告警，不输出半截 JSON（`PackLogExport.stage`）。
- 投影键名与 MCP 不同：`ref`（不是 `pack`）、`status`（不是 `passed`）、`startedAt`／`finishedAt`（不是 `...EpochMs`）、`summary.kind`；投影没有 `redCards`／`failedCases`。原报告和 MCP 响应不因导出被改写或自动脱敏。

### 4.7 完整示例

以下示例由 JVM 测试 `io.legado.app.web.mcp.PackSelfTestJsonContractTest` 构造的样例报告经**真实生产投影**生成：磁盘 JSON 来自 `SelfTestReportStore.save()` 实际写出的 `<runId>.json`，封套来自 `PackMcpJson.success(PackJson.report(report))`；测试同时断言完整 key 集合与派生字段。原始输出存于 `.zcode/batch7-selftest-schema/`（`example-disk-raw.json`、`example-mcp-envelope-raw.json`）。样例是覆盖 null CPU、空 notes、PASS／SKIP／ERROR、data 为对象／标量／null 与一条红牌诊断的合成报告，**不是**设备上某次真实自检的运行记录；内容逐字段由 codec/投影生成，仅排版为人工缩进。

MCP `pack_selftest` 返回的完整封套（`structuredContent`）：

```json
{
  "code": "OK",
  "data": {
    "runId": "0193a5c1d2e3f4a5-0011223344556677",
    "pack": {
      "id": "batch6-kv-marker",
      "revision": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
      "epoch": 3
    },
    "startedAtEpochMs": 1765200000000,
    "finishedAtEpochMs": 1765200001234,
    "passed": false,
    "cases": [
      {
        "name": "require-marker",
        "status": "PASS",
        "message": null,
        "data": {
          "ok": true,
          "marker": "batch6-marker"
        },
        "elapsedMs": 12
      },
      {
        "name": "format-probe",
        "status": "PASS",
        "message": null,
        "data": "v1",
        "elapsedMs": 1
      },
      {
        "name": "network-probe",
        "status": "SKIP",
        "message": "network capability not declared",
        "data": null,
        "elapsedMs": 0
      },
      {
        "name": "vm-probe",
        "status": "ERROR",
        "message": "component needs a process restart",
        "data": null,
        "elapsedMs": 7
      }
    ],
    "metrics": {
      "elapsedMs": 1234,
      "workerCpuMs": null,
      "networkBytesIn": 0,
      "networkBytesOut": 0,
      "logBytes": 42,
      "notes": []
    },
    "diagnostics": [
      {
        "code": "NEEDS_RESTART",
        "message": "component needs a process restart",
        "path": "components/main",
        "severity": "RED_CARD",
        "redCard": true,
        "details": {
          "component": "main"
        }
      }
    ],
    "redCards": [
      {
        "code": "NEEDS_RESTART",
        "message": "component needs a process restart",
        "path": "components/main",
        "severity": "RED_CARD",
        "redCard": true,
        "details": {
          "component": "main"
        }
      }
    ],
    "failedCases": [
      "vm-probe"
    ]
  },
  "message": null,
  "isError": false
}
```

同一报告在磁盘 `<packs>/batch6-kv-marker/self-tests/0193a5c1d2e3f4a5-0011223344556677.json` 的实际内容：

```json
{
  "runId": "0193a5c1d2e3f4a5-0011223344556677",
  "packRef": {
    "id": "batch6-kv-marker",
    "revision": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
    "epoch": 3
  },
  "startedAtEpochMs": 1765200000000,
  "finishedAtEpochMs": 1765200001234,
  "metrics": {
    "elapsedMs": 1234,
    "workerCpuMs": null,
    "networkBytesIn": 0,
    "networkBytesOut": 0,
    "logBytes": 42,
    "notes": []
  },
  "cases": [
    {
      "name": "require-marker",
      "status": "PASS",
      "message": null,
      "dataJson": "{\"ok\":true,\"marker\":\"batch6-marker\"}",
      "elapsedMs": 12
    },
    {
      "name": "format-probe",
      "status": "PASS",
      "message": null,
      "dataJson": "\"v1\"",
      "elapsedMs": 1
    },
    {
      "name": "network-probe",
      "status": "SKIP",
      "message": "network capability not declared",
      "dataJson": null,
      "elapsedMs": 0
    },
    {
      "name": "vm-probe",
      "status": "ERROR",
      "message": "component needs a process restart",
      "dataJson": null,
      "elapsedMs": 7
    }
  ],
  "diagnostics": [
    {
      "code": "NEEDS_RESTART",
      "message": "component needs a process restart",
      "path": "components/main",
      "details": {
        "component": "main"
      }
    }
  ]
}
```

对照要点：`passed` 为 `false` 是因为存在 SKIP（`network-probe`）和一张红牌；`failedCases` 只含 `vm-probe`（ERROR），不含 SKIP 用例。磁盘没有 `passed`／`redCards`／`failedCases`／`severity`／`redCard`，MCP 没有 `dataJson`／`packRef`／`summary`。

## 5. 包声明工具的注册（`PackMcpBridge.kt`）

- 包 manifest 的 `mcpTools` 由 bridge 投影到**全局共享**的一个 MCP Server，注册名就是 manifest 里的**裸工具名**（如 `demo_add`），不加前缀（`PackMcpBridge.onSnapshot` 收集 `desired[spec.name]`，`PackMcpBridge.installLocked` 以该名注册 `Tool(name = name…)`）。
- **保留名**（大小写不敏感）不得使用，manifest 校验即报 `TOOL_CONFLICT`（`HostMcpToolNames.RESERVED`，共 50 个静态宿主名；`tools/pack-check.html` 的 `HOST_RESERVED_TOOLS` 镜像由 `tools/pack-check.test.mjs` 逐项核对）：
  - BUILTIN（17）：`save_source`、`debug_source`、`list_sources`、`get_source`、`delete_sources`、`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、`clear_cookies`、`eval_js`、`check_source`、`get_bookshelf`、`get_reading_progress`、`search_books`、`get_book_content`
  - PACK_MANAGEMENT（9）：上表 9 个 `pack_*` 工具（含只读 `pack_metrics`）
  - READ_DIAGNOSTIC（13）：`get_app_state`、`get_database_stats`、`get_storage_stats`、`get_app_settings`、`get_update_state`、`get_app_logs`、`get_crash_logs`、`get_pack_events`、`get_read_aloud_state`、`get_mcp_permissions`、`subscribe_app_events`、`unsubscribe_app_events`、`get_app_events`
  - CONTROL（10）：`pack_import_prepare`、`pack_import_commit`、`pack_import_discard`、`check_app_update`、`navigate_app`、`set_app_setting`、`control_app_service`、`control_read_aloud`、`set_reading_progress`、`set_mcp_tool_enabled`
  - EXECUTION（1）：`pack_call`
- 统一注册器（M-01）对动态工具做 `owner=PACK` + `packRef` 管理：保留名与大小写冲突拒绝；`removePackTool` 只删除同包条目，`remove/retry` 不误删宿主工具；动态桥仍消费 `PackRegistry` 快照并复验 manager；同一注册器驱动 `tools/list` 与 `notifications/tools/list_changed`。
- 同名冲突在注册表阶段报 `REGISTRATION_CONFLICT`/`TOOL_CONFLICT`；注册失败的包会得到告警（可通过 `pack_list`/`pack_info` 的 `mcpWarnings` 读取），不静默丢弃。
- 注册的 `Tool` 带注解：读工具 `readOnlyHint=true`；写工具 `destructiveHint=true`；并带元数据：
  ```json
  {
    "io.legado.pack/id": "<packId>",
    "io.legado.pack/revision": "<64位hex>",
    "io.legado.pack/epoch": 1,
    "io.legado.pack/tool": "demo_add",
    "io.legado.pack/declaredWrite": false
  }
  ```
- 服务器开启 `tools.listChanged`：启停/卸载/升级导致工具增删时向所有在线 session 推送 `notifications/tools/list_changed`，客户端无需自行轮询。
- 每个工具 handler 捕获注册时的 `PackRegistration`；调用经 `PackInvocation` 以 `expectedRef`+epoch 原子入队，禁用/升级后的旧闭包不会派发到新 revision。
- **写工具默认关闭**：`write:true` 的工具须先 `pack_set_write_tool` 授权，否则调用返回 `PERMISSION_DENIED`。
- 禁用/卸载同步撤销宿主写授权与 MCP 注册。

## 6. 端到端示例：`demo_add`

样例包 `sample-packs/mock-mcp-demo-add/mock-mcp-demo-add.pack.js`（单文件 JS 包，声明 `MCP_TOOLS` 能力、`add` 命令、`demo_add` 工具与 inputSchema）。

导入并启用后 `tools/list` 中出现：

```json
{
  "name": "demo_add",
  "description": "（扩展包 mock-mcp-demo-add）",
  "inputSchema": {
    "type": "object",
    "properties": { "a": { "type": "number" }, "b": { "type": "number" } },
    "required": ["a", "b"]
  }
}
```

调用 `tools/call`：

```json
{ "name": "demo_add", "arguments": { "a": 2, "b": 3 } }
```

返回（命令返回值 `{sum,a,b}` 进入封套 `data`）：

```json
{
  "code": "OK",
  "data": { "sum": 5, "a": 2, "b": 3 },
  "message": null,
  "isError": false
}
```

失败示例（包未导入）：

```json
{ "code": "PACK_NOT_FOUND", "data": { "code": "PACK_NOT_FOUND", "message": "扩展包 mock-mcp-demo-add 未安装" }, "isError": true }
```

## 7. 授权与安全边界

- 声明 MCP 工具需能力 `MCP_TOOLS`；`inputSchema` 必须在 `PackToolSchema` 支持的 JSON Schema 子集内，超集在导入即被拒（`UNSUPPORTED`/`MANIFEST_INVALID`）。
- 工具调用走与命令相同的懒加载、超时与取消；MCP 请求取消映射为协作取消。
- JS 命令运行在 Rhino 沙箱（详见 `docs/pack-api.md` §2）；DEX/native 命令是进程内可信代码，协议上不宣称同等沙箱隔离。
- 工具级写授权、`network=open` 导入确认、权限摘要绑定 revision/hash 的确认流在宿主 UI 与 `PackGrant` 中落实。

**批九分层授权（与 `docs/mcp-debug.md` §1 一致）**：

- **旧 26 / 动态包工具 = `LEGACY`**：原全局令牌与 Host/Origin 语义不变，不套新控制锁；动态包工具保持 `PackMcpBridge` isWrite 检查与包授权。
- **O7 四数据写工具默认关**：仅 `save_source`、`delete_sources`、`set_cookie`、`clear_cookies` 为 `LEGACY_O7`，四键初始 `false`；关闭时返回 `TOOL_DISABLED`（权限存储不可读时 `reason=PERMISSION_STORE_UNAVAILABLE`，fail-closed）。可通过设置页或受保护管理入口 `set_mcp_tool_enabled` 启停。全局保护关闭但 UI 已启用四件时，旧四件仍按既有 LEGACY 规则可调用；`set_mcp_tool_enabled` 自身为 `CONTROL`，保护关闭时返回 `CONTROL_LAYER_LOCKED`（需 UI 管理）。
- **新 R（13）**：`READ_DIAGNOSTIC`，无逐工具授权、不检查控制锁；保护关闭时保留可信局域网只读面；仍继承全局令牌与 Host/Origin，返回脱敏数据。
- **新 C/E（11）**：`CONTROL`/`EXECUTION`，要求令牌保护开启且令牌非空，并以请求级认证证明（`_meta["io.legado.mcp/requestAuth"]` 由宿主注入、代次与当前认证快照一致）为准；保护关闭时即使携带 token 头也返回 `CONTROL_LAYER_LOCKED`（`reason=TOKEN_PROTECTION_REQUIRED`）；客户端自填标记被剥离；`pack_call` 另过宿主命令授权与包门。
- **注解只是提示**：R `readOnlyHint=true`，C/E `readOnlyHint=false`，`pack_call` `openWorldHint=true`；不能据客户端自报或 annotations 降低权限；不因 `readOnlyHint=false` 机械封禁旧调试/服务工具。
- 新工具失败封套统一 `data={schemaVersion:1,reason,guidance}`；HTTP 层 401/403 不改成工具成功封套。

## 8. 未实现 / 未验证

- 本轮（W3-D 文档波次）**未运行** Gradle/JVM/设备/模拟器/联网或真实 MCP 服务器 tools/list / tools/call 实测；50 静态工具与 24 新工具 schema 按统一注册器 descriptor 源码逐字段转录，`docs/mcp-debug.md` 与 `docs/pack.schema.json` 同步交付；本会话仅运行 `node --test tools/pack-check.test.mjs`、`node --test tools/pack-schema.test.mjs` 等纯 Node 检查。第 6 节示例中 tools/list 条目仍为按 `PackMcpBridge.installLocked` 构造逻辑推导的形态（描述文案会被 bridge 附加包名后缀），封套结构直接来自 `PackJson`/`PackMcpJson` 源码。
- 第 4 节的自检报告字段与示例已用 JVM 定向测试 `./gradlew :app:testAppDebugUnitTest --tests 'io.legado.app.web.mcp.*'`（`PackSelfTestJsonContractTest`）对真实 `SelfTestReportStore` codec 与 `PackJson.report` 投影做 key 集合/派生字段/null/severity 断言；示例 JSON 由该测试输出生成（证据见 `.zcode/batch7-selftest-schema/`）。仍**未**通过真实 MCP 服务器调用或设备自检验证同一形状。
- 依赖 app 与 `modules:pack` 的编译接线（`settings.gradle` 的 `include ':modules:pack'`、`app/build.gradle` 的 `implementation(project(path = ':modules:pack'))` 已 grep 核实存在），MCP 依赖的 Kotlin SDK 链路未实机验证。
- `pack_metrics` 的 JVM 契约（11 条 `PackMetricsToolTest`、15 条 `PackQuotaCountersContractTest`、10 条 `PackLiveMetricsContractTest`）已在批八执行并通过（见批八实现报告）；**真实 MCP 服务器/设备调用、API 36 上 `Debug.threadCpuTimeNanos()` 的有效性与真实 loader/缓存计数仍归第二段 fullconn/packconn 验证**，本文件不宣称设备通过。
- `PackMcpSchema.toToolSchema` 对受限子集到 MCP SDK `ToolSchema` 的转换细节（`app/src/main/java/io/legado/app/help/pack/PackMcpSchema.kt`）本轮未逐行复核。
