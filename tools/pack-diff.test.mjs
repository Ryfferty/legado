#!/usr/bin/env node
/*
 * SPDX-License-Identifier: GPL-3.0-only
 * Part of the Legado fork; see LICENSE in the repository root.
 * X1 cross-environment toolchain tests.
 *
 * Run with:
 *   node --test tools/pack-diff.test.mjs
 *
 * Coverage:
 *   - deterministic corpus/build artifacts (build-reference-vectors --check,
 *     independent node:crypto expected values, stale-input detection);
 *   - the generated pack actually runs under tools/pack-check (real node:vm)
 *     and under an App-like __packApi sandbox backed by node:crypto;
 *   - the three schema adapters, unknown-field rejection, time normalization,
 *     environment whitelists, missing/duplicate/mutated cases and exit codes;
 *   - the collector handshake against a loopback mock MCP server, including
 *     the "never persist the token" rule.
 *
 * The "App-like sandbox" below is a test double for the primitive surface, not
 * App evidence. Real App MCP collection is a later segment and is not claimed
 * here.
 */
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, writeFileSync, existsSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync, spawn } from 'node:child_process';
import http from 'node:http';
import * as vm from 'node:vm';
import { createHash, createHmac, createCipheriv, createDecipheriv } from 'node:crypto';
import {
    SchemaError,
    adaptAppCodec,
    adaptMcpReport,
    adaptPackCheck,
    buildExchange,
    finishSide,
    parseCorpusText,
    stableStringify
} from './pack-diff-core.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const REF_DIR = join(REPO, 'sample-packs', 'reference-vectors');
const REF_ZIP = join(REF_DIR, 'reference-vectors.zip');
const REF_VECTORS = join(REF_DIR, 'vectors.json');
const REF_MAIN = join(REF_DIR, 'main.js');
const BUILD_TOOL = join(HERE, 'build-reference-vectors.mjs');
const PACK_CHECK_TOOL = join(HERE, 'pack-check.mjs');
const DIFF_TOOL = join(HERE, 'pack-diff.mjs');
const COLLECTOR_TOOL = join(HERE, 'pack-cross-env.mjs');

const CORPUS_TEXT = readFileSync(REF_VECTORS, 'utf8');
const CORPUS = parseCorpusText(CORPUS_TEXT);
const ARTIFACT_SHA = sha256Hex(readFileSync(REF_ZIP));
const FIXED_ARTIFACT_SHA = 'a'.repeat(64);

/* ------------------------------------------------------------------ */
/* Helpers                                                            */
/* ------------------------------------------------------------------ */

function sha256Hex(bytes) {
    return createHash('sha256').update(bytes).digest('hex');
}

function runNode(args, options = {}) {
    return spawnSync(process.execPath, args, {
        cwd: options.cwd || REPO,
        encoding: 'utf8',
        maxBuffer: 64 * 1024 * 1024,
        env: { ...process.env, ...(options.env || {}) }
    });
}

function runNodeAsync(args, options = {}) {
    return new Promise((resolvePromise, rejectPromise) => {
        const child = spawn(process.execPath, args, {
            cwd: options.cwd || REPO,
            env: { ...process.env, ...(options.env || {}) }
        });
        let stdout = '';
        let stderr = '';
        child.stdout.on('data', chunk => { stdout += chunk; });
        child.stderr.on('data', chunk => { stderr += chunk; });
        child.on('error', rejectPromise);
        child.on('close', status => resolvePromise({ status, stdout, stderr }));
    });
}

function withTemp(fn) {
    const directory = mkdtempSync(join(tmpdir(), 'pack-diff-'));
    try {
        return fn(directory);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
}

function makeCorpus(cases, overrides = {}) {
    return {
        schemaVersion: 1,
        corpusId: 'test-corpus-v1',
        pack: {
            id: 'reference-vectors',
            name: 'Reference Vectors',
            version: '1.0.0',
            versionCode: 1,
            packLib: '>=1.0.0 <2.0.0',
            description: 'test',
            author: 'test'
        },
        cases,
        ...overrides
    };
}

function digestCase(id, { algorithm = 'SHA-256', encoding = 'utf8', value = 'abc', expected = '' } = {}) {
    return {
        id,
        selfTestName: id,
        operation: 'cryptoDigest',
        input: { algorithm, data: { encoding, value } },
        expected,
        resultEncoding: 'hex',
        environmentPolicy: 'deterministic',
        provenance: { source: 'test' }
    };
}

function deterministicResult(corpusCase) {
    return {
        corpusId: 'test-corpus-v1',
        corpusSha256: '0'.repeat(64),
        caseId: corpusCase.id,
        inputSha256: '1'.repeat(64),
        operation: corpusCase.operation,
        result: corpusCase.expected
    };
}

function resultFor(corpus, caseId, result) {
    const item = corpus.cases.find(entry => entry.id === caseId);
    return {
        corpusId: corpus.corpusId,
        corpusSha256: corpus.sha256,
        caseId: item.id,
        inputSha256: item.inputSha256,
        operation: item.operation,
        result
    };
}

function makeBinding(corpus, options = {}) {
    return {
        schemaVersion: 1,
        corpus: { id: corpus.corpusId, sha256: corpus.sha256 },
        artifact: {
            file: 'reference-vectors.zip',
            sha256: options.artifactSha || FIXED_ARTIFACT_SHA,
            size: 1234
        },
        app: {
            packId: corpus.pack.id,
            revision: options.revision || 'rev-1',
            epoch: options.epoch == null ? 1 : options.epoch,
            runId: options.runId || 'run-1'
        },
        mcp: null,
        note: 'test binding'
    };
}

function codecReport(corpus, results, options = {}) {
    return {
        runId: options.runId || 'run-1',
        packRef: {
            id: corpus.pack.id,
            revision: options.revision || 'rev-1',
            epoch: options.epoch == null ? 1 : options.epoch
        },
        startedAtEpochMs: options.startedAtEpochMs == null ? 1000 : options.startedAtEpochMs,
        finishedAtEpochMs: options.finishedAtEpochMs == null ? 2000 : options.finishedAtEpochMs,
        metrics: {
            elapsedMs: options.metricsElapsedMs == null ? 10 : options.metricsElapsedMs,
            workerCpuMs: null,
            networkBytesIn: 0,
            networkBytesOut: 0,
            logBytes: 0,
            notes: []
        },
        cases: corpus.cases.map((item, index) => {
            const status = options.statuses && options.statuses[item.id] ? options.statuses[item.id] : 'PASS';
            const message = options.messages && Object.prototype.hasOwnProperty.call(options.messages, item.id)
                ? options.messages[item.id]
                : null;
            const hasData = results && Object.prototype.hasOwnProperty.call(results, item.id);
            return {
                name: item.selfTestName,
                status,
                message,
                dataJson: hasData ? JSON.stringify(results[item.id]) : null,
                elapsedMs: (options.caseElapsedMs == null ? 1 : options.caseElapsedMs) + index
            };
        }),
        diagnostics: options.diagnostics || []
    };
}

function mcpReport(corpus, results, options = {}) {
    const cases = corpus.cases.map(item => {
        const status = options.statuses && options.statuses[item.id] ? options.statuses[item.id] : 'PASS';
        const hasData = results && Object.prototype.hasOwnProperty.call(results, item.id);
        return {
            name: item.selfTestName,
            status,
            message: options.messages && Object.prototype.hasOwnProperty.call(options.messages, item.id)
                ? options.messages[item.id]
                : null,
            data: hasData ? results[item.id] : null,
            elapsedMs: 1
        };
    });
    const diagnostics = options.diagnostics || [];
    const failedCases = cases
        .filter(item => item.status !== 'PASS' && item.status !== 'SKIP')
        .map(item => item.name);
    return {
        runId: options.runId || 'run-1',
        pack: {
            id: corpus.pack.id,
            revision: options.revision || 'rev-1',
            epoch: options.epoch == null ? 1 : options.epoch
        },
        startedAtEpochMs: 1000,
        finishedAtEpochMs: 2000,
        passed: options.passed == null
            ? cases.length > 0 && cases.every(item => item.status === 'PASS')
            : options.passed,
        cases,
        metrics: {
            elapsedMs: 10,
            workerCpuMs: null,
            networkBytesIn: 0,
            networkBytesOut: 0,
            logBytes: 0,
            notes: []
        },
        diagnostics,
        redCards: diagnostics.filter(item => item.severity === 'RED_CARD'),
        failedCases
    };
}

function mcpCallResult(report) {
    const envelope = { code: 'OK', data: report, message: null, isError: false };
    return {
        jsonrpc: '2.0',
        id: 2,
        result: {
            content: [{ type: 'text', text: JSON.stringify(envelope) }],
            structuredContent: envelope,
            isError: false
        }
    };
}

function packCheckDocument(corpus, results, options = {}) {
    const manifestSelfTests = corpus.cases.map(item => ({
        name: item.selfTestName,
        command: item.selfTestName,
        timeoutMs: 10000
    }));
    const selfTests = corpus.cases.map(item => {
        const status = options.statuses && options.statuses[item.id] ? options.statuses[item.id] : 'pass';
        const code = options.codes && Object.prototype.hasOwnProperty.call(options.codes, item.id)
            ? options.codes[item.id]
            : (status === 'pass' ? 'OK' : null);
        const message = options.messages && Object.prototype.hasOwnProperty.call(options.messages, item.id)
            ? options.messages[item.id]
            : null;
        const entry = {
            name: item.selfTestName,
            command: item.selfTestName,
            status,
            code,
            message,
            elapsedMs: 1
        };
        if (status === 'pass' && results && Object.prototype.hasOwnProperty.call(results, item.id)) {
            entry.dataJson = JSON.stringify(results[item.id]);
            entry.data = results[item.id];
        }
        return entry;
    });
    return {
        tool: 'tools/pack-check.mjs',
        reference: 'tools/pack-check.html',
        note: '',
        generatedAt: '2026-12-11T00:00:00.000Z',
        node: 'v24.11.1',
        selfTestMode: 'declared',
        packages: [{
            path: 'reference-vectors.zip',
            absolutePath: 'C:/tmp/reference-vectors.zip',
            name: 'reference-vectors.zip',
            size: 1234,
            format: 'zip',
            sha256: options.artifactSha || FIXED_ARTIFACT_SHA,
            manifest: {
                schemaVersion: 1,
                id: options.manifestId || corpus.pack.id,
                name: 'Reference Vectors',
                version: '1.0.0',
                versionCode: 1,
                packLib: '>=1.0.0 <2.0.0',
                description: '',
                author: '',
                capabilities: ['CRYPTO', 'SELF_TEST'],
                network: null,
                components: [],
                commands: [],
                mcpTools: [],
                apiRoutes: [],
                selfTests: manifestSelfTests,
                ttsEngines: [],
                hooks: [],
                ui: null
            },
            checks: [],
            checksTruncated: false,
            counts: { ok: 0, warn: 0, bad: 0, info: 0 },
            selfTests,
            logs: [],
            kv: [],
            kvTruncated: false,
            boundaries: {},
            error: null,
            ok: true,
            exitCode: 0
        }],
        summary: { total: 1, passed: 1, failed: 0, exitCode: 0 }
    };
}

function asAppCodecSide(corpus, report) {
    const text = JSON.stringify(report);
    return finishSide(adaptAppCodec(text), text);
}

function asMcpSide(response) {
    const text = JSON.stringify(response);
    return finishSide(adaptMcpReport(text), text);
}

function asToolSide(document, packId) {
    const text = JSON.stringify(document);
    return finishSide(adaptPackCheck(text, { packId: packId || document.packages[0].manifest.id }), text);
}

/* ------------------------------------------------------------------ */
/* App-like __packApi sandbox (test double, not App evidence)         */
/* ------------------------------------------------------------------ */

const DIGEST_MAP = { MD5: 'md5', 'SHA-1': 'sha1', 'SHA-256': 'sha256', 'SHA-384': 'sha384', 'SHA-512': 'sha512' };
const HMAC_MAP = { HmacMD5: 'md5', HmacSHA1: 'sha1', HmacSHA256: 'sha256', HmacSHA512: 'sha512' };

function cipherLike(encrypt, spec, keyBase64, ivBase64, dataBase64) {
    const parts = spec.trim().split('/');
    const mode = parts.length >= 2 ? parts[1].toUpperCase() : 'ECB';
    const padding = parts.length >= 3 ? parts[2].toUpperCase() : 'PKCS5PADDING';
    const key = Buffer.from(keyBase64, 'base64');
    const algorithm = `aes-${key.length * 8}-${mode.toLowerCase()}`;
    const iv = ivBase64 == null ? null : Buffer.from(ivBase64, 'base64');
    const cipher = encrypt
        ? createCipheriv(algorithm, key, iv)
        : createDecipheriv(algorithm, key, iv);
    if (padding === 'NOPADDING') cipher.setAutoPadding(false);
    return Buffer.concat([cipher.update(Buffer.from(dataBase64, 'base64')), cipher.final()]).toString('base64');
}

function appLikeApi() {
    return {
        cryptoDigest(algorithm, dataBase64) {
            const name = DIGEST_MAP[algorithm];
            if (!name) throw new Error('unsupported digest ' + algorithm);
            return createHash(name).update(Buffer.from(dataBase64, 'base64')).digest('base64');
        },
        cryptoHmac(algorithm, keyBase64, dataBase64) {
            const name = HMAC_MAP[algorithm];
            if (!name) throw new Error('unsupported hmac ' + algorithm);
            return createHmac(name, Buffer.from(keyBase64, 'base64'))
                .update(Buffer.from(dataBase64, 'base64'))
                .digest('base64');
        },
        cryptoCipher(spec, keyBase64, ivBase64, dataBase64) {
            return cipherLike(true, spec, keyBase64, ivBase64, dataBase64);
        },
        cryptoDecipher(spec, keyBase64, ivBase64, dataBase64) {
            return cipherLike(false, spec, keyBase64, ivBase64, dataBase64);
        }
    };
}

function loadReferenceExports() {
    const context = vm.createContext({ __packApi: appLikeApi() });
    vm.runInContext(readFileSync(REF_MAIN, 'utf8'), context, { filename: REF_MAIN, timeout: 5000 });
    if (!context.__packExports) throw new Error('main.js did not define __packExports');
    return context.__packExports;
}

function simulatedReferenceResults() {
    const exports = loadReferenceExports();
    const results = {};
    for (const item of CORPUS.cases) {
        results[item.id] = exports[item.id]();
    }
    return results;
}

/* ------------------------------------------------------------------ */
/* Tests: corpus and generated pack                                   */
/* ------------------------------------------------------------------ */

test('reference corpus artifacts are current and --check passes', () => {
    const result = runNode([BUILD_TOOL, '--check']);
    assert.equal(result.status, 0, result.stderr);
    const payload = JSON.parse(result.stdout);
    assert.equal(payload.ok, true);
    assert.equal(payload.corpusId, 'pack-reference-v1');
    assert.equal(payload.cases, 14);
    assert.equal(payload.artifactSha256, ARTIFACT_SHA);
    const artifact = JSON.parse(readFileSync(join(REF_DIR, 'artifact.json'), 'utf8'));
    assert.equal(artifact.sha256, ARTIFACT_SHA);
    assert.deepEqual(artifact.entries.map(item => item.name), ['pack.json', 'main.js']);
    assert.equal(artifact.entries[0].mtime, '2026-01-01T00:00:00Z');
});

test('--check rejects a corpus input changed without regeneration', () => {
    withTemp(directory => {
        for (const name of ['vectors.json', 'main.js', 'pack.json', 'reference-vectors.zip', 'artifact.json']) {
            writeFileSync(join(directory, name), readFileSync(join(REF_DIR, name)));
        }
        const vectors = JSON.parse(readFileSync(join(directory, 'vectors.json'), 'utf8'));
        vectors.corpusId = 'pack-reference-v1-mutated';
        writeFileSync(join(directory, 'vectors.json'), JSON.stringify(vectors, null, 2) + '\n');
        const result = runNode([BUILD_TOOL, '--check', '--dir', directory]);
        assert.equal(result.status, 1, 'expected stale exit 1, stderr=' + result.stderr);
        const payload = JSON.parse(result.stderr);
        assert.equal(payload.ok, false);
        assert.ok(payload.stale.some(item => item.file === 'main.js'));
        assert.ok(payload.stale.some(item => item.file === 'reference-vectors.zip'));
    });
});

test('--check rejects a frozen expected value that disagrees with node:crypto', () => {
    withTemp(directory => {
        for (const name of ['vectors.json', 'main.js', 'pack.json', 'reference-vectors.zip', 'artifact.json']) {
            writeFileSync(join(directory, name), readFileSync(join(REF_DIR, name)));
        }
        const vectors = JSON.parse(readFileSync(join(directory, 'vectors.json'), 'utf8'));
        vectors.cases[0].expected = '00'.repeat(32);
        writeFileSync(join(directory, 'vectors.json'), JSON.stringify(vectors, null, 2) + '\n');
        const result = runNode([BUILD_TOOL, '--check', '--dir', directory]);
        assert.equal(result.status, 2, 'expected corpus exit 2, stderr=' + result.stderr);
        assert.match(result.stderr, /does not match independent node:crypto result/);
    });
});

test('the generated pack passes tools/pack-check with twelve passes and two declared decipher unverified cases', () => {
    const result = runNode([PACK_CHECK_TOOL, '--json', REF_ZIP]);
    assert.equal(result.status, 0, result.stderr);
    const payload = JSON.parse(result.stdout);
    assert.equal(payload.summary.exitCode, 0);
    const pkg = payload.packages[0];
    assert.equal(pkg.ok, true);
    assert.equal(pkg.manifest.id, 'reference-vectors');
    const statuses = new Map(pkg.selfTests.map(item => [item.name, item]));
    assert.equal(statuses.size, 14);
    for (const item of CORPUS.cases) {
        const actual = statuses.get(item.selfTestName);
        assert.ok(actual, 'missing tool self-test ' + item.selfTestName);
        if (item.environmentPolicy === 'deterministic') {
            assert.equal(actual.status, 'pass', item.selfTestName + ' should pass in node:vm');
            assert.equal(actual.code, 'OK');
        } else {
            assert.equal(actual.status, 'unverified', item.selfTestName + ' should be unverified');
            assert.equal(actual.code, 'CRYPTO_UNSUPPORTED');
            assert.match(actual.message, /未实现/);
            assert.equal(actual.dataJson, undefined);
        }
    }
});

test('the generated main.js recomputes every expected vector in an App-like __packApi sandbox', () => {
    const exports = loadReferenceExports();
    for (const item of CORPUS.cases) {
        const output = exports[item.id]();
        assert.equal(output.corpusId, 'pack-reference-v1', item.id);
        assert.equal(output.corpusSha256, CORPUS.sha256, item.id);
        assert.equal(output.caseId, item.id, item.id);
        assert.equal(output.operation, item.operation, item.id);
        assert.equal(output.inputSha256, item.inputSha256, item.id);
        assert.equal(output.result, item.expected, item.id);
    }
});

/* ------------------------------------------------------------------ */
/* Tests: adapters                                                    */
/* ------------------------------------------------------------------ */

test('app codec adapter maps object/scalar/null/broken dataJson without guessing', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'x' })])));
    const report = {
        runId: 'run-1',
        packRef: { id: corpus.pack.id, revision: 'rev-1', epoch: 1 },
        startedAtEpochMs: 1,
        finishedAtEpochMs: 2,
        metrics: {
            elapsedMs: 1, workerCpuMs: null, networkBytesIn: 0, networkBytesOut: 0, logBytes: 0, notes: []
        },
        cases: [
            { name: 'object', status: 'PASS', message: null, dataJson: '{"x":1}', elapsedMs: 1 },
            { name: 'scalar', status: 'PASS', message: null, dataJson: '"hello"', elapsedMs: 1 },
            { name: 'null', status: 'PASS', message: null, dataJson: null, elapsedMs: 1 },
            { name: 'broken', status: 'PASS', message: null, dataJson: '{broken', elapsedMs: 1 },
            { name: 'failed', status: 'ERROR', message: 'boom', dataJson: null, elapsedMs: 1 }
        ],
        diagnostics: [{ code: 'TIMEOUT', message: 'timed out' }]
    };
    const side = adaptAppCodec(JSON.stringify(report));
    const byName = new Map(side.cases.map(item => [item.name, item]));
    assert.deepEqual(byName.get('object').data, { x: 1 });
    assert.equal(byName.get('object').dataEncoding, 'json');
    assert.equal(byName.get('scalar').data, 'hello');
    assert.equal(byName.get('scalar').dataEncoding, 'json');
    assert.equal(byName.get('null').data, null);
    assert.equal(byName.get('null').dataEncoding, 'none');
    assert.equal(byName.get('broken').data, '{broken');
    assert.equal(byName.get('broken').dataEncoding, 'raw');
    assert.equal(byName.get('object').code, 'OK');
    assert.equal(byName.get('failed').code, 'TIMEOUT', 'single failure may bind the unambiguous diagnostic');
    assert.equal(side.rawPassed, false);
    assert.equal(side.derivedPassed, true);
    assert.ok(side.applied.some(item => item.path === '/startedAtEpochMs'));
    assert.ok(side.applied.some(item => item.path === '/cases/0/elapsedMs'));
});

test('mcp adapter requires text/structuredContent/isError agreement and never reparses string data', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'x' })])));
    const results = { one: deterministicResult(corpus.cases[0]) };
    const report = mcpReport(corpus, results);
    report.cases[0].data = '{"looks":"parsed"}';
    const response = mcpCallResult(report);
    const side = adaptMcpReport(JSON.stringify(response));
    assert.equal(side.cases[0].dataEncoding, 'raw');
    assert.equal(side.cases[0].data, '{"looks":"parsed"}');

    const tampered = JSON.parse(JSON.stringify(response));
    tampered.result.structuredContent.message = 'tampered';
    assert.throws(
        () => adaptMcpReport(JSON.stringify(tampered)),
        error => error instanceof SchemaError && error.code === 'SCHEMA_CONSISTENCY'
    );

    const wrongError = JSON.parse(JSON.stringify(response));
    wrongError.result.isError = true;
    assert.throws(
        () => adaptMcpReport(JSON.stringify(wrongError)),
        error => error instanceof SchemaError && error.code === 'SCHEMA_CONSISTENCY'
    );
});

test('pack-check adapter selects exactly one package and preserves unverified/skip statuses', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([
        digestCase('pass-one', { expected: 'x' }),
        digestCase('unverified-one', { expected: 'x' }),
        digestCase('skip-one', { expected: 'x' })
    ])));
    const document = packCheckDocument(corpus, {}, {
        statuses: { 'pass-one': 'pass', 'unverified-one': 'unverified', 'skip-one': 'skip' },
        codes: { 'unverified-one': 'CRYPTO_UNSUPPORTED' }
    });
    const side = adaptPackCheck(JSON.stringify(document), { packId: corpus.pack.id });
    const byName = new Map(side.cases.map(item => [item.name, item]));
    assert.equal(byName.get('pass-one').status, 'PASS');
    assert.equal(byName.get('unverified-one').status, 'UNVERIFIED');
    assert.equal(byName.get('skip-one').status, 'SKIP');
    assert.notEqual(byName.get('skip-one').status, 'PASS');

    const ambiguous = JSON.parse(JSON.stringify(document));
    ambiguous.packages.push(JSON.parse(JSON.stringify(ambiguous.packages[0])));
    assert.throws(
        () => adaptPackCheck(JSON.stringify(ambiguous), { packId: corpus.pack.id }),
        error => error instanceof SchemaError && error.code === 'PACKAGE_AMBIGUOUS'
    );
    const missing = JSON.parse(JSON.stringify(document));
    missing.packages[0].manifest.id = 'other-pack';
    assert.throws(
        () => adaptPackCheck(JSON.stringify(missing), { packId: corpus.pack.id }),
        error => error instanceof SchemaError && error.code === 'PACKAGE_NOT_FOUND'
    );
});

test('unknown schema fields fail with SCHEMA_UNMAPPED_FIELD', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'x' })])));
    const report = {
        runId: 'run-1',
        packRef: { id: corpus.pack.id, revision: 'rev-1', epoch: 1 },
        startedAtEpochMs: 1,
        finishedAtEpochMs: 2,
        metrics: {
            elapsedMs: 1, workerCpuMs: null, networkBytesIn: 0, networkBytesOut: 0, logBytes: 0, notes: []
        },
        cases: [{ name: 'one', status: 'PASS', message: null, dataJson: null, elapsedMs: 1 }],
        diagnostics: [],
        extra: true
    };
    assert.throws(
        () => adaptAppCodec(JSON.stringify(report)),
        error => error instanceof SchemaError
            && error.code === 'SCHEMA_UNMAPPED_FIELD'
            && error.path === '$/extra'
    );
    const caseExtra = JSON.parse(JSON.stringify(report));
    delete caseExtra.extra;
    caseExtra.cases[0].mystery = 1;
    assert.throws(
        () => adaptAppCodec(JSON.stringify(caseExtra)),
        error => error instanceof SchemaError && error.code === 'SCHEMA_UNMAPPED_FIELD'
    );
});

/* ------------------------------------------------------------------ */
/* Tests: normalization and diff semantics                            */
/* ------------------------------------------------------------------ */

test('only declared time paths are normalized and time-only differences compare equal', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'abc' })])));
    const results = { one: resultFor(corpus, 'one', 'abc') };
    const left = asAppCodecSide(corpus, codecReport(corpus, results, { startedAtEpochMs: 1, finishedAtEpochMs: 2, metricsElapsedMs: 3 }));
    const right = asAppCodecSide(corpus, codecReport(corpus, results, { startedAtEpochMs: 100, finishedAtEpochMs: 200, metricsElapsedMs: 300, caseElapsedMs: 50 }));
    const binding = makeBinding(corpus);
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding });
    assert.equal(exitCode, 0);
    assert.equal(exchange.summary.equal, true);
    assert.equal(exchange.summary.compatible, true);
    assert.equal(exchange.summary.allVerified, true);
    assert.deepEqual(exchange.diffs, []);
    assert.equal(exchange.normalized.left.cases.one.elapsedMs, null);
    assert.ok(exchange.normalization.applied.some(item => item.side === 'left' && item.path === '/startedAtEpochMs'));
    assert.ok(exchange.normalization.applied.some(item => item.side === 'right' && item.path === '/cases/0/elapsedMs'));
});

test('business fields that look like time are still compared', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'abc' })])));
    const leftResult = { ...resultFor(corpus, 'one', 'abc'), timestamp: 1000 };
    const rightResult = { ...resultFor(corpus, 'one', 'abc'), timestamp: 2000 };
    const left = asAppCodecSide(corpus, codecReport(corpus, { one: leftResult }, {
        messages: { one: '耗时 1000ms' }
    }));
    const right = asAppCodecSide(corpus, codecReport(corpus, { one: rightResult }, {
        messages: { one: '耗时 2000ms' }
    }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    const timestampDiff = exchange.diffs.find(item => item.path === '/cases/one/data/timestamp');
    assert.ok(timestampDiff, JSON.stringify(exchange.diffs));
    assert.equal(timestampDiff.category, 'value_mismatch');
    assert.equal(timestampDiff.left, 1000);
    assert.equal(timestampDiff.right, 2000);
    const messageDiff = exchange.diffs.find(item => item.path === '/cases/one/message');
    assert.ok(messageDiff);
    assert.equal(messageDiff.reasonCode, 'MESSAGE_MISMATCH');
});

test('a missing case is reported as missing and exits 1', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([
        digestCase('one', { expected: 'abc' }),
        digestCase('two', { expected: 'def' })
    ])));
    const results = {
        one: resultFor(corpus, 'one', 'abc'),
        two: resultFor(corpus, 'two', 'def')
    };
    const left = asAppCodecSide(corpus, codecReport(corpus, results));
    const rightReport = codecReport(corpus, { one: results.one });
    rightReport.cases = rightReport.cases.filter(item => item.name === 'one');
    const right = asAppCodecSide(corpus, rightReport);
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    assert.equal(exchange.summary.missingCases, 1);
    const diff = exchange.diffs.find(item => item.path === '/cases/two');
    assert.ok(diff);
    assert.equal(diff.category, 'missing');
    assert.equal(diff.reasonCode, 'MISSING_RIGHT_CASE');
});

test('a mutated cipher result points at the exact case data result path', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'abc' })])));
    const left = asAppCodecSide(corpus, codecReport(corpus, { one: resultFor(corpus, 'one', 'abc') }));
    const right = asAppCodecSide(corpus, codecReport(corpus, { one: resultFor(corpus, 'one', 'abd') }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    const diff = exchange.diffs.find(item => item.path === '/cases/one/data/result');
    assert.ok(diff);
    assert.equal(diff.category, 'value_mismatch');
    assert.equal(diff.left, 'abc');
    assert.equal(diff.right, 'abd');
    assert.equal(diff.reasonCode, 'RIGHT_EXPECTED_MISMATCH');
});

test('declared decipher limitation yields environment_difference, exit 0, allVerified false', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([
        digestCase('digest-one', { expected: 'abc' }),
        {
            id: 'decipher-one',
            selfTestName: 'decipher-one',
            operation: 'cryptoDecipher',
            input: { spec: 'AES/CBC/NoPadding', key: { encoding: 'hex', value: '00'.repeat(16) }, iv: { encoding: 'hex', value: '00'.repeat(16) }, data: { encoding: 'hex', value: '00'.repeat(16) } },
            expected: 'plain',
            resultEncoding: 'base64',
            environmentPolicy: {
                kind: 'tool-decipher-not-implemented',
                appliesTo: 'node-vm',
                status: 'UNVERIFIED',
                code: 'CRYPTO_UNSUPPORTED',
                messageIncludes: '未实现',
                reasonCode: 'TOOL_DECIPHER_NOT_IMPLEMENTED'
            },
            provenance: { source: 'test' }
        }
    ])));
    const results = {
        'digest-one': resultFor(corpus, 'digest-one', 'abc'),
        'decipher-one': resultFor(corpus, 'decipher-one', 'plain')
    };
    const left = asAppCodecSide(corpus, codecReport(corpus, results));
    const right = asToolSide(packCheckDocument(corpus, results, {
        statuses: { 'digest-one': 'pass', 'decipher-one': 'unverified' },
        codes: { 'digest-one': 'OK', 'decipher-one': 'CRYPTO_UNSUPPORTED' },
        messages: { 'decipher-one': '本工具未实现解密，须在 App 验证' }
    }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 0, JSON.stringify(exchange.diffs));
    assert.equal(exchange.summary.compatible, true);
    assert.equal(exchange.summary.allVerified, false);
    assert.equal(exchange.summary.environmentDifferences, 1);
    assert.equal(exchange.summary.matchedCases, 1);
    assert.equal(exchange.diffs.length, 1);
    assert.equal(exchange.diffs[0].category, 'environment_difference');
    assert.equal(exchange.diffs[0].path, '/cases/decipher-one/status');
    assert.equal(exchange.diffs[0].reasonCode, 'TOOL_DECIPHER_NOT_IMPLEMENTED');
    assert.equal(exchange.normalized.right.cases['decipher-one'].status, 'UNVERIFIED');

    const wrongCode = asToolSide(packCheckDocument(corpus, results, {
        statuses: { 'digest-one': 'pass', 'decipher-one': 'unverified' },
        codes: { 'digest-one': 'OK', 'decipher-one': 'SOMETHING_ELSE' },
        messages: { 'decipher-one': '本工具未实现解密，须在 App 验证' }
    }));
    const retry = buildExchange({ left, right: wrongCode, corpus, binding: makeBinding(corpus) });
    assert.equal(retry.exitCode, 1, 'a non-matching unverified code must fail, not become an environment exemption');
});

test('an App error is not excused by a tool environment annotation', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([
        digestCase('digest-one', { expected: 'abc' }),
        {
            id: 'decipher-one',
            selfTestName: 'decipher-one',
            operation: 'cryptoDecipher',
            input: { spec: 'AES/CBC/NoPadding', key: { encoding: 'hex', value: '00'.repeat(16) }, iv: { encoding: 'hex', value: '00'.repeat(16) }, data: { encoding: 'hex', value: '00'.repeat(16) } },
            expected: 'plain',
            resultEncoding: 'base64',
            environmentPolicy: {
                kind: 'tool-decipher-not-implemented',
                appliesTo: 'node-vm',
                status: 'UNVERIFIED',
                code: 'CRYPTO_UNSUPPORTED',
                messageIncludes: '未实现',
                reasonCode: 'TOOL_DECIPHER_NOT_IMPLEMENTED'
            },
            provenance: { source: 'test' }
        }
    ])));
    const results = { 'digest-one': resultFor(corpus, 'digest-one', 'abc') };
    const left = asAppCodecSide(corpus, codecReport(corpus, results, {
        statuses: { 'decipher-one': 'ERROR' }
    }));
    const right = asToolSide(packCheckDocument(corpus, results, {
        statuses: { 'digest-one': 'pass', 'decipher-one': 'unverified' },
        codes: { 'digest-one': 'OK', 'decipher-one': 'CRYPTO_UNSUPPORTED' },
        messages: { 'decipher-one': '本工具未实现解密，须在 App 验证' }
    }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    assert.ok(exchange.diffs.some(item => item.reasonCode === 'LEFT_STATUS_NOT_PASS'));
    assert.equal(exchange.summary.environmentDifferences, 1);
});

test('both sides agreeing on a wrong expected value still fails', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'right' })])));
    const left = asAppCodecSide(corpus, codecReport(corpus, { one: resultFor(corpus, 'one', 'wrong') }));
    const right = asAppCodecSide(corpus, codecReport(corpus, { one: resultFor(corpus, 'one', 'wrong') }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    const diff = exchange.diffs.find(item => item.path === '/cases/one/data/result');
    assert.ok(diff);
    assert.equal(diff.reasonCode, 'LEFT_AND_RIGHT_EXPECTED_MISMATCH');
    assert.equal(diff.left, 'wrong');
    assert.equal(diff.right, 'wrong');
});

test('corpus hash, artifact hash and package identity mismatches exit 2', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'abc' })])));
    const results = { one: resultFor(corpus, 'one', 'abc') };
    const left = asAppCodecSide(corpus, codecReport(corpus, results));

    const badCorpus = makeBinding(corpus);
    badCorpus.corpus.sha256 = 'f'.repeat(64);
    assert.throws(
        () => buildExchange({ left, right: left, corpus, binding: badCorpus }),
        error => error instanceof SchemaError && error.code === 'CORPUS_HASH_MISMATCH'
    );

    const toolDocument = packCheckDocument(corpus, results, { artifactSha: 'b'.repeat(64) });
    const right = asToolSide(toolDocument);
    const badArtifact = makeBinding(corpus);
    assert.throws(
        () => buildExchange({ left, right, corpus, binding: badArtifact }),
        error => error instanceof SchemaError && error.code === 'ARTIFACT_HASH_MISMATCH'
    );

    const wrongPack = packCheckDocument(corpus, results, { manifestId: 'other-pack' });
    const binding = makeBinding(corpus);
    assert.throws(
        () => asToolSide(wrongPack, corpus.pack.id),
        error => error instanceof SchemaError && error.code === 'PACKAGE_NOT_FOUND'
    );
});

test('an empty comparison surface cannot exit 0', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([
        digestCase('one', { expected: 'abc' }),
        digestCase('two', { expected: 'def' })
    ])));
    const emptyReport = codecReport(corpus, {});
    emptyReport.cases = [];
    const left = asAppCodecSide(corpus, emptyReport);
    const right = asAppCodecSide(corpus, JSON.parse(JSON.stringify(emptyReport)));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 1);
    assert.equal(exchange.summary.comparableCases, 0);
    assert.equal(exchange.summary.missingCases, 4);
    assert.equal(exchange.summary.compatible, false);
    assert.ok(exchange.verdict.reasons.includes('EMPTY_COMPARISON_SURFACE'));
    assert.ok(exchange.verdict.reasons.includes('MISSING_BOTH_CASE'));
});

test('repeated runs produce identical canonical output outside the observational area', () => {
    const corpus = parseCorpusText(JSON.stringify(makeCorpus([digestCase('one', { expected: 'abc' })])));
    const results = { one: resultFor(corpus, 'one', 'abc') };
    const left = asAppCodecSide(corpus, codecReport(corpus, results));
    const right = asAppCodecSide(corpus, codecReport(corpus, results));
    const binding = makeBinding(corpus);
    const first = buildExchange({ left, right, corpus, binding }).exchange;
    const second = buildExchange({ left, right, corpus, binding }).exchange;
    delete first.observational;
    delete second.observational;
    assert.equal(stableStringify(first), stableStringify(second));
});

test('duplicate corpus case ids are rejected', () => {
    const corpus = makeCorpus([
        digestCase('one', { expected: 'abc' }),
        digestCase('one', { expected: 'def' })
    ]);
    assert.throws(
        () => parseCorpusText(JSON.stringify(corpus)),
        error => error instanceof SchemaError && error.code === 'DUPLICATE_CASE_ID'
    );
});

/* ------------------------------------------------------------------ */
/* Tests: collector                                                   */
/* ------------------------------------------------------------------ */

function startMockMcpServer({ token, selftestReport, reportReport }) {
    const requests = [];
    const server = http.createServer((request, response) => {
        const chunks = [];
        request.on('data', chunk => chunks.push(chunk));
        request.on('end', () => {
            if (request.headers['x-legado-token'] !== token) {
                response.writeHead(401, { 'content-type': 'application/json' });
                response.end(JSON.stringify({ error: 'unauthorized' }));
                return;
            }
            let body = null;
            try {
                body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
            } catch {
                response.writeHead(400);
                response.end();
                return;
            }
            requests.push(body);
            if (body.method === 'initialize') {
                response.writeHead(200, {
                    'content-type': 'application/json',
                    'mcp-session-id': 'test-session'
                });
                response.end(JSON.stringify({
                    jsonrpc: '2.0',
                    id: body.id,
                    result: {
                        protocolVersion: '2025-03-26',
                        capabilities: {},
                        serverInfo: { name: 'mock', version: '1.0.0' }
                    }
                }));
                return;
            }
            if (body.method === 'notifications/initialized') {
                response.writeHead(202);
                response.end();
                return;
            }
            if (body.method === 'tools/call') {
                const report = body.params.name === 'pack_selftest' ? selftestReport : reportReport;
                const envelope = { code: 'OK', data: report, message: null, isError: false };
                const result = {
                    content: [{ type: 'text', text: JSON.stringify(envelope) }],
                    structuredContent: envelope,
                    isError: false
                };
                response.writeHead(200, { 'content-type': 'application/json' });
                response.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result }));
                return;
            }
            response.writeHead(200, { 'content-type': 'application/json' });
            response.end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result: {} }));
        });
    });
    return new Promise((resolvePromise, rejectPromise) => {
        server.on('error', rejectPromise);
        server.listen(0, '127.0.0.1', () => {
            resolvePromise({
                server,
                requests,
                port: server.address().port
            });
        });
    });
}

test('collector performs the MCP handshake against a loopback mock and never writes the token', async () => {
    const token = 'batch8-test-token-sentinel-7f3a9c';
    const results = simulatedReferenceResults();
    const report = mcpReport(CORPUS, results, { revision: 'rev-collector', epoch: 7, runId: 'run-collector' });
    const mock = await startMockMcpServer({ token, selftestReport: report, reportReport: report });
    const directory = mkdtempSync(join(tmpdir(), 'pack-collector-'));
    try {
        const result = await runNodeAsync([
            COLLECTOR_TOOL,
            '--pack-id', 'reference-vectors',
            '--artifact', REF_ZIP,
            '--corpus', REF_VECTORS,
            '--out-dir', directory,
            '--port', String(mock.port)
        ], { env: { LEGADO_TOKEN: token } });
        assert.equal(result.status, 0, result.stderr);
        const payload = JSON.parse(result.stdout);
        assert.equal(payload.ok, true);
        assert.equal(payload.app.packId, 'reference-vectors');
        assert.equal(payload.app.runId, 'run-collector');
        assert.equal(payload.cases.length, 14);
        assert.equal(payload.artifactSha256, ARTIFACT_SHA);
        assert.equal(payload.corpusSha256, CORPUS.sha256);

        const files = ['app-selftest-call.json', 'app-selftest-report-call.json', 'binding.json', 'mcp-transcript.json'];
        for (const name of files) {
            const path = join(directory, name);
            assert.ok(existsSync(path), name + ' was not written');
            const text = readFileSync(path, 'utf8');
            assert.ok(!text.includes(token), name + ' leaked the token');
            assert.ok(!/x-legado-token/i.test(text), name + ' leaked an HTTP header');
            assert.ok(!text.includes('test-session'), name + ' leaked the MCP session id');
        }
        const binding = JSON.parse(readFileSync(join(directory, 'binding.json'), 'utf8'));
        assert.equal(binding.artifact.sha256, ARTIFACT_SHA);
        assert.equal(binding.corpus.sha256, CORPUS.sha256);
        assert.equal(binding.app.runId, 'run-collector');
        assert.equal(binding.mcp.protocolVersion, '2025-03-26');
        const transcript = JSON.parse(readFileSync(join(directory, 'mcp-transcript.json'), 'utf8'));
        assert.equal(transcript.token, '<not recorded>');
        assert.equal(transcript.exchanges.length, 4);
        assert.deepEqual(transcript.exchanges.map(item => item.request.method), [
            'initialize', 'notifications/initialized', 'tools/call', 'tools/call'
        ]);
        assert.deepEqual(mock.requests.map(item => item.method), [
            'initialize', 'notifications/initialized', 'tools/call', 'tools/call'
        ]);
    } finally {
        await new Promise(resolvePromise => mock.server.close(resolvePromise));
        rmSync(directory, { recursive: true, force: true });
    }
});

test('collector rejects a missing token with exit 2', () => {
    withTemp(directory => {
        const result = runNode([
            COLLECTOR_TOOL,
            '--pack-id', 'reference-vectors',
            '--artifact', REF_ZIP,
            '--corpus', REF_VECTORS,
            '--out-dir', directory
        ], { env: { LEGADO_TOKEN: '' } });
        assert.equal(result.status, 2, result.stderr);
        assert.match(result.stderr, /TOKEN_MISSING/);
    });
});

/* ------------------------------------------------------------------ */
/* Tests: real toolchain dry runs                                     */
/* ------------------------------------------------------------------ */

function writeIntegrationFixtures(directory, format) {
    const results = simulatedReferenceResults();
    const report = format === 'mcp'
        ? mcpCallResult(mcpReport(CORPUS, results, { revision: 'rev-1', epoch: 1, runId: 'run-1' }))
        : codecReport(CORPUS, results, { revision: 'rev-1', epoch: 1, runId: 'run-1' });
    writeFileSync(join(directory, 'left.json'), JSON.stringify(report, null, 2) + '\n');
    writeFileSync(join(directory, 'corpus.json'), CORPUS_TEXT);
    writeFileSync(join(directory, 'binding.json'), JSON.stringify(makeBinding(CORPUS, {
        artifactSha: ARTIFACT_SHA,
        revision: 'rev-1',
        epoch: 1,
        runId: 'run-1'
    }), null, 2) + '\n');
    const tool = runNode([PACK_CHECK_TOOL, '--json', REF_ZIP]);
    assert.equal(tool.status, 0, tool.stderr);
    writeFileSync(join(directory, 'right.json'), tool.stdout);
    return { results, report };
}

test('real simulated-App codec report versus real pack-check exits 0 with two environment differences', () => {
    withTemp(directory => {
        writeIntegrationFixtures(directory, 'codec');
        const out = join(directory, 'diff.json');
        const result = runNode([
            DIFF_TOOL,
            '--left', join(directory, 'left.json'),
            '--left-format', 'codec',
            '--right', join(directory, 'right.json'),
            '--right-format', 'pack-check',
            '--corpus', join(directory, 'corpus.json'),
            '--binding', join(directory, 'binding.json'),
            '--out', out
        ]);
        assert.equal(result.status, 0, result.stderr || result.stdout);
        const diff = JSON.parse(readFileSync(out, 'utf8'));
        assert.equal(diff.summary.comparableCases, 14);
        assert.equal(diff.summary.matchedCases, 12);
        assert.equal(diff.summary.mismatches, 0);
        assert.equal(diff.summary.environmentDifferences, 2);
        assert.equal(diff.summary.missingCases, 0);
        assert.equal(diff.summary.equal, false);
        assert.equal(diff.summary.compatible, true);
        assert.equal(diff.summary.allVerified, false);
        assert.equal(diff.summary.rawAppPassed, true);
        assert.equal(diff.summary.rawToolOk, true);
        assert.equal(diff.verdict.exitCode, 0);
        assert.equal(diff.diffs.length, 2);
        for (const entry of diff.diffs) {
            assert.equal(entry.category, 'environment_difference');
            assert.equal(entry.reasonCode, 'TOOL_DECIPHER_NOT_IMPLEMENTED');
            assert.ok([
                '/cases/nist-aes128-cbc-decipher-block/status',
                '/cases/legacy-aes-cbc-pkcs5-decipher/status'
            ].includes(entry.path));
        }
        assert.deepEqual(
            diff.diffs.map(item => item.path).sort(),
            ['/cases/legacy-aes-cbc-pkcs5-decipher/status', '/cases/nist-aes128-cbc-decipher-block/status']
        );

        const secondOut = join(directory, 'diff2.json');
        const second = runNode([
            DIFF_TOOL,
            '--left', join(directory, 'left.json'),
            '--left-format', 'codec',
            '--right', join(directory, 'right.json'),
            '--right-format', 'pack-check',
            '--corpus', join(directory, 'corpus.json'),
            '--binding', join(directory, 'binding.json'),
            '--out', secondOut
        ]);
        assert.equal(second.status, 0, second.stderr);
        const firstDoc = JSON.parse(readFileSync(out, 'utf8'));
        const secondDoc = JSON.parse(readFileSync(secondOut, 'utf8'));
        delete firstDoc.observational;
        delete secondDoc.observational;
        assert.equal(stableStringify(firstDoc), stableStringify(secondDoc));
    });
});

test('real simulated-App MCP report with one mutated cipher byte exits 1 with a precise pointer', () => {
    withTemp(directory => {
        const results = simulatedReferenceResults();
        const mutatedId = 'legacy-aes-cbc-pkcs5-encrypt';
        const mutated = JSON.parse(JSON.stringify(results));
        const value = mutated[mutatedId].result;
        mutated[mutatedId].result = value.slice(0, -1) + (value.endsWith('A') ? 'B' : 'A');
        const report = mcpCallResult(mcpReport(CORPUS, mutated, {
            revision: 'rev-1', epoch: 1, runId: 'run-1'
        }));
        writeFileSync(join(directory, 'left.json'), JSON.stringify(report, null, 2) + '\n');
        writeFileSync(join(directory, 'corpus.json'), CORPUS_TEXT);
        writeFileSync(join(directory, 'binding.json'), JSON.stringify(makeBinding(CORPUS, {
            artifactSha: ARTIFACT_SHA, revision: 'rev-1', epoch: 1, runId: 'run-1'
        }), null, 2) + '\n');
        const tool = runNode([PACK_CHECK_TOOL, '--json', REF_ZIP]);
        assert.equal(tool.status, 0, tool.stderr);
        writeFileSync(join(directory, 'right.json'), tool.stdout);
        const out = join(directory, 'diff.json');
        const result = runNode([
            DIFF_TOOL,
            '--left', join(directory, 'left.json'),
            '--left-format', 'mcp',
            '--right', join(directory, 'right.json'),
            '--right-format', 'pack-check',
            '--corpus', join(directory, 'corpus.json'),
            '--binding', join(directory, 'binding.json'),
            '--out', out
        ]);
        assert.equal(result.status, 1, result.stderr || result.stdout);
        const diff = JSON.parse(readFileSync(out, 'utf8'));
        assert.equal(diff.verdict.exitCode, 1);
        assert.ok(diff.summary.mismatches >= 1);
        const entry = diff.diffs.find(item =>
            item.path === `/cases/${mutatedId}/data/result` && item.category === 'value_mismatch'
        );
        assert.ok(entry, JSON.stringify(diff.diffs));
        assert.equal(entry.reasonCode, 'LEFT_EXPECTED_MISMATCH');
        assert.notEqual(entry.left, entry.right);
        assert.equal(diff.diffs.filter(item => item.category === 'environment_difference').length, 2);
    });
});
test('environment whitelist matches only the declared side, case and exact status/code for all four kinds', () => {
    const kinds = [
        {
            id: 'decipher-kind',
            policy: {
                kind: 'tool-decipher-not-implemented', appliesTo: 'node-vm', status: 'UNVERIFIED',
                code: 'CRYPTO_UNSUPPORTED', messageIncludes: '未实现', reasonCode: 'TOOL_DECIPHER_NOT_IMPLEMENTED'
            },
            message: '本工具未实现解密，须在 App 验证'
        },
        {
            id: 'http-kind',
            policy: {
                kind: 'tool-http-not-executed', appliesTo: 'node-vm', status: 'UNVERIFIED',
                code: 'UNVERIFIED_TOOL', messageIncludes: '不联网', reasonCode: 'TOOL_HTTP_NOT_EXECUTED'
            },
            message: '本工具不联网，http 调用未执行'
        },
        {
            id: 'runtime-kind',
            policy: {
                kind: 'tool-runtime-not-executed', appliesTo: 'node-vm', status: 'UNVERIFIED',
                code: 'UNVERIFIED_RUNTIME', messageIncludes: '未验证', reasonCode: 'TOOL_RUNTIME_NOT_EXECUTED'
            },
            message: 'DEX/native 组件未执行，未验证'
        },
        {
            id: 'engine-kind',
            policy: {
                kind: 'engine-error-shape', appliesTo: 'node-vm', status: 'FAIL',
                code: 'LOAD_FAILED', messageIncludes: 'engine error shape', reasonCode: 'ENGINE_ERROR_SHAPE_DIFFERENCE'
            },
            message: 'engine error shape'
        }
    ];
    const corpus = parseCorpusText(JSON.stringify(makeCorpus(kinds.map(item => ({
        ...digestCase(item.id, { expected: 'abc' }),
        environmentPolicy: item.policy
    })))));
    const results = {};
    for (const item of corpus.cases) results[item.id] = resultFor(corpus, item.id, 'abc');
    const left = asAppCodecSide(corpus, codecReport(corpus, results));
    const statuses = {};
    const codes = {};
    const messages = {};
    for (const item of kinds) {
        statuses[item.id] = item.policy.status === 'FAIL' ? 'fail' : 'unverified';
        codes[item.id] = item.policy.code;
        messages[item.id] = item.message;
    }
    const right = asToolSide(packCheckDocument(corpus, {}, { statuses, codes, messages }));
    const { exchange, exitCode } = buildExchange({ left, right, corpus, binding: makeBinding(corpus) });
    assert.equal(exitCode, 0, JSON.stringify(exchange.diffs));
    assert.equal(exchange.summary.environmentDifferences, 4);
    assert.equal(exchange.summary.comparableCases, 4);
    assert.equal(exchange.summary.matchedCases, 0);
    assert.equal(exchange.diffs.length, 4);
    assert.deepEqual(exchange.diffs.map(item => item.reasonCode).sort(), [
        'ENGINE_ERROR_SHAPE_DIFFERENCE',
        'TOOL_DECIPHER_NOT_IMPLEMENTED',
        'TOOL_HTTP_NOT_EXECUTED',
        'TOOL_RUNTIME_NOT_EXECUTED'
    ]);

    const nearMissCodes = { ...codes, 'http-kind': 'WRONG_CODE' };
    const nearMiss = asToolSide(packCheckDocument(corpus, {}, { statuses, codes: nearMissCodes, messages }));
    const retry = buildExchange({ left, right: nearMiss, corpus, binding: makeBinding(corpus) });
    assert.equal(retry.exitCode, 1, 'a near-miss code must not be absorbed as an environment difference');
});

test('diff CLI writes a structured error document and exits 2 on a binding/corpus mismatch', () => {
    withTemp(directory => {
        const results = simulatedReferenceResults();
        const report = codecReport(CORPUS, results, { revision: 'rev-1', epoch: 1, runId: 'run-1' });
        writeFileSync(join(directory, 'left.json'), JSON.stringify(report, null, 2) + '\n');
        writeFileSync(join(directory, 'right.json'), JSON.stringify(report, null, 2) + '\n');
        writeFileSync(join(directory, 'corpus.json'), CORPUS_TEXT);
        const binding = makeBinding(CORPUS, { artifactSha: ARTIFACT_SHA, revision: 'rev-1', epoch: 1, runId: 'run-1' });
        binding.corpus.sha256 = 'f'.repeat(64);
        writeFileSync(join(directory, 'binding.json'), JSON.stringify(binding, null, 2) + '\n');
        const out = join(directory, 'diff.json');
        const result = runNode([
            DIFF_TOOL,
            '--left', join(directory, 'left.json'),
            '--left-format', 'codec',
            '--right', join(directory, 'right.json'),
            '--right-format', 'codec',
            '--corpus', join(directory, 'corpus.json'),
            '--binding', join(directory, 'binding.json'),
            '--out', out
        ]);
        assert.equal(result.status, 2, result.stderr || result.stdout);
        const payload = JSON.parse(readFileSync(out, 'utf8'));
        assert.equal(payload.schemaVersion, 1);
        assert.equal(payload.kind, 'pack-cross-env-diff');
        assert.equal(payload.error.code, 'CORPUS_HASH_MISMATCH');
        assert.equal(payload.error.path, '$/corpus/sha256');
        assert.match(result.stderr, /CORPUS_HASH_MISMATCH/);
    });
});

test('collector reads the token from a protected token file', async () => {
    const token = 'batch8-file-token-sentinel-2b8d4e';
    const results = simulatedReferenceResults();
    const report = mcpReport(CORPUS, results, { revision: 'rev-file', epoch: 9, runId: 'run-file' });
    const mock = await startMockMcpServer({ token, selftestReport: report, reportReport: report });
    const directory = mkdtempSync(join(tmpdir(), 'pack-collector-file-'));
    try {
        const tokenFile = join(directory, 'token.txt');
        writeFileSync(tokenFile, token + '\n');
        const outDir = join(directory, 'out');
        const result = await runNodeAsync([
            COLLECTOR_TOOL,
            '--pack-id', 'reference-vectors',
            '--artifact', REF_ZIP,
            '--corpus', REF_VECTORS,
            '--out-dir', outDir,
            '--port', String(mock.port),
            '--token-file', tokenFile
        ], { env: { LEGADO_TOKEN: '' } });
        assert.equal(result.status, 0, result.stderr);
        const binding = JSON.parse(readFileSync(join(outDir, 'binding.json'), 'utf8'));
        assert.equal(binding.app.runId, 'run-file');
        for (const name of ['binding.json', 'mcp-transcript.json', 'app-selftest-call.json']) {
            assert.ok(!readFileSync(join(outDir, name), 'utf8').includes(token), name + ' leaked the token');
        }
    } finally {
        await new Promise(resolvePromise => mock.server.close(resolvePromise));
        rmSync(directory, { recursive: true, force: true });
    }
});

test('collector refuses a read-only report that differs from the selftest result', async () => {
    const token = 'batch8-mismatch-token-sentinel-55c1';
    const results = simulatedReferenceResults();
    const report = mcpReport(CORPUS, results, { revision: 'rev-x', epoch: 2, runId: 'run-x' });
    const tampered = JSON.parse(JSON.stringify(report));
    tampered.cases[0].message = 'persisted report differs';
    const mock = await startMockMcpServer({ token, selftestReport: report, reportReport: tampered });
    const directory = mkdtempSync(join(tmpdir(), 'pack-collector-mismatch-'));
    try {
        const result = await runNodeAsync([
            COLLECTOR_TOOL,
            '--pack-id', 'reference-vectors',
            '--artifact', REF_ZIP,
            '--corpus', REF_VECTORS,
            '--out-dir', directory,
            '--port', String(mock.port)
        ], { env: { LEGADO_TOKEN: token } });
        assert.equal(result.status, 4, result.stderr);
        assert.match(result.stderr, /REPORT_CONTENT_MISMATCH/);
        const error = JSON.parse(readFileSync(join(directory, 'error.json'), 'utf8'));
        assert.equal(error.code, 'REPORT_CONTENT_MISMATCH');
        assert.ok(!readFileSync(join(directory, 'error.json'), 'utf8').includes(token));
    } finally {
        await new Promise(resolvePromise => mock.server.close(resolvePromise));
        rmSync(directory, { recursive: true, force: true });
    }
});
