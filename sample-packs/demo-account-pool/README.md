# demo-account-pool · 双账号轮换（命名 Cookie 罐）

演示项 16 的 `cookieJar` / `cookieClear`：同一个扩展包里维护两个互不可读的
登录态，按 A→B→A 顺序请求同一个 `/me` 端点，服务端每次只看到当前罐的
Cookie。默认罐（`cookies.json`）保持独立，旧包不传 `cookieJar` 的行为不变。

## 文件

| 文件 | 说明 |
| --- | --- |
| `pack.json` | ZIP 包 manifest；`network` 只白名单 `127.0.0.1`，声明能力 `UI` 与 `ui.pages` |
| `main.js` | 包正文（ES5）；所有 HTTP 请求显式带 `cookieJar`，含账号管理页命令 `accounts` |
| `page/accounts.html` | 包内静态 WebView 说明页 fixture（`ui.pages[].path`），无脚本、不访问网络 |
| `demo-account-pool.zip` | 可直接导入的 ZIP（根条目 `pack.json`、`main.js`、`page/accounts.html`） |

## 命令

| 命令 | 参数 | 行为 |
| --- | --- | --- |
| `describe` | 无 | 返回罐名与轮换顺序，不访问网络（自检用） |
| `login-default` | `{baseUrl, account?}` | 用默认罐登录，建立隔离对照 |
| `rotate` | `{baseUrl, accounts?: ["alice","bob"]}` | `acct-a` 登录 A、`acct-b` 登录 B，再依次用 `acct-a`/`acct-b`/`acct-a` 请求 `/me`；返回每步的 jar 名与服务端回显的 Cookie 头，并把摘要写入包 KV |
| `me` | `{baseUrl, jar?}` | 用指定命名罐（省略即默认罐）请求 `/me` |
| `me-default` | `{baseUrl}` | 默认罐请求 `/me` |
| `clear` | `{jar}` / `{jars}` / 无 | `cookieClear` 清命名罐或默认罐（内存＋磁盘） |
| `last` | 无 | 回读包 KV 中最近一次 rotate 摘要 |
| `accounts` | `{"action":"schema"}` / `{"action":"submit","values":{nameA,nameB,clearA,clearB}}` | 包自建账号管理页命令：账号实体由本包写入/回读包 KV 键 `accounts`（`acct-a`/`acct-b` 到账号名）；`clearA`/`clearB` 为 true 时调用 `cookieClear` 清对应命名罐 |

## 声明式 UI（包自建管理页）

manifest `ui.pages` 声明两个页面（框架只提供 UI 声明、快照与页面模板；账号实体与管理页由本包自建）：

- `accounts-page`（`command: "accounts"`）：宿主表单页模板，进入页面才调
  `{"action":"schema"}` 构建字段表（label/value 来自包 KV 回读），提交调
  `{"action":"submit","values":...}` 写入包 KV 并可按开关清命名罐；
- `accounts-guide`（`path: "page/accounts.html"`）：包内静态 WebView 页 fixture，
  只展示说明，不执行脚本、不访问网络。

## mock 协议（设备测试用）

样例不访问真实站点，只允许 `127.0.0.1`。设备测试启动本机 NanoHTTPD：

- `POST /login?account=<name>`：`Set-Cookie: sid=<name>-tok; Path=/`；
- `GET /me`：响应体回显 `cookie=<原始 Cookie 头>`（服务端据此证明收到哪个罐的值）。

## 可核验的隔离点

- 命名罐落盘 `files/packs/demo-account-pool/cookies/acct-a.json`、
  `acct-b.json`；默认罐是 `cookies.json`。三份文件互不含对方的 `sid`。
- `clear` 后文件为 `{"cookies":[]}`，下一次请求不再带该罐 Cookie。
- 卸载扩展包删除整个包目录（含全部罐文件），不写宿主全局 Cookie。
- 包 KV 只记录轮换摘要（`lastRotation`）与包自建账号实体（`accounts`），不写其他包或宿主存储。
- 管理页提交只在包 KV 的 `accounts` 与包 Cookie 存储（`cookieClear`）生效，不写宿主全局 Cookie、不触碰其他包。

## 信任边界

本包是 **JS 包**，在 Rhino 沙箱中运行，只能经 `__packApi` 白名单原语访问
网络/KV/日志。它不是 DEX/native 进程内可信代码，也不宣称具备同等能力。