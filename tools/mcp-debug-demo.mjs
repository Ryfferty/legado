#!/usr/bin/env node
/*
 * tools/mcp-debug-demo.mjs — 批九 MCP 调试控制面离线协议演示／取证脚本。
 *
 * 仅使用 Node 内置模块（node:http / node:fs / node:path / node:url / node:util /
 * node:crypto / node:buffer / node:process），无 npm 依赖；从仓库根运行。
 * 真实遵循 docs/mcp-debug.md §1/§7 的 MCP Streamable HTTP 形状（/mcp、X-Legado-Token、
 * initialize / notifications/initialized / tools/list / tools/call / GET SSE / DELETE）。
 *
 * 严格 CLI：
 *   node tools/mcp-debug-demo.mjs --config <受保护本地配置.json> --out <本轮证据目录>
 *   node tools/mcp-debug-demo.mjs --help | -h
 *
 * 退出码：0=全部执行步骤通过；1=协议断言/步骤/清理失败或脱敏扫描发现泄漏；2=用法/配置错误。
 * 脚本不执行 adb、不启动模拟器、不修改仓库文件；只读配置（pack.import=true 时另只读 ZIP），
 * 只写 --out 目录内 evidence.json / summary.txt / redaction-check.json。
 * 所有敏感信息（token、错误 token、X-Legado-Token/Authorization 头）绝不打印或写入证据。
 */
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { createHash } from 'node:crypto';

const SCRIPT_REL = 'tools/mcp-debug-demo.mjs';
const SCHEMA_VERSION = 1;
const MCP_PATH = '/mcp';
const DEFAULT_PROTOCOL_VERSION = '2025-06-18';
const MAX_BODY_BYTES = 4 * 1024 * 1024;
const MAX_EVIDENCE_TEXT = 4096;
const MAX_EVIDENCE_ARRAY = 200;
const MAX_PACK_ZIP_BYTES = 1048576;

const EVENT_TOPICS = ['app_log', 'http', 'crash', 'pack'];

const READ_DIAGNOSTIC_TOOLS = [
  'get_app_state',
  'get_database_stats',
  'get_storage_stats',
  'get_app_settings',
  'get_update_state',
  'get_app_logs',
  'get_crash_logs',
  'get_pack_events',
  'get_read_aloud_state',
  'get_mcp_permissions',
  'subscribe_app_events',
  'unsubscribe_app_events',
  'get_app_events',
];
const CONTROL_TOOLS = [
  'pack_import_prepare',
  'pack_import_commit',
  'pack_import_discard',
  'check_app_update',
  'navigate_app',
  'set_app_setting',
  'control_app_service',
  'control_read_aloud',
  'set_reading_progress',
  'set_mcp_tool_enabled',
];
const EXECUTION_TOOLS = ['pack_call'];
const NEW_TOOLS = [...READ_DIAGNOSTIC_TOOLS, ...CONTROL_TOOLS, ...EXECUTION_TOOLS];
const OLD_TOOLS = [
  'save_source',
  'debug_source',
  'list_sources',
  'get_source',
  'delete_sources',
  'get_http_logs',
  'get_http_log',
  'set_http_log_recording',
  'get_cookies',
  'set_cookie',
  'clear_cookies',
  'eval_js',
  'check_source',
  'get_bookshelf',
  'get_reading_progress',
  'search_books',
  'get_book_content',
  'pack_list',
  'pack_info',
  'pack_selftest',
  'pack_selftest_report',
  'pack_tool_permissions',
  'pack_set_write_tool',
  'pack_set_enabled',
  'pack_uninstall',
  'pack_metrics',
];
const LEGACY_WRITE_TOOLS = ['save_source', 'delete_sources', 'set_cookie', 'clear_cookies'];
const PACK_ID_RE = /^[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*$/;
const COMMAND_NAME_RE = /^[a-z][a-z0-9_-]{0,63}$/;
const WINDOWS_RESERVED = new Set(['con', 'prn', 'aux', 'nul', 'com1', 'com2', 'com3', 'com4', 'com5', 'com6', 'com7', 'com8', 'com9', 'lpt1', 'lpt2', 'lpt3', 'lpt4', 'lpt5', 'lpt6', 'lpt7', 'lpt8', 'lpt9']);

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const httpAgent = new http.Agent({ keepAlive: false });

/* ------------------------------------------------------------------ */
/* Help                                                               */
/* ------------------------------------------------------------------ */

const HELP_TEXT = `tools/mcp-debug-demo.mjs — 批九 MCP 调试控制面离线协议演示／取证脚本（仅 Node 内置模块，无 npm 依赖）

用法：
  node tools/mcp-debug-demo.mjs --config <受保护本地配置.json> --out <本轮证据目录>
  node tools/mcp-debug-demo.mjs --help | -h

选项：
  --config <file>   受保护的本地配置 JSON（严格 JSON；见下）。必须存在、可读；读取后绝不回显 token。
  --out <dir>       本轮证据目录；只在此目录内写 evidence.json / summary.txt / redaction-check.json
                    （不存在时创建），不写该目录以外的任何文件。
  -h, --help        显示本帮助并退出 0（不读配置、不发请求）。
  未知选项、位置参数、缺 --config/--out、重复选项、选项缺值 => 用法错误，退出码 2。

安全边界（锁定）：
  * 仅允许 loopback / 本地转发端点：baseUrl 必须为 http:// 且主机名恰为 127.0.0.1、localhost 或 [::1]
    （可带端口；路径只允许空、"/" 或 "/mcp"，"/mcp" 归一化为 origin + "/mcp"；拒绝 userinfo、query、
    fragment、https、公网/局域网主机名或 IP）。脚本绝不访问任何公网或真实站点。
  * 配置文件不得放入仓库工作树或提交：仓库根（tools/ 的上级目录）内的配置路径一律拒绝，唯一例外
    是仓库根下由 .gitignore 忽略的机器本地 .zcode/ 目录（如 .zcode/batch9-w4b/tmp-demo/，永不入库）；
    推荐把配置放在仓库外的受保护本地路径（如工作区 .zcache/）。配置中的 token 不得进入证据/日志/终端。
  * 不执行 adb、不启动模拟器、不修改仓库文件；只读配置（pack.import=true 时另只读 pack.zipPath 的
    ZIP 字节）；只写 --out 目录内文件。
  * 严格脱敏：token 与派生错误 token 只保存在进程内存；不打印、不写入任何日志/证据。证据只记录
    请求方法、JSON-RPC 方法、工具名、HTTP 状态与选定响应头（content-type、cache-control、
    mcp-protocol-version、会话是否分配），不记录任何请求头值、不记录 X-Legado-Token/Authorization 头
    名值、不记录会话 ID 值；写入 evidence.json/summary.txt 与 stdout 的所有字符串都把配置 token
    替换为 [REDACTED]；写完后回读扫描证据文件（redaction-check.json），发现任何泄漏 => 退出码 1。

配置 JSON schema（严格：未知键拒绝；类型/范围不符 => 退出码 2；错误信息不回显 token）：
{
  "baseUrl": "http://127.0.0.1:1236",   // 必填 string；loopback origin（可带 /mcp 后缀，已归一化）
  "token": "<访问令牌>",                 // 可选 string，默认 ""；非空时作为 X-Legado-Token 发送；不落盘不回显
  "expectProtected": true,              // 可选 boolean，默认 true；true 时要求 token 非空
  "packId": "mcp-control-demo",         // 可选 string，默认 "mcp-control-demo"；PackId 格式
  "timeoutMs": 15000,                   // 可选 integer，默认 15000，范围 1000..120000；单次 HTTP 请求总超时
  "sse": {                              // 可选 object，默认启用
    "enabled": true,                    // 可选 boolean，默认 true
    "topics": ["app_log"],              // 可选 string[]，默认 ["app_log"]；1..4 项不重复，取值 app_log|http|crash|pack
    "packId": "mcp-control-demo",       // 可选 string（≤128）；仅 topics 含 "pack" 时合法，原样传给 subscribe_app_events
    "ttlSec": 15,                       // 可选 integer，默认 15，范围 5..300
    "waitMs": 3000,                     // 可选 integer，默认 3000，范围 0..60000；subscribe 后等待通知窗口
    "requireNotification": false        // 可选 boolean，默认 false；true 时窗口内无匹配通知即判失败
  },
  "pack": {                             // 可选 object，默认 disabled
    "enabled": false,                   // 可选 boolean，默认 false；true 时执行可选 pack 演示（要求 expectProtected=true）
    "import": false,                    // 可选 boolean，默认 false；true 时执行 pack_import_prepare + pack_import_commit
    "zipPath": "sample-packs/mcp-control-demo/mcp-control-demo.zip", // 可选 string；import=true 时读取（相对 cwd；≤1048576 字节）
    "command": "source_echo",           // 可选 string，默认 "source_echo"；pack_call 命令名
    "argJson": "{\\"keyword\\":\\"离线演示\\",\\"page\\":1}", // 可选 string；严格 JSON、≤1048576 字符且 ≤1MiB UTF-8、深度≤64
    "timeoutMs": 10000,                 // 可选 integer，默认 10000，范围 1..30000；传给 pack_call
    "grantCommand": false,              // 可选 boolean，默认 false；true 时先 set_mcp_tool_enabled 授权、finally 撤销；false 时 pack_call 断言默认拒绝 PERMISSION_DENIED
    "confirmTrust": false,              // 可选 boolean，默认 false；仅当 preview.requires.trustConfirmation=true 时需显式 true
    "confirmUpgrade": false,            // 可选 boolean，默认 false；仅当 preview.requires.upgradeConfirmation=true 时需显式 true
    "networkOpenApproved": false,       // 可选 boolean，默认 false；仅当 preview.requires.networkOpenApproval=true 时需显式 true
    "toolPermissions": {"mcpctl_read": true},  // 可选 object<string,boolean>，默认 {"mcpctl_read": true}；仅 import=true 的 commit 使用
    "routePermissions": {}              // 可选 object<string,boolean>，默认 {}
  }
}
组合约束：pack.enabled=true 要求 expectProtected=true；pack.import=true 或 pack.grantCommand=true 要求
pack.enabled=true；argJson 省略或空白按空串（运行时解析为 null）处理。

默认执行步骤与断言（按序；每步结果写入 evidence.json.steps[]；失败不中断后续独立步骤）：
 1. initialize
    POST /mcp initialize（JSON-RPC 2.0，protocolVersion=${DEFAULT_PROTOCOL_VERSION}，带配置 token 若非空）；
    断言 HTTP 200、收到匹配 id 的 JSON-RPC 响应且无 error、result.serverInfo.name 非空、
    result.protocolVersion 非空字符串（记录为后续 mcp-protocol-version）、result.capabilities.tools 为对象；
    记录是否分配 mcp-session-id 会话（只记布尔，不记值）。
 2. notifications_initialized
    POST /mcp notifications/initialized（无 id；带 mcp-session-id 与 mcp-protocol-version）；
    断言 HTTP 200/202/204。
 3. tools_list
    POST /mcp tools/list；断言 24 个批九新工具全部在列（缺失即失败）、26 个旧工具全部在列、工具名唯一；
    断言 24 个新工具 annotations 与 docs/mcp-debug.md 一致：13 个 R 工具 readOnlyHint=true 且
    openWorldHint=false；10 个 C 工具 readOnlyHint=false；pack_call readOnlyHint=false 且 openWorldHint=true。
    记录工具总数、缺失名、额外（动态）工具名。
 4. auth_missing_token
    不带令牌头 POST /mcp initialize：expectProtected=true 断言 HTTP 401；
    expectProtected=false 断言 HTTP 200 且返回合法 JSON-RPC 结果（不是 401）。
 5. auth_wrong_token
    携错误令牌头（配置 token + "-wrong" 派生，绝不记录其值）POST /mcp initialize：
    expectProtected=true 断言 HTTP 401；expectProtected=false 断言 HTTP 200。
 6. get_mcp_permissions（R 层，有效认证）
    tools/call get_mcp_permissions {}；断言封套 code=OK/isError=false、content[0].text 与 structuredContent
    同值、SDK 顶层 isError 同步、data.schemaVersion=1、legacyWrites 恰为四个内置写工具
    (save_source/delete_sources/set_cookie/clear_cookies) 且 enabled 布尔、packCommands 数组、guidance 非空；
    expectProtected=true 断言 tokenRequired=true、tokenConfigured=true、newControlAvailable=true；
    expectProtected=false 断言 tokenRequired=false、newControlAvailable=false。记录 tokenConfigured 布尔值。
 7. read_only_get_app_state（R 层）
    tools/call get_app_state {}；断言封套 OK 与同值、data.schemaVersion=1、capturedAtEpochMs 整数>0、
    processEpoch 非空字符串、app.applicationId/versionName 非空字符串、versionCode/targetSdk 整数、
    lifecycle.foreground 布尔、auth.tokenRequired===expectProtected、
    auth.newControlAvailable===expectProtected、limitations 数组。
 8. control_layer_probe（C 层分层授权探测，无副作用）
    tools/call set_mcp_tool_enabled {}（空参数 => 处理器只返回 INVALID_REQUEST，不写任何开关/权限存储）：
    expectProtected=true 断言 code=INVALID_REQUEST 且不是 CONTROL_LAYER_LOCKED（证明 C 层在有效认证下可用）；
    expectProtected=false 断言 code=CONTROL_LAYER_LOCKED、isError=true、data.schemaVersion=1、
    data.reason=TOKEN_PROTECTION_REQUIRED、data.guidance 非空、message 非空（请求仍携配置 token 头，证明
    保护关闭时携带 token 头也不豁免）。
 9. execution_layer_probe（E 层分层授权探测；仅 expectProtected=false 执行，true 时 skip）
    tools/call pack_call {"id":packId,"command":"source_echo","argJson":"{}"}（即使误配为开启保护且命令已授权，
    该演示命令也只返回确定性纯 JSON，无副作用）：expectProtected=false 断言 code=CONTROL_LAYER_LOCKED 与固定 data 形状。
10. sse_stream_open（sse.enabled=true）
    GET /mcp，Accept: text/event-stream，带 mcp-session-id/mcp-protocol-version/token；断言 HTTP 200 且
    content-type 含 text/event-stream；保持连接接收通知。
11. subscribe_app_events（sse.enabled=true）
    tools/call subscribe_app_events {topics, ttlSec[, packId]}；断言封套 OK 与同值、data.schemaVersion=1、
    subscriptionId 非空字符串(≤64)、processEpoch 非空字符串、cursor 字符串、expiresAtEpochMs 整数、
    data.topics 与请求 topics 集合一致、coverage 形状（globalOkHttp{available,recording}、
    packHttp{available,scope:"framework-mediated"}、sourceHttp{status:"partially-observable",reason:string}、
    webView/importDownloader/nativeSockets 均 "not-covered"、crashDelivery="best-effort-process-local"）。
12. sse_notifications（sse.enabled=true 且订阅成功）
    在 sse.waitMs 窗口内收集 GET SSE 上 notifications/message 且 logger="legado.app_events" 的通知；
    对每条匹配 subscriptionId 的通知断言 jsonrpc="2.0"、method="notifications/message"、params.logger、
    params.data.schemaVersion=1、subscriptionId 匹配、event 与 gap 恰一个非 null；event 断言 schemaVersion=1、
    processEpoch、seq 十进制字符串、atEpochMs 整数、topic∈枚举、type 字符串、payload 对象；gap 断言
    dropped 整数≥0、reason 字符串。窗口内无通知时：sse.requireNotification=true => 失败；
    false => 步骤通过但 evidence 明确记 observed=false（不伪造通知）。
13. unsubscribe_app_events（订阅成功时）
    tools/call unsubscribe_app_events {subscriptionId}：断言封套 OK、data.schemaVersion=1、subscriptionId 匹配、
    removed=true；再次调用同一 id 断言 removed=false（本会话重复取消不报错）；随后关闭 GET SSE。
14. unsubscribe_unknown（订阅成功时）
    tools/call unsubscribe_app_events {subscriptionId:"mcp-debug-demo-unknown-sub"}：断言封套
    code=SUBSCRIPTION_NOT_FOUND、isError=true、data.schemaVersion=1、data.reason 非空。
15. pack_import_prepare（pack.enabled && pack.import；否则 skip）
    读取 pack.zipPath（≤1048576 字节）Base64；tools/call pack_import_prepare
    {"source":{"kind":"bytes","fileName":"<zip basename>","base64":"…"}}；断言封套 OK 与同值、data.schemaVersion=1、
    previewId 非空字符串、expiresAtEpochMs 整数、contentSha256/permissionHash 为 64 位小写 hex、
    manifest.id 字符串与 manifest.commands 数组、download.bytes 十进制字符串且 download.sha256 为 64 位 hex、
    risks 字符串数组、requires.{trustConfirmation,networkOpenApproval,upgradeConfirmation} 布尔、enabledOnCommit 布尔。
    记录 preview 摘要（不记录 base64/字节）；requires 项为 true 且对应 pack.confirmTrust/networkOpenApproved/
    confirmUpgrade 未显式 true => 失败（不代替用户确认风险）。
16. pack_import_commit（prepare 成功后）
    tools/call pack_import_commit {previewId, contentSha256, permissionHash, confirmTrust, confirmUpgrade,
    networkOpenApproved, toolPermissions, routePermissions}；断言封套 OK 与同值、data.schemaVersion=1、
    data.info.id===packId、data.enabled 布尔、data.contentSha256===preview.contentSha256。
    脚本不卸载已导入包（避免误删用户包）；只在结束时撤销本脚本授予的命令授权。
17. get_mcp_permissions_pack（pack.enabled）
    tools/call get_mcp_permissions {id:packId}；断言封套 OK 与同值、data.schemaVersion=1、packCommands 非空且
    每项 pack.id===packId、effect∈{"write","unknown"}、enabled 布尔、requiredToolGrants 字符串数组、
    reason 字符串|null；packId==="mcp-control-demo" 时额外断言完整映射：
      alias_write: effect="write", requiredToolGrants=["mcpctl_write"]；
      alias_read: effect="unknown", requiredToolGrants=["mcpctl_read"]；
      source_echo/internal_echo/slow_bounded/tts_say/selfcheck: effect="unknown", requiredToolGrants=[]。
18. pack_grant（pack.grantCommand=true）
    tools/call set_mcp_tool_enabled {"scope":"pack_command","id":packId,"command":pack.command,"enabled":true}；
    断言封套 OK 与同值、data.scope="pack_command"、data.pack.id===packId、data.command===pack.command、
    data.enabled=true；结束时（finally）以 enabled=false 撤销并记录 cleanup（撤销失败 => 退出码 1）。
19. pack_call（pack.enabled）
    pack.grantCommand=true：tools/call pack_call {id,command,argJson,timeoutMs}；断言 PackResult 六键
    {code,data,message,isError,requestId,elapsedMs}、code="OK"、isError=false、requestId 非空、elapsedMs 整数≥0；
    packId==="mcp-control-demo" 且 command==="source_echo" 时额外断言 data.packId、data.command、
    data.sourceExported=true、data.arg 与 argJson 解析值深等、data.route===pack://mcp-control-demo/source_echo?arg=<编码 arg>。
    pack.grantCommand=false：断言默认拒绝：PackResult 形状且 code="PERMISSION_DENIED"、isError=true
    （若端点该命令此前已被授权而返回 OK => 失败，提示改用 grantCommand=true 或先撤销授权）。
20. session_delete
    DELETE /mcp（带会话头与 token，若已分配会话）；断言 HTTP 200/202/204。

清理（finally，均记录到 evidence.json.cleanup[]）：关闭 GET SSE；撤销本脚本设置的 pack 命令授权；
销毁 HTTP agent。清理失败 => 退出码 1。

证据目录（--out 下仅此三文件）：
  evidence.json          结构化证据：schemaVersion=1、script、startedAt/finishedAt、configSummary（无 token：
                         baseUrl、endpointPath="/mcp"、expectProtected、tokenConfigured、packId、timeoutMs、
                         sse 与 pack 的非敏感配置）、steps[]（status/assertions/requests/data/message）、
                         cleanup[]、summary{total,passed,failed,skipped,toolsListed,notificationsObserved}、exitCode。
  summary.txt            人类可读逐步骤结果与最终 RESULT 行。
  redaction-check.json   回读 evidence.json/summary.txt 的泄漏扫描：secretsScanned、checkedFiles（名/字节/sha256）、
                         leaks[]（必须为空）；同时扫描不存在 "X-Legado-Token:"/"Authorization:" 头值文本。

退出码：
  0  所有未跳过步骤通过、清理成功、redaction-check 无泄漏。
  1  任一协议断言/步骤失败、运行或清理异常、或脱敏扫描发现泄漏（仍写出全部证据文件）。
  2  用法错误或配置校验失败（配置不可读/非严格 JSON/未知键/类型范围错/baseUrl 非 loopback/配置位于仓库
     非 .zcode 路径/expectProtected=true 但 token 为空/组合约束不满足/证据目录不可创建）；未发出任何 HTTP 请求。

示例：
  node tools/mcp-debug-demo.mjs --config C:/Users/ryz/Desktop/legado/.zcache/mcp-demo.json --out .zcode/batch9-w4b/evidence/r1
  node tools/mcp-debug-demo.mjs --help
`;

/* ------------------------------------------------------------------ */
/* Errors & CLI                                                       */
/* ------------------------------------------------------------------ */

class UsageError extends Error {}
class ConfigError extends Error {}

function parseCli(argv) {
  const result = { help: false, config: null, out: null };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--help' || arg === '-h') {
      result.help = true;
      continue;
    }
    if (arg === '--config' || arg === '--out') {
      const key = arg.slice(2);
      if (result[key] !== null) throw new UsageError('重复选项：' + arg);
      const value = argv[++i];
      if (value === undefined || value === '') throw new UsageError('选项缺少值：' + arg);
      result[key] = value;
      continue;
    }
    if (arg.startsWith('-')) throw new UsageError('未知选项：' + arg);
    throw new UsageError('不接受位置参数：' + arg);
  }
  if (result.help) return result;
  if (!result.config) throw new UsageError('缺少必填选项 --config <受保护本地配置.json>');
  if (!result.out) throw new UsageError('缺少必填选项 --out <本轮证据目录>');
  return result;
}

/* ------------------------------------------------------------------ */
/* Config                                                             */
/* ------------------------------------------------------------------ */

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function assertOnlyKeys(obj, allowed, where) {
  if (!isPlainObject(obj)) throw new ConfigError(where + ' 必须是 JSON 对象');
  for (const key of Object.keys(obj)) {
    if (!allowed.includes(key)) throw new ConfigError(where + ' 含未知字段：' + key);
  }
}

function isIntInRange(value, min, max) {
  return typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max;
}

function isValidPackId(value) {
  if (typeof value !== 'string' || value.length < 2 || value.length > 64) return false;
  if (!PACK_ID_RE.test(value)) return false;
  return !WINDOWS_RESERVED.has(value.toLowerCase());
}

function isValidCommandName(value) {
  if (typeof value !== 'string' || value.length < 1 || value.length > 64) return false;
  if (!COMMAND_NAME_RE.test(value)) return false;
  return !value.endsWith('_') && !value.endsWith('-');
}

function strictJsonDepth(text) {
  // Lightweight depth check on top of JSON.parse for the documented depth<=64 bound.
  let depth = 0;
  let max = 0;
  let inString = false;
  let escaped = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') inString = true;
    else if (ch === '{' || ch === '[') {
      depth++;
      if (depth > max) max = depth;
    } else if (ch === '}' || ch === ']') depth--;
  }
  return max;
}

function normalizeBaseUrl(raw) {
  if (typeof raw !== 'string' || raw.length === 0) throw new ConfigError('baseUrl 必填且必须为非空字符串');
  let url;
  try {
    url = new URL(raw);
  } catch (_) {
    throw new ConfigError('baseUrl 不是合法 URL');
  }
  if (url.protocol !== 'http:') throw new ConfigError('baseUrl 仅允许 http:// loopback（adb forward / 本地 mock）');
  if (url.username || url.password) throw new ConfigError('baseUrl 不接受 userinfo');
  if (url.search || url.hash) throw new ConfigError('baseUrl 不接受 query/fragment');
  const host = url.hostname;
  if (!['127.0.0.1', 'localhost', '[::1]'].includes(host)) {
    throw new ConfigError('baseUrl 仅允许 loopback 主机 127.0.0.1 / localhost / [::1]');
  }
  let pathname = url.pathname || '';
  if (pathname === '/') pathname = '';
  if (pathname !== '' && pathname !== '/mcp') {
    throw new ConfigError('baseUrl 路径只允许空、"/" 或 "/mcp"');
  }
  const port = url.port ? Number(url.port) : 80;
  const origin = 'http://' + host + ':' + port;
  return { origin, endpoint: origin + MCP_PATH, host, port };
}

function resolveConfigPath(configArg) {
  const resolved = path.resolve(process.cwd(), configArg);
  const rel = path.relative(REPO_ROOT, resolved);
  const insideRepo = rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
  let inIgnoredRepoDir = false;
  if (insideRepo) {
    const first = rel.split(path.sep)[0];
    if (first !== '.zcode') {
      throw new ConfigError('配置文件不得放入仓库工作树或提交（仅仓库根下 .gitignore 忽略的 .zcode/ 机器本地目录例外）；请放到仓库外的受保护本地路径');
    }
    inIgnoredRepoDir = true;
  }
  return { resolved, inIgnoredRepoDir };
}

function loadConfig(configArg) {
  const { resolved, inIgnoredRepoDir } = resolveConfigPath(configArg);
  let text;
  try {
    text = fs.readFileSync(resolved, 'utf8');
  } catch (err) {
    throw new ConfigError('无法读取配置文件（' + (err && err.code ? err.code : 'read-error') + '）');
  }
  let raw;
  try {
    raw = JSON.parse(text);
  } catch (_) {
    throw new ConfigError('配置文件不是合法 JSON（为防泄漏不回显解析片段）');
  }
  assertOnlyKeys(raw, ['baseUrl', 'token', 'expectProtected', 'packId', 'timeoutMs', 'sse', 'pack'], 'config');

  const base = normalizeBaseUrl(raw.baseUrl);

  let token = '';
  if (raw.token !== undefined) {
    if (typeof raw.token !== 'string') throw new ConfigError('token 必须为字符串');
    if (raw.token.length > 4096) throw new ConfigError('token 过长（>4096）');
    if (/[\u0000-\u001f\u007f]/.test(raw.token)) throw new ConfigError('token 不得含控制字符');
    token = raw.token;
  }
  const tokenConfigured = token.trim().length > 0;

  let expectProtected = true;
  if (raw.expectProtected !== undefined) {
    if (typeof raw.expectProtected !== 'boolean') throw new ConfigError('expectProtected 必须为布尔值');
    expectProtected = raw.expectProtected;
  }
  if (expectProtected && !tokenConfigured) {
    throw new ConfigError('expectProtected=true 要求 token 为非空字符串');
  }

  let packId = 'mcp-control-demo';
  if (raw.packId !== undefined) {
    if (!isValidPackId(raw.packId)) throw new ConfigError('packId 不是合法 PackId');
    packId = raw.packId;
  }

  let timeoutMs = 15000;
  if (raw.timeoutMs !== undefined) {
    if (!isIntInRange(raw.timeoutMs, 1000, 120000)) throw new ConfigError('timeoutMs 必须为 1000..120000 的整数');
    timeoutMs = raw.timeoutMs;
  }

  const sse = {
    enabled: true,
    topics: ['app_log'],
    packId: null,
    ttlSec: 15,
    waitMs: 3000,
    requireNotification: false,
  };
  if (raw.sse !== undefined) {
    assertOnlyKeys(raw.sse, ['enabled', 'topics', 'packId', 'ttlSec', 'waitMs', 'requireNotification'], 'sse');
    if (raw.sse.enabled !== undefined) {
      if (typeof raw.sse.enabled !== 'boolean') throw new ConfigError('sse.enabled 必须为布尔值');
      sse.enabled = raw.sse.enabled;
    }
    if (raw.sse.topics !== undefined) {
      if (!Array.isArray(raw.sse.topics) || raw.sse.topics.length < 1 || raw.sse.topics.length > 4) {
        throw new ConfigError('sse.topics 必须为 1..4 项数组');
      }
      const seen = new Set();
      for (const topic of raw.sse.topics) {
        if (typeof topic !== 'string' || !EVENT_TOPICS.includes(topic)) {
          throw new ConfigError('sse.topics 只允许 app_log|http|crash|pack');
        }
        if (seen.has(topic)) throw new ConfigError('sse.topics 不得重复');
        seen.add(topic);
      }
      sse.topics = [...raw.sse.topics];
    }
    if (raw.sse.packId !== undefined) {
      if (typeof raw.sse.packId !== 'string' || raw.sse.packId.length < 1 || raw.sse.packId.length > 128) {
        throw new ConfigError('sse.packId 必须为 1..128 字符串');
      }
      if (!sse.topics.includes('pack')) throw new ConfigError('sse.packId 仅在 sse.topics 含 "pack" 时合法');
      sse.packId = raw.sse.packId;
    }
    if (raw.sse.ttlSec !== undefined) {
      if (!isIntInRange(raw.sse.ttlSec, 5, 300)) throw new ConfigError('sse.ttlSec 必须为 5..300 的整数');
      sse.ttlSec = raw.sse.ttlSec;
    }
    if (raw.sse.waitMs !== undefined) {
      if (!isIntInRange(raw.sse.waitMs, 0, 60000)) throw new ConfigError('sse.waitMs 必须为 0..60000 的整数');
      sse.waitMs = raw.sse.waitMs;
    }
    if (raw.sse.requireNotification !== undefined) {
      if (typeof raw.sse.requireNotification !== 'boolean') throw new ConfigError('sse.requireNotification 必须为布尔值');
      sse.requireNotification = raw.sse.requireNotification;
    }
  }

  const pack = {
    enabled: false,
    import: false,
    zipPath: 'sample-packs/mcp-control-demo/mcp-control-demo.zip',
    command: 'source_echo',
    argJson: '{"keyword":"离线演示","page":1}',
    timeoutMs: 10000,
    grantCommand: false,
    confirmTrust: false,
    confirmUpgrade: false,
    networkOpenApproved: false,
    toolPermissions: { mcpctl_read: true },
    routePermissions: {},
  };
  if (raw.pack !== undefined) {
    assertOnlyKeys(raw.pack, [
      'enabled', 'import', 'zipPath', 'command', 'argJson', 'timeoutMs', 'grantCommand',
      'confirmTrust', 'confirmUpgrade', 'networkOpenApproved', 'toolPermissions', 'routePermissions',
    ], 'pack');
    const p = raw.pack;
    for (const key of ['enabled', 'import', 'grantCommand', 'confirmTrust', 'confirmUpgrade', 'networkOpenApproved']) {
      if (p[key] !== undefined) {
        if (typeof p[key] !== 'boolean') throw new ConfigError('pack.' + key + ' 必须为布尔值');
        pack[key] = p[key];
      }
    }
    if (p.zipPath !== undefined) {
      if (typeof p.zipPath !== 'string' || p.zipPath.length === 0 || p.zipPath.length > 1024) {
        throw new ConfigError('pack.zipPath 必须为 1..1024 字符串');
      }
      pack.zipPath = p.zipPath;
    }
    if (p.command !== undefined) {
      if (!isValidCommandName(p.command)) throw new ConfigError('pack.command 不是合法命令名');
      pack.command = p.command;
    }
    if (p.argJson !== undefined) {
      if (typeof p.argJson !== 'string') throw new ConfigError('pack.argJson 必须为字符串');
      if (Buffer.byteLength(p.argJson, 'utf8') > 1048576 || p.argJson.length > 1048576) {
        throw new ConfigError('pack.argJson 超过 1MiB/1048576 字符上限');
      }
      if (p.argJson.trim() !== '') {
        let parsedArg;
        try {
          parsedArg = JSON.parse(p.argJson);
        } catch (_) {
          throw new ConfigError('pack.argJson 必须为严格 JSON');
        }
        if (strictJsonDepth(p.argJson) > 64) throw new ConfigError('pack.argJson 嵌套深度超过 64');
        if (parsedArg !== null && typeof parsedArg !== 'object' && !['string', 'number', 'boolean'].includes(typeof parsedArg)) {
          throw new ConfigError('pack.argJson 顶层必须为 JSON 值');
        }
      }
      pack.argJson = p.argJson;
    }
    if (p.timeoutMs !== undefined) {
      if (!isIntInRange(p.timeoutMs, 1, 30000)) throw new ConfigError('pack.timeoutMs 必须为 1..30000 的整数');
      pack.timeoutMs = p.timeoutMs;
    }
    for (const key of ['toolPermissions', 'routePermissions']) {
      if (p[key] !== undefined) {
        if (!isPlainObject(p[key])) throw new ConfigError('pack.' + key + ' 必须为对象');
        const out = {};
        for (const [k, v] of Object.entries(p[key])) {
          if (typeof v !== 'boolean') throw new ConfigError('pack.' + key + '.' + k + ' 必须为布尔值');
          out[k] = v;
        }
        pack[key] = out;
      }
    }
  }
  if (!pack.enabled && (pack.import || pack.grantCommand)) {
    throw new ConfigError('pack.import / pack.grantCommand 要求 pack.enabled=true');
  }
  if (pack.enabled && !expectProtected) {
    throw new ConfigError('pack.enabled=true 要求 expectProtected=true（控制/执行层在保护关闭时锁定）');
  }

  return {
    raw,
    baseUrl: raw.baseUrl,
    origin: base.origin,
    endpoint: base.endpoint,
    endpointPath: MCP_PATH,
    token,
    tokenConfigured,
    expectProtected,
    packId,
    timeoutMs,
    sse,
    pack,
    configPath: resolved,
    configInIgnoredRepoDir: inIgnoredRepoDir,
  };
}

/* ------------------------------------------------------------------ */
/* Redaction & sanitization                                           */
/* ------------------------------------------------------------------ */

const redactionState = {
  secrets: [],
  leaks: [],
};

function configureSecrets(cfg) {
  const list = [];
  if (cfg.token && cfg.token.length > 0) list.push(cfg.token);
  const wrong = deriveWrongToken(cfg);
  if (wrong && wrong.length > 0 && wrong !== cfg.token) list.push(wrong);
  list.sort((a, b) => b.length - a.length);
  redactionState.secrets = list;
}

function deriveWrongToken(cfg) {
  if (cfg.token && cfg.token.length > 0) return cfg.token + '-wrong';
  return 'mcp-debug-demo-wrong-token';
}

function redactString(text) {
  let out = String(text);
  for (const secret of redactionState.secrets) {
    if (!secret) continue;
    out = out.split(secret).join('[REDACTED]');
  }
  // Defense in depth: never let auth header names/values appear in evidence or console output
  // (documented fixed guidance strings may mention the header name; redact it here as well).
  out = out.replace(/x-legado-token/gi, '[REDACTED-AUTH-HEADER]');
  out = out.replace(/\bauthorization\b/gi, '[REDACTED-AUTH-HEADER]');
  return out;
}

const SENSITIVE_KEY_RE = /^(token|wrongtoken|authorization|x-legado-token|x_legado_token|proxy-authorization|cookie|set-cookie)$/i;

function sanitize(value, depth = 0) {
  if (depth > 16) return '[TRUNCATED]';
  if (value === null || value === undefined) return null;
  const type = typeof value;
  if (type === 'function' || type === 'undefined') return undefined;
  if (type === 'string') {
    const redacted = redactString(value);
    if (redacted.length > MAX_EVIDENCE_TEXT) {
      return redacted.slice(0, MAX_EVIDENCE_TEXT) + '…[truncated ' + redacted.length + ' chars]';
    }
    return redacted;
  }
  if (type === 'number') return Number.isFinite(value) ? value : null;
  if (type === 'boolean') return value;
  if (Array.isArray(value)) {
    return value.slice(0, MAX_EVIDENCE_ARRAY).map((item) => {
      const clean = sanitize(item, depth + 1);
      return clean === undefined ? null : clean;
    });
  }
  if (type === 'object') {
    const out = {};
    const keys = Object.keys(value).slice(0, MAX_EVIDENCE_ARRAY);
    for (const key of keys) {
      if (SENSITIVE_KEY_RE.test(key)) continue;
      const clean = sanitize(value[key], depth + 1);
      if (clean !== undefined) out[key] = clean;
    }
    return out;
  }
  return null;
}

/* ------------------------------------------------------------------ */
/* HTTP / SSE / JSON-RPC helpers                                      */
/* ------------------------------------------------------------------ */

function createSseParser(onMessage) {
  let buffer = '';
  return {
    feed(chunk) {
      buffer += chunk;
      buffer = buffer.replace(/\r\n/g, '\n');
      if (buffer.length > 1024 * 1024) buffer = buffer.slice(-65536);
      let index;
      while ((index = buffer.indexOf('\n\n')) >= 0) {
        const block = buffer.slice(0, index);
        buffer = buffer.slice(index + 2);
        const dataLines = [];
        for (const line of block.split('\n')) {
          if (line.startsWith(':')) continue;
          const colon = line.indexOf(':');
          const field = colon < 0 ? line : line.slice(0, colon);
          let value = colon < 0 ? '' : line.slice(colon + 1);
          if (value.startsWith(' ')) value = value.slice(1);
          if (field === 'data') dataLines.push(value);
        }
        if (dataLines.length === 0) continue;
        const payload = dataLines.join('\n');
        if (!payload) continue;
        let parsed;
        try {
          parsed = JSON.parse(payload);
        } catch (_) {
          continue;
        }
        if (Array.isArray(parsed)) {
          for (const item of parsed) if (item && typeof item === 'object') onMessage(item);
        } else if (parsed && typeof parsed === 'object') {
          onMessage(parsed);
        }
      }
    },
  };
}

function pickSafeHeaders(headers) {
  const out = {};
  if (headers['content-type']) out.contentType = String(headers['content-type']);
  if (headers['cache-control']) out.cacheControl = String(headers['cache-control']);
  if (headers['mcp-protocol-version']) out.mcpProtocolVersion = String(headers['mcp-protocol-version']);
  out.sessionAssigned = Boolean(headers['mcp-session-id']);
  return out;
}

function urlParts(endpoint) {
  const url = new URL(endpoint);
  const host = url.hostname.startsWith('[') ? url.hostname.slice(1, -1) : url.hostname;
  return {
    hostname: host,
    port: url.port ? Number(url.port) : 80,
    path: url.pathname + url.search,
  };
}

function httpExchange({ endpoint, method, headers, body, timeoutMs, matchResponseId }) {
  return new Promise((resolve, reject) => {
    const parts = urlParts(endpoint);
    const options = {
      hostname: parts.hostname,
      port: parts.port,
      path: parts.path,
      method,
      headers: Object.assign({}, headers),
      agent: httpAgent,
    };
    if (body !== undefined && body !== null) {
      options.headers['content-length'] = String(Buffer.byteLength(body));
    }
    let settled = false;
    let req = null;
    let timer = null;
    const finish = (fn, value) => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      if (req) {
        try { req.destroy(); } catch (_) { /* ignore */ }
      }
      fn(value);
    };
    timer = setTimeout(() => {
      finish(reject, Object.assign(new Error('HTTP 请求超时（' + timeoutMs + ' ms）'), { code: 'HTTP_TIMEOUT' }));
    }, timeoutMs);
    try {
      req = http.request(options, (res) => {
        const result = {
          httpStatus: res.statusCode || 0,
          headers: pickSafeHeaders(res.headers),
          sessionId: res.headers['mcp-session-id'] ? String(res.headers['mcp-session-id']) : null,
          messages: [],
          rawBody: '',
          json: null,
          truncated: false,
        };
        const contentType = String(res.headers['content-type'] || '');
        result.contentType = contentType;
        const isSse = contentType.toLowerCase().includes('text/event-stream');
        res.setEncoding('utf8');
        let text = '';
        let parser = null;
        if (isSse) {
          parser = createSseParser((message) => {
            result.messages.push(message);
            if (matchResponseId !== null && matchResponseId !== undefined && messageMatchesId(message, matchResponseId)) {
              result.rawBody = text.slice(0, MAX_EVIDENCE_TEXT);
              finish(resolve, result);
            }
          });
        }
        res.on('data', (chunk) => {
          if (settled) return;
          text += chunk;
          if (text.length > MAX_BODY_BYTES) {
            result.truncated = true;
            text = text.slice(0, MAX_BODY_BYTES);
            res.destroy();
            return;
          }
          if (parser) parser.feed(chunk);
        });
        res.on('end', () => {
          if (settled) return;
          result.rawBody = text.slice(0, MAX_EVIDENCE_TEXT);
          if (!isSse && text.trim().length > 0) {
            try {
              result.json = JSON.parse(text);
            } catch (_) {
              result.jsonParseError = true;
            }
          }
          finish(resolve, result);
        });
        res.on('error', (err) => {
          finish(reject, err);
        });
      });
    } catch (err) {
      finish(reject, err);
      return;
    }
    req.on('error', (err) => finish(reject, err));
    if (body !== undefined && body !== null) req.write(body);
    req.end();
  });
}

function messageMatchesId(message, id) {
  if (!message || typeof message !== 'object') return false;
  if (message.id === id) return true;
  return typeof message.id === 'string' && String(id) === message.id;
}

function openSseStream({ endpoint, token, sessionId, protocolVersion, timeoutMs }) {
  return new Promise((resolve, reject) => {
    const parts = urlParts(endpoint);
    const headers = { accept: 'text/event-stream' };
    if (token) headers['x-legado-token'] = token;
    if (sessionId) headers['mcp-session-id'] = sessionId;
    if (protocolVersion) headers['mcp-protocol-version'] = protocolVersion;
    const messages = [];
    let settled = false;
    let req = null;
    const connectTimer = setTimeout(() => {
      if (settled) return;
      settled = true;
      try { req.destroy(); } catch (_) { /* ignore */ }
      reject(Object.assign(new Error('SSE 连接超时（' + timeoutMs + ' ms）'), { code: 'SSE_TIMEOUT' }));
    }, timeoutMs);
    req = http.request({
      hostname: parts.hostname,
      port: parts.port,
      path: parts.path,
      method: 'GET',
      headers,
      agent: httpAgent,
    }, (res) => {
      const status = res.statusCode || 0;
      const contentType = String(res.headers['content-type'] || '');
      if (status !== 200 || !contentType.toLowerCase().includes('text/event-stream')) {
        let text = '';
        res.setEncoding('utf8');
        res.on('data', (chunk) => { if (text.length < 4096) text += chunk; });
        const done = () => {
          if (settled) return;
          settled = true;
          clearTimeout(connectTimer);
          resolve({
            ok: false,
            status,
            contentType,
            bodySnippet: redactString(text.slice(0, 512)),
            messages,
            close() {
              try { res.destroy(); } catch (_) { /* ignore */ }
              try { req.destroy(); } catch (_) { /* ignore */ }
            },
          });
        };
        res.on('end', done);
        res.on('error', done);
        return;
      }
      if (settled) return;
      settled = true;
      clearTimeout(connectTimer);
      const handle = {
        ok: true,
        status,
        contentType,
        messages,
        error: null,
        closed: false,
        close() {
          if (handle.closed) return;
          handle.closed = true;
          try { res.destroy(); } catch (_) { /* ignore */ }
          try { req.destroy(); } catch (_) { /* ignore */ }
        },
      };
      const parser = createSseParser((message) => {
        messages.push(message);
      });
      res.setEncoding('utf8');
      res.on('data', (chunk) => parser.feed(chunk));
      res.on('error', (err) => { handle.error = redactString(String(err && err.message ? err.message : err)); });
      res.on('close', () => { handle.closed = true; });
      resolve(handle);
    });
    req.on('error', (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(connectTimer);
      reject(err);
    });
    req.end();
  });
}

function readToolResult(rpcMessage) {
  if (!rpcMessage || typeof rpcMessage !== 'object') return { ok: false, error: 'no-jsonrpc-response' };
  if (rpcMessage.error) return { ok: false, rpcError: rpcMessage.error };
  const result = rpcMessage.result;
  if (!result || typeof result !== 'object') return { ok: false, error: 'missing-result' };
  const content = Array.isArray(result.content) ? result.content : null;
  const first = content && content[0] && typeof content[0] === 'object' ? content[0] : null;
  let textEnvelope = null;
  let textParseError = null;
  if (first && first.type === 'text' && typeof first.text === 'string') {
    try {
      textEnvelope = JSON.parse(first.text);
    } catch (err) {
      textParseError = String(err && err.message ? err.message : err);
    }
  }
  return {
    ok: true,
    result,
    textEnvelope,
    textParseError,
    structured: result.structuredContent,
    topIsError: result.isError === true,
    content,
  };
}

class McpClient {
  constructor(cfg) {
    this.cfg = cfg;
    this.sessionId = null;
    this.protocolVersion = DEFAULT_PROTOCOL_VERSION;
    this.nextId = 1;
  }

  baseHeaders(token) {
    const headers = {
      'content-type': 'application/json',
      accept: 'application/json, text/event-stream',
    };
    if (typeof token === 'string' && token.length > 0) headers['x-legado-token'] = token;
    return headers;
  }

  async rpc(method, params, options = {}) {
    const token = options.token !== undefined ? options.token : this.cfg.token;
    const withSession = options.withSession !== false;
    const notification = options.notification === true;
    const timeoutMs = options.timeoutMs || this.cfg.timeoutMs;
    const id = notification ? null : (options.id !== undefined ? options.id : this.nextId++);
    const message = { jsonrpc: '2.0', method };
    if (!notification) message.id = id;
    if (params !== undefined) message.params = params;
    const headers = this.baseHeaders(token);
    if (withSession) {
      if (this.sessionId) headers['mcp-session-id'] = this.sessionId;
      if (this.protocolVersion) headers['mcp-protocol-version'] = this.protocolVersion;
    }
    const res = await httpExchange({
      endpoint: this.cfg.endpoint,
      method: 'POST',
      headers,
      body: JSON.stringify(message),
      timeoutMs,
      matchResponseId: notification ? null : id,
    });
    let rpcMessage = null;
    if (!notification) {
      for (const item of res.messages) {
        if (messageMatchesId(item, id) && (item.result !== undefined || item.error !== undefined)) {
          rpcMessage = item;
          break;
        }
      }
      if (!rpcMessage && res.json && typeof res.json === 'object') {
        if (Array.isArray(res.json)) {
          rpcMessage = res.json.find((item) => item && messageMatchesId(item, id)) || null;
        } else if (messageMatchesId(res.json, id)) {
          rpcMessage = res.json;
        }
      }
    }
    return {
      rpcMethod: method,
      requestId: id,
      httpStatus: res.httpStatus,
      contentType: res.contentType,
      responseHeaders: res.headers,
      sessionIdValue: res.sessionId,
      sessionAssigned: Boolean(res.sessionId),
      tokenAttached: typeof token === 'string' && token.length > 0,
      rpcMessage,
      messages: res.messages,
      bodySnippet: res.rawBody ? redactString(res.rawBody).slice(0, 512) : '',
    };
  }

  async callTool(name, args, options = {}) {
    const result = await this.rpc('tools/call', { name, arguments: args || {} }, options);
    result.toolName = name;
    return result;
  }

  async deleteSession() {
    const headers = {};
    if (this.cfg.token) headers['x-legado-token'] = this.cfg.token;
    if (this.sessionId) headers['mcp-session-id'] = this.sessionId;
    if (this.protocolVersion) headers['mcp-protocol-version'] = this.protocolVersion;
    const res = await httpExchange({
      endpoint: this.cfg.endpoint,
      method: 'DELETE',
      headers,
      body: null,
      timeoutMs: this.cfg.timeoutMs,
      matchResponseId: null,
    });
    return { httpStatus: res.httpStatus, contentType: res.contentType, sessionAssigned: res.headers.sessionAssigned };
  }
}

/* ------------------------------------------------------------------ */
/* Evidence state                                                     */
/* ------------------------------------------------------------------ */

const runState = {
  steps: [],
  cleanup: [],
  startedAt: new Date().toISOString(),
  finishedAt: null,
  configSummary: null,
  exitCode: 1,
};

function makeStep(name) {
  const step = {
    name,
    status: 'pass',
    message: '',
    assertions: [],
    requests: [],
    data: null,
  };
  step.assert = (check, condition, detail) => {
    const ok = Boolean(condition);
    step.assertions.push({
      check,
      ok,
      detail: detail === undefined ? null : sanitize(detail),
    });
    if (!ok) step.status = 'fail';
    return ok;
  };
  step.note = (text) => {
    const clean = redactString(String(text));
    step.message = step.message ? step.message + '; ' + clean : clean;
  };
  step.recordRequest = (info) => {
    step.requests.push(sanitize(info));
  };
  step.setData = (value) => {
    step.data = sanitize(value);
  };
  runState.steps.push(step);
  return step;
}

async function runStep(name, fn, skipReason) {
  const step = makeStep(name);
  if (skipReason) {
    step.status = 'skip';
    step.message = redactString(skipReason);
    return step;
  }
  try {
    await fn(step);
  } catch (err) {
    step.status = 'fail';
    step.note('error: ' + (err && err.message ? err.message : String(err)));
  }
  return step;
}

function requestSummary(rpcResult, options = {}) {
  return {
    rpcMethod: rpcResult.rpcMethod,
    tool: rpcResult.toolName || null,
    httpMethod: 'POST',
    path: MCP_PATH,
    httpStatus: rpcResult.httpStatus,
    responseContentType: rpcResult.contentType || null,
    sessionAssigned: Boolean(rpcResult.sessionAssigned),
    tokenAttached: options.tokenAttached === undefined ? null : Boolean(options.tokenAttached),
  };
}

function assertEnvelopeShape(step, env, label) {
  const ok = env !== null && typeof env === 'object' && !Array.isArray(env);
  step.assert(label + '.envelopeObject', ok);
  if (!ok) return false;
  step.assert(label + '.hasCode', typeof env.code === 'string');
  step.assert(label + '.hasData', Object.prototype.hasOwnProperty.call(env, 'data'));
  step.assert(
    label + '.hasMessage',
    Object.prototype.hasOwnProperty.call(env, 'message') && (env.message === null || typeof env.message === 'string'),
  );
  step.assert(label + '.hasIsError', typeof env.isError === 'boolean');
  return true;
}

function parseToolCall(step, rpcResult, label) {
  step.recordRequest(requestSummary(rpcResult, { tokenAttached: rpcResult.tokenAttached }));
  step.assert(label + '.httpStatus200', rpcResult.httpStatus === 200, 'HTTP ' + rpcResult.httpStatus);
  step.assert(label + '.jsonrpcResponse', Boolean(rpcResult.rpcMessage), rpcResult.rpcMessage ? null : 'no matching JSON-RPC response');
  if (!rpcResult.rpcMessage) return { ok: false, envelope: null };
  step.assert(label + '.noJsonrpcError', !rpcResult.rpcMessage.error, rpcResult.rpcMessage.error || null);
  const parsed = readToolResult(rpcResult.rpcMessage);
  step.assert(label + '.resultObject', parsed.ok === true, parsed.ok ? null : (parsed.error || 'invalid result'));
  if (!parsed.ok) return { ok: false, envelope: null };
  step.assert(label + '.textEnvelopeParsed', parsed.textEnvelope !== null && !parsed.textParseError, parsed.textParseError || null);
  step.assert(label + '.structuredContentObject', parsed.structured !== null && typeof parsed.structured === 'object');
  if (parsed.textEnvelope !== null && parsed.structured !== undefined) {
    step.assert(label + '.textEqualsStructured', isDeepStrictEqual(parsed.textEnvelope, parsed.structured));
  }
  step.assert(
    label + '.topIsErrorSynced',
    parsed.textEnvelope !== null && parsed.topIsError === (parsed.textEnvelope.isError === true),
  );
  if (parsed.textEnvelope === null) return { ok: false, envelope: null, parsed };
  const shapeOk = assertEnvelopeShape(step, parsed.textEnvelope, label);
  return { ok: shapeOk, envelope: parsed.textEnvelope, parsed };
}

function assertSuccessEnvelope(step, envelope, label) {
  step.assert(label + '.codeOK', envelope.code === 'OK', envelope.code);
  step.assert(label + '.isErrorFalse', envelope.isError === false);
}

function assertPackResultShape(step, envelope, label) {
  const ok = assertEnvelopeShape(step, envelope, label);
  if (!ok) return false;
  step.assert(label + '.hasRequestId', typeof envelope.requestId === 'string' && envelope.requestId.length > 0);
  step.assert(label + '.hasElapsedMs', Number.isInteger(envelope.elapsedMs) && envelope.elapsedMs >= 0);
  return true;
}

function assertFixedFailureData(step, envelope, label, expectedCode, expectedReason) {
  step.assert(label + '.code', envelope.code === expectedCode, envelope.code);
  step.assert(label + '.isErrorTrue', envelope.isError === true);
  step.assert(label + '.messageNonEmpty', typeof envelope.message === 'string' && envelope.message.length > 0);
  const data = envelope.data;
  const dataOk = data !== null && typeof data === 'object' && !Array.isArray(data);
  step.assert(label + '.dataObject', dataOk);
  if (!dataOk) return;
  step.assert(label + '.dataSchemaVersion1', data.schemaVersion === 1);
  if (expectedReason !== null && expectedReason !== undefined) {
    step.assert(label + '.dataReason', data.reason === expectedReason, data.reason);
  } else {
    step.assert(label + '.dataReasonNonEmpty', typeof data.reason === 'string' && data.reason.length > 0);
  }
  step.assert(label + '.dataGuidance', data.guidance === null || (typeof data.guidance === 'string' && data.guidance.length > 0));
}

function delay(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/* ------------------------------------------------------------------ */
/* Notification validation                                            */
/* ------------------------------------------------------------------ */

function validateNotificationShape(notification) {
  const errors = [];
  const okObject = notification !== null && typeof notification === 'object' && !Array.isArray(notification);
  if (!okObject) return { valid: false, errors: ['notification-not-object'] };
  if (notification.jsonrpc !== '2.0') errors.push('jsonrpc!=2.0');
  if (notification.method !== 'notifications/message') errors.push('method!=notifications/message');
  const params = notification.params;
  if (!isPlainObject(params)) {
    errors.push('params-not-object');
    return { valid: false, errors };
  }
  if (params.logger !== 'legado.app_events') errors.push('logger!=legado.app_events');
  const data = params.data;
  if (!isPlainObject(data)) {
    errors.push('data-not-object');
    return { valid: false, errors };
  }
  if (data.schemaVersion !== 1) errors.push('data.schemaVersion!=1');
  if (typeof data.subscriptionId !== 'string' || data.subscriptionId.length === 0) errors.push('data.subscriptionId');
  const hasEvent = data.event !== null && data.event !== undefined;
  const hasGap = data.gap !== null && data.gap !== undefined;
  if (hasEvent === hasGap) errors.push('event-and-gap-must-be-exclusive');
  if (hasEvent) {
    const event = data.event;
    if (!isPlainObject(event)) errors.push('event-not-object');
    else {
      if (event.schemaVersion !== 1) errors.push('event.schemaVersion!=1');
      if (typeof event.processEpoch !== 'string' || event.processEpoch.length === 0) errors.push('event.processEpoch');
      if (typeof event.seq !== 'string' || !/^(0|[1-9][0-9]*)$/.test(event.seq)) errors.push('event.seq');
      if (!Number.isInteger(event.atEpochMs)) errors.push('event.atEpochMs');
      if (!EVENT_TOPICS.includes(event.topic)) errors.push('event.topic');
      if (typeof event.type !== 'string') errors.push('event.type');
      if (!isPlainObject(event.payload)) errors.push('event.payload');
    }
  }
  if (hasGap) {
    const gap = data.gap;
    if (!isPlainObject(gap)) errors.push('gap-not-object');
    else {
      if (!Number.isInteger(gap.dropped) || gap.dropped < 0) errors.push('gap.dropped');
      if (typeof gap.reason !== 'string') errors.push('gap.reason');
    }
  }
  return { valid: errors.length === 0, errors };
}

function validateCoverage(step, coverage, label) {
  const ok = isPlainObject(coverage);
  step.assert(label + '.coverageObject', ok);
  if (!ok) return;
  step.assert(
    label + '.coverage.globalOkHttp',
    isPlainObject(coverage.globalOkHttp) &&
      typeof coverage.globalOkHttp.available === 'boolean' &&
      typeof coverage.globalOkHttp.recording === 'boolean',
  );
  step.assert(
    label + '.coverage.packHttp',
    isPlainObject(coverage.packHttp) &&
      typeof coverage.packHttp.available === 'boolean' &&
      coverage.packHttp.scope === 'framework-mediated',
  );
  step.assert(
    label + '.coverage.sourceHttp',
    isPlainObject(coverage.sourceHttp) &&
      coverage.sourceHttp.status === 'partially-observable' &&
      typeof coverage.sourceHttp.reason === 'string',
  );
  step.assert(label + '.coverage.webView', coverage.webView === 'not-covered');
  step.assert(label + '.coverage.importDownloader', coverage.importDownloader === 'not-covered');
  step.assert(label + '.coverage.nativeSockets', coverage.nativeSockets === 'not-covered');
  step.assert(label + '.coverage.crashDelivery', coverage.crashDelivery === 'best-effort-process-local');
}

/* ------------------------------------------------------------------ */
/* Demo flow                                                          */
/* ------------------------------------------------------------------ */

function hex64(value) {
  return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
}

function decimalString(value) {
  return typeof value === 'string' && /^(0|[1-9][0-9]*)$/.test(value);
}

function summarizeConfig(cfg) {
  return {
    baseUrl: cfg.baseUrl,
    endpoint: cfg.endpoint,
    endpointPath: cfg.endpointPath,
    expectProtected: cfg.expectProtected,
    tokenConfigured: cfg.tokenConfigured,
    packId: cfg.packId,
    timeoutMs: cfg.timeoutMs,
    configInIgnoredRepoDir: cfg.configInIgnoredRepoDir,
    sse: {
      enabled: cfg.sse.enabled,
      topics: cfg.sse.topics,
      packId: cfg.sse.packId,
      ttlSec: cfg.sse.ttlSec,
      waitMs: cfg.sse.waitMs,
      requireNotification: cfg.sse.requireNotification,
    },
    pack: {
      enabled: cfg.pack.enabled,
      import: cfg.pack.import,
      zipPath: cfg.pack.zipPath,
      command: cfg.pack.command,
      argJson: cfg.pack.argJson,
      timeoutMs: cfg.pack.timeoutMs,
      grantCommand: cfg.pack.grantCommand,
      confirmTrust: cfg.pack.confirmTrust,
      confirmUpgrade: cfg.pack.confirmUpgrade,
      networkOpenApproved: cfg.pack.networkOpenApproved,
      toolPermissions: cfg.pack.toolPermissions,
      routePermissions: cfg.pack.routePermissions,
    },
  };
}

async function runDemo(cfg, outDir) {
  configureSecrets(cfg);
  runState.configSummary = sanitize(summarizeConfig(cfg));
  const client = new McpClient(cfg);
  const ctx = {
    cfg,
    client,
    initialized: false,
    sessionReady: false,
    sseHandle: null,
    subscribeOk: false,
    subscriptionId: null,
    grantActive: false,
    packGrantError: null,
  };

  const stopBeforeSession = () => {
    if (!ctx.initialized) return 'initialize 未通过，后续会话步骤跳过';
    return null;
  };
  const stopReason = () => {
    if (!ctx.initialized) return 'initialize 未通过，后续会话步骤跳过';
    if (!ctx.sessionReady) return 'notifications_initialized 未通过，后续会话步骤跳过';
    return null;
  };

  /* 1. initialize */
  await runStep('initialize', async (step) => {
    const token = cfg.token;
    let rpc;
    try {
      rpc = await client.rpc('initialize', {
        protocolVersion: DEFAULT_PROTOCOL_VERSION,
        capabilities: {},
        clientInfo: { name: 'legado-mcp-debug-demo', version: '1.0.0' },
      }, { token, withSession: false, id: 1 });
    } catch (err) {
      step.assert('initialize.transport', false, err && err.message ? err.message : String(err));
      return;
    }
    step.recordRequest(requestSummary(rpc, { tokenAttached: cfg.tokenConfigured }));
    const okHttp = step.assert('initialize.httpStatus200', rpc.httpStatus === 200, 'HTTP ' + rpc.httpStatus);
    if (!okHttp) {
      step.note('initialize HTTP ' + rpc.httpStatus + (rpc.bodySnippet ? ': ' + rpc.bodySnippet : ''));
      return;
    }
    step.assert('initialize.jsonrpcResponse', Boolean(rpc.rpcMessage));
    if (!rpc.rpcMessage) return;
    step.assert('initialize.noJsonrpcError', !rpc.rpcMessage.error, rpc.rpcMessage.error || null);
    const result = rpc.rpcMessage.result;
    const resultOk = step.assert('initialize.resultObject', isPlainObject(result));
    if (!resultOk) return;
    step.assert(
      'initialize.serverInfoName',
      isPlainObject(result.serverInfo) && typeof result.serverInfo.name === 'string' && result.serverInfo.name.length > 0,
    );
    step.assert(
      'initialize.protocolVersion',
      typeof result.protocolVersion === 'string' && result.protocolVersion.length > 0,
      result.protocolVersion === undefined ? null : String(result.protocolVersion),
    );
    step.assert(
      'initialize.capabilitiesTools',
      isPlainObject(result.capabilities) && isPlainObject(result.capabilities.tools),
    );
    if (rpc.sessionIdValue) client.sessionId = rpc.sessionIdValue;
    if (typeof result.protocolVersion === 'string' && result.protocolVersion.length > 0) {
      client.protocolVersion = result.protocolVersion;
    }
    if (step.status === 'pass') ctx.initialized = true;
    step.setData({
      protocolVersion: client.protocolVersion,
      sessionAssigned: rpc.sessionAssigned,
      serverInfo: result.serverInfo || null,
    });
  });

  /* 2. notifications/initialized */
  await runStep('notifications_initialized', async (step) => {
    const rpc = await client.rpc('notifications/initialized', undefined, { notification: true, withSession: true });
    step.recordRequest(requestSummary(rpc, { tokenAttached: cfg.tokenConfigured }));
    step.assert(
      'notifications_initialized.httpAccepted',
      [200, 202, 204].includes(rpc.httpStatus),
      'HTTP ' + rpc.httpStatus,
    );
    if (step.status === 'pass') ctx.sessionReady = true;
  }, stopBeforeSession());

  /* 3. tools/list */
  await runStep('tools_list', async (step) => {
    const rpc = await client.rpc('tools/list', {}, { withSession: true, id: 2 });
    step.recordRequest(requestSummary(rpc, { tokenAttached: cfg.tokenConfigured }));
    step.assert('tools_list.httpStatus200', rpc.httpStatus === 200, 'HTTP ' + rpc.httpStatus);
    step.assert('tools_list.jsonrpcResponse', Boolean(rpc.rpcMessage));
    if (!rpc.rpcMessage) return;
    step.assert('tools_list.noJsonrpcError', !rpc.rpcMessage.error, rpc.rpcMessage.error || null);
    const result = rpc.rpcMessage.result;
    const tools = result && Array.isArray(result.tools) ? result.tools : null;
    step.assert('tools_list.toolsArray', tools !== null);
    if (!tools) return;
    const names = tools.map((tool) => (tool && typeof tool.name === 'string' ? tool.name : ''));
    const nameSet = new Set(names.filter((name) => name.length > 0));
    step.assert('tools_list.uniqueNames', nameSet.size === names.length);
    const missingNew = NEW_TOOLS.filter((name) => !nameSet.has(name));
    const missingOld = OLD_TOOLS.filter((name) => !nameSet.has(name));
    step.assert('tools_list.new24Present', missingNew.length === 0, missingNew);
    step.assert('tools_list.old26Present', missingOld.length === 0, missingOld);
    const known = new Set([...NEW_TOOLS, ...OLD_TOOLS]);
    const dynamicNames = names.filter((name) => !known.has(name)).sort();
    const byName = new Map();
    for (const tool of tools) {
      if (tool && typeof tool.name === 'string') byName.set(tool.name, tool);
    }
    const annotationMismatches = [];
    for (const name of READ_DIAGNOSTIC_TOOLS) {
      const tool = byName.get(name);
      if (!tool) continue;
      const annotations = tool.annotations;
      const ok = isPlainObject(annotations) && annotations.readOnlyHint === true && annotations.openWorldHint === false;
      if (!ok) annotationMismatches.push({ name, expected: 'readOnlyHint=true,openWorldHint=false', actual: annotations || null });
    }
    for (const name of CONTROL_TOOLS) {
      const tool = byName.get(name);
      if (!tool) continue;
      const annotations = tool.annotations;
      const ok = isPlainObject(annotations) && annotations.readOnlyHint === false;
      if (!ok) annotationMismatches.push({ name, expected: 'readOnlyHint=false', actual: annotations || null });
    }
    for (const name of EXECUTION_TOOLS) {
      const tool = byName.get(name);
      if (!tool) continue;
      const annotations = tool.annotations;
      const ok = isPlainObject(annotations) && annotations.readOnlyHint === false && annotations.openWorldHint === true;
      if (!ok) annotationMismatches.push({ name, expected: 'readOnlyHint=false,openWorldHint=true', actual: annotations || null });
    }
    step.assert('tools_list.newToolAnnotations', annotationMismatches.length === 0, annotationMismatches);
    step.setData({
      toolCount: tools.length,
      newToolsPresent: NEW_TOOLS.length - missingNew.length,
      oldToolsPresent: OLD_TOOLS.length - missingOld.length,
      missingNew,
      missingOld,
      dynamicTools: dynamicNames,
    });
  }, stopReason());

  /* 4. auth_missing_token */
  await runStep('auth_missing_token', async (step) => {
    const rpc = await client.rpc('initialize', {
      protocolVersion: DEFAULT_PROTOCOL_VERSION,
      capabilities: {},
      clientInfo: { name: 'legado-mcp-debug-demo', version: '1.0.0' },
    }, { token: '', withSession: false, id: 3 });
    step.recordRequest(requestSummary(rpc, { tokenAttached: false }));
    if (cfg.expectProtected) {
      step.assert('auth_missing_token.http401', rpc.httpStatus === 401, 'HTTP ' + rpc.httpStatus);
      step.assert('auth_missing_token.noRpcResult', !(rpc.rpcMessage && rpc.rpcMessage.result));
    } else {
      step.assert('auth_missing_token.http200WhenUnprotected', rpc.httpStatus === 200, 'HTTP ' + rpc.httpStatus);
      const result = rpc.rpcMessage && rpc.rpcMessage.result;
      step.assert('auth_missing_token.rpcResultWhenUnprotected', isPlainObject(result));
    }
  });

  /* 5. auth_wrong_token */
  await runStep('auth_wrong_token', async (step) => {
    const wrongToken = deriveWrongToken(cfg);
    const rpc = await client.rpc('initialize', {
      protocolVersion: DEFAULT_PROTOCOL_VERSION,
      capabilities: {},
      clientInfo: { name: 'legado-mcp-debug-demo', version: '1.0.0' },
    }, { token: wrongToken, withSession: false, id: 4 });
    step.recordRequest(requestSummary(rpc, { tokenAttached: true }));
    if (cfg.expectProtected) {
      step.assert('auth_wrong_token.http401', rpc.httpStatus === 401, 'HTTP ' + rpc.httpStatus);
      step.assert('auth_wrong_token.noRpcResult', !(rpc.rpcMessage && rpc.rpcMessage.result));
    } else {
      step.assert('auth_wrong_token.http200WhenUnprotected', rpc.httpStatus === 200, 'HTTP ' + rpc.httpStatus);
      const result = rpc.rpcMessage && rpc.rpcMessage.result;
      step.assert('auth_wrong_token.rpcResultWhenUnprotected', isPlainObject(result));
    }
  });

  /* 6. get_mcp_permissions */
  await runStep('get_mcp_permissions', async (step) => {
    const rpc = await client.callTool('get_mcp_permissions', {}, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'get_mcp_permissions');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertSuccessEnvelope(step, env, 'get_mcp_permissions');
    const data = env.data;
    const dataOk = step.assert('get_mcp_permissions.dataObject', isPlainObject(data));
    if (!dataOk) return;
    step.assert('get_mcp_permissions.schemaVersion1', data.schemaVersion === 1);
    step.assert('get_mcp_permissions.tokenRequired', data.tokenRequired === cfg.expectProtected, data.tokenRequired);
    if (cfg.expectProtected) {
      step.assert('get_mcp_permissions.tokenConfigured', data.tokenConfigured === true, data.tokenConfigured);
      step.assert('get_mcp_permissions.newControlAvailable', data.newControlAvailable === true, data.newControlAvailable);
    } else {
      step.assert('get_mcp_permissions.newControlAvailableFalse', data.newControlAvailable === false, data.newControlAvailable);
    }
    step.assert('get_mcp_permissions.tokenConfiguredBoolean', typeof data.tokenConfigured === 'boolean');
    const legacy = Array.isArray(data.legacyWrites) ? data.legacyWrites : null;
    step.assert('get_mcp_permissions.legacyWritesArray', legacy !== null && legacy.length === 4);
    if (legacy) {
      const toolNames = legacy.map((item) => (item && typeof item.tool === 'string' ? item.tool : ''));
      const okSet = LEGACY_WRITE_TOOLS.every((name) => toolNames.includes(name)) &&
        legacy.every((item) => item && typeof item.enabled === 'boolean');
      step.assert('get_mcp_permissions.legacyWritesShape', okSet, legacy);
    }
    step.assert('get_mcp_permissions.packCommandsArray', Array.isArray(data.packCommands));
    step.assert(
      'get_mcp_permissions.guidance',
      typeof data.guidance === 'string' && data.guidance.length > 0,
    );
    const filtered = Array.isArray(data.packCommands)
      ? data.packCommands.filter((item) => item && isPlainObject(item.pack) && item.pack.id === cfg.packId)
      : [];
    step.setData({
      schemaVersion: data.schemaVersion,
      tokenRequired: data.tokenRequired,
      tokenConfigured: data.tokenConfigured,
      newControlAvailable: data.newControlAvailable,
      legacyWrites: legacy,
      packCommandCount: Array.isArray(data.packCommands) ? data.packCommands.length : null,
      packCommandsForPack: filtered,
    });
  }, stopReason());

  /* 7. read_only_get_app_state */
  await runStep('read_only_get_app_state', async (step) => {
    const rpc = await client.callTool('get_app_state', {}, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'get_app_state');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertSuccessEnvelope(step, env, 'get_app_state');
    const data = env.data;
    const ok = step.assert('get_app_state.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('get_app_state.schemaVersion1', data.schemaVersion === 1);
    step.assert('get_app_state.capturedAtEpochMs', Number.isInteger(data.capturedAtEpochMs) && data.capturedAtEpochMs > 0);
    step.assert('get_app_state.processEpoch', typeof data.processEpoch === 'string' && data.processEpoch.length > 0);
    const app = isPlainObject(data.app) ? data.app : {};
    step.assert('get_app_state.app.applicationId', typeof app.applicationId === 'string' && app.applicationId.length > 0);
    step.assert('get_app_state.app.versionName', typeof app.versionName === 'string' && app.versionName.length > 0);
    step.assert('get_app_state.app.versionCode', Number.isInteger(app.versionCode));
    step.assert('get_app_state.app.targetSdk', Number.isInteger(app.targetSdk));
    const lifecycle = isPlainObject(data.lifecycle) ? data.lifecycle : {};
    step.assert('get_app_state.lifecycle.foreground', typeof lifecycle.foreground === 'boolean');
    const auth = isPlainObject(data.auth) ? data.auth : {};
    step.assert('get_app_state.auth.tokenRequired', auth.tokenRequired === cfg.expectProtected, auth.tokenRequired);
    step.assert(
      'get_app_state.auth.newControlAvailable',
      auth.newControlAvailable === cfg.expectProtected,
      auth.newControlAvailable,
    );
    step.assert('get_app_state.limitationsArray', Array.isArray(data.limitations));
    step.setData(data);
  }, stopReason());

  /* 8. control_layer_probe (C layer; no side effects) */
  await runStep('control_layer_probe', async (step) => {
    const rpc = await client.callTool('set_mcp_tool_enabled', {}, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'set_mcp_tool_enabled');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    if (cfg.expectProtected) {
      step.assert('control_layer_probe.codeInvalidRequest', env.code === 'INVALID_REQUEST', env.code);
      step.assert('control_layer_probe.notLocked', env.code !== 'CONTROL_LAYER_LOCKED');
      step.assert('control_layer_probe.isErrorTrue', env.isError === true);
      const dataOk = step.assert('control_layer_probe.dataObject', isPlainObject(env.data));
      if (dataOk) step.assert('control_layer_probe.dataSchemaVersion1', env.data.schemaVersion === 1);
    } else {
      assertFixedFailureData(step, env, 'control_layer_probe', 'CONTROL_LAYER_LOCKED', 'TOKEN_PROTECTION_REQUIRED');
    }
    step.setData({
      envelopeCode: env.code,
      isError: env.isError,
      data: isPlainObject(env.data) ? {
        schemaVersion: env.data.schemaVersion,
        reason: env.data.reason,
        guidancePresent: typeof env.data.guidance === 'string' && env.data.guidance.length > 0,
      } : null,
    });
  }, stopReason());

  /* 9. execution_layer_probe (E layer; only when protection is expected off) */
  await runStep('execution_layer_probe', async (step) => {
    const rpc = await client.callTool('pack_call', {
      id: cfg.packId,
      command: 'source_echo',
      argJson: '{}',
    }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'pack_call');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertFixedFailureData(step, env, 'pack_call', 'CONTROL_LAYER_LOCKED', 'TOKEN_PROTECTION_REQUIRED');
    step.setData({
      envelopeCode: env.code,
      isError: env.isError,
      data: isPlainObject(env.data) ? {
        schemaVersion: env.data.schemaVersion,
        reason: env.data.reason,
        guidancePresent: typeof env.data.guidance === 'string' && env.data.guidance.length > 0,
      } : null,
    });
  }, cfg.expectProtected ? 'skip: expectProtected=true（保护开启时由 pack_call 演示与 C 层探测覆盖）' : stopReason());

  /* 10-14. SSE subscription flow */
  let sseSkip = null;
  if (!cfg.sse.enabled) sseSkip = 'sse.enabled=false';
  else if (stopReason()) sseSkip = stopReason();

  await runStep('sse_stream_open', async (step) => {
    const handle = await openSseStream({
      endpoint: cfg.endpoint,
      token: cfg.token,
      sessionId: client.sessionId,
      protocolVersion: client.protocolVersion,
      timeoutMs: cfg.timeoutMs,
    });
    step.recordRequest({
      rpcMethod: 'GET /mcp (SSE)',
      httpMethod: 'GET',
      path: MCP_PATH,
      httpStatus: handle.status,
      responseContentType: handle.contentType,
      sessionAssigned: Boolean(client.sessionId),
      tokenAttached: cfg.tokenConfigured,
    });
    step.assert('sse_stream_open.http200', handle.ok === true, 'HTTP ' + handle.status + ' ' + (handle.contentType || ''));
    step.assert(
      'sse_stream_open.contentTypeEventStream',
      String(handle.contentType || '').toLowerCase().includes('text/event-stream'),
      handle.contentType,
    );
    if (handle.ok) {
      ctx.sseHandle = handle;
      step.setData({ status: handle.status, contentType: handle.contentType });
    } else {
      step.note('GET SSE 不可用：HTTP ' + handle.status + (handle.bodySnippet ? ' ' + handle.bodySnippet : ''));
      handle.close();
    }
  }, sseSkip);

  const sseAfterStream = sseSkip || (ctx.sseHandle && ctx.sseHandle.ok ? null : 'sse_stream_open 未通过，跳过订阅步骤');

  await runStep('subscribe_app_events', async (step) => {
    const args = { topics: cfg.sse.topics, ttlSec: cfg.sse.ttlSec };
    if (cfg.sse.packId !== null) args.packId = cfg.sse.packId;
    const rpc = await client.callTool('subscribe_app_events', args, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'subscribe_app_events');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    if (env.code !== 'OK' || env.isError !== false) {
      assertEnvelopeShape(step, env, 'subscribe_app_events');
      step.assert('subscribe_app_events.successEnvelope', false, { code: env.code, data: env.data, message: env.message });
      step.note('subscribe_app_events 返回错误封套 code=' + env.code);
      step.setData({ envelopeCode: env.code, data: env.data, message: env.message });
      return;
    }
    assertSuccessEnvelope(step, env, 'subscribe_app_events');
    const data = env.data;
    const ok = step.assert('subscribe_app_events.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('subscribe_app_events.schemaVersion1', data.schemaVersion === 1);
    step.assert(
      'subscribe_app_events.subscriptionId',
      typeof data.subscriptionId === 'string' && data.subscriptionId.length > 0 && data.subscriptionId.length <= 64,
    );
    step.assert('subscribe_app_events.processEpoch', typeof data.processEpoch === 'string' && data.processEpoch.length > 0);
    step.assert('subscribe_app_events.cursor', typeof data.cursor === 'string');
    step.assert('subscribe_app_events.expiresAtEpochMs', Number.isInteger(data.expiresAtEpochMs));
    const topics = Array.isArray(data.topics) ? data.topics : null;
    const topicSet = topics ? new Set(topics) : new Set();
    const requestedSet = new Set(cfg.sse.topics);
    step.assert(
      'subscribe_app_events.topicsMatch',
      topics !== null && topics.length === requestedSet.size &&
        [...requestedSet].every((topic) => topicSet.has(topic)),
      topics,
    );
    validateCoverage(step, data.coverage, 'subscribe_app_events');
    if (step.status === 'pass') {
      ctx.subscribeOk = true;
      ctx.subscriptionId = data.subscriptionId;
    }
    step.setData({
      schemaVersion: data.schemaVersion,
      subscriptionId: data.subscriptionId,
      processEpoch: data.processEpoch,
      cursor: data.cursor,
      expiresAtEpochMs: data.expiresAtEpochMs,
      topics: data.topics,
      coverage: data.coverage,
    });
  }, sseAfterStream);

  await runStep('sse_notifications', async (step) => {
    const handle = ctx.sseHandle;
    const subscriptionId = ctx.subscriptionId;
    const matched = [];
    let checked = 0;
    const deadline = Date.now() + cfg.sse.waitMs;
    while (true) {
      const all = handle.messages;
      for (; checked < all.length; checked++) {
        const message = all[checked];
        if (
          message && message.method === 'notifications/message' &&
          message.params && message.params.logger === 'legado.app_events' &&
          message.params.data && message.params.data.subscriptionId === subscriptionId
        ) {
          matched.push(message);
        }
      }
      if (matched.length > 0 || Date.now() >= deadline) break;
      await delay(Math.min(50, Math.max(0, deadline - Date.now())));
    }
    const observed = matched.length > 0;
    step.assert('sse_notifications.observedOrNotRequired', observed || !cfg.sse.requireNotification, {
      observed,
      requireNotification: cfg.sse.requireNotification,
      waitMs: cfg.sse.waitMs,
      streamMessages: handle.messages.length,
    });
    let validCount = 0;
    const invalid = [];
    for (const notification of matched) {
      const shape = validateNotificationShape(notification);
      if (shape.valid) validCount++;
      else invalid.push(shape.errors);
    }
    step.assert('sse_notifications.allMatchedShapesValid', invalid.length === 0, invalid);
    const samples = matched.slice(0, 5).map((notification) => {
      const data = notification.params.data;
      if (data.event) {
        return {
          kind: 'event',
          subscriptionId: data.subscriptionId,
          seq: data.event.seq,
          topic: data.event.topic,
          type: data.event.type,
          atEpochMs: data.event.atEpochMs,
        };
      }
      return { kind: 'gap', subscriptionId: data.subscriptionId, gap: data.gap };
    });
    step.setData({
      notificationObserved: observed,
      matchedCount: matched.length,
      validCount,
      invalidCount: invalid.length,
      streamMessageCount: handle.messages.length,
      samples,
      note: observed ? null : 'no legado.app_events notification within waitMs (not fabricated)',
    });
    if (!observed) {
      step.note('窗口内未观察到 legado.app_events 通知（observed=false，未伪造）');
    }
    ctx.notificationsObserved = observed;
    ctx.notificationMatchedCount = matched.length;
  }, sseAfterStream || (ctx.subscribeOk ? null : 'subscribe_app_events 未成功，跳过通知等待'));

  await runStep('unsubscribe_app_events', async (step) => {
    const first = await client.callTool('unsubscribe_app_events', { subscriptionId: ctx.subscriptionId }, { withSession: true });
    const parsedFirst = parseToolCall(step, first, 'unsubscribe_first');
    if (!parsedFirst.ok) return;
    const envFirst = parsedFirst.envelope;
    assertSuccessEnvelope(step, envFirst, 'unsubscribe_first');
    const d1 = envFirst.data;
    step.assert('unsubscribe_first.dataObject', isPlainObject(d1));
    if (isPlainObject(d1)) {
      step.assert('unsubscribe_first.schemaVersion1', d1.schemaVersion === 1);
      step.assert('unsubscribe_first.subscriptionIdMatch', d1.subscriptionId === ctx.subscriptionId);
      step.assert('unsubscribe_first.removedTrue', d1.removed === true, d1.removed);
    }
    const second = await client.callTool('unsubscribe_app_events', { subscriptionId: ctx.subscriptionId }, { withSession: true });
    const parsedSecond = parseToolCall(step, second, 'unsubscribe_repeat');
    if (!parsedSecond.ok) return;
    const envSecond = parsedSecond.envelope;
    assertSuccessEnvelope(step, envSecond, 'unsubscribe_repeat');
    const d2 = envSecond.data;
    step.assert('unsubscribe_repeat.dataObject', isPlainObject(d2));
    if (isPlainObject(d2)) {
      step.assert('unsubscribe_repeat.schemaVersion1', d2.schemaVersion === 1);
      step.assert('unsubscribe_repeat.subscriptionIdMatch', d2.subscriptionId === ctx.subscriptionId);
      step.assert('unsubscribe_repeat.removedFalse', d2.removed === false, d2.removed);
    }
    if (ctx.sseHandle) {
      ctx.sseHandle.close();
      runState.cleanup.push({ action: 'close_sse_stream', ok: true });
    }
    ctx.subscribeOk = false;
    step.setData({ first: d1, repeat: d2 });
  }, ctx.subscribeOk ? null : 'subscribe_app_events 未成功，跳过退订');

  await runStep('unsubscribe_unknown', async (step) => {
    const rpc = await client.callTool('unsubscribe_app_events', { subscriptionId: 'mcp-debug-demo-unknown-sub' }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'unsubscribe_unknown');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertFixedFailureData(step, env, 'unsubscribe_unknown', 'SUBSCRIPTION_NOT_FOUND', null);
    step.setData({ envelopeCode: env.code, data: env.data, message: env.message });
  }, ctx.subscriptionId ? null : '无有效订阅，跳过未知订阅退订');

  /* 15-19. Optional pack demo */
  const packSkip = !cfg.pack.enabled ? 'pack.enabled=false' : stopReason();
  let preview = null;

  await runStep('pack_import_prepare', async (step) => {
    const zipPath = path.resolve(process.cwd(), cfg.pack.zipPath);
    let bytes;
    try {
      const stat = fs.statSync(zipPath);
      if (!stat.isFile()) throw new Error('not a regular file');
      if (stat.size <= 0) throw new Error('empty file');
      if (stat.size > MAX_PACK_ZIP_BYTES) throw new Error('size ' + stat.size + ' exceeds 1048576 bytes');
      bytes = fs.readFileSync(zipPath);
    } catch (err) {
      step.assert('pack_import_prepare.zipReadable', false, err && err.message ? err.message : String(err));
      return;
    }
    const fileName = path.basename(zipPath);
    step.assert('pack_import_prepare.fileName', fileName.length > 0 && fileName.length <= 255);
    const base64 = bytes.toString('base64');
    const rpc = await client.callTool('pack_import_prepare', {
      source: { kind: 'bytes', fileName, base64 },
    }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'pack_import_prepare');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertSuccessEnvelope(step, env, 'pack_import_prepare');
    const data = env.data;
    const ok = step.assert('pack_import_prepare.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('pack_import_prepare.schemaVersion1', data.schemaVersion === 1);
    step.assert(
      'pack_import_prepare.previewId',
      typeof data.previewId === 'string' && data.previewId.length > 0 && data.previewId.length <= 64,
    );
    step.assert('pack_import_prepare.expiresAtEpochMs', Number.isInteger(data.expiresAtEpochMs));
    step.assert('pack_import_prepare.contentSha256', hex64(data.contentSha256), data.contentSha256);
    step.assert('pack_import_prepare.permissionHash', hex64(data.permissionHash), data.permissionHash);
    const manifest = isPlainObject(data.manifest) ? data.manifest : null;
    step.assert('pack_import_prepare.manifestObject', manifest !== null);
    if (manifest) {
      step.assert('pack_import_prepare.manifestId', typeof manifest.id === 'string' && manifest.id.length > 0);
      step.assert('pack_import_prepare.manifestCommandsArray', Array.isArray(manifest.commands));
    }
    const download = isPlainObject(data.download) ? data.download : null;
    step.assert('pack_import_prepare.downloadObject', download !== null);
    if (download) {
      step.assert('pack_import_prepare.downloadBytes', decimalString(download.bytes), download.bytes);
      step.assert('pack_import_prepare.downloadSha256', hex64(download.sha256), download.sha256);
    }
    step.assert('pack_import_prepare.risksArray', Array.isArray(data.risks));
    const requires = isPlainObject(data.requires) ? data.requires : null;
    step.assert('pack_import_prepare.requiresObject', requires !== null);
    if (requires) {
      step.assert('pack_import_prepare.requires.trustConfirmation', typeof requires.trustConfirmation === 'boolean');
      step.assert('pack_import_prepare.requires.networkOpenApproval', typeof requires.networkOpenApproval === 'boolean');
      step.assert('pack_import_prepare.requires.upgradeConfirmation', typeof requires.upgradeConfirmation === 'boolean');
    }
    step.assert('pack_import_prepare.enabledOnCommit', typeof data.enabledOnCommit === 'boolean');
    if (manifest && manifest.id !== cfg.packId) {
      step.assert('pack_import_prepare.manifestIdMatchesPackId', false, { expected: cfg.packId, actual: manifest.id });
    }
    if (step.status === 'pass') {
      preview = {
        previewId: data.previewId,
        contentSha256: data.contentSha256,
        permissionHash: data.permissionHash,
        requires: requires || {},
      };
    }
    step.setData({
      previewId: data.previewId,
      expiresAtEpochMs: data.expiresAtEpochMs,
      pack: data.pack || null,
      manifest,
      download,
      contentSha256: data.contentSha256,
      permissionHash: data.permissionHash,
      permissions: data.permissions || null,
      risks: data.risks,
      requires,
      enabledOnCommit: data.enabledOnCommit,
    });
  }, packSkip || (cfg.pack.import ? null : 'pack.import=false（假设包已安装启用，跳过导入）'));

  await runStep('pack_import_commit', async (step) => {
    const requires = preview.requires || {};
    let blocked = false;
    if (requires.trustConfirmation === true && cfg.pack.confirmTrust !== true) {
      step.assert('pack_import_commit.confirmTrust', false, 'preview.requires.trustConfirmation=true 需显式 pack.confirmTrust=true');
      blocked = true;
    }
    if (requires.upgradeConfirmation === true && cfg.pack.confirmUpgrade !== true) {
      step.assert('pack_import_commit.confirmUpgrade', false, 'preview.requires.upgradeConfirmation=true 需显式 pack.confirmUpgrade=true');
      blocked = true;
    }
    if (requires.networkOpenApproval === true && cfg.pack.networkOpenApproved !== true) {
      step.assert('pack_import_commit.networkOpenApproved', false, 'preview.requires.networkOpenApproval=true 需显式 pack.networkOpenApproved=true');
      blocked = true;
    }
    if (blocked) return;
    const confirmTrust = requires.trustConfirmation === true && cfg.pack.confirmTrust === true;
    const confirmUpgrade = requires.upgradeConfirmation === true && cfg.pack.confirmUpgrade === true;
    const networkOpenApproved = requires.networkOpenApproval === true && cfg.pack.networkOpenApproved === true;
    const rpc = await client.callTool('pack_import_commit', {
      previewId: preview.previewId,
      contentSha256: preview.contentSha256,
      permissionHash: preview.permissionHash,
      confirmTrust,
      confirmUpgrade,
      networkOpenApproved,
      toolPermissions: cfg.pack.toolPermissions,
      routePermissions: cfg.pack.routePermissions,
    }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'pack_import_commit');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertSuccessEnvelope(step, env, 'pack_import_commit');
    const data = env.data;
    const ok = step.assert('pack_import_commit.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('pack_import_commit.schemaVersion1', data.schemaVersion === 1);
    step.assert(
      'pack_import_commit.infoId',
      isPlainObject(data.info) && data.info.id === cfg.packId,
      isPlainObject(data.info) ? data.info.id : null,
    );
    step.assert('pack_import_commit.enabledBoolean', typeof data.enabled === 'boolean');
    step.assert('pack_import_commit.contentSha256Match', data.contentSha256 === preview.contentSha256);
    step.setData({
      infoId: isPlainObject(data.info) ? data.info.id : null,
      enabled: data.enabled,
      contentSha256: data.contentSha256,
    });
  }, packSkip || (cfg.pack.import ? (preview ? null : 'pack_import_prepare 未成功，跳过 commit') : 'pack.import=false'));

  await runStep('get_mcp_permissions_pack', async (step) => {
    const rpc = await client.callTool('get_mcp_permissions', { id: cfg.packId }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'get_mcp_permissions_pack');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    if (env.code !== 'OK' || env.isError !== false) {
      assertEnvelopeShape(step, env, 'get_mcp_permissions_pack');
      step.assert('get_mcp_permissions_pack.successEnvelope', false, { code: env.code, data: env.data, message: env.message });
      step.setData({ envelopeCode: env.code, data: env.data, message: env.message });
      return;
    }
    assertSuccessEnvelope(step, env, 'get_mcp_permissions_pack');
    const data = env.data;
    const ok = step.assert('get_mcp_permissions_pack.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('get_mcp_permissions_pack.schemaVersion1', data.schemaVersion === 1);
    const commands = Array.isArray(data.packCommands) ? data.packCommands : null;
    step.assert('get_mcp_permissions_pack.packCommandsNonEmpty', commands !== null && commands.length > 0);
    if (!commands) return;
    const shapeOk = commands.every((item) =>
      isPlainObject(item) &&
      isPlainObject(item.pack) && item.pack.id === cfg.packId &&
      typeof item.command === 'string' && item.command.length > 0 &&
      (item.effect === 'write' || item.effect === 'unknown') &&
      typeof item.enabled === 'boolean' &&
      Array.isArray(item.requiredToolGrants) &&
      item.requiredToolGrants.every((grant) => typeof grant === 'string') &&
      (item.reason === null || typeof item.reason === 'string')
    );
    step.assert('get_mcp_permissions_pack.entriesShape', shapeOk, commands);
    if (cfg.packId === 'mcp-control-demo') {
      const byCommand = new Map(commands.map((item) => [item.command, item]));
      const expectEntry = (command, effect, grants) => {
        const entry = byCommand.get(command);
        step.assert('get_mcp_permissions_pack.' + command + '.present', Boolean(entry));
        if (!entry) return;
        step.assert('get_mcp_permissions_pack.' + command + '.effect', entry.effect === effect, entry.effect);
        const sorted = Array.isArray(entry.requiredToolGrants) ? [...entry.requiredToolGrants].sort() : [];
        step.assert(
          'get_mcp_permissions_pack.' + command + '.requiredToolGrants',
          isDeepStrictEqual(sorted, [...grants].sort()),
          entry.requiredToolGrants,
        );
      };
      expectEntry('alias_write', 'write', ['mcpctl_write']);
      expectEntry('alias_read', 'unknown', ['mcpctl_read']);
      expectEntry('source_echo', 'unknown', []);
      expectEntry('internal_echo', 'unknown', []);
      expectEntry('slow_bounded', 'unknown', []);
      expectEntry('tts_say', 'unknown', []);
      expectEntry('selfcheck', 'unknown', []);
    }
    step.setData({ packCommands: commands });
  }, packSkip);

  await runStep('pack_grant', async (step) => {
    const rpc = await client.callTool('set_mcp_tool_enabled', {
      scope: 'pack_command',
      id: cfg.packId,
      command: cfg.pack.command,
      enabled: true,
    }, { withSession: true });
    const parsed = parseToolCall(step, rpc, 'pack_grant');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    assertSuccessEnvelope(step, env, 'pack_grant');
    const data = env.data;
    const ok = step.assert('pack_grant.dataObject', isPlainObject(data));
    if (!ok) return;
    step.assert('pack_grant.schemaVersion1', data.schemaVersion === 1);
    step.assert('pack_grant.scope', data.scope === 'pack_command', data.scope);
    step.assert('pack_grant.packId', isPlainObject(data.pack) && data.pack.id === cfg.packId);
    step.assert('pack_grant.command', data.command === cfg.pack.command, data.command);
    step.assert('pack_grant.enabledTrue', data.enabled === true, data.enabled);
    if (step.status === 'pass') ctx.grantActive = true;
    step.setData({ scope: data.scope, pack: data.pack, command: data.command, enabled: data.enabled });
  }, packSkip || (cfg.pack.grantCommand ? null : 'pack.grantCommand=false'));

  await runStep('pack_call', async (step) => {
    const rpc = await client.callTool('pack_call', {
      id: cfg.packId,
      command: cfg.pack.command,
      argJson: cfg.pack.argJson,
      timeoutMs: cfg.pack.timeoutMs,
    }, { withSession: true, timeoutMs: Math.max(cfg.timeoutMs, cfg.pack.timeoutMs + 5000) });
    const parsed = parseToolCall(step, rpc, 'pack_call');
    if (!parsed.ok) return;
    const env = parsed.envelope;
    if (cfg.pack.grantCommand) {
      assertPackResultShape(step, env, 'pack_call');
      step.assert('pack_call.codeOK', env.code === 'OK', env.code);
      step.assert('pack_call.isErrorFalse', env.isError === false);
      const data = env.data;
      const dataOk = step.assert('pack_call.dataObject', isPlainObject(data));
      if (dataOk && cfg.packId === 'mcp-control-demo' && cfg.pack.command === 'source_echo') {
        const parsedArg = cfg.pack.argJson.trim() === '' ? null : JSON.parse(cfg.pack.argJson);
        step.assert('pack_call.demo.packId', data.packId === 'mcp-control-demo', data.packId);
        step.assert('pack_call.demo.command', data.command === 'source_echo', data.command);
        step.assert('pack_call.demo.sourceExported', data.sourceExported === true, data.sourceExported);
        step.assert('pack_call.demo.arg', isDeepStrictEqual(data.arg, parsedArg));
        const expectedRoute = 'pack://mcp-control-demo/source_echo?arg=' + encodeURIComponent(JSON.stringify(parsedArg));
        step.assert('pack_call.demo.route', data.route === expectedRoute, data.route);
      }
      step.setData({ code: env.code, message: env.message, requestId: env.requestId, elapsedMs: env.elapsedMs, data });
    } else {
      assertPackResultShape(step, env, 'pack_call');
      step.assert(
        'pack_call.defaultDenyPermissionDenied',
        env.code === 'PERMISSION_DENIED' && env.isError === true,
        { code: env.code, message: env.message, note: 'pack.grantCommand=false 断言默认拒绝；若此前已授权请撤销或设 grantCommand=true' },
      );
      step.setData({ code: env.code, message: env.message, requestId: env.requestId, elapsedMs: env.elapsedMs, data: env.data });
    }
  }, packSkip);

  /* Cleanup before session termination: close SSE, revoke grant (same session), destroy agent later */
  if (ctx.sseHandle && !ctx.sseHandle.closed) {
    ctx.sseHandle.close();
    runState.cleanup.push({ action: 'close_sse_stream', ok: true });
  }
  if (ctx.grantActive) {
    let revokeOk = false;
    let revokeDetail = null;
    try {
      const rpc = await client.callTool('set_mcp_tool_enabled', {
        scope: 'pack_command',
        id: cfg.packId,
        command: cfg.pack.command,
        enabled: false,
      }, { withSession: true });
      const parsed = readToolResult(rpc.rpcMessage);
      revokeOk = rpc.httpStatus === 200 && parsed.ok && parsed.textEnvelope && parsed.textEnvelope.code === 'OK' &&
        parsed.textEnvelope.isError === false && isPlainObject(parsed.textEnvelope.data) &&
        parsed.textEnvelope.data.enabled === false;
      revokeDetail = revokeOk ? 'enabled=false 已确认' : sanitize({ httpStatus: rpc.httpStatus, envelope: parsed.textEnvelope || null });
    } catch (err) {
      revokeDetail = sanitize(err && err.message ? err.message : String(err));
    }
    runState.cleanup.push({ action: 'revoke_pack_command_grant', ok: revokeOk, detail: revokeDetail });
    ctx.grantActive = false;
  }

  /* 20. DELETE /mcp session termination */
  await runStep('session_delete', async (step) => {
    if (!client.sessionId) {
      step.note('服务端未分配 mcp-session-id，跳过 DELETE');
      return;
    }
    const res = await client.deleteSession();
    step.recordRequest({
      rpcMethod: 'DELETE /mcp',
      httpMethod: 'DELETE',
      path: MCP_PATH,
      httpStatus: res.httpStatus,
      responseContentType: res.contentType,
      sessionAssigned: true,
      tokenAttached: cfg.tokenConfigured,
    });
    step.assert('session_delete.status2xx', [200, 202, 204].includes(res.httpStatus), 'HTTP ' + res.httpStatus);
    step.setData({ status: res.httpStatus });
  }, stopReason());

  httpAgent.destroy();
  runState.cleanup.push({ action: 'destroy_http_agent', ok: true });
}

/* ------------------------------------------------------------------ */
/* Evidence writing & redaction scan                                  */
/* ------------------------------------------------------------------ */

function sha256HexText(text) {
  return createHash('sha256').update(text, 'utf8').digest('hex');
}

function buildSummary(exitCode) {
  const counts = { total: runState.steps.length, passed: 0, failed: 0, skipped: 0 };
  const lines = [];
  lines.push('mcp-debug-demo evidence');
  const cfg = runState.configSummary || {};
  lines.push('endpoint: ' + (cfg.endpoint || '(unknown)') + ' (loopback only)');
  lines.push('expectProtected: ' + String(cfg.expectProtected));
  lines.push('tokenConfigured: ' + String(cfg.tokenConfigured));
  lines.push('packId: ' + String(cfg.packId));
  lines.push('pack.enabled: ' + String(cfg.pack && cfg.pack.enabled));
  lines.push('sse.enabled: ' + String(cfg.sse && cfg.sse.enabled));
  lines.push('');
  for (const step of runState.steps) {
    if (step.status === 'pass') counts.passed++;
    else if (step.status === 'fail') counts.failed++;
    else counts.skipped++;
    const failedAsserts = step.assertions.filter((item) => !item.ok).map((item) => item.check);
    lines.push(
      '[' + step.status.toUpperCase() + '] ' + step.name +
      (step.message ? ' — ' + step.message : '') +
      (failedAsserts.length ? ' — failed: ' + failedAsserts.join(', ') : ''),
    );
  }
  lines.push('');
  if (runState.cleanup.length) {
    lines.push('cleanup:');
    for (const item of runState.cleanup) {
      lines.push('  - ' + item.action + ': ' + (item.ok ? 'ok' : 'FAILED') + (item.detail ? ' (' + (typeof item.detail === 'string' ? item.detail : JSON.stringify(item.detail)) + ')' : ''));
    }
    lines.push('');
  }
  lines.push('RESULT: ' + (exitCode === 0 ? 'PASS' : 'FAIL') + ' (exit ' + exitCode + ')');
  return { counts, text: lines.join('\n') + '\n' };
}

function writeEvidence(outDir, exitCode, counts) {
  const toolsListedStep = runState.steps.find((step) => step.name === 'tools_list');
  const sseStep = runState.steps.find((step) => step.name === 'sse_notifications');
  const evidence = {
    schemaVersion: SCHEMA_VERSION,
    script: SCRIPT_REL,
    startedAt: runState.startedAt,
    finishedAt: runState.finishedAt,
    configSummary: runState.configSummary,
    steps: runState.steps,
    cleanup: runState.cleanup,
    summary: {
      total: counts.total,
      passed: counts.passed,
      failed: counts.failed,
      skipped: counts.skipped,
      toolsListed: toolsListedStep && toolsListedStep.data ? {
        toolCount: toolsListedStep.data.toolCount,
        newToolsPresent: toolsListedStep.data.newToolsPresent,
        oldToolsPresent: toolsListedStep.data.oldToolsPresent,
        missingNew: toolsListedStep.data.missingNew,
        missingOld: toolsListedStep.data.missingOld,
        dynamicTools: toolsListedStep.data.dynamicTools,
      } : null,
      notificationsObserved: sseStep && sseStep.data ? sseStep.data.notificationObserved : null,
    },
    exitCode,
  };
  const evidenceText = JSON.stringify(sanitize(evidence), null, 2) + '\n';
  const summary = buildSummary(exitCode);
  const summaryText = redactString(summary.text);
  const evidencePath = path.join(outDir, 'evidence.json');
  const summaryPath = path.join(outDir, 'summary.txt');
  if (path.dirname(evidencePath) !== outDir || path.dirname(summaryPath) !== outDir) {
    throw new Error('evidence path escaped --out directory');
  }
  fs.writeFileSync(evidencePath, evidenceText, 'utf8');
  fs.writeFileSync(summaryPath, summaryText, 'utf8');

  // Redaction scan: read back what was written and ensure no secret / auth-header text leaked.
  const files = [
    { name: 'evidence.json', text: evidenceText },
    { name: 'summary.txt', text: summaryText },
  ];
  const leaks = [];
  const headerPattern = /(x-legado-token|authorization)/i;
  for (const file of files) {
    for (let i = 0; i < redactionState.secrets.length; i++) {
      const secret = redactionState.secrets[i];
      if (secret && file.text.includes(secret)) leaks.push({ file: file.name, kind: 'secret-substring' });
    }
    if (headerPattern.test(file.text)) leaks.push({ file: file.name, kind: 'auth-header-text' });
  }
  const redactionCheck = {
    schemaVersion: SCHEMA_VERSION,
    secretsScanned: redactionState.secrets.length,
    checkedFiles: files.map((file) => ({
      name: file.name,
      bytes: Buffer.byteLength(file.text, 'utf8'),
      sha256: sha256HexText(file.text),
    })),
    leaks,
    ok: leaks.length === 0,
  };
  if (leaks.length > 0) {
    // Never echo the secret itself; only the kind of leak.
    redactionCheck.leaks = leaks.map((item) => ({ file: item.file, kind: item.kind }));
  }
  fs.writeFileSync(path.join(outDir, 'redaction-check.json'), JSON.stringify(redactionCheck, null, 2) + '\n', 'utf8');
  return { leaks: leaks.length, counts };
}

/* ------------------------------------------------------------------ */
/* Main                                                               */
/* ------------------------------------------------------------------ */

async function main() {
  let cli;
  try {
    cli = parseCli(process.argv.slice(2));
  } catch (err) {
    if (err instanceof UsageError) {
      process.stderr.write('用法错误：' + err.message + '\n\n');
      process.stderr.write('用法：node tools/mcp-debug-demo.mjs --config <受保护本地配置.json> --out <本轮证据目录>\n');
      process.stderr.write('      node tools/mcp-debug-demo.mjs --help\n');
      return 2;
    }
    throw err;
  }
  if (cli.help) {
    process.stdout.write(HELP_TEXT);
    return 0;
  }

  let cfg;
  try {
    cfg = loadConfig(cli.config);
  } catch (err) {
    if (err instanceof ConfigError) {
      process.stderr.write('配置错误：' + err.message + '\n');
      return 2;
    }
    throw err;
  }

  const outDir = path.resolve(process.cwd(), cli.out);
  try {
    fs.mkdirSync(outDir, { recursive: true });
    if (!fs.statSync(outDir).isDirectory()) throw new Error('not a directory');
  } catch (err) {
    process.stderr.write('证据目录不可创建：' + (err && err.message ? err.message : String(err)) + '\n');
    return 2;
  }

  // Install process-level safety nets: never print an uncaught error object that could
  // theoretically embed config content; only sanitized messages reach stdout/stderr.
  try {
    await runDemo(cfg, outDir);
  } catch (err) {
    const step = makeStep('unhandled_error');
    step.status = 'fail';
    step.note('unhandled: ' + (err && err.message ? err.message : String(err)));
  } finally {
    runState.finishedAt = new Date().toISOString();
  }

  // Exit code: fail when any step failed, cleanup failed, or redaction scan leaks.
  let exitCode = 0;
  for (const step of runState.steps) {
    if (step.status === 'fail') exitCode = 1;
  }
  for (const item of runState.cleanup) {
    if (!item.ok) exitCode = 1;
  }
  // Build counts for summary/evidence.
  const preliminary = buildSummary(exitCode);
  let redactionResult;
  try {
    redactionResult = writeEvidence(outDir, exitCode, preliminary.counts);
  } catch (err) {
    process.stderr.write('写入证据失败：' + redactString(err && err.message ? err.message : String(err)) + '\n');
    return 1;
  }
  if (redactionResult.leaks > 0) {
    exitCode = 1;
    const fixed = buildSummary(exitCode);
    try {
      writeEvidence(outDir, exitCode, fixed.counts);
    } catch (_) {
      /* first write already succeeded; keep exit 1 */
    }
  }

  // Console output (sanitized; never prints token or headers).
  for (const step of runState.steps) {
    const failedAsserts = step.assertions.filter((item) => !item.ok).map((item) => item.check);
    process.stdout.write(
      '[' + step.status.toUpperCase() + '] ' + step.name +
      (step.message ? ' — ' + step.message : '') +
      (failedAsserts.length ? ' — failed: ' + failedAsserts.join(', ') : '') + '\n',
    );
  }
  for (const item of runState.cleanup) {
    if (!item.ok) process.stdout.write('[CLEANUP-FAIL] ' + item.action + '\n');
  }
  process.stdout.write(
    'evidence: ' + outDir + ' (evidence.json, summary.txt, redaction-check.json)\n' +
    'RESULT: ' + (exitCode === 0 ? 'PASS' : 'FAIL') + ' (exit ' + exitCode + ')\n',
  );
  return exitCode;
}

main()
  .then((code) => {
    process.exitCode = code;
  })
  .catch((err) => {
    // Last-resort handler: sanitize any message before writing.
    try {
      const msg = redactionState.secrets.length
        ? redactString(err && err.message ? err.message : String(err))
        : 'internal error';
      process.stderr.write('内部错误：' + msg + '\n');
    } catch (_) {
      process.stderr.write('内部错误\n');
    }
    process.exitCode = 1;
  });
