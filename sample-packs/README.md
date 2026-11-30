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

本批样例**不包含** TTS/UI/hooks 示例：演示包没有声明 `ttsEngines`、`ui` 或 `hooks`。这三类契约见
`docs/pack-spec.md` §11–§13 与 `docs/pack-api.md` §6/§11/§12；hooks 会对启用期间所有书籍的阅读正文
生效，演示包刻意不启用。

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
- **未执行**：Gradle 构建、单元测试、Lint、App 内导入与阅读实测。`hello-dex`/`hello-native` 的
  zip 为仓库既有产物，本批未重新编译；DEX/native 的重建命令见各自 README。DEX 与 native 是进程内
  可信代码，不具备 JS 沙箱同等隔离。