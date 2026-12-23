# 扩展包样例（sample-packs）

按形态与联动场景分组的可导入样例。规范见 `docs/pack-spec.md`，运行时 API 见 `docs/pack-api.md`，
MCP 协议见 `docs/pack-mcp.md`，从零写包的全流程教程见 **`docs/pack-authoring.md`**。

## 目录

| 目录 | 类型 | 形态 | 可直接导入？ |
| --- | --- | --- | --- |
| `hello-js/` | JS | 单文件包 `hello-js.pack.js`（`// ==Pack==` 头） | 是（纯文本，无需构建） |
| `mock-mcp-demo-add/` | JS + MCP 工具 | 单文件包 `mock-mcp-demo-add.pack.js`，注册 `demo_add` | 是（纯文本，无需构建） |
| `hello-dex/` | DEX | `pack.json` + 入口 Java 源码 + 已有 `hello-dex.zip` | 是（zip 已随仓库提供；重构建见目录 README） |
| `hello-native/` | native | `pack.json` + `jni/` C 源 + 已有 `hello-native.zip` | 是（zip 已随仓库提供；重构建见目录 README） |
| `demo-source-tools/` | JS + 书源联动 | `pack.json` + `main.js` + `demo-source-tools.zip` | 是（zip 已随仓库提供） |
| `demo-sources/` | 书源/订阅示范 | JS 书源、规则书源、RSS 源各一个 | 是（需先安装并启用 `demo-source-tools`） |
| `demo-account-pool/` | JS + 命名 Cookie 罐 + UI | `pack.json` + `main.js` + `page/accounts.html` + `demo-account-pool.zip` | 是（zip 已随仓库提供；只访问 127.0.0.1 mock） |
| `demo-device-profile/` | JS + deviceProfile | `pack.json` + `main.js` + `demo-device-profile.zip` | 是（zip 已随仓库提供） |
| `demo-task-tick/` | JS + SCHEDULER 任务 | `pack.json` + `main.js` + `demo-task-tick.zip` | 是（zip 已随仓库提供） |

共同性质（规范要求，源码已实现解析）：

- 导入/启用**只登记元数据**，首次调用才加载执行；
- 单文件 JS 包不能声明 DEX/native；ZIP 包可声明 JS / DEX / native 任意组合；
- 样例只使用公开的 manifest 字段与 `PackContext`/JS 桥原语，不依赖任何真实平台。

## 书源联动示范（纯离线）

`demo-source-tools` 是纯离线数据包，`demo-sources/` 下三个源分别演示：

1. **JS 书源** `demo.engine-source.js`：搜索、详情、目录、正文与段评全部经 `java.engineCall` 调演示包，
   不需要 `pack://` 开关；
2. **规则书源** `demo.rule-source.json`：搜索/详情/目录/段评走 `pack://` 路由，正文加工走
   `java.engineCall`；段评使用现有 `ruleReview` 字段与评论内容协议；
3. **订阅源** `demo.rss-source.json`：列表走 `pack://`，正文加工走 `java.engineCall`。

两个书源都带 `requiredPacks: ["demo-source-tools"]`：导入时只提示缺失/禁用，不阻断；运行时
`[PACK_NOT_FOUND]` 会附带安装指引。规则书源与订阅源还需要在
**设置 → 其它设置 → 「pack:// 路由」** 打开总开关（默认关闭）。

使用顺序：扩展包管理导入 `demo-source-tools.zip` → 启用 →（规则书源/订阅源再开 pack:// 开关）→
书源管理/订阅源管理本地导入对应文件。详见 `demo-sources/README.md`。

本批样例**不包含** TTS 与 hooks 示例：演示包没有声明 `ttsEngines` 或 `hooks`。UI 示例已由
`demo-account-pool` 补齐（F6-01 能力核实：`pack.json` 声明能力 `UI` 与 `ui.pages`，演示包自建的
账号表单页命令 `accounts` 与静态 WebView 页 `page/accounts.html`；框架只提供 UI 声明/快照/页面模板，
不预置账号模型，结论见 `.zcode/批九-F6-01-能力核实-2026-12-19.md`）。这三类契约见
`docs/pack-spec.md` §11–§13 与 `docs/pack-api.md` §6/§11/§12；hooks 会对启用期间所有书籍的阅读正文
生效，演示包刻意不启用。

## 批四三项能力示范（波二）

三个 ZIP 包分别对应批四项 16/17/18 的公开契约，均由设备测试
`Batch4SamplePackTriadDeviceTest` 真实导入、启用、调用、停用/卸载：

| 目录 | 覆盖能力 | 设备上证明什么 |
| --- | --- | --- |
| `demo-account-pool/` | 命名 Cookie 罐 `cookieJar` / `cookieClear` | A→B→A 真实调用；mock 服务逐请求只看到当前罐的 Cookie；默认罐与两个命名罐三向互不含对方 `sid`；clear/重新导入/停用/卸载后无残留；宿主全局 CookieManager 无该会话 |
| `demo-device-profile/` | manifest `deviceProfile` | `probe` 返回的 `packageName/filesDir/ro.product.model/ro.build.version.sdk` 是 manifest 覆盖值；未声明的 `ro.product.brand/manufacturer/release/dataDir` 是真机值 |
| `demo-task-tick/` | manifest `tasks` + 既有自动任务调度 | JobScheduler 真实触发 `run-tick`，包 KV `ticks` 与任务行 `lastResult` 互相印证；设置里停用行后 70s 无新 tick；重新启用后只增加一次（错过不补偿）；卸载后任务行与包目录删除 |

三个包都是 **JS 包**（Rhino 沙箱）；`deviceProfile` 只读视图不是权限或沙箱，
`demo-account-pool` 的 `network` 只白名单 `127.0.0.1`，不访问真实站点。各目录 README
记录命令参数、mock 协议与边界。

## 快速试用（构建宿主后）

```bash
cd legado && ./gradlew :app:assembleAppDebug   # 本批未运行，构建由统一门禁执行
```

1. 设置 → 其它设置 → 扩展包管理 → 右上角菜单「本地导入」，选 `demo-source-tools.zip`；
2. 启用后对该包「运行自检」，应有 `search-default`、`reviews-summary` 两个 PASS；
3. 导入 `demo-sources/` 中的书源/订阅源，搜索「离线」并打开章节验证正文与段评；
4. MCP 样例：导入并启用 `mock-mcp-demo-add` 后，客户端连 `http://<host>:1236/mcp`
   （头 `X-Legado-Token`），`tools/list` 应含 `demo_add`，调用 `{"a":2,"b":3}` 应得到
   `{"code":"OK","data":{"sum":5,"a":2,"b":3},...}`。

## 本批验证状态

- `demo-source-tools.zip` 已在本机构建；`unzip -l` 显示根条目仅 `pack.json` 与 `main.js`，
  SHA-256 为 `ef230a75508458b1d0d9de743362da298ab6f12aba978b5c42b629dfde77139c`。
- `main.js`、`demo.engine-source.js` 通过 `node --check`；`pack.json` 与两个 JSON 书源通过 Python
  `json.load`；Node 模拟 `java.engineCall` 跑通 JS 书源的全部函数与规则书源/RSS 的 `@js:` 表达式。
- **批四三项示范包（2026-12-05）**：三个 zip 均由同一 Python 列表按固定时间戳构建，根条目仅
  `pack.json`、`main.js`；`node --check` 与 Python `json.load` 通过：
  - `demo-account-pool.zip` SHA-256 `2128b43841b72f81d13a3b14272c2699e6d24cdf1811a2b366326ac424b2855e`（3 条目：`pack.json`、`main.js`、`page/accounts.html`；F6-01 补 UI 声明后重建）
  - `demo-device-profile.zip` SHA-256 `c04181959d37a8d94d2a8a3b0f7f0ef9ffb79c821c9013400b36ab6187d1df4b`
  - `demo-task-tick.zip` SHA-256 `8109620ba405655edaf6be914bd0be4186f743509e6c589e577b5c33f0fc7a85`
- 设备实测（emulator-5554，Android 16 / API 36）：
  `./gradlew :app:connectedAppDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.ui.pack.Batch4SamplePackTriadDeviceTest`
  → **3 tests / 0 failures / 0 errors**（账号池 2.51s、设备档案 0.64s、定时包 85.47s），XML 与 logcat
  证据见 `.zcode/b4-item19-device-xml/`。定时包 logcat 可见两次
  `AutoTask[pack_task:demo-task-tick:tick] ... completed`（17:18:51、17:20:07，停用窗口内无记录）。
- **未执行**：本批全量 connected、全量 JVM、Lint、双 APK；由批末统一门禁执行。`hello-dex`/`hello-native`
  的 zip 为仓库既有产物，本批未重新编译；DEX/native 的重建命令见各自 README。DEX 与 native 是进程内
  可信代码，不具备 JS 沙箱同等隔离。