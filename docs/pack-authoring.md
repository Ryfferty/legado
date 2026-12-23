# 扩展包作者教程：从选形态到发布链接

本文是给扩展包作者的**全流程教程**：选形态 → 写 manifest 与命令 → 本地验证 → 构建 ZIP → 在 App 导入 →
自检 → 与书源/订阅源/朗读/界面联动 → 发布链接。

规范与运行时的权威描述分别在 `docs/pack-spec.md`（包格式/manifest）与 `docs/pack-api.md`
（运行时可调用面）。本文只使用仓库当前已落码的能力，并明确标出**未运行验证**的部分。

配套示范：

- 演示包：`sample-packs/demo-source-tools/`（纯离线 JS 包，含 `demo-source-tools.zip`）
- 示范书源集：`sample-packs/demo-sources/`（JS 书源 / 规则书源 / RSS 源各一个）
- 命名 Cookie 罐：`sample-packs/demo-account-pool/`（A→B→A 双账号轮换，`cookieJar`/`cookieClear`）
- 设备档案：`sample-packs/demo-device-profile/`（`deviceProfile` 覆盖与真机透传）
- 定时任务：`sample-packs/demo-task-tick/`（`tasks` + 既有自动任务调度器，每分钟真实触发）

---

## 1. 选形态

### 1.1 运行时形态

| 形态 | 运行方式 | 能做什么 | 不能假设什么 |
| --- | --- | --- | --- |
| JS | 独立 Rhino 沙箱，跨边界只有 `__packApi` 原语 | 纯计算、JSON/文本加工、`java.engineCall` 目标、`pack://` 命令、TTS（返回 Base64 音频） | 没有文件 API、Android Context、ClassLoader；不能写包内 `data/`；DEX/native 可做的事它不能做 |
| DEX | 进程内 `DexClassLoader`，入口实现 `PackEntry` | 使用 Java 库、读写包内 `data/`、实现任意命令 | **进程内可信代码**，没有与 JS 同等的沙箱隔离；崩溃/卡死只能隔离并如实报告 |
| native | 进程内 `dlopen`（file/memfd），导出 ABI-1 符号 | 复用 C/C++ 库、自定义高性能实现、写 `data/` | 同为进程内可信代码；需按 ABI 提供 `.so`；memfd 仅 API 30+，低版本请求 memfd 是显式失败，不回退 |

选择建议（仅建议，不是规范）：

- 先用 JS 能做完的，不要引入 DEX/native；
- 需要现成 Java 库或包内文件写回时再选 DEX；
- 需要现成 C/C++ 库或 JNI 级性能时再选 native；
- 三种形态可以在一个 ZIP 包里组合，命令按组件 id 引用。

### 1.2 包格式

| 格式 | 适用 | 限制 |
| --- | --- | --- |
| 单文件 JS（`// ==Pack==` 头） | 只有 JS 组件、无图标/页面文件 | 不能声明 DEX/native；不能声明 `ui`（无文件可引用）；仍可用 `@ttsEngine`/`@contentHook` 头键；头键与正文有行数/长度上限 |
| ZIP（根条目 `pack.json`） | JS/DEX/native 任意组合、`ui` 图标与页面、需要随包资源 | `pack.json` 必须在 ZIP 根目录，不能包一层目录；条目名走 `RelativePath` 规则 |

本教程的演示包用 ZIP：它既能演示 manifest 全字段写法，也方便演示“构建”这一步。单文件 JS 的头键写法、校验与免构建用法见 §2.5。

---

## 2. 写 manifest 与命令

### 2.1 最小目录

```text
demo-source-tools/
  pack.json     # ZIP 根条目，严格 JSON
  main.js       # JS 组件入口
```

`pack.json`（节选自 `sample-packs/demo-source-tools/pack.json`）：

```json
{
    "schemaVersion": 1,
    "id": "demo-source-tools",
    "name": "演示书源工具箱",
    "version": "1.0.0",
    "versionCode": 1,
    "packLib": ">=1.0.0 <2.0.0",
    "description": "纯离线示范包……",
    "author": "Legado Pack Samples",
    "capabilities": ["SOURCE_COMMANDS", "SELF_TEST"],
    "components": [
        { "id": "main", "type": "js", "entry": "main.js" }
    ],
    "commands": [
        {
            "name": "search",
            "component": "main",
            "description": "按 keyword/page 返回离线示例书籍",
            "source": true
        }
    ],
    "selfTests": [
        { "name": "search-default", "command": "search", "timeoutMs": 5000 }
    ]
}
```

要点：

- **严格 JSON**：重复字段、未知字段、浮点数当整数都会以 `MANIFEST_INVALID` 拒绝；
- `id` 是永久标识：`[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*`，不得为 Windows 保留名；
- `versionCode` 用于覆盖升级，必须从 1 起严格递增；
- `packLib` 是版本门，推荐 `">=1.0.0 <2.0.0"`；
- `components` 与 `commands` 不能为空；命令必须引用已声明组件；
- 能力只是声明：使用 `mcpTools`/`apiRoutes`/`selfTests`/`ttsEngines`/`ui`/`hooks`/`tasks`/`source:true` 命令时，
  必须同时声明对应能力（`tasks` 对应 `SCHEDULER`），否则 manifest 校验直接拒绝；
- 不声明 `network` 就是“无网络”，包内 HTTP 原语会拒绝一切请求。
- **网络 TLS 预设档位（F3-03，可选）**：`network` 段可加 `"tlsPolicy": "modern" | "compatible" | "restricted"`（严格小写、大小写敏感；缺省不设档位；`mode=none` 时允许声明但无效果）。`restricted` 只允许强 TLS，包内明文 HTTP（含回环/局域网 mock）会在连接层被拒，排障见 §9。可抄例：
  ```json
  "network": { "mode": "patterns", "patterns": ["example.com"], "tlsPolicy": "modern" }
  ```
- **manifest 没有代理字段**：`proxy`、`proxyMode` 等未知字段会被 `MANIFEST_INVALID` 拒绝；包不能声明、指定或探测代理。宿主只在书源入口（`java.engineCall`/`pack://`）按该书源请求头规则里的 `proxy` 键选择代理；自检、MCP、Web、UI、hooks、定时任务等入口始终直连（见 §6、§7.1）。

### 2.2 JS 命令协议

`main.js` 在包 worker 上执行一次，必须定义：

```js
globalThis.__packExports = {
    search: function (arg) {
        // arg 是 JSON.parse 后的值；空参数为 null
        return { keyword: arg && arg.keyword ? String(arg.keyword) : "", books: [] };
    }
};
```

- **语法按 ES5 写**：宿主 JS 运行时是 Rhino 沙箱，不保证完整支持 ES6+（`let`/`const`、箭头函数、
  模板字符串、`class`、`Promise` 等以设备实际 Rhino 为准）；样例 `main.js:3` 明确要求“语法保持 ES5”。
  Node `--check`/§3.3 的 `node:vm` 能通过 ES2020 语法，不代表设备能编译执行（见 §3.6）。
- 命令名与 `__packExports` 属性一一对应；
- 入参是唯一一个 JSON 值（对象/数组/标量/null）；空字符串表示 `null`；
- 返回值必须可 JSON 序列化：函数、循环引用、Java 对象、超过 1,048,576 字符或 64 层深度的值会被拒绝；
- 抛异常即调用失败；错误会变成类型化诊断，不会静默变成 `undefined`/空串；
- **自检调用参数为空**：`selfTest` 执行命令时 `argJson=""`，命令必须能处理 `null`（演示包的 `search`
  在空参数时返回全部示例书）。

### 2.3 向书源导出命令

普通书源 JS、JS 书源函数、订阅源规则通过 `java.engineCall` 调包时，命令必须：

1. 声明 `"source": true`；
2. manifest 声明能力 `SOURCE_COMMANDS`。

命令没有 `source:true` 时，书源侧桥接调用报 `[PERMISSION_DENIED]`；声明了 `source:true` 却没有
`SOURCE_COMMANDS` 能力时，manifest 校验阶段直接拒绝。只给宿主自己用的命令（TTS/UI/hooks/自检）不需要
`source:true`。

### 2.4 可选段：TTS / UI / hooks

这三类都是“声明元数据 + 命令实现”的挂载，导入/启用不执行代码：

- `ttsEngines`：朗读引擎。命令收到 `{"text","speechRate"}`，返回 `{"audioBase64"}` 或
  `{"file"}`；需要能力 `TTS`。契约见 `docs/pack-api.md` §6。
- `ui`：按钮/图标/发现页栏/页面。点击与取数由宿主以 `DirectCommand` 调用命令；需要能力 `UI`。
  契约见 `docs/pack-api.md` §11，字段见 `docs/pack-spec.md` §12。
- `hooks`：内容净化挂点。每个 hook 绑定一个命令，宿主在阅读净化链里调用；需要能力
  `CONTENT_HOOK`。详见本文 §7.6。

### 2.5 单文件 JS 包（可选格式）

只含 JS 组件、没有图标/页面文件时，可以不建目录、不打包 ZIP：把 `// ==Pack==` 头放在文件开头，
`// ==/Pack==` 之后写正文（导入器把头之后的正文存为 `main.js`）。头键一行一个 `// @键 值`，
`@capability`/`@command`/`@selfTest` 等可重复；完整头键表见 `docs/pack-spec.md` §14。

```js
// ==Pack==
// @id hello-js
// @name Hello JS
// @version 1.0.0
// @versionCode 1
// @packLib >=1.0.0 <2.0.0
// @description Minimal single-file JS pack sample
// @capability SELF_TEST
// @command hello
// @command echo
// @selfTest smoke hello
// ==/Pack==
globalThis.__packExports = {
    hello: function (arg) {
        return { ok: true, runtime: "js", echo: arg === null ? null : arg };
    },
    echo: function (arg) {
        return arg;
    }
};
```

- 该形态不能声明 DEX/native、`ui`、`deviceProfile`（头键按未知键拒绝）；需要它们时用 ZIP 包；
- 网络 TLS 预设档位在单文件头用独立头行 `// @networkTls <modern|compatible|restricted>`（严格小写；重复头行红牌；既有 `@network` 语法不变；不写 `@network` 也可单独声明，等效 `mode=none` 且无效果）。可抄例：
  ```js
  // @network patterns:example.com
  // @networkTls modern
  ```
- 单文件不需要 §4 的 ZIP 构建：文件本身就是交付物，可直接交给 §3.5 的
  `node tools/pack-check.mjs <文件>` 校验，并按 §5 的 `.js` 入口导入；
- 完整样例：`sample-packs/hello-js/hello-js.pack.js`。

---

## 3. 本地验证（可执行）

App 导入校验是最终权威；在打包前可以先做下面这些**本机检查**。它们不能替代 Gradle 构建/单测/设备验收。

推荐顺序：先做 §3.1–§3.4 的手写检查（`node --check`、JSON、命令冒烟、manifest 结构），再按 §4 构建 ZIP，
最后跑 §3.5 的仓库自带校验工具。**§3.5 的 CLI/HTML 都按文件读取，不接受目录**（传目录会报
`EISDIR` 读文件失败）；ZIP 包必须先按 §4 构建，单文件 JS 包则可以直接把 `.js` 文件交给 §3.5。

### 3.1 JS 语法

```bash
node --check sample-packs/demo-source-tools/main.js
node --check sample-packs/demo-sources/demo.engine-source.js
```

通过时无输出。本教程交付时实际执行并确认两个文件均通过。

### 3.2 JSON 语法

```bash
python3 - <<'PY'
import json
paths = [
    "sample-packs/demo-source-tools/pack.json",
    "sample-packs/demo-sources/demo.rule-source.json",
    "sample-packs/demo-sources/demo.rss-source.json",
]
for path in paths:
    json.load(open(path, encoding="utf-8"))
print(len(paths), "JSON files parse OK")
PY
```

Windows 上如果 `python3`/`python` 指向应用商店占位符，请改用你本机 Python 3 的绝对路径；PowerShell
不支持 `<<` heredoc，可把脚本存成 `check_json.py` 后执行 `python check_json.py`。本教程交付时用本机
Anaconda Python 3.13 执行上面的等价脚本，输出为 `3 JSON files parse OK`。

### 3.3 命令逻辑冒烟（Node 模拟）

下面脚本把 `main.js` 放进 `vm` 沙箱，直接调用 `__packExports`，并检查 `pack://` 地址里的 JSON。
保存为 `harness.js` 后执行 `node harness.js sample-packs/demo-source-tools/main.js`：

```js
const fs = require('fs');
const vm = require('vm');
const sandbox = {};
sandbox.globalThis = sandbox;
vm.createContext(sandbox);
vm.runInContext(fs.readFileSync(process.argv[2], 'utf8'), sandbox);
const ex = sandbox.__packExports;

function argOf(url) {
    const i = String(url).indexOf('?arg=');
    if (i < 0) throw new Error('missing arg: ' + url);
    return JSON.parse(decodeURIComponent(url.substring(i + 5)));
}

const search = ex.search(null);
if (search.total !== 2) throw new Error('search(null) failed');
const book = ex.book(argOf(search.books[0].bookUrl));
const chapters = ex.chapters(argOf(book.tocUrl));
const raw = ex.chapter(argOf(chapters[0].url));
const polished = ex.polish({ text: raw.text });
if (!polished.html.startsWith('<p>')) throw new Error('polish failed');
const detail = ex.reviews({ action: 'detail', paraIndex: 1 });
if (!JSON.parse(detail.items[0].content).text) throw new Error('review protocol failed');
console.log('harness OK', search.total, chapters.length, polished.paragraphs);
```

脚本里的命令名（`search`/`book`/`chapters`/`chapter`/`polish`/`reviews`）和 `search.total !== 2` 是
`demo-source-tools` 的固定断言，**不能原样套到别的包**：换成你自己 `__packExports` 的命令名、参数与
预期返回值（不存在的命令会让脚本直接报错）。

上面是精简版脚本（只打印一行 `harness OK …`）。本教程交付时另跑了覆盖全部 8 个命令与 `pack://` arg
解码的扩展版脚本，实际输出：

```text
pack harness OK: search, book, chapters, chapter, polish, feed, article, reviews
search(null).total=2, search("入门").total=1
chapters=3, polish.paragraphs=3, feed.items=2
review summary items=2, detail items=2, first content.text=第一段写得很稳，离线也能有段评。
```

另外用 Node 直接执行了 `demo.engine-source.js` 的 `search/getBookInfo/getChapters/getContent/getReviewSummary/
getReviewDetail`（以桩替换 `java.engineCall` 指向同一份 `__packExports`），输出：

```text
js source harness OK: books=1, chapters=3, commands=search,book,chapters,chapter,polish,reviews,reviews
```

这些检查证明示例数据与协议形状自洽，**不证明** manifest 能通过宿主解析器、不证明 Rhino 沙箱能执行该脚本、
也不证明 App 内导入与阅读可用。

### 3.4 manifest 结构自检（可选，非宿主校验）

```python
import json

m = json.load(open("sample-packs/demo-source-tools/pack.json", encoding="utf-8"))
allowed = {
    "schemaVersion", "id", "name", "version", "versionCode", "packLib",
    "description", "author", "capabilities", "network", "components",
    "commands", "mcpTools", "apiRoutes", "selfTests", "ttsEngines", "ui", "hooks",
    "tasks", "deviceProfile",
}
assert set(m) <= allowed, set(m) - allowed
caps = set(m["capabilities"])
components = {c["id"] for c in m["components"]}
commands = {c["name"]: c for c in m["commands"]}
for command in m["commands"]:
    assert command["component"] in components
    if command.get("source"):
        assert "SOURCE_COMMANDS" in caps
for case in m["selfTests"]:
    assert case["command"] in commands
print(f"manifest structural check OK: {m['id']} {len(m['commands'])} commands, {len(m['selfTests'])} self-tests")
```

本机实际输出：

```text
manifest structural check OK: demo-source-tools 8 commands, 2 self-tests
```

这只是作者侧的结构自查（字段名、组件/命令引用、能力门），**不校验** id 正则、版本门语义、网络策略、
路径包含性、UI 图标/页面文件；这些以宿主 `PackManifestParser`/导入器为准。

### 3.5 仓库自带校验工具（推荐）

仓库提供两个入口，共用同一套静态检查逻辑：`tools/pack-check.html`（单文件页面）与
`tools/pack-check.mjs`（Node CLI）。CLI 在运行时从 HTML 中提取 ZIP 阅读器、严格 manifest 校验、
单文件头解析与 JS 沙箱源码，因此两者对 manifest/组件文件的判定一致。它们都是**作者侧参考检查**，
最终仍以 App 导入器为准。另有 `docs/pack.schema.json` 作为 `pack.json` 的编辑器 JSON Schema
（正反 fixture 在 `docs/fixtures/pack-schema/`，与 pack-check 对表测试在 `tools/pack-schema.test.mjs`）。

对 manifest 解析成功的 ZIP，两个入口都会把**全部普通条目**（包括未被 manifest 引用的
资源）真实解压一遍，按声明大小做流式限额并校验实际输出长度与 CRC32；损坏的未引用资源或
“声明大小与实际输出不符”同样判为错误。这与 App 导入器的全量解包（`PackImporter` →
`PackZipArchive.extract`）一致，避免把未读取的数据呈现为已通过。

**HTML 页面**

- 用 Chrome/Edge 直接打开 `tools/pack-check.html`（双击或 `file://`）；页面不上传文件、不发起网络请求。
- 拖入或选择 `.zip`、`.pack`、`.js` 后，页面按「文件与格式 / ZIP 结构 / manifest 字段 / 组件与文件 /
  运行前检查」分组列出 通过/警告/错误/说明，并可在页内运行 manifest 声明的 `selfTests`。
- 若浏览器阻止 `file://` 页面创建 Worker，把页面放到本地静态服务器再打开：

  ```bash
  cd tools
  python -m http.server 8000
  # 浏览器打开 http://localhost:8000/pack-check.html
  ```

- 检查列表最多显示 2000 条；通过/警告/错误**计数与结论**使用完整统计，截断时会额外提示还有多少条
  错误/警告未在列表中展示。

**Node CLI**

```bash
node tools/pack-check.mjs sample-packs/demo-source-tools/demo-source-tools.zip
node tools/pack-check.mjs --json <包> [<包> ...]
node tools/pack-check.mjs --no-self-test <包>   # 只做静态检查，不运行声明的自检
node tools/pack-check.mjs --verbose <包>        # 人类可读输出中列出全部检查与更多日志
```

- 输入是**文件**：`.zip`、`.pack`、`.js`（单文件 JS 包，按文件头识别格式，扩展名只作提示）。
  **目录不是输入**——传入含 `pack.json` 的目录会以 `EISDIR: illegal operation on a directory`
  读文件失败并退出 1；ZIP 包请先按 §4 构建，单文件 JS 可直接传。
- `--json`：stdout 只含一个 JSON 对象，包含 `packages[].checks`（最多 2000 条）、完整
  `packages[].counts`、`checksTruncated`、`selfTests`、`boundaries` 与 `summary.exitCode`。
- 退出码：
  - `0`：静态检查无错误，且声明的 JS 自检通过；http/DEX/native 等离线不可验证项标为「未验证」，
    不计为失败；
  - `1`：静态检查有错误、自检失败/超时/跳过，或文件读取失败；
  - `2`：用法错误，或 `tools/pack-check.html` 无法加载。
- 列表超过 2000 条时只保留前 2000 条（错误/警告优先保留），但 `counts` 与退出码使用完整统计，
  不会因为列表截断把错误误报成通过。
- 回归用例：`node --test tools/pack-check.test.mjs`（覆盖“2000 条检查之后才出现的错误仍判失败”、
  未引用资源的损坏 DEFLATE/声明大小不符仍判失败，以及“包内 try/catch 吞掉原语失败仍判失败”的
  HTML 共用沙箱核心与 CLI 端到端断言）。
- 边界：
  - 本工具**不联网**。未声明 HTTP/network 时，包内 http 调用按运行时契约确定性失败
    `PERMISSION_DENIED`；已声明时标为「未验证」，不伪造响应。
  - 本工具**不设置、不模拟、不接受代理参数**；manifest 没有代理位，代理由宿主书源运行时选择，
    `PROXY_*` 运行时错误只能在 App 内按 `docs/pack-api.md` §3.1 验收。
  - DEX/native 只做静态文件头检查，不装载、不执行；绑定 DEX/native 的自检标为「未验证」。
  - JS 在浏览器 Worker 或 `node:vm` 中真实运行，二者都不是 Rhino 安全边界；通过本工具不代表
    App 会接受该包，导入仍以 App 校验为准。
  - 原语/权限失败与宿主一致**不可被包内 `try/catch` 吞掉**：App 以不可捕获的 `SandboxAbort`
    终止整次调用，工具记录首个失败并在组件初始化或命令结束时判失败；吞掉错误再返回正常值不会得到
    PASS，失败之后的原语调用也不会执行（无 KV/日志副作用）。
  - 工具显示的整文件 SHA-256 针对**原始文件字节**，与网络下载入口确认框里的
    “下载字节 SHA-256”同口径；App 确认框里的“内容 SHA-256”是按 `pack-content/v1`
    计算的内容树摘要，两者口径不同，见 §5 与 §8。

### 3.6 本地检查覆盖不到什么

- manifest 的语义校验（组件引用、能力门、路径包含性、UI 图标/页面存在性）由宿主导入器执行；
- JS 沙箱可用的全局对象与原语由宿主 Rhino 运行时决定，Node 通过不代表 Rhino 通过；Rhino 也不保证完整
  ES6+，`node --check` 能过的箭头函数/模板字符串等写法仍可能在设备上编译失败——按 §2.2 保持 ES5；
- DEX/native 的装载、ABI、memfd 行为必须用对应构建与设备验证；
- 自检、超时、配额、红牌展示只有 App 内才能验收。

---

## 4. 构建 ZIP（实际执行）

单文件 JS 包跳过本节：头块 + 正文的文件本身就是交付物，直接按 §3.5 校验、按 §5 导入。以下只针对 ZIP 包。

### 4.1 Windows PowerShell

在 `sample-packs/demo-source-tools/` 下执行：

```powershell
Compress-Archive -Path pack.json,main.js -DestinationPath demo-source-tools.zip -Force
```

### 4.2 Linux / macOS / Git Bash（有 `zip` 时）

```bash
cd sample-packs/demo-source-tools
zip -X demo-source-tools.zip pack.json main.js
```

### 4.3 校验

```bash
unzip -l sample-packs/demo-source-tools/demo-source-tools.zip
sha256sum sample-packs/demo-source-tools/demo-source-tools.zip
```

本教程交付时实际执行（PowerShell 构建）的输出：

```text
Archive:  demo-source-tools.zip
  Length      Date    Time    Name
---------  ---------- -----   ----
     2365  2026-11-28 22:52   pack.json
    12932  2026-11-28 23:22   main.js
---------                     -------
    15297                     2 files
ef230a75508458b1d0d9de743362da298ab6f12aba978b5c42b629dfde77139c *demo-source-tools.zip
```

这里的 `sha256sum` 是 **ZIP 原始字节**摘要，用于发布说明和深链 `sha256` 参数（§8）。网络/深链下载入口的确认框会把实际下载的字节摘要显示为“下载字节 SHA-256”，可与它核对；
它不会等于 App 确认框/安装记录中的“内容 SHA-256”——后者是 §5.2 描述、按 `pack-content/v1` 对目录内容计算的摘要，两者不要互相替代。

构建要点：

- `pack.json` 必须是 ZIP 根条目；不要打包成 `demo-source-tools/pack.json`；
- ZIP 条目名必须符合 `RelativePath`（`/` 分隔、无 `..`、无反斜杠、无盘符）；
- 导入器只支持 STORED/DEFLATE 两种压缩方法；
- 升级时改 `version` 与递增 `versionCode`，其余字段按需更新；权限变化会要求重新确认。

---

## 5. 在 App 导入（操作指引）

以下步骤需要先有一个包含扩展包框架的宿主构建（本教程交付时**未执行** Gradle 构建）。

1. 构建并安装宿主：

   ```bash
   cd legado
   ./gradlew :app:assembleAppDebug
   ```

   本仓库的工具链环境变量（JDK/SDK/Gradle 缓存位置）见工作区根 `AGENTS.md`。

2. 打开 **我的（底部导航）→ 其它设置 → 扩展包管理**（英文界面：**Me → Other settings → Extension packs**）。
3. 选择导入入口：
   - 右上角菜单 → **本地导入 (Import local)**，选择 `demo-source-tools.zip`（导入器接受 `.zip`/`.pack`/`.js`）；
   - 右上角菜单 → **网络导入 (Import from URL)**：输入 HTTPS 包地址，或 §8 的深链（`legado://`/`legado-ryz://`/`yuedu://` 的 `/import/pack`）。地址经受限下载器获取后进入确认框。纯 URL 不携带声明哈希；需要校验下载完整性时用含 `sha256` 的深链——该参数比对的是**原始下载字节**的 SHA-256（即 §4.3 `sha256sum` 的值），确认框会以“下载字节 SHA-256”展示同一口径的实际值，可与该参数/发布值核对；它与确认框里的“内容 SHA-256”（`pack-content/v1` 内容树摘要，见 §5.2）不是同一口径，两者不能互相替代；
   - 右上角菜单 → **粘贴导入 (Paste import)**：读取剪贴板中的同一类链接（HTTPS/深链/`content://`、`file://`），走同一下载/确认链路；剪贴板为空时只提示，不发请求；
   - 右上角菜单 → **扫码导入 (Scan QR code)**：扫描包含上述链接的二维码，结果走同一链路；
   - 右上角菜单 → **仅验证导入 (Validate only)**：选同一个包文件后执行与导入完全相同的 prepare 校验，逐项显示 通过/失败（含错误码）/未执行，随后立即丢弃暂存；不安装、不登记预览、不执行包代码。发布前建议先跑一遍，细节见 §5.1；
   - 右上角菜单 → **开发模式：本地文件夹直载 (Dev mode: load local folder)**：直接选择扩展包目录（`pack.json` 必须在该目录根下），App 把目录内容打成临时 ZIP 后汇入与“本地导入”完全相同的预览、确认与授权管线，用于作者联调；提交后在扩展包管理页存续期间于同进程内监听该目录，改 `main.js` 等文件即自动覆盖重载（包 id/权限变化需重新确认），目录 URI 不落盘。规则与边界见 §5.2；
   - 在文件管理器里用“打开方式”打开 `.pack`、`.pack.zip`、`.pack.js`，或把 ZIP 包/`.pack` 分享到 App。App 先按内容探测（ZIP 根条目 `pack.json`，或单文件第一个非空行 `// ==Pack==`），命中后进入扩展包确认框，不会把 `.pack.js` 当书源 JS 执行；
   - 点击作者发布的深链：`legado://import/pack?src=<HTTPS 包地址>`，可附加 `&sha256=<64 位十六进制>`。本 fork 另注册 `legado-ryz://import/pack?...`，与其它 Legado 构建并存时用它可避免抢 `legado` scheme。
4. 深链 / 分享 / 打开，以及管理页内的网络 / 粘贴 / 扫码 / 开发模式入口，都会先下载或读取文件（开发模式先把目录打成临时 ZIP），再弹出**同一个**导入确认对话框。核对：
   - 网络/深链/粘贴/扫码下载入口的**初始来源主机**与**重定向后的最终来源主机**；两者不同说明发生了跳转；
   - **下载字节 SHA-256**（下载器对实际写入缓存文件的字节计算，与 `sha256sum`/深链 `?sha256=` 同口径）与**内容 SHA-256**（`pack-content/v1` 内容树摘要）分栏展示，二者不能互相替代；
   - 包标识、名称、版本、`packLib`；
   - 能力与命令列表（`source:true` 会标注“书源可调用”）；
   - 网络策略（本包“无网络”）；
   - DEX/native 可信代码警告（本包没有）；
   - `network=open` 必须勾选同意才能安装（本包没有）；写工具默认不勾选。
5. 点“安装”。此阶段只发布 manifest 元数据，不执行包代码。
6. 回到列表：新导入的包提交后默认**已启用**（右侧开关为开、状态显示「已启用」/`Enabled`），一般无需再操作。
   只有你此前手动关过开关（升级会保留原开关状态），或列表显示已停用时，才需要打开右侧开关**启用**。
7. 首次被书源/自检/路由调用时才加载 `main.js`。

导入入口为本地文件（SAF）、本地文件夹（开发模式）、文件打开/分享、包链接（浏览器打开深链，或管理页内的网络/粘贴/扫码入口）几类；没有仓库索引或包签名校验。深链与管理页文本入口的下载仍会弹确认与授权对话框，不是无提示安装；默认只接受公网 HTTPS。目标为明文 HTTP 或解析到私网/环回/链路本地地址时，下载前必须由用户显式选择「局域网开发用途」（深链同样要确认，不能借宿主隐式访问）；公网明文一律拒绝。深链的发布与校验和用法见 §8，设备验收由仓库统一门禁执行。

### 5.1 仅验证不安装

**我的 → 其它设置 → 扩展包管理 → 右上角菜单 → 仅验证导入 (Validate only)**，选择 `.zip`/`.pack`/`.js` 后不会弹出安装确认框，而是直接展示校验报告。它复用正式导入的同一套 `prepareImport` 暂存/校验，因此报告呈现的导入校验结论与正式导入一致（注册冲突与运行期项目见下文）；区别只在收尾：

- 不登记预览 token、不写 `current.json`、不更新注册表，也不授权任何工具/路由；
- 校验结束后立即丢弃本次暂存（`.staging/<token>`）、输入临时文件（`.incoming/<token>.import`）、无内容的 `.incoming` 目录与包骨架；任一项清理失败会作为 `[IO_FAILED]` 红牌出现在报告的「丢弃暂存」项，而不是静默忽略。若校验在清理阶段被取消（没有报告可返回），本次全部清理失败会直接持久写入管理器的诊断存储（同样 `[IO_FAILED]` 红牌），不会随取消一起丢失；
- 报告逐项列出校验项，每项状态为 `通过` / `失败`（附 `[错误码] 说明`）/ `未执行`。导入器是 fail-fast 的：某个校验项失败后，尚未执行的项明确标为「未执行」，不会被省略或假装通过；manifest 解析器一次收集到的多个字段错误会全部列出，而不是只显示第一条。

报告覆盖（对照 `pack-spec`）：

| 校验项 | 覆盖内容 |
| --- | --- |
| 读取包体并检查大小上限 | 输入非空、单包 64 MiB 上限（§15） |
| 探测包格式 | 按内容判定 ZIP / 单文件 JS，文件名只是提示 |
| ZIP 结构、路径与限额 | 条目数/总解压/单文件上限、路径包含性、压缩方法、重复与符号链接条目 |
| 定位并读取 pack.json | 根条目存在、字节/字符上限、严格 UTF-8 |
| manifest JSON 与语义校验 | 严格 JSON、未知字段、`schemaVersion`、id/版本、`packLib` 版本门、能力门、network、components/commands/mcpTools/apiRoutes/selfTests/ttsEngines/ui/hooks/tasks/deviceProfile 交叉引用（§2–§13） |
| 单文件包头与 manifest | `// ==Pack==` 头、行数/字符上限、重复指令、空正文（§14） |
| 解包/写入暂存 | 实际字节与声明一致、目录/条目不冲突 |
| 声明的组件文件 | 组件路径存在且不越出包目录 |
| 声明的 UI 图标与页面 | 图标/页面路径存在、包含性、图标 ≤512 KB（§12） |
| 内容 SHA-256 | 按 `pack-content/v1` 计算的内容树摘要（覆盖 manifest 与全部组件文件），与提交时复算一致；不是 ZIP 文件字节摘要 |

不覆盖、也不能由该报告声称已验证的内容：JS 语法与 Rhino 沙箱行为、DEX/native 的装载与符号解析、设备 ABI 是否匹配、运行时超时/配额——这些仍需安装后由自检或首次调用验证（与 §3.6 的边界一致）；与已装包的工具/路由注册冲突由注册表在正式导入提交时判定，仅验证阶段不查询注册表。

### 5.2 开发模式：本地文件夹直载（作者联调）

**我的 → 其它设置 → 扩展包管理 → 右上角菜单 → 开发模式：本地文件夹直载 (Dev mode: load local folder)**，直接选择扩展包目录：系统文件夹选择器返回 `content://` 树，应用内文件夹选择与手动输入返回 `file://` 目录。所选目录的 `pack.json` 必须位于**根目录**（不是 `demo/pack.json` 这种多套一层）。App 会先把目录内容打包成缓存中的临时 ZIP，再走与“本地导入”**完全相同**的 `prepareImport` → 确认对话框 → 授权 → `commitImport` 管线；首次装载以及权限/包 id 变化时都必须确认，不执行包代码。提交成功后，在扩展包管理页存续期间，App 会在当前进程内持续监听该目录：包 id 与权限哈希不变时沿用上次授权自动覆盖提交（改 `main.js` 即生效、免打包），权限或包 id 变化则停止自动重载并要求重新确认。

规则与边界：

- **进入包的文件**：所选目录（含所有子目录）中的普通文件；`pack.json`、组件、UI 资源，以及未被 manifest 引用的文件都会进入包内容与内容哈希。空目录不进入包，也不影响 revision。
- **忽略项**：任意层级以 `.` 开头的条目（`.git`、`.DS_Store` 等）与 `__MACOSX` 不进入包，被忽略目录的整棵子树都不再遍历。其余不能作为 `RelativePath` 的路径（空格、非法字符、越界路径）、大小写歧义重复路径、符号链接会**直接红牌报错**，不会静默丢文件；符号链接判定所需的 canonical 路径解析失败也按不支持处理（fail-closed），不会继续跟随该条目；根目录缺少 `pack.json` 同样是红牌。
- **revision = 目录内容哈希**：确认框与安装记录里的“内容 SHA-256”就是按目录内被包含文件集计算的 `pack-content/v1` 摘要，覆盖 `pack.json` 与全部组件文件。同一份内容重复导入得到同一 revision；任一文件字节或相对路径变化都会得到新 revision（换行符、BOM、编码变化都算内容变化）。注意它不等于 §4.3 `sha256sum` 得到的 ZIP 文件字节摘要。
- **覆盖更新**：再次导入同一个包 `id` 的目录会覆盖已有安装——仍是同一个 `files/packs/<id>` 记录与同一个注册表条目，不会双注册；提交成功后旧 revision 代码目录被删除，启用状态等元数据保留。与普通导入一致，**没有 `versionCode` 比较**：降级也允许，确认框只显示“已安装版本 → 即将导入版本”，是否更新由作者/用户自行判断。
- **同管线启停/卸载**：提交后开发模式包与普通包没有区别，启停、写工具授权、自检、卸载都走既有管线；DEX/native 可信代码警告与 `network=open` 显式同意同样适用，开发模式不放宽任何授权。
- **进程内自动重载**：首次导入提交成功后，App 在当前进程内监听所选目录的被包含文件（约每 1.5 秒比对内容指纹，连续两次读到同一个新指纹才触发，避免编辑器写入中途重载）。组件或 manifest 变化会自动重新暂存，并在包 `id` 与权限哈希都不变时沿用上次授权的 grant 覆盖提交——不弹二次确认，但仍只登记元数据、不执行包代码。包 `id` 或权限哈希变化时不会自动提交：App 停止自动重载并要求重新走开发模式导入确认（权限变化会弹出既有确认框重新授权），不会静默扩权；写工具授权以宿主当前状态为准，不会被自动重载静默重置或继承：自动重载提交时在宿主写授权存储内与手动开关共用同一临界区原子迁移（读取旧安装的当前开关 → 撤销旧授权 → 按新安装重新播种），且提交期间新安装身份的发布对手动开关原子排序——迁移完成前开关仍解析并读写旧安装身份，迁移完成后才解析新安装，开关既不会落在新旧身份之间的缝隙里被当作旧授权撤销，也不会覆盖迁移结果——重载暂存/提交期间在管理页关闭或开启的写工具都保持用户设定的状态，当前安装未声明任何 MCP 工具时旧 grant 的工具授权整体作废。自动重载只对本次会话最后一次提交的那次安装有效（revision 与安装 epoch 都需匹配）：同一包 `id` 若被非开发模式导入（本地文件、网络、深链、粘贴、扫码）重新安装，即使内容相同，旧开发会话也立即失效、自动重载停止并提示重新导入，不能再用旧授权覆盖新安装。所选目录 URI 只保存在内存中，不落盘、不注册开机或系统级周期任务（会话存续期间只有一个进程内轮询线程）；退出扩展包管理页或进程结束即停止，需要跨进程继续时重新选择目录。
- **限额与位置**：沿用导入限额（ZIP ≤64 MiB、解压总量 ≤256 MiB、单文件 ≤64 MiB、条目数 ≤4096）。系统选择器会拒绝应用自身 `Android/data/<包名>` 下的目录，请把开发目录放在 Documents/Download 等用户目录，或使用应用内文件夹选择/手动输入。临时 ZIP 在预览结束后删除，不写入安装记录；删除失败会写入诊断日志，不再静默忽略。

---

## 6. 自检

1. 扩展包管理列表 → 条目右侧菜单 → **运行自检 (Run self-test)**；
2. 报告按 runId 展示用例状态、耗时、输出与诊断；
3. 演示包声明了两个用例：
   - `search-default`：以空参数调用 `search`，应 PASS；
   - `reviews-summary`：以空参数调用 `reviews`（默认 summary），应 PASS。
4. 菜单 → **查看自检报告 (View self-test report)** 可在不执行包代码的情况下重新读取最近一次报告。

自检的边界：

- 只执行 manifest `selfTests` 声明的命令，参数固定为空；不要写依赖外部参数的用例；
- PASS 只代表该命令在当次调用中成功返回；不代表所有命令、所有书源联动都可用；
- 失败/超时/返回非法会进诊断；红牌会使包标记 BROKEN，需要修复或重新导入；
- 自检与普通调用一样受懒加载、超时与 worker 队列约束；
- **自检/MCP/Web/UI/hooks/定时任务始终直连**：这些入口不经过书源调用桥，也不继承任何书源的代理；只有 `java.engineCall` 与 `pack://` 会携带宿主从书源动态头解析出的代理。不要用自检验证代理路径，代理只能在书源联动中按 §7.1 验收。

---

## 7. 联动用法

### 7.1 `java.engineCall`（同步取包结果）

书源规则 JS、JS 书源函数、订阅源规则 JS 都可以用（下面的 `key`/`page` 来自 JS 书源函数参数或
`AnalyzeUrl` 的 `@js:` 绑定；普通规则 JS 没有这两个绑定，请改用当前规则里实际存在的变量或常量）：

```js
var json = java.engineCall("demo-source-tools", "search",
    JSON.stringify({ keyword: key, page: page }));
var data = JSON.parse(json);
```

**放在哪里、怎么触发**：

- **JS 书源**：写在 `search(key, page)` 等函数体里，函数返回值就是书源结果；导入 JS 书源后搜索任意
  关键字即触发一次真实调用。完整写法见 `sample-packs/demo-sources/demo.engine-source.js` 的
  `search`/`getContent`。
- **规则书源**：写在已有可执行规则的 `@js:` 或 `<js>…</js>` 里（如 `ruleContent.content`）；规则字段
  要等一次抓取响应之后才执行，所以 `searchUrl` 本身必须是真实网址或 §7.3 的 `pack://`。触发时机跟随
  规则所在链路：搜索时宿主先请求 `searchUrl` 再把响应交给搜索规则；`ruleContent.content` 这类正文
  规则在打开章节、抓到正文后执行（其中都可调用 `engineCall`）。
  `sample-packs/demo-sources/demo.rule-source.json` 的 `ruleContent.content` 就是抓取正文后调用 `polish`。
- **`searchUrl` 的 `@js:` 必须返回可抓取 URL**：`AnalyzeUrl` 把求值结果当作下一次请求的地址。返回
  `engineCall` 的 HTML/JSON 文本不会成为响应体——它会被拼成 `bookSourceUrl` 下的相对路径（如
  `https://demo.invalid/...`）或原样当作 URL，请求通常以 `UnknownHost`/非法 URL 失败；`data:` 也不在
  字符串抓取出口的支持范围内（只用于字节/流出口）。要让包结果直接充当搜索/详情/目录的抓取响应，
  改用 §7.3 的 `pack://`。

契约（实现：`app/src/main/java/io/legado/app/help/pack/PackSourceBridge.kt`）：

- `arg` 必须是 JSON 字符串；空/省略表示 `null`；
- 返回值是包命令的 JSON 文本（`String?`），不是 Java 对象；
- 调用身份由宿主计算（`PackCaller.Source`），脚本不能伪造；
- 准入六层：非主线程、源身份、包状态、`source:true` 导出、`expectedRef`、JSON 参数；
- 包状态/权限/超时等失败是带 `[CODE]` 的异常文本：`PACK_NOT_FOUND`、`PACK_DISABLED`、
  `NEEDS_RESTART`、`PERMISSION_DENIED`、`TIMEOUT` 等；命令不存在、参数不是合法 JSON 等前置校验会直接
  抛 `IllegalArgumentException`/`IllegalStateException`，同样不会静默返回空；
- 不向包传递书源 Cookie 或请求头；
- **不能在主线程调用**；规则引擎/JS 书源都在后台线程执行，正常用法不受影响。

**网络（代理）边界**（完整契约与事件字段见 `docs/pack-api.md` §3.1）：

- 书源入口的每次 `engineCall` 携带调用级网络旁载。经过 `AnalyzeUrl` 的请求在构造期求值请求头规则一次；`AnalyzeUrl` 内的 `engineCall` 与 `pack://` 复用同一 `proxy`/`dnsIp` 快照，其他源入口（如 JS 书源函数）在六层准入后按当前书源 `getHeaderMap(false)` 求值一次，只消费精确小写 `proxy` 键。
- `proxy` 支持 `http://`、`socks4://`、`socks5://`（可带 userinfo），与 URL 选项 `dnsIp` 互斥；格式非法或互斥冲突＝`PROXY_INVALID_CONFIG`。`proxy` 头不会发往目标站。
- **包不能自填 `Proxy-Authorization`**：JS 请求头与 DEX `PackContext.http` 两路都会以 `INVALID_REQUEST` 拒绝（大小写不敏感），认证头只由宿主在 407 时产生；包也不能读取、指定或探测当前代理。
- **动态头重入**：请求头规则（含 `@js` 动态头）执行期间再调 `engineCall` 会命中护栏——纯 crypto/KV/log 命令仍成功，真正发 HTTP 时显式 `PROXY_CONTEXT_UNAVAILABLE`，不递归求值、不回落直连。
- 代理错误码均红牌：`PROXY_INVALID_CONFIG`、`PROXY_CONTEXT_UNAVAILABLE`、`PROXY_UNAVAILABLE`、`PROXY_AUTH_FAILED`、`PROXY_CONNECT_FAILED`、`PROXY_CLIENT_LIMIT`。
- MCP/Web/自检/UI/hooks/定时任务不经过书源代码，始终 `Direct`。依赖代理的联动必须使用文档精确最低版本的新宿主（见 `docs/pack-api.md` §3.1 版本边界）；更早宿主可能按旧行为直连，不能把直连成功当代理成功。

示例：`sample-packs/demo-sources/demo.engine-source.js` 的 `search` / `getContent` / 段评函数；
`sample-packs/demo-sources/demo.rule-source.json` 的正文加工规则。

### 7.2 `requiredPacks`（书源依赖声明）

只有**书源**（`BookSource`）有这个可选字段：

```json
{
  "bookSourceUrl": "https://demo.invalid/demo-rule-source",
  "bookSourceName": "离线示范·规则书源",
  "requiredPacks": ["demo-source-tools"]
}
```

- 导入时只提示“未安装/已禁用/需重启/id 非法”，**不阻断导入**；
- 运行时 `engineCall` 报 `[PACK_NOT_FOUND]` 时，如果当前书源声明了该包，错误文本会附加安装指引；
- 订阅源/HTTP TTS 没有该字段，错误文本与旧版一致；
- JS 书源的 `config.requiredPacks` 同样生效（JS 源导入后也是 `BookSource`）；
- 它只是提示与错误增强，不是访问控制；真正的准入仍是包状态 + `source:true`。

### 7.3 `pack://` 路由（把包结果当抓取响应）

开启 **我的 → 其它设置 → 「pack:// 路由」 (pack:// URL routing)**（默认关闭）后，书源/订阅源可以把抓取 URL 写成：

```text
pack://<包id>/<命令>?arg=<URL 编码的 JSON>
```

示例（规则书源的搜索）：

```json
"searchUrl": "@js:'pack://demo-source-tools/search?arg=' + encodeURIComponent(JSON.stringify({keyword:key,page:page}))"
```

要点：

- `@js:` 在 URL 分析阶段执行，`key`/`page` 是既有绑定；用 `encodeURIComponent` 编码 JSON，避免 `,{`
  被当成 UrlOption 后缀；
- 解析只接受 `<包id>/<命令>` 两段路径；只允许一个 `arg=`；`#`、非法百分号/UTF-8 都是
  `[PACK_ROUTE_INVALID]`；
- 与 `engineCall` 共用同一准入链与 `source:true` 导出声明；不传 Cookie/请求头；
- 代理与 `engineCall` 相同：复用 `AnalyzeUrl` 构造期已求值的 `proxy`/`dnsIp` 快照，不重跑请求头规则，因此同一源页面的代理语义与普通请求一致（见 §7.1）；
- 返回的 JSON 文本作为响应体进入既有规则链；规则链里的 baseUrl 是 `http://localhost/`；
- **只支持文本出口**：封面/图片/音频/上传/字节流会得到 `[PACK_ROUTE_TEXT_ONLY]`，不回落 OkHttp；
- 总开关关闭时 `AnalyzeUrl` 走原路径，书源行为与未引入该 scheme 前一致；
- 错误码：`[PACK_ROUTE_DISABLED]`、`[PACK_ROUTE_INVALID]`、`[PACK_ROUTE_TEXT_ONLY]`，其余复用
  `engineCall` 的错误码。

示例：`demo.rule-source.json` 的搜索/详情/目录/段评，`demo.rss-source.json` 的列表与文章链接。

### 7.4 `ui` 挂载

manifest：

```json
"capabilities": ["UI"],
"ui": {
  "buttons": [{ "id": "demo_button", "title": "演示按钮", "command": "ui_button" }],
  "bars":    [{ "id": "demo_bar", "title": "演示栏", "command": "ui_bar" }],
  "pages":   [{ "id": "demo_page", "title": "演示页", "command": "ui_page" }]
}
```

- 每类 ≤16 项；`id` 跨类唯一；`title` ≤256；命令必须已声明；
  **`id` 为 `[a-z][a-z0-9_-]{0,63}`**（不以 `_`/`-` 结尾，不含点号等分隔符）；
- `buttons` 收到 `{}`，可返回 `{"message":"..."}`；`bars` 返回
  `{"entries":[{"title":"...","page":"<同包 ui.pages id>"}]}`；
- `pages` 两种模式：`command` 表单页（`{"action":"schema"}` / `{"action":"submit","values":{...}}`）
  或 `path` 包内 HTML（WebView 打开，外网/越界 file 请求被拦截）；
- 声明只是元数据，不授予权限；卸载/停用随注册快照撤销；陈旧引用在准入阶段失败；
- `ui.icons` 在扩展包管理列表行渲染（每包展示声明的第一个图标）：文件必须为
  `png`/`webp`/`jpg`、≤512 KB，且**任一边 ≤512 px**——像素尺寸在显示前由宿主
  校验（`PackUiMounts.MAX_ICON_DIMENSION_PX`），超限/缺失/不可解码会在状态行
  以红牌文本呈现，图标不显示。

完整命令协议见 `docs/pack-api.md` §11。

样例：`sample-packs/demo-account-pool/` 按 F6-01 能力核实补声明了 `ui.pages`（`accounts-page` 表单页命令 `accounts`，数据存包自身 KV 键 `accounts`；`accounts-guide` 静态 WebView 页 `page/accounts.html`），演示"框架提供能力、扩展包自建账号实体与管理页"，不要求框架预置账号模型；核实结论与五项能力证据见 `.zcode/批九-F6-01-能力核实-2026-12-19.md`。

### 7.5 `ttsEngines`（朗读引擎）

manifest：

```json
"capabilities": ["TTS"],
"ttsEngines": [{ "name": "demo-tts", "command": "tts_speak", "description": "演示引擎" }]
```

- 命令必须已在 `commands` 中声明，不需要 `source:true`；
- 选择值为 `pack:<packId>:<engineName>`，出现在朗读引擎选择列表；
- 命令收到 `{"text":"...","speechRate":<整数>}`；
- 必须且只能返回 `{"audioBase64":"..."}` 或 `{"file":"<包内 data/ 相对路径>"}`，可选 `format`；
- JS 包只能用 `audioBase64`，受 1,048,576 字符 JSON 上限约束（约 786 KiB 音频），长段需切分；
- `file` 仅 DEX/native 等能写 `data/` 的运行时可用，路径越界/不存在/超 16 MiB 都是红牌；
- 单段超时按 30s 硬上限申请，worker 队列容量为 1，宿主按段串行调用；
- 失败会红牌并暂停朗读，**不会**静默回落系统 TTS。

完整契约见 `docs/pack-api.md` §6。

### 7.6 `hooks`（内容净化挂点）

manifest：

```json
"capabilities": ["CONTENT_HOOK"],
"hooks": [{ "name": "demo-clean", "command": "content_hook", "description": "演示净化" }]
```

- 每个包最多 8 个 hook，名字唯一，命令必须已声明；不需要 `source:true`；
- 声明进入 `PackPermissionSet.digest()`（按 `name:command` 对）：升级时新增/改名/改指向会改变权限摘要，
  用户需要重新确认，包不能在确认后悄悄加挂点；
- 宿主在**阅读链路**的净化阶段调用：`ContentProcessor.getContent` 的替换规则链与 HTML 占位还原之后、
  标题重加与分段之前；hook 看到的是已去重复标题、已重分段、已简繁转换、`adaptSpecialStyle` 开启时
  含还原 HTML 片段的纯文本；只作用于 `ReadBook.processChapterContent`，不进入章节缓存写回、导出、
  Web 正文、搜索文本与编辑正文，hook 输出永不落盘；
- 调用身份 `PackCaller.Host` + `DirectCommand`，入参 `{"content":"<当章正文>"}`，返回必须是
  `{"content":"<处理后正文>"}`（非空字符串）；
- 串行顺序：包按 id 稳定排序，包内 hook 按声明顺序；前一个输出是后一个输入；
- 状态：ENABLED 与 BROKEN 参与（成功即自愈），DISABLED/NEEDS_RESTART 跳过；没有任何包声明 hook 时
  返回 `null`，`getContent` 与原版行为一致；
- 失败＝红牌：诊断进日志并 toast，正文保留该次调用前的文本，后续包继续，不把错误文本写进正文；
- 入参/返回受 1,048,576 字符 JSON 上限约束（含 JSON 转义）：入参超长时该 hook 不执行并报
  `IMPORT_LIMIT_EXCEEDED`，返回非法/超长按红牌处理；
- 超时：单次默认 10s、硬上限 30s；worker 队列容量为 1，与同包其他调用串行；
- 注意：hook 对**所有书籍**的阅读正文生效（没有按书源过滤的字段），启用前请确认这是你想要的行为。

完整命令契约见 `docs/pack-api.md` §12。

状态说明：本工作树中 `app/src/main/java/io/legado/app/help/pack/PackContentHook.kt`、
`ContentProcessor.kt` 的 `contentHook` 参数与 `ReadBook.kt` 的调用点均已落码；本批**未运行**构建与测试。
演示包**没有**声明 hooks，避免安装后影响所有书籍正文。

### 7.7 联动方式怎么选

| 需求 | 用法 |
| --- | --- |
| 规则/JS 里同步取一段结构化数据 | `java.engineCall` |
| 让包结果直接作为一次抓取响应（搜索页、详情页、目录、段评页、RSS 列表） | `pack://` |
| 声明书源依赖、改善缺包提示 | `requiredPacks` |
| 阅读菜单按钮、发现页栏、设置里的扩展页面 | `ui` |
| 让包提供朗读引擎 | `ttsEngines` |
| 对阅读正文做统一净化 | `hooks` |

### 7.8 书源＋包联动端到端

本节把「一个纯离线包 + 两个示例书源」从导入到阅读完整串起来：先导入包并运行自检，再分别用
JS 书源的 `java.engineCall` 路径与规则书源的 `pack://` 路径搜索、看详情、读目录与正文、打开段评，
最后演示停用/缺包时的显式失败与恢复。全程不依赖任何外站。固定使用仓库自带样例：

- 包：`sample-packs/demo-source-tools/demo-source-tools.zip`（包 id `demo-source-tools`，未声明网络）
- JS 书源：`sample-packs/demo-sources/demo.engine-source.js`（搜索/详情/目录/正文/段评全部经
  `java.engineCall`，**不需要** pack:// 开关）
- 规则书源：`sample-packs/demo-sources/demo.rule-source.json`（搜索/详情/目录/段评走 `pack://`，
  正文加工走 `java.engineCall`，**需要** pack:// 开关）

> 本节给出的界面文本来自一次真实设备演练（环境与边界见 §7.8.11）。实际界面跟随宿主语言：
> 中文界面显示中文，英文界面显示英文；下文以「中文（English）」并列给出本次实测文案。
> 自检耗时、runId、来源数等每次运行都会变化，示例值仅用于对照字段。

#### 7.8.1 准备包文件

按 §4 构建或直接使用仓库里的成品 ZIP：

```bash
sha256sum sample-packs/demo-source-tools/demo-source-tools.zip
# ef230a75508458b1d0d9de743362da298ab6f12aba978b5c42b629dfde77139c
```

`sha256sum` 是 ZIP 原始字节摘要，用于发布/深链核对；导入确认框里的 `Content SHA-256`
是 `pack-content/v1` 内容树摘要，本次为
`a5b3903116429ffa2ec1427586aa1ce8a6e7adcaafac22efc7dde1ae4169fc57`，两者口径不同，不能互相替代（§4.3、§5）。

#### 7.8.2 在 App 内导入包并核对确认框

1. **我的（Me）→ 其它设置（Other settings）→ 扩展包管理（Extension packs）**；
2. 右上角菜单（More options）→ **本地导入（Import local）**；
3. 选择器里选 **应用内文件选择器（App file picker）→ Download → `demo-source-tools.zip` → OK**
   （也可以走系统文件选择器；本次演练用应用内选择器）；
4. 确认框实测标题为 **导入扩展包（Import pack）**，首行为 **全新安装（Fresh install）**，并列出：

   ```text
   名称（Name）: 演示书源工具箱
   包标识（Pack id）: demo-source-tools
   版本（Version）: 1.0.0 (versionCode 1)
   作者（Author）: Legado Pack Samples
   说明（Description）: 纯离线示范包：……
   框架版本门（packLib gate）: >=1.0.0 <2.0.0
   组件（Components）: JS main: main.js
   能力（Capabilities）: source_commands, self_test
   网络（Network）: 无网络(未声明即全部拒绝) / No network (undeclared means deny all)
   命令（Commands）: search / book / chapters / chapter / polish / feed / article / reviews -> main
                    （每行带“书源可调用 / callable from book sources”）
   自检用例（Self-tests）: search-default, reviews-summary
   内容 SHA-256（Content SHA-256）: a5b3903116429ffa2ec1427586aa1ce8a6e7adcaafac22efc7dde1ae4169fc57
   ```

   本包没有网络勾选框，也没有 DEX/native 可信代码警告；如果你看到一个包出现
   `网络=开放网络` 勾选框或可信代码红字，说明它确实声明了对应能力，按 §5 的授权规则处理；
5. 点 **安装（Install）**。回到列表后该包默认已启用，条目显示
   **演示书源工具箱 / demo-source-tools · 已启用（Enabled）**。

**边界**：这一步只校验并登记 manifest 元数据，不执行 `main.js`。包代码要到自检或第一次被书源/路由
调用时才加载。因此“导入成功”不等于“JS 已经能跑”；要验证运行期，继续做 §7.8.3。

#### 7.8.3 运行自检（第一次真正执行包代码）

1. 扩展包管理列表 → `demo-source-tools` 条目右侧菜单（More menu）→ **运行自检（Run self-test）**；
2. 报告（Self-test report）实测字段：

   ```text
   Run id: 000001a25b5e4f63-d855e282e0c2c015
   Pack id: demo-source-tools
   Started: … Finished: …
   2 cases, 2 passed

   search-default: PASS (976 ms)
   reviews-summary: PASS (17 ms)
   Elapsed: 993 ms
   ```

- 两个用例都 PASS，说明 `main.js` 已能在设备上编译执行，且空参数下的 `search`、`reviews` 正常返回；
- 自检固定用空参数调用 manifest 声明的命令，不覆盖书源联动；联动仍要按后面步骤实测；
- 自检失败/超时/红牌会留在报告与诊断里，不会静默变成成功（§6）。

#### 7.8.4 导入两个示例书源

1. **我的（Me）→ 书源管理（Sources management）**；
2. 右上角菜单 → **本地导入（Import local）** → 应用内文件选择器 → Download；
3. 选 `demo.engine-source.js` → 导入对话框标题 **导入书源（Import book sources）**，列表行为
   **离线示范·JS 书源**（状态 `New`，已勾选）→ **OK（确认）**；
4. 再选 `demo.rule-source.json` → 列表行为 **离线示范·规则书源**（状态 `New`）→ **OK**。

包已安装并启用时，这两个导入对话框不会出现缺少扩展包提示。若包未安装/未启用，导入行会显示
§7.2 的 `缺少扩展包 …` / `扩展包 … 未启用` 提示，并允许点进扩展包管理处理；它不阻断导入，
但运行时会失败（见 §7.8.9）。

#### 7.8.5 规则书源先打开 pack:// 路由

**我的（Me）→ 其它设置（Other settings）→ pack:// 路由（pack:// URL routing）**。

- 默认关闭（开关未选中）；这是全开关，关闭时 `pack://` 不被识别；
- 规则书源需要把它打开（切换开关为选中状态；摘要文案不随开关变化）；JS 书源不需要；
- 打开后回书源管理/搜索页即可，不需要重启进程（本次演练实测即改即生效）。

#### 7.8.6 搜索「离线山海志」

1. 书架页点搜索图标，输入 **`离线山海志`**，提交；
2. 默认会搜索所有启用书源；两个示例源会各返回同一本演示书，宿主会合并成一个结果、
   来源数为 2。要分别核对两路，打开搜索页右上角菜单 →
   **多分组/书源（Multi-group / book source）→ 书源（Book sources）→ 只勾选一个示例源 → OK**。

JS 源（engineCall 路径）预期结果文本：

```text
离线山海志
Author: 演示作者
12000    示例    离线
Description: 一本完全由扩展包提供数据的离线演示书，用于验证 engineCall 与 pack:// 联动。
```

规则源（pack:// 路径）预期结果文本：

```text
离线山海志
Author: 演示作者
1.2万字    示例    离线
Latest: 第 3 章 归途
Description: 一本完全由扩展包提供数据的离线演示书，用于验证 engineCall 与 pack:// 联动。
```

单源搜索时右上角来源数为 `1`；两源同时搜索时同一本书合并显示、来源数为 `2`。两个示例源在
`bookUrl`/`tocUrl` 里带不同的 `source` 标记（`engine` / `rule`，见 `main.js` 的 `withSource`），
因此可以并存而不共用同一 `bookUrl` 主键；搜索页按书名/作者合并展示，详情与目录仍按各自来源的 URL 打开。

若规则源搜索在此步骤直接为空、并弹出
**搜索结果为空 / 离线示范·规则书源分组搜索结果为空，是否切换到全部分组？**，
先检查 §7.8.5 的 pack:// 开关是否已打开。

#### 7.8.7 详情 → 目录 → 正文

点搜索结果进入详情页，预期可见：

```text
书籍信息 / Book information
离线山海志
Author: 演示作者
Origin: 离线示范·JS 书源        （规则源为：Origin: 离线示范·规则书源）
Latest: 第 3 章 归途
Chapters: 第 1 章 离线开场
一本完全由扩展包提供数据的离线演示书，用于验证 engineCall 与 pack:// 联动。
[加入书架 / Add to Bookshelf]  [阅读 / Read]
```

点 **查看目录（View Chapters）**，预期三章：`第 1 章 离线开场`、`第 2 章 包内路由`、`第 3 章 归途`。
打开第 1 章，正文应包含三段固定文字与一行加工标记：

```text
这是《离线山海志》的第一段。正文不来自任何网站，而是由扩展包 demo-source-tools 直接返回。
第二段用于演示正文加工：扩展包把每一段包进 p 标签，并追加一行加工标记。
第三段用于挂载段评：阅读器会在有评论的段落旁显示评论入口。
（示例正文由扩展包 demo-source-tools 离线加工）
```

两路的差异（实测）：

- **JS 书源**：`getContent` 直接返回包 `polish` 生成的 HTML 字符串，阅读器按文本显示，
  `<p>`、`<hr>` 标签会原样出现在正文里；
- **规则书源**：`ruleContent.content` 的 `<js>` 解析 HTML 后再交给阅读器，标签不显示，正文为干净分段文本。

**首次打开章节的已知限制**：本次演练在 JS 源和规则源上各遇到一次

```text
获取正文失败
[INVALID_REQUEST] pack worker queue is full or closed
```

退出阅读页再进入同一章（或长按顶部刷新 → 刷新全部章节）后恢复正常。这与每个包只有一个
串行 worker、队列容量为 1，而阅读页可能同时发起正文与段评统计请求有关；遇到该错误时重试即可，
框架不会把失败静默显示成空正文。

#### 7.8.8 可选段评

阅读页第 1、2 段旁应出现段评计数气泡（本次实测为 `2` 和 `1`）。点第 1 段的 `2` 气泡，预期弹出：

```text
Total 2 comments
读者甲  置顶
第一段写得很稳，离线也能有段评。
2026-11-28 10:00        点赞 3
读者乙  回复
回复 读者甲：同意，第二段也不错。
读者丙
演示数据结束，期待下一章。
```

JS 源的 `getReviewSummary`/`getReviewDetail` 走 `java.engineCall`；规则源的 `ruleReview` 走
`reviewSummaryUrl`/`reviewDetailUrl` 的 `pack://` 路由。两路本次都走通；段评是固定演示数据
（`main.js` 的 `reviews` 不按章节区分），所有章节共用同一批内容。气泡较小，点击时需要对准计数框。

#### 7.8.9 停用 / 缺包：显式失败与恢复

**停用包**：扩展包管理 → 把 `demo-source-tools` 开关关掉，条目显示
**demo-source-tools · 已停用（Disabled）**。回到阅读页，长按顶部 **刷新（Refresh）→
刷新全部章节（Refresh all chapters）**，正文区应显示：

```text
获取正文失败
[PACK_DISABLED] 扩展包 demo-source-tools 未启用
```

**卸载包**：条目菜单 → **卸载（Uninstall）** → 确认。卸载报告应显示
`Pack id: demo-source-tools / Clean uninstall: no residual paths, no resident code, no restart required`
（**卸载干净：无残留路径、无驻留代码、无需重启**）。再次刷新全部章节，正文区应显示：

```text
获取正文失败
[PACK_NOT_FOUND] 扩展包 demo-source-tools 未安装；当前书源已在 requiredPacks 中声明该包，请到「设置 → 扩展包管理」安装后重试
```

这条 `requiredPacks` 安装指引来自书源的 `requiredPacks: ["demo-source-tools"]`（§7.2）；
按 §7.2 的说明，没有声明依赖的普通书源只会得到 `[PACK_NOT_FOUND]`（不带这段安装指引）。

**恢复**：重新导入同一个 ZIP（确认框仍显示 `全新安装 / Fresh install` 和同一内容 SHA-256），
安装后条目恢复 **已启用（Enabled）**；再刷新全部章节，正文应恢复为 §7.8.7 的三段文字与加工标记。

**清理**：演练结束后只撤本次新增的数据：

- 我的 → 其它设置 → pack:// 路由：恢复默认关闭；
- 书源管理：多选两个演示书源 → 删除（不要动设备上原有的书源）；
- 扩展包管理：卸载本次导入的 `demo-source-tools`（若该包是设备上原本就有的，不要卸载它，
  只去掉本次新增的依赖）；卸载报告应显示无残留；
- 删除推入设备的 ZIP/JS 演示文件与本次产生的临时截图/导出；
- 不要卸载 App、不要清用户数据；阅读记录/搜索历史等由宿主自身管理，需要时按 App 内入口清理。

**pack:// 开关关闭时（规则源）**：搜索会以“搜索结果为空”收尾；刷新正文则显示
`获取正文失败 / Expected URL scheme 'http' or 'https' but was 'pack'`（开关关闭时 `pack://`
按普通 URL 处理）。这进一步说明规则源依赖 §7.8.5 的开关，而 JS 源不依赖。

#### 7.8.10 新原语的能力探测（作者侧降级范式）

框架对未声明/不支持的能力保持 fail-loud：旧宿主没有某个新原语时，直接调用会以缺函数/`PACK_*`
错误失败，不会静默换成别的算法。作者如果想给用户更友好的提示，应在**调用前**用 `typeof` 探测，
探测失败就明确提示“宿主过旧，请升级”，而不是把真正的原语失败吞掉：

```js
// 以本批新增的 __packApi.cryptoDecipher 为例：先探测，再决定是否调用。
function requireCryptoDecipher() {
    var decipher = typeof __packApi.cryptoDecipher === "function"
        ? __packApi.cryptoDecipher
        : null;
    if (decipher === null) {
        // 旧宿主：给出可执行的升级提示；不要回落到 cryptoCipher 或其它算法冒充解密。
        throw new Error("当前宿主版本过旧，缺少 __packApi.cryptoDecipher；请升级 Legado 后再使用该功能");
    }
    return decipher;
}

var decipher = requireCryptoDecipher();
var plainBase64 = decipher(spec, keyBase64, ivBase64OrNull, cipherBase64);
```

要点：

- `typeof` 探测只用于“宿主有没有这个函数”，不改变框架的 fail-loud 语义；探测到缺函数时由作者
  给出明确提示或抛错，不能静默返回空/假数据；
- 不要用 `try/catch` 把原语执行失败（权限、参数、取消等）吞成成功；宿主对沙箱原语失败使用不可
  捕获的终止路径（§3.5、`docs/pack-api.md`）；
- 新原语的精确签名、编码、最低宿主版本与错误码以 `docs/pack-api.md` 为准；本示例只演示探测写法。
  **本次设备演练所用 Release 38547 构建早于本批实现，演练中没有执行该示例（未在设备上验证
  旧宿主行为）**，不能据此宣称旧宿主已验证。

#### 7.8.11 本次演练的执行记录与边界

实际执行（2026-12-09，`emulator-5554`，Release `3.26120900` / versionCode 38547）：

- `demo-source-tools.zip` SHA-256 `ef230a75508458b1d0d9de743362da298ab6f12aba978b5c42b629dfde77139c`；
  内容 SHA-256 `a5b3903116429ffa2ec1427586aa1ce8a6e7adcaafac22efc7dde1ae4169fc57`；
  `demo.engine-source.js` SHA-256 `90bab1655ac59948a4eae439d99d965f38095816e0df956123b347165a0dd605`；
  `demo.rule-source.json` SHA-256 `5d1d0b35d3d6431b78f8848b03d748e4951687380ad0bdecce3a4cb889bf1d1c`；
- 导入/启用、自检 2/2 PASS、两个书源导入、pack:// 开关、两路搜索→详情→目录→正文、两路段评、
  停用 `[PACK_DISABLED]`、卸载 `[PACK_NOT_FOUND]` 与重新安装恢复均按上文走通；
- 首次打开章节的 `pack worker queue is full or closed` 为实测限制，已在 §7.8.7 写明重试方式；
- JS 源正文的 HTML 标签原样显示为本次 Release 的实测现象；规则源正文为解析后的干净文本。

未执行/未验证：

- `cryptoDecipher` 设备调用（演练所用 Release 38547 早于本批实现，见 §7.8.10）；
- `network=open` 同意框、DEX/native、UI/TTS/hooks/定时任务等其他联动；
- Gradle 构建、单测、lint、门禁；本节只覆盖 P1-4 教程的两条书源联动路径。

开发侧原始 dump/截图与逐步骤记录保存在仓库 `.zcode/batch7-source-tutorial/`（不属于发布物）。

---

## 8. 发布链接

当前版本没有仓库索引，也没有包签名校验。发布链接有两种用法：**分发文件**，或提供经 App 内受限下载器的**深链导入**。

1. 递增 `versionCode`，重新构建 ZIP；
2. 计算 **ZIP 原始字节**的 SHA-256（与深链 `sha256` 参数同一口径）：

   ```bash
   sha256sum demo-source-tools.zip
   ```

3. 把 ZIP 上传到稳定地址（例如 GitHub Releases 的 release asset、对象存储或静态站点）；
4. 在发布说明里给出：
   - 直接下载链接；
   - ZIP 原始字节的 SHA-256（供深链 `sha256` 参数或用户手动校验下载文件）；
   - `id`、`version`、`versionCode`、`packLib`；
   - 能力/网络/是否含 DEX/native；
   - 导入步骤与依赖（如“需先开启 pack:// 路由”）；
5. （可选）给出一条深链，让使用者在浏览器或笔记里直接打开：

   ```text
   legado://import/pack?src=https%3A%2F%2Fexample.com%2Fdemo-source-tools.zip&sha256=<64 位十六进制>
   legado-ryz://import/pack?src=https%3A%2F%2Fexample.com%2Fdemo-source-tools.zip&sha256=<64 位十六进制>
   ```

   - `src` 默认必须是公网 HTTPS 包地址；本地/局域网联调时，明文 HTTP 或解析到私网/环回地址的链接会在下载前弹出「局域网开发用途」确认（展示解析后的真实地址，明文另附窃听/篡改风险提示），未确认不发出任何下载请求；深链与网络/粘贴/扫码入口走同一确认，不会隐式访问局域网服务；
   - `sha256` 可选，提供后下载器会与**下载的原始字节**比对，不符即拒绝且不保留缓存文件；
     它对应上面的 `sha256sum` 值；确认框的“下载字节 SHA-256”也是同一口径，可对照该参数；
     而“内容 SHA-256”是 `pack-content/v1` 内容树摘要，口径不同，不能拿来核对这个参数或发布值；
   - 下载受连接/读取/总时限、重定向逐跳校验、流式 64 MiB 上限约束，不经过书源的全局 HTTP 客户端；每一跳都会重新解析目标真实地址：HTTPS→HTTP 降级一律拒绝；公网来源不得重定向到私网/环回地址（即使目标仍是 HTTPS，也不因本次已确认局域网用途而放行），远端源不能把请求引向本机服务；实际连接只使用校验过的解析结果，避免 DNS 重绑定；
   - 下载完成后仍会弹出确认与授权对话框，不会绕过安装确认；
   - `legado-ryz` 是本 fork 专用 scheme；只注册 `/import/pack`，与 `legado`/`yuedu` 既有入口互不影响。
6. 使用者也可以下载文件后走 §5 的本地导入、分享或“打开方式”；或把上面的 HTTPS 地址/深链粘贴、扫码到**扩展包管理 → 网络导入/粘贴导入/扫码导入**，效果与打开深链相同（都进入受限下载与同一个确认框）。

建议：

- 同时发布源码（`pack.json` + 脚本/DEX 源码），便于审查；
- 含 DEX/native 的包必须明确写“进程内可信代码，无同等沙箱隔离”；
- 升级保持同一个 `id`，`versionCode` 单调递增；权限变化会让用户重新确认；
- 不要声称链接“一键安装”——链接会下载并弹出确认，用户仍需核对权限并点安装；
- 不要声称有签名/仓库信任链——当前代码没有这些机制；`sha256` 只校验下载内容与发布值一致，来源仍需发布者与使用者自行确认。

---

## 9. 常见错误与排查

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| `MANIFEST_INVALID`，指向未知字段 | manifest 写了当前版本不支持的字段（如拼错的 `hook`/`ui` 子字段） | 对照 `docs/pack-spec.md` 字段表；未知字段一律删除 |
| `MANIFEST_INVALID`，`$.network.tlsPolicy` | `tlsPolicy` 大写（如 `Modern`）、拼写错误或非字符串；或 JSON 重复键 | 只写小写 `modern` / `compatible` / `restricted` 且每键一次；`docs/pack.schema.json` 可辅助编辑器检查 |
| `MANIFEST_INVALID`，`header.line*` 含 `networkTls` | `@networkTls` 值大写/非法、为空或重复头行 | 独立写一行 `// @networkTls modern`（或 `compatible`/`restricted`），只写一次，不要塞进 `@network` |
| `IO_FAILED`（`path=http`、`http.failed`），仅 `restricted` 档 | `network.tlsPolicy=restricted` 拒绝包内明文 HTTP（含回环/局域网） | 改用 HTTPS；确需明文改 `modern`/`compatible` 或不设档位（`restricted` 是有意收紧） |
| `[PERMISSION_DENIED]` + 诊断 `http.redirect` | HTTPS 响应重定向到 `http` 目标（逐跳拒绝，回环/局域网无例外） | 把入口与重定向目标都改为 HTTPS；确需明文时只能由包自己显式发起初始 `http` 请求，不能依靠 HTTPS 站点重定向回明文 |
| `MANIFEST_INVALID`，能力门 | 用了 `source:true`/`selfTests`/`ttsEngines`/`ui`/`hooks`/`tasks` 但没声明对应能力 | 补 `SOURCE_COMMANDS`/`SELF_TEST`/`TTS`/`UI`/`CONTENT_HOOK`/`SCHEDULER` |
| `PACKLIB_INCOMPATIBLE` | `packLib` 与宿主框架版本不匹配 | 改为 `">=1.0.0 <2.0.0"` 或按宿主版本调整 |
| `PACK_NOT_FOUND` | 包未安装，或 id 写错 | 安装包；书源可加 `requiredPacks` 获得安装指引 |
| `PACK_DISABLED` / `NEEDS_RESTART` | 包被停用/需重启 | 启用；必要时重启进程 |
| `PERMISSION_DENIED` | 命令没有 `source:true`，或书源调了未导出命令 | 在 manifest 命令上加 `"source": true` 并声明 `SOURCE_COMMANDS` |
| `PACK_ROUTE_DISABLED` | 总开关未开 | 我的 → 其它设置 → 打开「pack:// 路由」 |
| `PACK_ROUTE_TEXT_ONLY` | 用 pack:// 取图片/音频/上传/字节流 | 一期只支持文本响应；这些出口改用真实 URL |
| `PACK_ROUTE_INVALID` | URL 路径/arg/百分号编码不合法，或带 `,{...}` 选项 | 用 `encodeURIComponent(JSON.stringify(...))` 生成 arg |
| 自检失败但命令手测正常 | 自检参数为空，命令未处理 `null` | 命令对空参数给默认值 |
| `TIMEOUT` | 命令超过单次上限 | 拆分任务/减少计算；超时是红牌，不静默降级 |
| JS 包返回大对象失败 | 超过 1,048,576 字符或 64 层深度 | 分页/裁剪；TTS 按句切分 |

---

## 10. 交付检查清单

- [ ] `pack.json` 是严格 JSON，`schemaVersion:1`，`id` 合法且稳定；
- [ ] `versionCode` 已递增；`packLib` 与目标宿主匹配；
- [ ] 每个命令引用已声明组件；JS 入口定义了对应 `__packExports`；
- [ ] 需要书源调用的命令有 `source:true` 且声明 `SOURCE_COMMANDS`；
- [ ] 每个可选段都有对应能力声明（`MCP_TOOLS`/`API_ROUTES`/`SELF_TEST`/`TTS`/`UI`/`CONTENT_HOOK`/`SCHEDULER`）；
- [ ] 未声明 `network` 时包内没有任何网络调用；声明 `open` 时有 `reason` 并准备导入告知；若声明 `tlsPolicy`/`@networkTls`，值为小写三值之一且未与其余网络调用冲突（`restricted` 会拒绝明文）；
- [ ] 所有包内路径是 `RelativePath`，不越出包目录；
- [ ] 自检覆盖最小路径，且能处理空参数；
- [ ] ZIP 根条目是 `pack.json`，没有多包一层目录；
- [ ] 已在本机跑过 `node --check`/JSON 解析/命令冒烟（如适用）；
- [ ] 已运行 `node tools/pack-check.mjs --no-self-test`（或打开 `tools/pack-check.html`）做静态检查，
      再用 `node tools/pack-check.mjs` 跑声明的 JS 自检（§3.5）；
- [ ] 已在扩展包管理页用**仅验证导入**跑通逐项报告（无 FAIL/无「未执行」残留），再执行正式导入；
- [ ] 已在目标宿主执行导入、启用、自检；涉及书源/订阅/TTS/UI/hooks 的，逐项做联动验收；
- [ ] 发布说明含 SHA-256、版本、能力、网络与 DEX/native 风险提示。

---

## 11. 本教程的执行记录

**已实际执行（2026-11-28，本机）**：

```text
node --check sample-packs/demo-source-tools/main.js            -> 通过
node --check sample-packs/demo-sources/demo.engine-source.js   -> 通过
Python json.load(pack.json, demo.rule-source.json, demo.rss-source.json) -> 3 JSON files parse OK
Node 包命令冒烟（8 个命令 + pack:// arg 解码）                -> pack harness OK
Node JS 书源函数冒烟（search/getBookInfo/getChapters/
  getContent/getReviewSummary/getReviewDetail）                -> js source harness OK
Python manifest 结构自检（字段/引用/能力门）                  -> 8 commands, 2 self-tests
PowerShell Compress-Archive 构建 demo-source-tools.zip         -> 成功
unzip -l                                                       -> 根条目 pack.json + main.js
sha256sum                                                      -> ef230a75508458b1d0d9de743362da298ab6f12aba978b5c42b629dfde77139c
```

**未执行**：

- `./gradlew :app:assembleAppDebug`、`:app:testAppDebugUnitTest`、`:app:lintAppDebug`；
- App 内导入、启用、自检、书源搜索/阅读、订阅阅读、段评、TTS、UI、hooks 实测
  （2026-12-09 补充：其中导入/启用/自检/两个示例书源的搜索/详情/目录/正文/段评已在 §7.8 演练；
  订阅阅读、TTS、UI、hooks 仍未执行）；
- DEX/native 编译与设备装载；
- `node tools/pack-check.mjs` 与 `node --test tools/pack-check.test.mjs`（§3.5 只记录用法与边界，
  本教程未保存它们的运行输出；请按该节自行运行）。

因此本文的 App 步骤是操作指引，不是已验收结果；manifest 语义与运行时行为以宿主构建后的实际表现为准。

**2026-12-09 补充**：§7.8 的端到端步骤已在 `emulator-5554` 的 Release `3.26120900`
（versionCode 38547）上实际执行——包导入/启用、自检 2/2 PASS、两个示例书源的
搜索/详情/目录/正文/段评、停用 `[PACK_DISABLED]`、卸载 `[PACK_NOT_FOUND]` 与重装恢复；
上面 2026-11-28 的“未执行”清单保留为当次记录。Gradle 构建/单测/lint、DEX/native、订阅阅读、
TTS、UI、hooks 与 `pack-check` 仍未在本节演练中执行。