#!/usr/bin/env node
/*
 * Legacy pack authoring checker - node CLI.
 *
 * This file is a thin node shell around the already-shipped single-file
 * checker in tools/pack-check.html. The static ZIP reader, strict manifest
 * validator, single-file header parser and the JS sandbox worker are extracted
 * from that HTML at runtime, so both tools apply the same rules. The only
 * node-specific adaptations are:
 *
 *   - ZIP deflate uses node:zlib with the same size/CRC checks as the page's
 *     DecompressionStream path;
 *   - SHA-256 uses node:crypto over the original bytes;
 *   - the Worker is replaced by a node:vm context with no host objects passed
 *     into package code (node:vm is still not the Rhino security boundary).
 *
 * Authority remains the Android host: PackImporter / PackManifestParser /
 * JsPackRuntimeProvider. Passing here does not prove the App will accept the
 * pack. The page's wording applies: 编写时参考检查；导入时以 App 校验为准。
 *
 * Usage:
 *   node tools/pack-check.mjs [--json] [--no-self-test] [--verbose] <pack> [...]
 *
 * Exit codes:
 *   0  static checks have no errors and declared JS self-tests pass; offline
 *      boundaries (http / DEX / native) are reported as unverified, not passed.
 *      The 2000-entry check list cap is display-only: complete severity
 *      counters decide this code, so a truncated list cannot hide an error.
 *   1  static errors, failed/timed-out/skipped self-tests, or unreadable input
 *   2  usage error, or tools/pack-check.html cannot be loaded
 */

import { readFile } from 'node:fs/promises';
import { createHash, randomUUID, webcrypto } from 'node:crypto';
import { inflateRawSync } from 'node:zlib';
import { Buffer } from 'node:buffer';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';
import * as vm from 'node:vm';

const TOOL_NOTE = '编写时参考检查；导入时以 App 校验为准。';
const DEFAULT_SELF_TEST_TIMEOUT_MS = 10000;
const HARD_SELF_TEST_TIMEOUT_MS = 30000;
const MAX_LOG_MESSAGE_CHARS = 8192;
const MAX_LOG_TOTAL_CHARS = 512 * 1024;

const HERE = path.dirname(fileURLToPath(import.meta.url));
const HTML_PATH = path.join(HERE, 'pack-check.html');

/* The HTML script ends with initUi(); which touches the DOM. Replace that
 * single call with an export of the names the CLI drives. Everything else in
 * the script is browser-independent at definition time. */
const CORE_EXPORT_SOURCE = `
globalThis.__packCheckCore = Object.freeze({
    state,
    LIMITS,
    ZipArchive,
    ZipReadError,
    crc32,
    parseStrictJson,
    parseUserScript,
    validateManifestNode,
    analyzeZip,
    analyzeUserScript,
    checkRuntimeReadiness,
    addCheck,
    addDiagnostics,
    resetCheckState,
    hasBadChecks,
    checkOverflowCounts,
    decodeUtf8Strict,
    stripLeadingBom
});
`;

class UsageError extends Error {}

/* The page's decodeUtf8Strict receives both host Buffers (ZIP extraction) and
 * core-realm Uint8Arrays (single-file input). Normalize through a host Buffer
 * before handing bytes to the host TextDecoder so the decode never depends on
 * cross-realm BufferSource behaviour. */
function HostTextDecoder(label, options) {
    this.decoder = new TextDecoder(label, options);
}
HostTextDecoder.prototype.decode = function (input, options) {
    if (input == null) return this.decoder.decode();
    return this.decoder.decode(asNodeBuffer(input), options);
};

main()
    .then(code => { process.exitCode = code; })
    .catch(error => {
        process.stderr.write((error && error.message ? error.message : String(error)) + '\n');
        process.exitCode = 2;
    });

async function main() {
    let options;
    try {
        options = parseArgs(process.argv.slice(2));
    } catch (error) {
        if (error instanceof UsageError) {
            process.stderr.write(error.message + '\n\n');
            printUsage(process.stderr);
            return 2;
        }
        throw error;
    }
    if (options.help) {
        printUsage(process.stdout);
        return 0;
    }
    if (!options.paths.length) {
        printUsage(process.stderr);
        return 2;
    }

    const reference = await loadReference();
    const reports = [];
    for (const inputPath of options.paths) {
        reports.push(await analyzePackage(inputPath, reference, options));
    }

    const passed = reports.filter(report => report.ok).length;
    const failed = reports.length - passed;
    const summary = {
        total: reports.length,
        passed,
        failed,
        exitCode: failed > 0 ? 1 : 0
    };

    if (options.json) {
        const payload = {
            tool: 'tools/pack-check.mjs',
            reference: 'tools/pack-check.html',
            note: TOOL_NOTE,
            generatedAt: new Date().toISOString(),
            node: process.version,
            selfTestMode: options.noSelfTest ? 'skipped' : 'declared',
            packages: reports,
            summary
        };
        process.stdout.write(JSON.stringify(payload, null, 2) + '\n');
    } else {
        printHumanReports(reports, summary, options);
    }
    return summary.exitCode;
}

/* ------------------------------------------------------------------ */
/* Arguments                                                          */
/* ------------------------------------------------------------------ */

function parseArgs(argv) {
    const options = {
        paths: [],
        json: false,
        noSelfTest: false,
        verbose: false,
        help: false
    };
    let endOfOptions = false;
    for (const arg of argv) {
        if (!endOfOptions && arg === '--') {
            endOfOptions = true;
            continue;
        }
        if (!endOfOptions && arg === '--json') {
            options.json = true;
        } else if (!endOfOptions && arg === '--no-self-test') {
            options.noSelfTest = true;
        } else if (!endOfOptions && arg === '--verbose') {
            options.verbose = true;
        } else if (!endOfOptions && (arg === '--help' || arg === '-h')) {
            options.help = true;
        } else if (!endOfOptions && arg.startsWith('-')) {
            throw new UsageError('未知选项：' + arg);
        } else {
            options.paths.push(arg);
        }
    }
    return options;
}

function printUsage(stream) {
    stream.write(
        '用法：\n' +
        '  node tools/pack-check.mjs [选项] <包路径> [<包路径> ...]\n\n' +
        '选项：\n' +
        '  --json          输出单个机器可读 JSON 对象（stdout 只含 JSON）\n' +
        '  --no-self-test  只做静态检查，不运行声明的自检\n' +
        '  --verbose       人类可读输出中列出全部检查与更多日志\n' +
        '  -h, --help      显示本帮助\n\n' +
        '退出码：\n' +
        '  0  静态检查无错误，且声明的 JS 自检通过；DEX/native/http 等\n' +
        '     离线不可验证项标为「未验证」，不计为失败\n' +
        '  1  静态检查有错误、自检失败/超时/跳过，或文件读取失败\n' +
        '  2  用法错误，或 tools/pack-check.html 无法加载\n\n' +
        '说明：\n' +
        '  - 本工具复用 tools/pack-check.html 的静态检查与 manifest 校验逻辑，\n' +
        '    并在 node:vm 中按 PackJsProtocol / ContextPrimitives /\n' +
        '    JsPackRuntimeProvider 的契约运行 JS 自检。\n' +
        '  - 不发起网络请求。http 未声明 HTTP/network 时按运行时契约确定性\n' +
        '    失败 PERMISSION_DENIED；已声明时标为「未验证」，不伪造响应。\n' +
        '  - 检查列表最多保留 2000 条（错误/警告优先）；完整计数与退出码\n' +
        '    使用全部检查结果，列表截断不会把错误报成通过。\n' +
        '  - 编写时参考检查；导入时以 App 校验为准。\n'
    );
}

/* ------------------------------------------------------------------ */
/* Reference implementation loading                                   */
/* ------------------------------------------------------------------ */

async function loadReference() {
    const html = await readFile(HTML_PATH, 'utf8');
    const mainSource = findScript(html, (attrs, body) =>
        !/type\s*=\s*["']text\/plain/i.test(attrs) &&
        body.includes('class ManifestValidator')
    );
    if (mainSource == null) throw new Error('无法从 tools/pack-check.html 提取主校验脚本');

    const call = mainSource.lastIndexOf('initUi();');
    if (call < 0) throw new Error('tools/pack-check.html 布局变化：未找到 initUi() 调用');
    const coreSource = mainSource.slice(0, call) + '\n' + CORE_EXPORT_SOURCE + '\n';

    const workerSource = findScript(html, (attrs, body) =>
        attrs.includes('sandbox-worker-source') || body.includes('Pack JS sandbox worker')
    );
    if (workerSource == null) throw new Error('无法从 tools/pack-check.html 提取 Worker 沙箱源码');

    return {
        coreScript: new vm.Script(coreSource, { filename: HTML_PATH + '#main-script' }),
        workerSource
    };
}

function findScript(html, predicate) {
    const pattern = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi;
    let match;
    while ((match = pattern.exec(html)) !== null) {
        const attrs = match[1] || '';
        const body = match[2] || '';
        if (predicate(attrs, body)) return body;
    }
    return null;
}

/* ------------------------------------------------------------------ */
/* Core context (trusted HTML code)                                   */
/* ------------------------------------------------------------------ */

function createCore(reference) {
    const sandbox = {
        console,
        TextEncoder,
        TextDecoder: HostTextDecoder,
        performance: { now: () => Date.now() },
        crypto: webcrypto
    };
    const context = vm.createContext(sandbox, {
        name: 'pack-check-core',
        codeGeneration: { strings: true, wasm: false }
    });
    reference.coreScript.runInContext(context);
    const core = context.__packCheckCore;
    if (!core) throw new Error('核心脚本未导出 __packCheckCore');

    installNodeZipExtract(core);
    installNodeSha256(context);
    return { context, core };
}

function installNodeSha256(context) {
    /* The page calls crypto.subtle.digest. Node exposes the same digest via
     * node:crypto; keep the async signature used by the page. */
    const hostSha256 = async function (bytes) {
        return sha256HexOf(bytes);
    };
    try {
        context.sha256Hex = hostSha256;
    } catch (error) {
        /* The original implementation remains available via webcrypto. */
    }
}

function installNodeZipExtract(core) {
    const ZipReadError = core.ZipReadError;
    /* Same contract as ZipArchive.extract in tools/pack-check.html: declared
     * size is the streaming limit, output must match the declared size and
     * CRC32. Only the deflate transport differs (node:zlib inflateRawSync). */
    core.ZipArchive.prototype.extract = async function (entry, maxBytes) {
        if (!entry || entry.directory) {
            throw new ZipReadError('MANIFEST_INVALID', '不能解压目录条目', entry ? entry.name : 'archive');
        }
        if (this.extractCache.has(entry.index)) return this.extractCache.get(entry.index);
        const limit = maxBytes == null
            ? entry.uncompressedSize
            : Math.min(entry.uncompressedSize, maxBytes);
        const length = this.bytes.length;
        const local = entry.localOffset;
        if (local + 30 > length) throw new ZipReadError('MANIFEST_INVALID', '本地文件头越界', entry.relative);
        const nameLength = this.view.getUint16(local + 26, true);
        const extraLength = this.view.getUint16(local + 28, true);
        const dataStart = local + 30 + nameLength + extraLength;
        const dataEnd = dataStart + entry.compressedSize;
        if (dataEnd > length) throw new ZipReadError('MANIFEST_INVALID', '压缩数据越界', entry.relative);
        const compressed = this.bytes.subarray(dataStart, dataEnd);
        const limitError = () => new ZipReadError(
            'IMPORT_LIMIT_EXCEEDED',
            "条目 '" + entry.relative + "' 解压后超过上限 " + limit + ' 字节',
            entry.relative
        );

        let output;
        if (entry.method === 0) {
            try {
                output = Buffer.from(asNodeBuffer(compressed));
            } catch (error) {
                throw new ZipReadError(
                    'MANIFEST_INVALID',
                    "条目 '" + entry.relative + "' 解压失败：" + (error && error.message ? error.message : String(error)),
                    entry.relative
                );
            }
            if (output.length > limit) throw limitError();
        } else {
            try {
                output = inflateRawSync(asNodeBuffer(compressed), {
                    maxOutputLength: Math.max(1, limit)
                });
            } catch (error) {
                if (isTooLargeError(error)) throw limitError();
                throw new ZipReadError(
                    'MANIFEST_INVALID',
                    "条目 '" + entry.relative + "' 解压失败：" + (error && error.message ? error.message : String(error)),
                    entry.relative
                );
            }
            if (output.length > limit) throw limitError();
        }
        if (output.length !== entry.uncompressedSize) {
            throw new ZipReadError(
                'MANIFEST_INVALID',
                "条目 '" + entry.relative + "' 解压后 " + output.length + ' 字节，声明为 ' + entry.uncompressedSize,
                entry.relative
            );
        }
        const actualCrc = core.crc32(output);
        if (actualCrc !== entry.crc) {
            throw new ZipReadError('MANIFEST_INVALID', "条目 '" + entry.relative + "' CRC 不匹配", entry.relative);
        }
        this.extractCache.set(entry.index, output);
        return output;
    };
}

/* ------------------------------------------------------------------ */
/* Per-package analysis                                               */
/* ------------------------------------------------------------------ */

async function analyzePackage(inputPath, reference, options) {
    const report = {
        path: inputPath,
        absolutePath: null,
        name: path.basename(inputPath),
        size: 0,
        format: null,
        sha256: null,
        manifest: null,
        checks: [],
        checksTruncated: false,
        counts: { ok: 0, warn: 0, bad: 0, info: 0 },
        selfTests: [],
        logs: [],
        kv: [],
        kvTruncated: false,
        boundaries: {},
        error: null,
        ok: false,
        exitCode: 1
    };

    let bytes;
    try {
        report.absolutePath = path.resolve(process.cwd(), inputPath);
        bytes = await readFile(report.absolutePath);
    } catch (error) {
        report.error = '无法读取文件：' + (error && error.message ? error.message : String(error));
        return report;
    }

    /* fs.readFile may return a slice of a shared Buffer pool. Copy to an
     * exactly-sized Uint8Array before handing it to the ZIP reader. */
    const data = new Uint8Array(bytes);
    report.size = data.length;

    let core;
    let coreContext;
    try {
        const created = createCore(reference);
        core = created.core;
        coreContext = created.context;
    } catch (error) {
        report.error = '无法初始化校验核心：' + (error && error.message ? error.message : String(error));
        return report;
    }

    const state = core.state;
    state.token = 1;
    state.file = null;
    state.fileName = report.name;
    state.fileSize = data.length;
    state.bytes = data;
    state.format = null;
    state.zip = null;
    state.fileSha = null;
    state.manifestResult = null;
    state.manifest = null;
    state.sources = {};
    state.jsComponents = [];
    core.resetCheckState();
    state.selfTestResults = new Map();
    state.manualResults = [];
    state.logs = [];
    state.kvSnapshot = [];
    state.zipEntries = [];
    state.entryHashes = new Map();
    state.running = false;

    let earlyStop = false;
    if (data.length === 0) {
        core.addCheck(
            'bad',
            'MANIFEST_INVALID',
            'import',
            '文件为空',
            'App 导入会以「import is empty」拒绝。',
            '文件与格式'
        );
        earlyStop = true;
    } else if (data.length > core.LIMITS.maxPackBytes) {
        core.addCheck(
            'bad',
            'IMPORT_LIMIT_EXCEEDED',
            'import',
            '文件超过 64 MiB 上限',
            fmtBytes(data.length) + ' > ' + fmtBytes(core.LIMITS.maxPackBytes),
            '文件与格式'
        );
        earlyStop = true;
    }

    if (!earlyStop) {
        state.fileSha = sha256HexOf(data);
        const magicZip = data.length >= 2 && data[0] === 0x50 && data[1] === 0x4b;
        state.format = magicZip ? 'zip' : 'userscript';
        /* ZIP parsing runs core-realm constructors over core-realm bytes; a
         * userscript is decoded by the host TextDecoder over host bytes. */
        if (magicZip) {
            const contextBytes = vm.runInContext('new Uint8Array(' + data.length + ')', coreContext);
            contextBytes.set(data);
            state.bytes = contextBytes;
        } else {
            state.bytes = data;
        }
        core.addCheck(
            'ok',
            'FORMAT',
            'import',
            '格式识别：' + (magicZip ? 'ZIP（前两字节 PK）' : '单文件 JS（非 PK 魔数）'),
            '与 PackImporter.detectFormat 一致：按文件头判断，不看扩展名。',
            '文件与格式'
        );
        const lowerName = report.name.toLowerCase();
        if (magicZip && !lowerName.endsWith('.zip')) {
            core.addCheck(
                'info',
                'FORMAT_NAME',
                'import',
                '文件扩展名不是 .zip',
                '宿主按魔数识别，扩展名不参与判定；导入时仍会按 ZIP 处理。',
                '文件与格式'
            );
        }
        if (!magicZip && lowerName.endsWith('.zip')) {
            core.addCheck(
                'info',
                'FORMAT_NAME',
                'import',
                '扩展名为 .zip 但内容不是 ZIP',
                '宿主会按单文件 JS 解析；请确认文件没有损坏。',
                '文件与格式'
            );
        }
        core.addCheck('ok', 'SHA256', 'import', '整文件 SHA-256 已计算', state.fileSha, '文件与格式');

        try {
            if (magicZip) {
                await core.analyzeZip(state.token);
            } else {
                await core.analyzeUserScript(state.token);
            }
            if (state.format === 'zip' && state.zip) {
                state.zipEntries = state.zip.entries;
            }
            core.checkRuntimeReadiness();
        } catch (error) {
            core.addCheck(
                'bad',
                error && error.code ? error.code : 'INTERNAL',
                error && error.path ? error.path : 'import',
                '分析中断：' + (error && error.message ? error.message : String(error)),
                '',
                '文件与格式'
            );
        }
    }

    if (state.manifest && state.manifest.selfTests.length && !options.noSelfTest) {
        const run = runSelfTests(reference, state);
        report.selfTests = run.selfTests;
        report.logs = run.logs;
        report.kv = run.kv;
        report.kvTruncated = run.kvTruncated;
    }

    report.checks = state.checks.map(check => ({
        severity: check.severity,
        code: check.code,
        path: check.path,
        title: check.title,
        detail: check.detail,
        category: check.category
    }));
    report.checksTruncated = !!state.checksTruncated;
    /* The list above is capped for display/JSON size; verdict inputs are the
     * complete counters that addCheck() maintains for every severity,
     * including diagnostics that never fit in the list. */
    report.counts = { ...state.checkCounts };
    report.format = state.format;
    report.sha256 = state.fileSha;
    report.manifest = toJsonManifest(state.manifest);
    report.boundaries = buildBoundaries(state);

    const failedTests = report.selfTests.filter(test =>
        test.status === 'fail' || test.status === 'timeout' ||
        test.status === 'error' || test.status === 'skip'
    );
    report.ok = !report.error &&
        !core.hasBadChecks() &&
        failedTests.length === 0 &&
        !!state.manifest;
    report.exitCode = report.ok ? 0 : 1;
    return report;
}

/* ------------------------------------------------------------------ */
/* JS self-test runner                                                */
/* ------------------------------------------------------------------ */

function runSelfTests(reference, state) {
    const manifest = state.manifest;
    const tests = manifest.selfTests;
    const results = [];
    let sandbox = null;
    let deadReason = null;

    const needsWorker = tests.some(test => {
        const command = manifest.commands.find(item => item.name === test.command);
        const component = command
            ? manifest.components.find(item => item.id === command.component)
            : null;
        return !!component && component.type === 'js' && !!state.sources[component.id];
    });

    if (needsWorker) {
        try {
            sandbox = createSandbox(reference.workerSource, packPayload(manifest), state.sources);
        } catch (error) {
            deadReason = '沙箱初始化失败：' + (error && error.message ? error.message : String(error));
        }
    }

    for (const test of tests) {
        const base = { name: test.name, command: test.command };
        if (deadReason) {
            results.push(skipResult(base, deadReason));
            continue;
        }
        const command = manifest.commands.find(item => item.name === test.command);
        const component = command
            ? manifest.components.find(item => item.id === command.component)
            : null;
        if (!command || !component) {
            results.push({
                ...base,
                status: 'error',
                code: 'COMMAND_NOT_FOUND',
                message: '命令或组件未声明',
                elapsedMs: null
            });
            continue;
        }
        if (component.type !== 'js') {
            results.push({
                ...base,
                status: 'unverified',
                code: 'UNVERIFIED_RUNTIME',
                message: '该自检绑定 ' + component.type + ' 组件；本工具不执行 DEX/native，未验证。',
                elapsedMs: null
            });
            continue;
        }
        if (!state.sources[component.id]) {
            results.push({
                ...base,
                status: 'fail',
                code: 'COMPONENT_MISSING',
                message: 'JS 组件 ' + component.id + ' 的源码未成功载入。',
                elapsedMs: null
            });
            continue;
        }
        if (!sandbox || sandbox.dead) {
            results.push(skipResult(base, '沙箱不可用；请重新运行。'));
            continue;
        }

        const timeoutMs = selfTestTimeout(test);
        const jobId = ++sandbox.jobSeq;
        let messages;
        try {
            messages = feedSandbox(sandbox, {
                type: 'run',
                jobId,
                kind: 'selfTest',
                name: test.name,
                command: test.command,
                argJson: '',
                timeoutMs
            }, timeoutMs + 300);
        } catch (error) {
            if (isVmTimeout(error)) {
                sandbox.dead = true;
                /* Best-effort draining of logs posted before the hard stop. */
                try {
                    processSandboxMessages(sandbox, drainSandbox(sandbox, 1000), jobId);
                } catch (ignored) { /* the context may no longer be usable */ }
                results.push({
                    ...base,
                    status: 'timeout',
                    code: 'TIMEOUT',
                    message: '执行超过 ' + timeoutMs + ' ms，沙箱已终止。App 使用协作式超时；本工具用 vm 硬终止。',
                    elapsedMs: timeoutMs
                });
                deadReason = '沙箱已在超时后终止；后续自检未运行。';
                continue;
            }
            sandbox.dead = true;
            results.push({
                ...base,
                status: 'fail',
                code: 'SANDBOX_FAILED',
                message: '沙箱执行失败：' + (error && error.message ? error.message : String(error)),
                elapsedMs: null
            });
            deadReason = '沙箱执行失败；后续自检未运行。';
            continue;
        }

        const processed = processSandboxMessages(sandbox, messages, jobId);
        if (!processed.result) {
            sandbox.dead = true;
            results.push({
                ...base,
                status: 'fail',
                code: 'INTERNAL',
                message: processed.fatal || '沙箱未返回结果',
                elapsedMs: null
            });
            deadReason = '沙箱未返回结果；后续自检未运行。';
            continue;
        }
        const result = normalizeSelfTestResult(processed.result, base);
        results.push(result);
        if (result.status === 'timeout') {
            sandbox.dead = true;
            deadReason = 'Worker 已在超时后终止；后续自检未运行。';
        }
    }

    if (sandbox && !sandbox.dead) {
        try {
            const messages = feedSandbox(sandbox, { type: 'snapshot' }, 1500);
            processSandboxMessages(sandbox, messages, null);
        } catch (ignored) {
            /* KV display is optional; never turn it into a test failure. */
        }
    }

    return {
        selfTests: results,
        logs: sandbox ? sandbox.logs : [],
        kv: sandbox ? sandbox.kv : [],
        kvTruncated: sandbox ? sandbox.kvTruncated : false
    };
}

function selfTestTimeout(test) {
    const requested = test.timeoutMs == null ? DEFAULT_SELF_TEST_TIMEOUT_MS : Number(test.timeoutMs);
    const finite = Number.isFinite(requested) ? Math.floor(requested) : DEFAULT_SELF_TEST_TIMEOUT_MS;
    return Math.max(1, Math.min(finite, HARD_SELF_TEST_TIMEOUT_MS));
}

function skipResult(base, message) {
    return {
        ...base,
        status: 'skip',
        code: 'SKIPPED',
        message: message,
        elapsedMs: null
    };
}

function normalizeSelfTestResult(raw, base) {
    if (!raw || typeof raw !== 'object') {
        return {
            ...base,
            status: 'fail',
            code: 'INTERNAL',
            message: '沙箱返回了无效结果',
            elapsedMs: null
        };
    }
    let status = raw.status;
    if (status !== 'pass' && status !== 'unverified' && status !== 'fail' && status !== 'timeout') {
        status = 'fail';
    }
    const result = {
        ...base,
        status,
        code: raw.code == null ? null : String(raw.code),
        message: raw.message == null ? null : String(raw.message),
        elapsedMs: Number.isFinite(raw.elapsedMs) ? raw.elapsedMs : null
    };
    if (typeof raw.dataJson === 'string') {
        result.dataJson = raw.dataJson;
        try {
            result.data = JSON.parse(raw.dataJson);
        } catch (error) {
            result.data = null;
        }
    }
    return result;
}

function packPayload(manifest) {
    return {
        id: manifest.id,
        capabilities: Array.from(manifest.capabilities || []),
        network: manifest.network,
        components: Array.from(manifest.components || [], component => ({
            id: component.id,
            type: component.type
        })),
        commands: Array.from(manifest.commands || [], command => ({
            name: command.name,
            component: command.component
        })),
        selfTests: Array.from(manifest.selfTests || [], test => ({
            name: test.name,
            command: test.command,
            timeoutMs: test.timeoutMs
        }))
    };
}

/* ------------------------------------------------------------------ */
/* node:vm sandbox                                                    */
/* ------------------------------------------------------------------ */

function createSandbox(workerSource, pack, sources) {
    const token = randomUUID();
    const context = vm.createContext({}, {
        name: 'pack-check-sandbox',
        codeGeneration: { strings: true, wasm: false },
        /* Run package-scheduled microtasks inside the evaluator so the vm
         * timeout also bounds them. */
        microtaskMode: 'afterEvaluate'
    });
    vm.runInContext(buildSandboxBootstrap(workerSource), context, {
        filename: HTML_PATH + '#sandbox-worker',
        timeout: 5000
    });
    const bridge = context.__packCheckBridge;
    if (!bridge || typeof bridge.feed !== 'function' || typeof bridge.drain !== 'function') {
        throw new Error('沙箱桥未初始化');
    }
    const session = {
        context,
        bridge,
        token,
        dead: false,
        logs: [],
        logChars: 0,
        kv: [],
        kvTruncated: false,
        jobSeq: 0,
        fatal: null
    };
    /* The worker posts {type:'ready'} during evaluation. Drain it before init. */
    try {
        drainSandbox(session, 1000);
    } catch (ignored) { /* ready is not required for the synchronous path */ }
    const messages = feedSandbox(session, {
        type: 'init',
        token,
        pack,
        sources
    }, 5000);
    for (const message of messages) {
        if (message && message.type === 'fatal' && message.token === token) {
            session.fatal = message.message;
        }
    }
    return session;
}

function buildSandboxBootstrap(workerSource) {
    /* The HTML worker expects `self` to be the global object so that its
     * SAFE_GLOBALS capture sees Object/Array/JSON/... . A plain fake self would
     * leave package code without any built-ins, so self is the vm global here.
     * The message channel is captured with wrappers that do not depend on
     * mutable Array/JSON methods, and no host object or host function is
     * exposed to package code. */
    return [
        "'use strict';",
        "for (const __name of ['SharedArrayBuffer', 'Atomics', 'WebAssembly']) {",
        "    try { delete globalThis[__name]; } catch (e) { /* non-configurable */ }",
        "    try { if (__name in globalThis) globalThis[__name] = undefined; } catch (e) { /* read-only */ }",
        "}",
        "const __out = [];",
        "const __push = Array.prototype.push;",
        "const __splice = Array.prototype.splice;",
        "const __jsonParse = JSON.parse;",
        "const __jsonStringify = JSON.stringify;",
        "const __now = Date.now;",
        "globalThis.postMessage = function (message) { __push.call(__out, message); };",
        "globalThis.self = globalThis;",
        "const self = globalThis;",
        "Object.defineProperty(globalThis, 'performance', {",
        "    value: Object.freeze({ now: function () { return __now(); } }),",
        "    writable: false, enumerable: false, configurable: false",
        "});",
        "function TextEncoder() {}",
        "TextEncoder.prototype.encode = function (input) {",
        "    const text = String(input == null ? '' : input);",
        "    const bytes = [];",
        "    for (let i = 0; i < text.length; i++) {",
        "        let code = text.charCodeAt(i);",
        "        if (code >= 0xD800 && code <= 0xDBFF && i + 1 < text.length) {",
        "            const next = text.charCodeAt(i + 1);",
        "            if (next >= 0xDC00 && next <= 0xDFFF) {",
        "                code = 0x10000 + ((code - 0xD800) << 10) + (next - 0xDC00);",
        "                i++;",
        "            } else {",
        "                code = 0xFFFD;",
        "            }",
        "        } else if (code >= 0xD800 && code <= 0xDFFF) {",
        "            code = 0xFFFD;",
        "        }",
        "        if (code < 0x80) {",
        "            __push.call(bytes, code);",
        "        } else if (code < 0x800) {",
        "            __push.call(bytes, 0xC0 | (code >> 6), 0x80 | (code & 63));",
        "        } else if (code < 0x10000) {",
        "            __push.call(bytes, 0xE0 | (code >> 12), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));",
        "        } else {",
        "            __push.call(bytes, 0xF0 | (code >> 18), 0x80 | ((code >> 12) & 63),",
        "                0x80 | ((code >> 6) & 63), 0x80 | (code & 63));",
        "        }",
        "    }",
        "    return new Uint8Array(bytes);",
        "};",
        "Object.freeze(TextEncoder.prototype);",
        "globalThis.TextEncoder = TextEncoder;",
        workerSource,
        "const __dispatch = self.onmessage;",
        "Object.defineProperty(globalThis, '__packCheckBridge', {",
        "    value: Object.freeze({",
        "        feed: function (json) { __dispatch({ data: __jsonParse(json) }); },",
        "        drain: function () { return __jsonStringify(__splice.call(__out, 0, __out.length)); }",
        "    }),",
        "    writable: false, enumerable: false, configurable: false",
        "});"
    ].join('\n');
}

function feedSandbox(session, message, timeoutMs) {
    const json = JSON.stringify(message);
    const literal = JSON.stringify(json)
        .replace(/\u2028/g, '\\u2028')
        .replace(/\u2029/g, '\\u2029');
    const code = '__packCheckBridge.feed(' + literal + '); __packCheckBridge.drain()';
    const script = new vm.Script(code, { filename: HTML_PATH + '#sandbox-run' });
    const output = script.runInContext(session.context, {
        timeout: Math.max(1, Math.floor(timeoutMs))
    });
    if (typeof output !== 'string') throw new Error('沙箱返回了非字符串结果');
    return JSON.parse(output);
}

function drainSandbox(session, timeoutMs) {
    const script = new vm.Script('__packCheckBridge.drain()', {
        filename: HTML_PATH + '#sandbox-drain'
    });
    const output = script.runInContext(session.context, {
        timeout: Math.max(1, Math.floor(timeoutMs))
    });
    if (typeof output !== 'string') return [];
    return JSON.parse(output);
}

function processSandboxMessages(session, messages, jobId) {
    let result = null;
    let fatal = null;
    for (const message of messages) {
        if (!message || typeof message !== 'object') continue;
        if (message.token !== session.token) continue;
        if (message.type === 'log') {
            appendSandboxLog(session, message);
        } else if (message.type === 'result' && jobId != null && message.jobId === jobId) {
            result = message.result;
        } else if (message.type === 'fatal') {
            fatal = message.message;
            session.fatal = message.message;
        } else if (message.type === 'snapshot') {
            session.kv = Array.isArray(message.kv) ? message.kv : [];
            session.kvTruncated = !!message.truncated;
        }
    }
    return { result, fatal };
}

function appendSandboxLog(session, message) {
    /* Same clipping/cap behaviour as the page's appendLog. */
    const text = String(message.message == null ? '' : message.message);
    const clipped = text.length > MAX_LOG_MESSAGE_CHARS
        ? text.slice(0, MAX_LOG_MESSAGE_CHARS) + '…（日志已截断）'
        : text;
    session.logs.push({
        level: String(message.level || 'INFO'),
        message: clipped
    });
    session.logChars += clipped.length;
    while (session.logChars > MAX_LOG_TOTAL_CHARS && session.logs.length > 1) {
        session.logChars -= session.logs.shift().message.length;
    }
}

function isVmTimeout(error) {
    if (!error) return false;
    return error.code === 'ERR_SCRIPT_EXECUTION_TIMEOUT' ||
        /Script execution timed out/i.test(String(error.message || ''));
}

function isTooLargeError(error) {
    if (!error) return false;
    return error.code === 'ERR_BUFFER_TOO_LARGE' ||
        /maxOutputLength|larger than|too large/i.test(String(error.message || ''));
}

function asNodeBuffer(view) {
    if (Buffer.isBuffer(view)) return view;
    if (ArrayBuffer.isView(view)) {
        try {
            return Buffer.from(view.buffer, view.byteOffset, view.byteLength);
        } catch (error) {
            /* Fall back to a copying conversion below. */
        }
    }
    return Buffer.from(view);
}

function sha256HexOf(bytes) {
    return createHash('sha256').update(asNodeBuffer(bytes)).digest('hex');
}

/* ------------------------------------------------------------------ */
/* Report shaping                                                     */
/* ------------------------------------------------------------------ */

function countChecks(checks) {
    const counts = { ok: 0, warn: 0, bad: 0, info: 0 };
    for (const check of checks) {
        counts[check.severity] = (counts[check.severity] || 0) + 1;
    }
    return counts;
}

/** Diagnostics present in the complete counts but absent from the capped list. */
function overflowCounts(report) {
    const shown = countChecks(report.checks);
    const overflow = { ok: 0, warn: 0, bad: 0, info: 0 };
    for (const severity of Object.keys(overflow)) {
        overflow[severity] = Math.max(0, (report.counts[severity] || 0) - shown[severity]);
    }
    return overflow;
}

function toJsonManifest(manifest) {
    if (!manifest) return null;
    return {
        schemaVersion: manifest.schemaVersion,
        id: manifest.id,
        name: manifest.name,
        version: manifest.version,
        versionCode: manifest.versionCodeText != null
            ? manifest.versionCodeText
            : (manifest.versionCode == null ? null : String(manifest.versionCode)),
        packLib: manifest.packLib,
        description: manifest.description,
        author: manifest.author,
        capabilities: Array.from(manifest.capabilities || []),
        network: manifest.network ? {
            mode: manifest.network.mode,
            patterns: Array.from(manifest.network.patterns || []),
            reason: manifest.network.reason || '',
            tlsPolicy: manifest.network.tlsPolicy == null ? null : manifest.network.tlsPolicy
        } : null,
        components: Array.from(manifest.components || [], component => {
            const out = { id: component.id, type: component.type };
            if (component.entry != null) out.entry = component.entry;
            if (component.path != null) out.path = component.path;
            if (component.className != null) out.class = component.className;
            if (component.abi != null) out.abi = component.abi;
            if (component.mode != null) out.mode = component.mode;
            if (component.abiVersion != null) out.abiVersion = component.abiVersion;
            return out;
        }),
        commands: Array.from(manifest.commands || [], command => ({
            name: command.name,
            component: command.component,
            description: command.description,
            source: !!command.source
        })),
        mcpTools: Array.from(manifest.mcpTools || [], tool => ({
            name: tool.name,
            command: tool.command,
            description: tool.description,
            write: !!tool.write
        })),
        apiRoutes: Array.from(manifest.apiRoutes || [], route => ({
            name: route.name,
            method: route.method,
            command: route.command,
            write: !!route.write
        })),
        selfTests: Array.from(manifest.selfTests || [], test => ({
            name: test.name,
            command: test.command,
            timeoutMs: test.timeoutMs
        })),
        ttsEngines: Array.from(manifest.ttsEngines || [], engine => ({
            name: engine.name,
            command: engine.command,
            description: engine.description
        })),
        hooks: Array.from(manifest.hooks || [], hook => ({
            name: hook.name,
            command: hook.command,
            description: hook.description
        })),
        ui: manifest.ui ? {
            buttons: Array.from(manifest.ui.buttons || [], button => ({
                id: button.id,
                title: button.title,
                command: button.command
            })),
            icons: Array.from(manifest.ui.icons || [], icon => ({
                id: icon.id,
                path: icon.path
            })),
            bars: Array.from(manifest.ui.bars || [], bar => ({
                id: bar.id,
                title: bar.title,
                command: bar.command
            })),
            pages: Array.from(manifest.ui.pages || [], page => ({
                id: page.id,
                title: page.title,
                command: page.command == null ? null : page.command,
                path: page.pagePath == null ? null : page.pagePath
            }))
        } : null
    };
}

function buildBoundaries(state) {
    const manifest = state.manifest;
    const components = manifest ? Array.from(manifest.components || []) : [];
    const hasJs = components.some(component => component.type === 'js');
    const hasDex = components.some(component => component.type === 'dex');
    const hasNative = components.some(component => component.type === 'native');
    return {
        js: hasJs ? 'node:vm' : 'none',
        jsNote: hasJs
            ? 'JS 在 node:vm 沙箱中真实运行；node:vm 不是 Rhino 安全边界。'
            : '没有 JS 组件。',
        http: 'not-requested',
        httpNote: '本工具不联网。未声明 HTTP/network 时按运行时契约确定性失败 PERMISSION_DENIED；已声明时 http 调用标为未验证，不伪造响应。',
        dexNative: (hasDex || hasNative) ? 'static-only' : 'none',
        dexNativeNote: (hasDex || hasNative)
            ? 'DEX/native 只做静态文件头检查；不装载、不执行，自检标为未验证。'
            : '没有 DEX/native 组件。',
        zipData: 'verified-all-entries',
        zipDataNote: 'ZIP 全部普通条目（含未被 manifest 引用的资源）都用 node:zlib 真实解压，' +
            '按声明大小流式限额并校验实际输出长度与 CRC32；与 App 的全量解包一致。',
        sourceHashNote: '整文件 SHA-256 针对原始字节；App revision 哈希口径不同。'
    };
}

/* ------------------------------------------------------------------ */
/* Human-readable output                                              */
/* ------------------------------------------------------------------ */

function printHumanReports(reports, summary, options) {
    const lines = [];
    lines.push('扩展包校验工具（参考检查；导入时以 App 校验为准）');
    lines.push('参考实现：tools/pack-check.html · 运行时：node ' + process.version);
    if (options.noSelfTest) lines.push('模式：仅静态检查（--no-self-test）');
    lines.push('');

    for (const report of reports) {
        lines.push('包：' + report.path);
        lines.push('  格式：' + formatLabel(report.format) + ' · ' + fmtBytes(report.size) +
            ' · SHA-256 ' + (report.sha256 || '—'));
        if (report.error) lines.push('  错误：' + report.error);

        if (report.manifest) {
            const manifest = report.manifest;
            lines.push('  清单：' + manifest.id + ' @ ' + manifest.version + ' · ' + manifest.name +
                ' · ' + manifest.commands.length + ' 命令 / ' + manifest.selfTests.length + ' 自检');
            lines.push('  能力：' + (manifest.capabilities.length ? manifest.capabilities.join(', ') : '（无）') +
                ' · 网络：' + networkLabel(manifest.network));
        } else {
            lines.push('  清单：未通过校验');
        }

        const counts = report.counts;
        lines.push('  静态检查：' + counts.ok + ' 通过 / ' + counts.warn + ' 警告 / ' +
            counts.bad + ' 错误 / ' + counts.info + ' 说明');
        const problems = report.checks.filter(check =>
            check.severity === 'bad' || check.severity === 'warn'
        );
        const limit = options.verbose ? problems.length : 30;
        for (const check of problems.slice(0, limit)) {
            lines.push('    [' + severityLabel(check.severity) + '] ' + check.code +
                (check.path ? ' ' + check.path : '') + ' — ' + check.title +
                (check.detail ? '：' + check.detail : ''));
        }
        if (problems.length > limit) {
            lines.push('    …还有 ' + (problems.length - limit) + ' 条警告/错误；使用 --verbose 查看全部。');
        }
        if (report.checksTruncated) {
            const overflow = overflowCounts(report);
            const hidden = [];
            if (overflow.bad) hidden.push(overflow.bad + ' 条错误');
            if (overflow.warn) hidden.push(overflow.warn + ' 条警告');
            if (overflow.ok) hidden.push(overflow.ok + ' 条通过');
            if (overflow.info) hidden.push(overflow.info + ' 条说明');
            lines.push('    检查列表超过 2000 条，只保留前 2000 条（错误/警告优先）；' +
                (hidden.length ? '另有 ' + hidden.join('、') + '未显示；' : '') +
                '上方计数与判定使用完整统计。');
        }

        if (!report.selfTests.length) {
            lines.push('  自检：未声明或未运行');
        } else {
            lines.push('  自检（' + report.selfTests.length + '）：');
            for (const test of report.selfTests) {
                const detail = test.message
                    ? test.message
                    : (test.dataJson ? clip(test.dataJson, 240) : '');
                lines.push('    [' + statusLabel(test.status) + '] ' + test.name +
                    ' · ' + test.command +
                    (test.elapsedMs != null ? ' · ' + test.elapsedMs + ' ms' : '') +
                    (detail ? ' · ' + detail : ''));
            }
        }

        if (report.logs.length) {
            const showLogs = options.verbose || report.selfTests.some(test =>
                test.status === 'fail' || test.status === 'timeout'
            );
            if (showLogs) {
                lines.push('  日志（' + report.logs.length + ' 条，节选）：');
                for (const log of report.logs.slice(-10)) {
                    lines.push('    [' + log.level + '] ' + clip(log.message, 500));
                }
            } else {
                lines.push('  日志：' + report.logs.length + ' 条（--verbose 查看）');
            }
        }
        if (report.kv.length) {
            lines.push('  KV：' + report.kv.length + ' 项' + (report.kvTruncated ? '（快照已截断）' : ''));
        }
        lines.push('  边界：' + boundarySummary(report));
        const unverifiedCount = report.selfTests.filter(test => test.status === 'unverified').length;
        lines.push('  结果：' + (report.ok ? '通过' : '失败') + '（退出码 ' + report.exitCode + '）' +
            (unverifiedCount ? ' · ' + unverifiedCount + ' 项未验证' : ''));
        lines.push('');
    }

    lines.push('边界与口径：');
    lines.push('- 编写时参考检查；导入时以 App 校验为准。');
    lines.push('- 本工具不发起网络请求；http 未声明 HTTP/network 时按运行时契约确定性失败 PERMISSION_DENIED，');
    lines.push('  已声明时标为「未验证」，不伪造响应。');
    lines.push('- JS 在 node:vm 沙箱中真实运行；node:vm 与浏览器 Worker 都不是 Rhino 安全边界，');
    lines.push('  通过本工具不代表 App 通过。');
    lines.push('- DEX/native 只做静态文件头检查，不装载、不执行；实际行为需 Android 设备与 App。');
    lines.push('- 整文件 SHA-256 针对原始字节；App revision 哈希口径不同。');
    lines.push('');
    lines.push('汇总：' + summary.total + ' 个包，' + summary.passed + ' 通过，' +
        summary.failed + ' 失败；退出码 ' + summary.exitCode + '。');
    process.stdout.write(lines.join('\n') + '\n');
}

function formatLabel(format) {
    if (format === 'zip') return 'ZIP 包（PK 魔数）';
    if (format === 'userscript') return '单文件 JS 包（==Pack== 头）';
    return '未知';
}

function severityLabel(severity) {
    if (severity === 'bad') return '错误';
    if (severity === 'warn') return '警告';
    if (severity === 'ok') return '通过';
    return '说明';
}

function statusLabel(status) {
    return {
        pending: '未运行',
        running: '运行中',
        pass: '通过',
        fail: '失败',
        error: '错误',
        timeout: '超时',
        unverified: '未验证',
        skip: '跳过'
    }[status] || String(status);
}

function networkLabel(network) {
    if (!network) return 'none';
    let label;
    if (network.mode === 'patterns') {
        label = 'patterns（' + (network.patterns ? network.patterns.length : 0) + ' 个域名模式）';
    } else if (network.mode === 'open') {
        label = 'open' + (network.reason ? '（导入需确认）' : '');
    } else {
        label = 'none';
    }
    if (network.tlsPolicy) label += '（TLS 档位：' + network.tlsPolicy + '）';
    return label;
}

function boundarySummary(report) {
    const boundaries = report.boundaries || {};
    const parts = [];
    if (boundaries.js && boundaries.js !== 'none') parts.push('JS：node:vm（非 Rhino 边界）');
    if (boundaries.zipData === 'verified-all-entries') parts.push('ZIP 数据：全条目解压+CRC');
    if (boundaries.dexNative && boundaries.dexNative !== 'none') parts.push('DEX/native：仅静态');
    parts.push('http：不联网');
    return parts.join(' · ');
}

function fmtBytes(n) {
    if (!Number.isFinite(n)) return '—';
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KiB';
    return (n / (1024 * 1024)).toFixed(2) + ' MiB';
}

function clip(text, max) {
    const value = String(text == null ? '' : text);
    return value.length > max
        ? value.slice(0, max) + '…（已截断，共 ' + value.length + ' 字符）'
        : value;
}