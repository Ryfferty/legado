# 扩展包运行时 API（pack-api）

本文描述包作者可用的**运行时调用面**。字段与签名以源码为准：

- JS 协议：`modules/pack/src/main/java/io/legado/pack/api/PackJsProtocol.kt`
- HTTP 消息：`api/PackJsHttpProtocol.kt`
- DEX/native 入口：`api/PackRuntime.kt`、`api/PackLifecycle.kt`、androidTest fixture `HelloDexEntry.java.in`
- native ABI：`modules/pack/src/main/cpp/pack_api_v1.h`
- 错误码：`api/PackErrors.kt`

配套示例与教程：`sample-packs/demo-source-tools/`（纯离线 JS 包）与 `sample-packs/demo-sources/`
（JS 书源 / 规则书源 / 订阅源）演示 `java.engineCall`、`pack://`、`requiredPacks` 与评论协议字段；
从选形态到发布链接的全流程见 `docs/pack-authoring.md`。

## 1. 调用模型（所有运行时相同）

- **懒加载**：导入/启用只登记元数据。首次 `invoke`/`selfTest` 触发组件加载、顶层初始化和首个调用，三者在**同一个原始 deadline/cancel** 下执行，不会重新计时（`PackLifecycle.kt` `PackManager` 契约；交接复核结论）。
- 调用入口 `PackManager.invoke(...)`/`invokeBlocking(...)`：普通 overload 只允许 `PackCaller.Source`/`Host`（书源 JS 与宿主）；MCP/Web 注册回调必须走 `PackInvocation`（带 `expectedRef`/入口身份的原子入队），旧闭包不得绕过。
- 失败返回类型化 `PackDiagnostic`/`PackException`，**禁止静默降级**；红牌错误必须向用户展示。

## 2. JS 组件协议

入口脚本在包 worker 上执行一次，必须定义（`PackJsProtocol.kt`）：

```js
globalThis.__packExports = {
    hello: function (arg) { return { ok: true }; }
};
```

- 命令名与 `__packExports` 属性一一对应：`invoke(command, argJson, call)` 精确解析 `__packExports[command]`。
- `argJson` 解析为 JSON 标量/数组/对象后作为**唯一参数**传入；空字符串表示 `null`。
- 返回值序列化为 JSON；`undefined` 变为 `null`。函数、循环引用、Java 对象、宿主流、超过 1,048,576 字符（`MAX_JSON_CHARS`）或 64 层深度（`MAX_VALUE_DEPTH`）的值被拒绝，不会静默转换。

宿主注入的唯一桥是普通 JS 对象 `globalThis.__packApi`（`API_OBJECT`），对应 `PackJsPrimitiveFacade`。跨界值只允许字符串/数字/布尔/null/数组/纯对象，二进制为 Base64 文本：

| 函数 | 签名 | 说明 |
| --- | --- | --- |
| `kvGet` | `(key: string) → string?` | 每包隔离 KV，需能力 `KV`（能力声明层面） |
| `kvPut` | `(key: string, value: string) → void` | |
| `kvRemove` | `(key: string) → void` | |
| `log` | `(level: string, message: string) → void` | 级别 `debug/info/warn/error`（与 native 侧 0–3 对应） |
| `device` | 只读子对象 `device.get()`，见 §12.2 | **仅当 manifest 声明 `deviceProfile` 段时才存在**；未声明的包没有该成员 |
| `http` | `(requestJson: string) → responseJson` | 见 §3；需网络声明 |
| `cookieClear` | `(jarName?: string) → void` | 清空默认罐或命名罐（内存＋磁盘全清，写回空 `{"cookies":[]}`）；门与 `http` 完全一致（需 `HTTP` 能力且网络非 `none`）；`jarName` 规则见 §3 |
| `cryptoDigest` | `(algorithm, dataBase64) → string` | 摘要，Base64 出 |
| `cryptoHmac` | `(algorithm, keyBase64, dataBase64) → string` | HMAC |
| `cryptoCipher` | `(spec, keyBase64, ivBase64?, dataBase64) → string` | **加密**（`Cipher.ENCRYPT_MODE`），不会执行解密 |
| `cryptoDecipher` | `(spec, keyBase64, ivBase64?, dataBase64) → string` | **解密**（`Cipher.DECRYPT_MODE`）；自宿主 `3.26121116` 起提供 |

**`cryptoCipher` 与 `cryptoDecipher`（加密/解密分离）**：旧 `cryptoCipher` 只做加密，签名、结果与错误行为保持不变；解密必须调用新增的 `cryptoDecipher`。两者共享 spec/算法映射，但互不代替——框架不会用加密结果回答解密请求。

- JS 精确形式：`__packApi.cryptoDecipher(spec, keyBase64, ivBase64, dataBase64)`。**四个位置固定**；IV 无值时第三位写 `null` 或 `undefined`（`optionalString` 同款解析），空字符串表示提供了空 IV，二者不等价；不得把 `dataBase64` 移到第三位。
- `spec`：`ALG[/MODE[/PADDING]]`，与 `cryptoCipher` 同款解析（整体 trim、1～3 段、无空白段）；算法 token 大小写不敏感，mode/padding 转大写后交真实 JCA provider。框架不猜方向、不自动换算法或 padding，也不宣称任意 mode/padding 组合在目标平台可用。
- key/IV/data：`keyBase64` 为原始 key bytes；RSA 接受 DER PKCS#8 私钥或 DER X.509 公钥，PEM／PKCS#1 文本不自动解码（`INVALID_REQUEST`）。**RSA 语义点名：X.509 公钥方向的 `decipher` 是验签式／公钥逆向用途（与旧 `cryptoCipher` 的公钥优先顺序一致），不是标准 RSA 解密；标准 RSA 解密请用 PKCS#8 私钥。** `ivBase64` 为 `null` 表示未提供；RSA／RC4／ARCFOUR 禁非 null IV（含空数组）；CBC/CTR 等缺失 IV 由 JCA 拒绝，框架不生成随机 IV 假装成功。`dataBase64` 为原始密文字节。
- 返回编码：解密后**原始明文字节**的 RFC 4648 标准带 padding Base64 字符串（二进制安全：明文可含 NUL／非 UTF-8，不做文本解码猜测）；入参族同为标准 Base64，空字符串表示空 bytes；结果受 `MAX_JSON_CHARS = 1,048,576` 上限约束。
- 能力与错误：需要 `CRYPTO`（未声明＝`PERMISSION_DENIED`）；不认识算法、provider 缺 transformation 或 padding＝`CRYPTO_UNSUPPORTED`；spec/key/IV/块长/坏 padding 等＝`INVALID_REQUEST`；取消保持 `PackCancelledException` 原类型；诊断 path 为 `crypto.decipher`。错误信息不包含 key、IV、密文或明文。
- provider：框架不安装、不替换 JCA provider；SM4 等只有在宿主 provider 真实实现时可用，缺失即显式 `CRYPTO_UNSUPPORTED`，不会用别的算法兜底。
- 版本边界：`cryptoDecipher` 自宿主 `3.26121116`（versionCode 38549）起提供。更早的宿主没有该函数，调用会显式缺函数失败；旧宿主上的 `cryptoCipher` 语义不变。包可用 `typeof __packApi.cryptoDecipher === 'function'` 探测并在旧宿主提示“宿主过旧请升级”（作者侧优雅降级），框架侧仍 fail-loud，禁止回落 `cryptoCipher` 冒充解密。`packLib` 保持 `1.0.0`，manifest 版本门不变。
- 示例（AES/CBC/PKCS5Padding；`ivBase64` 无值时写 `null`）：

  ```js
  const plainTextBase64 = __packApi.cryptoDecipher(
      'AES/CBC/PKCS5Padding', keyBase64, ivBase64, cipherTextBase64);
  ```

  算法识别与映射的逐项清单见 §13.1。

另有 `invokeComponent(componentId, command, argJson, call)` 供包内组件互调（由运行时提供 call，不由脚本传参）。

**沙箱边界**：JS 在独立 Rhino ContextFactory 中运行，Java 类访问 deny-all；不向 JS 暴露 `PackContext`、Android Context、File、流、ClassLoader 或任何 Java 对象/代理。不放宽既有书源 `RhinoClassShutter`。

**失败语义**：原语/权限/限额/超时等框架失败由桥接层包装为 `SandboxAbort`（`java.lang.Error`）传播，包内 `try/catch` **无法捕获**，整次调用以对应错误码失败，不会继续执行后续原语，也不会因包代码吞掉异常而返回正常结果（`JsPackRuntimeProviderTest.undeclaredPrimitiveFailsWithoutExposingJavaException`）。作者不应把 `try { __packApi.kvGet(...) } catch (e) {}` 当作能力探测手段；能力必须在 manifest 中声明。

## 3. HTTP 消息（`PackJsHttpProtocol.kt`）

请求对象（JS 纯对象 → JSON 字符串）：

```json
{
  "method": "POST",
  "url": "https://example.com/x",
  "headers": {"X-Test": ["a","b"]},
  "bodyBase64": "AQID",
  "followRedirects": true,
  "maxResponseBytes": 65536,
  "cookieJar": "account-a"
}
```

- `method`：必填，大写 HTTP token；`url`：必填，绝对 http/https、有 host、禁 userinfo/fragment。
- 请求头禁 `Host`、`Content-Length`、`Transfer-Encoding`（宿主控制），以及 `Proxy-Authorization`（只允许宿主代理认证器产生，详见 §3.1）；头名/头值有格式与长度上限。
- `bodyBase64` 为 RFC 4648 标准 Base64；省略/null 表示无 body。
- `cookieJar`：可选字符串，选择**独立命名 Cookie 罐**（落盘 `cookies/<name>.json`）；省略/null＝默认罐（`cookies.json`），行为与旧版逐字节兼容。名称规则与 `RelativePath` 单段同款边界再收紧：非空、1..64 字符、字符集 `[A-Za-z0-9._-]`、禁首尾点/空白、禁路径分隔符与盘符形态、保留名 `cookies`（大小写不敏感，避免与默认罐文件 `cookies.json` 冲突）拒绝；命名罐每包上限 8 个（超出＝`IMPORT_LIMIT_EXCEEDED` 红牌；每罐沿用 256 条/512 KB 限额，先例＝`PackCookieJar` 限额）。不同罐串行/并发请求互不可读，手动重定向逐跳全程留在所属罐；`cookieClear` 只清指名罐。客户端关闭/修订失活后 execute 与 cookieClear 均 fail-closed。
- 响应对象：`statusCode`(100–599)、`headers`、`finalUrl`、`contentLength`（可 null）、`bodyBase64`（可为空串）。
- **非 2xx 仍是正常响应对象**；传输/策略/尺寸/取消失败抛类型化 `PackException`，绝不伪造 HTTP 状态。
- 上限：HTTP JSON ≤24,000,000 字符；请求体 ≤1 MiB；响应体 ≤16 MiB；`maxResponseBytes` 不得超宿主上限。重定向逐跳按网络策略校验，且拒绝 HTTPS→HTTP 降级（见下）。
- DEX 组件经 `PackContext.http` 直调：`PackHttpRequest.cookieJar` 字段同名同规则（实现在 `PackHttpClientImpl` 内自校验，不依赖 JSON 编解码），`PackHttpClient.cookieClear(jar)` 与 JS 侧语义一致。
- 配套样例：`sample-packs/demo-account-pool/`（`demo-account-pool.zip`）用 `acct-a`/`acct-b` 两个命名罐做 A→B→A 轮换；设备测试 `Batch4SamplePackTriadDeviceTest` 通过 mock 服务逐请求证明罐间互不污染、默认罐独立、clear/卸载无残留。

**HTTPS→HTTP 降级拒绝（T1，对既有行为的收紧）**：在 HTTPS 响应上收到的重定向（任何 3xx）若指向 `http` 目标，不论同主机还是跨主机，客户端在连接下一跳之前即拒绝，抛 `PackException`：`code=PERMISSION_DENIED`（`RED_CARD`）、诊断 `path=http.redirect`、`message="HTTPS to HTTP redirect downgrade is not allowed"`、`details.host=<被拒明文目标主机>`，并发一条 `http.denied` 事件（见 §3.1）；该跳不发出任何请求，请求头、Cookie 与请求体都不会到达明文目标。判定按每一跳进行：一次调用内链路经过 HTTPS 之后，后续任何明文跳都被拒绝（包括 `http → https → http`）。包自己显式发起的初始 `http` 请求、明文→明文重定向与明文→HTTPS 升级不受影响；`followRedirects=false` 时 3xx 作为普通响应返回。**回环／局域网目标没有例外**；Direct 与代理传输规则相同。判定顺序：`Location` 可接受性（`INVALID_REQUEST`）→ 降级拒绝（`http.redirect`，先于重定向上限与下一跳白名单）→ 重定向上限（`INVALID_REQUEST`）→ 下一跳白名单。

**网络 TLS 预设档位（F3-03，`network.tlsPolicy` / `@networkTls`）**：仅在包 manifest `network` 段可选字段 `tlsPolicy`（或单文件头 `// @networkTls`）声明时生效；两处基础 builder（Direct `client()` 与代理 base `newProxyBaseBuilder`）按档位调用 `connectionSpecs`，命名罐派生客户端（`.newBuilder()`）继承基础规格；Direct 与代理同规则。缺失＝不设置（与 OkHttp 默认一致）；不开放任意 cipher 列表、自定义 ConnectionSpec 或证书校验绕过，不新增请求字段（`REQUEST_FIELDS` 零新增），不进入权限哈希。

| 档位 | ConnectionSpecs（精确） | 行为 |
| --- | --- | --- |
| 未声明 | 不调用 `connectionSpecs`（OkHttp 默认 `[MODERN_TLS, CLEARTEXT]`） | 与先前行为逐字节一致；初始明确 HTTP 保留 |
| `modern` | `[MODERN_TLS, CLEARTEXT]` | 与未声明同默认；初始明确 HTTP 保留 |
| `compatible` | `[COMPATIBLE_TLS, MODERN_TLS, CLEARTEXT]` | 兼容旧 TLS 服务器；明文仍允许 |
| `restricted` | `[RESTRICTED_TLS]` | 仅强 TLS；包内明文 HTTP 在连接层被拒，投影为既有 `IO_FAILED`、诊断 `path=http`、`http.failed` 事件（不新增错误码；Direct/代理均 0 请求、0 completed）；回环/局域网明文同样不可用 |

`network.mode=none` + `tlsPolicy` 允许声明但无效果（none 不建客户端）。`restricted` 与 T1 降级拒绝相互独立：前者在连接层拒绝包**初始/显式**明文请求，后者在构造下一跳前以 `http.redirect` 拒绝 HTTPS→HTTP 重定向。档位自宿主 `3.26122313`（versionCode `38553`）起提供。

### 3.1 调用级网络传输与代理（宿主书源运行时选择）

每次包调用都携带一份**调用级网络旁载**：默认 `Direct`（批八之前的自建客户端直连行为），或由宿主选择的单条代理传输。它是宿主内部类型 `PackRuntimeNetwork`（`modules/pack/src/main/java/io/legado/pack/api/PackRuntimeNetwork.kt`），**不是** JS/DEX 可构造、可读取或可持久化的对象。

- **包 JS 不能指定代理**：manifest 没有代理字段，`__packApi.http`、`PackContext.http`、命令参数与 `PackCallContext` 都没有 proxy/transport 参数或公共 getter；包也不能探测当前传输。代理只由宿主书源在运行时选择。
- **只有书源入口挂载代理**：`java.engineCall` 与 `pack://` 路由（见 §9、§10）在调用时由宿主求值书源请求头规则中的 `proxy` 键；MCP 工具、Web 路由、自检、TTS/UI/hooks/定时任务与宿主直接命令一律 `Direct`，不继承最近一次书源调用的代理。
- **求值次数**：`AnalyzeUrl` 构造期已求值过请求头时（`pack://` 分派、`AnalyzeUrl` 内 `engineCall`）复用同一 `proxy`/`dnsIp` 快照，不重跑头规则；没有快照的源入口在六层准入完成后、调用线程上求值一次 `getHeaderMap(false)`，只消费精确小写 `proxy` 键，不附加登录头。取消异常原样传播；其余求值失败＝`PROXY_CONTEXT_UNAVAILABLE`。
- **配置形态**：`proxy` 取值为 `http://`、`socks4://`、`socks5://`（可带 userinfo，含既有 `协议://host:port@user@pass` 兼容形态）；非法 scheme/host/port/userinfo＝`PROXY_INVALID_CONFIG`。`proxy` 与 URL 选项 `dnsIp` 互斥（同时出现＝`PROXY_INVALID_CONFIG`）。`proxy` 头不会发往目标站。
- **动态头边界**：头规则（含 `@js` 动态头）执行期间再次 `engineCall` 会命中「线程 × sourceKey」护栏，返回 `PROXY_CONTEXT_UNAVAILABLE`，不递归求值、不回落直连；同一调用里的纯 `crypto`/KV/log 命令不受影响，只有真正发起 HTTP 时显式失败。头规则成功时每次 `engineCall` 恰好求值一次。
- **同一调用内继承**：嵌套组件调用沿父调用的同一 `PackCallContext`，继承同一网络传输；不同书源、不同调用、不同包 epoch 之间不串代理。
- **传输行为**：
  - HTTP 代理：普通请求走 absolute-form，HTTPS 目标走 `CONNECT`。
  - SOCKS4/SOCKS5：使用宿主构造的 `java.net.Proxy`；带认证的 SOCKS5 由宿主 `SocketFactory` 执行 RFC 1929 用户名/口令认证（`Proxy.NO_PROXY` + 合成 DNS），认证拒绝＝`PROXY_AUTH_FAILED`。
  - 目标站白名单仍按每一跳校验；代理地址不是白名单绕过，302 的第二跳仍按目标 host 重新准入。
- **客户端复用与上限**：每个包 epoch 的 HTTP 客户端按「宿主代理键（含凭证身份）＋ Cookie 罐身份」复用；同代理的不同命名罐共享基础连接池、Cookie 隔离；最多 **32** 个代理客户端键，第 33 个键＝`PROXY_CLIENT_LIMIT`（不构造、不逐出、不发请求），Direct 使用独立惰性槽。
- **`Proxy-Authorization` 只能由宿主产生**：包在 JS 请求头或 DEX `PackContext.http` 里自填该头（大小写不敏感）一律 `INVALID_REQUEST`（“controlled by the host”）；代理模式下响应头中的 `Proxy-Authorization` 会被过滤，不会回给包。HTTP 407 且宿主配置了凭证时只补一次 Basic 重试；持续 407＝`PROXY_AUTH_FAILED`。OkHttp 在 CONNECT 前会用合成的 `407 Preemptive Authenticate`（`Proxy-Authenticate: OkHttp-Preemptive`）调用认证器；宿主无凭证可补时该回调不是认证拒绝，CONNECT 之后的 TLS/传输失败按 `IO_FAILED` 归类，只有真实 407（或已提交凭证仍被拒）才是 `PROXY_AUTH_FAILED`。凭证只由宿主闭包持有，不进入 JS、事件、诊断、异常文本或缓存键的 `toString`。
- **出口字段**：事件与诊断只暴露规范代理端点 `scheme://host:port`（IPv6 带方括号，无 userinfo/query），不记录 raw proxy、完整 URL/query/body、`Authorization`/`Cookie`/认证哈希。

六枚代理错误码（`PackErrors.kt`，均为 `RED_CARD`；wire 值稳定）：

| 错误码 | 触发 | 诊断 path |
| --- | --- | --- |
| `PROXY_INVALID_CONFIG` | 宿主无法解析书源 `proxy` 配置，或 `proxy` 与 `dnsIp` 互斥冲突 | `http.proxy` |
| `PROXY_CONTEXT_UNAVAILABLE` | 动态头求值失败或在头求值中重入；仅在该次调用真正发 HTTP 时兑现，纯 crypto/KV 仍可成功 | `http.proxy` |
| `PROXY_UNAVAILABLE` | 新宿主已接到非 `Direct` 旁载，但适配器/manager 没有所需工件（如旧 manager 不支持调用级旁载、SOCKS5 工件不完整）；**绝不回落直连** | `http.proxy` |
| `PROXY_AUTH_FAILED` | HTTP 代理认证被拒绝（407 且不再重试）、SOCKS5 用户名/口令被拒，或类型化认证失败 | `http.proxy.auth` |
| `PROXY_CONNECT_FAILED` | 代理连接、SOCKS 方法协商或 CONNECT 隧道建立失败（非认证原因） | `http.proxy.connect` |
| `PROXY_CLIENT_LIMIT` | 同一包 epoch 的代理客户端键超过 32 | `http.proxy.cache` |

| 错误码 | 触发 | 诊断 path |
| --- | --- | --- |
| `PERMISSION_DENIED` | HTTPS 响应的重定向指向 `http` 目标（T1，逐跳判定、无环回例外） | `http.redirect` |

`restricted` 档明文请求被拒不走新错误码：沿用 `IO_FAILED`、诊断 `path=http`、事件 `http.failed`。

失败分类优先级：取消 → 超时 → 类型化认证失败 → 类型化连接失败 → 本次请求认证被拒 → 其余传输失败 `IO_FAILED`；目标站自身的 401/5xx 仍是正常响应对象（除非是代理 407）。

**HTTP 诊断事件**（`diagnostics/PackHttpEvent.kt`，纯值）：

| 字段 | 类型 | 语义 |
| --- | --- | --- |
| `event` | string | `http.transport.selected` / `http.completed` / `http.failed` / `http.denied` |
| `requestId` | string（事件第一列，HTTP 事件恒非 null） | 本次调用的 requestId |
| `httpSequence` | long | 该包 epoch 的 HTTP 客户端内单调递增序号，从 1 开始；同一次调用的多跳共享同一序号 |
| `hop` | int | 跳数，初始请求为 0，每次重定向 +1 |
| `transport` | `"direct"` \| `"proxy"` | 实际选择的传输；`Unavailable`（有代理意图但工件不可用）记 `"proxy"` 且不产生连接 |
| `proxyEndpoint` | string，仅 proxy | 规范 `scheme://host:port`；Direct 时无该键 |
| `targetHost` | string | 目标主机名（不是完整 URL） |
| `method` | string | HTTP 方法 |
| `outcome` | string | `selected` / `ok` / `error code wire`（拒绝时为网络策略或 HTTPS→HTTP 降级拒绝的错误码） |
| `status` | int，可选 | 仅 `http.completed` |
| `elapsedMs` | long，可选 | `completed`/`failed` 的耗时 |

- `http.transport.selected` 在每跳实际连接前发出（策略拒绝不会发）；`http.completed` 在响应体 read/close 完成时发出（`outcome="ok"` + status + elapsedMs）；`http.failed` 是失败终态（outcome＝错误码 wire，`restricted` 明文拒绝为 `IO_FAILED`）；`http.denied` 用于网络策略拒绝、HTTPS→HTTP 降级拒绝（`outcome="PERMISSION_DENIED"`）或 `Unavailable`（后者 endpoint 键缺省）。
- **`http.denied` 形状**：与其它 HTTP 事件同一结构 `{requestId, httpSequence, hop, transport, proxyEndpoint?(仅 proxy), targetHost, method, outcome}`；无 `status`/`elapsedMs`。HTTPS→HTTP 降级拒绝时 `hop` 为被拒跳的序号（当前跳 +1）、`targetHost` 为明文目标主机、`method` 为该跳本将使用的方法、`outcome="PERMISSION_DENIED"`、`transport`/`proxyEndpoint` 与该调用其余事件一致；被拒跳不经过 `checkNetwork`、不产生 `http.transport.selected`、不建立连接。
- 每个响应最多**恰好一个**终态事件（`completed` 或 `failed`）；流式超限等路径先发 `failed`，随后 close 不会重复。
- 事件写入现有**本地结构化诊断环形**，以 `code=null`（INFO）记录，details 含上表字段；失败调用另在结果投递时以同一 `requestId` 记录 `RED_CARD` 诊断。不新增逐请求磁盘 trace、不承诺公网出口探测，也不新增遥测。Redaction 只是末道防线：事件在构造时就不含凭证明文。

**版本边界**：宿主书源代理的调用级旁载（`java.engineCall`/`pack://`）自宿主 `3.26121801`（versionCode `38551`）起提供。更早的宿主没有这条注入通道，可能按旧行为直连，**无法由未修改的旧宿主自动报 `PROXY_UNAVAILABLE`**；该码只承诺新宿主已接到非 `Direct` 旁载、但适配器/manager 缺少所需工件时显式失败。依赖代理的包/规则必须提示用户升级到上述精确最低宿主版本，并以 `http.transport.selected`/`http.completed` 的 `transport=proxy` 验收；不能把旧宿主的直连成功当代理成功。本批不提供包 JS 可用的 transport 能力探测字段，`packLib` 保持 `1.0.0`，manifest 版本门不变。T1 HTTPS→HTTP 降级拒绝与 F3-03 `network.tlsPolicy` 档位自宿主 `3.26122313`（versionCode `38553`）起提供，更早的宿主不具备这两项行为。

## 4. DEX 组件入口

入口类必须实现 `io.legado.pack.api.PackEntry`（`api/PackRuntime.kt`；样例见 androidTest fixture 与 `sample-packs/hello-dex/`）：

```java
public interface PackEntry {
    void initialize(PackContext context, PackCallContext call);
    String invoke(String command, String argJson, PackCallContext call);
    CloseOutcome close();
}
```

- `invoke` 返回 UTF-8 JSON 字符串；命令不在 manifest 内由框架拒绝。
- 初始化与首个调用共用原始 deadline/cancel；长操作应周期性 `call.checkActive(...)` 协作检查。
- `close()` 返回 `CloseOutcome`（fixture 使用 `CloseOutcome.Companion.released()`）；无法释放时如实报告，宿主转 `NEEDS_RESTART`。
- **DEX 是进程内可信代码**：与 JS 沙箱不同，不能宣称同等隔离；卡死只能隔离并诚实报告，线程中断映射为协作取消而非硬杀。

## 5. Native ABI 1（`src/main/cpp/pack_api_v1.h`）

`.so` 必须导出**唯一**符号（host 只 `dlsym` 这一个）：

```c
const pack_api_v1 *pack_get_api_v1(int32_t host_abi_version,
                                   const pack_host_api_v1 *host,
                                   pack_api_v1 *out_api);
```

`pack_api_v1` 函数表：`open(verified_private_path, mode, abi_version, call) → handle`、`invoke(handle, command, arg_json, arg_len, call, &out_json, &out_len) → int32`、`free_buffer(handle, buf, len)`、`close(handle) → int32`。

- `mode`：`0`=file（已验证只读私有路径）、`1`=memfd（密封 memfd，仅 API 30+）。
- `open` 收到与首个 invoke 相同的首调用上下文；其内初始化必须遵守同一 deadline/cancel，可 `retain_call` 后启动 worker。
- 每次 invoke 收到宿主拥有的 `pack_call_v1`：`check_active`（线程安全，返回 ACTIVE/CANCELLED/TIMEOUT）、`now_nanos`（System.nanoTime 同源）、`deadline_nanos`、`retain_call`/`release_call`（引用计数）。超期判定**必须**用回绕安全比较：
  ```c
  (int64_t)((uint64_t)now_nanos - (uint64_t)deadline_nanos) >= 0
  ```
  不得改用墙钟。跨线程或 invoke 返回后持有 call 前必须 `retain_call`，用毕恰好 `release_call` 一次。
- `invoke` 写入新分配的 UTF-8 JSON 缓冲；宿主先复制再调 `free_buffer`。负数状态时必须保持 `*out_json == NULL`、`*out_len == 0`。不得跨越 C 边界抛 C++ 异常。
- `close` 仅在无任何 call/线程/引用时返回 `PACK_NATIVE_RELEASED(0)`；否则 `PACK_NATIVE_STILL_RESIDENT(1)`，宿主不得 `dlclose`。成功 close 后不得再调任何 ABI 符号。
- 状态/错误码：`OPEN_OK=0`；`ERR_INVALID_ARGUMENT=-1`、`ERR_LOAD_FAILED=-2`、`ERR_CANCELLED=-3`、`ERR_TIMEOUT=-4`；call 状态 `ACTIVE=0/CANCELLED=1/TIMEOUT=2`。
- 宿主侧 `pack_host_api_v1` 提供 `log(host, level 0–3, message UTF-8 非NUL结尾, length)`；ABI 1 尾部追加的
  `get_device_property(host, name, out_value, out_capacity, out_len)` 是 deviceProfile 属性注入回调（见 §12.2）：
  仅包 manifest 声明 `deviceProfile` 段时指针非 NULL；`name` 为闭合键集（同 §12.2），返回
  `OK(0)`＝复制了值并写 `*out_len`、`UNAVAILABLE(1)`＝未声明段或键不在白名单、`-1`＝参数非法、
  `-2`＝缓冲不足（`*out_len` 给出所需大小）。**兼容契约**：新成员只在 `log` 之后尾部追加、`host.struct_size`
  恒为当前 `sizeof`；老库（按旧更小 struct 编译）的 `host->struct_size >= sizeof(旧)` 检查照常通过、只读 `log`
  不受影响；需要新字段的库自查 `struct_size` 不足时返回 NULL＝显式红牌，宿主按既有
  「invalid native ABI 1 table/size; library remains resident」拒绝。`PACK_NATIVE_ABI_VERSION` 与 manifest
  `abiVersion` 均保持 1。
- 仅 `JNI_OnLoad` 的库**不是** ABI-1 包。
- native 同为进程内可信代码，manifest 的 `abiVersion` 当前固定为 1。

## 6. 朗读引擎（TTS）命令契约

manifest 的 `ttsEngines[]`（见 `docs/pack-spec.md` §11）声明引擎后，宿主选择值 `pack:<packId>:<engineName>` 的朗读会逐段调用该命令：

- 调用身份：`PackCaller.Host` + `PackEntryPoint.DirectCommand`，只要求命令在 manifest 中声明，**不需要** `source:true`；`expectedRef` 为已启用修订，包停用/卸载/升级后旧调用显式失败。
- 入参（唯一 JSON 参数）：

  ```json
  {"text": "要合成的文本", "speechRate": 6}
  ```

  `speechRate` 与 HTTP TTS 相同，为 `AppConfig.speechRatePlay + 5`；包自行映射为语速，宿主不做二次处理。
- 返回（必须二选一，不能同时给）：

  ```json
  {"audioBase64": "<标准 Base64>", "format": "mp3"}
  {"file": "tts/20261128-1.wav", "format": "wav"}
  ```

  - `audioBase64`：所有运行时可用；也可带 `data:<mime>;base64,` 前缀。受 `MAX_JSON_CHARS = 1,048,576` 约束，约 786 KiB 音频，长段请按句/短段切分多次调用。
  - `file`：相对**本包 `data/` 目录**的 `RelativePath`；仅 DEX/native 等能写 `data/` 的运行时可用（JS 无文件 API）。宿主做 canonical 包含校验，越界、不存在、超过 16 MiB 都是红牌。
  - `format`：可选，`[A-Za-z0-9]{1,10}`，默认 `mp3`；宿主校验其形状，播放器按音频内容自适应解码。
- 超时：单段合成按框架硬上限 30s 申请（`PackExecutionPolicy` 的 worker 队列容量为 1，宿主按段串行调用，不并发抢占其他 pack 调用）。
- 失败语义：命令错误/超时/返回格式非法/音频为空都会作为红牌展示并暂停朗读；宿主**不会**回落系统 TTS 或静音替代。

## 7. 错误码（`PackErrors.kt`）

稳定 wire 值（新增允许，既有值不变）。红牌（RED_CARD，必须展示）：`MANIFEST_INVALID`、`MANIFEST_SCHEMA_UNSUPPORTED`、`PACKLIB_INCOMPATIBLE`、`COMPONENT_MISSING`、`PERMISSION_DENIED`、`TOOL_CONFLICT`、`ROUTE_CONFLICT`、`REGISTRATION_CONFLICT`、`NATIVE_PLATFORM`、`LOAD_FAILED`、`TIMEOUT`、`NEEDS_RESTART`、`RESIDUAL_FILES`、`CRYPTO_UNSUPPORTED`、`PACK_NOT_FOUND`、`PACK_DISABLED`、`COMMAND_NOT_FOUND`、`IMPORT_LIMIT_EXCEEDED`、`IO_FAILED`、`SELFTEST_FAILED`、`UNSUPPORTED`、`INTERNAL`，以及批八新增的六个代理红牌 `PROXY_INVALID_CONFIG`、`PROXY_CONTEXT_UNAVAILABLE`、`PROXY_UNAVAILABLE`、`PROXY_AUTH_FAILED`、`PROXY_CONNECT_FAILED`、`PROXY_CLIENT_LIMIT`（语义见 §3.1）。WARNING：`INVALID_REQUEST`、`NETWORK_OPEN_REQUIRES_CONSENT`。INFO：`CANCELLED`。

`TIMEOUT` 语义：框架停止调度新工作并返回失败；被阻塞的线程可能仍在运行（配合 `NEEDS_RESTART`）。取消是协作式（`PackCancelledException`），不是硬杀。

## 8. 最佳实践（建议，非强制）

- JS 命令保持纯函数式、返回小 JSON；大输出分页。
- 长任务在 JS/native 中周期检查取消状态；native 用引用计数管理跨线程 call。
- DEX/native 包提供 `SELF_TEST` 自检覆盖最小路径，让用户导入后可一键验证。
- 涉及账号或写操作的工具：建议在命令内实现频控与幂等键，并在工具 `description` 中写明副作用——这些是**写法建议**，框架不强制。
- 网络请求显式设置 `maxResponseBytes` 防止意外大响应。

## 9. 书源依赖声明（requiredPacks）

书源 JSON 新增可选字段 `requiredPacks`（字符串数组，元素为包 id），声明该源依赖的扩展包：

```json
{
  "bookSourceUrl": "https://example.com/source",
  "bookSourceName": "Example",
  "requiredPacks": ["demo.pack"]
}
```

- 解析是**宽松**的（`RequiredPacksJsonAdapter`）：字段不是数组、元素不是字符串、id 格式非法都不会阻断书源导入；非字符串标量按文本保留，导入提示会标为无效 id。
- 字段随 `book_sources` 表持久化（Room 113→114，可空 TEXT 列，未声明为 NULL）；导出/备份 JSON 只在非空时出现该键，存量书源不受影响。
- 导入对话框通过 `PackHost.manager.list()` 提示未安装 / 已禁用 / 需重启 / id 非法，**不阻断导入**；点击提示打开扩展包管理。BROKEN 与 ENABLED 一样不提示（成功调用会自愈）。
- 运行时 `java.engineCall(pack, cmd, ...)` 抛 `[PACK_NOT_FOUND]` 且该包在当前书源 `requiredPacks` 中时，异常文本追加“到设置 → 扩展包管理安装”的指引；未声明时文本与旧版一致。
- 只有 `BookSource` 带该字段；订阅源/朗读源的 `engineCall` 错误文本不变。实现见 `app/src/main/java/io/legado/app/help/pack/RequiredPacks.kt`。
- 示例：`sample-packs/demo-sources/demo.engine-source.js` 与 `demo.rule-source.json` 都声明了
  `requiredPacks: ["demo-source-tools"]`。

## 10. pack:// 路由（书源侧 URL scheme）

我的 → 其它设置 → 「pack:// 路由」总开关开启后（默认关闭），书源可以把抓取 URL 直接写成：

```
pack://<包id>/<命令>?arg=<URL编码的JSON>
```

- **解析**（`app/src/main/java/io/legado/app/help/pack/PackUrlRouter.kt`）是纯字符串操作：路径必须恰好是 `<包id>/<命令>`；查询只允许出现一次 `arg=`，值按 RFC 3986 百分号编码解码（`+` 不解释为空格，JSON 中的加号无需编码）；`#` fragment、多余路径段、非法百分号序列/UTF-8、`,{...}` URL 选项后缀都是显式红牌 `[PACK_ROUTE_INVALID]`。
- **识别时机**：请求头规则（header JSON/header JS/登录头）始终按原版时序先于 URL JS 执行——规则文本含 `pack://` 也一样，URL JS 读到的 `headerMap` 与 `source` 变量语义同未引入该 scheme 前完全一致（含只是暂存/拼接了 `pack://` 字面量、最终返回普通 HTTP 的规则）。URL JS 展开后若最终 URL 是 `pack://` 且总开关开启，则跳过 http 归一化与 UrlOption，只登记路由、不执行包代码，首次 `getStrResponseAwait()` 才调用包命令；请求头照常初始化但不进入 pack 分派（见准入条：不向包传递书源 Cookie 或请求头）。识别与执行都不支持 UrlOption 后缀、`@js` 之后的 WebView/jsStr 参数。
- **准入**：与 `java.engineCall` 完全共用 `PackSourceBridge` 的六层准入（源身份、包状态、`source` 导出、`expectedRef`、JSON 参数），调用身份为宿主计算的 `PackCaller.Source`；**不向包传递书源 Cookie 或请求头**。
- **权限**：复用命令的 `source:true` 导出声明与 `SOURCE_COMMANDS` 能力，不新增 manifest 字段；未导出命令报 `[PERMISSION_DENIED]`。
- **响应**：包命令返回的 JSON 作为**文本响应体**进入既有规则链（`StrResponse`）。由于 `StrResponse` 对非 HTTP URL 的既有降级行为，规则链里的 baseUrl 为 `http://localhost/`，与 `data:` URL 响应一致。
- **一期限制**（红牌 `[PACK_ROUTE_TEXT_ONLY]`，不回落 OkHttp）：封面/图片/音频/上传/字节流等非文本出口不支持 pack://；不自动执行包、不为 pack:// 注册外部 Intent 入口。开关关闭时 `AnalyzeUrl` 走原解析路径，书源行为与未引入该 scheme 前一致。
- **错误码**：`[PACK_ROUTE_DISABLED]`（总开关未开启，含识别后被关掉的情况）、`[PACK_ROUTE_INVALID]`（URL 解析失败）、`[PACK_ROUTE_TEXT_ONLY]`（非文本出口）；其余复用 `java.engineCall` 的错误码（`[PACK_NOT_FOUND]`/`[PACK_DISABLED]`/`[NEEDS_RESTART]`/`[PERMISSION_DENIED]`/`[TIMEOUT]` 等）。
- 示例：`sample-packs/demo-sources/demo.rule-source.json` 用 `@js:` + `encodeURIComponent` 生成搜索/段评
  路由；`demo.rss-source.json` 用静态编码的 `pack://` 列表地址。

## 11. UI 挂载命令契约（宿主界面侧）

manifest `ui` 段（`docs/pack-spec.md` §12）声明挂载点后，宿主界面按 `PackHost.uiRegistry.snapshot()` 只读快照渲染（`app/src/main/java/io/legado/app/help/pack/PackUiMounts.kt`）。所有点击/取数调用一律是 `PackEntryPoint.DirectCommand` + `PackCaller.Host` 并携带挂载条目注册时的 `PackRef`——陈旧引用（停用/升级/卸载）在准入阶段红牌失败，不按名字重定向。未安装任何声明了 `ui` 的包时，三条挂载路径不渲染任何动态内容，行为与原版一致。

各挂载点的命令协议（载荷非法时宿主显示红牌文本，不静默降级）：

| 挂载点 | 请求 argJson | 返回载荷 |
| --- | --- | --- |
| `ui.buttons[]`（阅读菜单动态区） | `{}` | 成功可返回 `{"message": "..."}`（toast 呈现）；错误按 `[code] message` 红牌 toast |
| `ui.bars[]`（发现页栏） | `{}` | `{"entries": [{"title": "...", "page": "..."}]}`，`page` 必须是同包 `ui.pages` 的 id；缺 `title`/`page` 的条目以禁用态展示 |
| `ui.pages[]` command 模式（表单页） | `{"action":"schema"}` | 见下 |
| `ui.pages[]` command 模式（提交） | `{"action":"submit","values":{...}}` | 成功可返回 `{"message": "..."}`；错误红牌 toast |

表单 schema（自描述字段表，宿主渲染，见 `parsePackUiFormSchema`）：

```json
{
  "fields": [
    {"name": "keyword", "label": "Keyword", "type": "text",
     "value": "abc", "required": true},
    {"name": "count", "label": "Count", "type": "number", "value": "3"},
    {"name": "on", "label": "Enable", "type": "switch", "value": true}
  ],
  "submitLabel": "Run"
}
```

- 字段 `type` 仅支持 `text`/`number`/`switch`；`text`/`number` 的 `value` 与提交值都是**字符串**，`switch` 是布尔。未受支持的类型整页红牌。
- 字段数 ≤16、`label`/`title`/`submitLabel` ≤256 字符；`required` 缺失时就地标错，不发起提交。
- 提交 `values` 的键为字段 `name`；包命令对值做自身校验，失败返回红牌。

`ui.pages[]` path 模式（包内 WebView 页，`PackWebPageActivity`）：

- 页面与子资源只允许该包当前修订目录 `files/packs/<id>/code/<revision>/` 内的 `file:` 资源（canonical 路径双重校验）；**外网（http/https）与越界 file 请求一律返回空响应**，页面里的外网 `<script src>` 不会加载；导航到包外地址被拒绝并提示。
- **页面网络按包的 `network` 声明分档**（`PackPageNetworkIsolation`；三档与包运行时网络原语共用同一 `NetworkPolicy`，但页面只获得「声明域上的 connect 类」这一项能力）：
  - `none`（缺省）：`WebSettings.blockNetworkLoads = true`（宿主进程持有 INTERNET 权限时该设置默认 false，必须显式赋值）在网络层阻断 http/https/ws/wss。WebSocket **不经过** `shouldOverrideUrlLoading`/`shouldInterceptRequest`：Chromium `android_webview/browser/aw_content_browser_client.cc:1339-1371` 的 `WillInterceptWebSocket`/`CreateWebSocket` 只在 BlockNetworkLoads 生效（`android_webview/common/aw_features.cc:62-63` 的 `kWebViewBlockNetworkLoadsForWebSockets` 默认开启）时丢弃握手——网络层开关是未声明 network 的页面拦 WS 的关键防线。宿主另下发 `connect-src 'none'` CSP（响应头 + HTML meta）作渲染器侧兜底。
  - `patterns`：白名单页面必须能建 WS，网络层不能全禁，因此 `blockNetworkLoads = false`，WS 改由宿主下发的 CSP `connect-src` 约束。每个 `DomainPattern` 展开 `http/https/ws/wss` 四个**显式 scheme**（`http://<pattern>:*` 等）：CSP host-source 省略 scheme 时继承文档自身 scheme（`services/network/public/cpp/content_security_policy/csp_source.cc:48-73`，包页面是 `file:` 文档），必须显式写网络 scheme；ws 源命中 wss 属 CSP 升级匹配（同文件 `MatchScheme`）。白名单外 host 在 Blink 建连前被拒并触发 `securitypolicyviolation`（`third_party/blink/renderer/modules/websockets/websocket_common.cc:100-104` 的 `AllowConnectToSource`）。CSP 同时以 **响应头** 与 HTML meta 下发：响应头由 `WebResourceResponse` 携带，经 `components/embedder_support/android/util/web_resource_response.cc:106-141` → `android_stream_reader_url_loader.cc:298-324` → `content/browser/loader/navigation_url_loader_impl.cc:2124-2130`（进程内在浏览器侧直接 `PopulateParsedHeaders`，进程外转 network service 解析）→ `content/browser/renderer_host/navigation_request.cc:12305-12309`（`AddContentSecurityPolicies`）→ `content/browser/renderer_host/policy_container_host.cc:181-191` 进入文档策略；`file:` 属 local scheme，`content/browser/renderer_host/navigation_policy_container_builder.cc:250-253,312` 的 `IncorporateDeliveredPoliciesForLocalURL` 明确把响应投递的 CSP 追加进文档策略——因此该响应头覆盖文档首字节（含 `<head>` 之前执行的早期脚本）；meta 作字节级兜底（原字节与 BOM/`<meta charset>` 编码探测不变）。`frame-src`/`object-src 'none'` 关闭嵌套文档（`data:`/`blob:` 子文档不继承 connect-src）；非 `.html`/`.htm` 主文档按 `text/plain` 由宿主提供，不执行脚本。
  - `open`：导入/启用必须显式确认任意网络（`PackGrant.approves` 对 `Open` 要求 `networkOpenApproved`），页面 connect 类使用 `ws: wss: http: https:` 四个 scheme 源；同样关闭嵌套文档。
  - 三档下 `shouldInterceptRequest` 仍只放行修订目录内 `file:` 资源，fetch/XHR/EventSource/子资源等 URL 加载不因声明放行；页面级 WS 走 WebView 网络栈，**不计入包网络诊断与配额**——需要计量/诊断的网络访问仍应走包运行时原语。
- `allowFileAccessFromFileURLs`/`allowUniversalAccessFromFileURLs`/`domStorage`/`allowContentAccess` 全部关闭，file 页面不能 XHR 其他本地文件或跨源网络；不注入书源 JS 桥、不共享书源 Cookie。
- 按访问构建：进入页面才解析文件；`onResume` 校验挂载点仍在快照，否则结束页面（卸载即撤）。

界面侧行为要点（快照驱动）：

- 阅读菜单动态区追加在 `ui.buttons` 声明的包按钮**之后**，不进入 `ReaderMenuConfig` 用户配置（内置 19 项逻辑键不动）；`ReadBookActivity.onResume` 首次触发一次仅元数据的 `manager.list()` 初始化。
- 发现页栏位以注册快照**版本号**驱动重建：导入/启停/卸载使版本变化时才重新调用栏命令，常规恢复不重复调用包代码。收到已发布快照时先同步撤下失效栏（不调用包命令），再异步为仍有效的栏取数；卸载某个包不会因为其他栏命令慢或超时而让旧栏留在前台。旧刷新即使更晚完成也不能把已撤下的栏写回（`PackExploreBarsLoader` 代次校验）。
- 我的 → 其它设置 → 「扩展页面」入口打开 `PackPagesActivity`（只列 `ui.pages` 声明，空态提示）；点击条目按声明路由到表单页或 WebView 页。列表刷新先取消旧任务，提交前再校验刷新代次与快照版本，旧快照晚到不能覆盖卸载后的新列表（`PackPagesListLoader`）。
- `ui.icons[]` 当前渲染面为扩展包管理列表行：每包展示声明的**第一个**图标。导入时校验扩展名与单文件 ≤512 KB；显示前在 IO 线程做边界解码，任一边 ≤512 px（`PackUiMounts.MAX_ICON_DIMENSION_PX`）才解码位图渲染。超限、文件缺失或不可解码都以状态行红牌文本呈现，图标不显示、不静默缩放；未声明图标的行保持原版布局。

## 12. 内容 hook 命令契约（阅读净化环节）

manifest 的 `hooks[]`（见 `docs/pack-spec.md` §13）声明 hook 后，宿主在阅读正文净化链的固定挂点调用该命令。挂点位于 `ContentProcessor.getContent`：净化/替换规则链执行完、特殊样式占位还原之后，重新加标题与分段之前——hook 看到的是已去重复标题、已重分段、已简繁转换、`adaptSpecialStyle` 开启时含还原 `<...>` HTML 片段的纯文本；hook 的输出随后由宿主加标题并按行 trim+段落缩进（空行丢弃），**标题不在 hook 范围内**。手动替换模式关闭替换链时 hook 仍会执行。

- 调用身份：`PackCaller.Host` + `PackEntryPoint.DirectCommand`，只要求命令在 manifest 中声明，**不需要** `source:true`；`expectedRef` 为已启用修订，包停用/卸载/升级后旧调用显式失败。多启用包按包 id 稳定排序、包内按声明顺序串行调用，前一个 hook 的输出是后一个的输入。`BROKEN` 状态的包与 `java.engineCall` 同款放行，调用成功即自愈。
- 入参（唯一 JSON 参数）：

  ```json
  {"content": "当章净化后的正文文本"}
  ```

- 返回（必须且只能是）：

  ```json
  {"content": "处理后的正文文本"}
  ```

  `content` 必须是非空字符串；返回空正文、非 JSON、非对象、缺字段或非字符串都按 `UNSUPPORTED` 红牌处理，正文保留调用前的原文。入参与返回均受 `MAX_JSON_CHARS = 1,048,576` 字符约束（含 JSON 转义），超长同样红牌且不执行调用。
- 超时：单次调用沿用 `PackExecutionPolicy` 默认 10s（硬上限 30s）；worker 队列容量为 1，与同包其他调用串行。
- 线程：宿主只在后台线程停靠等待（`invokeBlocking` 派发到包 worker）；hook 在主线程被调用属于宿主侧编程错误，运行器以 `PackThreading.requireNotMainThread` 显式拒绝。
- 失败语义：错误/超时/返回非法均为红牌——诊断进 AppLog 并向用户提示，**正文保留原文**，不静默降级、不把错误文本写进正文，也不影响后续包的 hook 继续执行。
- 作用域：hook 只挂阅读链路（`ReadBook.processChapterContent`，朗读与资源刷新同链路）；章节缓存写回（`BookHelp.saveContent`/`saveText`）、导出、Web 正文、搜索文本与编辑正文不经过 hook，因此 hook 输出永不落盘，包停用/卸载后下一次加载即撤销。相应已知边界：阅读正文与搜索/替换预览/导出文本的口径可能不一致（见 `docs/pack-spec.md` §17）。

## 12.1 定时任务命令契约（AutoTask 集成）

manifest 的 `tasks[]`（见 `docs/pack-spec.md` §13.1）声明后，宿主把它投影成一条既有的 `AutoTaskRule`（id 为保留命名空间 `pack_task:<packId>:<taskName>`），由既有 `AutoTaskScheduler` 按 cron 调度。到期时 `PackTaskRunner` 以
`PackCaller.Host` + `PackEntryPoint.DirectCommand(task.command)` 调 `PackManager.invokeBlocking`，入参固定为空字符串 `""`（`argJson = ""`）。

- 执行门：包必须已安装；状态为 `ENABLED` 或 `BROKEN`（`BROKEN` 放行以自愈，与 `java.engineCall`/hook 一致）；声明 `SCHEDULER` 能力；当前 manifest 仍声明同名 task 且其 `command` 存在。`DISABLED` → `PACK_DISABLED`，`NEEDS_RESTART` → `NEEDS_RESTART`，任务/命令消失 → `COMMAND_NOT_FOUND`，均为显式红牌并写入该行 `lastError`/`lastLog`。
- 返回：包命令的返回值作为任务结果文本存入 `lastResult`（≤500 字符）与 `lastLog`；不解析 `AutoTaskProtocol` 的 `notify`/`refreshToc` 动作。任务自身需要落盘的可核验结果请用包的 KV/日志原语（`PackContext`）写进包自己的存储。
- 批次与预算：扩展包任务与普通脚本任务排在同一自动任务批次里，受每条 90s、每批 120s 的预算约束；批次截止前未开始的任务留在检查点中，由下一批优先续跑。权限门与包自身超时只在 `PackTaskRunner` 判定，批次不重复校验。
- 超时/配额：单次包调用沿用包 worker 的默认 10s、硬上限 30s 与队列容量 1，与同包其他调用串行；包返回超时是 `TIMEOUT` 红牌（计为失败）。只有 90s 任务预算先于包执行器得出定论（批次拿到 `null` 结果）时，才由批次记录超时失败；若包执行器恰在超时瞬间已落库，`AutoTask.updateRunState` 的快照校验会拒绝批次回写。
- 落库：包命令得出定论（成功、红牌或包自身超时）后，`PackTaskRunner` 在 `NonCancellable` 中直接写入 `lastRunAt`/`lastResult`/`lastError`/`lastLog`，是这类任务行运行状态的唯一写入点，批次回调 `AutoTaskRunner.recordBatchResult` 不会重复写；只有批次预算先超时且无定论时由批次写超时失败。调试运行（`persist=false`）不写任务行。
- 诊断（`#1505`）：开启“记录日志”后，自动任务以 `AutoTaskDiag` 记录 `schedule`/`batch`/`stop`/`finish` 固定事件与批次计数；扩展包与普通任务计入同一批 `batch` 统计（90s 任务预算超时单独计 `timeout`，包自身超时/红牌计 `failure`），诊断行不含扩展包名、任务名、脚本、返回值或凭据。
- 首次调用才执行：导入/启用只生成投影行，不加载组件；首次到期才经 provider 懒加载。
- 停用方式：设置 → 自动任务里的行内开关（只改 `enable`）；停用扩展包不删行（执行门拦截），卸载扩展包删除全部投影行。全局「运行自动任务」开关关闭时不会调度。
- cron：与既有 `AutoTaskRule` 使用同一个 `CronSchedule` 解析与 `nextTimeAfter` 语义；语义非法（越界、步长 0、不存在的日期）会生成可见但停用的行并写 `[MANIFEST_INVALID]` 红牌，不会静默忽略。
- 配套样例：`sample-packs/demo-task-tick/`（`cron: "* * * * *"`，命令 `run-tick` 写包 KV）。设备测试 `Batch4SamplePackTriadDeviceTest` 已在 emulator-5554（Android 16/API 36）实测 JobScheduler 真实触发、行停用后无新 tick、重新启用只执行一次；XML/logcat 证据见 `.zcode/b4-item19-device-xml/`。

## 12.2 deviceProfile 读取契约（JS/DEX/native）

manifest 的 `deviceProfile`（见 `docs/pack-spec.md` §13.2）声明后，三个运行时读**同一份生效值**：
manifest 声明的字段＝覆盖值，未声明的白名单字段＝宿主真值（由 app 层注入 `Build`/`appCtx` 映射，框架模块不读 `Build`）。
闭合键集（8 个）：`packageName`、`filesDir`、`dataDir`、`ro.product.model`、`ro.product.manufacturer`、
`ro.product.brand`、`ro.build.version.release`、`ro.build.version.sdk`。

- **JS**：`__packApi.device` 只读子对象（sealed，仅当 manifest 声明段时安装）：
  - `device.get()`（无参）→ 全量快照纯对象（每次调用新建副本并 sealed，脚本改动不回写宿主视图），键为上述 8 个闭合名，值为字符串或 `null`（真值缺失且未覆盖）。
  - `device.get(name)` → 单值字符串或 `null`；`name` 不在闭合键集＝`INVALID_REQUEST` 红牌（非静默 null）。
  - 无 setter/删除函数；段未声明的包**没有** `device` 成员（`typeof __packApi.device === "undefined"`），读取该成员是普通 JS `undefined` 访问，不是框架错误。
- **DEX**：`context.device`（`PackDeviceView?`，未声明段＝null，此时 `PackContext` 其余成员行为与旧版逐字节一致）：
  - `context.device.get(name)` 严格版（闭合键外抛 `INVALID_REQUEST` `PackException`）；`getOrNull` 为 native/JNI 路径的非抛出版本。
  - `context.device.applicationInfo()` 返回 Shadow 式 fake `android.content.pm.ApplicationInfo`（仅 `packageName`/`dataDir` 两个字段是 ApplicationInfo 真实字段，从生效值拷贝；`filesDir` 是 Context 级语义，请直接读 `context.device.filesDir`）。**该对象是给可信进程内代码的兼容数据载体，不是安全隔离，也不附属于任何 Context/PackageManager，不授予宿主能力**；不重定向真实存储（包真实文件仍经 `context.storage` 在自身 `data/` 目录）。
- **native**：`pack_host_api_v1.get_device_property`（尾部追加，`struct_size` 兼容，返回码语义见 §5）。包未声明段时指针为 NULL（零新面）；键集同上；`UNAVAILABLE` 覆盖「键不在白名单」与「无值」两种情况。
- 三处共同语义：值≤256 字符、非空白、无控制字符（manifest 侧校验，真值侧由宿主保证）；覆盖值只影响**声明包自身**观察到的宿主语义，不改变宿主、其他包或存量书源的任何值。
- 配套样例：`sample-packs/demo-device-profile/`（覆盖 `packageName`/`filesDir`/model/sdk，未声明 brand/manufacturer/release/dataDir 透传）。设备测试 `Batch4SamplePackTriadDeviceTest` 已在 emulator-5554 实测覆盖值与真机透传；`applicationInfo()` 与 native 回调的设备端执行仍需批末统一门禁。

## 13. 未实现 / 未验证

- 验证状态（2026-11-29 第 3 轮同步）：工作流统一门禁已执行并通过（debug 变体）——`app` JVM 单测 2251 用例 0 失败（2 skipped）、`modules:pack` debug JVM 单测 271 用例 0 失败（1 skipped）、连接设备测试 40 用例 0 失败、`lintAppDebug` 0 errors（1045 warnings）、debug APK 构建产物存在；结果文件见 `app/build/test-results/`、`app/build/outputs/androidTest-results/connected/debug/` 与 `app/build/reports/lint-results-appDebug.txt`。本文本次同步（第 3 轮）未另行运行 Gradle；release 变体单测/构建不在本次 P1 验证声明内。
- 批八 §3.1 代理与 §14 X1：W1-A/W2-A 的 JVM 契约（Direct/HTTP 代理/SOCKS5 RFC1929/逐跳白名单/按代理键复用/并发 close/错误与 requestId/旧 ABI）与 W1-B 的 Node 工具（`tools/pack-diff.test.mjs` 28 条、`tools/build-reference-vectors.mjs --check`）已执行并通过；**未跑真实设备宿主代理链路、真实 App MCP 双端与真实 `pack_metrics` 设备调用**（归第二段）。已知 D2（无凭证 HTTP 代理 CONNECT 后 TLS 失败被误归 `PROXY_AUTH_FAILED`）在 W2-A/W2-B 报告中仍为红灯，修复后需按实际行为复核 §3.1 的分类文字；本文件不宣称该边界已通过。
- §11 WebView 页分档网络隔离（`none`：`blockNetworkLoads` + `connect-src 'none'`；`patterns`/`open`：CSP `connect-src` 白名单，2026-11-29 P1 修复、2026-11-30 第 4 轮补白名单契约）的机制对照公开源码论证：Chromium `android_webview/browser/aw_content_browser_client.cc`（WS 拒绝仅由 BlockNetworkLoads 触发）、`android_webview/common/aw_features.cc`（`kWebViewBlockNetworkLoadsForWebSockets` 默认开启）、`android_webview/browser/aw_settings.cc` + `AwSettings.java`（设置存取）、Blink `modules/websockets/websocket_common.cc`（WS 建连前校验 connect-src）与 `dom_websocket.cc`（拒绝时异步派发 error）；官方 `WebSettings`/`WebViewClient`/`WebResourceResponse` 文档核实默认值与 file 拦截范围。注入算法经脱离 Gradle 的 Java 镜像 16 向量机械自检（插入位置/编码对齐/字节保真）；JVM 单测（`PackPageNetworkIsolationTest`）、契约断言（`PackUiMountsContractTest`）与设备级 PoC（`PackWebPageNetworkIsolationDeviceTest`：真实 activity + 真实导入的未声明 network 的 mock 包，断言 wss 被拒并触发 connect-src 违规）已落码，由工作流统一门禁执行。2026-11-29 第 1 轮门禁定向实跑：机制断言全部达预期（`blockNetworkLoads=true`、CSP meta 注入 `META_OK`、WS 未进入 OPEN 即被拒、wss 与 https 探测均触发 `securitypolicyviolation`），唯探测脚本误读事件上**不存在的** `directive` 属性（真机恒 `undefined`）导致断言失败——Blink `core/events/security_policy_violation_event.idl` 只定义 `violatedDirective`/`effectiveDirective`，`core/frame/csp/content_security_policy.cc` 对 connect 类违规把二者填为 `"connect-src"`；第 2 轮改读 `e.violatedDirective` 后，门禁复跑通过：`PackWebPageNetworkIsolationDeviceTest.webPageRefusesWebSocketUnderTheBothIsolationLayers`（第 4 轮拆分为 `webPageWithoutNetworkDeclarationRefusesWebSocket`）在连接设备套件（40 用例，0 失败）中通过，断言覆盖 `blockNetworkLoads=true`、宿主 CSP meta 注入 `META_OK`、wss 触发 `connect-src@wss://` 违规、WS 未进入 OPEN、fetch 被拒与包内 `rel.js` 正常加载；JVM 侧 `PackPageNetworkIsolationTest`（16 用例）与 `PackUiMountsContractTest`（6 用例）同批 0 失败。2026-11-30 第 4 轮（白名单 WS）：`PackPageNetworkIsolation.cspFor`（`none`/`patterns`/`open` → CSP）、`PackUiMounts.networkPolicy`（只认与渲染 ref 同一修订的 manifest，缺失/不一致 fail-closed 到 `none`）与主文档「CSP 响应头 + HTML meta」双通道已落码；设备断言升级为两个方向——未声明 network 仍 `blockNetworkLoads=true` 且 wss 被拒，声明白名单时 `blockNetworkLoads=false`，探测脚本刻意放在 `<head>` 之前，白名单外 wss 仍必须触发 connect-src 违规（证明响应头覆盖文档首字节），白名单内 wss 不得触发违规，两者均不进入 OPEN。**本轮按调度要求未运行 Gradle/JVM/设备测试**，新断言待统一门禁执行；第 1–3 轮门禁结果对应旧版「页面一律禁网」，不覆盖 `patterns`/`open` 路径。
- §11 UI 挂载命令契约的界面侧实现（`PackUiMounts`、`PackPagesActivity`/`PackFormPageActivity`/`PackWebPageActivity`、发现页栏位、阅读菜单动态区及 JVM/设备测试文件）已落码，由工作流统一门禁执行；`ui.icons` 首图标渲染、导入期 512 KB 与显示前 512 px 校验已随本批实现（见 §11），表单页字段类型扩展仍属后续批次。2026-11-29 第 1 轮门禁定向实跑：`PackUiMountsUiTest` 六用例中五个通过，`exploreBarMountsOnAccessAndWithdrawsOnUninstall` 失败于 MainActivity 首启「设置本地密码」对话框抢走窗口焦点——Espresso 的 `RootViewPicker` 在多根时优先返回 dialog 根，`onView` 只在对话框窗口内查找，主窗口已挂载的栏位报 `NoMatchingViewException`（栏位挂载本身已通过直接视图轮询断言）。第 2 轮在测试夹具里归一首启状态（`privacyPolicyOk`/`versionCode`/`password` 置为已处理，tearDown 恢复原值），不改产品行为；门禁复跑通过：`PackUiMountsUiTest` 六用例全部通过（连接设备套件 40 用例 0 失败）。
- §12 内容 hook 命令契约（`PackContentHook` 运行器、`ContentProcessor.getContent` 挂点、`ReadBook.processChapterContent` 接线及 JVM 测试文件）已落码，随工作流统一门禁执行：`PackContentHookTest`（10 用例）与 `ContentHookMountContractTest`（4 用例）均 0 失败；搜索/替换预览/导出/Web 正文不传 hook 的口径边界见 §12 末尾。
- §12.1 定时任务命令契约（`PackTaskSync` 投影、`PackTaskRunner` 执行门与 `AutoTaskRunner` 接线）已落码；本轮只跑 JVM 定向自测（解析/投影/执行门）。设备验收：`sample-packs/demo-task-tick/` + `Batch4SamplePackTriadDeviceTest` 于 2026-12-05 在 emulator-5554（Android 16/API 36）实测 JobScheduler 真实触发、停用 70s 无新 tick、重新启用只 +1；全量门禁仍由批末统一执行。
- §12.2 deviceProfile 读取契约（`api/PackDeviceProfile.kt`、`PackContext.device`、JS `device` 子对象、native `get_device_property` 尾部扩展与 `hello_native_smoke` 兼容用例、JVM header 契约测试）已落码；导入/更新确认与已装包详情的声明明示（`PackTextFormat`，en/zh，源码级接线契约测试 `PackDeviceProfileWiringContractTest`）亦已落码。设备验收：`sample-packs/demo-device-profile/` 已实测覆盖值与真机透传；`applicationInfo()` 数据载体与 native 回调的设备端执行、预编译老 ABI 样例库在扩展后宿主上的设备复载（归批四统一门禁）。
- 批四项 19 三个示范包（`demo-account-pool`/`demo-device-profile`/`demo-task-tick`）由
  `Batch4SamplePackTriadDeviceTest` 以生产 `prepareImport`/`commitImport`/`setEnabled`/`uninstall`
  管线真实导入并验证：3 tests / 0 failures / 0 errors（emulator-5554，Android 16/API 36，2026-12-05）；
  XML 与 logcat 见 `.zcode/b4-item19-device-xml/`。
- `sample-packs/demo-source-tools/` 与 `sample-packs/demo-sources/` 本轮只做了本机 Node 语法/命令冒烟、JSON 解析与 ZIP 条目校验，**未在 App 内导入、搜索或阅读验收**；教程 `docs/pack-authoring.md` 记录了实际执行的命令与输出。
- JS 沙箱的 Rhino 实装细节（`runtime/js/JsPackRuntimeProvider.kt`、`ContextPrimitives.kt`）与 DEX/native provider（`runtime/dex/`、`runtime/nativebridge/`）本轮只核对了契约层，未逐行复核。
- KV 键格式限制在 `PackKeyValueStoreImpl.kt`，本文不展开。
- `CRYPTO_UNSUPPORTED` 覆盖的算法集合见 §13.1（按 `primitives/PackCryptoImpl.kt` 实际映射逐项列出）；包作者勿假设超出 §13.1 列出的能力可用。

### 13.1 加密算法映射（`primitives/PackCryptoImpl.kt` 实际实现）

以下表格逐条对应当前源码中的 `mapDigest`、`mapHmac` 与 `cipher`/`decipher` 的分支，是**实现事实**，不属于 §13 的未验证项。别名匹配只发生在框架层；真正的算法实现由平台 JCA provider 提供，框架不安装、不替换 provider。

#### digest（`mapDigest`）

匹配前对输入 `trim`、转大写并把 `_` 替换为 `-`；空算法名＝`CRYPTO_UNSUPPORTED`。未命中时把 **trim 后的原名**（保留原始大小写）交给 `MessageDigest.getInstance`，因此不是封闭白名单，但也不代表目标平台一定实现。

| 识别名 | 映射到的 JCA 算法名 | 当前实现可用性 |
| --- | --- | --- |
| `MD5` | `MD5` | 平台 provider（常见 JDK/Android 提供） |
| `SHA1`、`SHA-1` | `SHA-1` | 平台 provider |
| `SHA224`、`SHA-224` | `SHA-224` | 平台 provider |
| `SHA256`、`SHA-256` | `SHA-256` | 平台 provider |
| `SHA384`、`SHA-384` | `SHA-384` | 平台 provider |
| `SHA512`、`SHA-512` | `SHA-512` | 平台 provider |
| `SHA3-256` | `SHA3-256` | **受平台 provider 影响**（旧 Android/JVM 可能不支持） |
| `SHA3-512` | `SHA3-512` | **受平台 provider 影响** |
| `SM3` | `SM3` | **受平台 provider 影响**（标准 OpenJDK 默认无；Android 依赖厂商 provider） |
| 其他非空输入 | trim 后的原名 | 交 `MessageDigest`，由 provider 决定；不存在时 `CRYPTO_UNSUPPORTED` |
| 空字符串 | — | `CRYPTO_UNSUPPORTED` |

#### HMAC（`mapHmac`）

匹配前 `trim`、删除 `-` 与 `_`、转大写；空 key（任意算法）＝`INVALID_REQUEST`。

| 识别名（归一化后） | 映射到的 JCA 算法名 | 当前实现可用性 |
| --- | --- | --- |
| `HMACMD5`、`MD5` | `HmacMD5` | 平台 provider |
| `HMACSHA1`、`SHA1` | `HmacSHA1` | 平台 provider |
| `HMACSHA224`、`SHA224` | `HmacSHA224` | 平台 provider |
| `HMACSHA256`、`SHA256` | `HmacSHA256` | 平台 provider |
| `HMACSHA384`、`SHA384` | `HmacSHA384` | 平台 provider |
| `HMACSHA512`、`SHA512` | `HmacSHA512` | 平台 provider |
| `HMACSM3`、`SM3` | `HmacSM3` | **受平台 provider 影响** |
| 其他 `HMAC` 前缀（归一化后长度 > 4） | `Hmac` + 后缀 | 交 provider，不保证；实际不存在时 `CRYPTO_UNSUPPORTED` |
| 其他（含空串） | — | `CRYPTO_UNSUPPORTED` |

#### cipher / decipher（封闭算法别名）

`spec` 整体 trim 后按 `/` 分 1～3 段，任一段空白＝`INVALID_REQUEST`；首段转大写后只接受下表别名（不在表内＝`CRYPTO_UNSUPPORTED`），后续 mode/padding 段转大写后原样交给 JCA（框架不校验组合可用性，也不猜默认值）。`cipher` 只用 `Cipher.ENCRYPT_MODE`，`decipher` 只用 `Cipher.DECRYPT_MODE`。

| 识别名 | JCA 算法名 | 约束与可用性 |
| --- | --- | --- |
| `AES` | `AES` | 平台 provider；mode/padding 组合由 provider 决定 |
| `DES` | `DES` | **仅列兼容能力，不建议用于新安全设计** |
| `DESEDE`、`3DES`、`TRIPLEDES`、`TRIPLE-DES` | `DESede` | **仅列兼容能力，不建议用于新安全设计** |
| `RC4`、`ARCFOUR` | `ARCFOUR` | **仅列兼容能力，不建议用于新安全设计**；禁 mode/padding，禁非 null IV |
| `SM4` | `SM4` | **受平台 provider 影响**；provider 缺失显式 `CRYPTO_UNSUPPORTED`，不用其他算法兜底 |
| `RSA` | `RSA` | 禁 IV；key 为 DER X.509 公钥或 DER PKCS#8 私钥；公钥方向 `decipher` 是验签式/公钥逆向用途，标准解密用 PKCS#8 私钥 |

补充：

- provider 无对应 transformation/padding 时 `Cipher.getInstance` 失败＝`CRYPTO_UNSUPPORTED`；spec/key/IV/块长/坏 padding 等＝`INVALID_REQUEST`。
- `SM3`／`SM4`／`SHA3-*` 与额外 `HMAC*` 后缀受平台 provider 影响：JVM 可用不代表所有 Android 版本可用，以目标设备实际 provider 为准。
- `DES`／`3DES`／`RC4` 只作为兼容既有数据的识别能力列出，不建议用于新安全设计。

## 14. 跨环境参考语料与 diff 工具（X1）

X1 是**作者/维护者侧**的离线比对工具链，不属于包运行时 API，也不改变 manifest 或 `packLib` 契约。它把同一份固定语料分别交给 App（Rhino）与 `tools/pack-check.mjs`（node:vm）执行，归一成同一交换对象后做字段级 diff；引擎差异只能按预先声明的白名单记为环境差异，普通结果不一致仍判失败。

**文件与职责**

| 路径 | 作用 |
| --- | --- |
| `sample-packs/reference-vectors/vectors.json` | 唯一输入真源：14 个固定向量（id/selfTestName/operation/input/expected/resultEncoding/environmentPolicy/provenance） |
| `sample-packs/reference-vectors/main.js`、`pack.json`、`reference-vectors.zip`、`artifact.json` | 由 `tools/build-reference-vectors.mjs` 确定性生成；`artifact.json` 记录 ZIP 条目顺序、固定 mtime、逐条目与整体 SHA-256 |
| `tools/build-reference-vectors.mjs` | 语料校验、用 `node:crypto` 独立重算 expected、生成上述产物；`--check` 只校验不写文件 |
| `tools/pack-check.mjs` | 离线执行同一 ZIP 的声明自检（node:vm，不是 Rhino 安全边界） |
| `tools/pack-cross-env.mjs` | 通过本机/可信局域网 MCP（默认 `127.0.0.1:1236`、`/mcp`、`X-Legado-Token`）采集 App 侧 `pack_selftest` 与只读 `pack_selftest_report`，写原始响应、无头 transcript 与 binding |
| `tools/pack-diff.mjs`、`tools/pack-diff-core.mjs`、`tools/pack-diff.schema.json` | 三输入适配、时间/身份归一、diff 与退出码；只读本地文件，不联网、不执行包代码 |
| `tools/pack-diff.test.mjs` | 语料生成/三适配器/环境白名单/退出码/采集器 mock 用例 |

**语料与自检返回**

- 每个向量一条独立空参 `selfTest`（`argJson=""`）；命令返回纯 JSON `{corpusId, corpusSha256, caseId, inputSha256, operation, result}`，`result` 必须是运行时经 `__packApi` 实际计算的值，不能回显 expected。
- 输入编码显式：字符串 `utf8`、二进制 `hex` 或标准 padded Base64，不能混用；digest/HMAC 输出小写 hex，cipher/decipher 输出原始字节标准 Base64。
- `corpusSha256` 定义为规范化 JSON 的 UTF-8 SHA-256：递归排序对象键、数组保序、无空白、无尾换行。当前 `corpusId=pack-reference-v1`、`corpusSha256=442934e6275b1f14504c5dd525b12505949274f43097fbd77517866fca654364`。
- **顺序约束**：两个 `cryptoDecipher` 用例必须放在 manifest/语料最后。`tools/pack-check.html` 的 `sessionUnverified` 会在首条解密桩调用后向同一 sandbox 的后续 job 传播；把解密用例放前面会把本应 PASS 的确定性用例标成 `UNVERIFIED_WITH_RESULT`。
- 生成器不使用时钟、不联网、不读取 App/pack-check 报告；`--check` 发现语料改动未再生成时退出 1，expected 与独立重算不符时退出 2。

**标准流程**

```bash
# 1. 语料与生成物一致
node tools/build-reference-vectors.mjs --check

# 2. 工具端报告（同一 zip）
node tools/pack-check.mjs --json sample-packs/reference-vectors/reference-vectors.zip > tool.json

# 3. App 端采集（令牌只从环境变量或受保护文件读取，不接受 argv 明文）
node tools/pack-cross-env.mjs \
  --pack-id reference-vectors \
  --artifact sample-packs/reference-vectors/reference-vectors.zip \
  --corpus sample-packs/reference-vectors/vectors.json \
  --out-dir .zcode/batch8-cross-env/<runId> \
  --port 1236 --token-env LEGADO_TOKEN

# 4. 归一化 diff
node tools/pack-diff.mjs \
  --left .zcode/batch8-cross-env/<runId>/app-selftest-call.json --left-format mcp \
  --right tool.json --right-format pack-check \
  --corpus sample-packs/reference-vectors/vectors.json \
  --binding .zcode/batch8-cross-env/<runId>/binding.json --out diff.json
```

- `--left-format`/`--right-format` 支持 `mcp`（PackJson.report 封套，text 与 structuredContent 必须一致）、`codec`（磁盘自检报告）与 `pack-check`（工具 `--json`）。`--right-format` 也可用同一集合；两侧不要求同格式。
- binding 必须含 `corpus{id,sha256}`、`artifact{file,sha256,size}`、`app{packId,revision,epoch,runId?}`；采集器还会写只读的 `mcp{endpoint,protocolVersion,...}`。diff 在比较前核对 corpus 摘要、artifact SHA-256、包 id、App ref/epoch；不一致或出现多包歧义均退出 2。
- 退出码：`0`＝共同可比项全部符合向量且差异仅限已声明环境差异（`allVerified=false` 会如实保留）；`1`＝实际值不一致、非预期 App 错误/超时、缺 case 或空比较面；`2`＝用法、输入、schema、binding/corpus/artifact 错误（含 `SCHEMA_UNMAPPED_FIELD`、未知 case、重复 case）。
- 输入上限：单文件 16 MiB、case ≤4096、JSON 深度 ≤64；只读本地文件，不修改原件，不输出空差异假成功。
- 环境差异白名单必须同时命中 **caseId + operation + 实际 status/code**（decipher 还要求工具 message 明确“未实现”）：`TOOL_DECIPHER_NOT_IMPLEMENTED`、`TOOL_HTTP_NOT_EXECUTED`、`TOOL_RUNTIME_NOT_EXECUTED`、`ENGINE_ERROR_SHAPE_DIFFERENCE`。App 非预期 `ERROR`/`TIMEOUT`、普通 SHA/AES 结果不一致、工具未命中白名单的 `UNVERIFIED`/`SKIP` 都不吸收。
- 时间只在已识别路径归一（App `startedAtEpochMs`/`finishedAtEpochMs`/`metrics.elapsedMs`/`metrics.workerCpuMs`/`cases[].elapsedMs`；工具 `generatedAt`/`selfTests[].elapsedMs`），规范视图置 null 并保留 observational 原值；`data` 中名为 `timestamp` 的业务字段与 message 文本照常比较。
- 采集器不安装包、不启动 MCP 服务、不修改令牌、不设置代理；transcript 不含 HTTP 请求头/token/session id，落盘前对全部输出做令牌扫描，命中即拒绝写入（退出 3）。报告不一致（runId 或完整结果不同）退出 4。
- 校验/比对工具**不新增代理执行能力或 proxy 参数**：它们不读取、不模拟、不设置宿主代理，代理行为本身只能在 App 内按 §3.1 验收。

**版本边界**：X1 工具链（含 `pack-cross-env.mjs` 依赖的 App 侧统一自检报告/绑定口径）随宿主 `3.26121801`（versionCode `38551`）同一发行版提供。更早的宿主仍可运行 `tools/pack-check.mjs` 的离线检查，但不能据此声明与本表同一 X1 契约；统一 diff 的 binding/`allVerified` 口径以本版本为准。
