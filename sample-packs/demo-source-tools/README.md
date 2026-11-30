# demo-source-tools（书源联动演示包）

纯离线 JS 扩展包：为 `sample-packs/demo-sources/` 下的示范书源与订阅源提供固定演示数据，并演示
`java.engineCall`、`pack://` 与现有评论内容协议字段的用法。包本身**不声明网络**，不会发出任何请求。

- manifest：`pack.json`（ZIP 包格式，规范见 `docs/pack-spec.md`）
- 入口：`main.js`（`globalThis.__packExports`，JS 沙箱）
- 成品：`demo-source-tools.zip`（根条目 `pack.json` + `main.js`，导入用这个文件）
- 教程：`docs/pack-authoring.md`

## 命令

| 命令 | 入参（JSON） | 返回 | 用途 |
| --- | --- | --- | --- |
| `search` | `{"keyword":"…","page":1,"source":"…"}` | `{"keyword","page","source","total","books":[…]}` | 离线搜索；`books[]` 的 `bookUrl`/`tocUrl` 是 `pack://` 地址 |
| `book` | `{"id":"offline-1"}` | 书籍详情字段 | 详情页 |
| `chapters` | `{"id":"offline-1"}` | `[{"title","url","isVip"}]` | 目录 |
| `chapter` | `{"id":"offline-1","index":0}` | `{"id","index","title","text"}` | 正文原文 |
| `polish` | `{"text":"…"}` | `{"html","paragraphs","source"}` | 正文加工（分段、转义、追加加工标记） |
| `feed` | `{"channel":"demo"}` | `{"channel","title","items":[…]}` | 订阅列表 |
| `article` | `{"id":"news-1"}` | `{"id","title","text"}` | 订阅正文 |
| `reviews` | `{"action":"summary"}` 或 `{"action":"detail","paraIndex":1,"page":1}` | 段评统计/详情 | 段评数据 |

所有命令都在 manifest 里声明了 `"source": true`，因此普通书源 JS、JS 书源函数、订阅源规则都能经
`java.engineCall` 调用；`pack://` 路由也复用同一份导出声明。

`search`/`book`/`chapters` 还接受一个可选的 `source` 字符串：它只被拼进返回的 `pack://` URL，
用于让不同示范书源生成不同的 `bookUrl`（避免 `SearchBook` 主键冲突），命令本身不使用该值。

`reviews` 的详情项 `content` 是**字符串形式的 JSON**，字段为 `text`、`time`、`likeCount`、`replyCount`、
可选 `replyToName`——即 `ReviewRuleParser.parseContentProtocol` 已支持的评论内容协议，没有新增协议。

## 构建

本目录的 `demo-source-tools.zip` 由下面命令生成（Windows PowerShell；Git Bash 也可用 Python/zip）：

```powershell
Set-Location sample-packs/demo-source-tools
Compress-Archive -Path pack.json,main.js -DestinationPath demo-source-tools.zip -Force
```

校验 ZIP 根条目：

```bash
unzip -l sample-packs/demo-source-tools/demo-source-tools.zip
```

预期只有 `pack.json` 与 `main.js` 两个根条目；`pack.json` 必须是 ZIP 根条目，不能包一层目录。

## 导入与自检

1. 设置 → 其它设置 → 扩展包管理 → 右上角菜单「本地导入」；
2. 选择 `demo-source-tools.zip`，在确认对话框核对包标识、能力与权限（本包无网络、无 MCP 工具、无 DEX/native）；
3. 安装后打开列表项右侧开关启用；
4. 菜单「运行自检」，应看到 `search-default` 与 `reviews-summary` 两个用例 PASS（自检调用参数为空，
   `search` 与 `reviews` 都对空参数做了默认处理）。

导入/启用只登记 manifest 元数据；首次调用（书源搜索、自检等）才加载 `main.js`。

## 安全边界

JS 组件运行在宿主 Rhino 沙箱中，不能访问文件、Android Context、网络（未声明网络）或 Java 对象；返回
值只能是可 JSON 序列化的数据。它不是 DEX/native 的进程内可信代码，边界见 `docs/pack-api.md` §2。