# mcp-control-demo（批九 MCP 调试控制面离线演示包）

纯离线 JS 扩展包（Rhino 沙箱，ES5）：为批九通用包命令调用 `pack_call`、`get_mcp_permissions`、
`mcpTools` 读/写别名、包内 mock TTS 朗读与设备测试提供确定性数据。**不声明 `network`**（缺省 `none`，
不会发出任何请求）、不读写包外文件、不使用 KV/日志/用户数据；所有命令无副作用、返回值仅纯 JSON。

- manifest：`pack.json`（ZIP 包格式，规范见 `docs/pack-spec.md`）
- 入口：`main.js`（`globalThis.__packExports`）
- 离线规则源：`source.json`（Legado 规则书源 JSON；只用 `source:true` 的 `source_echo`）
- 短 WAV 资产：`mock-tts.wav`（8kHz / 16-bit PCM / mono，0.2 秒，1600 采样，3244 字节；
  与 `tts_say` 返回的 `audioBase64` 字节完全一致）
- 成品 ZIP：`mcp-control-demo.zip`（根条目 `pack.json`、`main.js`、`mock-tts.wav`；导入用这个文件）
- androidTest assets 路径：`app/build.gradle` 已把 `sample-packs/` 挂为 androidTest assets 根，
  因此测试内用 `assets.open("mcp-control-demo/mcp-control-demo.zip")` 与
  `assets.open("mcp-control-demo/mock-tts.wav")` 读取；不要写成 `sample-packs/...` 前缀。

## 能力与组件

| 项 | 值 |
| --- | --- |
| `capabilities` | `SOURCE_COMMANDS`、`MCP_TOOLS`、`SELF_TEST`、`TTS` |
| `components` | `main`（`js`，`entry: main.js`） |
| `network` | 未声明（缺省 `none`；离线） |
| `mcpTools` | `mcpctl_read` → `alias_read`（`write:false`）；`mcpctl_write` → `alias_write`（`write:true`） |
| `ttsEngines` | `mock-wav` → `tts_say`（选择值 `pack:mcp-control-demo:mock-wav`） |

## 命令表

| 命令 | `source` | 入参（JSON） | 返回（确定性 JSON） | 用途 / 授权 |
| --- | --- | --- | --- | --- |
| `source_echo` | `true` | 任意 JSON（可为空/null） | `{packId, command:"source_echo", sourceExported:true, arg, argKind, keyword, page, summary, route}` | source-only；`java.engineCall` / `pack://` 可调（需 `SOURCE_COMMANDS`，本包已声明）；`pack_call` 需命令授权 |
| `internal_echo` | `false` | 任意 JSON（可为空/null） | `{packId, command:"internal_echo", sourceExported:false, internalOnly:true, arg, argKind, summary}` | 内部声明命令；书源入口拒绝（非 `source:true`）；只能经 `pack_call`（宿主命令授权）或宿主直调 |
| `alias_read` | 未声明(false) | 任意 JSON | `{packId, command:"alias_read", toolAlias:"mcpctl_read", declaredWrite:false, arg, summary, result:"read-alias-ok"}` | `mcpTools.mcpctl_read`（`write:false`）映射目标 |
| `alias_write` | 未声明(false) | 任意 JSON | `{packId, command:"alias_write", toolAlias:"mcpctl_write", declaredWrite:true, persisted:false, arg, summary, result:"write-alias-ack"}` | `mcpTools.mcpctl_write`（`write:true`）映射目标；声明为写效果但离线无副作用（不落盘） |
| `slow_bounded` | 未声明(false) | `{"durationMs":0..2000,"iterations":1..2000000}`（均可选） | `{packId, command:"slow_bounded", bounded:true, durationMs, iterationsLimit, iterationsDone, finish:"iterations"\|"elapsed", checksum}` | 有限退出慢命令；超时/取消/排队演示 |
| `tts_say` | 未声明(false) | `{"text":…,"speechRate":…}`（宿主传入；内容被忽略） | `{"audioBase64":"<mock-tts.wav 的 Base64>","format":"wav"}` | `ttsEngines.mock-wav` 合成命令 |
| `selfcheck` | 未声明(false) | 无 | `{packId, ok:true, commands:[…], aliases:[…], tts:{engine, command, format, bytes:3244, base64Length:4328}}` | 自检/冒烟；校验内嵌 base64 长度 |

参数与错误：`slow_bounded` 的 `durationMs` 必须为整数 `0..2000`（默认 1000），`iterations` 必须为整数
`1..2000000`（默认 2000000）；非整数或越界抛错（不静默截断）。其他命令对任意 JSON 入参都能返回
确定性结果，空参数（自检/空 `argJson`）按 `null` 处理。

## 别名、效果与 `get_mcp_permissions`

`get_mcp_permissions` 对包命令的报告规则（`McpPermissionTools.kt`）：只有被 `mcpTools` 中任一
`write:true` 工具映射的命令才是 `effect:"write"`，其余（包括仅读别名映射和完全未映射的命令）都是
`effect:"unknown"`（不按命令名推断只读）。因此本包预期为：

| 命令 | `effect` | `requiredToolGrants` | 访问路径 |
| --- | --- | --- | --- |
| `source_echo` | `unknown` | `[]` | `engineCall` / `pack://`（source 入口）；或 `pack_call` + 命令授权 |
| `internal_echo` | `unknown` | `[]` | 仅 `pack_call` + 命令授权（书源入口 PERMISSION_DENIED） |
| `alias_read` | `unknown` | `["mcpctl_read"]` | `pack_call` 需命令授权且原导入 grant 含读别名 `mcpctl_read` |
| `alias_write` | `write` | `["mcpctl_write"]` | `pack_call` 需命令授权且写别名动态授权 `mcpctl_write` 成立（如 `pack_set_write_tool` 打开） |
| `slow_bounded` | `unknown` | `[]` | `pack_call` + 命令授权 |
| `tts_say` | `unknown` | `[]` | 宿主 TTS 直调（`ttsEngines`）；或 `pack_call` + 命令授权 |
| `selfcheck` | `unknown` | `[]` | 自检 / `pack_call` + 命令授权 |

`pack_call` 对所有命令默认拒绝（`PERMISSION_DENIED`），需经强令牌管理入口
`set_mcp_tool_enabled {"scope":"pack_command","id":"mcp-control-demo","command":"<命令>","enabled":true}`
显式授权；`alias_write` 还需写别名动态授权（`pack_set_write_tool` / `PackToolPermissionStore`）成立。
`pack_call` 属 E 层：全局令牌保护关闭时即使携带 token 头也返回 `CONTROL_LAYER_LOCKED`。

## `slow_bounded` 语义（超时/取消）

- 双上限：`durationMs <= 2000` 与 `iterations <= 2000000`；每 1024 次迭代检查一次经过时间，
  满足任一上限即返回；**绝不会无限循环或永久占用 worker**。
- 宿主 `pack_call` 传入小 `timeoutMs`（如 200）时：manager 取消信号 + 中断 worker 线程，
  Rhino 指令观察者（每 1000 条指令 `frame.check()`）按调用 deadline/取消协作中止本次执行，
  `closeTimeoutMs` 内 job 停止 → 返回 `TIMEOUT`（`PackResult` 六键），worker 保持可用，
  下一次同包调用可继续成功（不会进入 `NEEDS_RESTART`）。
- 确定性快速成功样例：`{"durationMs":2000,"iterations":500}`（通常远小于 2 秒完成 500 次迭代，
  返回 `finish:"iterations"`、`iterationsDone:500`、`iterationsLimit:500`、`checksum:167134572`
  与 `bounded:true`；该 checksum 在 Node vm 与 Rhino 下同为 IEEE 754 整数取模，结果一致）。
- 超时样例：`{"durationMs":2000,"iterations":2000000}` 配合 `pack_call.timeoutMs` 200（先经
  `set_mcp_tool_enabled` 授权 `slow_bounded`）→ 预期 `TIMEOUT`（PackResult 六键），随后再调
  `source_echo` 等快命令应成功（worker 未被隔离）。
- 说明：纯 JS 包在 Rhino 下始终按指令观察者协作取消，**无法构造真正的“不协作”JS 命令**；
  `NEEDS_RESTART` 不协作隔离属 native/DEX 场景（本包刻意不含 DEX/native）。

## mock TTS 与短 WAV

- `ttsEngines[0]`：`{"name":"mock-wav","command":"tts_say",...}`，宿主朗读引擎选择值为
  `pack:mcp-control-demo:mock-wav`。`PackReadAloudService` 以 `PackCaller.Host` +
  `DirectCommand("tts_say")` 直调，入参 `{"text":"…","speechRate":<整数>}`。
- `tts_say` 忽略 `text/speechRate`，固定返回 `{"audioBase64":<mock-tts.wav 的 Base64>,"format":"wav"}`；
  `audioBase64` 解码后与 `sample-packs/mcp-control-demo/mock-tts.wav` 逐字节相同（3244 字节），
  受 1,048,576 字符 JSON 上限约束绰绰有余。不依赖系统发声、真实 TTS 平台或联网。
- WAV 格式：RIFF/WAVE、PCM（format=1）、单声道、8000 Hz、16-bit、1600 采样（0.2 秒）、
  440 Hz 正弦（整 88 周期，首尾为 0），SHA-256 见报告。确定性生成，非外部下载。
- 宿主 `parsePackTtsAudioPayload` 只读取 `audioBase64`/`file`/`format`，本命令只返回前两者所需的
  `audioBase64` 与 `format`；包被停用/卸载时宿主显式报错，不会静默回落系统 TTS。

## 离线规则源 `source.json`

`source.json` 是 Legado 规则书源 JSON（与 `sample-packs/demo-sources/demo.rule-source.json` 同形态）：

- `requiredPacks: ["mcp-control-demo"]`；
- `searchUrl`：`@js:` 生成 `pack://mcp-control-demo/source_echo?arg=<编码 JSON>`（含 `keyword/page/source:'rule'`），
  返回的 `route` 字段即同一 `pack://` 地址，`keyword/page/summary` 供 JSONPath 取值；
- `ruleSearch` / `ruleBookInfo` / `ruleToc` 用 JSONPath 读取 `source_echo` 的返回（`$.keyword`、`$.packId`、
  `$.summary`、`$.command`、`$.route`）；
- `ruleContent.content` 用 `<js>` 调 `java.engineCall('mcp-control-demo','source_echo', …)` 加工正文。
- 使用前提：扩展包管理导入并启用 `mcp-control-demo.zip`；规则书源的 `pack://` 路由还需打开
  **设置 → 其它设置 → 「pack:// 路由」**（默认关闭）。只调用 `source:true` 的 `source_echo`，
  不调用 `internal_echo` 或别名命令（书源入口对这些命令会 PERMISSION_DENIED）。

## 自检

`pack.json` 声明 6 个自检（全部为静态 JS 命令，参数为空）：`source-echo-default`、
`internal-echo-default`、`alias-read-default`、`alias-write-default`、`tts-say-default`、
`selfcheck-default`。本地可用：

```bash
node tools/pack-check.mjs sample-packs/mcp-control-demo/mcp-control-demo.zip
```

导入/启用只登记 manifest 元数据；首次调用（自检、`pack_call`、朗读、书源调用）才加载 `main.js`。

## 导入方式

1. 设置 → 其它设置 → 扩展包管理 → 右上角菜单「本地导入」，选择 `mcp-control-demo.zip`；
   确认对话框核对包标识 `mcp-control-demo`、能力（SOURCE_COMMANDS/MCP_TOOLS/SELF_TEST/TTS）、
   无网络、无 DEX/native、`ttsEngines` 与 `mcpTools` 声明。
2. 启用后可在菜单「运行自检」看到 6 个 PASS。
3. 设备测试 / MCP 演示：`pack_import_prepare`（`kind:"bytes"`，Base64 读自
   `assets.open("mcp-control-demo/mcp-control-demo.zip")`）→ `pack_import_commit`（确认
   `toolPermissions: {"mcpctl_read": true}` 如需读别名且不授予 `mcpctl_write`），或用 `tools/mcp-debug-demo.mjs`。
4. 朗读演示：将朗读引擎设为 `pack:mcp-control-demo:mock-wav`，对本地离线书触发朗读，
   `get_read_aloud_state` / `control_read_aloud` 观察状态。

## 构建（确定性 ZIP）

`mcp-control-demo.zip` 由固定条目顺序（`pack.json`、`main.js`、`mock-tts.wav`）、固定 DOS 时间
（`2026-12-05 00:00:00`，date=0x5D85 / time=0x0000）与 `deflateRawSync(level 9)` 生成；不依赖本机
文件 mtime、不下载工具。复现/校验可用 `node tools/pack-check.mjs` 与 `unzip -l`。JSON 文件均为严格
JSON（无注释/尾逗号/重复键）。

## 安全边界

JS 组件运行在宿主 Rhino 沙箱中（ClassShutter 全拒、无 Java 对象/文件/网络原语调用），不是 DEX/native
进程内可信代码；本包只返回纯 JSON，不访问网络、不写 KV/日志/文件、不触碰真实用户数据。
