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
| `cryptoDecipher` | `(spec, keyBase64, ivBase64?, dataBase64) → string` | **解密**（`Cipher.DECRYPT_MODE`）；自宿主 `3.2612xx00` 起提供（占位，发版时回填精确版号） |

**`cryptoCipher` 与 `cryptoDecipher`（加密/解密分离）**：旧 `cryptoCipher` 只做加密，签名、结果与错误行为保持不变；解密必须调用新增的 `cryptoDecipher`。两者共享 spec/算法映射，但互不代替——框架不会用加密结果回答解密请求。

- JS 精确形式：`__packApi.cryptoDecipher(spec, keyBase64, ivBase64, dataBase64)`。**四个位置固定**；IV 无值时第三位写 `null` 或 `undefined`（`optionalString` 同款解析），空字符串表示提供了空 IV，二者不等价；不得把 `dataBase64` 移到第三位。
- `spec`：`ALG[/MODE[/PADDING]]`，与 `cryptoCipher` 同款解析（整体 trim、1～3 段、无空白段）；算法 token 大小写不敏感，mode/padding 转大写后交真实 JCA provider。框架不猜方向、不自动换算法或 padding，也不宣称任意 mode/padding 组合在目标平台可用。
- key/IV/data：`keyBase64` 为原始 key bytes；RSA 接受 DER PKCS#8 私钥或 DER X.509 公钥，PEM／PKCS#1 文本不自动解码（`INVALID_REQUEST`）。**RSA 语义点名：X.509 公钥方向的 `decipher` 是验签式／公钥逆向用途（与旧 `cryptoCipher` 的公钥优先顺序一致），不是标准 RSA 解密；标准 RSA 解密请用 PKCS#8 私钥。** `ivBase64` 为 `null` 表示未提供；RSA／RC4／ARCFOUR 禁非 null IV（含空数组）；CBC/CTR 等缺失 IV 由 JCA 拒绝，框架不生成随机 IV 假装成功。`dataBase64` 为原始密文字节。
- 返回编码：解密后**原始明文字节**的 RFC 4648 标准带 padding Base64 字符串（二进制安全：明文可含 NUL／非 UTF-8，不做文本解码猜测）；入参族同为标准 Base64，空字符串表示空 bytes；结果受 `MAX_JSON_CHARS = 1,048,576` 上限约束。
- 能力与错误：需要 `CRYPTO`（未声明＝`PERMISSION_DENIED`）；不认识算法、provider 缺 transformation 或 padding＝`CRYPTO_UNSUPPORTED`；spec/key/IV/块长/坏 padding 等＝`INVALID_REQUEST`；取消保持 `PackCancelledException` 原类型；诊断 path 为 `crypto.decipher`。错误信息不包含 key、IV、密文或明文。
- provider：框架不安装、不替换 JCA provider；SM4 等只有在宿主 provider 真实实现时可用，缺失即显式 `CRYPTO_UNSUPPORTED`，不会用别的算法兜底。
- 版本边界：`cryptoDecipher` 自本批实际发行的宿主版本起提供，占位 `3.2612xx00`（**发版时回填精确版号**，发布说明同步）。更早的宿主没有该函数，调用会显式缺函数失败；旧宿主上的 `cryptoCipher` 语义不变。包可用 `typeof __packApi.cryptoDecipher === 'function'` 探测并在旧宿主提示“宿主过旧请升级”（作者侧优雅降级），框架侧仍 fail-loud，禁止回落 `cryptoCipher` 冒充解密。`packLib` 保持 `1.0.0`，manifest 版本门不变。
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
- 请求头禁 `Host`、`Content-Length`、`Transfer-Encoding`（宿主控制）；头名/头值有格式与长度上限。
- `bodyBase64` 为 RFC 4648 标准 Base64；省略/null 表示无 body。
- `cookieJar`：可选字符串，选择**独立命名 Cookie 罐**（落盘 `cookies/<name>.json`）；省略/null＝默认罐（`cookies.json`），行为与旧版逐字节兼容。名称规则与 `RelativePath` 单段同款边界再收紧：非空、1..64 字符、字符集 `[A-Za-z0-9._-]`、禁首尾点/空白、禁路径分隔符与盘符形态、保留名 `cookies`（大小写不敏感，避免与默认罐文件 `cookies.json` 冲突）拒绝；命名罐每包上限 8 个（超出＝`IMPORT_LIMIT_EXCEEDED` 红牌；每罐沿用 256 条/512 KB 限额，先例＝`PackCookieJar` 限额）。不同罐串行/并发请求互不可读，手动重定向逐跳全程留在所属罐；`cookieClear` 只清指名罐。客户端关闭/修订失活后 execute 与 cookieClear 均 fail-closed。
- 响应对象：`statusCode`(100–599)、`headers`、`finalUrl`、`contentLength`（可 null）、`bodyBase64`（可为空串）。
- **非 2xx 仍是正常响应对象**；传输/策略/尺寸/取消失败抛类型化 `PackException`，绝不伪造 HTTP 状态。
- 上限：HTTP JSON ≤24,000,000 字符；请求体 ≤1 MiB；响应体 ≤16 MiB；`maxResponseBytes` 不得超宿主上限。重定向逐跳按网络策略校验。
- DEX 组件经 `PackContext.http` 直调：`PackHttpRequest.cookieJar` 字段同名同规则（实现在 `PackHttpClientImpl` 内自校验，不依赖 JSON 编解码），`PackHttpClient.cookieClear(jar)` 与 JS 侧语义一致。
- 配套样例：`sample-packs/demo-account-pool/`（`demo-account-pool.zip`）用 `acct-a`/`acct-b` 两个命名罐做 A→B→A 轮换；设备测试 `Batch4SamplePackTriadDeviceTest` 通过 mock 服务逐请求证明罐间互不污染、默认罐独立、clear/卸载无残留。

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

稳定 wire 值（新增允许，既有值不变）。红牌（RED_CARD，必须展示）：`MANIFEST_INVALID`、`MANIFEST_SCHEMA_UNSUPPORTED`、`PACKLIB_INCOMPATIBLE`、`COMPONENT_MISSING`、`PERMISSION_DENIED`、`TOOL_CONFLICT`、`ROUTE_CONFLICT`、`REGISTRATION_CONFLICT`、`NATIVE_PLATFORM`、`LOAD_FAILED`、`TIMEOUT`、`NEEDS_RESTART`、`RESIDUAL_FILES`、`CRYPTO_UNSUPPORTED`、`PACK_NOT_FOUND`、`PACK_DISABLED`、`COMMAND_NOT_FOUND`、`IMPORT_LIMIT_EXCEEDED`、`IO_FAILED`、`SELFTEST_FAILED`、`UNSUPPORTED`、`INTERNAL`。WARNING：`INVALID_REQUEST`、`NETWORK_OPEN_REQUIRES_CONSENT`。INFO：`CANCELLED`。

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
- 超时/配额：沿用包 worker 的默认 10s、硬上限 30s 与队列容量 1，与同包其他调用串行；超时是 `TIMEOUT` 红牌。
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
