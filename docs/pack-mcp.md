# 扩展包 MCP 协议（pack-mcp）

本文描述扩展包在宿主 MCP 服务上的对外协议。依据源码：

- 宿主管理工具：`app/src/main/java/io/legado/app/web/mcp/McpPackTools.kt`
- 包工具投影：`app/src/main/java/io/legado/app/web/mcp/PackMcpBridge.kt`
- 响应封套：`app/src/main/java/io/legado/app/web/mcp/PackMcpJson.kt`、`app/src/main/java/io/legado/app/help/pack/PackJson.kt`
- 保留名：`app/src/main/java/io/legado/app/help/pack/HostMcpToolNames.kt`
- 自检报告：`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportStore.kt`、`modules/pack/src/main/java/io/legado/pack/api/PackResults.kt`、`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportProjector.kt`、`app/src/main/java/io/legado/app/help/pack/PackLogExport.kt`（契约断言：`app/src/test/java/io/legado/app/web/mcp/PackSelfTestJsonContractTest.kt`）

## 1. 端点与鉴权

- MCP 默认端口 **1236**、路径 `/mcp`、令牌头 `X-Legado-Token`（`AppConfig.kt:572` mcpPort 缺省 1236、`McpService.kt:226`、`McpAccess.kt:8` `TOKEN_HEADER`；路径 `/mcp` 依据工作区 AGENTS.md）。
- 所有工具（宿主管理工具与包工具）一律要求令牌；**包工具不豁免**（`McpPackTools.kt:27` 注释明确）。
- `docs` 中的 1234 端口为历史示例，不是本 fork 默认值。

## 2. 响应封套

每个工具结果同时以文本与 `structuredContent` 携带同一对象（`PackMcpJson.fromPayload`）：

```json
{ "code": "OK", "data": { ... }, "message": null, "isError": false }
```

- 成功：`code = "OK"`、`isError = false`（`PackJson.kt:41`）。
- 失败：`code` 为 `PackErrorCode` wire 值（如 `PACK_NOT_FOUND`、`INVALID_REQUEST`）或 `REPORT_NOT_FOUND`，`isError = true`；诊断失败时 `data` 为完整 `PackDiagnostic` 对象（code/message/path/details）。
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

## 4. 自检报告结构（MCP data / 磁盘 JSON / logs.zip 投影）

自检报告有三层投影，字段不同，不能互相冒充：

| 层 | 产生位置 | 读者 |
| --- | --- | --- |
| MCP `data` | `PackJson.report`（`app/src/main/java/io/legado/app/help/pack/PackJson.kt:172`），由 `McpPackTools.selftestResult`／`reportResult` 包进 `PackMcpJson` 封套（`McpPackTools.kt:221`、`:227`） | `pack_selftest`、`pack_selftest_report` 的 `structuredContent.data` |
| 磁盘 codec | `SelfTestCodec.encode`／`decode`（`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportStore.kt:29`） | `<packs>/<packId>/self-tests/<runId>.json` 与 `latest` 指针（`PackStorageLayout.kt:55`） |
| logs.zip 投影 | `SelfTestReportProjector.project`（`modules/pack/src/main/java/io/legado/pack/diagnostics/SelfTestReportProjector.kt:42`） | `logs.zip` 内 `pack-reports/<packId>/<runId>.json`（`PackLogExport.kt:181`） |

**MCP `data` 不是磁盘文件原样读取。** `pack_selftest` 执行自检后投影；`pack_selftest_report` 只读取既有报告（`McpPackTools.kt:227`，`runId` 省略取最新，不执行自检）。内部数据类为 `SelfTestReport`／`SelfTestCaseResult`／`PackMetrics`（`modules/pack/src/main/java/io/legado/pack/api/PackResults.kt:146`、`:129`、`:88`）。

### 4.1 顶层字段对照

| 含义 | MCP `data` | 磁盘 codec | logs.zip 投影 | 类型与语义 |
| --- | --- | --- | --- | --- |
| 运行标识 | `runId` | `runId` | `runId` | string；`[A-Za-z0-9_-]{1,64}`（`PackRoutes.kt:13`、`:25`）；实际生成形如 16 位时间戳 hex + `-` + 16 位随机 hex（`DefaultPackManager.kt:2711`） |
| 包引用 | `pack` | `packRef` | `ref` | object：`id`(string)、`revision`(64 位小写 hex)、`epoch`(integer≥0)；三者子字段同形，仅键名不同 |
| 开始时间 | `startedAtEpochMs` | `startedAtEpochMs` | `startedAt` | integer，Unix 毫秒 |
| 结束时间 | `finishedAtEpochMs` | `finishedAtEpochMs` | `finishedAt` | integer，Unix 毫秒；`finished ≥ started`（`PackResults.kt:160`） |
| 总判定 | `passed` | 不序列化（派生） | `status`：`"passed"`／`"failed"` | MCP boolean；投影是 string，不是同名字段 |
| 指标 | `metrics` | `metrics` | `metrics` | object，六字段见 4.2 |
| 用例 | `cases` | `cases` | `cases` | array，元素见 4.3 |
| 诊断 | `diagnostics` | `diagnostics` | `diagnostics` | array，元素见 4.4 |
| 红牌 | `redCards` | 不序列化（派生） | 无 | array<diagnostic>，`diagnostics` 中 `severity=RED_CARD` 的子集 |
| 失败用例名 | `failedCases` | 不序列化（派生） | 无 | array<string>；非 PASS 且非 SKIP 的 case 名 |
| 导出摘要 | 无 | 无 | `summary` | object，固定 `{"kind":"self_test"}` |

派生值由 `SelfTestReport` 计算（`PackResults.kt:165`、`:170`、`:173`）：

- `passed = cases 非空 && 所有 case 状态为 PASS && 没有红牌`。**含 SKIP 的报告一定 `passed=false`**，即使没有 FAIL/ERROR/TIMEOUT。
- `redCards = diagnostics.filter { severity == RED_CARD }`；severity 由 `PackErrorCode` 决定（`PackErrors.kt:18`、`:60`），客户端不能自行降级或猜码。
- `failedCases = cases.filter { status != PASS && status != SKIP }`；SKIP 不出现在该数组，但仍使 `passed=false`。

### 4.2 metrics 六字段

| 字段 | 三层是否同名 | 类型 | 语义 |
| --- | --- | --- | --- |
| `elapsedMs` | 是 | integer≥0 | 自检前后 metrics 差量的耗时，不等同墙钟 `finished-start`（`PackMetricsTracker.kt:45`） |
| `workerCpuMs` | 是 | integer≥0 或 `null` | 无法计量时必须是 `null`，不得伪填 0；当前 `PackMetricsTracker.delta` 恒为 `null`（`PackMetricsTracker.kt:47`） |
| `networkBytesIn` | 是 | integer≥0 | 框架网络原语计量，不是进程全流量 |
| `networkBytesOut` | 是 | integer≥0 | 同上 |
| `logBytes` | 是 | integer≥0 | 框架日志计量 |
| `notes` | 是 | array<string>，可为空 | 说明 trusted DEX/native 可绕过原语，指标不代表完整审计（`PackResults.kt:83`、`DefaultPackManager.kt:2720`）。空数组合法 |

logs.zip 投影在超限时会省略 notes **内容**为空数组（键仍在），见 4.6。

### 4.3 cases 五字段

| 含义 | MCP `data.cases[]` | 磁盘 `cases[]` | logs.zip `cases[]` |
| --- | --- | --- | --- |
| 名称 | `name` | `name` | `name`（自由文本，经安全处理） |
| 状态 | `status` | `status` | `status` |
| 消息 | `message`：string 或 `null` | 同左 | 同左（自由文本，经安全处理） |
| 输出数据 | `data`：任意 JSON 值或 `null` | `dataJson`：**JSON 文本 string 或 `null`，不是嵌套对象** | `dataJson`：同磁盘，经安全处理 |
| 耗时 | `elapsedMs`：integer≥0 | 同左 | 同左 |

- `status` 精确枚举 `PASS/FAIL/ERROR/TIMEOUT/SKIP`（`PackResults.kt:121`）；磁盘 decode 遇未知状态报 `MANIFEST_INVALID`（`SelfTestReportStore.kt:116`）。
- MCP 的 `data` 由磁盘 `dataJson` 解析而来（`PackJson.kt:58`、`:184`）：合法 JSON 转为对应值；空白/null 转为 `null`；非法 JSON 保留为原文字符串，封套仍合法。
- `dataJson` 来自自检命令结果 JSON，沿命令结果上限 `MAX_JSON_CHARS = 1,048,576`（`DefaultPackManager.kt:1780`、`PackJsProtocol.kt:33`）；报告 codec 不再二次裁剪。

### 4.4 diagnostics 差异

| 字段 | MCP `diagnostics[]`／`redCards[]` | 磁盘 `diagnostics[]` | logs.zip `diagnostics[]` |
| --- | --- | --- | --- |
| `code` | string（wire） | string（wire）；decode 校验必须是已知 `PackErrorCode`（`SelfTestReportStore.kt:157`） | string（wire） |
| `message` | string | string | string（经安全处理） |
| `path` | string 或 `null`（键始终存在） | 仅非 null 时写出；null 时**省略该键**（`SelfTestReportStore.kt:148`） | string 或 `null`（键始终存在） |
| `severity` | `INFO`／`WARNING`／`RED_CARD`，由 code 派生（`PackErrors.kt:18`） | 不写；decode 由 code 重建 | 不写 |
| `redCard` | boolean，等于 `severity == RED_CARD` | 不写 | 不写 |
| `details` | object<string,string> | object<string,string>，空为 `{}` | object<string,string>，敏感键/值经安全处理 |

MCP 的 `redCards` 是 `diagnostics` 的过滤副本，不是第二份独立数据。磁盘把 severity/redCard 视为派生值，不落盘；客户端由 wire code 映射 severity 时必须与 `PackErrorCode` 一致。

### 4.5 持久化语义

- 路径：`<packs>/<packId>/self-tests/<runId>.json`，另加 `latest` 指针文件（`PackStorageLayout.kt:55`、`SelfTestReportStore.kt:281`）。
- 保存：先原子写 `<runId>.json`，再原子写 `latest`（`SelfTestReportStore.kt:189`、`:190`）。两步**各自**通过 `tmp + fsync + rename` 原子替换（`AtomicFiles.kt:27`），但不宣称两步是一个事务：进程在两次写之间退出时可能只有报告文件、没有指针，读取会走文件名降序回退。
- 保留：每次保存后按 `lastModified` 从旧到新清理，**每包最多 20 份**报告（当前写入的一份保留），`latest` 不计入（`SelfTestReportStore.kt:268`、`:282`）。
- 读取：`runId` 给出时只读该文件；缺省时先读 `latest`（指针读取上限 128 字节），指针无效或报告损坏时按文件名降序找首份可解码报告，**不保证**按 `finishedAt` 全局最大（`SelfTestReportStore.kt:204`、`:221`）。
- 读上限：单文件 **16 MiB bytes**（`MAX_REPORT_BYTES`，`SelfTestReportStore.kt:283`），JSON 解析另限 **16 Mi 字符**（`MAX_REPORT_CHARS`，`:31`）。超限、损坏或文件名与 runId 不符时读取失败：`onStorageFailure` 收到 `IO_FAILED` 诊断，`load` 返回 `null`（`:247`）。**这是读取上限，不是截断**：encode 没有等量裁剪逻辑，超长报告无法被读取，而不是被部分解析。
- 管理器边界：`DefaultPackManager` 只在包引用仍是当前代次时保存；包已换代/移除时报告追加 `CANCELLED` 诊断且不落盘；保存失败追加 `IO_FAILED` 诊断（`DefaultPackManager.kt:2177`）。因此 `pack_selftest` 返回的报告**不保证**已持久化。
- `pack_selftest_report` 的 `runId` 缺省只读既有最新报告，不运行自检（`McpPackTools.kt:227`）；runId 格式非法返回 `INVALID_REQUEST`，查不到返回 `REPORT_NOT_FOUND`（`McpPackTools.kt:231`、`:238`）。

### 4.6 logs.zip 安全投影与裁剪

logs.zip 的扩展分支每包只导出**一份**既有报告：优先管理器返回的 latest 指针报告，否则取 `finishedAt` 最大者（同值按 `runId` 稳定排序）（`SelfTestReportProjector.kt:32`）。该投影的既有断言在 `modules/pack/src/test/java/io/legado/pack/diagnostics/PackSupportSnapshotTest.kt`。

- 单包上限 **128 KiB**（`MAX_PROJECTED_BYTES`，`SelfTestReportProjector.kt:22`；`PackLogExport.kt:45`）；写入 `pack-reports/<packId>/<runId>.json`（`PackLogExport.kt:181`）。
- 分级省略（`SelfTestReportProjector.kt:42`）：先尝试完整投影（cases + diagnostics + notes）；超过 128 KiB 时省略 cases/diagnostics 明细（两键保留为空数组），保留头部与 metrics/notes；仍超限时再把 notes 内容省略为空数组。头部（runId、ref、status、startedAt、finishedAt、metrics、summary.kind）始终保留。
- 自由文本走既有安全处理：4 KiB 字段上限、敏感键省略、URL/PEM 处理、嵌套 JSON 有界展开（`PackDiagnosticsRedaction.kt:30`；`SelfTestReportProjector.kt:86`、`:118`、`:155`）。
- 若省略后仍超过 128 KiB，`PackLogExport` **跳过该报告**并在 `export-summary.txt` 写 `pack-report-skipped:<packId>:over-budget` 告警，不输出半截 JSON（`PackLogExport.kt:189`）。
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

- 包 manifest 的 `mcpTools` 由 bridge 投影到**全局共享**的一个 MCP Server，注册名就是 manifest 里的**裸工具名**（如 `demo_add`），不加前缀（`PackMcpBridge.kt:150` `desired[spec.name]`、`installLocked` `Tool(name = name…)`）。
- **保留名**（大小写不敏感）不得使用，manifest 校验即报 `TOOL_CONFLICT`（`HostMcpToolNames.RESERVED`）：
  - BUILTIN：`save_source`、`debug_source`、`list_sources`、`get_source`、`delete_sources`、`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、`clear_cookies`、`eval_js`、`check_source`、`get_bookshelf`、`get_reading_progress`、`search_books`、`get_book_content`
  - PACK_MANAGEMENT：上表 8 个 `pack_*` 工具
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

## 8. 未实现 / 未验证

- 本轮**未运行** MCP 服务器或任何 tools/list / tools/call 实测；第 6 节示例中 tools/list 条目为按 `PackMcpBridge.installLocked` 的构造逻辑推导的形态（描述文案会被 bridge 附加包名后缀），封套结构直接来自 `PackJson`/`PackMcpJson` 源码。
- 第 4 节的自检报告字段与示例已用 JVM 定向测试 `./gradlew :app:testAppDebugUnitTest --tests 'io.legado.app.web.mcp.*'`（`PackSelfTestJsonContractTest`）对真实 `SelfTestReportStore` codec 与 `PackJson.report` 投影做 key 集合/派生字段/null/severity 断言；示例 JSON 由该测试输出生成（证据见 `.zcode/batch7-selftest-schema/`）。仍**未**通过真实 MCP 服务器调用或设备自检验证同一形状。
- 依赖 app 与 `modules:pack` 的编译接线（`settings.gradle:70`、`app/build.gradle:307` 已 grep 核实存在），MCP 依赖的 Kotlin SDK 链路未实机验证。
- `PackMcpSchema.toToolSchema` 对受限子集到 MCP SDK `ToolSchema` 的转换细节（`app/src/main/java/io/legado/app/help/pack/PackMcpSchema.kt`）本轮未逐行复核。
