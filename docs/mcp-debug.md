# MCP 调试／控制面协议（mcp-debug，O8）

本文是批九（W3-D 文档波次）交付的 O8 协议文档，完整记载批九新增 **24 个宿主 MCP 工具**
（13 个 R 只读内省/观测 + 10 个 C 控制 + 1 个 E 执行）的：

- 输入 JSON Schema（与 descriptor 源码逐字段一致）；
- 成功 `data` 输出 JSON Schema（文档契约；descriptor 不声明方案之外的 `outputSchema`）；
- 授权层与准入矩阵（含 O7 四数据写工具默认关、保护关闭时的 C/E 锁定）；
- 边界、错误枚举、SSE 事件契约与示例。

工具名以 `HostMcpToolNames.WAVE_NINE`（`app/src/main/java/io/legado/app/help/pack/HostMcpToolNames.kt`）
与统一注册器实际注册结果为准；26 个旧工具与 50 静态工具总表见 `docs/pack-mcp.md`，端点/HTTP 鉴权见
`api.md`「MCP 服务」章节，扩展包自身协议见 `docs/pack-spec.md` / `docs/pack-api.md`。

> 说明：本文记录的是当前工作树实现（HEAD `5c5226443d8b0522f7a2b2bbea45abc1b6f756cc` 之上的批九修改）。
> 本轮文档同步**未运行** Gradle、设备/模拟器、联网或真实 MCP 调用；schema 依据
> `McpWaveNineWiring.kt`、`McpPermissionTools.kt`、`McpDiagnosticsTools.kt`、`McpEventTools.kt`、
> `McpControlTools.kt`、`McpPackImportTools.kt`、`PackCommandBridge.kt` 源码逐字段转录。
> 标记为「占位/未接线」的字段按源码实情记载，不把规划当作已实现。

---

## 1. 端点、鉴权与分层授权矩阵

### 1.1 端点和 HTTP 层

| 项 | 值 | 依据 |
| --- | --- | --- |
| 路径 | `/mcp`（Streamable HTTP） | `McpAccess.PATH` |
| 端口 | MCP 默认 **1236**（Web 默认 **1122**；文档中的 1234 是历史示例） | `AppConfig.mcpPort`、`McpService.kt` |
| 令牌头 | `X-Legado-Token` | `McpAccess.TOKEN_HEADER` |
| 保护开启 + 缺/错令牌 | HTTP **401**，在 JSON-RPC 方法解析与工具派发之前 | `McpApplication.kt` |
| 保护开启 + token 空 | 服务启动前拒绝（`mcp_service_token_required`）；工具层 C/E 同样被锁 | `McpService.upMcpServer` |
| Host / Origin 校验 | 无论保护开关始终生效，不合法返回 **403**（SDK Streamable HTTP Host/Origin 校验） | `McpApplication.kt`、`McpAccess.kt` |
| 空闲停止 | 沿用既有 `McpIdleTracker` 与设置项；事件订阅与 TTL 不刷新真实请求活动时间，也不保持服务常驻 | `McpEventBroker.kt`、`McpService.kt` |
| 自动开启（可选） | 默认关闭；授权仅保存在本机、不随备份；需已同意隐私政策，只在每次冷启动后首个前台尝试一次，手动关闭或空闲停止后本次不再自动开启；保护开启时需已配置非空令牌，不自动生成令牌；不注册开机广播（无 `BOOT_COMPLETED`） | `ServiceAutoStart.kt`、`LifecycleHelp.kt`、`McpService.kt`、`api.md` |
| WebSocket | **不新增** MCP WebSocket；既有 Web 调试 WS 与 MCP 无关；SSE 复用现有端点的 GET 事件流 | `api.md` |

### 1.2 授权层（`McpLayerPolicy`）

统一注册器 `McpToolRegistry` 在每次工具 handler 前求值 `McpLayerGate.evaluate`。五层定义：

| 层 | 适用工具 | 全局令牌 / Host·Origin | 新控制锁 `CONTROL_LAYER_LOCKED` | 附加门 |
| --- | --- | --- | --- | --- |
| `LEGACY` | 旧 26 中除四数据写外的 22 个；**全部动态包工具**（`PackMcpBridge` 注册，`owner=PACK`） | 继承原规则 | 无 | 无（动态包工具仍走 `PackMcpBridge` isWrite 与包授权） |
| `LEGACY_O7` | `save_source`、`delete_sources`、`set_cookie`、`clear_cookies` | 继承原规则 | 无（**不套**新控制锁） | 宿主内置权限开关 `McpBuiltinPermissionStore`；四键初始 `false`，坏盘/不可读 fail-closed → `TOOL_DISABLED` |
| `READ_DIAGNOSTIC` | 13 个新 R 工具 | 继承原规则；保护关闭时保留可信局域网只读面 | 无 | 无逐工具授权门 |
| `CONTROL` | 10 个新 C 工具 | 继承原规则 | **有**：需保护开 + 非空令牌 + 请求级认证证明且代次匹配 | `pack_call` 之外由各 handler 做严格白名单校验 |
| `EXECUTION` | `pack_call`（新 E） | 继承原规则 | **有**（同上） | 另过宿主命令授权、`PackMcpBridge`/`PackMcpCommandAuthority` 与原包门 |

**请求级认证证明（P01 处置，非「当前配置布尔」）**：HTTP 鉴权在既有 token 比对通过的分支把
`{authenticated:true, tokenGeneration:N}` 旁接写入本次 Ktor 请求属性；接收管线在 JSON-RPC `tools/call`
的 `params._meta["io.legado.mcp/requestAuth"]` 中注入该标记，并**无条件剥离客户端自填的同名键**。
`N` 是参与本次比对的 `{required, token, generation}` 不可变快照的代次。新 C/E 工具通过标记与**当前**
认证快照比对：标记缺失（保护关闭、切换窗口、关态在途请求）、保护关闭、token 为空/空白、代次失配
（token 已轮换）一律返回 `CONTROL_LAYER_LOCKED`。标记从不保存原始 token；仅凭会话初始化通过不够。
新 C/E 长调用期间保护状态变化按合作取消处理，已提交副作用不声称回滚。

**`CONTROL_LAYER_LOCKED` 固定失败体**（`McpLayerGate.controlLayerLocked`）：

```json
{
  "code": "CONTROL_LAYER_LOCKED",
  "data": {
    "schemaVersion": 1,
    "reason": "TOKEN_PROTECTION_REQUIRED",
    "guidance": "请在「设置 → 其他设置 → Web 与 MCP 访问令牌」配置非空令牌并开启访问令牌保护，再携 X-Legado-Token 重试"
  },
  "message": "MCP 控制/执行层已锁定：需要开启访问令牌保护并携有效令牌",
  "isError": true
}
```

**`TOOL_DISABLED` 固定失败体**（`McpLayerGate.builtinToolDisabled`）：`code="TOOL_DISABLED"`，
`data.schemaVersion=1`，四键 `{code,data,message,isError}`；按 `reason` 分两种，`message` 与 `guidance`
逐字取自 `McpLayerGate.builtinToolDisabled` 与 `McpLayer` 常量（`TOOL_DISABLED_GUIDANCE` /
`PERMISSION_STORE_GUIDANCE`）：

`reason="BUILTIN_TOOL_DISABLED"`（四件内置写工具默认关闭、宿主开关未开启）：

```json
{
  "code": "TOOL_DISABLED",
  "data": {
    "schemaVersion": 1,
    "reason": "BUILTIN_TOOL_DISABLED",
    "guidance": "请先在「设置 → 其他设置」开启该 MCP 内置写工具，或通过受保护的管理入口 set_mcp_tool_enabled 启用"
  },
  "message": "该 MCP 内置写工具默认关闭",
  "isError": true
}
```

`"PERMISSION_STORE_UNAVAILABLE"`（权限存储不可读，按关闭处理 fail-closed）：

```json
{
  "code": "TOOL_DISABLED",
  "data": {
    "schemaVersion": 1,
    "reason": "PERMISSION_STORE_UNAVAILABLE",
    "guidance": "内置权限存储不可读，已按关闭处理；请检查应用私有目录后重试"
  },
  "message": "MCP 内置权限存储不可读，已按关闭处理",
  "isError": true
}
```

### 1.3 授权矩阵（保护开关 × 令牌 × 工具层）

| 全局保护 | 令牌配置 | 请求头 `X-Legado-Token` | 旧 `LEGACY`（22） | O7 四件（开关关） | O7 四件（UI/管理已开） | 新 R（13） | 新 C/E（11） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 开 | 非空 | 缺/错 | 401 | 401 | 401 | 401 | 401 |
| 开 | 非空 | 正确且代次匹配 | 放行 | `TOOL_DISABLED` | 放行（LEGACY 语义） | 放行 | 放行 |
| 开 | 空/空白 | 任意 | 服务不可用（启动前拒绝）或 401 | 同左 | 同左 | 同左 | 同左 |
| 关 | 任意 | 缺失 / 携带任意值 | 放行 | `TOOL_DISABLED` | **放行**（按既有 LEGACY 规则；UI 开关已开时） | 放行（只读诊断面，沿用 Host/Origin 与脱敏） | **`CONTROL_LAYER_LOCKED`**（即使携带 token 头） |
| 关 | 任意 | 客户端伪造 `_meta` 标记 | 不适用 | 不适用 | 不适用 | 不适用 | 标记在接收管线被剥离 → `CONTROL_LAYER_LOCKED` |

要点：

- **只有四个旧数据写工具**（`save_source`、`delete_sources`、`set_cookie`、`clear_cookies`）加默认关；
  `eval_js`、`debug_source`、`check_source`、`pack_selftest`、`set_http_log_recording` 等旧入口**不默认关、
  不套新控制锁**。
- `set_mcp_tool_enabled` 属 `CONTROL`：可管理四个内置写开关或包命令授权，但在保护关闭时自身被
  `CONTROL_LAYER_LOCKED`，不能自解锁；它也不接受 token/签名/URL/权限库键，不能开启令牌保护。
- `READ_DIAGNOSTIC` 工具不带逐工具授权开关；所有返回均经脱敏与有界截断，但业务信息仍属敏感。
- `tools/list` 的 `annotations` 只是提示（R `readOnlyHint=true, openWorldHint=false`；C/E
  `readOnlyHint=false`；`pack_call` 恒 `openWorldHint=true`），**不是授权**，不能据此降低权限。
- 动态包工具（`owner=PACK`）统一 `LEGACY`，并使用统一注册器的保留名与大小写不敏感冲突检查：
  `HostMcpToolNames.RESERVED` 含全部 50 个静态宿主工具名，动态包不得覆盖或同名冲突。

---

## 2. 通用封套与错误枚举

### 2.1 成功 / 失败封套

所有工具结果同时写入 `content[0].text`（完整 JSON 字符串）与 `structuredContent`（同值对象），
SDK 顶层 `isError` 同步（`PackMcpJson`）。四键 `{code,data,message,isError}` 必有：

- 成功：`{"code":"OK","data":{...},"message":null,"isError":false}`；新工具成功 `data` 均含 `schemaVersion:1`
  （仅 `pack_call` 经 `PackResult` 返回成功时 `data` 为包命令返回值，不强制 `schemaVersion`）。
- 失败：`code` 为下述稳定错误码（非 `OK`）、`isError=true`、`message` 为非空 string；新工具失败 `data`
  统一为 `{"schemaVersion":1,"reason":"<≤128 字节脱敏原因>","guidance": "<string|null>"}`，不添加未定义扩展键
  （唯一例外是 `pack_call` 经包运行时/manager `PackResult` 返回的失败，见下条）。
- `pack_call` 的返回封套按路径唯一判定（详见 §4.11）：
  - **a) 包运行时/manager `PackResult`**：包运行时/manager 以 `PackResult` 返回的成功或失败（包括 manager
    准入拒绝与运行期 `TIMEOUT`、`CANCELLED`、`NEEDS_RESTART`、`PERMISSION_DENIED`、`COMMAND_NOT_FOUND`、
    `PACK_DISABLED`、`COMPONENT_MISSING`、`IO_FAILED` 等）→ 六键
    `{code,data,message,isError,requestId,elapsedMs}`（`PackMcpJson.result` / `PackJson.result` 投影），
    `data` 为命令返回数据或包层失败 data；
  - **b) 桥接层/准入前失败**：参数非法、管理器不可用、包信息查询失败/包未安装、桥接层抛出的
    `PackTimeoutException`/`PackCancelledException`/`PackException` 或普通异常 → 新失败封套
    `{code,data:{schemaVersion:1,reason,guidance},message,isError:true}`，**不含** `requestId`/`elapsedMs`
    （不伪造 manager 请求 id）；
  - **c) 请求协程取消**：`kotlinx.coroutines.CancellationException` 由 `PackCommandBridge` 重新抛出，不返回任何
    `CallToolResult`；只有包域 `PackCancelledException` 才映射到新失败封套 `CANCELLED`。
- 旧 26 工具的编码与字段不改；旧包工具调用仍含 `requestId`/`elapsedMs`。
- HTTP 层 401/403 不属于工具成功封套，不改成 200。

### 2.2 错误码枚举（MCP 面）

| 错误码 | 归类 | 精确语义 |
| --- | --- | --- |
| `OK` | 成功 | 仅成功；失败不得写 `code:"OK"` |
| `CONTROL_LAYER_LOCKED` | 新增 MCP 码 | 新 C/E 入口发现保护关闭、token 空、认证标记缺失或代次失配；任何请求头不能豁免；`data.reason="TOKEN_PROTECTION_REQUIRED"` |
| `TOOL_DISABLED` | 新增 MCP 码 | O7 四件工具宿主开关关闭或权限存储不可读；`data.reason="BUILTIN_TOOL_DISABLED"`（开启指引） / `"PERMISSION_STORE_UNAVAILABLE"`（权限存储不可读指引），固定 `guidance` 与 `message` 逐字见 §1.2 |
| `DIAGNOSTICS_UNAVAILABLE` | 新增 MCP 码 | 只读 provider / 包事件/命令权限数据源未解析或不可用；不得为查询初始化 runtime/包管理器或伪填零；`reason` 如 `app-info-unavailable`、`lifecycle-unavailable`、`auth-state-unavailable`、`database-stats-unavailable`、`storage-stats-unavailable`、`settings-unavailable`、`update-state-unavailable`、`app-logs-unavailable`、`crash-read-failed`、`pack-event-reader-unavailable`、`pack-event-reader-failed`、`pack-event-snapshot-failed`、`read-aloud-unavailable`、`PACK_MANAGER_UNAVAILABLE`、`pack-commands-unavailable` |
| `CURSOR_EXPIRED` | 新增 MCP 码 | 游标跨进程或超出补读环保留窗；返回新起点指引，不静默跳过丢失事件 |
| `SUBSCRIPTION_LIMIT` | 新增 MCP 码 | 每会话最多 2、全服务最多 16 个订阅 |
| `SUBSCRIPTION_NOT_FOUND` | 新增 MCP 码 | 未知、已过期或属于其他会话的订阅（不泄露归属） |
| `IMPORT_PREVIEW_EXPIRED` | 新增 MCP 码 | 导入预览过期、已消费、被丢弃或属于其他/未知会话；`data.reason` 也为 `IMPORT_PREVIEW_EXPIRED` |
| `IMPORT_CONFIRMATION_MISMATCH` | 新增 MCP 码 | commit 的哈希/权限/风险确认/工具与路由选择与预览不符；`reason` 见 §4.2.2 |
| `PRECONDITION_FAILED` | 新增 MCP 码 | 设置 CAS 不符、无可朗读阅读会话、活动阅读会话阻止写进度、进度 CAS 不符；不吞成 no-op 成功 |
| `INVALID_REQUEST` | 沿用 | 参数缺失/类型错误/未知参数/越界/非法枚举/无法处理动作 |
| `NOT_FOUND` | 沿用 | 本地对象不存在（书籍、章节、崩溃报告等） |
| `PACK_NOT_FOUND` | 沿用包码 | 未找到扩展包 |
| `COMMAND_NOT_FOUND` | 沿用包码 | 包 manifest 未声明该命令 |
| `BUSY` | 沿用 | 资源占用（旧调试/校验通道等） |
| `SERVICE_UNAVAILABLE` | 沿用 | 服务/管理器不可用、Android 后台限制、更新检查传输失败等；附置前台指引 |
| `IO_FAILED` | 沿用 | 存储/读取/写入/清理失败（含 `restricted` 明文被拒的包 HTTP 投影、导入清理失败） |
| `TIMEOUT` | 沿用 | 调用/下载/检查更新超时 |
| `CANCELLED` | 沿用 | 取消或包换代/卸载导致；不伪装成功 |
| `PERMISSION_DENIED` | 沿用包码 | 权限/策略拒绝（含包 HTTP 白名单、HTTPS→HTTP 降级 `http.redirect`、下载来源限制） |
| `UNSUPPORTED` | 沿用 | 当前平台不支持（如无兼容 ABI 的更新检查） |
| `IMPORT_LIMIT_EXCEEDED` | 沿用包码 | 导入容量/大小超限（下载 64 MiB、bytes 1 MiB、预览会话/服务上限） |
| `INTERNAL` | 沿用 | 其他内部错误；不泄露堆栈/凭证明文 |
| 其他 `PackErrorCode` wire | 沿用包码 | `pack_import_*` / `pack_call` 透传包层错误（`MANIFEST_INVALID`、`PACKLIB_INCOMPATIBLE`、`TOOL_CONFLICT`、`PACK_DISABLED`、`NEEDS_RESTART` 等，完整列表见 `docs/pack-api.md` §7） |

新失败体的 `data` 只允许 `{schemaVersion,reason,guidance}`；当前实现未定义 `partial` 扩展键。

---

## 3. R 层：13 个只读内省／观测工具

R 层工具（`policy=READ_DIAGNOSTIC`）共同边界：只读本应用本地数据；getter 返回纯值，不返回
File/Context/DAO/Activity；默认读取不启动服务/包 worker/编译/网络/恢复流程；跨来源快照非全局原子，
返回 `capturedAtEpochMs` 与 `limitations`，未知量不写成零。所有工具输入由 handler 严格白名单拒绝
未知键（新工具顶层 schema 不声明 `additionalProperties`，但运行时 rejects unknown keys；嵌套对象按
源码声明 `additionalProperties:false`）。

### 3.1 `get_app_state`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述（descriptor）：只读获取本进程应用状态快照：应用标识、版本与 targetSdk、已知活动/服务生命周期、
  本进程已登记任务、扩展包三计数与令牌保护状态；不启动服务、不执行包代码、不初始化未解析的包管理器
  （未解析时三计数均为 null 并在 limitations 说明）。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {},
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "processEpoch", "app", "lifecycle", "packs", "auth", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "processEpoch": { "type": "string", "maxLength": 64 },
    "app": {
      "type": "object",
      "required": ["applicationId", "versionName", "versionCode", "targetSdk"],
      "properties": {
        "applicationId": { "type": "string" },
        "versionName": { "type": "string" },
        "versionCode": { "type": "integer" },
        "targetSdk": { "type": "integer" }
      }
    },
    "lifecycle": {
      "type": "object",
      "required": ["foreground", "topActivity", "activities", "services", "tasks"],
      "properties": {
        "foreground": { "type": "boolean" },
        "topActivity": { "type": ["string", "null"] },
        "activities": {
          "type": "array", "maxItems": 128,
          "items": {
            "type": "object",
            "required": ["name", "state"],
            "properties": {
              "name": { "type": "string", "maxLength": 256 },
              "state": { "enum": ["created", "started", "resumed", "paused", "stopped"] }
            }
          }
        },
        "services": {
          "type": "array", "maxItems": 64,
          "items": {
            "type": "object",
            "required": ["name", "running"],
            "properties": {
              "name": { "type": "string", "maxLength": 256 },
              "running": { "type": "boolean" }
            }
          }
        },
        "tasks": {
          "type": "array", "maxItems": 128,
          "items": {
            "type": "object",
            "required": ["kind", "id", "state"],
            "properties": {
              "kind": { "enum": ["debug", "source_check", "pack_call", "download"] },
              "id": { "type": "string", "maxLength": 128 },
              "state": { "enum": ["running", "queued", "cancelling"] }
            }
          }
        }
      }
    },
    "packs": {
      "type": "object",
      "required": ["installedCount", "enabledCount", "loadedCount"],
      "properties": {
        "installedCount": { "type": ["integer", "null"] },
        "enabledCount": { "type": ["integer", "null"] },
        "loadedCount": { "type": ["integer", "null"] }
      }
    },
    "auth": {
      "type": "object",
      "required": ["tokenRequired", "tokenConfigured", "newControlAvailable"],
      "properties": {
        "tokenRequired": { "type": "boolean" },
        "tokenConfigured": { "type": "boolean" },
        "newControlAvailable": { "type": "boolean" }
      }
    },
    "limitations": { "type": "array", "items": { "type": "string" } }
  }
}
```

- 行为与边界：活动/服务仅本进程已知记录，不是系统任务栈；最多 128 活动／64 服务／128 任务，超出在
  `limitations` 标 `activities/services/tasks truncated to N`。包管理器未解析时**三计数全部 null** 并记
  `packs: 包管理器未解析或只读计数源不可用；installedCount/enabledCount/loadedCount 为 null（不构造管理器）`。
  本进程已有已解析 manager 时，三计数是该 manager 一次只读快照的同源真实值（W3-I 接线：
  `McpWaveNineWiring.createProductionDiagnosticsSource` 默认 `packCountsProvider` 读
  `PackHost.resolvedPackCounts()`）：`installedCount`＝已安装包数，`enabledCount`＝状态不是 `DISABLED`
  的包数（被隔离为 `NEEDS_RESTART` 的包其启用开关仍为开，计入 enabled），`loadedCount`＝本进程至少有
  一个已加载运行实例的包数；读取不构造、不初始化 manager／runtime，不调用 `scopeFor`。已解析 manager 不提供
  该只读门面（仅测试替身会出现）时同样整体 null＋limitation，不输出 metadata 半值。
  不清理业务记录。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`app-info-unavailable` / `lifecycle-unavailable` / `auth-state-unavailable`）、
  `INVALID_REQUEST`（`unknown-argument`）、`INTERNAL`。
- 示例：`{"name":"get_app_state","arguments":{}}`。

### 3.2 `get_database_stats`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读统计本应用 Room 数据库各表的行数（只枚举数据库自身 schema 的实际表名，逐表 COUNT；
  参数不接受 SQL 或表名，不执行检查点/VACUUM/迁移）。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "limit": { "type": "integer", "minimum": 1, "maximum": 200, "default": 50, "description": "可选：最多返回表数，默认 50" },
    "offset": { "type": "integer", "minimum": 0, "maximum": 100000, "default": 0, "description": "可选：分页偏移，默认 0" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "tables", "total", "limit", "offset", "consistency"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "tables": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["name", "rowCount", "errorCode"],
        "properties": {
          "name": { "type": "string", "maxLength": 256 },
          "rowCount": { "type": ["string", "null"], "description": "十进制字符串；失败为 null" },
          "errorCode": { "type": ["string", "null"], "enum": [null, "DB_UNAVAILABLE", "TIMEOUT", "NO_SUCH_TABLE", "IO_FAILED"] }
        }
      }
    },
    "total": { "type": "integer" },
    "limit": { "type": "integer" },
    "offset": { "type": "integer" },
    "consistency": { "const": "per-table-read" }
  }
}
```

- 行为与边界：表名来自 `RoomSchemaTables.TABLES` 固定清单，SQL 标识符按双引号正确引用；只读只 COUNT，
  不返回行；单次预算 2 秒，超预算的后续表 `errorCode="TIMEOUT"`；不执行检查点/VACUUM/迁移修复。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`database-stats-unavailable`）、`INVALID_REQUEST`
  （`unknown-argument`/`argument-out-of-range`/`invalid-argument`）、`INTERNAL`。
- 示例：`{"limit":20,"offset":0}`。

### 3.3 `get_storage_stats`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读扫描固定已知应用存储根（app_cache/chapter_cache/pack_data/pack_kv/pack_logs）的字节数与
  文件数；不接受路径参数、不跟随符号链接、不读取文件内容。

输入 JSON Schema：`{"type":"object","properties":{},"required":[]}`。

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "roots", "scan", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "roots": {
      "type": "array", "minItems": 5, "maxItems": 5,
      "items": {
        "type": "object",
        "required": ["kind", "bytes", "fileCount", "complete", "reason"],
        "properties": {
          "kind": { "enum": ["app_cache", "chapter_cache", "pack_data", "pack_kv", "pack_logs"] },
          "bytes": { "type": ["string", "null"], "description": "十进制字符串；partial/不可用为 null" },
          "fileCount": { "type": ["integer", "null"] },
          "complete": { "type": "boolean" },
          "reason": { "type": ["string", "null"], "description": "budget-exhausted / symlink / not-a-directory / io-error / roots-unavailable 等" }
        }
      }
    },
    "scan": {
      "type": "object",
      "required": ["maxEntries", "maxElapsedMs"],
      "properties": { "maxEntries": { "const": 10000 }, "maxElapsedMs": { "const": 2000 } }
    },
    "limitations": { "type": "array", "items": { "type": "string" } }
  }
}
```

- 边界：固定五根、不跟随 symlink、不读文件内容；partial 真实返回 `complete=false` 且 `bytes`/`fileCount`
  为 null；不存在目录按 0 计但绝不 `mkdir`。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`storage-stats-unavailable`）、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"name":"get_storage_stats","arguments":{}}`。

### 3.4 `get_app_settings`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读分页列出应用偏好设置的类型与安全值目录内的取值；敏感键值（token/密码/认证/路径/账号/
  Cookie 等）始终脱敏为 null，不提供导出原始全部偏好的选项，不修改任何值。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "limit": { "type": "integer", "minimum": 1, "maximum": 200, "default": 50, "description": "可选：每页条目数，默认 50" },
    "offset": { "type": "integer", "minimum": 0, "maximum": 100000, "default": 0, "description": "可选：分页偏移，默认 0" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "total", "limit", "offset", "settings"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "total": { "type": "integer" },
    "limit": { "type": "integer" },
    "offset": { "type": "integer" },
    "settings": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["key", "type", "value", "redacted", "writable", "reason"],
        "properties": {
          "key": { "type": "string", "maxLength": 256 },
          "type": { "enum": ["boolean", "integer", "float", "string", "string_set", "unknown"] },
          "value": { "description": "安全值目录内的 JSON 值；脱敏/非目录/缺失为 null" },
          "redacted": { "type": "boolean" },
          "writable": { "type": "boolean" },
          "reason": { "type": ["string", "null"], "description": "sensitive-key / not-in-safe-catalog / type-mismatch / unsupported-value / credential-store:configured / credential-store:not-configured 等" }
        }
      }
    }
  }
}
```

- 边界：安全值目录由 `McpSettingsCatalog.CATALOG` 固定；token/密码/认证/路径/账号/Cookie 类键即使不在
  目录也按敏感键脱敏；专用凭证库只返回状态行（key=`js_source_api_credentials`，type=`unknown`，
  value=null，redacted=true，writable=false）。`nativeLoadMode` 按 §2A-1 键收入目录：type=`string`、
  writable=true、value 为 `auto|force_file|force_memfd` 之一；读的是真实应用属性
  `AppConfig.nativeLoadMode`（W3-I 接线后与设置页、`set_app_setting` 同一个默认偏好键），缺失或非法
  历史值回落 `auto`（不回显原值，行为原因 `invalid-history-value-defaulted`）。按 key 排序分页。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`settings-unavailable`）、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"limit":50,"offset":0}`。

### 3.5 `get_update_state`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读查询当前版本、更新渠道与最近一次更新检查缓存；不触网、不触发检查，未做过检查时
  lastCheck 为 null，selectorPolicy 如实描述当前选择器实现。

输入 JSON Schema：`{"type":"object","properties":{},"required":[]}`。

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "current", "channel", "repository", "automaticCheckEnabled", "lastCheck", "selectorPolicy", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "current": {
      "type": "object", "required": ["versionName", "versionCode"],
      "properties": { "versionName": { "type": "string" }, "versionCode": { "type": "integer" } }
    },
    "channel": { "const": "fork-stable" },
    "repository": { "const": "Ryfferty/legado" },
    "automaticCheckEnabled": { "type": "boolean" },
    "lastCheck": {
      "anyOf": [
        { "type": "null" },
        {
          "type": "object",
          "required": ["atEpochMs", "state", "versionName", "versionCode", "code"],
          "properties": {
            "atEpochMs": { "type": "integer" },
            "state": { "enum": ["available", "latest", "failed"] },
            "versionName": { "type": ["string", "null"] },
            "versionCode": { "type": ["integer", "null"] },
            "code": { "type": ["string", "null"] }
          }
        }
      ]
    },
    "selectorPolicy": { "type": "string", "maxLength": 128 },
    "limitations": { "type": "array", "items": { "type": "string" } }
  }
}
```

- 边界：只读进程内更新检查缓存，不触网；重启后缓存为空（`limitations` 说明）；`automaticCheckEnabled`
  读 `AppConfig.autoUpdateVariant`（默认 false）。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`update-state-unavailable`）、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"name":"get_update_state","arguments":{}}`。

### 3.6 `get_app_logs`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读读取本进程内存应用日志环的防御拷贝（有界脱敏截断）；不改写或清空界面日志，不读取系统日志。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "limit": { "type": "integer", "minimum": 1, "maximum": 100, "default": 50, "description": "可选：最多返回条数，默认 50" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "retention", "entries", "truncated"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "retention": { "const": "process-memory" },
    "entries": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["atEpochMs", "message", "errorType", "stack", "truncated"],
        "properties": {
          "atEpochMs": { "type": "integer" },
          "message": { "type": "string" },
          "errorType": { "type": ["string", "null"] },
          "stack": { "type": ["string", "null"] },
          "truncated": { "type": "boolean" }
        }
      }
    },
    "truncated": { "type": "boolean" }
  }
}
```

- 边界：取 `AppLog.logs` 防御拷贝；单条 message/stack 各 8192 UTF-8 字节、总 256 KiB；脱敏后截断；
  不读系统 logcat，不写/清 UI 日志。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`app-logs-unavailable`）、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"limit":20}`。

### 3.7 `get_crash_logs`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读列出或读取本应用本地崩溃报告摘要/内容；id 为宿主不透明句柄，不接受路径或 URI，
  固定读取本应用本地 crash 目录并拒绝符号链接。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "id": { "type": "string", "minLength": 1, "maxLength": 128, "description": "可选：崩溃报告句柄（不透明 id，不接受路径或 URI）" },
    "limit": { "type": "integer", "minimum": 1, "maximum": 20, "default": 20, "description": "可选：摘要列表条数，默认 20" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "retention", "reports", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "retention": { "const": "existing-local-crash-files" },
    "reports": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["id", "atEpochMs", "summary", "content", "truncated"],
        "properties": {
          "id": { "type": "string", "maxLength": 128 },
          "atEpochMs": { "type": ["integer", "null"] },
          "summary": { "type": "string" },
          "content": { "type": ["string", "null"], "description": "仅指定 id 读取时返回脱敏内容；列表模式为 null" },
          "truncated": { "type": "boolean" }
        }
      }
    },
    "limitations": { "type": "array", "items": { "type": "string" } }
  }
}
```

- 边界：固定应用本地 crash 目录；id 正则 `[A-Za-z0-9][A-Za-z0-9._-]{0,127}` 且不含 `..`；拒绝 symlink；
  单件 64 KiB / 单次总 256 KiB 脱敏读取；无文件返回空数组，不创建目录、不读远端备份。id 非法/符号链接：
  `INVALID_REQUEST`（`invalid-crash-id`/`symlink-rejected`）；不存在：`NOT_FOUND`（`crash-not-found`）。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`crash-read-failed`）、`INVALID_REQUEST`、`NOT_FOUND`、`INTERNAL`。
- 示例：`{"limit":20}` 或 `{"id":"crash-1734....log"}`。

### 3.8 `get_pack_events`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读读取进程内扩展包诊断/网络事件环（全局 2000／每包 500，白名单字段投影，重启无历史）；
  不初始化包管理器、不执行包代码。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "id": { "type": "string", "maxLength": 128, "description": "可选：只读取该扩展包的事件（PackId）" },
    "kind": { "type": "string", "enum": ["diagnostic", "network", "all"], "default": "all", "description": "可选：事件类型过滤，默认 all" },
    "limit": { "type": "integer", "minimum": 1, "maximum": 200, "default": 50, "description": "可选：最多返回事件数，默认 50" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "retention", "events", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "retention": { "const": "process-memory" },
    "events": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["atEpochMs", "pack", "requestId", "kind", "code", "level", "message", "path", "network"],
        "properties": {
          "atEpochMs": { "type": "integer" },
          "pack": { "anyOf": [{ "type": "null" }, { "$ref": "#/definitions/PackRefJSON" }] },
          "requestId": { "type": ["string", "null"] },
          "kind": { "enum": ["diagnostic", "network"] },
          "code": { "type": ["string", "null"] },
          "level": { "enum": ["INFO", "WARN", "ERROR"] },
          "message": { "type": "string" },
          "path": { "type": ["string", "null"] },
          "network": { "anyOf": [{ "type": "null" }, { "$ref": "#/definitions/NetworkSummary" }] }
        }
      }
    },
    "limitations": { "type": "array", "items": { "type": "string" } }
  },
  "definitions": {
    "PackRefJSON": {
      "type": "object",
      "required": ["id", "revision", "epoch"],
      "properties": {
        "id": { "type": "string", "maxLength": 128 },
        "revision": { "type": "string", "pattern": "^[0-9a-f]{64}$" },
        "epoch": { "type": "string", "pattern": "^(0|[1-9][0-9]*)$" }
      }
    },
    "NetworkSummary": {
      "type": "object",
      "required": ["event", "httpSequence", "hop", "transport", "proxyEndpoint", "targetHost", "method", "outcome", "status", "elapsedMs"],
      "properties": {
        "event": { "enum": ["http.transport.selected", "http.completed", "http.failed", "http.denied"] },
        "httpSequence": { "type": "string", "pattern": "^(0|[1-9][0-9]*)$" },
        "hop": { "type": "integer", "minimum": 0 },
        "transport": { "enum": ["direct", "proxy"] },
        "proxyEndpoint": { "type": ["string", "null"] },
        "targetHost": { "type": "string", "maxLength": 253 },
        "method": { "type": "string", "maxLength": 16 },
        "outcome": { "type": "string", "maxLength": 64 },
        "status": { "type": ["integer", "null"] },
        "elapsedMs": { "type": ["integer", "null"] }
      }
    }
  }
}
```

- 边界：默认 `kind=all`；`id` 必须是合法 `PackId`（否则 `INVALID_REQUEST` `invalid-pack-id`）；指定未知包
  `PACK_NOT_FOUND`；事件源来自已解析 manager 的只读有界快照，不构造/初始化 manager；`NetworkSummary`
  仅白名单投影，不含 URL query/body/header/`details`。本工具是快照读；同一诊断环的实时推送见
  `subscribe_app_events` 的 `pack` 主题（§3.11／§5.4），快照环与实时流内容同源（都来自包框架进程内诊断环）。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`pack-event-reader-unavailable`/`pack-event-reader-failed`/`pack-event-snapshot-failed`）、
  `PACK_NOT_FOUND`（`pack-not-found`）、`INVALID_REQUEST`（`invalid-pack-id`/`invalid-kind`）、`INTERNAL`。
- 示例：`{"kind":"network","limit":50}`。

### 3.9 `get_read_aloud_state`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读查询当前朗读服务的运行/暂停状态、书籍与章节位置及引擎类型；不初始化数据库或服务、不合成音频。

输入 JSON Schema：`{"type":"object","properties":{},"required":[]}`。

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "capturedAtEpochMs", "running", "paused", "bookUrl", "chapterIndex", "chapterPosition", "engineKind", "limitations"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "capturedAtEpochMs": { "type": "integer" },
    "running": { "type": "boolean" },
    "paused": { "type": "boolean" },
    "bookUrl": { "type": ["string", "null"] },
    "chapterIndex": { "type": ["integer", "null"] },
    "chapterPosition": { "type": ["integer", "null"] },
    "engineKind": { "enum": ["system", "http", "pack", "unknown"] },
    "limitations": { "type": "array", "items": { "type": "string" } }
  }
}
```

- 边界：只取已存在状态，不因 `getEngineName` 初始化 DB/服务，不合成音频；`bookUrl` 经
  `sanitizeUrlKeepPath` 脱敏。
- 错误：`DIAGNOSTICS_UNAVAILABLE`（`read-aloud-unavailable`）、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"name":"get_read_aloud_state","arguments":{}}`。

### 3.10 `get_mcp_permissions`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：只读列出当前令牌保护状态、四个内置数据写工具开关、扩展包声明命令及授权状态；不修改任何状态、
  不执行包代码、不初始化未解析的包管理器。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "id": { "type": "string", "description": "可选：只列出该扩展包的命令权限" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "tokenRequired", "tokenConfigured", "newControlAvailable", "legacyWrites", "packCommands", "guidance"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "tokenRequired": { "type": "boolean" },
    "tokenConfigured": { "type": "boolean" },
    "newControlAvailable": { "type": "boolean" },
    "legacyWrites": {
      "type": "array", "minItems": 4, "maxItems": 4,
      "items": {
        "type": "object",
        "required": ["tool", "enabled"],
        "properties": {
          "tool": { "enum": ["save_source", "delete_sources", "set_cookie", "clear_cookies"] },
          "enabled": { "type": "boolean" }
        }
      }
    },
    "packCommands": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["pack", "command", "effect", "enabled", "requiredToolGrants", "reason"],
        "properties": {
          "pack": { "$ref": "#/definitions/PackRefJSON" },
          "command": { "type": "string", "maxLength": 64 },
          "effect": { "enum": ["write", "unknown"] },
          "enabled": { "type": "boolean" },
          "requiredToolGrants": { "type": "array", "items": { "type": "string" } },
          "reason": { "type": ["string", "null"] }
        }
      }
    },
    "guidance": { "type": "string" }
  }
}
```

- 边界：无 command-level isWrite 元数据的命令事实必须是 `effect:"unknown"`，不能按名字推断 search 只读；
  `id` 非合法 PackId → `INVALID_REQUEST`；未知包 → `PACK_NOT_FOUND`；包管理器未在本进程解析 →
  `DIAGNOSTICS_UNAVAILABLE`（`reason:"PACK_MANAGER_UNAVAILABLE"`，指引打开扩展包管理页完成初始化），
  不构造 manager。内置权限存储不可读时四键全部报告 `enabled=false` 并在 `guidance` 说明。
- 错误：`DIAGNOSTICS_UNAVAILABLE`、`PACK_NOT_FOUND`、`INVALID_REQUEST`、`INTERNAL`。
- 示例：`{"id":"demo-account-pool"}`。

### 3.11 `subscribe_app_events`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：订阅本应用事件流（app_log/http/crash/pack），通过 MCP `notifications/message`
  （logger=`legado.app_events`）推送；每会话最多 2 个、全服务最多 16 个；ttlSec 5..300 秒默认 60；
  packId 仅在 topics 包含 pack 时合法；无 after 仅订阅建立之后，指定 after 按补读游标；订阅不刷新空闲停服计时。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "topics": {
      "type": "array", "minItems": 1, "maxItems": 4, "uniqueItems": true,
      "items": { "type": "string", "enum": ["app_log", "http", "crash", "pack"] },
      "description": "订阅主题（1..4 项、不重复）"
    },
    "packId": { "type": "string", "maxLength": 128, "description": "可选：仅 topics 包含 pack 时合法，只订阅该扩展包事件（PackId）" },
    "after": { "type": "string", "maxLength": 128, "description": "可选：补读游标（get_app_events 返回的 nextCursor）" },
    "ttlSec": { "type": "integer", "minimum": 5, "maximum": 300, "default": 60, "description": "可选：订阅有效期秒数，默认 60" }
  },
  "required": ["topics"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "subscriptionId", "processEpoch", "cursor", "expiresAtEpochMs", "topics", "coverage"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "subscriptionId": { "type": "string", "maxLength": 64 },
    "processEpoch": { "type": "string", "maxLength": 64 },
    "cursor": { "type": "string", "maxLength": 128 },
    "expiresAtEpochMs": { "type": "integer" },
    "topics": { "type": "array", "items": { "enum": ["app_log", "http", "crash", "pack"] } },
    "coverage": { "$ref": "#/definitions/Coverage" }
  }
}
```

- 行为与边界：`topics` 必填、1..4 项不重复；`packId` 只在含 `pack` 主题时合法且校验包存在（未知包
  `PACK_NOT_FOUND`）；`after` 必须是本进程有效游标，否则 `INVALID_REQUEST`（`invalid-cursor`）或
  `CURSOR_EXPIRED`；订阅数满 `SUBSCRIPTION_LIMIT`；TTL 5..300s；订阅附着后若包含 crash 主题，首次订阅会把
  既有本地 crash 文件作为 `phase:"replayed"` 补投（best-effort），失败不会阻塞订阅返回。无订阅时不挂监听器、
  不记环、不起周期任务。
- `pack` 主题的实时事件已接线（W3-I）：仅当至少一个活跃订阅包含 `pack` 主题时，broker 才在宿主的 pack 事件
  登记入口（`PackHost.addPackEventListener`，非构造型——manager 未解析时只登记，解析后自动挂上）挂接一个监听，
  由包框架在每条诊断事件写入进程内诊断环之后同步回调；最后一个 `pack` 订阅被取消／TTL 到期／会话关闭／
  `closeAll` 时按登记身份摘除。没有 `pack` 订阅时不挂监听、不记环、不推送，包记录路径不做任何额外工作。
  监听运行在包 worker 线程上，不等待 broker 锁（遇锁竞争把事件转交给下一个持锁者按到达顺序入环），发送失败
  或监听异常不会抛回包执行。manager 未解析期间产生的诊断事件不会被补送（订阅建立前的事件同理）。
- 示例：`{"topics":["app_log","http","pack"],"ttlSec":60}`。

### 3.12 `unsubscribe_app_events`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：取消本会话的事件订阅；只能取消本会话订阅，重复取消返回 removed=false；未知或他人订阅统一返回
  `SUBSCRIPTION_NOT_FOUND`，不泄露归属。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "subscriptionId": { "type": "string", "minLength": 1, "maxLength": 64, "description": "subscribe_app_events 返回的订阅 id" }
  },
  "required": ["subscriptionId"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "subscriptionId", "removed"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "subscriptionId": { "type": "string", "maxLength": 64 },
    "removed": { "type": "boolean" }
  }
}
```

- 错误：`SUBSCRIPTION_NOT_FOUND`（`subscription-not-found`）、`INVALID_REQUEST`（缺参数/超长/未知参数）、`INTERNAL`。
- 示例：`{"subscriptionId":"<subscribe 返回的 id>"}`。

### 3.13 `get_app_events`

- 授权层：`READ_DIAGNOSTIC`；annotations：`readOnlyHint=true, openWorldHint=false`。
- 描述：按游标分页读取本应用事件（无 after 读取当前有界尾部，默认全部主题）；过期或跨进程游标返回
  `CURSOR_EXPIRED` 并提示重新读取，不静默跳过丢失事件；不反向开启任何录制。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "after": { "type": "string", "maxLength": 128, "description": "可选：上次返回的 nextCursor" },
    "topics": {
      "type": "array", "minItems": 1, "maxItems": 4, "uniqueItems": true,
      "items": { "type": "string", "enum": ["app_log", "http", "crash", "pack"] },
      "description": "可选：主题过滤（1..4 项、不重复），缺省为全部主题"
    },
    "packId": { "type": "string", "maxLength": 128, "description": "可选：仅 topics 包含 pack 时合法，只读取该扩展包事件（PackId）" },
    "limit": { "type": "integer", "minimum": 1, "maximum": 200, "default": 50, "description": "可选：每页条数，默认 50" }
  },
  "required": []
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "processEpoch", "events", "nextCursor", "hasMore", "coverage"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "processEpoch": { "type": "string", "maxLength": 64 },
    "events": { "type": "array", "items": { "$ref": "#/definitions/AppEvent" } },
    "nextCursor": { "type": "string", "maxLength": 128 },
    "hasMore": { "type": "boolean" },
    "coverage": { "$ref": "#/definitions/Coverage" }
  }
}
```

- 边界：无 `after` 读当前有界尾部（超出 `limit` 时取最后 `limit` 条并 `hasMore=true`）；指定 `after` 后
  只返回 `seq > after` 的事件；`packId` 须与合法主题组合；不反向开启任何录制，不伪造旧 seq。
- 错误：`CURSOR_EXPIRED`、`INVALID_REQUEST`（`invalid-topics`/`pack-id-without-pack-topic`/`invalid-cursor`/
  `invalid-ttl`/`invalid-pack-id`/`invalid-array-size`/`duplicate-item`）、`INTERNAL`。
- 示例：`{"topics":["http"],"limit":100}`。

事件与 SSE 契约见 §5。

---

## 4. C/E 层：10 个控制工具 + 1 个执行工具

C/E 工具（`policy=CONTROL`/`EXECUTION`）共同安全模型：全局原验证 + `CONTROL_LAYER_LOCKED` 请求级证明；
参数严格白名单；只调用应用已有功能入口，不能传类名/Intent extras/SQL/路径执行任意操作；只返回纯值；
后台限制真实返回 `SERVICE_UNAVAILABLE` 与置前台指引，不靠无障碍或系统权限绕过；不新增永久调度或开机自启。

### 4.1 `pack_import_prepare`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=false, idempotentHint=false, openWorldHint=true`。
- 描述：三步式导入第 1 步：准备预览。URL 来源经受限下载器获取（公网 HTTPS，局域网开发用途须显式确认），
  bytes 来源仅支持 ≤1 MiB 小包；只暂存校验，不执行包代码、不注册、不授权。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "source": {
      "type": "object",
      "additionalProperties": false,
      "required": ["kind"],
      "description": "扩展包来源：kind=url 经受限下载器获取；kind=bytes 仅支持 ≤1 MiB 小包",
      "properties": {
        "kind": { "type": "string", "enum": ["url", "bytes"] },
        "url": { "type": "string", "maxLength": 16384, "description": "绝对 http(s) 地址，≤16384 UTF-8 字节，不允许 userinfo" },
        "sha256": { "type": "string", "pattern": "^[0-9a-fA-F]{64}$", "description": "可选：原始下载字节的 SHA-256 期望值" },
        "allowLanDevelopment": { "type": "boolean", "description": "局域网开发用途（明文 HTTP/私网回环）；必须同时设置 allowLanDevelopmentConfirmed=true" },
        "fileName": { "type": "string", "maxLength": 255, "description": "bytes 来源文件名提示（≤255 字节，不含路径分隔符/控制字符）" },
        "base64": { "type": "string", "maxLength": 1398104, "description": "bytes 来源 Base64 内容（解码后 ≤1 MiB）" }
      }
    },
    "allowLanDevelopmentConfirmed": { "type": "boolean", "description": "确认局域网开发用途风险；source.allowLanDevelopment=true 时必须为 true" }
  },
  "required": ["source"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "previewId", "expiresAtEpochMs", "pack", "manifest", "download", "contentSha256", "permissionHash", "permissions", "risks", "requires", "enabledOnCommit"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "previewId": { "type": "string", "maxLength": 64 },
    "expiresAtEpochMs": { "type": "integer" },
    "pack": { "anyOf": [{ "type": "null" }, { "$ref": "#/definitions/PackRefJSON" }] },
    "manifest": {
      "type": "object",
      "required": ["id", "name", "versionName", "versionCode", "components", "commands"],
      "properties": {
        "id": { "type": "string" },
        "name": { "type": "string" },
        "versionName": { "type": "string" },
        "versionCode": { "type": "integer" },
        "components": {
          "type": "array",
          "items": {
            "type": "object", "required": ["id", "kind"],
            "properties": { "id": { "type": "string" }, "kind": { "enum": ["js", "dex", "native"] } }
          }
        },
        "commands": {
          "type": "array",
          "items": {
            "type": "object", "required": ["name", "component", "sourceExported"],
            "properties": {
              "name": { "type": "string" },
              "component": { "type": "string" },
              "sourceExported": { "type": "boolean" }
            }
          }
        }
      }
    },
    "download": {
      "type": "object",
      "required": ["initialHost", "finalHost", "bytes", "sha256"],
      "properties": {
        "initialHost": { "type": ["string", "null"] },
        "finalHost": { "type": ["string", "null"] },
        "bytes": { "type": "string", "pattern": "^(0|[1-9][0-9]*)$" },
        "sha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" }
      }
    },
    "contentSha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" },
    "permissionHash": { "type": "string", "pattern": "^[0-9a-f]{64}$" },
    "permissions": {
      "type": "object",
      "required": ["capabilities", "network", "tools", "routes"],
      "properties": {
        "capabilities": { "type": "array", "items": { "type": "string" } },
        "network": { "type": "string" },
        "tools": {
          "type": "array",
          "items": { "type": "object", "required": ["name", "isWrite"], "properties": { "name": { "type": "string" }, "isWrite": { "type": "boolean" } } }
        },
        "routes": { "type": "array", "items": { "type": "string" } }
      }
    },
    "risks": { "type": "array", "items": { "type": "string" } },
    "requires": {
      "type": "object",
      "required": ["trustConfirmation", "networkOpenApproval", "upgradeConfirmation"],
      "properties": {
        "trustConfirmation": { "type": "boolean" },
        "networkOpenApproval": { "type": "boolean" },
        "upgradeConfirmation": { "type": "boolean" }
      }
    },
    "enabledOnCommit": { "type": "boolean" }
  }
}
```

- 行为与边界：URL 来源复用受限下载器（默认仅公网 HTTPS，连接 15s/读取 30s/总 120s、上限 64 MiB；局域网
  开发用途须 `allowLanDevelopment=true` 且 `allowLanDevelopmentConfirmed=true`，明确明文告警，不接受公网
  HTTP、userinfo、fragment）；`bytes` 解码 ≤1 MiB；`source.kind=url` 只允许 `kind/url/sha256/allowLanDevelopment`，
  `bytes` 只允许 `kind/fileName/base64`；未知键 `INVALID_REQUEST`。`permissions.network` 为
  `NetworkPolicy.canonical()`（`none` / `patterns:...` / `open`）。只 prepare，不执行代码、不注册、不授权。
  每会话最多 2 个未提交预览、全服务最多 8 个、TTL 5 分钟（`previewId` 24 随机字节→48 位小写 hex）。
  下载错误 guidance：`PERMISSION_DENIED`+`import.download`、`TIMEOUT`、`IMPORT_LIMIT_EXCEEDED`、`IO_FAILED`、
  `INVALID_REQUEST`（均 path `import.download`）。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`IMPORT_LIMIT_EXCEEDED`（`PREVIEW_SESSION_LIMIT`/
  `PREVIEW_SERVICE_LIMIT`/`PREVIEW_ID_UNAVAILABLE`；`BYTES_DECODED_LIMIT_EXCEEDED`）、`PERMISSION_DENIED`、
  `TIMEOUT`、`IO_FAILED`、`MANIFEST_INVALID`/`PACKLIB_INCOMPATIBLE`/`TOOL_CONFLICT` 等包校验码、
  `SERVICE_UNAVAILABLE`（`PACK_MANAGER_UNAVAILABLE`）、`INTERNAL`。
- 示例：`{"source":{"kind":"url","url":"https://example.com/demo.zip","sha256":"<64hex>"}}`。

### 4.2 `pack_import_commit`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=false, openWorldHint=false`。
- 描述：三步式导入第 2 步：按预览哈希与逐项风险确认提交导入。必须匹配同会话未过期预览的
  contentSha256/permissionHash；DEX/native 信任、open 网络、升级风险分别显式确认；默认不授权任何写工具；
  提交只登记元数据，不执行包代码。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "previewId": { "type": "string", "description": "prepare 返回的预览 id" },
    "contentSha256": { "type": "string", "description": "预览返回的 contentSha256（64 位小写 hex）" },
    "permissionHash": { "type": "string", "description": "预览返回的 permissionHash（64 位小写 hex）" },
    "confirmTrust": { "type": "boolean", "description": "DEX/native 信任确认（requires.trustConfirmation=true 时必须为 true）" },
    "confirmUpgrade": { "type": "boolean", "description": "升级风险确认（requires.upgradeConfirmation=true 时必须为 true）" },
    "networkOpenApproved": { "type": "boolean", "description": "open 网络批准（requires.networkOpenApproval=true 时必须为 true）" },
    "toolPermissions": { "type": "object", "description": "声明工具名 -> 是否授权；默认不授权任何写工具", "additionalProperties": { "type": "boolean" } },
    "routePermissions": { "type": "object", "description": "声明路由名 -> 是否授权", "additionalProperties": { "type": "boolean" } }
  },
  "required": ["previewId", "contentSha256", "permissionHash", "confirmTrust", "confirmUpgrade", "networkOpenApproved", "toolPermissions", "routePermissions"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "info", "enabled", "contentSha256"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "info": {
      "type": "object",
      "description": "沿用旧 PackJson.info 对象（docs/pack-mcp.md）：id、revision、epoch(integer)、name、version、versionCode、description、author、state、installedAtEpochMs、network、permissionHash、capabilities、tools、apiRoutes、selfTests、ttsEngines、hooks、tasks"
    },
    "enabled": { "type": "boolean", "description": "新包 true；升级沿旧 enabled（state != DISABLED）" },
    "contentSha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" }
  }
}
```

- 判定与边界：必须同会话（会话 id 绑定）、未过期、未被消费；`contentSha256`/`permissionHash` 不匹配 →
  `IMPORT_CONFIRMATION_MISMATCH`（`IMPORT_CONTENT_MISMATCH`/`IMPORT_PERMISSION_MISMATCH`）；`toolPermissions`/
  `routePermissions` 含未声明名 → `IMPORT_CONFIRMATION_MISMATCH`（`IMPORT_TOOL_SELECTION_MISMATCH`/
  `IMPORT_ROUTE_SELECTION_MISMATCH`）；风险确认缺失 → `IMPORT_TRUST_CONFIRMATION_REQUIRED`/
  `IMPORT_NETWORK_OPEN_APPROVAL_REQUIRED`/`IMPORT_UPGRADE_CONFIRMATION_REQUIRED`。预览过期/跨会话/已消费统一
  `IMPORT_PREVIEW_EXPIRED`。`toolPermissions.filterValues { it }` 才进 `PackGrant`，默认不授权任何写工具，
  路由同理。commit 沿宿主 `HostPackManager`，成功后预览立即失效；提交失败/取消会清理暂存并保留旧安装。
  保持原导入 enabled 规则（新包 true、升级沿旧值），注册/启用仍只登记元数据、零包代码执行。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`IMPORT_CONFIRMATION_MISMATCH`、`IMPORT_PREVIEW_EXPIRED`、
  `SERVICE_UNAVAILABLE`、包层 `PackErrorCode`（如 `MANIFEST_INVALID`、`NEEDS_RESTART`、`IO_FAILED`）、`INTERNAL`。
- 示例：`{"previewId":"<48hex>","contentSha256":"<64hex>","permissionHash":"<64hex>","confirmTrust":false,"confirmUpgrade":false,"networkOpenApproved":false,"toolPermissions":{},"routePermissions":{}}`。

### 4.3 `pack_import_discard`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=false, idempotentHint=true, openWorldHint=false`。
- 描述：三步式导入第 3 步：丢弃未提交的导入预览并清理其暂存。仅可操作本会话预览；重复丢弃返回
  discarded=false；他人或过期预览统一 `IMPORT_PREVIEW_EXPIRED`；不删除任何已安装扩展包。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "previewId": { "type": "string", "description": "prepare 返回的预览 id" }
  },
  "required": ["previewId"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "previewId", "discarded"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "previewId": { "type": "string", "maxLength": 64 },
    "discarded": { "type": "boolean" }
  }
}
```

- 边界：仅清理本预览的暂存 token，不删除已安装包；已丢弃的幂等返回 `discarded:false`；清理失败
  `IO_FAILED`（`IMPORT_CLEANUP_FAILED`）红牌，不静默吞掉。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`IMPORT_PREVIEW_EXPIRED`、`IO_FAILED`、
  `SERVICE_UNAVAILABLE`、`INTERNAL`。
- 示例：`{"previewId":"<48hex>"}`。

### 4.4 `check_app_update`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：显式触发 fork 稳定版更新检查（与界面及 `get_update_state` 共用同一 `AppUpdateChecker` 选择器与缓存）；
  不下载、不安装 APK，不修改书源；10 秒预算。

输入 JSON Schema：`{"type":"object","properties":{},"required":[]}`。

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "checkedAtEpochMs", "status", "current", "candidate", "selectorPolicy"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "checkedAtEpochMs": { "type": "integer" },
    "status": { "enum": ["available", "latest"] },
    "current": {
      "type": "object", "required": ["versionName", "versionCode"],
      "properties": { "versionName": { "type": "string" }, "versionCode": { "type": "integer" } }
    },
    "candidate": {
      "anyOf": [
        { "type": "null" },
        {
          "type": "object",
          "required": ["versionName", "versionCode", "fileName", "downloadUrl", "assetUrl", "size"],
          "properties": {
            "versionName": { "type": "string" },
            "versionCode": { "type": ["integer", "null"] },
            "fileName": { "type": "string" },
            "downloadUrl": { "type": "string" },
            "assetUrl": { "type": "string" },
            "size": { "type": "string", "pattern": "^(0|[1-9][0-9]*)$" }
          }
        }
      ]
    },
    "selectorPolicy": { "type": "string", "maxLength": 128 }
  }
}
```

- 边界：只显式触发已有 fork 检查（`Ryfferty/legado` stable releases），10s 预算；不下载/安装/改源；
  与 UI/`get_update_state` 共用同一 `AppUpdateChecker` 选择器与缓存，不另造第二实现。
- 错误：`CONTROL_LAYER_LOCKED`、`TIMEOUT`（reason `TIMEOUT`）、`UNSUPPORTED`（`NO_COMPATIBLE_ABI`，附 guidance）、
  `SERVICE_UNAVAILABLE`（`HTTP_ERROR`/`NETWORK_ERROR`/`INVALID_RESPONSE`）、`INTERNAL`（`UNEXPECTED_ERROR`/
  `CURRENT_INFO_UNAVAILABLE`）。
- 示例：`{"name":"check_app_update","arguments":{}}`。

### 4.5 `navigate_app`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：打开应用内固定页面（main/settings/about/pack_manage/source_manage/reader）。reader 必须提供本地
  已有书的 bookUrl，其他目标禁止 bookUrl；不接受任意 URI、组件名、Intent extras 或深链；应用在后台时
  返回 SERVICE_UNAVAILABLE 并提示将应用置前台；仅观察到的目标页面才报告 opened，否则为 accepted。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "destination": { "type": "string", "enum": ["main", "settings", "about", "pack_manage", "source_manage", "reader"], "description": "固定内部页面" },
    "bookUrl": { "type": "string", "minLength": 1, "maxLength": 16384, "description": "仅 destination=reader 时必填：本地已有书的 bookUrl" }
  },
  "required": ["destination"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "actionId", "destination", "status", "observedActivity"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "actionId": { "type": "string", "maxLength": 64 },
    "destination": { "enum": ["main", "settings", "about", "pack_manage", "source_manage", "reader"] },
    "status": { "enum": ["opened", "accepted"] },
    "observedActivity": { "type": ["string", "null"] }
  }
}
```

- 边界：映射固定内部 Activity/既有导航入口；`reader` 必须 `bookUrl` 且本地 DB 有书（否则 `NOT_FOUND`
  `BOOK_NOT_FOUND`）；其他目标出现 `bookUrl` → `INVALID_REQUEST`（`unexpected-book-url`）；后台 →
  `SERVICE_UNAVAILABLE`（`APP_IN_BACKGROUND`，guidance 置前台）；`accepted` 不宣称页面已打开，实际可用性由
  `get_app_state` 验证。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`NOT_FOUND`、`IO_FAILED`（`BOOK_LOOKUP_FAILED`）、
  `SERVICE_UNAVAILABLE`（`APP_IN_BACKGROUND`/`NAVIGATION_FAILED`）、`INTERNAL`。
- 示例：`{"destination":"settings"}` 或 `{"destination":"reader","bookUrl":"<bookUrl>"}`。

### 4.6 `set_app_setting`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：修改六个白名单应用设置键之一（recordHttpLog/recordLog/packUrlRouteEnabled/autoUpdateVariant/
  mcpIdleTimeoutMinutes/nativeLoadMode），按 expectedValue 做 CAS；不接受令牌、签名、URL 或权限库键，不能开启
  令牌保护。仅 nativeLoadMode 键返回 pendingRestartPacks：按写入并读回后的新策略求值，
  state 为 reloadable（已加载的 native 实例其加载模式与新策略不一致，禁用再启用即按新策略重载）或
  process_restart（该包 native 代码仍驻留进程或处于 NEEDS_RESTART，需进程重启），可为空数组。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "key": {
      "type": "string",
      "enum": ["recordHttpLog", "recordLog", "packUrlRouteEnabled", "autoUpdateVariant", "mcpIdleTimeoutMinutes", "nativeLoadMode"],
      "description": "六个白名单设置键之一"
    },
    "value": {
      "description": "新值：布尔键为 boolean；mcpIdleTimeoutMinutes 为 0..1440 的 integer（不接受字符串）；nativeLoadMode 为 auto|force_file|force_memfd 小写字符串枚举",
      "anyOf": [
        { "type": "boolean" },
        { "type": "integer", "minimum": 0, "maximum": 1440 },
        { "type": "string", "enum": ["auto", "force_file", "force_memfd"] }
      ]
    },
    "expectedValue": {
      "description": "期望的当前值（CAS）；类型和范围与 value 相同，不符返回 PRECONDITION_FAILED",
      "anyOf": [
        { "type": "boolean" },
        { "type": "integer", "minimum": 0, "maximum": 1440 },
        { "type": "string", "enum": ["auto", "force_file", "force_memfd"] }
      ]
    }
  },
  "required": ["key", "value", "expectedValue"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "key", "oldValue", "newValue", "changed"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "key": { "enum": ["recordHttpLog", "recordLog", "packUrlRouteEnabled", "autoUpdateVariant", "mcpIdleTimeoutMinutes", "nativeLoadMode"] },
    "oldValue": { "anyOf": [{ "type": "boolean" }, { "type": "integer" }, { "type": "string" }] },
    "newValue": { "anyOf": [{ "type": "boolean" }, { "type": "integer" }, { "type": "string" }] },
    "changed": { "type": "boolean" },
    "pendingRestartPacks": {
      "type": "array",
      "description": "仅 key=nativeLoadMode 返回（可为空数组）；其它键无此键",
      "items": {
        "type": "object",
        "required": ["pack", "state"],
        "properties": {
          "pack": { "$ref": "#/definitions/PackRefJSON" },
          "state": { "enum": ["reloadable", "process_restart"] }
        }
      }
    }
  }
}
```

- 行为与边界：键→`AppConfig` 明确属性（`recordHttpLog` 走与旧 `set_http_log_recording` 相同的
  `HttpLogController.setRecording` 路径；`recordLog`/`packUrlRouteEnabled`/`autoUpdateVariant`/`mcpIdleTimeoutMinutes`
  读写 AppConfig；`nativeLoadMode` 读写真实属性 `AppConfig.nativeLoadMode`——与设置页
  `ListPreference` 同一个默认偏好键，setter 只接受三值，W3-I 接线后不再经由占位对象）；类型错/枚举错
  （`invalid-value-type`/`invalid-enum-value`）、超范围
  （`value-out-of-range`）、未知键（`unknown-setting-key`）→ `INVALID_REQUEST`；CAS 不符 →
  `PRECONDITION_FAILED`（`EXPECTED_VALUE_MISMATCH`）；写入后回读校验失败 → `IO_FAILED`
  （`SETTINGS_READ_FAILED`/`SETTINGS_WRITE_FAILED`/`SETTING_WRITE_NOT_PERSISTED`）。
  `pendingRestartPacks`（仅 `nativeLoadMode` 键）在写入并回读之后按新策略求值（合法 no-op 调用按当前值求值），
  数据源是已解析包管理器的 native 加载模式只读出口（`PackHost.pendingNativeRestarts`）：`reloadable`＝该包有
  已加载 native 实例且其实例模式与新策略的 effective 模式不一致；`process_restart`＝该包 native 驻留失败或处于
  `NEEDS_RESTART`（无论有无实例，仅进程重启可清除）。只列声明了 native 组件的包（纯 JS/DEX 包不受该设置影响，
  即使 `NEEDS_RESTART` 也不列出）；按 pack id 稳定排序；本进程没有已解析 manager 时为空数组（不会为此构造
  manager），只读出口不可用或抛错时同样为空数组而不使写入失败。切换该设置只影响之后的加载会话，已加载实例不会
  被自动切换。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`PRECONDITION_FAILED`、`IO_FAILED`、`INTERNAL`。
- 示例：`{"key":"recordHttpLog","value":true,"expectedValue":false}`。

### 4.7 `control_app_service`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：启动、停止或重启固定服务 web/mcp；已处于目标状态返回 unchanged。mcp 的 stop/restart 先返回
  accepted，随后由有界一次性任务（延迟不超过 250ms）执行，并最多观察 2 秒；响应送达不代表停服完成，
  失联后只能经应用界面重启。后台限制或启动失败返回 SERVICE_UNAVAILABLE 与置前台指引；无永久调度与开机自启。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "service": { "type": "string", "enum": ["web", "mcp"], "description": "固定服务" },
    "action": { "type": "string", "enum": ["start", "stop", "restart"], "description": "服务动作" }
  },
  "required": ["service", "action"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "actionId", "service", "action", "status", "observedRunning"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "actionId": { "type": "string", "maxLength": 64 },
    "service": { "enum": ["web", "mcp"] },
    "action": { "enum": ["start", "stop", "restart"] },
    "status": { "enum": ["unchanged", "accepted"] },
    "observedRunning": { "type": "boolean" }
  }
}
```

- 行为与边界：仅固定 `web`/`mcp`；already desired state → `unchanged`；mcp stop/restart 调度一次性任务
  （延迟 200ms，封顶 250ms）并在响应时观察状态；web stop/start 走既有 `WebService`；启动观察最多 2s；
  无外部永久调度/开机自启。后台/前台服务限制 → `SERVICE_UNAVAILABLE`（`BACKGROUND_RESTRICTED`/
  `SERVICE_ACTION_FAILED`，guidance 置前台）。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`（`invalid-service`/`invalid-action`）、`SERVICE_UNAVAILABLE`、`INTERNAL`。
- 示例：`{"service":"mcp","action":"restart"}`。

### 4.8 `control_read_aloud`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：控制当前朗读服务：play/pause/resume/stop/next_paragraph/prev_paragraph/next_chapter/prev_chapter。
  play 仅对当前已打开且正文已缓存的阅读会话生效，不隐式开书、联网或切换引擎；未运行时 pause/resume/stop
  及前后导航返回 unchanged；无阅读会话时 play 返回 PRECONDITION_FAILED；服务状态未确认时返回 accepted，
  可查询 get_read_aloud_state。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "action": {
      "type": "string",
      "enum": ["play", "pause", "resume", "stop", "next_paragraph", "prev_paragraph", "next_chapter", "prev_chapter"],
      "description": "朗读动作"
    }
  },
  "required": ["action"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "actionId", "action", "status", "before", "after"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "actionId": { "type": "string", "maxLength": 64 },
    "action": { "enum": ["play", "pause", "resume", "stop", "next_paragraph", "prev_paragraph", "next_chapter", "prev_chapter"] },
    "status": { "enum": ["applied", "unchanged", "accepted"] },
    "before": { "$ref": "#/definitions/ReadAloudStateView" },
    "after": { "$ref": "#/definitions/ReadAloudStateView" }
  },
  "definitions": {
    "ReadAloudStateView": {
      "type": "object",
      "required": ["capturedAtEpochMs", "running", "paused", "bookUrl", "chapterIndex", "chapterPosition", "engineKind", "limitations"],
      "properties": {
        "capturedAtEpochMs": { "type": "integer" },
        "running": { "type": "boolean" },
        "paused": { "type": "boolean" },
        "bookUrl": { "type": ["string", "null"] },
        "chapterIndex": { "type": ["integer", "null"] },
        "chapterPosition": { "type": ["integer", "null"] },
        "engineKind": { "enum": ["system", "http", "pack", "unknown"] },
        "limitations": { "type": "array", "items": { "type": "string" } }
      }
    }
  }
}
```

- 行为与边界：逐动作映射唯一既有 `ReadAloud` 入口；`play` 无已打开且正文已缓存阅读会话 →
  `PRECONDITION_FAILED`（`NO_READABLE_CONTEXT`，guidance）；后台启动 → `SERVICE_UNAVAILABLE`
  （`APP_IN_BACKGROUND`）；派发异常 → `SERVICE_UNAVAILABLE`（`READ_ALOUD_DISPATCH_FAILED`）；未运行时
  pause/resume/stop/前后导航 → `status:"unchanged"` 且 `before==after`；有界观察 2s，观察到期望状态才
  `applied`，否则 `accepted`，不把吞异常的原函数当成功依据。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`（`invalid-action`）、`PRECONDITION_FAILED`、
  `SERVICE_UNAVAILABLE`、`INTERNAL`。
- 示例：`{"action":"pause"}`。

### 4.9 `set_reading_progress`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：CAS 写入本地已有书的阅读进度（chapterIndex/chapterPosition/updatedAtEpochMs 分别映射
  Book.durChapterIndex/durChapterPos/durChapterTime）。存在活动阅读会话或 expected 与当前不一致时返回
  PRECONDITION_FAILED 且 DB 零写入；缺目录章节、缺正文缓存或位置越界被拒且不下载；无活动会话时单事务提交；
  不触发 WebDAV 上传，不修改阅读器内存状态。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "bookUrl": { "type": "string", "minLength": 1, "maxLength": 16384, "description": "本地已有书的 bookUrl" },
    "chapterIndex": { "type": "integer", "minimum": 0, "maximum": 2147483647, "description": "目标章节索引" },
    "chapterPosition": { "type": "integer", "minimum": 0, "maximum": 2147483647, "description": "章内字符位置" },
    "expected": {
      "type": "object",
      "additionalProperties": false,
      "description": "期望的当前三元组（CAS）",
      "required": ["chapterIndex", "chapterPosition", "updatedAtEpochMs"],
      "properties": {
        "chapterIndex": { "type": "integer", "minimum": 0, "maximum": 2147483647, "description": "章节索引" },
        "chapterPosition": { "type": "integer", "minimum": 0, "maximum": 2147483647, "description": "章内字符位置" },
        "updatedAtEpochMs": { "type": "integer", "minimum": 0, "maximum": 9007199254740991, "description": "Book.durChapterTime（epoch 毫秒）" }
      }
    }
  },
  "required": ["bookUrl", "chapterIndex", "chapterPosition", "expected"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "bookUrl", "old", "current", "changed"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "bookUrl": { "type": "string", "maxLength": 16384 },
    "old": { "$ref": "#/definitions/ProgressTriple" },
    "current": { "$ref": "#/definitions/ProgressTriple" },
    "changed": { "type": "boolean", "description": "严格按持久化三元组是否实际变化；同值重复调用 changed=false（合法 no-op）" }
  },
  "definitions": {
    "ProgressTriple": {
      "type": "object",
      "required": ["chapterIndex", "chapterPosition", "updatedAtEpochMs"],
      "properties": {
        "chapterIndex": { "type": "integer", "minimum": 0, "maximum": 2147483647 },
        "chapterPosition": { "type": "integer", "minimum": 0, "maximum": 2147483647 },
        "updatedAtEpochMs": { "type": "integer", "minimum": 0, "maximum": 9007199254740991 }
      }
    }
  }
}
```

- 行为与边界（冻结语义）：`updatedAtEpochMs` = `Book.durChapterTime`（`get_reading_progress.data.durChapterTime`
  同源）；活动阅读会话（Reader 持有该 bookUrl）→ `PRECONDITION_FAILED`（`ACTIVE_READING_SESSION`，guidance
  「等待用户退出该书阅读界面后重试」，DB 零写入）；expected 三元组与当前完全相等（含同毫秒时间戳）→ CAS
  匹配、写入同值、`changed:false`；时间戳前进后的旧 expected 重放 → `PRECONDITION_FAILED`
  （`EXPECTED_PROGRESS_MISMATCH`）；写入成功时 `current.updatedAtEpochMs` 更新为本次写入时刻；缺书/章节/正文
  缓存或位置越界明确失败不下载；不触发 WebDAV，不走旧 `BookController.saveBook`。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`（`missing-argument`/`invalid-value-type`/`value-out-of-range`/
  `unknown-argument`/`POSITION_OUT_OF_RANGE`）、`NOT_FOUND`（`BOOK_NOT_FOUND`/`CHAPTER_NOT_FOUND`/
  `CONTENT_NOT_CACHED`）、`PRECONDITION_FAILED`（`ACTIVE_READING_SESSION`/`EXPECTED_PROGRESS_MISMATCH`）、
  `IO_FAILED`（`SESSION_CHECK_FAILED`/`BOOK_READ_FAILED`/`CHAPTER_READ_FAILED`/`CONTENT_READ_FAILED`/
  `PROGRESS_WRITE_FAILED`/`PROGRESS_WRITE_NOT_PERSISTED`）、`INTERNAL`。
- 示例：`{"bookUrl":"<bookUrl>","chapterIndex":1,"chapterPosition":120,"expected":{"chapterIndex":1,"chapterPosition":100,"updatedAtEpochMs":1765200000000}}`。

### 4.10 `set_mcp_tool_enabled`

- 授权层：`CONTROL`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=true, openWorldHint=false`。
- 描述：强令牌管理入口：启用或关闭四个内置数据写工具或扩展包命令授权。builtin 仅接受
  save_source/delete_sources/set_cookie/clear_cookies；pack_command 必须提供 id 与 command；不能开启访问令牌保护。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "scope": { "type": "string", "enum": ["builtin", "pack_command"], "description": "builtin 或 pack_command" },
    "tool": { "type": "string", "description": "scope=builtin 时为四个内置写工具名之一" },
    "id": { "type": "string", "description": "scope=pack_command 时的扩展包 id" },
    "command": { "type": "string", "description": "scope=pack_command 时的声明命令名" },
    "enabled": { "type": "boolean", "description": "true 启用，false 撤销" }
  },
  "required": ["scope", "enabled"]
}
```

输出（成功 `data`）JSON Schema：

```json
{
  "type": "object",
  "required": ["schemaVersion", "scope", "tool", "pack", "command", "enabled"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "scope": { "enum": ["builtin", "pack_command"] },
    "tool": { "type": ["string", "null"], "enum": ["save_source", "delete_sources", "set_cookie", "clear_cookies", null] },
    "pack": { "anyOf": [{ "type": "null" }, { "$ref": "#/definitions/PackRefJSON" }] },
    "command": { "type": ["string", "null"] },
    "enabled": { "type": "boolean" }
  }
}
```

- 行为与边界：`builtin` 禁止 `id`/`command` 且 `tool` 必须是四名之一；`pack_command` 禁止 `tool` 且必须
  `id`+`command`，校验包已安装、命令已声明；写入走 `McpBuiltinPermissionStore`（原子持久化、撤销日志优先）
  或 `HostPackCommandGrantAuthorizer`（撤销时协调取消该命令在途 MCP 调用）；写失败保持旧状态并报
  `IO_FAILED`（`PERMISSION_STORE_WRITE_FAILED` / `COMMAND_GRANT_WRITE_FAILED`），不内存先放行。
  保护关闭时本工具自身 `CONTROL_LAYER_LOCKED`，无法自解锁；不接受 token/签名/URL/权限库键。
- 错误：`CONTROL_LAYER_LOCKED`、`INVALID_REQUEST`、`IO_FAILED`、`SERVICE_UNAVAILABLE`（`PACK_MANAGER_UNAVAILABLE`/
  `PACK_COMMAND_GRANTS_UNAVAILABLE`）、`PACK_NOT_FOUND`、`COMMAND_NOT_FOUND`、`INTERNAL`。
- 示例：`{"scope":"builtin","tool":"save_source","enabled":true}`。

### 4.11 `pack_call`（E 层）

- 授权层：`EXECUTION`；annotations：`readOnlyHint=false, destructiveHint=true, idempotentHint=false, openWorldHint=true`。
- 描述：调用扩展包清单中声明的任意命令（通用包命令入口）。命令默认按写类处理并需宿主显式授权，映射到写工具
  别名的命令还须全部写别名当前授权成立；argJson 省略或空白转为空串，非空必须为严格 JSON（≤1048576 字符且
  ≤1MiB UTF-8、深度≤64）；timeoutMs 默认 10000，正整数，按执行策略封顶 30000；不接受
  sourceKey/url/proxy/network/caller/component/path/isWrite/readOnly 等字段。

输入 JSON Schema：

```json
{
  "type": "object",
  "properties": {
    "id": { "type": "string", "description": "扩展包 id（PackId 格式）" },
    "command": { "type": "string", "description": "清单 commands 中声明的命令名" },
    "argJson": { "type": "string", "description": "可选：严格 JSON 参数串；省略或空白视为空串" },
    "timeoutMs": { "type": "integer", "minimum": 1, "maximum": 30000, "description": "可选：调用超时毫秒；默认 10000，封顶 30000" }
  },
  "required": ["id", "command"]
}
```

输出（成功 / 经包运行时失败的 `PackResult` 封套）JSON Schema：

```json
{
  "type": "object",
  "required": ["code", "data", "message", "isError", "requestId", "elapsedMs"],
  "properties": {
    "code": { "type": "string" },
    "data": { "description": "命令返回的 JSON 值；非法 JSON 原文保留为 string；失败时为包层失败 data" },
    "message": { "type": ["string", "null"] },
    "isError": { "type": "boolean" },
    "requestId": { "type": "string" },
    "elapsedMs": { "type": "integer", "minimum": 0 }
  }
}
```

`pack_call` 的返回封套按路径唯一判定：

- **a) 包运行时/manager `PackResult`**：包运行时/manager 以 `PackResult` 返回的成功或失败（包括 manager 准入拒绝，
  以及运行期 `TIMEOUT`、`CANCELLED`、`NEEDS_RESTART`、`PERMISSION_DENIED`、`COMMAND_NOT_FOUND`、`PACK_DISABLED`、
  `COMPONENT_MISSING`、`IO_FAILED` 等）→ 六键 `{code,data,message,isError,requestId,elapsedMs}`
  （`PackMcpJson.result` / `PackJson.result` 投影，即上方 JSON Schema），`data` 为命令返回数据或包层失败 data。
- **b) 桥接层/准入前失败**：参数非法（`INVALID_REQUEST`）、管理器不可用或包信息查询失败（`INTERNAL`）、
  包未安装（`PACK_NOT_FOUND`）、桥接层抛出的 `PackTimeoutException`（`TIMEOUT`）、`PackCancelledException`
  （`CANCELLED`）、`PackException`（原 `diagnostic.code.wire`）或普通异常（`INTERNAL`）→ 通用新失败封套
  `{"code":...,"data":{"schemaVersion":1,"reason":...,"guidance":...},"message":"...","isError":true}`
  （**不含** `requestId`/`elapsedMs`，不伪造 manager 请求 id）。
- **c) 请求协程取消**：`kotlinx.coroutines.CancellationException` 由 `PackCommandBridge` 原样重新抛出，不返回任何
  `CallToolResult`；只有包域的 `PackCancelledException` 才映射到新失败封套 `code="CANCELLED"`。

判定只看错误产生在 a) 还是 b)：同一错误码名（如 `INVALID_REQUEST`、`PACK_NOT_FOUND`、`TIMEOUT`）经
manager/运行时返回 `PackResult` 时按 a) 六键，由桥接层直接返回或抛出时按 b) 新封套，不按错误码名猜测封套。

- 行为与边界：链路 `pack_call → PackCommandBridge → PackInvocation(expectedRef=当前 info.ref,
  entry=McpCommand, caller=Mcp(sessionId)) → PackRuntimeInvocation(..., Direct) → HostPackManager.invokeRuntime
  → DefaultPackManager.invokeRuntime → admit → 既有 InvocationPlan/PackWorker/runPlan/deliver`；快照当前
  `info.ref` 作为 `expectedRef`（升级/换代期间旧 ref 被拒绝而非重定向）；协程取消映射为协作 `cancellation`；
  始终 `PackRuntimeNetwork.Direct`，不读取书源代理；不构造 Host+DirectCommand，不走无 expectedRef 便捷重载；
  不新建线程池/截止时间/队列/epoch 账本；参数严格白名单、`argJson` 必须严格 JSON（无裸标识符、深度≤64、
  1 MiB 上限）、`timeoutMs` 不接受字符串、四舍五入为零/负数拒绝、超过 30000 封顶；未知字段（如
  `sourceKey`/`url`/`proxy`/`network`/`caller`/`component`/`path`/`isWrite`/`readOnly`）拒绝。
- 错误：`CONTROL_LAYER_LOCKED`（新封套，层门在 handler 前返回）；桥接层/准入前失败按上方 b) 均为新封套
  （参数非法 `INVALID_REQUEST`、包未安装 `PACK_NOT_FOUND`、管理器不可用/包信息查询失败/普通异常 `INTERNAL`、
  `PackTimeoutException`→`TIMEOUT`、`PackCancelledException`→`CANCELLED`、`PackException`→原 `diagnostic.code.wire`）；
  包运行时/manager 返回的 `PackResult`（含准入拒绝与运行期 `PACK_DISABLED`、`COMMAND_NOT_FOUND`、`NEEDS_RESTART`、
  `PERMISSION_DENIED`、`TIMEOUT`、`CANCELLED`、`COMPONENT_MISSING`、`IO_FAILED` 等）按上方 a) 六键返回；
  请求协程取消不返回结果（按上方 c)）。
- 示例：`{"id":"demo-account-pool","command":"describe","argJson":"{}","timeoutMs":10000}`。

---

## 5. SSE 事件流与 O4 契约

### 5.1 通知固定形状

事件订阅通知复用 SDK `notifications/message`（现有端点的 GET SSE 流），`logger="legado.app_events"`，
`level="info"`，`data` 为 `{schemaVersion:1, subscriptionId, event|null, gap|null}`，`event` 与 `gap`
恰有一个非 null：

```json
{
  "schemaVersion": 1,
  "subscriptionId": "<subscribe 返回的 id>",
  "event": { "schemaVersion": 1, "processEpoch": "<epoch>", "seq": "12", "atEpochMs": 1765200000000, "topic": "app_log", "type": "app_log", "payload": { } },
  "gap": null
}
```

```json
{
  "schemaVersion": 1,
  "subscriptionId": "<subscribe 返回的 id>",
  "event": null,
  "gap": { "dropped": 3, "reason": "slow-consumer" }
}
```

- 不新增 MCP WebSocket；不把无限订阅伪装 `notifications/progress`；常规请求仅在图 `_meta.progressToken`
  时发 progress（原有调用级 1/2 与 2/2 逻辑不变），最终结果仍看工具封套。
- O6 空闲停止：GET SSE 不计在途；订阅 TTL 只管理资源，不刷新 `McpIdleTracker` 真实请求时刻；事件发送不算
  新客户端活动；空闲停服/网络重启/服务关闭/会话 `DELETE /mcp` 成功或该会话已授权的 `GET /mcp` 事件流断开
  （未发 DELETE）时释放对应订阅与未提交导入预览。

### 5.2 `Coverage` 对象

`subscribe_app_events` / `get_app_events` 的 `coverage`：

```json
{
  "globalOkHttp": { "available": true, "recording": false },
  "packHttp": { "available": true, "scope": "framework-mediated" },
  "sourceHttp": { "status": "partially-observable", "reason": "书源网络仅在全局 OkHttp 日志记录开启时部分可观察；不覆盖 WebView、独立下载器与原生 socket" },
  "webView": "not-covered",
  "importDownloader": "not-covered",
  "nativeSockets": "not-covered",
  "crashDelivery": "best-effort-process-local"
}
```

`globalOkHttp.recording` 读当前录制开关；`packHttp.available` 仅在已解析包事件源时 true；`webView`/
`importDownloader`/`nativeSockets` 恒 `not-covered`（不宣称全栈覆盖）；`crashDelivery` 为进程内尽力而为，
进程崩溃不保证通知送出；重启后既有 crash 文件由显式读/首次 crash 主题订阅标 `phase:"replayed"`。

### 5.3 `AppEvent`（`get_app_events.events[]` 与通知 `event`）

```json
{
  "type": "object",
  "required": ["schemaVersion", "processEpoch", "seq", "atEpochMs", "topic", "type", "payload"],
  "properties": {
    "schemaVersion": { "const": 1 },
    "processEpoch": { "type": "string", "maxLength": 64 },
    "seq": { "type": "string", "pattern": "^(0|[1-9][0-9]*)$" },
    "atEpochMs": { "type": "integer" },
    "topic": { "enum": ["app_log", "http", "crash", "pack"] },
    "type": { "type": "string", "maxLength": 64 },
    "payload": { "description": "按 topic 封闭联合，见下" }
  }
}
```

| topic | `payload` 字段（纯值） |
| --- | --- |
| `app_log` | `atEpochMs:int, message:string, errorType:string|null, stack:string|null, truncated:bool` |
| `http` | `recordId:decimal string, method:string(≤16), host:string(≤253), status:int|null, durationMs:int|null, errorType:string|null, stack:"global-okhttp", redacted:true` |
| `crash` | `id:string, phase:"recorded"\|"replayed", summary:string, truncated:bool` |
| `pack` | `PackEvent`（与 `get_pack_events.events[]` 同构：`atEpochMs, pack:PackRefJSON|null, requestId:string|null, kind:"diagnostic"\|"network", code:string|null, level:"INFO"\|"WARN"\|"ERROR", message, path:string|null, network:NetworkSummary|null`） |

HTTP 事件不含 URL query/body/header；详情仍用受全局令牌保护的旧 `get_http_log`；新流不复制未脱敏 Cookie。

### 5.4 游标、容量、背压与生命周期

- 游标格式 `v1:<processEpoch>:<seq>`（`processEpoch` 为进程随机 32 位 hex）；跨进程或 `seq` 超出补读环窗
  → `CURSOR_EXPIRED`，返回重新读取指引，不静默跳过。
- 容量：每会话最多 2 订阅、全服务最多 16；每订阅队列 64；单 event ≤16 KiB；宿主补读环最多 1000 件且总
  ≤2 MiB；脱敏先于字节预算。
- 背压：每订阅独立 sender 协程，单次发送超时 500 ms，不阻塞日志写入/包 worker；慢消费者丢最旧队列事件并
  在下一事件前发 gap（`dropped` + `reason:"slow-consumer"`），客户端用游标补读；发送失败不冒泡到生产者，
  连续失败释放该订阅。
- `pack` 实时事件（W3-I 已接线）：事件源是包框架诊断环的只读 tap（`PackDiagnosticsStore`→`DefaultPackManager`
  →`HostPackManager`→`PackHost.addPackEventListener`→`McpHostPackTapRegistrar`→broker），只在至少一个活跃
  订阅含 `pack` 主题时挂接，最后一个此类订阅消失即按身份摘除。tap 在记录事件的线程（包 worker）上同步回调，
  不等待 broker 锁：锁被占用时把该事件转交（有界待发队列，上限 256 条）给下一个持锁者按到达顺序入环，不丢事件、
  不打乱顺序；仅当待发队列满时丢弃并向 `pack` 订阅发 gap。监听异常在框架侧与 broker 侧各隔离一次，不会影响
  包执行或诊断环。
- 生命周期：订阅附着只在显式订阅后，最后一个订阅撤销即移除监听器；TTL 5..300s（默认 60）到期或会话消失
  时释放队列/sender/TTL 任务；订阅到期后再次操作同 id 的 `unsubscribe` 按未知订阅处理（过期无 tombstone），
  本会话已取消 id 重复取消返回 `removed:false`；服务关闭/空闲停止/网络重启 `closeAll`；会话 `DELETE /mcp`
  2xx 后立即 `closeSession`；该会话已授权的 `GET /mcp` SSE 事件流结束（客户端断线/取消/服务停止，且未发
  DELETE）时也按 `Mcp-Session-Id` 解析会话并立即 `closeSession`（SDK 会话本身保持存活，后续工具调用重新登记）。
  事件流打开期间每 15 s 写一次 SSE 注释帧（`: heartbeat`）以发现静默断线，不引入额外会话扫描或定时回收。
  无订阅时允许查询原有日志环；新补读环不承诺保存订阅开始前的历史。
- 流结束释放的接受判据与终止排序：只有 SDK 接受并**成功写出 data 帧**（`data != null` 且发送正常返回）的
  `GET /mcp` 流才计入该会话的已接受活流；被拒绝的 GET（401/403/406、非 SSE、校验期间取消、仅收到心跳注释帧）
  既不计数也不触发释放，不会压住同会话已接受流的结束回调。流必须以 `CancellationException` 结束且该会话已
  无其他已接受活流时才触发 `closeSession`（重复回调按幂等释放处理）。同会话终止（`DELETE /mcp`、已接受流结束、
  `closeAll`、SDK 会话对账消失）与工具调用按每会话终止代次排序：终止的同步释放（关闭订阅/监听器/pack tap 并
  同步摘除导入预览快照）完成前，同会话新开始的工具调用等待；终止时已在途的调用在结束时再次同步释放其资源，
  且不触碰在其之后新调用创建的订阅、监听器、pack tap 或导入预览；释放后的异步暂存清理只处理摘除时刻的快照。
  同代次的同会话工具调用仍可并发（保留既有 BUSY 语义），不引入会话级互斥锁。
- 崩溃线程：`CrashHandler` 保存后只做无阻塞可选事件投递，不在崩溃线程开网络/等 SSE/扫目录；不故意杀用户进程测试。

---

## 6. 边界与明确不支持

1. **无 root、无系统进程/其他应用状态、无无障碍自动化、无全系统 logcat**：`get_app_state` 的活动/服务/任务
   仅本进程已知记录；`get_app_logs` 仅本进程内存日志环；`get_crash_logs` 仅本应用本地 crash 目录。
2. **不新增遥测、时序库、空闲轮询或开机自启**：事件只在显式订阅后由监听器推送；无订阅零 sender/collector；
   `McpService` 空闲停止与既有设置不变；订阅不保活。
3. **不新增 MCP WebSocket**：复用现有 Streamable HTTP 与 SDK `notifications/message` SSE；既有 Web 调试 WS
   属 Web 服务且与 MCP 无关。
4. **SSE 覆盖边界**：只覆盖本应用 `AppLog`、全局 OkHttp 日志（受录制开关约束）、框架中介包 HTTP/诊断事件
   （`packHttp.scope="framework-mediated"`）、本地 crash 索引；`sourceHttp` 仅 `partially-observable`；
   `webView`/`importDownloader`/`nativeSockets` 明确 `not-covered`；不改书源网络栈追求全系统抓包；
   native 可信代码自开 socket 不受框架代理/白名单或事件审计。
5. **DEX/native 是进程内可信代码**，不具备 JS Rhino 沙箱同等隔离；不宣称可全量审计。
6. **控制边界**：`navigate_app` 只接受六个固定 destination；`control_app_service` 只接受 web/mcp；
   `set_app_setting` 只接受六键，不能改 token/签名/URL/权限库；`control_read_aloud` 不隐式开书/联网/切引擎；
   导入工具不提供任意 file/content URI 或 shell；`pack_call` 只能调用 manifest 声明的命令。
7. **不恢复已砍项**：GitHub 反馈系统、multisrc、仓库信任、扩展包备份均不在本批；本地诊断/日志/崩溃读取已在
   本批承载。
8. **版本号**：F2-02 `nativeLoadMode` 已接到真实策略属性（`AppConfig.nativeLoadMode`），
   `pendingRestartPacks` 两态（`reloadable`／`process_restart`）已由 manager 的 native 加载模式只读出口供数（W3-I）；
   F2-02 全局 native 加载模式与设置自宿主 `3.26122313`（versionCode `38553`）起提供。

---

## 7. 调用示例

### 7.1 HTTP 头与 tools/call（保护开启）

```bash
curl -s -X POST "http://127.0.0.1:1236/mcp" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "X-Legado-Token: <令牌>" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "tools/call",
    "params": { "name": "get_app_state", "arguments": {} }
  }'
```

成功响应（`content[0].text` 与 `structuredContent` 同值，节选）：

```json
{
  "code": "OK",
  "data": {
    "schemaVersion": 1,
    "capturedAtEpochMs": 1765200000000,
    "processEpoch": "7f0e...32hex",
    "app": { "applicationId": "io.legado.ryz", "versionName": "3.26...", "versionCode": 38551, "targetSdk": 36 },
    "lifecycle": { "foreground": true, "topActivity": "io.legado.app.ui.main.MainActivity", "activities": [], "services": [], "tasks": [] },
    "packs": { "installedCount": 2, "enabledCount": 1, "loadedCount": 1 },
    "auth": { "tokenRequired": true, "tokenConfigured": true, "newControlAvailable": true },
    "limitations": []
  },
  "message": null,
  "isError": false
}
```

示例为包管理器已在本进程解析（如 MCP 启动时的元数据准入之后）的常见情形；尚未解析时 `packs` 三计数为 `null`，
`limitations` 含 `packs: 包管理器未解析或只读计数源不可用；installedCount/enabledCount/loadedCount 为 null（不构造管理器）`。

### 7.2 保护关闭时调用新 C 工具（预期锁定）

```json
{
  "code": "CONTROL_LAYER_LOCKED",
  "data": {
    "schemaVersion": 1,
    "reason": "TOKEN_PROTECTION_REQUIRED",
    "guidance": "请在「设置 → 其他设置 → Web 与 MCP 访问令牌」配置非空令牌并开启访问令牌保护，再携 X-Legado-Token 重试"
  },
  "message": "MCP 控制/执行层已锁定：需要开启访问令牌保护并携有效令牌",
  "isError": true
}
```

### 7.3 订阅与事件读取

```json
// tools/call subscribe_app_events
{ "topics": ["app_log", "http"], "ttlSec": 60 }
```

```json
// tools/call get_app_events
{ "after": "v1:<processEpoch>:12", "topics": ["app_log", "http"], "limit": 100 }
```

订阅期间服务器在既有 GET SSE 事件流下发 `notifications/message`（logger `legado.app_events`，data 见 §5.1）；
客户端断线重连后使用 `nextCursor` 补读，不必重放订阅；收到 gap 通知时以 `dropped` 与游标补读。

### 7.4 导入三步

1. `pack_import_prepare {"source":{"kind":"url","url":"https://example.com/demo.zip"}}` → 记录 `previewId`、
   `contentSha256`、`permissionHash`、`requires`、`risks`；
2. `pack_import_commit` 携带相同哈希、按 `requires` 逐项确认（DEX/native 信任 / open / 升级）、
   按需在 `toolPermissions`/`routePermissions` 对声明名显式设 `true`（默认无写授权）；
3. 不提交时调用 `pack_import_discard {"previewId":"..."}`；过期/跨会话统一 `IMPORT_PREVIEW_EXPIRED`。

---

## 8. 与其他文档的交叉引用

- `api.md`：Web 默认 1122、MCP 默认 1236、`/mcp`、`X-Legado-Token`、Host/Origin、SSE 与既有工具行为。
- `docs/pack-mcp.md`：扩展包 MCP 协议、50 个静态工具总表（26 旧 + 24 新）、动态包工具、保留名与封套。
- `docs/pack-spec.md` / `docs/pack-api.md` / `docs/pack-authoring.md`：manifest、网络 `tlsPolicy`、HTTP 行为与作者排障。
- `docs/pack.schema.json`：`pack.json` 编辑器 schema；`docs/fixtures/pack-schema/` 正反 fixture；
  `tools/pack-schema.test.mjs` 与 `tools/pack-check.test.mjs` 回归。
- 应用内帮助：`appHelp.md`（“MCP 服务与 Web 接口”连接步骤）与 `mcpHelp.md`（工具说明），也可经 MCP 资源 `legado://help/appHelp`、`legado://help/mcpHelp` 读取。

## 9. 未验证边界（如实声明）

- 本轮（W3-D 文档波次）**未运行 Gradle/JVM/设备/模拟器/联网/真实 MCP 调用**；工具输入/输出 schema 依据源码
  descriptor 与 handler 逐字段转录，本会话仅运行 `tools/pack-schema.test.mjs`、`tools/pack-check.test.mjs`
  等纯 Node 检查。
- 新 24 工具的 JVM/设备行为由批九各实现波次与脚本层门禁验证（见 `.zcode/batch9-w3a/W3-A实现报告.md`、
  `.zcode/batch9-w3npf/` 下各报告与 `.zcode/batch9-w3ld/` 交接）；本文不宣称设备已通过。
- W3-I（接线补齐）同步了本文 §3.1、§3.4、§3.8、§3.11、§4.6、§5.4、§6 与 §7.1：`nativeLoadMode` 已接真实
  `AppConfig` 属性、`pendingRestartPacks` 两态已接 manager 只读出口、`get_app_state.packs` 三计数已接同源真实值、
  `pack` 订阅实时事件 tap 已接线（详见 `.zcode/batch9-w3i/W3-I实现报告.md`）。该波实现员**未运行 Gradle**，
  只做了工作区缓存 Kotlin 编译器＋JUnitCore 的手工编译与定向自检（非门禁，结果以脚本层 Gradle 门禁为准）。
- 设备未验证项（如实保留）：真实 Android 设备/模拟器上的 `nativeLoadMode` 三态切档与设置页 UI 往返、
  `pendingRestartPacks` 在真实 native 包上的两态取值、`get_app_state.packs` 的设备侧读数、以及真实 SSE 链路下
  `pack` 订阅的实时推送（含 Ktor 传输、会话断开与空闲停服释放）均未在设备上实测，留待设备槽波次。
- 批九 24 新工具、G2 `pack_call`、O7 四数据写开关、SSE `app_events`、动态包工具、F2-02 全局 native 加载模式、F3-03 TLS 预设档位与 P6-04 评论长内容三预算自宿主 `3.26122313`（versionCode `38553`）起提供；更早的宿主不具备这些工具/行为（`tools/list` 不出现新工具，或按旧行为运行）。
