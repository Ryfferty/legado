# demo-sources（纯离线示范书源集）

三个可直接导入的示例，全部依赖 `sample-packs/demo-source-tools/demo-source-tools.zip`，不访问任何网站。
先按 `demo-source-tools/README.md` 导入并启用演示包。

| 文件 | 形态 | 联动方式 | 需要 pack:// 开关？ |
| --- | --- | --- | --- |
| `demo.engine-source.js` | JS 单文件书源（`config` + 函数） | 搜索、详情、目录、正文、段评全部经 `java.engineCall` | 否 |
| `demo.rule-source.json` | 规则书源 | 搜索/详情/目录/段评走 `pack://`；正文加工走 `java.engineCall` | 是 |
| `demo.rss-source.json` | 订阅源 | 列表走 `pack://`；正文加工走 `java.engineCall` | 是 |

`pack://` 开关位置：设置 → 其它设置 → 「pack:// 路由」，默认关闭。只使用 `demo.engine-source.js` 时不需要打开。

演示包会在 `bookUrl`/`tocUrl`/章节 URL 里带一个 `source` 标记（`engine` 或 `rule`），所以两个书源可以同时安装、
同时搜索，不会因为共用同一本演示书而触发 `SearchBook` 主键（`bookUrl`）冲突。

## 导入步骤

1. **书源管理 → 右上角菜单「本地导入」**
   - 选 `demo.engine-source.js`（支持 `.js` 扩展名），按提示导入；
   - 或选 `demo.rule-source.json`。
   两个书源都声明了 `requiredPacks: ["demo-source-tools"]`；若演示包未安装/未启用，导入对话框会给出提示，
   但**不阻断导入**。运行时错误文本会附带「去扩展包管理安装」的指引。
2. **订阅源管理 → 右上角菜单「本地导入」**，选 `demo.rss-source.json`。
3. 搜索关键字「离线」或「扩展包」，应出现 1–2 本示例书；打开后目录 2–3 章，正文由扩展包加工并带
   `（示例正文由扩展包 demo-source-tools 离线加工）` 标记。
4. 打开任一章节的段评入口：第 1、2 段分别显示 2、1 条计数；第 1 段详情里有「读者甲」的置顶评论和
   一条内联回复，第 2 段有一条「读者丙」的评论。段评是固定演示数据，所有章节共用同一批内容。

## 各示例的协议对照

### demo.engine-source.js

- `search(key, page)`：`java.engineCall("demo-source-tools","search", '{"keyword":…,"page":…,"source":"engine"}')`，
  解析后按 JS 书源协议返回数组；搜索结果带 `tocUrl`，避免详情阶段再猜目录地址。
- `getBookInfo` / `getChapters` / `getContent`：分别调用 `book`、`chapters`、`chapter` + `polish`。
- `getReviewSummary` / `getReviewDetail`：调用 `reviews`，返回 JS 书源段评协议要求的
  `[{paraIndex,count,paraData}]` 与 `{items,nextPageUrl}`；`content` 使用 `{text,time,likeCount,replyCount}`
  内容协议对象。

### demo.rule-source.json

- 规则书源必须先拿到一份“抓取响应”才能进入规则链；纯离线时没有 HTTP 响应，所以 `searchUrl` 用
  `pack://`（`AnalyzeUrl` 的文本响应支持 http(s) 与 pack://，data: 只用于字节/流出口）。`searchUrl` 是
  `@js:` 表达式：把 `key`/`page`/`source:'rule'` 编码进
  `pack://demo-source-tools/search?arg=<百分号编码 JSON>`，由规则链用 JSONPath 解析。搜索之外的正文加工
  仍由 `java.engineCall` 调用 `polish`。
- 详情/目录 URL 由演示包直接给出 `pack://` 地址（`bookUrl`、`tocUrl`），规则只做 JSONPath 取值。
- 正文规则：`<js>var raw=JSON.parse(result); JSON.parse(java.engineCall('demo-source-tools','polish',…)).html</js>`。
- `ruleReview` 使用**现有 ReviewRule 字段**：
  - 统计：`reviewSummaryUrl` + `summaryListRule` / `summaryParagraphIndexRule` / `summaryCountRule` / `summaryParagraphDataRule`；
  - 详情：`reviewDetailUrl` + `detailListRule` / `detailIdRule` / `detailAvatarRule` / `detailNameRule` / `detailBadgeRule` / `detailContentRule`；
  - 内联回复：`replyListRule` + `replyIdRule` / `replyAvatarRule` / `replyNameRule` / `replyBadgeRule` / `replyContentRule`。
  详情项的 `content` 是字符串形式的 `{text,time,likeCount,replyCount}`，由 `ReviewRuleParser` 现有内容协议解析。
- `reviewDetailUrl` 是 `@js:` 表达式，用 `extraParams` 里的 `paraIndex` 生成当段详情路由；不要把它写成
  静态 URL，否则每段都会取到同一批评论。

### demo.rss-source.json

- 订阅列表必须先有一次“抓取响应”才能进入规则链；纯离线场景没有 HTTP 响应，所以 `sortUrl` 用
  `pack://demo-source-tools/feed?arg=…`，`ruleArticles` 解析 `$.items`。正文加工仍走 `java.engineCall`。
- 每条 `link` 是 `pack://demo-source-tools/article?arg=…`，打开文章时由现有抓取链取回文本。
- `ruleContent` 再经 `java.engineCall` 调用 `polish` 加工正文。

## 离线验证记录

本目录的三个文件在交付时做了以下本机检查（不是 App 内验收）：

- `node --check` 通过 `demo.engine-source.js`（`main.js` 同样通过）；
- Python `json.load` 解析 `demo.rule-source.json`、`demo.rss-source.json` 与 `pack.json` 全部成功；
- Node 模拟 `java.engineCall` 执行 JS 书源的 `search/getBookInfo/getChapters/getContent/getReviewSummary/getReviewDetail`
  全部返回预期结构；规则书源的 `@js:` 搜索/段评 URL、正文加工与订阅正文加工也按同样方式验证。

**未执行**：Gradle 构建、单元测试、Lint、App 内导入/搜索/阅读实测。上述示例的字段契约来自源码阅读，
最终以宿主构建后的实际导入结果为准。