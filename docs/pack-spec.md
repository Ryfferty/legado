# 扩展包规范（pack-spec）

本文描述 Legado fork 扩展包的**包格式与 manifest 规范**。所有内容以 `modules/pack` 当前源码为准：

- manifest 模型与校验：`modules/pack/src/main/java/io/legado/pack/api/PackManifest.kt`
- 严格解析器：`modules/pack/src/main/java/io/legado/pack/manifest/PackManifestParser.kt`
- 标识/版本/网络：`api/PackIds.kt`、`api/PackVersion.kt`、`api/NetworkPolicy.kt`
- 存储布局：`api/PackStorageLayout.kt`

规范状态：**manifest 解析与校验逻辑已在源码中实现并有单元测试文件**（`modules/pack/src/test/...`）；2026-11-29 工作流统一门禁已执行并通过（debug 变体，见文末 §17）。

配套资料：从零写包的全流程教程见 `docs/pack-authoring.md`；可导入示例见 `sample-packs/`（其中
`demo-source-tools/` + `demo-sources/` 演示 `java.engineCall`、`pack://`、`requiredPacks` 与评论协议字段）。

## 1. 包格式

两种可导入格式（`PackArchiveSpec`，`api/PackManifest.kt`）：

| 格式 | 载体 | manifest 位置 | 说明 |
| --- | --- | --- | --- |
| ZIP 包 | `.zip` 文件 | 根目录条目名必须为 `pack.json` | 可声明 JS / DEX / native 任意组合 |
| 单文件 JS 包 | 一个 JS 文本文件 | `// ==Pack==` … `// ==/Pack==` 头 | 只能是 JS；导入器把头之后的正文存为固定入口 `main.js`，不能声明 DEX/native |

限制：manifest 最大 1,048,576 字符（`MAX_MANIFEST_CHARS`）；单文件头最多 512 行、每行最多 4096 字符。

## 2. pack.json 字段

顶层字段（**未知字段一律拒绝**，`PackManifestParser.kt` `checkAllowed`）：

| 字段 | 类型 | 必填 | 约束 |
| --- | --- | --- | --- |
| `schemaVersion` | 整数 | 是 | 必须为 `1`；高于宿主支持值报 `MANIFEST_SCHEMA_UNSUPPORTED` |
| `id` | 字符串 | 是 | 2–64 字符，`[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*`，不得为 Windows 保留名（con/prn/aux/nul/com1-9/lpt1-9）（`PackId.parse`，`api/PackIds.kt`） |
| `name` | 字符串 | 是 | 非空，≤128 |
| `version` | 字符串 | 是 | ≤64，`[0-9A-Za-z][0-9A-Za-z._+-]{0,63}` |
| `versionCode` | 整数 | 是 | ≥1，单调递增用于覆盖升级 |
| `packLib` | 字符串 | 是 | 版本门，见 §3 |
| `description` | 字符串 | 否 | ≤1024，可空 |
| `author` | 字符串 | 否 | ≤128，可空 |
| `capabilities` | 字符串数组 | 否 | 见 §4；重复项报错 |
| `network` | 对象 | 否 | 缺省即 `none`，见 §5 |
| `components` | 数组 | 是 | 非空，见 §6 |
| `commands` | 数组 | 是 | 非空，见 §7 |
| `mcpTools` | 数组 | 否 | 需能力 `MCP_TOOLS`，见 §8 |
| `apiRoutes` | 数组 | 否 | 需能力 `API_ROUTES`，见 §9 |
| `selfTests` | 数组 | 否 | 需能力 `SELF_TEST`，见 §10 |
| `ttsEngines` | 数组 | 否 | 需能力 `TTS`，见 §11 |
| `ui` | 对象 | 否 | 需能力 `UI`，见 §12 |
| `hooks` | 数组 | 否 | 需能力 `CONTENT_HOOK`，见 §13 |
| `tasks` | 数组 | 否 | 需能力 `SCHEDULER`，见 §13.1 |
| `deviceProfile` | 对象 | 否 | 无需能力，闭合字段集，见 §13.2 |

JSON 语法为**严格模式**（`manifest/StrictJsonParser.kt`）：重复字段、非约定类型、浮点数当整数、未知字段都是红牌错误 `MANIFEST_INVALID`。解析是纯函数：不执行 JS、不读 ZIP、不加载类、不碰文件系统。

**manifest 没有代理位**：`proxy`、`proxyMode`、`proxyUrl` 等都不是合法字段，出现即按未知字段报 `MANIFEST_INVALID`。包不能声明、选择、覆盖或探测代理；代理由宿主书源在运行时按该源请求头规则中的 `proxy` 键选择，只作用于 `java.engineCall`/`pack://` 这类书源入口，包 JS 无法指定（语义与错误码见 `docs/pack-api.md` §3.1）。`network` 仍只约束目标 host 与域名白名单，代理不会绕过逐跳校验。

## 3. packLib 版本门

框架当前版本：`PackLibVersion.CURRENT = 1.0.0`（`api/PackVersion.kt`）。

`packLib` 语法（`VersionRange`）：`*` 接受一切；否则为一个或多个空格分隔的比较子 `>=1.0.0`、`>1.0.0`、`<=2.0.0`、`<2.0.0`、`=1.2.3`（全部 AND）。不支持 `^`、`~`、`||`。版本号必须是 `major.minor.patch` 三段十进制。不满足时导入报 `PACKLIB_INCOMPATIBLE`。

推荐写法：`">=1.0.0 <2.0.0"`。

## 4. capabilities

可选值（`PackCapability`，精确大写）：`KV`、`HTTP`、`CRYPTO`、`LOG`、`MCP_TOOLS`、`API_ROUTES`、`SOURCE_COMMANDS`、`SELF_TEST`、`TTS`、`UI`、`CONTENT_HOOK`、`SCHEDULER`。

能力只是**声明**：不声明对应能力却使用对应功能（mcpTools/apiRoutes/selfTests/ttsEngines/ui/hooks/tasks/source 导出命令）在 manifest 校验阶段即被拒绝。能力与运行时配额由宿主执行层落实。

书源侧 `pack://` URL 路由（见 `docs/pack-api.md` §10）同样只调用声明了 `SOURCE_COMMANDS` 且 `source:true` 的命令，不新增能力值、不新增 manifest 字段。

## 5. network

`network` 对象字段：`mode`（必填）、`patterns`、`reason`、可选 `tlsPolicy`。

| mode | 字段 | 语义 |
| --- | --- | --- |
| `none` | 无 `patterns`/`reason`（出现即报错）；可带 `tlsPolicy`（允许声明但无效果） | 一切网络禁用（缺省行为） |
| `patterns` | `patterns`: 非空字符串数组；可带 `tlsPolicy`；`reason` 不允许 | 域名白名单 |
| `open` | 可选 `reason` ≤512；可带 `tlsPolicy` | 任意主机；导入 UI 必须显式确认，manifest 解析会附带 `NETWORK_OPEN_REQUIRES_CONSENT` 警告 |

**TLS 预设档位（F3-03，可选 `tlsPolicy`）**：

| 值 | ConnectionSpecs（精确） | 语义 |
| --- | --- | --- |
| 缺失（不设档位） | OkHttp 默认 `[MODERN_TLS, CLEARTEXT]` | 现行为零变化 |
| `modern` | `[MODERN_TLS, CLEARTEXT]` | 与本地 OkHttp 默认逐项一致；初始明确 HTTP 保留 |
| `compatible` | `[COMPATIBLE_TLS, MODERN_TLS, CLEARTEXT]` | 兼容旧服务器 TLS 版本；明文仍允许 |
| `restricted` | `[RESTRICTED_TLS]` | 仅强 TLS；包内明文 HTTP 在连接层被拒（显式收紧，loopback/局域网明文同样不可用） |

- `tlsPolicy` 值严格小写、**大小写敏感**，仅允许 `modern` | `compatible` | `restricted`；缺失＝不设档位；大写变体、未知值与非字符串在解析阶段以 `MANIFEST_INVALID`（path `$.network.tlsPolicy`）拒绝；JSON 重复键由严格解析器拒绝。
- 与 `none`/`patterns`/`open` 任意模式均可共现；`mode=none` + `tlsPolicy` **允许声明但无效果**（none 不建网络客户端）。
- 不进入权限哈希（`PackPermissionSet.digest()` 不变），不新增版本门；不开放任意 cipher、自定义 ConnectionSpec 或证书校验绕过。
- 可抄例（JSON manifest，mode 取既有字面值 `patterns`）：

```json
"network": { "mode": "patterns", "patterns": ["example.com"], "tlsPolicy": "modern" }
```

- `restricted` 档下包内明文 HTTP 失败投影为 `IO_FAILED`、诊断 `path=http` 与 `http.failed` 事件（Direct/代理同规则，命名罐派生客户端继承基础规格），详见 `docs/pack-api.md` §3；文档明示该档属显式收紧。

域名模式（`NetworkPolicy.kt`）：精确主机名匹配一个 host；`*.example.com` 仅匹配子域（不匹配 `example.com` 本身）；通配符后必须至少两个标签（拒绝 `*.com`）；不接受端口、scheme、路径与 IPv6 字面量。**重定向逐跳重新校验，且拒绝 HTTPS→HTTP 降级**（`PERMISSION_DENIED` / 诊断 `path=http.redirect`，逐跳判定、无环回或局域网例外，详见 `docs/pack-api.md` §3）。

`network` 只描述包自己能发起的目标访问；代理不是包能力，也没有任何 manifest 配置位（见 §2「manifest 没有代理位」）。宿主为书源调用选择的代理只是传输端点，目标 host 仍须通过本节的 `network` 策略。

## 6. components

每个组件字段按 `type` 区分（未知字段拒绝）：

**JS**（`type: "js"`）：`id`、`type`、`entry`（相对路径，指向包内 JS 文件）。

**DEX**（`type: "dex"`）：`id`、`type`、`path`（相对路径，指向包内 `.dex` 文件）、`class`（入口类全名，≤512，二进制类名格式）。

**native**（`type: "native"`）：`id`、`type`、`path`（相对路径，指向 `.so`）、`abi`（`armeabi-v7a` | `arm64-v8a` | `x86` | `x86_64`）、可选 `mode`（`file` | `memfd`，memfd 仅 API 30+，请求于低版本宿主是显式 `NATIVE_PLATFORM` 失败，绝不静默回退 file）、可选 `abiVersion`（整数 ≥1，缺省 1；当前唯一 ABI 版本为 **1**）。

组件 `id`：`[a-z][a-z0-9_-]{0,63}`，不得以 `_`/`-` 结尾，包内唯一。相对路径（`RelativePath`）：`/` 分隔，每段 `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`、不以 `.` 或空格结尾，总长 ≤512，拒绝绝对路径、反斜杠、空段、`.`/`..`、盘符与控制字符。

声明组件 ≠ 可执行：宿主 runtime provider 报告可用性并在**首次调用时懒加载**。

## 7. commands

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `name` | 是 | `[a-z][a-z0-9_-]{0,63}`，不以 `_`/`-` 结尾，包内唯一 |
| `component` | 是 | 必须引用已声明的组件 id |
| `description` | 否 | ≤512 |
| `source` | 否 | 布尔，默认 false；true 表示普通书源 JS 可经窄桥调用，需能力 `SOURCE_COMMANDS` |

命令与具体运行时的入口映射：JS → `__packExports[command]`；DEX → `PackEntry.invoke(command,…)`；native → `invoke(handle,command,…)`。见 `docs/pack-api.md`。

书源侧可用书源 JSON 的可选字段 `requiredPacks`（包 id 字符串数组）声明依赖：导入时只提示缺失/禁用、不阻断导入；运行时 `java.engineCall` 报 `PACK_NOT_FOUND` 会附带安装指引（见 `docs/pack-api.md` §9）。配套示例：`sample-packs/demo-sources/` 的 JS 书源与规则书源都声明了该字段。

书源侧还可将抓取 URL 直接写成 `pack://<包id>/<命令>?arg=<URL编码的JSON>`（宿主总开关默认关闭），复用命令的 `source:true` 导出声明与 `SOURCE_COMMANDS` 能力，不新增 manifest 字段；调用准入与 `java.engineCall` 完全一致（见 `docs/pack-api.md` §10）。

## 8. mcpTools

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `name` | 是 | `[A-Za-z0-9][A-Za-z0-9_-]{0,63}`，不以 `_`/`-` 结尾，包内唯一 |
| `command` | 是 | 必须引用已声明命令 |
| `description` | 否 | ≤1024 |
| `inputSchema` | 否 | JSON Schema 受限子集（`api/PackToolSchema.kt` 校验），缺省空 object schema |
| `write` | 否 | 布尔，默认 false；写工具宿主默认拒绝执行，须显式授权 |

工具名在宿主 MCP Server 上以**裸名**注册，不得与宿主保留名冲突（`TOOL_CONFLICT`，见 `docs/pack-mcp.md`）。

## 9. apiRoutes

声明式 Web 路由，路径为 `/packs/<packId>/api/<name>`（`RouteSpec`，`api/PackManifest.kt`）。

字段：`name`（同命令名格式）、`method`（`GET` | `POST`）、`command`（引用命令）、`write`（布尔；`write:true` 必须 `POST`）。

## 10. selfTests

字段：`name`、`command`（引用命令）、可选 `timeoutMs`（1–60000）。自检只在显式 `selfTest` 调用时执行；报告绑定 runId 可单独查询。

## 11. ttsEngines（朗读引擎）

字段（`TtsEngineSpec`，`api/PackManifest.kt`）：

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `name` | 是 | `[a-z][a-z0-9_-]{0,63}`，不以 `_`/`-` 结尾，包内唯一 |
| `command` | 是 | 必须引用已声明命令；宿主以 `PackCaller.Host` + `DirectCommand` 直调，不需要 `source:true` |
| `description` | 否 | ≤512 |

要点：

- 声明 `ttsEngines` 必须同时声明能力 `TTS`，否则 manifest 校验即红牌。
- 声明只是登记元数据：导入/启用/选择引擎都不执行包代码；首次朗读合成才加载组件。
- 宿主把已启用且声明了 `ttsEngines` 的包列进朗读引擎选择列表，选择值为 `pack:<packId>:<engineName>`（pack id 与引擎名都不含冒号）。
- 每次合成调用带 `{"text": "...", "speechRate": <整数>}`，单次超时按框架硬上限 30s 申请；命令必须返回 `{"audioBase64": "..."}` 或 `{"file": "<包内 data/ 相对路径>"}`，可选 `format`（默认 `mp3`）。`audioBase64` 受 1,048,576 字符 JSON 上限约束（约 786 KiB 音频），长段请自行切分；`file` 仅 DEX/native 等能写 `data/` 的运行时可用，路径越界即红牌。
- 包被停用、卸载、引擎被移除或合成失败时，宿主显式报错并暂停朗读，**绝不静默回落系统 TTS**。
- 完整命令契约见 `docs/pack-api.md` §6。
- 样例现状：`sample-packs/` 目前**没有** TTS 示例包（未提供 `hello-tts`）；本段只是已落码的 manifest 契约，
  不代表仓库自带可直接出声的引擎实现。

## 12. ui（声明式 UI 挂载）

`ui` 对象最多四个可选数组（`PackUi`，`api/PackManifest.kt`）；未知字段拒绝。声明 `ui`（任一数组非空）必须同时声明能力 `UI`。

```json
"ui": {
  "buttons": [ {"id": "...", "title": "...", "command": "..."} ],
  "icons":   [ {"id": "...", "path": "icons/main.png"} ],
  "bars":    [ {"id": "...", "title": "...", "command": "..."} ],
  "pages":   [ {"id": "...", "title": "...", "command": "..."} 或 {"id": "...", "title": "...", "path": "page/help.html"} ]
}
```

| 数组 | 字段 | 约束 |
| --- | --- | --- |
| `buttons` | `id`、`title`、`command` | 自定义按钮（如阅读菜单）；点击时执行 `command` |
| `icons` | `id`、`path` | 包内静态图标（渲染用，从不执行） |
| `bars` | `id`、`title`、`command` | 发现页栏；`command` 返回该栏条目 |
| `pages` | `id`、`title`、`command` 或 `path` | 宿主页面；`command` 为自描述表单页（宿主渲染），`path` 为包内 HTML（宿主 WebView 打开）。**二者必须且只能声明其一** |

通用约束（`PackUiSpec`）：

- 每类数组**各 ≤16 项**（`MAX_PER_KIND`）。
- `ui` 段内自由文本（`title`）≤256 且非空；`id` 与 `command` 沿用既有更严格式：`id` 为 `[a-z][a-z0-9_-]{0,63}`（不以 `_`/`-` 结尾），`command` 为命令名格式。
- `id` 在**整个 `ui` 段内跨类唯一**（含 icons/pages）。
- `command` 必须引用已声明命令；页面 `path`、图标 `path` 为包内相对路径（`RelativePath` 规则同 §6）。
- 图标格式：扩展名必须为 `png`/`webp`/`jpg`；导入时校验文件存在、不越出包目录、单文件 ≤512 KB（`PackArchiveSpec.MAX_ICON_FILE_BYTES`）。**像素尺寸不在导入时校验**（manifest 解析是纯函数、JVM 导入路径无图像解码器），由渲染层显示前校验：任一边 ≤512 px（`PackUiMounts.MAX_ICON_DIMENSION_PX`，边界解码判定），超限/缺失/不可解码都以红牌文本拒绝，不渲染也不静默缩放。当前渲染面为扩展包管理列表行（`PackManageAdapter`，声明了 `ui.icons` 的包展示第一个图标）。
- 页面 `path` 文件在导入时校验存在与包内包含性；不限制扩展名，宿主以 WebView 打开并自行做脚本/文件访问/网络隔离。**页面网络按包 `network` 声明分档**（三档与包运行时网络原语共用 `NetworkPolicy`，但页面只获得「声明域上的 connect 类」这一项能力）：`none`（缺省）由 `blockNetworkLoads`（网络层，WebSocket 仅经该开关的 `WillInterceptWebSocket` 路径拒绝）加 `connect-src 'none'` CSP 双层禁网；`patterns` 必须放行网络层（否则白名单 WS 也建不了连），WS 由宿主 CSP `connect-src` 的显式 `http/https/ws/wss` 域源约束——CSP 响应头覆盖文档首字节，HTML meta 作字节级兜底，`frame-src`/`object-src 'none'` 关闭嵌套文档；`open` 必须已显式确认任意网络，页面 connect 类放行 `ws: wss: http: https:`。声明了 `network` 的包，页面主文档一律由宿主构造响应：只有 `.html`/`.htm` 按 HTML 执行，其他扩展名按纯文本提供、不执行脚本（避免无 meta 注入的 XHTML/SVG 文档绕过 connect-src）；未声明时非 HTML 主文档仍交回 file 加载，网络层全禁。机制与验证状态见 `docs/pack-api.md` §11/§13。

挂载语义（框架侧已实现）：

- `ui` 声明**只是元数据，不是权限**：不进入 `PackPermissionSet.digest()`，不给包任意 UI 或宿主权限。导入/启用/停用/卸载与启动恢复全部经 `PackRegistry.replaceAll` 发布原子注册快照，`PackUiRegistry`（`registry/PackUiRegistry.kt`）作为 sink 从中派生只读 UI 快照——卸载/禁用包其挂载项随同一次快照消失，不存在逐项残留窗口。
- `PackUiRegistry.snapshot()` 为宿主唯一只读查询入口：按包（`byPack`）、按类（`byKind`）、按 (packId, uiId)（`find`）查询；条目携带注册时的 `PackRef`，界面侧发起点击必须用带该 ref 的调用（如 `PackEntryPoint.DirectCommand` + `PackCaller.Host`），陈旧引用（已禁用/升级/卸载）在准入阶段失败，绝不重定向到新 revision。
- 派生过程只读 manifest 元数据：不执行包代码、不读文件、不做网络 I/O；图标/页面文件只在宿主真正渲染时才按声明路径解析。
- 持久化：导入暂存与 `current.json` 里的 canonical manifest JSON（`ManifestJsonCodec`）包含 `ui` 段；无 `ui` 的包编码不变（字节兼容）。
- 样例现状：`demo-source-tools` 演示包**未声明** `ui`；它只演示书源侧联动，不附带界面挂载命令。`demo-account-pool` 已按 F6-01 能力核实补声明 `ui.pages`（`accounts-page` 表单命令 `accounts` + `accounts-guide` 静态页 `page/accounts.html`），演示"框架提供能力、扩展包自建账号实体/管理页"，核实结论见 `.zcode/批九-F6-01-能力核实-2026-12-19.md`。

## 13. hooks（内容 hook）

`hooks` 数组声明宿主内容环节的挂点（`HookSpec`，`api/PackManifest.kt`）；一期只挂**一个环节：章节正文净化**。

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `name` | 是 | `[a-z][a-z0-9_-]{0,63}`，不以 `_`/`-` 结尾，包内唯一 |
| `command` | 是 | 必须引用已声明命令；宿主以 `PackCaller.Host` + `DirectCommand` 直调，不需要 `source:true` |
| `description` | 否 | ≤512 |

要点：

- 声明 `hooks`（非空）必须同时声明能力 `CONTENT_HOOK`，否则 manifest 校验即红牌；每包最多 8 个（`HookSpec.MAX_PER_PACK`）。
- 声明只是登记元数据：导入/启用不执行包代码，首次命中挂点才加载组件。
- 声明进入 `PackPermissionSet.digest()`（按 `name:command` 对）：升级时新增/改名/改指向 hook 都会改变 permissionHash，必须重新确认，包不能在用户确认后悄悄加挂点。canonical digest 版本随之升为 `pack-permissions/v2`（含 `hooks` 行），旧版本构建持久化的授权哈希一律视为过期（fail-closed）。
- 挂点行为：阅读正文经 `ContentProcessor.getContent` 的净化/替换规则链并还原特殊样式占位后、重新加标题与分段之前，启用包的 hook 按**包 id 稳定排序、包内按声明顺序**串行调用，前一个 hook 的输出是后一个的输入；入参/返回固定为 `{"content": "..."}`（完整命令契约见 `docs/pack-api.md` §12）。
- 失败语义：调用错误/超时/返回结构非法按红牌诊断（进 AppLog 并提示用户），**正文保留原文**，绝不静默吞错，也不把错误文本写进正文。
- 作用域：只影响阅读链路（`ReadBook.processChapterContent`，朗读与资源刷新同链路）；不进入章节缓存写回、导出、Web 正文、搜索文本与编辑正文——包停用/卸载后下一次加载即撤销，不污染落盘正文。
- 未声明 hook 的包零影响；未安装任何包（或无启用且声明 hook 的包）时净化链行为与原版一致。
- 样例现状：`demo-source-tools` 演示包**未声明** `hooks`——hook 会对启用期间所有书籍的阅读正文生效，
  演示包刻意不启用；最小声明示例见 `docs/pack-authoring.md` §7.6。

## 13.1 tasks（定时任务）

`tasks` 数组把包声明的周期任务接入宿主**既有**自动任务（`AutoTaskScheduler`/`AutoTaskRunner`），
不新增 jobId、不做常驻服务、不注册开机自启。

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `name` | 是 | `[a-z][a-z0-9_-]{0,63}`，不以 `_`/`-` 结尾，包内唯一 |
| `command` | 是 | 必须引用已声明命令；宿主以 `PackCaller.Host` + `DirectCommand` 直调，不需要 `source:true` |
| `cron` | 是 | 五段 `分 时 日 月 周`；token 仅 `*`、数字、区间、步长与逗号列表；宿主用既有 `CronSchedule` 做语义校验（越界/步长 0/不存在的日期均非法） |
| `description` | 否 | ≤512 |

要点：

- 声明 `tasks`（非空）必须同时声明能力 `SCHEDULER`，否则 manifest 校验即红牌；每包最多 8 个（`TaskSpec.MAX_PER_PACK`）。
- 声明只是登记元数据：导入/启用只在宿主「自动任务」列表里生成一条投影行，**不执行包代码**；首次到期才由既有包调用机制懒加载组件（单次包调用默认 10s、硬上限 30s、红牌与配额不变）。
- 批次与落库：到期任务与普通自动任务同属一个批次，受每条 90 秒、每批 120 秒预算与检查点续跑约束；包命令得出定论（成功、红牌或包自身超时）后由宿主直接记录运行状态且批次不重复写，仅 90 秒预算先超时且无定论时由批次记为超时失败（详见 `docs/pack-api.md` §12.1）。
- 导入确认与升级确认都会明示任务清单（名称/周期/命令）与影响；宿主「运行自动任务」总开关关闭时不会调度。
- 设置中可见、可停：每条任务在「自动任务」列表里有开关；停用扩展包不删除投影行（保留 `lastRunAt` 与日志），由执行门在到期时按 `PACK_DISABLED`/`NEEDS_RESTART` 红牌拦截；卸载扩展包删除全部投影行。
- 错过不补偿：沿用既有 `AutoTaskSchedulePolicy` 的到期语义——错过多期最多只跑一次，不回放多次、不额外补偿。
- 宿主无法调度解析的 cron（例如 `*/0 * * * *` 或 `0 0 31 2 *`）会生成一条**可见但已停用**的行并写入 `[MANIFEST_INVALID]` 红牌日志，不会被静默忽略；包修复 cron 后该行保持停用，需用户在列表里重新打开。
- `tasks` 不进入 `PackPermissionSet.digest()`（升 v3 会让所有存量授权失效）；可见性由已在摘要内的 `SCHEDULER` 能力与导入确认明示兜底。
- 无包/无 `tasks` 时宿主不生成任何行、不产生额外调度，与原版一致。
- 配套样例：`sample-packs/demo-task-tick/`（cron `* * * * *`）。设备测试
  `Batch4SamplePackTriadDeviceTest` 在 emulator-5554（Android 16/API 36）实测 JobScheduler 真实触发、
  停用后不再触发、重新启用只执行一次（错过不补偿）；详见 `sample-packs/demo-task-tick/README.md`。

## 13.2 deviceProfile（设备档案）

`deviceProfile` 对象声明一组**闭合**的宿主语义覆盖值：声明的字段可覆盖，未声明字段透传真机。
三个运行时读同一份生效值（`api/PackDeviceProfile.kt`）：JS 只读 `__packApi.device.get()`；DEX 经 `PackContext.device`
（含 Shadow 式 fake `ApplicationInfo` 数据载体）；native 经 `pack_api_v1` host API 尾部追加的
`get_device_property` 回调（`struct_size` 兼容扩展，见 `docs/pack-api.md` §5/§12.2）。

| 字段 | 必填 | 约束 |
| --- | --- | --- |
| `packageName` | 否 | 非空白、≤256、无控制字符；纯展示值，不做包名格式/指向性校验 |
| `filesDir` | 否 | 同上；**不**重定向真实存储（包真实文件仍在自身 `data/` 目录） |
| `dataDir` | 否 | 同上 |
| `properties` | 否 | 键限闭合白名单：`ro.product.model`、`ro.product.manufacturer`、`ro.product.brand`、`ro.build.version.release`、`ro.build.version.sdk`；值同上 |

要点：

- **段存在才挂载**：未声明 `deviceProfile` 的包零新增面——JS 没有 `device` 成员、`PackContext.device` 为 null、
  native host API 的属性回调指针为 NULL；旧 manifest 的解析结果与 canonical 编码字节不变。段存在但为空对象 `{}` 也挂载（全部透传真机）。
- 值只回流到**声明包自身**的代码，不改变宿主、其他包或存量书源观察到的任何值；不是权限、不进 `PackPermissionSet.digest()`
  （`pack-permissions/v2` 不动，存量授权不失效），无新独立能力项。
- 真值由宿主 app 层注入（`AndroidPackHostEnvironment`：`Build.MODEL` 等映射五键 + `appCtx` 包名/目录）；框架模块不读 `Build`，
  JVM 测试用 fixture 真值证明「未声明字段透传真机」。
- 未知字段/未知属性键/空白、超长、含控制字符的值＝`MANIFEST_INVALID` 红牌；导入确认与升级确认明示 deviceProfile 声明与覆盖值。
- DEX/native 是进程内可信代码：fake `ApplicationInfo` 是兼容性数据载体，**不是安全隔离**；JS 仍走 Rhino 沙箱。
- 单文件 JS 包不支持 `deviceProfile`（同 `ui` 的先例，`@deviceProfile` 头键按未知键拒绝），需要时请用 ZIP 包。
- 配套样例：`sample-packs/demo-device-profile/`（覆盖 `packageName`/`filesDir`/model/sdk，透传
  `brand`/`manufacturer`/`release`/`dataDir`）。设备测试 `Batch4SamplePackTriadDeviceTest` 已在
  emulator-5554 同时验证覆盖值与未声明真机透传。

## 14. 单文件 JS 包头

头键（`// @key value`，未知键拒绝）：`id`、`name`、`version`、`versionCode`、`packLib`、`description`、`author`、`capability`（可重复）、`network`（`none` | `patterns:<逗号列表>` | `open` | `open:<reason>`）、`networkTls`（`modern` | `compatible` | `restricted`，独立头行、严格小写敏感；重复头行＝manifest 校验红牌；既有 `@network` 语法不变；未写 `@network` 也可单独声明，等效 `mode=none` + `tlsPolicy` 无效果）、`command`（可重复：`<name> [source]`，自动绑定组件 `main`）、`mcpTool`（可重复：`<name> <command> [write|read] [schema-json]`）、`apiRoute`（可重复：`<name> <GET|POST> <command> [write]`）、`selfTest`（可重复：`<name> <command> [timeoutMs]`）、`ttsEngine`（可重复：`<name> <command> [description]`）、`contentHook`（可重复：`<name> <command> [description]`，语义同 §13 的 `hooks` 条目）、`task`（可重复：`<name> <command> <cron>`，cron 为五段且不能带描述，语义同 §13.1）。

单文件头 `@networkTls` 可抄例（两行独立头键）：

```js
// @network patterns:example.com
// @networkTls modern
```

`@networkTls` 的取值、大小写敏感、重复红牌与 `mode=none` 组合语义与 §5 的 JSON `network.tlsPolicy` 完全相同；两形态同规则。

**不支持 `ui`**：单文件包没有可引用的图标/页面文件，`@ui` 头键会被当作未知键拒绝（与 DEX/native 同样不可表示）；需要 UI 挂载请使用 ZIP 包格式。同样**不支持 `deviceProfile`**（`@deviceProfile` 头键按未知键拒绝；需要设备档案请用 ZIP 包，见 §13.2）。

头之后必须是非空 JS 正文（导入器存为 `main.js`）。

## 15. 导入语义与存储

- 导入/启用**只登记元数据**；`prepareImport` 只读取/暂存/校验，不编译 JS、不加载 DEX、不 `dlopen`；首次 `invoke`/`selfTest` 才初始化组件（`api/PackLifecycle.kt` `PackManager` 契约）。
- 宿主可对同一输入执行 `validateImport`（仅验证）：复用 `prepareImport` 的暂存/校验并返回逐项 `PackValidationReport`（每项 通过/失败+错误码/未执行），返回前总是丢弃暂存；不登记预览、不写元数据、不更新注册表。`discardImport(token)` 幂等丢弃未提交预览（未知/已提交 token 为 no-op），清理失败以 `IO_FAILED` 红牌上报，不静默降级。
- 权限确认绑定 manifest 派生的 `PackPermissionSet.digest()`（SHA-256，canonical 版本 `pack-permissions/v2`，含内容 hook 声明）；`network=open` 必须显式确认；工具/路由授权必须在 `PackGrant.toolPermissions/routePermissions` 中显式 `true`，声明本身不等于授权（`api/PackPermissions.kt`）。
- 落盘布局（`api/PackStorageLayout.kt`）：宿主提供 packsRoot（正常为 `File(context.filesDir, "packs")`），
  ```
  <packsRoot>/<packId>/
    current.json        # 当前 revision 元数据（原子写）
    .staging/<token>/   # 导入暂存
    code/<revision>/    # 只读代码目录，revision 为内容 SHA-256
    data/  kv/  logs/  cookies/  opt/
  ```
  `cookies/` 内是 `cookies.json`（默认罐）＋ 命名罐 `cookies/<jarName>.json`（每包 ≤8 个；`jarName` 规则与 HTTP 原语 `cookieJar` 参数一致，见 `docs/pack-api.md` §3；每罐沿用 `PackCookieJar` 的 256 条/512 KB 限额）。配套样例：`sample-packs/demo-account-pool/`（A→B→A 双账号轮换，默认罐与两个命名罐三向互不污染，clear/卸载无残留）。
- 每包文件、KV、cookie（含全部命名罐，罐间互不可读、不串线）、日志、HTTP 客户端互相隔离；卸载撤销注册并随整包目录删除全部罐文件，输出残留报告（`UninstallReport`：`residualPaths`、`loadedCodeStillResident`、`needsRestart`、`clean`）。

## 16. 最佳实践（建议，非强制）

- `versionCode` 从 1 起严格递增；升级包不要复用旧 revision 内容。
- 网络优先 `patterns` 而非 `open`；`open` 必须写清 `reason`。
- 未知能力不要预先声明；只声明实际使用的原语。
- 写工具保持幂等并在 `description` 说明副作用。
- 自检覆盖每个导出命令的最小输入/输出。

## 17. 未实现 / 未验证

- 验证状态（2026-11-29 第 3 轮同步）：工作流统一门禁已执行并通过（debug 变体）——`app` JVM 单测 2251 用例 0 失败、`modules:pack` debug JVM 单测 271 用例 0 失败、连接设备测试 40 用例 0 失败、`lintAppDebug` 0 errors（1045 warnings），`modules/pack` 与 app 的接线（`settings.gradle` 的 `include ':modules:pack'`、`app/build.gradle` 的 `implementation(project(path = ':modules:pack'))` 依赖）已随构建与测试实际编译；本文本次同步未另行运行 Gradle。release 变体与设备上的示例包导入/搜索/阅读不在本次验证声明内（见下）。
- `ui` 段（§12）**框架侧已实现**：manifest 解析/校验、canonical 编码、导入期图标/页面文件校验、`PackUiRegistry` 快照与 `PackHost.uiRegistry` 只读入口，并附 JVM 单测文件（解析校验/快照原子性/卸载撤销/编码往返）；相关 JVM 单测随工作流统一门禁执行并通过（`PackUiRegistryTest` 15 用例等，0 失败）。
- 2026-11-30 第 4 轮（页面白名单 WS）：`PackPageNetworkIsolation.cspFor`（三档 `NetworkPolicy` → CSP）、`PackUiMounts.networkPolicy`（只认与渲染 ref 同一修订的 manifest，缺失/不一致 fail-closed）与 `PackWebPageActivity` 的「CSP 响应头 + HTML meta」双通道已落码，JVM/设备断言已更新；**本轮按调度要求未运行 Gradle/JVM/设备测试**，新断言待统一门禁执行（前几轮门禁结果对应旧版「页面一律禁网」，不覆盖 `patterns`/`open` 路径）。
- `ui` **界面侧已落码**（随工作流统一门禁执行并通过）：阅读菜单动态区（内置项与用户配置不动，`ui.buttons` 追加显示）、发现页栏位（`ui.bars`，快照版本驱动重建）、我的 → 其它设置 → 「扩展页面」入口（`ui.pages` 列表）与页面两模板（表单自描述渲染/包内 WebView 页，外网与越界资源一律空响应拦截，页面网络按包 `network` 分档：`none` 网络层全禁 + `connect-src 'none'`，`patterns` 只放行声明域的 connect 类（WS 白名单），`open` 需显式确认后放行 connect 类——2026-11-29 P1 修复，2026-11-30 第 4 轮补白名单契约，机制与验证状态见 `docs/pack-api.md` §13）、扩展包管理列表行图标（`ui.icons` 第一个图标，显示前完成像素尺寸校验，超限/缺失/不可解码红牌呈现）；点击/取数经 `PackRef` 绑定的 `DirectCommand` + `PackCaller.Host` 准入，界面保存渲染时 ref 并在交互时校验，陈旧引用不重定向到新 revision。协议细节见 `docs/pack-api.md` §11。剩余：导入确认对话框展示 UI 声明未实现。旧宿主（不含 `ui` 支持的构建）导入含 `ui` 的包会以未知字段红牌拒绝，不会静默丢段。
- `ttsEngines`（§11）**框架侧与应用侧均已实现**：manifest 解析/校验/canonical 编码、朗读引擎选择值 `pack:<packId>:<engineName>`、专用 `PackReadAloudService`（宿主直调 `DirectCommand` → 音频落缓存临时文件 → ExoPlayer）、失败红牌与系统 TTS 防误入，并附 JVM 单测（解析/拒绝/单文件头/不可变/编码往返/选择值/响应格式）；相关 JVM 单测随工作流统一门禁执行并通过（`PackTtsEnginesTest` 7 用例、`PackTtsSelectionDispatchTest` 4 用例，0 失败）。仍有限制：JS 包只能用 `audioBase64`（受 1 MiB JSON 上限约束），长段需按句切分；未提供 `sample-packs/hello-tts` 示例，界面行也未展示引擎 `description`。
- `hooks`（§13）**框架侧与应用侧均已落码**（随工作流统一门禁执行并通过）：manifest 解析/校验/能力门、`name:command` 进权限 digest、canonical 编码往返、`PackContentHook` 运行器（`manager.list()` 快照筛选 + `DirectCommand` 阻塞调用、默认 10s 超时、红牌失败保留原文）、`ContentProcessor.getContent` 可选 `contentHook` 参数挂点与 `ReadBook.processChapterContent` 接线，并附 JVM 单测（解析/能力门/上限/digest/编码往返/运行器顺序与失败语义/源契约；`PackContentHookTest` 10 用例、`ContentHookMountContractTest` 4 用例，0 失败）。已知边界：搜索文本、替换预览、导出、Web 正文与编辑正文**不经过** hook（阅读与搜索/预览的文本口径可能不一致，锚点失配需重新定位）；包启停/卸载后已排版的 `TextChapter` 不自动回滚，需重新加载章节；导入确认对话框暂无 hook 专属分区（声明经权限 digest 与能力 diff 变化触发重新确认）。
- `tasks`（§13.1）**框架侧与应用侧已落码**（本轮波一实现，JVM 定向自测见回合报告）：manifest 解析/校验/能力门/canonical 编码往返、`PackTaskSync` 投影（保留命名空间 `pack_task:<packId>:<taskName>`、停用/手改 cron 保留、卸载删行）、`PackTaskRunner`（Host + `DirectCommand`、包状态/能力执行门、超时与红牌沿用包 worker）与 `AutoTaskRunner` 接线。设备验收：`sample-packs/demo-task-tick/` + `Batch4SamplePackTriadDeviceTest` 于 2026-12-05 在 emulator-5554（Android 16/API 36）实测 JobScheduler 真实触发、停用 70s 无新 tick、重新启用只 +1；全量门禁仍由批末统一执行。
- `deviceProfile`（§13.2）**框架侧已落码**（本轮波一·项 17 实现，JVM 定向自测见回合报告）：manifest 解析/闭合字段校验/canonical 编码往返（段存在才挂载、空对象合法）、`PackContext.device` 生效视图（覆盖优先、未声明白名单键透传真值，真值经 `PackHostEnvironment.deviceFacts` 由 app 层注入）、JS `__packApi.device.get()` 只读子对象、native `pack_host_api_v1` 尾部追加 `get_device_property` 回调（ABI 版本仍为 1，老库可加载/新库自查 `struct_size` 不足给红牌，`hello_native_smoke` 增补兼容用例、JVM header 契约测试与老样例库设备复载证据归批四统一门禁）、导入/更新确认与已装包详情的 deviceProfile 声明明示（`PackTextFormat`，en/zh 字符串，源码级接线契约测试 `PackDeviceProfileWiringContractTest`）。设备验收：`sample-packs/demo-device-profile/` + `Batch4SamplePackTriadDeviceTest` 已实测覆盖值与真机透传；`applicationInfo()` 数据载体与 native 回调的设备端执行仍归批四统一门禁。
- 批四项 19 三个示范包（`demo-account-pool`/`demo-device-profile`/`demo-task-tick`）的设备测试
  `Batch4SamplePackTriadDeviceTest` 于 2026-12-05 在 emulator-5554（Android 16/API 36）以生产
  `prepareImport`/`commitImport`/`setEnabled`/`uninstall` 管线导入并执行，3 tests / 0 failures / 0 errors；
  证据（XML + logcat）见 `.zcode/b4-item19-device-xml/`。本文件未重新跑全量 connected/JVM/Lint/APK。
- `modules/pack` 的 Rhino/OkHttp/JNI/NDK 构建依赖按交接文档仍未统一核对；`hello-dex`/`hello-native` 的 zip 已随仓库提供，本批未重新编译或设备复验。
- `sample-packs/demo-source-tools/` 与 `sample-packs/demo-sources/` 本批只做了本机 Node 语法/命令冒烟、JSON 解析与 ZIP 条目校验，**未在 App 内导入、搜索或阅读验收**；书源规则/评论协议字段的最终行为以构建后的宿主为准。教程 `docs/pack-authoring.md` 记录了实际执行的命令与输出。
- 2026-12-19（批九 W3-N / W3-F / W3-D 同步）：F3-03 `network.tlsPolicy` 与单文件 `@networkTls` 已落码（parser→`PackManifest`→manager 传参→两处 builder 装配、`ManifestJsonCodec` 往返、`tools/pack-check.html` 校验、`docs/pack.schema.json` 与 fixture）；T1 HTTPS→HTTP 降级拒绝已落码（`PERMISSION_DENIED`/`http.redirect`）；`demo-account-pool` 补齐 UI 声明与管理页示例。本文件同步未运行 Gradle/JVM/设备测试，验证由脚本层门禁与后续设备波次执行；F3-03 与 T1 自宿主 `3.26122313`（versionCode `38553`）起提供。
- 网络配额、worker 数、日志 100MB 落盘上限等执行层机制的实现细节在 `manager/`、`primitives/`、`diagnostics/`，本文未逐一复核，规范只固化 manifest 层契约。
