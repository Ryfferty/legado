#!/usr/bin/env node
/*
 * SPDX-License-Identifier: GPL-3.0-only
 * Part of the Legado fork; see LICENSE in the repository root.
 * Deterministic builder for sample-packs/reference-vectors/.
 *
 * vectors.json is the single source of truth. This script:
 *   - validates the corpus shape and case identities;
 *   - recomputes every `expected` value with node:crypto (an implementation
 *     independent from the pack primitives and from tools/pack-check.html);
 *   - generates main.js (fixed ES5 runtime that calls __packApi primitives),
 *     pack.json (one empty-argument selfTest command per corpus case) and a
 *     deterministic ZIP artifact (fixed entry order, fixed mtime, store only);
 *   - records the artifact SHA-256 and per-entry hashes in artifact.json.
 *
 * Modes:
 *   node tools/build-reference-vectors.mjs [--dir <dir>]           regenerate
 *   node tools/build-reference-vectors.mjs --check [--dir <dir>]   verify
 *
 * Exit codes:
 *   0  regenerated successfully, or --check found every artifact current
 *   1  --check found stale/missing artifacts
 *   2  usage error or invalid corpus (nothing is written)
 *
 * The generator never uses the clock, never touches the network and never
 * reads a report produced by the App or by tools/pack-check.mjs.
 */
import { readFileSync, writeFileSync, existsSync, mkdirSync } from 'node:fs';
import { createHash, createHmac, createCipheriv, createDecipheriv } from 'node:crypto';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = resolve(HERE, '..');
const DEFAULT_DIR = join(REPO_ROOT, 'sample-packs', 'reference-vectors');

const ZIP_MTIME_DATE = 0x5c21; /* 2026-01-01 */
const ZIP_MTIME_TIME = 0x0000;
const ZIP_FLAG_UTF8 = 0x0800;
const MAX_INPUT_BYTES = 16 * 1024 * 1024;
const MAX_CASES = 4096;
const MAX_JSON_DEPTH = 64;

class UsageError extends Error {}
class CorpusError extends Error {
    constructor(code, path, message) {
        super(message);
        this.code = code;
        this.path = path;
    }
}

async function main() {
    const options = parseArgs(process.argv.slice(2));
    if (options.help) {
        printUsage(process.stdout);
        return 0;
    }
    const directory = resolve(options.dir || DEFAULT_DIR);
    const vectorsPath = join(directory, 'vectors.json');
    const raw = readTextFile(vectorsPath, MAX_INPUT_BYTES);
    const corpus = parseCorpus(raw);
    const built = buildArtifacts(corpus);

    const targets = [
        { name: 'main.js', path: join(directory, 'main.js'), bytes: Buffer.from(built.mainJs, 'utf8') },
        { name: 'pack.json', path: join(directory, 'pack.json'), bytes: Buffer.from(built.manifestJson, 'utf8') },
        { name: 'reference-vectors.zip', path: join(directory, 'reference-vectors.zip'), bytes: built.zip },
        { name: 'artifact.json', path: join(directory, 'artifact.json'), bytes: Buffer.from(built.artifactJson, 'utf8') }
    ];

    if (options.check) {
        const stale = [];
        for (const target of targets) {
            if (!existsSync(target.path)) {
                stale.push({ file: target.name, reason: 'missing' });
                continue;
            }
            const actual = readFileSync(target.path);
            if (!actual.equals(target.bytes)) {
                stale.push({
                    file: target.name,
                    reason: 'content differs',
                    expectedSha256: sha256Hex(target.bytes),
                    actualSha256: sha256Hex(actual)
                });
            }
        }
        if (stale.length) {
            process.stderr.write(JSON.stringify({
                ok: false,
                mode: 'check',
                corpusId: corpus.corpusId,
                corpusSha256: built.corpusSha256,
                stale
            }, null, 2) + '\n');
            return 1;
        }
        process.stdout.write(JSON.stringify({
            ok: true,
            mode: 'check',
            corpusId: corpus.corpusId,
            corpusSha256: built.corpusSha256,
            cases: corpus.cases.length,
            artifactSha256: built.artifact.sha256,
            files: targets.map(target => ({
                file: target.name,
                sha256: sha256Hex(target.bytes),
                size: target.bytes.length
            }))
        }, null, 2) + '\n');
        return 0;
    }

    mkdirSync(directory, { recursive: true });
    for (const target of targets) writeFileSync(target.path, target.bytes);
    process.stdout.write(JSON.stringify({
        ok: true,
        mode: 'generate',
        directory,
        corpusId: corpus.corpusId,
        corpusSha256: built.corpusSha256,
        cases: corpus.cases.length,
        artifactSha256: built.artifact.sha256,
        files: targets.map(target => ({
            file: target.name,
            sha256: sha256Hex(target.bytes),
            size: target.bytes.length
        }))
    }, null, 2) + '\n');
    return 0;
}

function parseArgs(argv) {
    const options = { dir: null, check: false, help: false };
    for (let index = 0; index < argv.length; index++) {
        const arg = argv[index];
        if (arg === '--check') options.check = true;
        else if (arg === '--help' || arg === '-h') options.help = true;
        else if (arg === '--dir') {
            index += 1;
            if (index >= argv.length) throw new UsageError('--dir 需要一个目录参数');
            options.dir = argv[index];
        } else if (arg.startsWith('-')) {
            throw new UsageError('未知选项：' + arg);
        } else {
            throw new UsageError('不接受位置参数：' + arg);
        }
    }
    return options;
}

function printUsage(stream) {
    stream.write(
        '用法：\n' +
        '  node tools/build-reference-vectors.mjs [--dir <目录>]\n' +
        '  node tools/build-reference-vectors.mjs --check [--dir <目录>]\n\n' +
        '默认目录：sample-packs/reference-vectors。\n' +
        '默认模式从 vectors.json 生成 main.js、pack.json、reference-vectors.zip、artifact.json；\n' +
        '--check 只比较现有文件是否与 vectors.json 完全一致，不写文件。\n\n' +
        '退出码：0 成功/最新；1 --check 发现过期或缺失；2 用法或语料错误。\n'
    );
}

function readTextFile(file, limit) {
    const bytes = readFileSync(file);
    if (bytes.length > limit) {
        throw new CorpusError('INPUT_TOO_LARGE', file, `input is ${bytes.length} bytes, limit is ${limit}`);
    }
    const text = bytes.toString('utf8');
    if (!Buffer.from(text, 'utf8').equals(bytes)) {
        throw new CorpusError('INPUT_NOT_UTF8', file, 'file is not valid UTF-8');
    }
    return text;
}

/* ------------------------------------------------------------------ */
/* Corpus validation                                                  */
/* ------------------------------------------------------------------ */

function parseCorpus(text) {
    let value;
    try {
        value = JSON.parse(text);
    } catch (error) {
        throw new CorpusError('INVALID_JSON', '$', 'cannot parse vectors.json: ' + error.message);
    }
    assertMaxDepth(value, MAX_JSON_DEPTH, '$');
    requireObject(value, '$');
    checkAllowed(value, ['schemaVersion', 'corpusId', 'pack', 'cases'], '$');
    if (value.schemaVersion !== 1) throw invalid('$.schemaVersion', 'schemaVersion must be 1');
    const corpusId = requireNonEmptyString(value, 'corpusId', '$', 128);
    const pack = parsePack(value.pack);
    if (!Array.isArray(value.cases)) throw invalid('$.cases', 'cases must be an array');
    if (value.cases.length === 0) throw invalid('$.cases', 'cases must not be empty');
    if (value.cases.length > MAX_CASES) {
        throw invalid('$.cases', `cases must not exceed ${MAX_CASES}`);
    }
    const cases = value.cases.map((item, index) => parseCase(item, `$.cases[${index}]`));
    const ids = new Set();
    const names = new Set();
    for (const item of cases) {
        if (ids.has(item.id)) throw invalid('$.cases', `duplicate case id '${item.id}'`);
        ids.add(item.id);
        if (names.has(item.selfTestName)) {
            throw invalid('$.cases', `duplicate selfTestName '${item.selfTestName}'`);
        }
        names.add(item.selfTestName);
    }
    return { schemaVersion: 1, corpusId, pack, cases };
}

function parsePack(pack) {
    requireObject(pack, '$.pack');
    checkAllowed(pack, [
        'id', 'name', 'version', 'versionCode', 'packLib',
        'description', 'author'
    ], '$.pack');
    const id = requireNonEmptyString(pack, 'id', '$.pack', 64);
    if (!/^[a-z][a-z0-9_-]{0,63}$/.test(id)) throw invalid('$.pack.id', 'invalid pack id');
    const name = requireNonEmptyString(pack, 'name', '$.pack', 128);
    const version = requireNonEmptyString(pack, 'version', '$.pack', 64);
    if (!/^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$/.test(version)) {
        throw invalid('$.pack.version', 'invalid version');
    }
    if (!Number.isInteger(pack.versionCode) || pack.versionCode < 1) {
        throw invalid('$.pack.versionCode', 'versionCode must be an integer >= 1');
    }
    const packLib = requireNonEmptyString(pack, 'packLib', '$.pack', 256);
    if (packLib !== '>=1.0.0 <2.0.0') {
        throw invalid('$.pack.packLib', 'this corpus is frozen for packLib \">=1.0.0 <2.0.0\"');
    }
    const description = optionalString(pack, 'description', '$.pack', 1024) || '';
    const author = optionalString(pack, 'author', '$.pack', 128) || '';
    return { id, name, version, versionCode: pack.versionCode, packLib, description, author };
}

const OPERATIONS = new Set([
    'cryptoDigest', 'cryptoHmac', 'cryptoCipher', 'cryptoDecipher'
]);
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
const STATUSES = new Set([
    'PASS', 'FAIL', 'ERROR', 'TIMEOUT', 'SKIP', 'UNVERIFIED', 'UNKNOWN'
]);

function parseCase(item, path) {
    requireObject(item, path);
    checkAllowed(item, [
        'id', 'selfTestName', 'operation', 'input', 'expected',
        'resultEncoding', 'environmentPolicy', 'provenance'
    ], path);
    const id = requireNonEmptyString(item, 'id', path, 64);
    if (!/^[a-z][a-z0-9_-]{0,63}$/.test(id)) {
        throw invalid(path + '.id', 'case id must match [a-z][a-z0-9_-]{0,63}');
    }
    const selfTestName = item.selfTestName == null
        ? id
        : requireNonEmptyString(item, 'selfTestName', path, 64);
    if (!/^[a-z][a-z0-9_-]{0,63}$/.test(selfTestName)) {
        throw invalid(path + '.selfTestName', 'selfTestName must match [a-z][a-z0-9_-]{0,63}');
    }
    const operation = requireNonEmptyString(item, 'operation', path, 64);
    if (!OPERATIONS.has(operation)) {
        throw invalid(path + '.operation', `unsupported operation '${operation}'`);
    }
    const input = parseInput(item.input, operation, path + '.input');
    const expected = requireNonEmptyString(item, 'expected', path, 4096);
    const resultEncoding = requireNonEmptyString(item, 'resultEncoding', path, 16);
    if (!RESULT_ENCODINGS.has(resultEncoding)) {
        throw invalid(path + '.resultEncoding', `unsupported resultEncoding '${resultEncoding}'`);
    }
    const environmentPolicy = parseEnvironmentPolicy(item.environmentPolicy, path + '.environmentPolicy');
    if (!item.provenance || typeof item.provenance !== 'object' || Array.isArray(item.provenance)) {
        throw invalid(path + '.provenance', 'provenance must be an object');
    }
    const provenance = item.provenance;
    if (typeof provenance.source !== 'string' || provenance.source.length === 0) {
        throw invalid(path + '.provenance.source', 'provenance.source must be a non-empty string');
    }
    return {
        id,
        selfTestName,
        operation,
        input,
        expected,
        resultEncoding,
        environmentPolicy,
        provenance
    };
}

function parseInput(input, operation, path) {
    requireObject(input, path);
    if (operation === 'cryptoDigest') {
        checkAllowed(input, ['algorithm', 'data'], path);
        return {
            algorithm: requireNonEmptyString(input, 'algorithm', path, 64),
            data: parseByteString(input.data, path + '.data')
        };
    }
    if (operation === 'cryptoHmac') {
        checkAllowed(input, ['algorithm', 'key', 'data'], path);
        return {
            algorithm: requireNonEmptyString(input, 'algorithm', path, 64),
            key: parseByteString(input.key, path + '.key'),
            data: parseByteString(input.data, path + '.data')
        };
    }
    checkAllowed(input, ['spec', 'key', 'iv', 'data'], path);
    const spec = requireNonEmptyString(input, 'spec', path, 64);
    if (!input.iv) {
        if (input.iv !== null && input.iv !== undefined) {
            throw invalid(path + '.iv', 'iv must be an encoded string object or null');
        }
    }
    return {
        spec,
        key: parseByteString(input.key, path + '.key'),
        iv: input.iv == null ? null : parseByteString(input.iv, path + '.iv'),
        data: parseByteString(input.data, path + '.data')
    };
}

function parseByteString(value, path) {
    requireObject(value, path);
    checkAllowed(value, ['encoding', 'value'], path);
    const encoding = requireNonEmptyString(value, 'encoding', path, 16);
    if (encoding !== 'utf8' && encoding !== 'hex' && encoding !== 'base64') {
        throw invalid(path + '.encoding', `unsupported encoding '${encoding}'`);
    }
    if (typeof value.value !== 'string') throw invalid(path + '.value', 'value must be a string');
    decodeByteString(value, path);
    return { encoding, value: value.value };
}

function parseEnvironmentPolicy(policy, path) {
    if (policy === 'deterministic') return 'deterministic';
    requireObject(policy, path);
    checkAllowed(policy, Array.from(ENV_POLICY_FIELDS), path);
    const kind = requireNonEmptyString(policy, 'kind', path, 64);
    if (!ENV_POLICY_KINDS.has(kind)) {
        throw invalid(path + '.kind', `unsupported environment policy kind '${kind}'`);
    }
    const appliesTo = requireNonEmptyString(policy, 'appliesTo', path, 32);
    if (appliesTo !== 'node-vm' && appliesTo !== 'app-rhino') {
        throw invalid(path + '.appliesTo', 'appliesTo must be node-vm or app-rhino');
    }
    const status = requireNonEmptyString(policy, 'status', path, 16);
    if (!STATUSES.has(status)) throw invalid(path + '.status', `unsupported status '${status}'`);
    if (status === 'PASS') {
        throw invalid(path + '.status', 'environment policies must describe a non-PASS difference');
    }
    const code = requireNonEmptyString(policy, 'code', path, 64);
    const messageIncludes = requireNonEmptyString(policy, 'messageIncludes', path, 256);
    const reasonCode = requireNonEmptyString(policy, 'reasonCode', path, 64);
    if (!/^[A-Z][A-Z0-9_]{0,63}$/.test(reasonCode)) {
        throw invalid(path + '.reasonCode', 'reasonCode must be upper snake case');
    }
    return { kind, appliesTo, status, code, messageIncludes, reasonCode };
}

function requireObject(value, path) {
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
        throw invalid(path, 'must be an object');
    }
}

function requireNonEmptyString(object, key, path, maxLength) {
    const value = object[key];
    if (typeof value !== 'string' || value.length === 0) {
        throw invalid(path + '.' + key, 'must be a non-empty string');
    }
    if (value.length > maxLength) {
        throw invalid(path + '.' + key, `must not exceed ${maxLength} characters`);
    }
    return value;
}

function optionalString(object, key, path, maxLength) {
    const value = object[key];
    if (value === undefined) return null;
    if (typeof value !== 'string') throw invalid(path + '.' + key, 'must be a string');
    if (value.length > maxLength) throw invalid(path + '.' + key, `must not exceed ${maxLength} characters`);
    return value;
}

function checkAllowed(object, allowed, path) {
    const set = new Set(allowed);
    for (const key of Object.keys(object)) {
        if (!set.has(key)) {
            throw new CorpusError('SCHEMA_UNMAPPED_FIELD', path + '.' + key, `unknown field '${key}'`);
        }
    }
}

function invalid(path, message) {
    return new CorpusError('CORPUS_INVALID', path, message);
}

function assertMaxDepth(value, maxDepth, path) {
    const stack = [[value, 0, path]];
    while (stack.length) {
        const [current, depth, currentPath] = stack.pop();
        if (current === null || typeof current !== 'object') continue;
        if (depth > maxDepth) {
            throw new CorpusError('JSON_TOO_DEEP', currentPath, `JSON depth exceeds ${maxDepth}`);
        }
        if (Array.isArray(current)) {
            for (let index = 0; index < current.length; index++) {
                stack.push([current[index], depth + 1, `${currentPath}[${index}]`]);
            }
        } else {
            for (const key of Object.keys(current)) {
                stack.push([current[key], depth + 1, currentPath + '.' + key]);
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Canonical JSON and digests                                         */
/* ------------------------------------------------------------------ */

function canonicalJson(value) {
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
    throw new CorpusError('CANONICALIZE_FAILED', '$', `cannot canonicalize value of type ${type}`);
}

function sha256Hex(bytes) {
    return createHash('sha256').update(bytes).digest('hex');
}

function corpusDigest(corpus) {
    return sha256Hex(Buffer.from(canonicalJson(corpus), 'utf8'));
}

/* ------------------------------------------------------------------ */
/* Independent expected-value computation (node:crypto)               */
/* ------------------------------------------------------------------ */

const DIGEST_ALGORITHMS = new Map([
    ['MD5', 'md5'],
    ['SHA-1', 'sha1'],
    ['SHA-224', 'sha224'],
    ['SHA-256', 'sha256'],
    ['SHA-384', 'sha384'],
    ['SHA-512', 'sha512'],
    ['SHA3-256', 'sha3-256'],
    ['SHA3-512', 'sha3-512']
]);

const HMAC_ALGORITHMS = new Map([
    ['HmacMD5', 'md5'],
    ['HmacSHA1', 'sha1'],
    ['HmacSHA224', 'sha224'],
    ['HmacSHA256', 'sha256'],
    ['HmacSHA384', 'sha384'],
    ['HmacSHA512', 'sha512']
]);

function decodeByteString(byteString, path) {
    const { encoding, value } = byteString;
    if (encoding === 'utf8') return Buffer.from(value, 'utf8');
    if (encoding === 'hex') {
        if (value.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(value)) {
            throw invalid(path + '.value', 'hex value must have an even number of hex digits');
        }
        return Buffer.from(value, 'hex');
    }
    if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(value)) {
        throw invalid(path + '.value', 'value is not canonical padded Base64');
    }
    const decoded = Buffer.from(value, 'base64');
    if (decoded.toString('base64') !== value) {
        throw invalid(path + '.value', 'value is not canonical padded Base64');
    }
    return decoded;
}

function encodeResult(bytes, resultEncoding) {
    return resultEncoding === 'hex' ? bytes.toString('hex') : bytes.toString('base64');
}

function computeExpectedForCase(corpusCase) {
    const { operation, input, resultEncoding } = corpusCase;
    if (operation === 'cryptoDigest') {
        const algorithm = DIGEST_ALGORITHMS.get(input.algorithm);
        if (!algorithm) {
            throw invalid('$.cases', `no independent digest verifier for '${input.algorithm}'`);
        }
        const digest = createHash(algorithm).update(decodeByteString(input.data, '$.input.data')).digest();
        return encodeResult(digest, resultEncoding);
    }
    if (operation === 'cryptoHmac') {
        const algorithm = HMAC_ALGORITHMS.get(input.algorithm);
        if (!algorithm) {
            throw invalid('$.cases', `no independent HMAC verifier for '${input.algorithm}'`);
        }
        const mac = createHmac(algorithm, decodeByteString(input.key, '$.input.key'))
            .update(decodeByteString(input.data, '$.input.data'))
            .digest();
        return encodeResult(mac, resultEncoding);
    }
    return computeCipherExpected(corpusCase, operation === 'cryptoCipher');
}

function computeCipherExpected(corpusCase, encrypt) {
    const { input, resultEncoding } = corpusCase;
    const spec = input.spec.trim();
    const parts = spec.split('/');
    if (parts.length < 2 || parts.length > 3 || parts.some(part => part.trim() === '')) {
        throw invalid('$.input.spec', 'spec must be ALG/MODE[/PADDING] for the independent verifier');
    }
    const algorithmToken = parts[0].trim().toUpperCase();
    if (algorithmToken !== 'AES') {
        throw invalid('$.input.spec', `independent verifier only covers AES, got '${algorithmToken}'`);
    }
    const mode = parts[1].trim().toUpperCase();
    const padding = parts.length === 3 ? parts[2].trim().toUpperCase() : 'PKCS5PADDING';
    if (mode !== 'ECB' && mode !== 'CBC' && mode !== 'CTR') {
        throw invalid('$.input.spec', `independent verifier does not cover mode '${mode}'`);
    }
    if (padding !== 'NOPADDING' && padding !== 'PKCS5PADDING' && padding !== 'PKCS7PADDING') {
        throw invalid('$.input.spec', `independent verifier does not cover padding '${padding}'`);
    }
    const key = decodeByteString(input.key, '$.input.key');
    if (key.length !== 16 && key.length !== 24 && key.length !== 32) {
        throw invalid('$.input.key', 'AES key must be 16, 24 or 32 bytes');
    }
    const nodeAlgorithm = `aes-${key.length * 8}-${mode.toLowerCase()}`;
    const iv = input.iv == null ? null : decodeByteString(input.iv, '$.input.iv');
    if (mode === 'ECB' && iv != null) throw invalid('$.input.iv', 'ECB does not accept an IV');
    if (mode !== 'ECB' && (iv == null || iv.length !== 16)) {
        throw invalid('$.input.iv', `${mode} requires a 16-byte IV`);
    }
    const data = decodeByteString(input.data, '$.input.data');
    let output;
    try {
        const cipher = encrypt
            ? createCipheriv(nodeAlgorithm, key, iv)
            : createDecipheriv(nodeAlgorithm, key, iv);
        if (padding === 'NOPADDING') cipher.setAutoPadding(false);
        output = Buffer.concat([cipher.update(data), cipher.final()]);
    } catch (error) {
        throw invalid('$.cases', `independent verifier failed: ${error.message}`);
    }
    return encodeResult(output, resultEncoding);
}

/* ------------------------------------------------------------------ */
/* Generated pack artifacts                                           */
/* ------------------------------------------------------------------ */

function preparedArgs(corpusCase) {
    const { operation, input } = corpusCase;
    if (operation === 'cryptoDigest') {
        return {
            algorithm: input.algorithm,
            dataBase64: decodeByteString(input.data, '$.input.data').toString('base64')
        };
    }
    if (operation === 'cryptoHmac') {
        return {
            algorithm: input.algorithm,
            keyBase64: decodeByteString(input.key, '$.input.key').toString('base64'),
            dataBase64: decodeByteString(input.data, '$.input.data').toString('base64')
        };
    }
    return {
        spec: input.spec,
        keyBase64: decodeByteString(input.key, '$.input.key').toString('base64'),
        ivBase64: input.iv == null ? null : decodeByteString(input.iv, '$.input.iv').toString('base64'),
        dataBase64: decodeByteString(input.data, '$.input.data').toString('base64')
    };
}

function buildArtifacts(corpus) {
    const corpusSha256 = corpusDigest(corpus);
    const table = {
        corpusId: corpus.corpusId,
        corpusSha256,
        cases: corpus.cases.map(item => {
            const expectedNow = computeExpectedForCase(item);
            if (expectedNow !== item.expected) {
                throw invalid(
                    `$.cases['${item.id}'].expected`,
                    `frozen expected '${item.expected}' does not match independent node:crypto result '${expectedNow}'`
                );
            }
            return {
                id: item.id,
                operation: item.operation,
                inputSha256: sha256Hex(Buffer.from(canonicalJson(item.input), 'utf8')),
                args: preparedArgs(item),
                resultEncoding: item.resultEncoding
            };
        })
    };
    const manifest = buildManifest(corpus);
    const mainJs = buildMainJs(table);
    const manifestJson = JSON.stringify(manifest, null, 4) + '\n';
    const zipEntries = [
        { name: 'pack.json', bytes: Buffer.from(manifestJson, 'utf8') },
        { name: 'main.js', bytes: Buffer.from(mainJs, 'utf8') }
    ];
    const zip = buildStoreZip(zipEntries);
    const artifact = {
        schemaVersion: 1,
        artifact: 'reference-vectors.zip',
        sha256: sha256Hex(zip),
        size: zip.length,
        corpusSha256,
        entries: zipEntries.map(entry => ({
            name: entry.name,
            method: 'store',
            mtime: '2026-01-01T00:00:00Z',
            size: entry.bytes.length,
            sha256: sha256Hex(entry.bytes)
        })),
        generatedBy: 'tools/build-reference-vectors.mjs',
        note: 'ZIP 条目顺序固定为 pack.json→main.js，mtime 固定为 2026-01-01T00:00:00Z，store 无压缩；本文件记录 artifact SHA-256，避免把 ZIP 元数据随机性当向量变化。'
    };
    const artifactJson = JSON.stringify(artifact, null, 2) + '\n';
    return { corpusSha256, table, mainJs, manifestJson, zip, artifact, artifactJson };
}

function buildManifest(corpus) {
    const pack = corpus.pack;
    return {
        schemaVersion: 1,
        id: pack.id,
        name: pack.name,
        version: pack.version,
        versionCode: pack.versionCode,
        packLib: pack.packLib,
        description: pack.description,
        author: pack.author,
        capabilities: ['CRYPTO', 'SELF_TEST'],
        components: [
            { id: 'main', type: 'js', entry: 'main.js' }
        ],
        commands: corpus.cases.map(item => ({
            name: item.id,
            component: 'main',
            description: `固定向量 ${item.id}: ${item.operation}`
        })),
        selfTests: corpus.cases.map(item => ({
            name: item.selfTestName,
            command: item.id,
            timeoutMs: 10000
        }))
    };
}

function buildMainJs(table) {
    const tableJson = canonicalJson(table);
    return [
        '// Generated by tools/build-reference-vectors.mjs. Do not edit by hand.',
        '// corpusId: ' + table.corpusId,
        '// corpusSha256: ' + table.corpusSha256,
        '// Regenerate: node tools/build-reference-vectors.mjs',
        '// The embedded table is derived from sample-packs/reference-vectors/vectors.json;',
        '// every command recomputes its result through __packApi, so a stale generator',
        '// cannot answer with the frozen expected value.',
        'var REFERENCE_CORPUS = ' + tableJson + ';',
        '',
        'var REFERENCE_CASE_BY_ID = {};',
        'for (var ci = 0; ci < REFERENCE_CORPUS.cases.length; ci++) {',
        '    REFERENCE_CASE_BY_ID[REFERENCE_CORPUS.cases[ci].id] = REFERENCE_CORPUS.cases[ci];',
        '}',
        '',
        'function base64ToBytes(text) {',
        '    var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";',
        '    var out = [];',
        '    var buffer = 0;',
        '    var bits = 0;',
        '    for (var i = 0; i < text.length; i++) {',
        '        var ch = text.charAt(i);',
        '        if (ch === "=") break;',
        '        var value = alphabet.indexOf(ch);',
        '        if (value < 0) throw new Error("invalid base64 from __packApi");',
        '        buffer = (buffer << 6) | value;',
        '        bits += 6;',
        '        if (bits >= 8) {',
        '            bits -= 8;',
        '            out.push((buffer >> bits) & 255);',
        '            buffer = buffer & ((1 << bits) - 1);',
        '        }',
        '    }',
        '    return out;',
        '}',
        '',
        'function bytesToHex(bytes) {',
        '    var hex = "";',
        '    for (var i = 0; i < bytes.length; i++) {',
        '        var part = bytes[i].toString(16);',
        '        hex += part.length === 1 ? "0" + part : part;',
        '    }',
        '    return hex;',
        '}',
        '',
        'function runCase(entry) {',
        '    var args = entry.args;',
        '    var raw;',
        '    if (entry.operation === "cryptoDigest") {',
        '        raw = __packApi.cryptoDigest(args.algorithm, args.dataBase64);',
        '    } else if (entry.operation === "cryptoHmac") {',
        '        raw = __packApi.cryptoHmac(args.algorithm, args.keyBase64, args.dataBase64);',
        '    } else if (entry.operation === "cryptoCipher") {',
        '        raw = __packApi.cryptoCipher(args.spec, args.keyBase64, args.ivBase64, args.dataBase64);',
        '    } else if (entry.operation === "cryptoDecipher") {',
        '        raw = __packApi.cryptoDecipher(args.spec, args.keyBase64, args.ivBase64, args.dataBase64);',
        '    } else {',
        '        throw new Error("unknown operation: " + entry.operation);',
        '    }',
        '    if (entry.resultEncoding === "hex") return bytesToHex(base64ToBytes(raw));',
        '    if (entry.resultEncoding === "base64") return raw;',
        '    throw new Error("unknown result encoding: " + entry.resultEncoding);',
        '}',
        '',
        'function makeCommand(caseId) {',
        '    return function () {',
        '        var entry = REFERENCE_CASE_BY_ID[caseId];',
        '        if (!entry) throw new Error("unknown case: " + caseId);',
        '        return {',
        '            corpusId: REFERENCE_CORPUS.corpusId,',
        '            corpusSha256: REFERENCE_CORPUS.corpusSha256,',
        '            caseId: entry.id,',
        '            inputSha256: entry.inputSha256,',
        '            operation: entry.operation,',
        '            result: runCase(entry)',
        '        };',
        '    };',
        '}',
        '',
        'var REFERENCE_EXPORTS = {};',
        'for (var ei = 0; ei < REFERENCE_CORPUS.cases.length; ei++) {',
        '    var exportId = REFERENCE_CORPUS.cases[ei].id;',
        '    REFERENCE_EXPORTS[exportId] = makeCommand(exportId);',
        '}',
        'globalThis.__packExports = REFERENCE_EXPORTS;',
        ''
    ].join('\n');
}

/* ------------------------------------------------------------------ */
/* Deterministic store-only ZIP writer                                */
/* ------------------------------------------------------------------ */

const CRC_TABLE = (() => {
    const table = new Uint32Array(256);
    for (let index = 0; index < 256; index++) {
        let value = index;
        for (let bit = 0; bit < 8; bit++) {
            value = (value & 1) ? (0xedb88320 ^ (value >>> 1)) : (value >>> 1);
        }
        table[index] = value >>> 0;
    }
    return table;
})();

function crc32(bytes) {
    let crc = 0xffffffff;
    for (let index = 0; index < bytes.length; index++) {
        crc = CRC_TABLE[(crc ^ bytes[index]) & 0xff] ^ (crc >>> 8);
    }
    return (crc ^ 0xffffffff) >>> 0;
}

function buildStoreZip(entries) {
    const localParts = [];
    const centralParts = [];
    let offset = 0;
    for (const entry of entries) {
        const name = Buffer.from(entry.name, 'utf8');
        const data = entry.bytes;
        const crc = crc32(data);
        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4);
        local.writeUInt16LE(ZIP_FLAG_UTF8, 6);
        local.writeUInt16LE(0, 8);
        local.writeUInt16LE(ZIP_MTIME_TIME, 10);
        local.writeUInt16LE(ZIP_MTIME_DATE, 12);
        local.writeUInt32LE(crc, 14);
        local.writeUInt32LE(data.length, 18);
        local.writeUInt32LE(data.length, 22);
        local.writeUInt16LE(name.length, 26);
        local.writeUInt16LE(0, 28);
        localParts.push(local, name, data);

        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(20, 4);
        central.writeUInt16LE(20, 6);
        central.writeUInt16LE(ZIP_FLAG_UTF8, 8);
        central.writeUInt16LE(0, 10);
        central.writeUInt16LE(ZIP_MTIME_TIME, 12);
        central.writeUInt16LE(ZIP_MTIME_DATE, 14);
        central.writeUInt32LE(crc, 16);
        central.writeUInt32LE(data.length, 20);
        central.writeUInt32LE(data.length, 24);
        central.writeUInt16LE(name.length, 28);
        central.writeUInt16LE(0, 30);
        central.writeUInt16LE(0, 32);
        central.writeUInt16LE(0, 34);
        central.writeUInt16LE(0, 36);
        central.writeUInt32LE(0, 38);
        central.writeUInt32LE(offset, 42);
        centralParts.push(central, name);
        offset += local.length + name.length + data.length;
    }
    const centralSize = centralParts.reduce((sum, part) => sum + part.length, 0);
    const end = Buffer.alloc(22);
    end.writeUInt32LE(0x06054b50, 0);
    end.writeUInt16LE(0, 4);
    end.writeUInt16LE(0, 6);
    end.writeUInt16LE(entries.length, 8);
    end.writeUInt16LE(entries.length, 10);
    end.writeUInt32LE(centralSize, 12);
    end.writeUInt32LE(offset, 16);
    end.writeUInt16LE(0, 20);
    return Buffer.concat([...localParts, ...centralParts, end]);
}
main().then(code => { process.exitCode = code; }).catch(error => {
    if (error instanceof UsageError) {
        process.stderr.write(error.message + '\n\n');
        printUsage(process.stderr);
        process.exitCode = 2;
        return;
    }
    if (error instanceof CorpusError) {
        process.stderr.write(JSON.stringify({
            ok: false,
            error: { code: error.code, path: error.path, message: error.message }
        }, null, 2) + '\n');
        process.exitCode = 2;
        return;
    }
    process.stderr.write((error && error.stack ? error.stack : String(error)) + '\n');
    process.exitCode = 2;
});
