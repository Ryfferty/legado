#!/usr/bin/env node
/*
 * SPDX-License-Identifier: GPL-3.0-only
 * Part of the Legado fork; see LICENSE in the repository root.
 * Pure adapter + normalization + diff engine for the X1 cross-environment
 * comparison (schemaVersion 1, kind "pack-cross-env-diff").
 *
 * Three input schemas are adapted into one normalized view:
 *   - app-selftest-codec : modules/pack SelfTestCodec.encode disk JSON
 *                          (packRef/dataJson, no passed/redCards/failedCases)
 *   - mcp-pack-json-report: PackJson.report behind the MCP {code,data,...}
 *                          envelope (pack/data, passed/redCards/failedCases)
 *   - pack-check-json    : tools/pack-check.mjs --json output (packages[],
 *                          selfTests[] with lowercase pass/fail/unverified/skip)
 *
 * The engine never rewrites an input file. It only emits a separate exchange
 * object. Any schema detail it does not know is a SCHEMA_UNMAPPED_FIELD input
 * error (exit 2) rather than a silently dropped field.
 *
 * Time normalization is limited to the exact paths listed in ADAPTER notes
 * below; business fields named "timestamp"/"elapsedMs" inside data are
 * compared, never erased.
 */
import { createHash } from 'node:crypto';

export const EXCHANGE_SCHEMA_VERSION = 1;
export const EXCHANGE_KIND = 'pack-cross-env-diff';
export const MAX_INPUT_BYTES = 16 * 1024 * 1024;
export const MAX_CASES = 4096;
export const MAX_JSON_DEPTH = 64;

export class SchemaError extends Error {
    constructor(code, path, message) {
        super(message);
        this.name = 'SchemaError';
        this.code = code;
        this.path = path;
    }
}

/* PackErrorCode.wire -> PackSeverity.name at the batch8 baseline
 * (modules/pack/src/main/java/io/legado/pack/api/PackErrors.kt:18-45).
 * A diagnostic code outside this table means the mapper is stale: fail with
 * SCHEMA_UNMAPPED_FIELD instead of guessing a severity. */
const APP_ERROR_SEVERITY = Object.freeze({
    MANIFEST_INVALID: 'RED_CARD',
    MANIFEST_SCHEMA_UNSUPPORTED: 'RED_CARD',
    PACKLIB_INCOMPATIBLE: 'RED_CARD',
    COMPONENT_MISSING: 'RED_CARD',
    PERMISSION_DENIED: 'RED_CARD',
    TOOL_CONFLICT: 'RED_CARD',
    ROUTE_CONFLICT: 'RED_CARD',
    REGISTRATION_CONFLICT: 'RED_CARD',
    NATIVE_PLATFORM: 'RED_CARD',
    LOAD_FAILED: 'RED_CARD',
    TIMEOUT: 'RED_CARD',
    NEEDS_RESTART: 'RED_CARD',
    RESIDUAL_FILES: 'RED_CARD',
    CRYPTO_UNSUPPORTED: 'RED_CARD',
    PACK_NOT_FOUND: 'RED_CARD',
    PACK_DISABLED: 'RED_CARD',
    COMMAND_NOT_FOUND: 'RED_CARD',
    IMPORT_LIMIT_EXCEEDED: 'RED_CARD',
    IO_FAILED: 'RED_CARD',
    SELFTEST_FAILED: 'RED_CARD',
    UNSUPPORTED: 'RED_CARD',
    INTERNAL: 'RED_CARD',
    INVALID_REQUEST: 'WARNING',
    NETWORK_OPEN_REQUIRES_CONSENT: 'WARNING',
    CANCELLED: 'INFO'
});

const APP_STATUSES = new Set(['PASS', 'FAIL', 'ERROR', 'TIMEOUT', 'SKIP']);
const CANONICAL_STATUSES = new Set([
    'PASS', 'FAIL', 'ERROR', 'TIMEOUT', 'SKIP', 'UNVERIFIED', 'UNKNOWN'
]);
const TOOL_STATUS_MAP = Object.freeze({
    pass: 'PASS',
    fail: 'FAIL',
    error: 'ERROR',
    timeout: 'TIMEOUT',
    skip: 'SKIP',
    unverified: 'UNVERIFIED',
    pending: 'UNKNOWN',
    running: 'UNKNOWN'
});
const OPERATIONS = new Set(['cryptoDigest', 'cryptoHmac', 'cryptoCipher', 'cryptoDecipher']);
const RESULT_ENCODINGS = new Set(['hex', 'base64']);
const ENV_POLICY_KINDS = new Set([
    'tool-decipher-not-implemented',
    'tool-http-not-executed',
    'tool-runtime-not-executed',
    'engine-error-shape'
]);
const ENV_POLICY_FIELDS = new Set([
    'kind', 'appliesTo', 'status', 'code', 'messageIncludes', 'reasonCode'
]);
const DATA_FIELDS = new Set([
    'corpusId', 'corpusSha256', 'caseId', 'inputSha256', 'operation', 'result'
]);
const DATA_IDENTITY_FIELDS = ['corpusId', 'corpusSha256', 'caseId', 'inputSha256', 'operation'];

/* ------------------------------------------------------------------ */
/* Canonical JSON / hashing                                           */
/* ------------------------------------------------------------------ */

export function canonicalJson(value) {
    if (value === null) return 'null';
    const type = typeof value;
    if (type === 'string' || type === 'number' || type === 'boolean') {
        return JSON.stringify(value);
    }
    if (Array.isArray(value)) {
        return '[' + value.map(item => canonicalJson(item)).join(',') + ']';
    }
    if (type === 'object') {
        const keys = Object.keys(value).sort();
        return '{' + keys.map(key => JSON.stringify(key) + ':' + canonicalJson(value[key])).join(',') + '}';
    }
    throw new TypeError(`cannot canonicalize value of type ${type}`);
}

export function sha256Hex(input) {
    return createHash('sha256').update(input).digest('hex');
}

export function stableStringify(value, indent = 2, depth = 0) {
    if (value === null) return 'null';
    const type = typeof value;
    if (type === 'string' || type === 'number' || type === 'boolean') {
        return JSON.stringify(value);
    }
    const pad = ' '.repeat(indent * depth);
    const childPad = ' '.repeat(indent * (depth + 1));
    if (Array.isArray(value)) {
        if (value.length === 0) return '[]';
        return '[\n' + value.map(item => childPad + stableStringify(item, indent, depth + 1)).join(',\n') + '\n' + pad + ']';
    }
    if (type === 'object') {
        const keys = Object.keys(value).sort();
        if (keys.length === 0) return '{}';
        return '{\n' + keys.map(key =>
            childPad + JSON.stringify(key) + ': ' + stableStringify(value[key], indent, depth + 1)
        ).join(',\n') + '\n' + pad + '}';
    }
    throw new TypeError(`cannot stringify value of type ${type}`);
}

/* ------------------------------------------------------------------ */
/* Small validators                                                   */
/* ------------------------------------------------------------------ */

function invalid(code, path, message) {
    return new SchemaError(code, path, message);
}

function requireObject(value, path) {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
        throw invalid('SCHEMA_TYPE', path, 'must be an object');
    }
}

function requireArray(value, path) {
    if (!Array.isArray(value)) throw invalid('SCHEMA_TYPE', path, 'must be an array');
    return value;
}

function requireString(object, key, path, { max = 1_000_000, allowEmpty = false } = {}) {
    const value = object[key];
    if (typeof value !== 'string') throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a string');
    if (!allowEmpty && value.length === 0) throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must not be empty');
    if (value.length > max) throw invalid('SCHEMA_LIMIT', `${path}/${key}`, `must not exceed ${max} characters`);
    return value;
}

function optionalString(object, key, path, max = 1_000_000) {
    const value = object[key];
    if (value === undefined || value === null) return null;
    if (typeof value !== 'string') throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a string or null');
    if (value.length > max) throw invalid('SCHEMA_LIMIT', `${path}/${key}`, `must not exceed ${max} characters`);
    return value;
}

function requireBoolean(object, key, path) {
    const value = object[key];
    if (typeof value !== 'boolean') throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a boolean');
    return value;
}

function requireNonNegativeInteger(object, key, path) {
    const value = object[key];
    if (!Number.isInteger(value) || value < 0) {
        throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a non-negative integer');
    }
    return value;
}

function optionalNonNegativeInteger(object, key, path) {
    const value = object[key];
    if (value === undefined || value === null) return null;
    if (!Number.isInteger(value) || value < 0) {
        throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a non-negative integer or null');
    }
    return value;
}

function assertAllowed(object, allowed, path) {
    const set = allowed instanceof Set ? allowed : new Set(allowed);
    for (const key of Object.keys(object)) {
        if (!set.has(key)) {
            throw invalid('SCHEMA_UNMAPPED_FIELD', `${path}/${key}`, `unmapped field '${key}'`);
        }
    }
}

function assertMaxDepth(value, maxDepth, path) {
    const stack = [[value, 0, path]];
    while (stack.length) {
        const [current, depth, currentPath] = stack.pop();
        if (current === null || typeof current !== 'object') continue;
        if (depth > maxDepth) throw invalid('JSON_TOO_DEEP', currentPath, `JSON depth exceeds ${maxDepth}`);
        if (Array.isArray(current)) {
            for (let index = 0; index < current.length; index++) {
                stack.push([current[index], depth + 1, `${currentPath}/${index}`]);
            }
        } else {
            for (const key of Object.keys(current)) {
                stack.push([current[key], depth + 1, `${currentPath}/${escapePointer(key)}`]);
            }
        }
    }
}

function parseJsonText(text, sourceName) {
    if (typeof text !== 'string') throw invalid('SCHEMA_TYPE', '$', 'input must be text');
    if (Buffer.byteLength(text, 'utf8') > MAX_INPUT_BYTES) {
        throw invalid('INPUT_TOO_LARGE', '$', `input exceeds ${MAX_INPUT_BYTES} bytes`);
    }
    let value;
    try {
        value = JSON.parse(text);
    } catch (error) {
        throw invalid('INVALID_JSON', '$', `${sourceName} is not valid JSON: ${error.message}`);
    }
    assertMaxDepth(value, MAX_JSON_DEPTH, '$');
    return value;
}

function escapePointer(token) {
    return String(token).replace(/~/g, '~0').replace(/\//g, '~1');
}

export function deepEqual(left, right) {
    if (left === right) return true;
    if (typeof left !== typeof right) return false;
    if (left === null || right === null) return false;
    if (Array.isArray(left) || Array.isArray(right)) {
        if (!Array.isArray(left) || !Array.isArray(right)) return false;
        if (left.length !== right.length) return false;
        return left.every((item, index) => deepEqual(item, right[index]));
    }
    if (typeof left === 'object') {
        const leftKeys = Object.keys(left).sort();
        const rightKeys = Object.keys(right).sort();
        if (leftKeys.length !== rightKeys.length) return false;
        for (let index = 0; index < leftKeys.length; index++) {
            if (leftKeys[index] !== rightKeys[index]) return false;
            if (!deepEqual(left[leftKeys[index]], right[rightKeys[index]])) return false;
        }
        return true;
    }
    return false;
}

/* ------------------------------------------------------------------ */
/* Corpus                                                             */
/* ------------------------------------------------------------------ */

export function parseCorpusText(text) {
    const document = parseJsonText(text, 'corpus');
    requireObject(document, '$');
    assertAllowed(document, ['schemaVersion', 'corpusId', 'pack', 'cases'], '$');
    if (document.schemaVersion !== 1) {
        throw invalid('SCHEMA_VERSION', '$/schemaVersion', 'schemaVersion must be 1');
    }
    const corpusId = requireString(document, 'corpusId', '$', { max: 128 });
    requireObject(document.pack, '$/pack');
    assertAllowed(document.pack, ['id', 'name', 'version', 'versionCode', 'packLib', 'description', 'author'], '$/pack');
    const pack = {
        id: requireString(document.pack, 'id', '$/pack', { max: 64 }),
        name: requireString(document.pack, 'name', '$/pack', { max: 128 }),
        version: requireString(document.pack, 'version', '$/pack', { max: 64 }),
        versionCode: requireNonNegativeInteger(document.pack, 'versionCode', '$/pack')
    };
    if (!Array.isArray(document.cases)) throw invalid('SCHEMA_TYPE', '$/cases', 'cases must be an array');
    if (document.cases.length === 0) throw invalid('CORPUS_EMPTY', '$/cases', 'corpus must declare at least one case');
    if (document.cases.length > MAX_CASES) {
        throw invalid('SCHEMA_LIMIT', '$/cases', `cases must not exceed ${MAX_CASES}`);
    }
    const cases = document.cases.map((item, index) => parseCorpusCase(item, `$/cases/${index}`));
    const ids = new Set();
    const names = new Set();
    for (const item of cases) {
        if (ids.has(item.id)) throw invalid('DUPLICATE_CASE_ID', '$/cases', `duplicate case id '${item.id}'`);
        ids.add(item.id);
        if (names.has(item.selfTestName)) {
            throw invalid('DUPLICATE_CASE_NAME', '$/cases', `duplicate selfTestName '${item.selfTestName}'`);
        }
        names.add(item.selfTestName);
    }
    const sha256 = sha256Hex(Buffer.from(canonicalJson(document), 'utf8'));
    return { corpusId, pack, cases, sha256, document };
}

function parseCorpusCase(item, path) {
    requireObject(item, path);
    assertAllowed(item, [
        'id', 'selfTestName', 'operation', 'input', 'expected',
        'resultEncoding', 'environmentPolicy', 'provenance'
    ], path);
    const id = requireString(item, 'id', path, { max: 64 });
    if (!/^[a-z][a-z0-9_-]{0,63}$/.test(id)) throw invalid('SCHEMA_TYPE', `${path}/id`, 'invalid case id');
    const selfTestName = item.selfTestName == null
        ? id
        : requireString(item, 'selfTestName', path, { max: 64 });
    if (!/^[a-z][a-z0-9_-]{0,63}$/.test(selfTestName)) {
        throw invalid('SCHEMA_TYPE', `${path}/selfTestName`, 'invalid selfTestName');
    }
    const operation = requireString(item, 'operation', path, { max: 64 });
    if (!OPERATIONS.has(operation)) throw invalid('SCHEMA_TYPE', `${path}/operation`, `unsupported operation '${operation}'`);
    requireObject(item.input, path + '/input');
    const expected = requireString(item, 'expected', path, { max: 4096 });
    const resultEncoding = requireString(item, 'resultEncoding', path, { max: 16 });
    if (!RESULT_ENCODINGS.has(resultEncoding)) {
        throw invalid('SCHEMA_TYPE', `${path}/resultEncoding`, `unsupported resultEncoding '${resultEncoding}'`);
    }
    const environmentPolicy = parseEnvironmentPolicy(item.environmentPolicy, path + '/environmentPolicy');
    if (item.provenance !== undefined && (item.provenance === null || typeof item.provenance !== 'object')) {
        throw invalid('SCHEMA_TYPE', `${path}/provenance`, 'provenance must be an object when present');
    }
    return {
        id,
        selfTestName,
        operation,
        input: item.input,
        inputSha256: sha256Hex(Buffer.from(canonicalJson(item.input), 'utf8')),
        expected,
        resultEncoding,
        environmentPolicy
    };
}

function parseEnvironmentPolicy(policy, path) {
    if (policy === 'deterministic') return 'deterministic';
    requireObject(policy, path);
    assertAllowed(policy, ENV_POLICY_FIELDS, path);
    const kind = requireString(policy, 'kind', path, { max: 64 });
    if (!ENV_POLICY_KINDS.has(kind)) throw invalid('SCHEMA_TYPE', `${path}/kind`, `unsupported policy kind '${kind}'`);
    const appliesTo = requireString(policy, 'appliesTo', path, { max: 32 });
    if (appliesTo !== 'node-vm' && appliesTo !== 'app-rhino') {
        throw invalid('SCHEMA_TYPE', `${path}/appliesTo`, 'appliesTo must be node-vm or app-rhino');
    }
    const status = requireString(policy, 'status', path, { max: 16 });
    if (!CANONICAL_STATUSES.has(status)) throw invalid('SCHEMA_TYPE', `${path}/status`, `unsupported status '${status}'`);
    if (status === 'PASS') {
        throw invalid('SCHEMA_TYPE', `${path}/status`, 'environment policies must describe a non-PASS difference');
    }
    const code = requireString(policy, 'code', path, { max: 64 });
    const messageIncludes = requireString(policy, 'messageIncludes', path, { max: 256 });
    const reasonCode = requireString(policy, 'reasonCode', path, { max: 64 });
    if (!/^[A-Z][A-Z0-9_]{0,63}$/.test(reasonCode)) {
        throw invalid('SCHEMA_TYPE', `${path}/reasonCode`, 'invalid reasonCode');
    }
    return { kind, appliesTo, status, code, messageIncludes, reasonCode };
}

/* ------------------------------------------------------------------ */
/* Binding                                                            */
/* ------------------------------------------------------------------ */

export function parseBindingText(text) {
    const document = parseJsonText(text, 'binding');
    requireObject(document, '$');
    assertAllowed(document, ['schemaVersion', 'corpus', 'artifact', 'app', 'mcp', 'note'], '$');
    if (document.schemaVersion !== 1) throw invalid('SCHEMA_VERSION', '$/schemaVersion', 'schemaVersion must be 1');
    requireObject(document.corpus, '$/corpus');
    assertAllowed(document.corpus, ['id', 'sha256'], '$/corpus');
    requireObject(document.artifact, '$/artifact');
    assertAllowed(document.artifact, ['file', 'sha256', 'size'], '$/artifact');
    requireObject(document.app, '$/app');
    assertAllowed(document.app, ['packId', 'revision', 'epoch', 'runId'], '$/app');
    const binding = {
        corpus: {
            id: requireString(document.corpus, 'id', '$/corpus', { max: 128 }),
            sha256: requireSha256(document.corpus, 'sha256', '$/corpus')
        },
        artifact: {
            file: requireString(document.artifact, 'file', '$/artifact', { max: 1024 }),
            sha256: requireSha256(document.artifact, 'sha256', '$/artifact'),
            size: optionalNonNegativeInteger(document.artifact, 'size', '$/artifact')
        },
        app: {
            packId: requireString(document.app, 'packId', '$/app', { max: 64 }),
            revision: requireString(document.app, 'revision', '$/app', { max: 128 }),
            epoch: requireNonNegativeInteger(document.app, 'epoch', '$/app'),
            runId: optionalString(document.app, 'runId', '$/app', 128)
        },
        mcp: null,
        note: optionalString(document, 'note', '$', 1024)
    };
    if (document.mcp != null) {
        requireObject(document.mcp, '$/mcp');
        assertAllowed(document.mcp, [
            'endpoint', 'protocolVersion', 'selftestResponseSha256', 'reportResponseSha256'
        ], '$/mcp');
        binding.mcp = {
            endpoint: optionalString(document.mcp, 'endpoint', '$/mcp', 1024),
            protocolVersion: optionalString(document.mcp, 'protocolVersion', '$/mcp', 64),
            selftestResponseSha256: document.mcp.selftestResponseSha256 == null
                ? null
                : requireSha256(document.mcp, 'selftestResponseSha256', '$/mcp'),
            reportResponseSha256: document.mcp.reportResponseSha256 == null
                ? null
                : requireSha256(document.mcp, 'reportResponseSha256', '$/mcp')
        };
    }
    return binding;
}

function requireSha256(object, key, path) {
    const value = requireString(object, key, path, { max: 64 });
    if (!/^[0-9a-f]{64}$/.test(value)) {
        throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a lowercase hex SHA-256');
    }
    return value;
}

/* ------------------------------------------------------------------ */
/* Adapter: App SelfTestCodec disk JSON                               */
/* ------------------------------------------------------------------ */

const APP_CODEC_ROOT_FIELDS = new Set([
    'runId', 'packRef', 'startedAtEpochMs', 'finishedAtEpochMs', 'metrics', 'cases', 'diagnostics'
]);
const APP_CODEC_PACKREF_FIELDS = new Set(['id', 'revision', 'epoch']);
const APP_CODEC_METRICS_FIELDS = new Set([
    'elapsedMs', 'workerCpuMs', 'networkBytesIn', 'networkBytesOut', 'logBytes', 'notes'
]);
const APP_CODEC_CASE_FIELDS = new Set(['name', 'status', 'message', 'dataJson', 'elapsedMs']);
const APP_CODEC_DIAGNOSTIC_FIELDS = new Set(['code', 'message', 'path', 'details']);

export function adaptAppCodec(text) {
    const document = parseJsonText(text, 'app self-test codec report');
    requireObject(document, '$');
    assertAllowed(document, APP_CODEC_ROOT_FIELDS, '$');

    requireObject(document.packRef, '$/packRef');
    assertAllowed(document.packRef, APP_CODEC_PACKREF_FIELDS, '$/packRef');
    const packId = requireString(document.packRef, 'id', '$/packRef', { max: 64 });
    const packRevision = requireString(document.packRef, 'revision', '$/packRef', { max: 128 });
    const epoch = requireNonNegativeInteger(document.packRef, 'epoch', '$/packRef');
    const runId = requireString(document, 'runId', '$', { max: 128 });

    const startedAtEpochMs = requireNonNegativeInteger(document, 'startedAtEpochMs', '$');
    const finishedAtEpochMs = requireNonNegativeInteger(document, 'finishedAtEpochMs', '$');
    if (finishedAtEpochMs < startedAtEpochMs) {
        throw invalid('TIMESTAMP_ORDER', '$/finishedAtEpochMs', 'finishedAtEpochMs precedes startedAtEpochMs');
    }

    const metrics = parseAppMetrics(document.metrics);
    const cases = parseAppCases(document.cases);
    const diagnostics = parseAppDiagnostics(document.diagnostics, '$/diagnostics');

    bindSingleFailureCode(cases, diagnostics);

    const passed = cases.length > 0
        && cases.every(item => item.status === 'PASS')
        && diagnostics.every(item => item.severity !== 'RED_CARD');

    return {
        sourceSchema: 'app-selftest-codec',
        environment: 'app-rhino',
        identity: {
            source: 'app-selftest-codec',
            runId,
            packId,
            packRevision,
            epoch,
            identitySource: 'report'
        },
        cases,
        rawPassed: passed,
        rawOk: null,
        derivedPassed: true,
        observational: {
            startedAtEpochMs,
            finishedAtEpochMs,
            metrics,
            diagnostics,
            caseElapsedMs: collectCaseElapsed(cases),
            derivedPassed: passed,
            evidenceFields: ['cases', 'diagnostics']
        },
        applied: buildTimeApplied([
            ['/startedAtEpochMs', 'time.epoch-ms-to-observational'],
            ['/finishedAtEpochMs', 'time.epoch-ms-to-observational'],
            ['/metrics/elapsedMs', 'time.epoch-ms-to-observational'],
            ['/metrics/workerCpuMs', 'time.epoch-ms-to-observational'],
            ...cases.map((item, index) => [`/cases/${index}/elapsedMs`, 'time.elapsed-ms-to-null'])
        ])
    };
}

function parseAppMetrics(value) {
    if (value == null) return null;
    requireObject(value, '$/metrics');
    assertAllowed(value, APP_CODEC_METRICS_FIELDS, '$/metrics');
    const metrics = {
        elapsedMs: requireNonNegativeInteger(value, 'elapsedMs', '$/metrics'),
        workerCpuMs: optionalNonNegativeInteger(value, 'workerCpuMs', '$/metrics'),
        networkBytesIn: requireNonNegativeInteger(value, 'networkBytesIn', '$/metrics'),
        networkBytesOut: requireNonNegativeInteger(value, 'networkBytesOut', '$/metrics'),
        logBytes: requireNonNegativeInteger(value, 'logBytes', '$/metrics'),
        notes: []
    };
    const notes = requireArray(value.notes == null ? [] : value.notes, '$/metrics/notes');
    metrics.notes = notes.map((item, index) => {
        if (typeof item !== 'string') throw invalid('SCHEMA_TYPE', `$/metrics/notes/${index}`, 'must be a string');
        return item;
    });
    return metrics;
}

function parseAppCases(value) {
    const items = requireArray(value == null ? [] : value, '$/cases');
    if (items.length > MAX_CASES) throw invalid('SCHEMA_LIMIT', '$/cases', `cases must not exceed ${MAX_CASES}`);
    const seen = new Set();
    return items.map((item, index) => {
        const path = `$/cases/${index}`;
        requireObject(item, path);
        assertAllowed(item, APP_CODEC_CASE_FIELDS, path);
        const name = requireString(item, 'name', path, { max: 256 });
        if (seen.has(name)) throw invalid('DUPLICATE_CASE_NAME', path + '/name', `duplicate case '${name}'`);
        seen.add(name);
        const rawStatus = requireString(item, 'status', path, { max: 16 });
        if (!APP_STATUSES.has(rawStatus)) {
            throw invalid('SCHEMA_TYPE', path + '/status', `unknown App self-test status '${rawStatus}'`);
        }
        const message = optionalString(item, 'message', path, 1_000_000);
        const dataJson = optionalString(item, 'dataJson', path, MAX_INPUT_BYTES);
        const elapsedMs = requireNonNegativeInteger(item, 'elapsedMs', path);
        let data = null;
        let dataEncoding = 'none';
        if (dataJson != null) {
            try {
                data = JSON.parse(dataJson);
                dataEncoding = 'json';
            } catch {
                data = dataJson;
                dataEncoding = 'raw';
            }
        }
        return {
            name,
            status: rawStatus,
            code: rawStatus === 'PASS' ? 'OK' : null,
            message,
            data,
            dataEncoding,
            elapsedMs
        };
    });
}

function parseAppDiagnostics(value, path) {
    const items = requireArray(value == null ? [] : value, path);
    return items.map((item, index) => {
        const itemPath = `${path}/${index}`;
        requireObject(item, itemPath);
        assertAllowed(item, APP_CODEC_DIAGNOSTIC_FIELDS, itemPath);
        const code = requireString(item, 'code', itemPath, { max: 64 });
        const severity = APP_ERROR_SEVERITY[code];
        if (!severity) {
            throw invalid('SCHEMA_UNMAPPED_FIELD', itemPath + '/code', `unmapped App diagnostic code '${code}'`);
        }
        const message = requireString(item, 'message', itemPath, { max: 1_000_000 });
        const diagnosticPath = optionalString(item, 'path', itemPath, 1024);
        const details = parseStringMap(item.details, itemPath + '/details');
        return { code, message, path: diagnosticPath, details, severity };
    });
}

function parseStringMap(value, path) {
    if (value == null) return {};
    requireObject(value, path);
    const result = {};
    for (const [key, item] of Object.entries(value)) {
        if (typeof item !== 'string') throw invalid('SCHEMA_TYPE', `${path}/${key}`, 'must be a string');
        result[key] = item;
    }
    return result;
}

function bindSingleFailureCode(cases, diagnostics) {
    const failed = cases.filter(item => item.status !== 'PASS' && item.status !== 'SKIP');
    if (failed.length !== 1) return;
    const index = cases.indexOf(failed[0]);
    const candidates = diagnostics.filter(item => {
        if (item.path == null || item.path.length === 0) {
            return diagnostics.length === 1;
        }
        return item.path === failed[0].name
            || item.path === `cases[${index}]`
            || item.path === `selfTest.cases[${index}]`
            || item.path === `cases/${failed[0].name}`;
    });
    const codes = Array.from(new Set(candidates.map(item => item.code)));
    if (codes.length === 1) failed[0].code = codes[0];
}

function collectCaseElapsed(cases) {
    const result = {};
    for (const item of cases) result[item.name] = item.elapsedMs;
    return result;
}

function buildTimeApplied(entries) {
    return entries.map(([path, rule]) => ({ path, rule }));
}

/* ------------------------------------------------------------------ */
/* Adapter: MCP PackJson.report                                       */
/* ------------------------------------------------------------------ */

const MCP_CALL_FIELDS = new Set(['jsonrpc', 'id', 'result', 'error']);
const MCP_RESULT_FIELDS = new Set(['content', 'structuredContent', 'isError', '_meta']);
const MCP_ENVELOPE_FIELDS = new Set(['code', 'data', 'message', 'isError']);
const MCP_REPORT_FIELDS = new Set([
    'runId', 'pack', 'startedAtEpochMs', 'finishedAtEpochMs', 'passed', 'cases',
    'metrics', 'diagnostics', 'redCards', 'failedCases'
]);
const MCP_PACK_FIELDS = new Set(['id', 'revision', 'epoch']);
const MCP_CASE_FIELDS = new Set(['name', 'status', 'message', 'data', 'elapsedMs']);
const MCP_METRICS_FIELDS = new Set([
    'elapsedMs', 'workerCpuMs', 'networkBytesIn', 'networkBytesOut', 'logBytes', 'notes'
]);
const MCP_DIAGNOSTIC_FIELDS = new Set(['code', 'message', 'path', 'severity', 'redCard', 'details']);

export function adaptMcpReport(text) {
    const document = parseJsonText(text, 'MCP report response');
    requireObject(document, '$');
    const envelope = extractMcpEnvelope(document);
    const report = envelope.data;
    requireObject(report, '$/data');
    assertAllowed(report, MCP_REPORT_FIELDS, '$/data');

    requireObject(report.pack, '$/data/pack');
    assertAllowed(report.pack, MCP_PACK_FIELDS, '$/data/pack');
    const packId = requireString(report.pack, 'id', '$/data/pack', { max: 64 });
    const packRevision = requireString(report.pack, 'revision', '$/data/pack', { max: 128 });
    const epoch = requireNonNegativeInteger(report.pack, 'epoch', '$/data/pack');
    const runId = requireString(report, 'runId', '$/data', { max: 128 });
    const startedAtEpochMs = requireNonNegativeInteger(report, 'startedAtEpochMs', '$/data');
    const finishedAtEpochMs = requireNonNegativeInteger(report, 'finishedAtEpochMs', '$/data');
    if (finishedAtEpochMs < startedAtEpochMs) {
        throw invalid('TIMESTAMP_ORDER', '$/data/finishedAtEpochMs', 'finishedAtEpochMs precedes startedAtEpochMs');
    }

    const metrics = parseMcpMetrics(report.metrics);
    const cases = parseMcpCases(report.cases);
    const diagnostics = parseMcpDiagnostics(report.diagnostics, '$/data/diagnostics');
    const redCards = parseMcpDiagnostics(report.redCards == null ? [] : report.redCards, '$/data/redCards');

    const passed = requireBoolean(report, 'passed', '$/data');
    const derivedPassed = cases.length > 0
        && cases.every(item => item.status === 'PASS')
        && diagnostics.every(item => item.severity !== 'RED_CARD');
    if (passed !== derivedPassed) {
        throw invalid(
            'SCHEMA_CONSISTENCY',
            '$/data/passed',
            `passed=${passed} disagrees with derived ${derivedPassed} from cases/diagnostics`
        );
    }
    const expectedRedCodes = diagnostics
        .filter(item => item.severity === 'RED_CARD')
        .map(item => `${item.code}|${item.message}|${item.path || ''}`)
        .sort();
    const explicitRedCodes = redCards
        .map(item => `${item.code}|${item.message}|${item.path || ''}`)
        .sort();
    if (!deepEqual(expectedRedCodes, explicitRedCodes)) {
        throw invalid('SCHEMA_CONSISTENCY', '$/data/redCards', 'redCards disagree with red-card diagnostics');
    }
    const failedCases = requireArray(report.failedCases == null ? [] : report.failedCases, '$/data/failedCases')
        .map((item, index) => {
            if (typeof item !== 'string') {
                throw invalid('SCHEMA_TYPE', `$/data/failedCases/${index}`, 'must be a string');
            }
            return item;
        });
    const derivedFailedCases = cases
        .filter(item => item.status !== 'PASS' && item.status !== 'SKIP')
        .map(item => item.name);
    if (!deepEqual(failedCases.slice().sort(), derivedFailedCases.slice().sort())) {
        throw invalid('SCHEMA_CONSISTENCY', '$/data/failedCases', 'failedCases disagree with cases');
    }

    bindSingleFailureCode(cases, diagnostics);

    return {
        sourceSchema: 'mcp-pack-json-report',
        environment: 'app-rhino',
        identity: {
            source: 'mcp-pack-json-report',
            runId,
            packId,
            packRevision,
            epoch,
            identitySource: 'report'
        },
        cases,
        rawPassed: passed,
        rawOk: null,
        derivedPassed: false,
        observational: {
            startedAtEpochMs,
            finishedAtEpochMs,
            metrics,
            diagnostics,
            redCards,
            failedCases,
            caseElapsedMs: collectCaseElapsed(cases),
            providedPassed: passed,
            evidenceFields: ['content', 'structuredContent', 'cases', 'diagnostics', 'redCards', 'failedCases']
        },
        applied: buildTimeApplied([
            ['/data/startedAtEpochMs', 'time.epoch-ms-to-observational'],
            ['/data/finishedAtEpochMs', 'time.epoch-ms-to-observational'],
            ['/data/metrics/elapsedMs', 'time.epoch-ms-to-observational'],
            ['/data/metrics/workerCpuMs', 'time.epoch-ms-to-observational'],
            ...cases.map((item, index) => [`/data/cases/${index}/elapsedMs`, 'time.elapsed-ms-to-null'])
        ])
    };
}

function extractMcpEnvelope(document) {
    let result = null;
    if (document.result !== undefined || document.jsonrpc !== undefined) {
        assertAllowed(document, MCP_CALL_FIELDS, '$');
        if (document.error !== undefined) {
            throw invalid('MCP_CALL_ERROR', '$/error', 'MCP response carries a JSON-RPC error');
        }
        result = document.result;
    } else if (document.content !== undefined || document.structuredContent !== undefined) {
        result = document;
    } else if (document.code !== undefined && document.data !== undefined) {
        assertAllowed(document, MCP_ENVELOPE_FIELDS, '$');
        if (document.isError === true) {
            throw invalid('MCP_ENVELOPE_ERROR', '$/isError', 'MCP envelope reports isError=true');
        }
        if (document.code !== 'OK') {
            throw invalid('MCP_ENVELOPE_ERROR', '$/code', `MCP envelope code is ${String(document.code)}, not OK`);
        }
        return { envelope: document, data: document.data };
    } else {
        throw invalid('SCHEMA_TYPE', '$', 'unrecognized MCP report shape');
    }
    requireObject(result, '$/result');
    assertAllowed(result, MCP_RESULT_FIELDS, '$/result');
    const contents = requireArray(result.content == null ? [] : result.content, '$/result/content');
    const textParts = contents.filter(item => item && item.type === 'text' && typeof item.text === 'string');
    if (textParts.length !== 1) {
        throw invalid('SCHEMA_TYPE', '$/result/content', 'expected exactly one text content part');
    }
    let envelope;
    try {
        envelope = JSON.parse(textParts[0].text);
    } catch (error) {
        throw invalid('INVALID_JSON', '$/result/content/0/text', 'text content is not JSON: ' + error.message);
    }
    requireObject(envelope, '$/envelope');
    assertAllowed(envelope, MCP_ENVELOPE_FIELDS, '$/envelope');
    if (!('structuredContent' in result)) {
        throw invalid('SCHEMA_TYPE', '$/result/structuredContent', 'missing structuredContent');
    }
    if (!deepEqual(envelope, result.structuredContent)) {
        throw invalid(
            'SCHEMA_CONSISTENCY',
            '$/result/structuredContent',
            'text envelope and structuredContent disagree'
        );
    }
    const resultIsError = result.isError === true;
    if (typeof envelope.isError !== 'boolean') {
        throw invalid('SCHEMA_TYPE', '$/envelope/isError', 'must be a boolean');
    }
    if (resultIsError !== envelope.isError) {
        throw invalid('SCHEMA_CONSISTENCY', '$/result/isError', 'MCP isError and envelope isError disagree');
    }
    if (envelope.code !== 'OK') {
        throw invalid('MCP_ENVELOPE_ERROR', '$/envelope/code', `MCP envelope code is ${String(envelope.code)}, not OK`);
    }
    if (envelope.isError) {
        throw invalid('MCP_ENVELOPE_ERROR', '$/envelope/isError', 'MCP envelope reports isError=true');
    }
    return { envelope, data: envelope.data };
}

function parseMcpMetrics(value) {
    if (value == null) return null;
    requireObject(value, '$/data/metrics');
    assertAllowed(value, MCP_METRICS_FIELDS, '$/data/metrics');
    const notes = requireArray(value.notes == null ? [] : value.notes, '$/data/metrics/notes')
        .map((item, index) => {
            if (typeof item !== 'string') {
                throw invalid('SCHEMA_TYPE', `$/data/metrics/notes/${index}`, 'must be a string');
            }
            return item;
        });
    return {
        elapsedMs: requireNonNegativeInteger(value, 'elapsedMs', '$/data/metrics'),
        workerCpuMs: optionalNonNegativeInteger(value, 'workerCpuMs', '$/data/metrics'),
        networkBytesIn: requireNonNegativeInteger(value, 'networkBytesIn', '$/data/metrics'),
        networkBytesOut: requireNonNegativeInteger(value, 'networkBytesOut', '$/data/metrics'),
        logBytes: requireNonNegativeInteger(value, 'logBytes', '$/data/metrics'),
        notes
    };
}

function parseMcpCases(value) {
    const items = requireArray(value == null ? [] : value, '$/data/cases');
    if (items.length > MAX_CASES) throw invalid('SCHEMA_LIMIT', '$/data/cases', `cases must not exceed ${MAX_CASES}`);
    const seen = new Set();
    return items.map((item, index) => {
        const path = `$/data/cases/${index}`;
        requireObject(item, path);
        assertAllowed(item, MCP_CASE_FIELDS, path);
        const name = requireString(item, 'name', path, { max: 256 });
        if (seen.has(name)) throw invalid('DUPLICATE_CASE_NAME', path + '/name', `duplicate case '${name}'`);
        seen.add(name);
        const rawStatus = requireString(item, 'status', path, { max: 16 });
        if (!APP_STATUSES.has(rawStatus)) {
            throw invalid('SCHEMA_TYPE', path + '/status', `unknown App self-test status '${rawStatus}'`);
        }
        const message = optionalString(item, 'message', path, 1_000_000);
        const elapsedMs = requireNonNegativeInteger(item, 'elapsedMs', path);
        const hasData = Object.prototype.hasOwnProperty.call(item, 'data');
        const data = hasData ? item.data : null;
        const dataEncoding = !hasData || data === null
            ? 'none'
            : (typeof data === 'string' ? 'raw' : 'json');
        return {
            name,
            status: rawStatus,
            code: rawStatus === 'PASS' ? 'OK' : null,
            message,
            data,
            dataEncoding,
            elapsedMs
        };
    });
}

function parseMcpDiagnostics(value, path) {
    const items = requireArray(value == null ? [] : value, path);
    return items.map((item, index) => {
        const itemPath = `${path}/${index}`;
        requireObject(item, itemPath);
        assertAllowed(item, MCP_DIAGNOSTIC_FIELDS, itemPath);
        const code = requireString(item, 'code', itemPath, { max: 64 });
        const expectedSeverity = APP_ERROR_SEVERITY[code];
        if (!expectedSeverity) {
            throw invalid('SCHEMA_UNMAPPED_FIELD', itemPath + '/code', `unmapped App diagnostic code '${code}'`);
        }
        const message = requireString(item, 'message', itemPath, { max: 1_000_000 });
        const diagnosticPath = item.path == null ? null : optionalString(item, 'path', itemPath, 1024);
        const severity = requireString(item, 'severity', itemPath, { max: 16 });
        if (severity !== expectedSeverity) {
            throw invalid('SCHEMA_CONSISTENCY', itemPath + '/severity', `severity ${severity} != ${expectedSeverity}`);
        }
        const redCard = requireBoolean(item, 'redCard', itemPath);
        if (redCard !== (severity === 'RED_CARD')) {
            throw invalid('SCHEMA_CONSISTENCY', itemPath + '/redCard', 'redCard disagrees with severity');
        }
        const details = parseStringMap(item.details, itemPath + '/details');
        return { code, message, path: diagnosticPath, details, severity, redCard };
    });
}

/* ------------------------------------------------------------------ */
/* Adapter: tools/pack-check.mjs --json                               */
/* ------------------------------------------------------------------ */

const PACK_CHECK_ROOT_FIELDS = new Set([
    'tool', 'reference', 'note', 'generatedAt', 'node', 'selfTestMode', 'packages', 'summary'
]);
const PACK_CHECK_PACKAGE_FIELDS = new Set([
    'path', 'absolutePath', 'name', 'size', 'format', 'sha256', 'manifest', 'checks',
    'checksTruncated', 'counts', 'selfTests', 'logs', 'kv', 'kvTruncated', 'boundaries',
    'error', 'ok', 'exitCode'
]);
const PACK_CHECK_SELFTEST_FIELDS = new Set([
    'name', 'command', 'status', 'code', 'message', 'elapsedMs', 'dataJson', 'data'
]);
const PACK_CHECK_MANIFEST_FIELDS = new Set([
    'schemaVersion', 'id', 'name', 'version', 'versionCode', 'packLib', 'description', 'author',
    'capabilities', 'network', 'components', 'commands', 'mcpTools', 'apiRoutes', 'selfTests',
    'ttsEngines', 'hooks', 'ui'
]);

export function adaptPackCheck(text, options = {}) {
    const document = parseJsonText(text, 'pack-check JSON report');
    requireObject(document, '$');
    assertAllowed(document, PACK_CHECK_ROOT_FIELDS, '$');
    const tool = requireString(document, 'tool', '$', { max: 256 });
    const reference = optionalString(document, 'reference', '$', 256);
    const generatedAt = requireString(document, 'generatedAt', '$', { max: 64 });
    if (Number.isNaN(Date.parse(generatedAt))) {
        throw invalid('TIMESTAMP_INVALID', '$/generatedAt', 'generatedAt is not a parseable timestamp');
    }
    const nodeVersion = requireString(document, 'node', '$', { max: 64 });
    const selfTestMode = optionalString(document, 'selfTestMode', '$', 64);
    const packages = requireArray(document.packages, '$/packages');
    requireObject(document.summary, '$/summary');
    const packId = options.packId;
    if (!packId) throw invalid('BINDING_INCOMPLETE', '$', 'pack id is required to select exactly one package');

    const matching = packages.filter(item => item && item.manifest && item.manifest.id === packId);
    if (matching.length === 0) {
        throw invalid('PACKAGE_NOT_FOUND', '$/packages', `no package with manifest id '${packId}'`);
    }
    if (matching.length > 1) {
        throw invalid('PACKAGE_AMBIGUOUS', '$/packages', `multiple packages have manifest id '${packId}'`);
    }
    const report = matching[0];
    requireObject(report, '$/packages/0');
    assertAllowed(report, PACK_CHECK_PACKAGE_FIELDS, '$/packages/0');
    requireObject(report.manifest, '$/packages/0/manifest');
    assertAllowed(report.manifest, PACK_CHECK_MANIFEST_FIELDS, '$/packages/0/manifest');
    const artifactSha256 = requireSha256(report, 'sha256', '$/packages/0');
    const manifest = parsePackCheckManifest(report.manifest);
    const cases = parsePackCheckSelfTests(report.selfTests, manifest);

    return {
        sourceSchema: 'pack-check-json',
        environment: 'node-vm',
        identity: {
            source: 'pack-check-json',
            tool,
            reference,
            node: nodeVersion,
            selfTestMode,
            packagePath: requireString(report, 'path', '$/packages/0', { max: 4096 }),
            manifestId: manifest.id,
            artifactSha256,
            selfTestCommands: Object.fromEntries(manifest.selfTests.map(item => [item.name, item.command])),
            identitySource: 'report'
        },
        cases,
        rawPassed: null,
        rawOk: typeof report.ok === 'boolean' ? report.ok : null,
        derivedPassed: false,
        observational: {
            generatedAt,
            manifest: {
                id: manifest.id,
                version: manifest.version,
                selfTests: manifest.selfTests
            },
            counts: report.counts,
            boundaries: report.boundaries,
            packageError: report.error,
            metrics: null,
            metricsReason: 'TOOL_METRICS_UNAVAILABLE',
            caseElapsedMs: collectCaseElapsed(cases),
            evidenceFields: ['checks', 'logs', 'kv', 'boundaries', 'counts', 'manifest']
        },
        applied: buildTimeApplied([
            ['/generatedAt', 'time.iso-to-observational'],
            ...cases.map((item, index) => [`/packages/0/selfTests/${index}/elapsedMs`, 'time.elapsed-ms-to-null'])
        ])
    };
}

function parsePackCheckManifest(manifest) {
    const id = requireString(manifest, 'id', '$/packages/0/manifest', { max: 64 });
    const version = requireString(manifest, 'version', '$/packages/0/manifest', { max: 64 });
    const selfTests = requireArray(
        manifest.selfTests == null ? [] : manifest.selfTests,
        '$/packages/0/manifest/selfTests'
    ).map((item, index) => {
        const path = `$/packages/0/manifest/selfTests/${index}`;
        requireObject(item, path);
        return {
            name: requireString(item, 'name', path, { max: 256 }),
            command: requireString(item, 'command', path, { max: 256 })
        };
    });
    return { id, version, selfTests };
}

function parsePackCheckSelfTests(value, manifest) {
    const items = requireArray(value == null ? [] : value, '$/packages/0/selfTests');
    if (items.length > MAX_CASES) {
        throw invalid('SCHEMA_LIMIT', '$/packages/0/selfTests', `cases must not exceed ${MAX_CASES}`);
    }
    const manifestByName = new Map(manifest.selfTests.map(item => [item.name, item.command]));
    const seen = new Set();
    return items.map((item, index) => {
        const path = `$/packages/0/selfTests/${index}`;
        requireObject(item, path);
        assertAllowed(item, PACK_CHECK_SELFTEST_FIELDS, path);
        const name = requireString(item, 'name', path, { max: 256 });
        if (seen.has(name)) throw invalid('DUPLICATE_CASE_NAME', path + '/name', `duplicate case '${name}'`);
        seen.add(name);
        const command = requireString(item, 'command', path, { max: 256 });
        if (manifestByName.get(name) !== command) {
            throw invalid('SCHEMA_CONSISTENCY', path + '/command', 'self-test command disagrees with manifest');
        }
        const rawStatus = requireString(item, 'status', path, { max: 32 });
        const status = TOOL_STATUS_MAP[rawStatus];
        if (!status) throw invalid('SCHEMA_TYPE', path + '/status', `unknown tool self-test status '${rawStatus}'`);
        const code = optionalString(item, 'code', path, 256);
        const message = optionalString(item, 'message', path, 1_000_000);
        const elapsedMs = optionalNonNegativeInteger(item, 'elapsedMs', path);
        let data = null;
        let dataEncoding = 'none';
        if (typeof item.dataJson === 'string') {
            try {
                data = JSON.parse(item.dataJson);
                dataEncoding = 'json';
            } catch {
                data = item.dataJson;
                dataEncoding = 'raw';
            }
        } else if (Object.prototype.hasOwnProperty.call(item, 'data')) {
            data = item.data;
            dataEncoding = data === null ? 'none' : 'json';
        }
        return {
            name,
            command,
            status,
            code,
            message,
            data,
            dataEncoding,
            elapsedMs
        };
    });
}

/* ------------------------------------------------------------------ */
/* Diff engine                                                        */
/* ------------------------------------------------------------------ */

export function buildExchange({ left, right, corpus, binding }) {
    if (!corpus || !Array.isArray(corpus.cases) || corpus.cases.length === 0) {
        throw invalid('CORPUS_EMPTY', '$/cases', 'corpus must declare at least one case');
    }
    if (!binding) throw invalid('BINDING_INCOMPLETE', '$', 'binding is required');
    validateBindingAgainstCorpus(binding, corpus);
    requireSide(left, 'left');
    requireSide(right, 'right');
    validateSideAgainstBinding(left, 'left', binding);
    validateSideAgainstBinding(right, 'right', binding);

    const corpusByName = new Map(corpus.cases.map(item => [item.selfTestName, item]));
    const corpusIdentity = { corpusId: corpus.corpusId, corpusSha256: corpus.sha256 };
    const leftByName = indexSideCases(left, 'left', corpusByName);
    const rightByName = indexSideCases(right, 'right', corpusByName);

    const diffs = [];
    let comparableCases = 0;
    let matchedCases = 0;
    let environmentDifferences = 0;
    let missingCases = 0;
    let mismatchedCases = 0;

    const normalizedLeftCases = {};
    const normalizedRightCases = {};
    const applied = [];

    for (const side of [left, right]) {
        for (const entry of side.applied) {
            applied.push({ side: side === left ? 'left' : 'right', path: entry.path, rule: entry.rule });
        }
    }

    for (const caseDef of corpus.cases) {
        const leftCase = leftByName.get(caseDef.selfTestName) || null;
        const rightCase = rightByName.get(caseDef.selfTestName) || null;
        const leftEnv = leftCase ? matchesEnvironmentPolicy(caseDef, leftCase, left) : false;
        const rightEnv = rightCase ? matchesEnvironmentPolicy(caseDef, rightCase, right) : false;

        normalizedLeftCases[caseDef.id] = normalizeCase(caseDef, leftCase);
        normalizedRightCases[caseDef.id] = normalizeCase(caseDef, rightCase);

        const caseResult = compareCase({
            caseDef,
            leftCase,
            rightCase,
            leftEnv,
            rightEnv,
            leftEnvironment: left.environment,
            rightEnvironment: right.environment,
            corpusIdentity
        });
        diffs.push(...caseResult.diffs);
        if (caseResult.comparable) comparableCases += 1;
        if (caseResult.matched) matchedCases += 1;
        if (caseResult.environmentDifference) environmentDifferences += 1;
        if (caseResult.missing) missingCases += caseResult.missing;
        if (caseResult.mismatch) mismatchedCases += 1;
    }

    diffs.sort(compareDiffs);

    const equal = diffs.length === 0;
    const compatible = mismatchedCases === 0
        && missingCases === 0
        && comparableCases > 0
        && corpus.cases.length > 0
        && diffs.every(item => item.category === 'environment_difference');
    const allVerified = equal
        && environmentDifferences === 0
        && left.cases.every(item => item.status === 'PASS')
        && right.cases.every(item => item.status === 'PASS');
    const exitCode = compatible ? 0 : 1;
    const reasons = Array.from(new Set(diffs
        .filter(item => item.category !== 'environment_difference')
        .map(item => item.reasonCode)
        .concat(comparableCases === 0 ? ['EMPTY_COMPARISON_SURFACE'] : []))).sort();

    const rawAppPassed = firstNonNull([left.rawPassed, right.rawPassed]);
    const rawToolOk = firstNonNull([left.rawOk, right.rawOk]);

    const exchange = {
        schemaVersion: EXCHANGE_SCHEMA_VERSION,
        kind: EXCHANGE_KIND,
        corpus: {
            id: corpus.corpusId,
            sha256: corpus.sha256
        },
        subject: {
            packId: corpus.pack.id,
            artifactSha256: binding.artifact.sha256
        },
        left: {
            sourceSchema: left.sourceSchema,
            environment: left.environment,
            identity: left.identity,
            rawEvidenceSha256: left.rawEvidenceSha256
        },
        right: {
            sourceSchema: right.sourceSchema,
            environment: right.environment,
            identity: right.identity,
            rawEvidenceSha256: right.rawEvidenceSha256
        },
        normalization: {
            profile: 'pack-reference-v1',
            applied
        },
        normalized: {
            left: {
                sourceSchema: left.sourceSchema,
                environment: left.environment,
                identity: left.identity,
                cases: normalizedLeftCases
            },
            right: {
                sourceSchema: right.sourceSchema,
                environment: right.environment,
                identity: right.identity,
                cases: normalizedRightCases
            }
        },
        diffs,
        summary: {
            comparableCases,
            matchedCases,
            mismatches: mismatchedCases,
            environmentDifferences,
            missingCases,
            equal,
            compatible,
            allVerified,
            rawAppPassed,
            rawToolOk
        },
        verdict: {
            exitCode,
            reasons
        },
        observational: {
            generatedAt: new Date().toISOString(),
            left: left.observational,
            right: right.observational
        }
    };
    return { exchange, exitCode };
}

function requireSide(side, label) {
    requireObject(side, `$${label}`);
    if (!['app-selftest-codec', 'mcp-pack-json-report', 'pack-check-json'].includes(side.sourceSchema)) {
        throw invalid('SCHEMA_TYPE', `$${label}/sourceSchema`, `unsupported sourceSchema '${side.sourceSchema}'`);
    }
    if (side.environment !== 'app-rhino' && side.environment !== 'node-vm') {
        throw invalid('SCHEMA_TYPE', `$${label}/environment`, 'unsupported environment');
    }
    if (!Array.isArray(side.cases)) throw invalid('SCHEMA_TYPE', `$${label}/cases`, 'cases must be an array');
    if (typeof side.rawEvidenceSha256 !== 'string' || !/^[0-9a-f]{64}$/.test(side.rawEvidenceSha256)) {
        throw invalid('SCHEMA_TYPE', `$${label}/rawEvidenceSha256`, 'must be a lowercase hex SHA-256');
    }
}

function validateBindingAgainstCorpus(binding, corpus) {
    if (binding.corpus == null || binding.artifact == null || binding.app == null) {
        throw invalid('BINDING_INCOMPLETE', '$', 'binding must contain corpus, artifact and app');
    }
    if (binding.corpus.id !== corpus.corpusId) {
        throw invalid('CORPUS_ID_MISMATCH', '$/corpus/id', `binding corpus id '${binding.corpus.id}' != '${corpus.corpusId}'`);
    }
    if (binding.corpus.sha256 !== corpus.sha256) {
        throw invalid(
            'CORPUS_HASH_MISMATCH',
            '$/corpus/sha256',
            `binding corpus sha256 '${binding.corpus.sha256}' != computed '${corpus.sha256}'`
        );
    }
    if (binding.app.packId !== corpus.pack.id) {
        throw invalid('PACK_ID_MISMATCH', '$/app/packId', `binding pack id '${binding.app.packId}' != corpus '${corpus.pack.id}'`);
    }
}

function validateSideAgainstBinding(side, label, binding) {
    if (side.sourceSchema === 'pack-check-json') {
        if (side.identity.artifactSha256 !== binding.artifact.sha256) {
            throw invalid(
                'ARTIFACT_HASH_MISMATCH',
                `$${label}/identity/artifactSha256`,
                `tool report sha256 '${side.identity.artifactSha256}' != binding artifact '${binding.artifact.sha256}'`
            );
        }
        if (side.identity.manifestId !== binding.app.packId) {
            throw invalid('PACK_ID_MISMATCH', `$${label}/identity/manifestId`, 'tool manifest id != binding pack id');
        }
        return;
    }
    if (side.identity.packId !== binding.app.packId) {
        throw invalid('PACK_ID_MISMATCH', `$${label}/identity/packId`, 'App pack id != binding pack id');
    }
    if (side.identity.packRevision !== binding.app.revision) {
        throw invalid('APP_REF_MISMATCH', `$${label}/identity/packRevision`, 'App revision != binding revision');
    }
    if (side.identity.epoch !== binding.app.epoch) {
        throw invalid('APP_REF_MISMATCH', `$${label}/identity/epoch`, 'App epoch != binding epoch');
    }
    if (binding.app.runId != null && side.identity.runId !== binding.app.runId) {
        throw invalid('APP_REF_MISMATCH', `$${label}/identity/runId`, 'App runId != binding runId');
    }
}

function indexSideCases(side, label, corpusByName) {
    const byName = new Map();
    for (const item of side.cases) {
        if (byName.has(item.name)) {
            throw invalid('DUPLICATE_CASE_NAME', `$${label}/cases`, `duplicate case '${item.name}'`);
        }
        if (!corpusByName.has(item.name)) {
            throw invalid(
                'SCHEMA_UNMAPPED_CASE',
                `$${label}/cases`,
                `case '${item.name}' is not declared by the corpus`
            );
        }
        byName.set(item.name, item);
    }
    return byName;
}

function normalizeCase(caseDef, sideCase) {
    if (!sideCase) {
        return {
            name: caseDef.selfTestName,
            id: caseDef.id,
            operation: caseDef.operation,
            inputSha256: caseDef.inputSha256,
            identitySource: 'corpus-binding',
            status: 'UNKNOWN',
            code: null,
            data: null,
            dataEncoding: 'none',
            message: null,
            elapsedMs: null,
            present: false
        };
    }
    return {
        name: sideCase.name,
        id: caseDef.id,
        operation: caseDef.operation,
        inputSha256: caseDef.inputSha256,
        identitySource: 'corpus-binding',
        status: sideCase.status,
        code: sideCase.code,
        data: sideCase.data,
        dataEncoding: sideCase.dataEncoding,
        message: sideCase.message,
        elapsedMs: null,
        present: true
    };
}

function matchesEnvironmentPolicy(caseDef, sideCase, side) {
    const policy = caseDef.environmentPolicy;
    if (policy === 'deterministic') return false;
    if (side.environment !== policy.appliesTo) return false;
    if (sideCase.status !== policy.status) return false;
    if (sideCase.code !== policy.code) return false;
    if (!String(sideCase.message == null ? '' : sideCase.message).includes(policy.messageIncludes)) {
        return false;
    }
    return true;
}

function compareCase({ caseDef, leftCase, rightCase, leftEnv, rightEnv, corpusIdentity }) {
    const diffs = [];
    const casePointer = `/cases/${escapePointer(caseDef.id)}`;

    if (!leftCase || !rightCase) {
        const missingSides = !leftCase && !rightCase ? 'BOTH' : (!leftCase ? 'LEFT' : 'RIGHT');
        diffs.push({
            path: casePointer,
            category: 'missing',
            left: leftCase ? leftCase.status : null,
            right: rightCase ? rightCase.status : null,
            reasonCode: `MISSING_${missingSides}_CASE`
        });
        return {
            diffs,
            comparable: (leftCase && !leftEnv) || (rightCase && !rightEnv) ? true : false,
            matched: false,
            environmentDifference: false,
            missing: (leftCase ? 0 : 1) + (rightCase ? 0 : 1),
            mismatch: true
        };
    }

    let environmentDifference = false;
    if (leftEnv) {
        environmentDifference = true;
        diffs.push({
            path: casePointer + '/status',
            category: 'environment_difference',
            left: leftCase.status,
            right: rightCase.status,
            reasonCode: caseDef.environmentPolicy.reasonCode
        });
    }
    if (rightEnv) {
        environmentDifference = true;
        diffs.push({
            path: casePointer + '/status',
            category: 'environment_difference',
            left: leftCase.status,
            right: rightCase.status,
            reasonCode: caseDef.environmentPolicy.reasonCode
        });
    }

    const leftComparable = !leftEnv;
    const rightComparable = !rightEnv;
    const leftBad = leftComparable && leftCase.status !== 'PASS';
    const rightBad = rightComparable && rightCase.status !== 'PASS';
    let mismatch = false;
    if (leftBad || rightBad) {
        mismatch = true;
        diffs.push({
            path: casePointer + '/status',
            category: 'value_mismatch',
            left: leftCase.status,
            right: rightCase.status,
            reasonCode: leftBad && rightBad
                ? 'BOTH_STATUS_NOT_PASS'
                : (leftBad ? 'LEFT_STATUS_NOT_PASS' : 'RIGHT_STATUS_NOT_PASS')
        });
    }
    if (leftComparable && rightComparable) {
        if (leftCase.code !== rightCase.code) {
            mismatch = true;
            diffs.push({
                path: casePointer + '/code',
                category: 'value_mismatch',
                left: leftCase.code,
                right: rightCase.code,
                reasonCode: 'CODE_MISMATCH'
            });
        }
        if (leftCase.message !== rightCase.message) {
            mismatch = true;
            diffs.push({
                path: casePointer + '/message',
                category: 'value_mismatch',
                left: leftCase.message,
                right: rightCase.message,
                reasonCode: 'MESSAGE_MISMATCH'
            });
        }
    }

    const deviations = new Map();
    if (leftComparable && leftCase.status === 'PASS') {
        for (const item of collectDeviations(caseDef, leftCase.data, corpusIdentity)) {
            deviations.set(item.pointer, {
                ...(deviations.get(item.pointer) || {}),
                left: item,
                leftValue: item.value
            });
        }
    }
    if (rightComparable && rightCase.status === 'PASS') {
        for (const item of collectDeviations(caseDef, rightCase.data, corpusIdentity)) {
            deviations.set(item.pointer, {
                ...(deviations.get(item.pointer) || {}),
                right: item,
                rightValue: item.value
            });
        }
    }
    for (const [pointer, entry] of deviations) {
        mismatch = true;
        const leftDeviation = entry.left || null;
        const rightDeviation = entry.right || null;
        const categories = [leftDeviation, rightDeviation].filter(Boolean).map(item => item.category);
        const category = categories.includes('type_mismatch')
            ? 'type_mismatch'
            : (categories.includes('missing') ? 'missing' : 'value_mismatch');
        const reasons = [];
        if (leftDeviation) reasons.push('LEFT');
        if (rightDeviation) reasons.push('RIGHT');
        diffs.push({
            path: casePointer + '/data' + pointer,
            category,
            left: leftDeviation ? leftDeviation.value : (leftCase.status === 'PASS' ? valueAtPointer(leftCase.data, pointer) : null),
            right: rightDeviation ? rightDeviation.value : (rightCase.status === 'PASS' ? valueAtPointer(rightCase.data, pointer) : null),
            reasonCode: `${reasons.join('_AND_')}_EXPECTED_MISMATCH`
        });
    }

    const matched = leftComparable
        && rightComparable
        && !leftBad
        && !rightBad
        && !mismatch
        && deviations.size === 0;
    return {
        diffs,
        comparable: leftComparable || rightComparable,
        matched,
        environmentDifference,
        missing: 0,
        mismatch
    };
}

function collectDeviations(caseDef, data, corpusIdentity) {
    const deviations = [];
    if (data === null || typeof data !== 'object' || Array.isArray(data)) {
        deviations.push({
            pointer: '',
            category: 'type_mismatch',
            value: data
        });
        return deviations;
    }
    for (const key of Object.keys(data)) {
        if (!DATA_FIELDS.has(key)) {
            deviations.push({
                pointer: `/${escapePointer(key)}`,
                category: 'value_mismatch',
                value: data[key],
                unexpected: true
            });
        }
    }
    const expectedIdentity = {
        corpusId: corpusIdentity.corpusId,
        corpusSha256: corpusIdentity.corpusSha256,
        caseId: caseDef.id,
        inputSha256: caseDef.inputSha256,
        operation: caseDef.operation
    };
    for (const field of DATA_IDENTITY_FIELDS) {
        if (!Object.prototype.hasOwnProperty.call(data, field)) {
            deviations.push({ pointer: `/${field}`, category: 'missing', value: null });
            continue;
        }
        const actual = data[field];
        const expected = expectedIdentity[field];
        if (typeof actual !== typeof expected) {
            deviations.push({ pointer: `/${field}`, category: 'type_mismatch', value: actual });
        } else if (actual !== expected) {
            deviations.push({ pointer: `/${field}`, category: 'value_mismatch', value: actual });
        }
    }
    if (!Object.prototype.hasOwnProperty.call(data, 'result')) {
        deviations.push({ pointer: '/result', category: 'missing', value: null });
    } else {
        appendValueDeviations(deviations, data.result, caseDef.expected, '/result');
    }
    return deviations;
}

function appendValueDeviations(out, actual, expected, pointer) {
    if (out.length >= 100) return;
    if (actual === expected) return;
    if (typeof actual !== typeof expected) {
        out.push({ pointer, category: 'type_mismatch', value: actual });
        return;
    }
    if (Array.isArray(actual) || Array.isArray(expected)) {
        if (!Array.isArray(actual) || !Array.isArray(expected)) {
            out.push({ pointer, category: 'type_mismatch', value: actual });
            return;
        }
        if (actual.length !== expected.length) {
            out.push({ pointer, category: 'value_mismatch', value: actual });
            return;
        }
        for (let index = 0; index < actual.length; index++) {
            appendValueDeviations(out, actual[index], expected[index], `${pointer}/${index}`);
        }
        return;
    }
    if (actual !== null && expected !== null && typeof actual === 'object') {
        const keys = new Set([...Object.keys(actual), ...Object.keys(expected)]);
        for (const key of Array.from(keys).sort()) {
            if (!Object.prototype.hasOwnProperty.call(actual, key)) {
                out.push({ pointer: `${pointer}/${escapePointer(key)}`, category: 'missing', value: null });
            } else if (!Object.prototype.hasOwnProperty.call(expected, key)) {
                out.push({ pointer: `${pointer}/${escapePointer(key)}`, category: 'value_mismatch', value: actual[key] });
            } else {
                appendValueDeviations(out, actual[key], expected[key], `${pointer}/${escapePointer(key)}`);
            }
        }
        return;
    }
    out.push({ pointer, category: 'value_mismatch', value: actual });
}

function valueAtPointer(data, pointer) {
    if (!pointer) return data;
    const parts = pointer.split('/').slice(1).map(part => part.replace(/~1/g, '/').replace(/~0/g, '~'));
    let current = data;
    for (const part of parts) {
        if (current === null || typeof current !== 'object') return null;
        if (Array.isArray(current)) {
            const index = Number(part);
            if (!Number.isInteger(index) || index < 0 || index >= current.length) return null;
            current = current[index];
        } else {
            if (!Object.prototype.hasOwnProperty.call(current, part)) return null;
            current = current[part];
        }
    }
    return current;
}

function compareDiffs(left, right) {
    if (left.path !== right.path) return left.path < right.path ? -1 : 1;
    if (left.category !== right.category) return left.category < right.category ? -1 : 1;
    if (left.reasonCode !== right.reasonCode) return left.reasonCode < right.reasonCode ? -1 : 1;
    return 0;
}

function firstNonNull(values) {
    for (const value of values) {
        if (value !== null && value !== undefined) return value;
    }
    return null;
}

/* ------------------------------------------------------------------ */
/* Adapter dispatch and file-level helpers                            */
/* ------------------------------------------------------------------ */

export function adaptReportText(text, format, options = {}) {
    if (format === 'codec' || format === 'app-codec') return adaptAppCodec(text);
    if (format === 'mcp') return adaptMcpReport(text);
    if (format === 'pack-check') return adaptPackCheck(text, options);
    throw invalid('USAGE', '$', `unsupported format '${format}'`);
}

export function finishSide(side, rawText) {
    return { ...side, rawEvidenceSha256: sha256Hex(Buffer.from(rawText, 'utf8')) };
}