# reference-vectors（确定性跨环境参考语料包）

X1 跨环境比对（批八 P0）的第一份固定语料。目标：同一包在 **App（Rhino）** 与
**tools/pack-check.mjs（node:vm）** 两端执行同一组固定输入，把结果归一为同一
`schemaVersion=1` 交换对象后做字段级 diff；环境差异只能按预先声明的白名单命中，
不能把产品差异吸收成“引擎不同”。

本目录同时是 `tools/pack-diff.mjs` 的语料输入与 App 自检包。**`vectors.json` 是唯一
输入真源**；`main.js`、`pack.json`、`reference-vectors.zip`、`artifact.json` 全部由
`tools/build-reference-vectors.mjs` 确定性生成，不要手改生成物。

## 目录

| 文件 | 作用 |
| --- | --- |
| `vectors.json` | 唯一输入真源：包元数据 + 14 个固定向量（id/operation/input/expected/provenance/environmentPolicy） |
| `main.js` | 生成物：内嵌规范化语料表，每个命令通过 `__packApi` 重新计算，不返回 frozen expected |
| `pack.json` | 生成物：每个向量一条独立空参 selfTest 命令（`argJson=""`，与宿主现状一致） |
| `reference-vectors.zip` | 生成物：`pack.json` → `main.js`，store 无压缩，mtime 固定 `2026-01-01T00:00:00Z` |
| `artifact.json` | 生成物：ZIP 条目顺序/mtime/逐条目 SHA-256 与 artifact SHA-256 记录 |

## 语料摘要（corpus SHA-256）

`corpusSha256` = 对 `vectors.json` 规范化 JSON 的 UTF-8 字节取 SHA-256：

- 递归排序对象键；数组保序；
- 无空白字符；末尾无换行；
- 编码显式：字符串按 UTF-8、二进制输入显式 `utf8` / `hex` / 标准 padded Base64；
- 摘要由 `tools/build-reference-vectors.mjs` 与 `tools/pack-diff-core.mjs` 各自用同一
  规范化算法计算；绑定文件、内嵌表和 diff CLI 三方必须一致，否则退出 2。

当前语料：`corpusId=pack-reference-v1`，`corpusSha256=442934e6275b1f14504c5dd525b12505949274f43097fbd77517866fca654364`。

## 向量清单（14）

| caseId | operation | 来源/语义 |
| --- | --- | --- |
| `nist-sha256-abc` | cryptoDigest | FIPS 180-4 SHA-256("abc") |
| `nist-sha256-empty` | cryptoDigest | FIPS 180-4 SHA-256(空串) |
| `nist-aes128-ecb-block` | cryptoCipher | NIST SP800-38A F.1 单块 ECB |
| `nist-aes128-cbc-block` | cryptoCipher | NIST SP800-38A F.2 单块 CBC |
| `nist-aes128-ctr-block` | cryptoCipher | NIST SP800-38A F.5 单块 CTR |
| `legacy-md5-fixed` / `legacy-md5-empty` | cryptoDigest | 批七 `vector-five-functions.js` 的固定输入/成功语义；MD5 仅为兼容，不是安全推荐 |
| `legacy-digest-sha256` / `legacy-digest-md5` | cryptoDigest | 批七 `java.digestHex` 语义 |
| `legacy-hmac-sha256` / `legacy-hmac-md5` | cryptoHmac | 批七 `java.HMacHex` 语义 |
| `legacy-aes-cbc-pkcs5-encrypt` | cryptoCipher | 批七固定 key/IV/明文 → 固定 Base64 密文 |
| `nist-aes128-cbc-decipher-block` | cryptoDecipher | NIST CBC 固定密文 → 固定明文；工具显式未实现 |
| `legacy-aes-cbc-pkcs5-decipher` | cryptoDecipher | 批七 `java.aesDecodeToString(固定密文)` 成功语义；工具显式未实现 |

说明：

- 批七 `java.aesEncodeToString` 旧实现实际调用 `decryptStr`，属遗留缺陷；本语料按
  **文档化加密语义**用 `__packApi.cryptoCipher` 复现固定密文（批七
  `aux_helper_encrypt_base64` 已证实该明密文对）。
- digest/HMAC 结果统一为小写 hex；cipher/decipher 结果统一为原始字节的标准 Base64。
  这符合“输出原始字节的 hex/Base64、不对随机算法作密文逐字节比较”。

## 自检返回契约

每条命令返回纯 JSON：

```json
{
  "corpusId": "pack-reference-v1",
  "corpusSha256": "...",
  "caseId": "<caseId>",
  "inputSha256": "<规范化 input 的 SHA-256>",
  "operation": "cryptoDigest | cryptoHmac | cryptoCipher | cryptoDecipher",
  "result": "<hex 或 Base64>"
}
```

`result` 是运行时经 `__packApi` 实际计算的值；`expected` 只存在于 `vectors.json`，
`main.js` 不内嵌 expected，避免“返回答案冒充运算”。

## 环境差异白名单（四类）

环境声明固定为 `app-rhino` / `node-vm`（浏览器运行另列 `browser-worker`）。白名单必须
同时命中 **caseId + 该 case 的 operation + 实际 status/code（decipher 还要求 message
含“未实现”）**，才会记为 `environment_difference`：

| 类型 | 工具端精确形态 | reasonCode |
| --- | --- | --- |
| 解密未实现 | `UNVERIFIED` + `CRYPTO_UNSUPPORTED` + message 含“未实现” | `TOOL_DECIPHER_NOT_IMPLEMENTED` |
| HTTP 未执行 | `UNVERIFIED` + `UNVERIFIED_TOOL` + message 含“不联网” | `TOOL_HTTP_NOT_EXECUTED` |
| DEX/native 未执行 | `UNVERIFIED` + `UNVERIFIED_RUNTIME` + message 含“未验证” | `TOOL_RUNTIME_NOT_EXECUTED` |
| 引擎错误形态差异 | 预先指定的 `FAIL` + 精确 code + message 片段 | `ENGINE_ERROR_SHAPE_DIFFERENCE` |

普通 deterministic 数据不一致、App 非预期 `ERROR`/`TIMEOUT`、工具未命中白名单的
`UNVERIFIED`/`SKIP` 都不吸收，diff 退出 1。

**顺序约束（重要）**：两个 `cryptoDecipher` 用例必须放在 manifest/`vectors.json` 的
最后。`tools/pack-check.html` 的 `sessionUnverified` 在首条解密桩调用后会对同一
sandbox 的后续 job 传播，如果解密用例不在最后，后面本应 PASS 的 deterministic 用例
会被标成 `UNVERIFIED_WITH_RESULT`。`tools/pack-diff.test.mjs#the generated pack passes
tools/pack-check with twelve passes and two declared decipher unverified cases` 固定了
该顺序与结果。

## 构建与校验

```bash
# 重新生成 main.js / pack.json / reference-vectors.zip / artifact.json
node tools/build-reference-vectors.mjs

# 校验生成物与 vectors.json 完全一致（不写文件）
node tools/build-reference-vectors.mjs --check
```

生成器独立校验 expected：用 `node:crypto`（与 pack 原语、与 pack-check.html 相互独立）
重算每个向量；expected 不一致直接退出 2。生成过程不使用时钟、不联网、不读取任何
App / pack-check 报告。ZIP 使用固定条目顺序、固定 mtime、store 无压缩，因此
`artifact SHA-256` 可复现；`artifact.json` 是唯一记录处。

## 双端比对（离线）

```bash
# App 原件（MCP 封套或磁盘 codec）  vs  tools/pack-check.mjs --json
node tools/pack-check.mjs --json sample-packs/reference-vectors/reference-vectors.zip > tool.json

node tools/pack-diff.mjs \
  --left app-selftest-call.json --left-format mcp \
  --right tool.json --right-format pack-check \
  --corpus sample-packs/reference-vectors/vectors.json \
  --binding binding.json --out diff.json
```

`--left-format/--right-format` 支持 `mcp`（PackJson.report，text 与 structuredContent
必须一致）、`codec`（SelfTestCodec 磁盘报告）与 `pack-check`。退出码：

- `0`：共同可比项全部符合向量，且差异仅限已声明环境差异（此时 `allVerified=false`
  会如实列出）；
- `1`：实际值不一致、非预期 App 状态、缺 case、空比较面；
- `2`：输入/schema/绑定错误（含 `SCHEMA_UNMAPPED_FIELD`、corpus/artifact 哈希不一致、
  多包歧义）。

时间只归一三条已识别路径族：App `startedAtEpochMs`/`finishedAtEpochMs`/
`metrics.elapsedMs`/`metrics.workerCpuMs`/`cases[].elapsedMs`，工具 `generatedAt`/
`selfTests[].elapsedMs`；规范比较视图置 null，原值进 `observational`。`data` 内名为
`timestamp` 的业务字段与 message 文本照常比较，不会被抹掉。

## App 采集器（本段未跑真实双端）

```bash
# 令牌只从环境变量或受保护文件读取；不进 argv、不落盘、不写 HTTP 头
node tools/pack-cross-env.mjs \
  --pack-id reference-vectors \
  --artifact sample-packs/reference-vectors/reference-vectors.zip \
  --corpus sample-packs/reference-vectors/vectors.json \
  --out-dir .zcode/batch8-cross-env/<runId> \
  --port 1236 --token-env LEGADO_TOKEN
```

采集器只做 `initialize → notifications/initialized → pack_selftest →
pack_selftest_report`，写原始 JSON-RPC 响应、无 HTTP 头的 transcript 与 binding；
不安装包、不启动服务、不改令牌、不设代理。写入前会把所有输出与令牌做一次扫描，
发现令牌回显即拒绝落盘（退出 3）。

## 验证状态（2026-12-11，W1-B 本段）

- `node tools/build-reference-vectors.mjs --check` 通过；
- `node --test tools/pack-diff.test.mjs` 28 用例全绿（含真实 `tools/pack-check.mjs`
  对同一 zip 的 node:vm 执行、三适配器、环境白名单、退出码与 loopback mock 采集器）；
- `node --test tools/pack-check.test.mjs` 回归全绿；
- **未运行真实 App MCP 双端**：本段只交付工具链与模拟 App 原语沙箱，真实 App 导入 /
  `pack_selftest` / diff 证据在第二段执行；本目录任何内容都不构成 App 通过证据。