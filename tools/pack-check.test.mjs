#!/usr/bin/env node
/*
 * Regression tests for tools/pack-check.mjs.
 *
 * Run with:
 *   node --test tools/pack-check.test.mjs
 *
 * The overflow case below reproduces the old failure mode where the 2000-entry
 * display list was also used as the verdict input: a manifest with 2000 JS
 * components sharing main.js emits 2000+ "ok" checks before a final missing
 * component, so COMPONENT_MISSING used to be dropped and the CLI exited 0.
 * Complete severity counters now live outside the capped list; this test keeps
 * that contract from regressing.
 *
 * The self-test cases below pin the sandbox contract shared with the App:
 * a __packApi failure is thrown like Rhino's SandboxAbort (an Error pack code
 * cannot catch), so a script that wraps kvGet in try/catch and returns
 * normally must still be reported as PERMISSION_DENIED, never as a pass.
 * One test drives the worker extracted from tools/pack-check.html directly;
 * the other runs the CLI end to end so both shared entry points are covered.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
import { webcrypto } from 'node:crypto';
import { deflateRawSync } from 'node:zlib';
import * as vm from 'node:vm';

const HERE = dirname(fileURLToPath(import.meta.url));
const TOOL = join(HERE, 'pack-check.mjs');
const HTML = join(HERE, 'pack-check.html');

test('errors after the 2000-check display cap still fail the CLI', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-overflow-'));
    try {
        const zipPath = join(directory, 'overflow.zip');
        writeFileSync(zipPath, buildZip({
            'pack.json': overflowManifestJson(),
            'main.js': 'globalThis.__packExports = { hello: function () { return 1; } };'
        }));

        const result = spawnSync(process.execPath, [TOOL, '--json', '--no-self-test', zipPath], {
            encoding: 'utf8',
            maxBuffer: 64 * 1024 * 1024
        });
        assert.equal(result.status, 1, 'expected exit code 1, stderr=' + result.stderr);
        const payload = JSON.parse(result.stdout);
        const report = payload.packages[0];
        assert.equal(report.ok, false);
        assert.equal(report.exitCode, 1);
        assert.equal(payload.summary.exitCode, 1);
        assert.ok(report.checksTruncated, 'the fixture must exceed the display cap');
        assert.ok(report.counts.bad >= 1, 'complete counts must include the truncated error');
        assert.ok(
            report.counts.ok + report.counts.warn + report.counts.bad + report.counts.info > 2000,
            'fixture did not produce enough checks to exceed the cap'
        );
        assert.ok(
            report.checks.some(check => check.code === 'COMPONENT_MISSING'),
            'COMPONENT_MISSING must stay in the retained list (diagnostics outrank pass rows)'
        );
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('corrupt unreferenced ZIP entries fail the CLI data pass', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-zipdata-'));
    try {
        const mainJs = 'globalThis.__packExports = { hello: function () { return 1; } };';
        const payload = Buffer.from('unreferenced resource payload '.repeat(64), 'utf8');

        // Control: the same unreferenced DEFLATE asset is valid, so it must
        // not be an import blocker by itself.
        const goodPath = join(directory, 'good.zip');
        writeFileSync(goodPath, buildZipWithEntries([
            { name: 'pack.json', data: minimalManifestJson() },
            { name: 'main.js', data: mainJs },
            { name: 'assets/data.bin', data: payload, method: 8 }
        ]));
        const goodResult = runCli(goodPath);
        assert.equal(goodResult.status, 0, 'valid unreferenced asset must pass, stderr=' + goodResult.stderr);
        const goodReport = JSON.parse(goodResult.stdout).packages[0];
        assert.equal(goodReport.ok, true);
        assert.ok(
            goodReport.checks.some(check => check.code === 'ZIP_DATA'),
            'the full-entry data pass must run and pass'
        );

        // Corrupt the DEFLATE stream of a resource nothing references: only a
        // full-entry decompression pass can notice it (the App importer
        // extracts every entry and rejects the pack).
        const deflated = deflateRawSync(payload);
        const corruptPath = join(directory, 'corrupt-asset.zip');
        writeFileSync(corruptPath, buildZipWithEntries([
            { name: 'pack.json', data: minimalManifestJson() },
            { name: 'main.js', data: mainJs },
            {
                name: 'assets/data.bin',
                data: payload,
                method: 8,
                stored: deflated.subarray(0, Math.max(4, Math.floor(deflated.length / 2)))
            }
        ]));
        const corruptResult = runCli(corruptPath);
        assert.equal(corruptResult.status, 1, 'corrupt asset stream must fail, stderr=' + corruptResult.stderr);
        const corruptReport = JSON.parse(corruptResult.stdout).packages[0];
        assert.equal(corruptReport.ok, false);
        assert.equal(corruptReport.exitCode, 1);
        assert.ok(
            corruptReport.checks.some(check =>
                check.severity === 'bad' && check.path === 'assets/data.bin'
            ),
            'corrupt unreferenced entry must be reported as a red diagnostic'
        );

        // A lying declared size (output longer than declared) must also fail:
        // the data pass bounds decompression by the declared size.
        const lyingPath = join(directory, 'lying-size.zip');
        writeFileSync(lyingPath, buildZipWithEntries([
            { name: 'pack.json', data: minimalManifestJson() },
            { name: 'main.js', data: mainJs },
            {
                name: 'assets/data.bin',
                data: payload,
                method: 8,
                uncompressedSize: payload.length - 8
            }
        ]));
        const lyingResult = runCli(lyingPath);
        assert.equal(lyingResult.status, 1, 'declared-size mismatch must fail, stderr=' + lyingResult.stderr);
        const lyingReport = JSON.parse(lyingResult.stdout).packages[0];
        assert.equal(lyingReport.ok, false);
        assert.ok(
            lyingReport.checks.some(check =>
                check.severity === 'bad' && check.path === 'assets/data.bin'
            ),
            'declared-size mismatch in an unreferenced entry must be a red diagnostic'
        );
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

/* 复核（项 15）回归: 目录条目的父路径冲突。一个“普通文件 asset + 空目录
 * asset/subdir/”的 ZIP 曾经绕过网页共用核心的结构检查（目录条目的
 * relative 被置 null, 父路径冲突检查与全量数据检查都跳过目录条目）,
 * 网页/CLI 判通过; 但 App 导入器解包时因父路径 asset 是普通文件而拒绝
 * （PackZipArchive.extract 创建 asset/subdir 失败）。现在目录条目保留
 * 真实路径并参与祖先检查: 共用核心与 CLI 都必须红牌; 合法的显式目录
 * 条目不受影响。 */
test('a directory entry nested under a file entry fails the shared core and the CLI', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-dir-conflict-'));
    try {
        const mainJs = 'globalThis.__packExports = { hello: function () { return 1; } };';
        const assetPayload = Buffer.from('plain asset file payload\n', 'utf8');

        const badPath = join(directory, 'dir-under-file.zip');
        writeFileSync(badPath, buildZipWithEntries([
            { name: 'pack.json', data: minimalManifestJson() },
            { name: 'main.js', data: mainJs },
            { name: 'asset', data: assetPayload },
            { name: 'asset/subdir/', directory: true }
        ]));

        // 1. 网页共用核心（从 tools/pack-check.html 提取的同一份
        //    ZipArchive）: 结构解析直接红牌, path 必须是目录条目的真实
        //    路径 asset/subdir（不是 null 被跳过, 也不是原始 name）。
        const core = loadSharedCore();
        const badBytes = new Uint8Array(readFileSync(badPath));
        let failure = null;
        try {
            core.ZipArchive.parse(badBytes.buffer, 'dir-under-file.zip');
        } catch (error) {
            failure = error;
        }
        assert.ok(failure, 'the shared core must reject the nested directory entry');
        assert.equal(failure.code, 'MANIFEST_INVALID');
        assert.equal(failure.path, 'asset/subdir');
        assert.ok(
            String(failure.message).includes('嵌套在文件条目'),
            'the diagnostic must name the conflicting file parent, got: ' + failure.message
        );

        // 2. CLI 端到端: 同一坏包必须以退出码 1 失败并保留红牌诊断。
        const badResult = runCli(badPath);
        assert.equal(badResult.status, 1, 'nested directory entry must fail, stderr=' + badResult.stderr);
        const badReport = JSON.parse(badResult.stdout).packages[0];
        assert.equal(badReport.ok, false);
        assert.equal(badReport.exitCode, 1);
        assert.ok(
            badReport.checks.some(check =>
                check.severity === 'bad' && check.path === 'asset/subdir'
            ),
            'the red diagnostic must point at the directory entry path'
        );

        // 3. 对照: 合法的显式目录条目（祖先不是普通文件）不触发新检查,
        //    仍判通过——App 导入器同样接受（extract 会创建该目录）。
        const goodPath = join(directory, 'explicit-dir.zip');
        writeFileSync(goodPath, buildZipWithEntries([
            { name: 'pack.json', data: minimalManifestJson() },
            { name: 'main.js', data: mainJs },
            { name: 'js/', directory: true },
            { name: 'js/extra.js', data: '// extra\n' }
        ]));
        const goodResult = runCli(goodPath);
        assert.equal(
            goodResult.status,
            0,
            'an explicit directory entry must stay legal, stderr=' + goodResult.stderr
        );
        assert.equal(JSON.parse(goodResult.stdout).packages[0].ok, true);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});


test('shared HTML sandbox core: caught primitive failures still fail the job', () => {
    const workerSource = extractWorkerSource();

    /* Command-time catch: kvGet needs the KV capability, which this manifest
     * does not declare. LOG is declared so the second primitive would really
     * log if the swallowed failure did not abort the call. */
    const commandMessages = driveWorker(workerSource, {
        id: 'swallowed-command',
        capabilities: ['SELF_TEST', 'LOG'],
        network: { mode: 'none' },
        components: [{ id: 'main', type: 'js' }],
        commands: [{ name: 'hello', component: 'main' }]
    }, {
        main: 'globalThis.__packExports = { hello: function () {' +
            "try { __packApi.kvGet('x'); } catch (e) {}" +
            "try { __packApi.log('INFO', 'after-failure'); } catch (e) {}" +
            'return { ok: true }; } };'
    });
    const commandResult = sandboxResultOf(commandMessages);
    assert.equal(commandResult.status, 'fail', 'a swallowed PERMISSION_DENIED must not pass');
    assert.equal(commandResult.code, 'PERMISSION_DENIED');
    assert.ok(
        commandMessages.every(message => message.type !== 'log'),
        'no primitive may run after a framework failure, even if pack code catches it'
    );

    /* Initialization-time catch: the same swallow at top level must fail the
     * component load, mirroring the Rhino host abort. */
    const initMessages = driveWorker(workerSource, {
        id: 'swallowed-init',
        capabilities: ['SELF_TEST'],
        network: { mode: 'none' },
        components: [{ id: 'main', type: 'js' }],
        commands: [{ name: 'hello', component: 'main' }]
    }, {
        main: "try { __packApi.kvGet('x'); } catch (e) {}\n" +
            'globalThis.__packExports = { hello: function () { return { ok: true }; } };'
    });
    const initResult = sandboxResultOf(initMessages);
    assert.equal(initResult.status, 'fail', 'a swallowed failure during load must fail initialization');
    assert.equal(initResult.code, 'PERMISSION_DENIED');

    /* Control: declaring KV makes the exact same command body pass, so the
     * assertions above are not failing for an unrelated reason. */
    const controlMessages = driveWorker(workerSource, {
        id: 'declared-kv',
        capabilities: ['SELF_TEST', 'KV'],
        network: { mode: 'none' },
        components: [{ id: 'main', type: 'js' }],
        commands: [{ name: 'hello', component: 'main' }]
    }, {
        main: 'globalThis.__packExports = { hello: function () {' +
            "try { __packApi.kvGet('x'); } catch (e) {}" +
            'return { ok: true }; } };'
    });
    const controlResult = sandboxResultOf(controlMessages);
    assert.equal(controlResult.status, 'pass');
    assert.equal(controlResult.dataJson, '{"ok":true}');
});

test('CLI: a self-test that swallows an undeclared kvGet fails with PERMISSION_DENIED', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-swallow-'));
    try {
        const zipPath = join(directory, 'swallowed.zip');
        writeFileSync(zipPath, buildZip({
            'pack.json': JSON.stringify({
                schemaVersion: 1,
                id: 'swallowed-permission',
                name: 'Swallowed Permission',
                version: '1.0.0',
                versionCode: 1,
                packLib: '>=1.0.0 <2.0.0',
                capabilities: ['SELF_TEST'],
                components: [{ id: 'main', type: 'js', entry: 'main.js' }],
                commands: [{ name: 'hello', component: 'main' }],
                selfTests: [{ name: 'smoke', command: 'hello' }]
            }),
            'main.js': 'globalThis.__packExports = { hello: function () {' +
                "try { __packApi.kvGet('x'); } catch (e) {}" +
                'return { ok: true }; } };'
        }));
        const result = spawnSync(process.execPath, [TOOL, '--json', zipPath], {
            encoding: 'utf8',
            maxBuffer: 64 * 1024 * 1024
        });
        assert.equal(result.status, 1, 'expected exit code 1, stderr=' + result.stderr);
        const report = JSON.parse(result.stdout).packages[0];
        assert.equal(report.ok, false);
        assert.equal(report.selfTests.length, 1);
        assert.equal(report.selfTests[0].status, 'fail');
        assert.equal(report.selfTests[0].code, 'PERMISSION_DENIED');
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

/* 批七 cryptoDecipher：校验工具只做输入形状校验，不实现解密。以下用例
 * 同时驱动 HTML worker 与 CLI，锁住：
 *   1. 声明 CRYPTO 时 cryptoDecipher 一律「未验证」，绝不显示 PASS；
 *   2. 未声明 CRYPTO 时确定性 PERMISSION_DENIED，包内 try/catch 不能吞成成功；
 *   3. 解密未验证结果被吞掉后仍不能变成 PASS；
 *   4. 旧 cryptoCipher 的 AES 固定向量不变（加密路径未被新桩影响）。 */
const NIST_AES128_CBC_KEY = '2b7e151628aed2a6abf7158809cf4f3c';
const NIST_AES128_CBC_IV = '000102030405060708090a0b0c0d0e0f';
const NIST_AES128_CBC_PLAINTEXT = '6bc1bee22e409f96e93d7e117393172a';
const NIST_AES128_CBC_CIPHERTEXT = '7649abac8119b246cee98e9b12e9197d';
const DECIPHER_UNVERIFIED_TEXT = /本工具未实现解密，须在 App 验证/;

function hexToBase64(hex) {
    return Buffer.from(hex, 'hex').toString('base64');
}

function decipherFixturePack(capabilities) {
    return {
        id: 'decipher-worker',
        capabilities,
        network: { mode: 'none' },
        components: [{ id: 'main', type: 'js' }],
        commands: [{ name: 'hello', component: 'main' }]
    };
}

/* 四个位置固定：第三位 IV 分别用 null / undefined 传入，data 保持在第四位。 */
function decipherCallSource(ivLiteral, swallow) {
    const key = JSON.stringify(hexToBase64(NIST_AES128_CBC_KEY));
    const cipher = JSON.stringify(hexToBase64(NIST_AES128_CBC_CIPHERTEXT));
    const call = "__packApi.cryptoDecipher('AES/CBC/NoPadding', " + key + ', ' + ivLiteral + ', ' + cipher + ')';
    if (swallow) {
        return 'globalThis.__packExports = { hello: function () {' +
            'try { ' + call + '; } catch (e) {}' +
            'return { ok: true }; } };';
    }
    return 'globalThis.__packExports = { hello: function () { return { plain: ' + call + ' }; } };';
}

test('shared HTML sandbox core: cryptoDecipher validates input and stays unverified', () => {
    const workerSource = extractWorkerSource();
    for (const [label, ivLiteral] of [['null', 'null'], ['undefined', 'undefined']]) {
        const messages = driveWorker(
            workerSource,
            decipherFixturePack(['SELF_TEST', 'CRYPTO']),
            { main: decipherCallSource(ivLiteral, false) }
        );
        const result = sandboxResultOf(messages);
        assert.equal(result.status, 'unverified', 'IV ' + label + ' must stay unverified');
        assert.notEqual(result.status, 'pass', 'the stub must never report PASS');
        assert.equal(result.code, 'CRYPTO_UNSUPPORTED');
        assert.match(result.message, DECIPHER_UNVERIFIED_TEXT);
        assert.equal(result.dataJson, undefined, 'the stub must not fabricate a decrypted result');
    }
});

test('shared HTML sandbox core: cryptoDecipher rejects bad argument types and non-canonical Base64', () => {
    const workerSource = extractWorkerSource();
    const cases = [
        ["__packApi.cryptoDecipher('AES/CBC/NoPadding', 42, null, 'AA==')", 'non-string key'],
        ["__packApi.cryptoDecipher('AES/CBC/NoPadding', 'AA==', null, 'not-base64!')", 'non-canonical Base64']
    ];
    for (const [call, label] of cases) {
        const messages = driveWorker(
            workerSource,
            decipherFixturePack(['SELF_TEST', 'CRYPTO']),
            { main: 'globalThis.__packExports = { hello: function () { return { plain: ' + call + ' }; } };' }
        );
        const result = sandboxResultOf(messages);
        assert.equal(result.status, 'fail', label + ' must fail');
        assert.equal(result.code, 'INVALID_REQUEST', label + ' must be INVALID_REQUEST');
    }
});

test('shared HTML sandbox core: a swallowed cryptoDecipher unverified error still cannot pass', () => {
    const workerSource = extractWorkerSource();
    const messages = driveWorker(
        workerSource,
        decipherFixturePack(['SELF_TEST', 'CRYPTO']),
        { main: decipherCallSource('null', true) }
    );
    const result = sandboxResultOf(messages);
    assert.equal(result.status, 'unverified');
    assert.notEqual(result.status, 'pass');
    assert.match(result.message, DECIPHER_UNVERIFIED_TEXT);
    assert.equal(JSON.parse(result.dataJson).ok, true, 'the pack code did run to its return');
});

test('shared HTML sandbox core: cryptoDecipher without CRYPTO fails even when swallowed', () => {
    const workerSource = extractWorkerSource();
    const messages = driveWorker(
        workerSource,
        decipherFixturePack(['SELF_TEST']),
        { main: decipherCallSource('null', true) }
    );
    const result = sandboxResultOf(messages);
    assert.equal(result.status, 'fail');
    assert.equal(result.code, 'PERMISSION_DENIED');
});

test('shared HTML sandbox core: legacy cryptoCipher AES-CBC fixed vector is unchanged', () => {
    const workerSource = extractWorkerSource();
    const key = JSON.stringify(hexToBase64(NIST_AES128_CBC_KEY));
    const iv = JSON.stringify(hexToBase64(NIST_AES128_CBC_IV));
    const plain = JSON.stringify(hexToBase64(NIST_AES128_CBC_PLAINTEXT));
    const messages = driveWorker(
        workerSource,
        decipherFixturePack(['SELF_TEST', 'CRYPTO']),
        {
            main: 'globalThis.__packExports = { hello: function () {' +
                "return { cipher: __packApi.cryptoCipher('AES/CBC/NoPadding', " +
                key + ', ' + iv + ', ' + plain + ') }; } };'
        }
    );
    const result = sandboxResultOf(messages);
    assert.equal(result.status, 'pass');
    /* cryptoCipher returns Base64 of the ciphertext bytes; the NIST hex
     * vector 7649abac8119b246cee98e9b12e9197d is dkmrrIEZskbO6Y6bEukZfQ==. */
    assert.equal(JSON.parse(result.dataJson).cipher, hexToBase64(NIST_AES128_CBC_CIPHERTEXT));
});

test('CLI: a cryptoDecipher self-test is reported unverified, never as a pass', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-decipher-'));
    try {
        const zipPath = join(directory, 'decipher-unverified.zip');
        writeFileSync(zipPath, buildZip({
            'pack.json': JSON.stringify({
                schemaVersion: 1,
                id: 'decipher-unverified',
                name: 'Decipher Unverified',
                version: '1.0.0',
                versionCode: 1,
                packLib: '>=1.0.0 <2.0.0',
                capabilities: ['SELF_TEST', 'CRYPTO'],
                components: [{ id: 'main', type: 'js', entry: 'main.js' }],
                commands: [{ name: 'hello', component: 'main' }],
                selfTests: [{ name: 'decipher', command: 'hello' }]
            }),
            'main.js': decipherCallSource('null', false)
        }));
        const result = spawnSync(process.execPath, [TOOL, '--json', zipPath], {
            encoding: 'utf8',
            maxBuffer: 64 * 1024 * 1024
        });
        /* The pre-existing CLI contract keeps exit 0 for an unverified self-test;
         * consumers must read the status instead of treating exit 0 as a pass. */
        assert.equal(result.status, 0, 'unverified keeps the existing exit-0 semantics, stderr=' + result.stderr);
        const report = JSON.parse(result.stdout).packages[0];
        assert.equal(report.ok, true);
        assert.equal(report.selfTests.length, 1);
        assert.equal(report.selfTests[0].status, 'unverified');
        assert.notEqual(report.selfTests[0].status, 'pass');
        assert.equal(report.selfTests[0].code, 'CRYPTO_UNSUPPORTED');
        assert.match(report.selfTests[0].message, DECIPHER_UNVERIFIED_TEXT);
        assert.equal(report.selfTests[0].dataJson, undefined);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('CLI: a cryptoDecipher self-test without CRYPTO fails with PERMISSION_DENIED', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-decipher-denied-'));
    try {
        const zipPath = join(directory, 'decipher-denied.zip');
        writeFileSync(zipPath, buildZip({
            'pack.json': JSON.stringify({
                schemaVersion: 1,
                id: 'decipher-denied',
                name: 'Decipher Denied',
                version: '1.0.0',
                versionCode: 1,
                packLib: '>=1.0.0 <2.0.0',
                capabilities: ['SELF_TEST'],
                components: [{ id: 'main', type: 'js', entry: 'main.js' }],
                commands: [{ name: 'hello', component: 'main' }],
                selfTests: [{ name: 'decipher', command: 'hello' }]
            }),
            'main.js': decipherCallSource('null', true)
        }));
        const result = spawnSync(process.execPath, [TOOL, '--json', zipPath], {
            encoding: 'utf8',
            maxBuffer: 64 * 1024 * 1024
        });
        assert.equal(result.status, 1, 'a swallowed PERMISSION_DENIED must fail the CLI, stderr=' + result.stderr);
        const report = JSON.parse(result.stdout).packages[0];
        assert.equal(report.ok, false);
        assert.equal(report.selfTests.length, 1);
        assert.equal(report.selfTests[0].status, 'fail');
        assert.equal(report.selfTests[0].code, 'PERMISSION_DENIED');
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('CLI: the legacy cryptoCipher AES-CBC fixed vector still passes', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-cipher-vector-'));
    try {
        const zipPath = join(directory, 'cipher-vector.zip');
        const key = JSON.stringify(hexToBase64(NIST_AES128_CBC_KEY));
        const iv = JSON.stringify(hexToBase64(NIST_AES128_CBC_IV));
        const plain = JSON.stringify(hexToBase64(NIST_AES128_CBC_PLAINTEXT));
        const expected = JSON.stringify(hexToBase64(NIST_AES128_CBC_CIPHERTEXT));
        writeFileSync(zipPath, buildZip({
            'pack.json': JSON.stringify({
                schemaVersion: 1,
                id: 'cipher-vector',
                name: 'Cipher Vector',
                version: '1.0.0',
                versionCode: 1,
                packLib: '>=1.0.0 <2.0.0',
                capabilities: ['SELF_TEST', 'CRYPTO'],
                components: [{ id: 'main', type: 'js', entry: 'main.js' }],
                commands: [{ name: 'hello', component: 'main' }],
                selfTests: [{ name: 'vector', command: 'hello' }]
            }),
            'main.js': 'globalThis.__packExports = { hello: function () {' +
                "const out = __packApi.cryptoCipher('AES/CBC/NoPadding', " + key + ', ' + iv + ', ' + plain + ');' +
                'if (out !== ' + expected + ") throw new Error('cipher vector mismatch: ' + out);" +
                'return { ok: true }; } };'
        }));
        const result = spawnSync(process.execPath, [TOOL, '--json', zipPath], {
            encoding: 'utf8',
            maxBuffer: 64 * 1024 * 1024
        });
        assert.equal(result.status, 0, 'the legacy cipher vector must still pass, stderr=' + result.stderr);
        const report = JSON.parse(result.stdout).packages[0];
        assert.equal(report.ok, true);
        assert.equal(report.selfTests.length, 1);
        assert.equal(report.selfTests[0].status, 'pass');
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

/* Extracts the worker exactly like the CLI does (loadReference findScript), so
 * the test proves the shipped HTML source itself, not a copy. */
function extractWorkerSource() {
    const html = readFileSync(HTML, 'utf8');
    const pattern = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi;
    let match;
    while ((match = pattern.exec(html)) !== null) {
        const attrs = match[1] || '';
        const body = match[2] || '';
        if (attrs.includes('sandbox-worker-source') || body.includes('Pack JS sandbox worker')) return body;
    }
    throw new Error('cannot extract the sandbox worker source from pack-check.html');
}

/* Loads the checker's shared core exactly like the CLI's loadReference +
 * createCore do (findScript, cut at initUi(), export the same frozen names in
 * a vm context with the same shims), so a test can drive the ZipArchive the
 * web page itself uses — the shipped HTML source, not a copy. */
function loadSharedCore() {
    const html = readFileSync(HTML, 'utf8');
    const mainSource = findScript(html, (attrs, body) =>
        !/type\s*=\s*["']text\/plain/i.test(attrs) &&
        body.includes('class ManifestValidator')
    );
    if (mainSource == null) throw new Error('cannot extract the main checker script from pack-check.html');
    const call = mainSource.lastIndexOf('initUi();');
    if (call < 0) throw new Error('pack-check.html layout changed: initUi() not found');
    const exportSource = `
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
    const sandbox = {
        console,
        TextEncoder,
        TextDecoder: HostTextDecoder,
        performance: { now: () => Date.now() },
        crypto: webcrypto
    };
    const context = vm.createContext(sandbox, {
        name: 'pack-check-core-test',
        codeGeneration: { strings: true, wasm: false }
    });
    new vm.Script(mainSource.slice(0, call) + '\n' + exportSource + '\n', {
        filename: HTML + '#main-script'
    }).runInContext(context);
    const core = context.__packCheckCore;
    if (!core) throw new Error('the extracted core did not export __packCheckCore');
    return core;
}

/* Same contract as the CLI's HostTextDecoder: the core's decodeUtf8Strict may
 * receive core-realm typed arrays (ZIP entry names); normalize through a host
 * Buffer before the host TextDecoder. */
function HostTextDecoder(label, options) {
    this.decoder = new TextDecoder(label, options);
}
HostTextDecoder.prototype.decode = function (input, options) {
    if (input == null) return this.decoder.decode();
    return this.decoder.decode(asNodeBuffer(input), options);
};

function asNodeBuffer(bytes) {
    if (Buffer.isBuffer(bytes)) return bytes;
    return Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength);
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

/* Minimal vm driver for the worker: provides the globals the worker expects
 * (self, postMessage, performance, and a TextEncoder for utf8Bytes). Fixtures
 * only use string primitives, so the host TextEncoder is never observable to
 * package code in these cases. */
function driveWorker(workerSource, pack, sources) {
    const context = vm.createContext({ TextEncoder });
    vm.runInContext([
        "'use strict';",
        'globalThis.__messages = [];',
        'globalThis.postMessage = function (message) { globalThis.__messages.push(message); };',
        'globalThis.self = globalThis;',
        "Object.defineProperty(globalThis, 'performance', { value: Object.freeze({ now: function () { return Date.now(); } }), writable: false, enumerable: false, configurable: false });",
        workerSource,
        'globalThis.__dispatch = self.onmessage;'
    ].join('\n'), context, { filename: HTML + '#sandbox-worker' });
    const dispatch = context.__dispatch;
    if (typeof dispatch !== 'function') throw new Error('the worker did not install self.onmessage');
    context.__messages.length = 0;
    dispatch({ data: { type: 'init', token: 'test-token', pack, sources } });
    context.__messages.length = 0;
    dispatch({ data: { type: 'run', jobId: 1, command: 'hello', argJson: '', timeoutMs: 5000 } });
    return Array.from(context.__messages);
}

function sandboxResultOf(messages) {
    const message = messages.find(item => item && item.type === 'result' && item.jobId === 1);
    assert.ok(message, 'the worker must post a job result');
    return message.result;
}

function runCli(zipPath) {
    return spawnSync(process.execPath, [TOOL, '--json', '--no-self-test', zipPath], {
        encoding: 'utf8',
        maxBuffer: 64 * 1024 * 1024
    });
}

function minimalManifestJson() {
    return JSON.stringify({
        schemaVersion: 1,
        id: 'zip-data-check',
        name: 'Zip Data Check',
        version: '1.0.0',
        versionCode: 1,
        packLib: '>=1.0.0 <2.0.0',
        capabilities: [],
        components: [{ id: 'main', type: 'js', entry: 'main.js' }],
        commands: [{ name: 'hello', component: 'main' }]
    });
}

function overflowManifestJson() {
    const components = [];
    for (let index = 0; index < 2000; index++) {
        components.push({ id: 'c' + index, type: 'js', entry: 'main.js' });
    }
    components.push({ id: 'missing', type: 'js', entry: 'missing.js' });
    return JSON.stringify({
        schemaVersion: 1,
        id: 'overflow-check',
        name: 'Overflow Check',
        version: '1.0.0',
        versionCode: 1,
        packLib: '>=1.0.0 <2.0.0',
        capabilities: [],
        components,
        commands: [{ name: 'hello', component: 'c0' }]
    });
}

/* Minimal STORED-only ZIP writer (no dependency, deterministic). */
function buildZip(entries) {
    const localParts = [];
    const centralParts = [];
    let offset = 0;
    const names = Object.keys(entries);
    for (const name of names) {
        const nameBytes = Buffer.from(name, 'utf8');
        const data = Buffer.from(entries[name], 'utf8');
        const crc = crc32(data);

        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4);
        local.writeUInt16LE(0x0800, 6); // UTF-8 names
        local.writeUInt16LE(0, 8); // STORED
        local.writeUInt16LE(0, 10);
        local.writeUInt16LE(0, 12);
        local.writeUInt32LE(crc, 14);
        local.writeUInt32LE(data.length, 18);
        local.writeUInt32LE(data.length, 22);
        local.writeUInt16LE(nameBytes.length, 26);
        local.writeUInt16LE(0, 28);
        localParts.push(local, nameBytes, data);

        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(20, 4);
        central.writeUInt16LE(20, 6);
        central.writeUInt16LE(0x0800, 8);
        central.writeUInt16LE(0, 10); // STORED
        central.writeUInt16LE(0, 12);
        central.writeUInt16LE(0, 14);
        central.writeUInt32LE(crc, 16);
        central.writeUInt32LE(data.length, 20);
        central.writeUInt32LE(data.length, 24);
        central.writeUInt16LE(nameBytes.length, 28);
        central.writeUInt16LE(0, 30);
        central.writeUInt16LE(0, 32);
        central.writeUInt16LE(0, 34);
        central.writeUInt16LE(0, 36);
        central.writeUInt32LE(0, 38);
        central.writeUInt32LE(offset, 42);
        centralParts.push(central, nameBytes);

        offset += local.length + nameBytes.length + data.length;
    }
    const centralDirectory = Buffer.concat(centralParts);
    const eocd = Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50, 0);
    eocd.writeUInt16LE(0, 4);
    eocd.writeUInt16LE(0, 6);
    eocd.writeUInt16LE(names.length, 8);
    eocd.writeUInt16LE(names.length, 10);
    eocd.writeUInt32LE(centralDirectory.length, 12);
    eocd.writeUInt32LE(offset, 16);
    eocd.writeUInt16LE(0, 20);
    return Buffer.concat([...localParts, centralDirectory, eocd]);
}

/* ZIP writer supporting STORED (method 0) and DEFLATE (method 8) entries with
 * explicit overrides, so a test can hand the checker a corrupted compressed
 * stream or a declared size that the real output cannot satisfy. Directory
 * entries (entry.directory === true, name ending in '/') are written with
 * zero sizes and no data, like the explicit directory records real archivers
 * emit. */
function buildZipWithEntries(entries) {
    const localParts = [];
    const centralParts = [];
    let offset = 0;
    for (const entry of entries) {
        const isDirectory = entry.directory === true;
        if (isDirectory && !entry.name.endsWith('/')) {
            throw new Error('directory fixtures must end with "/": ' + entry.name);
        }
        const nameBytes = Buffer.from(entry.name, 'utf8');
        const data = isDirectory
            ? Buffer.alloc(0)
            : (Buffer.isBuffer(entry.data) ? entry.data : Buffer.from(entry.data, 'utf8'));
        const method = !isDirectory && entry.method === 8 ? 8 : 0;
        const stored = isDirectory
            ? data
            : (entry.stored == null
                ? (method === 8 ? deflateRawSync(data) : data)
                : entry.stored);
        const crc = isDirectory ? 0 : (entry.crc == null ? crc32(data) : entry.crc);
        const uncompressedSize = isDirectory
            ? 0
            : (entry.uncompressedSize == null ? data.length : entry.uncompressedSize);
        const compressedSize = stored.length;

        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4);
        local.writeUInt16LE(0x0800, 6); // UTF-8 names
        local.writeUInt16LE(method, 8);
        local.writeUInt16LE(0, 10);
        local.writeUInt16LE(0, 12);
        local.writeUInt32LE(crc, 14);
        local.writeUInt32LE(compressedSize, 18);
        local.writeUInt32LE(uncompressedSize, 22);
        local.writeUInt16LE(nameBytes.length, 26);
        local.writeUInt16LE(0, 28);
        localParts.push(local, nameBytes, stored);

        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(20, 4);
        central.writeUInt16LE(20, 6);
        central.writeUInt16LE(0x0800, 8);
        central.writeUInt16LE(method, 10);
        central.writeUInt16LE(0, 12);
        central.writeUInt16LE(0, 14);
        central.writeUInt32LE(crc, 16);
        central.writeUInt32LE(compressedSize, 20);
        central.writeUInt32LE(uncompressedSize, 24);
        central.writeUInt16LE(nameBytes.length, 28);
        central.writeUInt16LE(0, 30);
        central.writeUInt16LE(0, 32);
        central.writeUInt16LE(0, 34);
        central.writeUInt16LE(0, 36);
        central.writeUInt32LE(0, 38);
        central.writeUInt32LE(offset, 42);
        centralParts.push(central, nameBytes);

        offset += local.length + nameBytes.length + stored.length;
    }
    const centralDirectory = Buffer.concat(centralParts);
    const eocd = Buffer.alloc(22);
    eocd.writeUInt32LE(0x06054b50, 0);
    eocd.writeUInt16LE(0, 4);
    eocd.writeUInt16LE(0, 6);
    eocd.writeUInt16LE(entries.length, 8);
    eocd.writeUInt16LE(entries.length, 10);
    eocd.writeUInt32LE(centralDirectory.length, 12);
    eocd.writeUInt32LE(offset, 16);
    eocd.writeUInt16LE(0, 20);
    return Buffer.concat([...localParts, centralDirectory, eocd]);
}

function crc32(bytes) {
    let crc = 0xFFFFFFFF;
    for (let index = 0; index < bytes.length; index++) {
        crc ^= bytes[index];
        for (let bit = 0; bit < 8; bit++) {
            crc = (crc >>> 1) ^ (0xEDB88320 & -(crc & 1));
        }
    }
    return (crc ^ 0xFFFFFFFF) >>> 0;
}

/* ---------- batch 8 mirror assertions ----------
 * tools/pack-check.html mirrors two host facts that pack authors rely on:
 * HOST_RESERVED_TOOLS must match HostMcpToolNames (now including the new
 * read-only pack_metrics tool), and the capability-boundary text documents
 * the PROXY_* runtime error codes without pretending the offline checker can
 * exercise them. Keeping the mirror assertion here makes drift fail in the
 * tool regression instead of surprising an author at import time.
 */

function htmlReservedTools(html) {
    const match = html.match(/const HOST_RESERVED_TOOLS = Object\.freeze\(\[([\s\S]*?)\]\);/);
    assert.ok(match, 'pack-check.html must declare HOST_RESERVED_TOOLS');
    return Array.from(match[1].matchAll(/'([^']+)'/g), item => item[1]);
}

function kotlinHostToolNames(source, name) {
    const match = source.match(new RegExp('val ' + name + ': Set<String> = linkedSetOf\\(([\\s\\S]*?)\\)'));
    assert.ok(match, 'HostMcpToolNames.kt must declare ' + name);
    return Array.from(match[1].matchAll(/"([^"]+)"/g), item => item[1]);
}

function manifestWithToolName(toolName) {
    return JSON.stringify({
        schemaVersion: 1,
        id: 'reserved-tool-check',
        name: 'Reserved Tool Check',
        version: '1.0.0',
        versionCode: 1,
        packLib: '>=1.0.0 <2.0.0',
        capabilities: ['MCP_TOOLS'],
        components: [{ id: 'main', type: 'js', entry: 'main.js' }],
        commands: [{ name: 'hello', component: 'main' }],
        mcpTools: [{ name: toolName, command: 'hello' }]
    });
}

function manifestWithProxyField(placement) {
    const manifest = {
        schemaVersion: 1,
        id: 'proxy-slot-check',
        name: 'Proxy Slot Check',
        version: '1.0.0',
        versionCode: 1,
        packLib: '>=1.0.0 <2.0.0',
        capabilities: [],
        components: [{ id: 'main', type: 'js', entry: 'main.js' }],
        commands: [{ name: 'hello', component: 'main' }]
    };
    if (placement === 'network') {
        manifest.network = { mode: 'none', proxy: 'http://127.0.0.1:1' };
    } else {
        manifest.proxy = 'http://127.0.0.1:1';
    }
    return JSON.stringify(manifest);
}

test('HTML reserved-tool mirror matches HostMcpToolNames and documents the PROXY_* boundary', () => {
    const html = readFileSync(HTML, 'utf8');
    const hostSource = readFileSync(
        join(HERE, '..', 'app', 'src', 'main', 'java', 'io', 'legado', 'app', 'help', 'pack', 'HostMcpToolNames.kt'),
        'utf8'
    );
    const expected = [
        ...kotlinHostToolNames(hostSource, 'BUILTIN'),
        ...kotlinHostToolNames(hostSource, 'PACK_MANAGEMENT')
    ].sort();
    const actual = htmlReservedTools(html).slice().sort();
    assert.deepEqual(actual, expected, 'HOST_RESERVED_TOOLS must mirror HostMcpToolNames exactly');
    assert.ok(actual.includes('pack_metrics'), 'pack_metrics must be a host-reserved tool name');

    const proxyCodes = [
        'PROXY_INVALID_CONFIG',
        'PROXY_CONTEXT_UNAVAILABLE',
        'PROXY_UNAVAILABLE',
        'PROXY_AUTH_FAILED',
        'PROXY_CONNECT_FAILED',
        'PROXY_CLIENT_LIMIT'
    ];
    for (const code of proxyCodes) {
        assert.ok(html.includes(code), 'the boundary text must document ' + code);
    }
});

test('manifest tools named pack_metrics are rejected as host-reserved (case-insensitive)', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-reserved-'));
    try {
        for (const name of ['pack_metrics', 'PACK_METRICS']) {
            const zipPath = join(directory, name + '.zip');
            writeFileSync(zipPath, buildZip({
                'pack.json': manifestWithToolName(name),
                'main.js': 'globalThis.__packExports = { hello: function () { return 1; } };'
            }));
            const result = runCli(zipPath);
            assert.equal(result.status, 1, 'expected exit code 1 for ' + name + ', stderr=' + result.stderr);
            const report = JSON.parse(result.stdout).packages[0];
            assert.equal(report.ok, false);
            assert.ok(
                report.checks.some(check =>
                    check.code === 'TOOL_CONFLICT' && check.path === '$.mcpTools[0].name'),
                'reserved tool name ' + name + ' must fail with TOOL_CONFLICT, checks=' + JSON.stringify(report.checks)
            );
        }
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('manifest has no proxy slot: top-level and network-level proxy fields are rejected', () => {
    const directory = mkdtempSync(join(tmpdir(), 'pack-check-proxy-slot-'));
    try {
        const cases = [
            { placement: 'top', path: '$.proxy' },
            { placement: 'network', path: '$.network.proxy' }
        ];
        for (const item of cases) {
            const zipPath = join(directory, item.placement + '.zip');
            writeFileSync(zipPath, buildZip({
                'pack.json': manifestWithProxyField(item.placement),
                'main.js': 'globalThis.__packExports = { hello: function () { return 1; } };'
            }));
            const result = runCli(zipPath);
            assert.equal(result.status, 1, 'expected exit code 1 for ' + item.placement + ', stderr=' + result.stderr);
            const report = JSON.parse(result.stdout).packages[0];
            assert.equal(report.ok, false);
            assert.ok(
                report.checks.some(check => check.code === 'MANIFEST_INVALID' && check.path === item.path),
                'proxy field at ' + item.path + ' must be an unknown field, checks=' + JSON.stringify(report.checks)
            );
        }
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});