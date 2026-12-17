#!/usr/bin/env node
/*
 * SPDX-License-Identifier: GPL-3.0-only
 * Part of the Legado fork; see LICENSE in the repository root.
 * X1 App-side collector: drive the local/trusted-LAN Legado MCP endpoint
 * (default 127.0.0.1:1236, path /mcp, header X-Legado-Token) through the
 * existing streamable-HTTP handshake and call the read/execute pack tools:
 *
 *   initialize -> notifications/initialized
 *     -> tools/call pack_selftest        {id}
 *     -> tools/call pack_selftest_report {id, runId}
 *
 * It does not install a pack, start the MCP service, change the token or set
 * any proxy. It records raw JSON-RPC responses, a header-free transcript and a
 * binding JSON (corpus digest + artifact SHA-256 + App pack ref/runId) for
 * tools/pack-diff.mjs.
 *
 * Token handling: the token is read from an environment variable or a
 * protected local file; it is never accepted on argv, never written to disk,
 * never placed in the transcript, and never echoed in errors. Before writing
 * anything, every output string is scanned for the token and the command
 * aborts if it appears (for example because a server echoed it).
 *
 * Usage:
 *   node tools/pack-cross-env.mjs --pack-id reference-vectors \
 *     --artifact sample-packs/reference-vectors/reference-vectors.zip \
 *     --corpus sample-packs/reference-vectors/vectors.json \
 *     --out-dir .zcode/batch8-cross-env/<runId> [--port 1236] \
 *     [--token-env LEGADO_TOKEN | --token-file <protected file>]
 *
 * Exit codes:
 *   0  collected and cross-checked (selftest report == read-only report)
 *   2  usage / input / token configuration error
 *   3  transport or JSON-RPC failure (initialize or tools/call)
 *   4  protocol/envelope/report consistency failure
 */
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { basename, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import http from 'node:http';
import { createHash } from 'node:crypto';
import {
    adaptMcpReport,
    deepEqual,
    parseCorpusText
} from './pack-diff-core.mjs';

const MAX_ARTIFACT_BYTES = 64 * 1024 * 1024;
const MAX_CORPUS_BYTES = 16 * 1024 * 1024;

class CollectorError extends Error {
    constructor(stage, code, message, exitCode) {
        super(message);
        this.stage = stage;
        this.code = code;
        this.exitCode = exitCode;
    }
}

export function sha256Hex(bytes) {
    return createHash('sha256').update(bytes).digest('hex');
}

function usageError(message) {
    return new CollectorError('usage', 'USAGE', message, 2);
}

function readToken(options) {
    if (options.tokenFile) {
        let text;
        try {
            text = readFileSync(resolve(process.cwd(), options.tokenFile), 'utf8');
        } catch (error) {
            throw new CollectorError('config', 'TOKEN_UNREADABLE', 'cannot read token file: ' + error.message, 2);
        }
        const token = text.split(/\r?\n/)[0].trim();
        if (!token) throw new CollectorError('config', 'TOKEN_MISSING', 'token file is empty', 2);
        return token;
    }
    const token = (process.env[options.tokenEnv] || '').trim();
    if (!token) {
        throw new CollectorError(
            'config',
            'TOKEN_MISSING',
            `environment variable ${options.tokenEnv} is not set`,
            2
        );
    }
    return token;
}

function postJson({ host, port, path, token, sessionId, protocolVersion, timeoutMs }, body) {
    return new Promise((resolvePromise, rejectPromise) => {
        const data = JSON.stringify(body);
        const headers = {
            'content-type': 'application/json',
            'accept': 'application/json, text/event-stream',
            'content-length': Buffer.byteLength(data)
        };
        if (token) headers['x-legado-token'] = token;
        if (sessionId) headers['mcp-session-id'] = sessionId;
        if (protocolVersion) headers['mcp-protocol-version'] = protocolVersion;
        const request = http.request({
            host,
            port,
            path,
            method: 'POST',
            headers,
            timeout: timeoutMs
        }, response => {
            const chunks = [];
            response.on('data', chunk => chunks.push(chunk));
            response.on('end', () => {
                const rawBody = Buffer.concat(chunks).toString('utf8');
                let parsed = null;
                try {
                    parsed = rawBody.length ? JSON.parse(rawBody) : null;
                } catch {
                    parsed = null;
                }
                resolvePromise({
                    status: response.statusCode,
                    contentType: String(response.headers['content-type'] || ''),
                    sessionId: response.headers['mcp-session-id'] || null,
                    parsed,
                    rawBody
                });
            });
        });
        request.on('timeout', () => request.destroy(new Error(`timeout after ${timeoutMs}ms`)));
        request.on('error', error => rejectPromise(error));
        request.write(data);
        request.end();
    });
}

function sseFind(text, wantedId) {
    for (const event of String(text).split('\n\n')) {
        const dataLines = event.split('\n')
            .filter(line => line.startsWith('data:'))
            .map(line => line.slice(5).replace(/^ /, ''));
        if (!dataLines.length) continue;
        let parsed;
        try {
            parsed = JSON.parse(dataLines.join('\n'));
        } catch {
            continue;
        }
        if (parsed && parsed.id !== undefined && parsed.id !== null
            && String(parsed.id) === String(wantedId)) {
            return parsed;
        }
    }
    return null;
}

export function createClient(options) {
    let sessionId = null;
    let protocolVersion = options.protocolVersion;
    const transcript = [];

    async function rpc(body, wantedId) {
        let response;
        try {
            response = await postJson({ ...options, sessionId, protocolVersion }, body);
        } catch (error) {
            throw new CollectorError('transport', 'TRANSPORT_FAILED', error.message, 3);
        }
        if (String(response.contentType).toLowerCase().includes('text/event-stream')) {
            const found = sseFind(response.rawBody, wantedId);
            if (found) response.parsed = found;
        }
        transcript.push({
            request: { jsonrpc: body.jsonrpc, id: body.id === undefined ? null : body.id, method: body.method, params: body.params || null },
            response: {
                status: response.status,
                contentType: response.contentType,
                body: response.parsed
            }
        });
        return response;
    }

    async function initialize(version, id) {
        const response = await rpc({
            jsonrpc: '2.0',
            id,
            method: 'initialize',
            params: {
                protocolVersion: version,
                capabilities: {},
                clientInfo: { name: 'batch8-cross-env', version: '1.0.0' }
            }
        }, id);
        return response;
    }

    return {
        transcript,
        async handshake() {
            let response = await initialize(protocolVersion, 1);
            if ((!response.parsed || response.parsed.error) && protocolVersion !== '2024-11-05') {
                protocolVersion = '2024-11-05';
                response = await initialize(protocolVersion, 1);
            }
            if (!response.parsed || response.parsed.error) {
                throw new CollectorError(
                    'protocol',
                    'INITIALIZE_FAILED',
                    'initialize failed with status ' + response.status + ': ' + JSON.stringify(response.parsed && response.parsed.error ? response.parsed.error : null),
                    3
                );
            }
            if (response.parsed.result && response.parsed.result.protocolVersion) {
                protocolVersion = response.parsed.result.protocolVersion;
            }
            if (response.sessionId) sessionId = response.sessionId;
            const note = await rpc({ jsonrpc: '2.0', method: 'notifications/initialized' }, null);
            if (note.status >= 400) {
                throw new CollectorError('protocol', 'INITIALIZED_REJECTED', 'notifications/initialized returned ' + note.status, 3);
            }
            return { protocolVersion, sessionId: !!sessionId };
        },
        async callTool(name, args, id) {
            const response = await rpc({
                jsonrpc: '2.0',
                id,
                method: 'tools/call',
                params: { name, arguments: args }
            }, id);
            if (!response.parsed || response.parsed.error) {
                throw new CollectorError(
                    'protocol',
                    'TOOL_CALL_FAILED',
                    `tools/call ${name} failed with status ${response.status}`,
                    3
                );
            }
            return response.parsed.result;
        }
    };
}

function validateEnvelope(result, toolName) {
    let side;
    try {
        side = adaptMcpReport(JSON.stringify(result));
    } catch (error) {
        throw new CollectorError(
            'protocol',
            'ENVELOPE_INVALID',
            `${toolName} result failed MCP adapter validation: ${error.code || 'SCHEMA'} ${error.path || ''} ${error.message}`,
            4
        );
    }
    return side;
}

export async function collect(options) {
    let corpusBytes;
    try {
        corpusBytes = readFileSync(resolve(process.cwd(), options.corpus));
    } catch (error) {
        throw new CollectorError('input', 'CORPUS_UNREADABLE', 'cannot read corpus: ' + error.message, 2);
    }
    if (corpusBytes.length > MAX_CORPUS_BYTES) {
        throw new CollectorError('input', 'CORPUS_TOO_LARGE', 'corpus exceeds limit', 2);
    }
    const corpusText = corpusBytes.toString('utf8');
    let corpus;
    try {
        corpus = parseCorpusText(corpusText);
    } catch (error) {
        throw new CollectorError('input', error.code || 'CORPUS_INVALID', `${error.path}: ${error.message}`, 2);
    }
    if (corpus.pack.id !== options.packId) {
        throw new CollectorError(
            'input',
            'PACK_ID_MISMATCH',
            `--pack-id ${options.packId} != corpus pack id ${corpus.pack.id}`,
            2
        );
    }
    const artifactPath = resolve(process.cwd(), options.artifact);
    let artifactBytes;
    try {
        artifactBytes = readFileSync(artifactPath);
    } catch (error) {
        throw new CollectorError('input', 'ARTIFACT_UNREADABLE', 'cannot read artifact: ' + error.message, 2);
    }
    if (artifactBytes.length > MAX_ARTIFACT_BYTES) {
        throw new CollectorError('input', 'ARTIFACT_TOO_LARGE', 'artifact exceeds 64 MiB', 2);
    }
    const artifactSha256 = sha256Hex(artifactBytes);
    const token = readToken(options);

    const client = createClient({
        host: options.host,
        port: options.port,
        path: options.mcpPath,
        token,
        sessionId: null,
        protocolVersion: options.protocol,
        timeoutMs: options.timeoutMs
    });

    const handshake = await client.handshake();
    const selftestResult = await client.callTool('pack_selftest', { id: options.packId }, 2);
    const selftestSide = validateEnvelope(selftestResult, 'pack_selftest');
    const reportCallResult = await client.callTool(
        'pack_selftest_report',
        { id: options.packId, runId: selftestSide.identity.runId },
        3
    );
    const reportSide = validateEnvelope(reportCallResult, 'pack_selftest_report');

    if (reportSide.identity.runId !== selftestSide.identity.runId) {
        throw new CollectorError('protocol', 'REPORT_RUNID_MISMATCH', 'read-only report runId differs from selftest runId', 4);
    }
    if (!deepEqual(selftestResult, reportCallResult)) {
        throw new CollectorError(
            'protocol',
            'REPORT_CONTENT_MISMATCH',
            'pack_selftest result differs from the persisted pack_selftest_report result',
            4
        );
    }

    const selftestDocument = {
        jsonrpc: '2.0',
        id: 2,
        result: selftestResult
    };
    const reportDocument = {
        jsonrpc: '2.0',
        id: 3,
        result: reportCallResult
    };
    const selftestText = JSON.stringify(selftestDocument, null, 2) + '\n';
    const reportText = JSON.stringify(reportDocument, null, 2) + '\n';
    const endpoint = `http://${options.host}:${options.port}${options.mcpPath}`;
    const binding = {
        schemaVersion: 1,
        corpus: { id: corpus.corpusId, sha256: corpus.sha256 },
        artifact: {
            file: basename(artifactPath),
            sha256: artifactSha256,
            size: artifactBytes.length
        },
        app: {
            packId: selftestSide.identity.packId,
            revision: selftestSide.identity.packRevision,
            epoch: selftestSide.identity.epoch,
            runId: selftestSide.identity.runId
        },
        mcp: {
            endpoint,
            protocolVersion: handshake.protocolVersion,
            selftestResponseSha256: sha256Hex(Buffer.from(selftestText, 'utf8')),
            reportResponseSha256: sha256Hex(Buffer.from(reportText, 'utf8'))
        },
        note: '由 tools/pack-cross-env.mjs 生成；不含令牌、HTTP 请求头或会话 id。'
    };
    const bindingText = JSON.stringify(binding, null, 2) + '\n';
    const transcript = {
        schemaVersion: 1,
        kind: 'pack-cross-env-mcp-transcript',
        endpoint,
        protocolVersion: handshake.protocolVersion,
        session: handshake.sessionId ? 'established' : 'none',
        token: '<not recorded>',
        exchanges: client.transcript,
        note: '请求记录只含 JSON-RPC body（无 HTTP 头、无令牌）；响应记录只含 status/content-type/body。'
    };
    const transcriptText = JSON.stringify(transcript, null, 2) + '\n';

    /* Defense in depth: never write a byte that contains the token, even if a
     * server echoed it into a response body. */
    for (const [name, text] of [
        ['app-selftest-call.json', selftestText],
        ['app-selftest-report-call.json', reportText],
        ['binding.json', bindingText],
        ['mcp-transcript.json', transcriptText]
    ]) {
        if (text.includes(token)) {
            throw new CollectorError(
                'security',
                'TOKEN_WOULD_LEAK',
                `refusing to write ${name}: token appears in the output`,
                3
            );
        }
    }

    const outDir = resolve(process.cwd(), options.outDir);
    mkdirSync(outDir, { recursive: true });
    writeFileSync(resolve(outDir, 'app-selftest-call.json'), selftestText);
    writeFileSync(resolve(outDir, 'app-selftest-report-call.json'), reportText);
    writeFileSync(resolve(outDir, 'binding.json'), bindingText);
    writeFileSync(resolve(outDir, 'mcp-transcript.json'), transcriptText);

    return {
        outDir,
        corpusId: corpus.corpusId,
        corpusSha256: corpus.sha256,
        artifactSha256,
        app: binding.app,
        cases: selftestSide.cases.map(item => ({ name: item.name, status: item.status, code: item.code })),
        passed: selftestSide.rawPassed,
        protocolVersion: handshake.protocolVersion,
        files: {
            'app-selftest-call.json': sha256Hex(Buffer.from(selftestText, 'utf8')),
            'app-selftest-report-call.json': sha256Hex(Buffer.from(reportText, 'utf8')),
            'binding.json': sha256Hex(Buffer.from(bindingText, 'utf8')),
            'mcp-transcript.json': sha256Hex(Buffer.from(transcriptText, 'utf8'))
        }
    };
}

function parseArgs(argv) {
    const options = {
        host: '127.0.0.1',
        port: 1236,
        mcpPath: '/mcp',
        tokenEnv: 'LEGADO_TOKEN',
        tokenFile: null,
        packId: null,
        artifact: null,
        corpus: null,
        outDir: null,
        protocol: '2025-03-26',
        timeoutMs: 600000,
        help: false
    };
    for (let index = 0; index < argv.length; index++) {
        const arg = argv[index];
        if (arg === '--help' || arg === '-h') {
            options.help = true;
            continue;
        }
        const next = () => {
            index += 1;
            if (index >= argv.length) throw usageError(`选项 ${arg} 需要一个值`);
            return argv[index];
        };
        if (arg === '--host') options.host = next();
        else if (arg === '--port') options.port = Number(next());
        else if (arg === '--path') options.mcpPath = next();
        else if (arg === '--token-env') options.tokenEnv = next();
        else if (arg === '--token-file') options.tokenFile = next();
        else if (arg === '--pack-id') options.packId = next();
        else if (arg === '--artifact') options.artifact = next();
        else if (arg === '--corpus') options.corpus = next();
        else if (arg === '--out-dir') options.outDir = next();
        else if (arg === '--protocol') options.protocol = next();
        else if (arg === '--timeout-ms') options.timeoutMs = Number(next());
        else if (arg.startsWith('-')) throw usageError('未知选项：' + arg);
        else throw usageError('不接受位置参数：' + arg);
    }
    if (options.help) return options;
    for (const key of ['packId', 'artifact', 'corpus', 'outDir']) {
        if (!options[key]) throw usageError(`缺少必需选项 --${key.replace(/[A-Z]/g, letter => '-' + letter.toLowerCase())}`);
    }
    if (!Number.isInteger(options.port) || options.port <= 0 || options.port > 65535) {
        throw usageError('--port 必须是 1..65535 的整数');
    }
    if (!Number.isFinite(options.timeoutMs) || options.timeoutMs < 1000) {
        throw usageError('--timeout-ms 必须 >= 1000');
    }
    if (options.tokenFile && process.env[options.tokenEnv]) {
        /* Both is ambiguous; the file is explicit, so keep it and do not log the value. */
        options.tokenSource = 'file';
    } else {
        options.tokenSource = options.tokenFile ? 'file' : 'environment';
    }
    return options;
}

function printUsage(stream) {
    stream.write(
        '用法：\n' +
        '  node tools/pack-cross-env.mjs --pack-id <id> --artifact <zip> \\\n' +
        '      --corpus <vectors.json> --out-dir <目录> [--host 127.0.0.1] [--port 1236] \\\n' +
        '      [--token-env LEGADO_TOKEN | --token-file <受保护文件>]\n\n' +
        '只调用 pack_selftest 与只读 pack_selftest_report，不安装包、不启动服务、不修改令牌。\n' +
        '令牌不接受命令行明文；输出目录不含令牌与 HTTP 头。\n\n' +
        '退出码：0 成功；2 用法/输入/令牌配置；3 传输或 JSON-RPC 失败；4 协议/封套/报告一致性失败。\n'
    );
}

const invokedPath = process.argv[1] ? resolve(process.argv[1]) : '';
if (invokedPath && invokedPath === resolve(fileURLToPath(import.meta.url))) {
    (async () => {
        let options;
        try {
            options = parseArgs(process.argv.slice(2));
        } catch (error) {
            process.stderr.write(error.message + '\n\n');
            printUsage(process.stderr);
            return 2;
        }
        if (options.help) {
            printUsage(process.stdout);
            return 0;
        }
        try {
            const result = await collect(options);
            process.stdout.write(JSON.stringify({
                ok: true,
                outDir: result.outDir,
                corpusId: result.corpusId,
                corpusSha256: result.corpusSha256,
                artifactSha256: result.artifactSha256,
                app: result.app,
                protocolVersion: result.protocolVersion,
                passed: result.passed,
                cases: result.cases,
                files: result.files
            }, null, 2) + '\n');
            return 0;
        } catch (error) {
            const exitCode = error instanceof CollectorError ? error.exitCode : 3;
            const payload = {
                ok: false,
                stage: error.stage || 'internal',
                code: error.code || 'INTERNAL',
                message: error.message
            };
            if (options.outDir) {
                try {
                    mkdirSync(resolve(process.cwd(), options.outDir), { recursive: true });
                    writeFileSync(
                        resolve(process.cwd(), options.outDir, 'error.json'),
                        JSON.stringify(payload, null, 2) + '\n'
                    );
                } catch { /* error reporting must not mask the original failure */ }
            }
            process.stderr.write(JSON.stringify(payload, null, 2) + '\n');
            return exitCode;
        }
    })().then(code => { process.exitCode = code; });
}