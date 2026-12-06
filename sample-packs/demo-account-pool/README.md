# demo-account-pool · 双账号轮换（命名 Cookie 罐）

演示项 16 的 `cookieJar` / `cookieClear`：同一个扩展包里维护两个互不可读的
登录态，按 A→B→A 顺序请求同一个 `/me` 端点，服务端每次只看到当前罐的
Cookie。默认罐（`cookies.json`）保持独立，旧包不传 `cookieJar` 的行为不变。

## 文件

| 文件 | 说明 |
| --- | --- |
| `pack.json` | ZIP 包 manifest；`network` 只白名单 `127.0.0.1` |
| `main.js` | 包正文（ES5）；所有 HTTP 请求显式带 `cookieJar` |
| `demo-account-pool.zip` | 可直接导入的 ZIP（根条目仅 `pack.json`、`main.js`） |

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

## mock 协议（设备测试用）

样例不访问真实站点，只允许 `127.0.0.1`。设备测试启动本机 NanoHTTPD：

- `POST /login?account=<name>`：`Set-Cookie: sid=<name>-tok; Path=/`；
- `GET /me`：响应体回显 `cookie=<原始 Cookie 头>`（服务端据此证明收到哪个罐的值）。

## 可核验的隔离点

- 命名罐落盘 `files/packs/demo-account-pool/cookies/acct-a.json`、
  `acct-b.json`；默认罐是 `cookies.json`。三份文件互不含对方的 `sid`。
- `clear` 后文件为 `{"cookies":[]}`，下一次请求不再带该罐 Cookie。
- 卸载扩展包删除整个包目录（含全部罐文件），不写宿主全局 Cookie。
- 包 KV 只记录轮换摘要，不写其他包或宿主存储。

## 信任边界

本包是 **JS 包**，在 Rhino 沙箱中运行，只能经 `__packApi` 白名单原语访问
网络/KV/日志。它不是 DEX/native 进程内可信代码，也不宣称具备同等能力。