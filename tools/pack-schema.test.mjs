#!/usr/bin/env node
/*
 * Regression tests for docs/pack.schema.json (editor schema for pack.json).
 *
 * Run with:
 *   node --test tools/pack-schema.test.mjs
 *
 * The tests use only node built-ins. They:
 *   1. validate the schema itself is closed (additionalProperties=false) and
 *      its top-level field set equals PackManifestParser.TOP_LEVEL_FIELDS;
 *   2. compare schema enums/field sets with the constants mirrored in
 *      tools/pack-check.html (capabilities, native ABI/mode, TLS presets,
 *      UI kinds, network fields, tasks and deviceProfile fields) so the editor
 *      schema and the offline checker cannot drift;
 *   3. validate positive/negative fixtures in docs/fixtures/pack-schema with a
 *      small JSON Schema (draft 2020-12 subset) evaluator;
 *   4. run the TLS fixtures and the full positive fixtures through the same
 *      shared core extracted from tools/pack-check.html, including the
 *      invalid uppercase/unknown and duplicate-key cases.
 *
 * tools/pack-check.html validates the complete parser manifest surface now,
 * including the parser-only sections `tasks` and `deviceProfile`. The schema
 * covers the same fields per PackManifestParser and docs/pack-spec.md; this
 * test asserts field-for-field parity (no schema-only or pack-check-only
 * top-level fields and matching section allowlists).
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { webcrypto } from 'node:crypto';
import { Buffer } from 'node:buffer';
import * as vm from 'node:vm';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = join(HERE, '..');
const SCHEMA_PATH = join(REPO, 'docs', 'pack.schema.json');
const FIXTURE_DIR = join(REPO, 'docs', 'fixtures', 'pack-schema');
const HTML_PATH = join(HERE, 'pack-check.html');
const PARSER_PATH = join(
    REPO, 'modules', 'pack', 'src', 'main', 'java', 'io', 'legado', 'pack',
    'manifest', 'PackManifestParser.kt'
);
const PACK_MANIFEST_PATH = join(
    REPO, 'modules', 'pack', 'src', 'main', 'java', 'io', 'legado', 'pack',
    'api', 'PackManifest.kt'
);
const DEVICE_PROFILE_PATH = join(
    REPO, 'modules', 'pack', 'src', 'main', 'java', 'io', 'legado', 'pack',
    'api', 'PackDeviceProfile.kt'
);

const schema = JSON.parse(readFileSync(SCHEMA_PATH, 'utf8'));
const html = readFileSync(HTML_PATH, 'utf8');
const parserSource = readFileSync(PARSER_PATH, 'utf8');
const packManifestSource = readFileSync(PACK_MANIFEST_PATH, 'utf8');
const deviceProfileSource = readFileSync(DEVICE_PROFILE_PATH, 'utf8');

/* ------------------------------------------------------------------ */
/* Minimal JSON Schema evaluator (draft 2020-12 subset used by schema) */
/* ------------------------------------------------------------------ */

function resolvePointer(root, ref) {
    assert.ok(ref.startsWith('#/'), 'only local $ref pointers are supported: ' + ref);
    return ref.slice(2).split('/').reduce((node, raw) => {
        const key = raw.replace(/~1/g, '/').replace(/~0/g, '~');
        assert.ok(node && Object.prototype.hasOwnProperty.call(node, key), 'unresolved $ref ' + ref);
        return node[key];
    }, root);
}

function typeMatches(type, value) {
    if (type === 'null') return value === null;
    if (type === 'boolean') return typeof value === 'boolean';
    if (type === 'string') return typeof value === 'string';
    if (type === 'number') return typeof value === 'number' && Number.isFinite(value);
    if (type === 'integer') return typeof value === 'number' && Number.isInteger(value);
    if (type === 'array') return Array.isArray(value);
    if (type === 'object') return value !== null && typeof value === 'object' && !Array.isArray(value);
    throw new Error('unsupported schema type: ' + type);
}

function deepEqualJson(a, b) {
    return JSON.stringify(a) === JSON.stringify(b);
}

function codePointLength(text) {
    return Array.from(text).length;
}

function validate(schemaRoot, instance) {
    const errors = [];

    function check(node, value, path) {
        if (node === true) return;
        if (node === false) {
            errors.push({ path, message: 'forbidden by schema false' });
            return;
        }
        if (node.$ref) {
            check(resolvePointer(schemaRoot, node.$ref), value, path);
        }
        if (node.type !== undefined) {
            const types = Array.isArray(node.type) ? node.type : [node.type];
            if (!types.some(type => typeMatches(type, value))) {
                errors.push({ path, message: 'expected type ' + types.join('|') });
                return;
            }
        }
        if (node.const !== undefined && !deepEqualJson(value, node.const)) {
            errors.push({ path, message: 'expected const ' + JSON.stringify(node.const) });
        }
        if (node.enum !== undefined && !node.enum.some(item => deepEqualJson(item, value))) {
            errors.push({ path, message: 'value not in enum ' + JSON.stringify(node.enum) });
        }
        if (typeof value === 'string') {
            if (node.minLength !== undefined && codePointLength(value) < node.minLength) {
                errors.push({ path, message: 'shorter than minLength ' + node.minLength });
            }
            if (node.maxLength !== undefined && codePointLength(value) > node.maxLength) {
                errors.push({ path, message: 'longer than maxLength ' + node.maxLength });
            }
            if (node.pattern !== undefined && !new RegExp(node.pattern, 'u').test(value)) {
                errors.push({ path, message: 'does not match pattern ' + node.pattern });
            }
        }
        if (typeof value === 'number') {
            if (node.minimum !== undefined && value < node.minimum) {
                errors.push({ path, message: 'below minimum ' + node.minimum });
            }
            if (node.maximum !== undefined && value > node.maximum) {
                errors.push({ path, message: 'above maximum ' + node.maximum });
            }
        }
        if (Array.isArray(value)) {
            if (node.minItems !== undefined && value.length < node.minItems) {
                errors.push({ path, message: 'fewer than minItems ' + node.minItems });
            }
            if (node.maxItems !== undefined && value.length > node.maxItems) {
                errors.push({ path, message: 'more than maxItems ' + node.maxItems });
            }
            if (node.uniqueItems === true) {
                const encoded = value.map(item => JSON.stringify(item));
                if (new Set(encoded).size !== encoded.length) {
                    errors.push({ path, message: 'items are not unique' });
                }
            }
            if (node.items !== undefined) {
                value.forEach((item, index) => check(node.items, item, path + '[' + index + ']'));
            }
            if (node.contains !== undefined) {
                const matched = value.some((item, index) => {
                    const before = errors.length;
                    check(node.contains, item, path + '[' + index + ']');
                    const ok = errors.length === before;
                    errors.length = before;
                    return ok;
                });
                if (!matched) errors.push({ path, message: 'array does not contain a matching item' });
            }
        }
        if (value !== null && typeof value === 'object' && !Array.isArray(value)) {
            const keys = Object.keys(value);
            for (const required of node.required || []) {
                if (!Object.prototype.hasOwnProperty.call(value, required)) {
                    errors.push({ path, message: 'missing required property ' + required });
                }
            }
            const properties = node.properties || {};
            for (const key of keys) {
                const childPath = path + '.' + key;
                if (Object.prototype.hasOwnProperty.call(properties, key)) {
                    check(properties[key], value[key], childPath);
                } else if (node.additionalProperties === false) {
                    errors.push({ path: childPath, message: 'unknown property' });
                } else if (node.additionalProperties && typeof node.additionalProperties === 'object') {
                    check(node.additionalProperties, value[key], childPath);
                }
            }
        }
        for (const sub of node.allOf || []) check(sub, value, path);
        if (node.anyOf) {
            const matched = node.anyOf.some(sub => {
                const before = errors.length;
                check(sub, value, path);
                const ok = errors.length === before;
                errors.length = before;
                return ok;
            });
            if (!matched) errors.push({ path, message: 'does not match anyOf' });
        }
        if (node.oneOf) {
            let matches = 0;
            for (const sub of node.oneOf) {
                const before = errors.length;
                check(sub, value, path);
                if (errors.length === before) matches++;
                errors.length = before;
            }
            if (matches !== 1) errors.push({ path, message: 'matched ' + matches + ' oneOf branches (expected 1)' });
        }
        if (node.not !== undefined) {
            const before = errors.length;
            check(node.not, value, path);
            const matched = errors.length === before;
            errors.length = before;
            if (matched) errors.push({ path, message: 'matched forbidden not schema' });
        }
        if (node.if !== undefined) {
            const before = errors.length;
            check(node.if, value, path);
            const conditionTrue = errors.length === before;
            errors.length = before;
            if (conditionTrue && node.then !== undefined) check(node.then, value, path);
            if (!conditionTrue && node.else !== undefined) check(node.else, value, path);
        }
    }

    check(schemaRoot, instance, '$');
    return errors;
}

function readFixture(name) {
    return readFileSync(join(FIXTURE_DIR, name), 'utf8');
}

function parseFixture(name) {
    return JSON.parse(readFixture(name));
}

/* ------------------------------------------------------------------ */
/* Source mirrors                                                      */
/* ------------------------------------------------------------------ */

function htmlConstArray(name) {
    const match = html.match(new RegExp('const ' + name + ' = Object\\.freeze\\(\\[([\\s\\S]*?)\\]\\);'));
    assert.ok(match, 'pack-check.html must declare ' + name);
    return Array.from(match[1].matchAll(/'([^']+)'/g), item => item[1]);
}

function kotlinStringSet(source, name) {
    const match = source.match(new RegExp(name + ' = setOf\\(([\\s\\S]*?)\\)'));
    assert.ok(match, 'PackManifestParser.kt must declare ' + name);
    return Array.from(match[1].matchAll(/"([^"]+)"/g), item => item[1]);
}

function kotlinDeviceProfilePropertyKeys(source) {
    const match = source.match(/val PROPERTY_KEYS: Set<String>[\s\S]*?setOf\(([\s\S]*?)\)/);
    assert.ok(match, 'PackDeviceProfile.kt must declare PROPERTY_KEYS');
    return Array.from(match[1].matchAll(/"([^"]+)"/g), item => item[1]);
}

function kotlinTaskConstants(source) {
    const start = source.indexOf('data class TaskSpec');
    const end = source.indexOf('data class ToolSpec');
    assert.ok(start >= 0 && end > start, 'PackManifest.kt must declare TaskSpec before ToolSpec');
    const block = source.slice(start, end);
    const maxPerPack = block.match(/const val MAX_PER_PACK: Int = (\d+)/);
    const maxCronChars = block.match(/const val MAX_CRON_CHARS = (\d+)/);
    const maxCronFieldChars = block.match(/const val MAX_CRON_FIELD_CHARS = (\d+)/);
    assert.ok(maxPerPack && maxCronChars && maxCronFieldChars, 'TaskSpec constants must be readable');
    return {
        maxPerPack: Number(maxPerPack[1]),
        maxCronChars: Number(maxCronChars[1]),
        maxCronFieldChars: Number(maxCronFieldChars[1])
    };
}

function kotlinDeviceProfileConstants(source) {
    const maxValue = source.match(/const val MAX_VALUE_CHARS: Int = (\d+)/);
    assert.ok(maxValue, 'PackDeviceProfile.MAX_VALUE_CHARS must be readable');
    return { maxValueChars: Number(maxValue[1]) };
}

/* Shared core loader copied from tools/pack-check.mjs / pack-check.test.mjs:
 * runs the shipped HTML script (cut before initUi()) in a vm context. */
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
function findScript(source, predicate) {
    const pattern = /<script\b([^>]*)>([\s\S]*?)<\/script>/gi;
    let match;
    while ((match = pattern.exec(source)) !== null) {
        const attrs = match[1] || '';
        const body = match[2] || '';
        if (predicate(attrs, body)) return body;
    }
    return null;
}
function loadSharedCore() {
    const mainSource = findScript(html, (attrs, body) =>
        !/type\s*=\s*["']text\/plain/i.test(attrs) &&
        body.includes('class ManifestValidator')
    );
    assert.ok(mainSource, 'cannot extract the main checker script from pack-check.html');
    const call = mainSource.lastIndexOf('initUi();');
    assert.ok(call >= 0, 'pack-check.html layout changed: initUi() not found');
    const exportSource = `
globalThis.__packCheckCore = Object.freeze({
    LIMITS,
    parseStrictJson,
    parseUserScript,
    validateManifestNode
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
        name: 'pack-schema-core-test',
        codeGeneration: { strings: true, wasm: false }
    });
    new vm.Script(mainSource.slice(0, call) + '\n' + exportSource + '\n', {
        filename: HTML_PATH + '#main-script'
    }).runInContext(context);
    assert.ok(context.__packCheckCore, 'the extracted core did not export __packCheckCore');
    return context.__packCheckCore;
}

function validateWithPackCheckCore(core, text) {
    const node = core.parseStrictJson(text, {
        maxDepth: 64,
        maxStringChars: core.LIMITS.maxManifestChars,
        maxElements: core.LIMITS.maxJsonElements
    });
    return core.validateManifestNode(node);
}

/* ------------------------------------------------------------------ */
/* Tests                                                               */
/* ------------------------------------------------------------------ */

test('schema top-level fields equal PackManifestParser.TOP_LEVEL_FIELDS and stay closed', () => {
    assert.equal(schema.$schema, 'https://json-schema.org/draft/2020-12/schema');
    assert.equal(schema.type, 'object');
    assert.equal(schema.additionalProperties, false);

    const parserTopLevel = kotlinStringSet(parserSource, 'TOP_LEVEL_FIELDS');
    const schemaTopLevel = Object.keys(schema.properties);
    assert.deepEqual(schemaTopLevel.slice().sort(), parserTopLevel.slice().sort(),
        'schema top-level properties must match PackManifestParser.TOP_LEVEL_FIELDS');

    // requiredPack is a BookSource field (docs/pack-api.md §9), never a manifest field.
    assert.equal(schemaTopLevel.includes('requiredPacks'), false);
    assert.equal(parserTopLevel.includes('requiredPacks'), false);

    for (const requiredKey of ['schemaVersion', 'id', 'name', 'version', 'versionCode', 'packLib', 'components', 'commands']) {
        assert.ok(schema.required.includes(requiredKey), 'required must include ' + requiredKey);
    }

    const parserNetworkFields = kotlinStringSet(parserSource, 'NETWORK_FIELDS');
    assert.deepEqual(Object.keys(schema.properties.network.properties).slice().sort(), parserNetworkFields.slice().sort(),
        'network properties must match PackManifestParser.NETWORK_FIELDS');
});

test('schema enums and field sets mirror the shared constants in pack-check.html', () => {
    const capabilityEnum = schema.properties.capabilities.items.enum;
    assert.deepEqual(capabilityEnum, htmlConstArray('CAPABILITIES'));

    assert.deepEqual(schema.$defs.tlsPolicy.enum, htmlConstArray('TLS_POLICIES'));
    assert.deepEqual(schema.$defs.tlsPolicy.enum, ['modern', 'compatible', 'restricted']);

    const componentVariants = schema.$defs.component.oneOf;
    const nativeVariant = componentVariants.find(item => item.properties.type.const === 'native');
    assert.deepEqual(nativeVariant.properties.abi.enum, htmlConstArray('NATIVE_ABIS'));
    assert.deepEqual(nativeVariant.properties.mode.enum, htmlConstArray('NATIVE_MODES'));

    assert.deepEqual(Object.keys(schema.properties.ui.properties), htmlConstArray('UI_KINDS'));
    assert.deepEqual(schema.$defs.tlsPolicy.enum, htmlConstArray('TLS_POLICIES'));
    assert.ok(html.includes("new Set(['mode', 'patterns', 'reason', 'tlsPolicy'])"),
        'pack-check.html parseNetwork allow-list must include tlsPolicy');

    // pack-check.html now validates the complete parser manifest surface,
    // including the former parser-only tasks/deviceProfile sections. Assert
    // the diff is empty in both directions and matches PackManifestParser.
    const packCheckTopLevel = htmlConstArray('TOP_LEVEL_FIELDS');
    const schemaTopLevel = Object.keys(schema.properties);
    const parserTopLevel = kotlinStringSet(parserSource, 'TOP_LEVEL_FIELDS');
    for (const field of ['tasks', 'deviceProfile']) {
        assert.ok(packCheckTopLevel.includes(field), 'pack-check top-level field must include ' + field);
        assert.ok(parserTopLevel.includes(field), 'PackManifestParser.TOP_LEVEL_FIELDS must include ' + field);
    }
    const schemaOnly = schemaTopLevel.filter(field => !packCheckTopLevel.includes(field)).sort();
    assert.deepEqual(schemaOnly, [], 'schema and pack-check top-level fields must not differ');
    const packCheckOnly = packCheckTopLevel.filter(field => !schemaTopLevel.includes(field)).sort();
    assert.deepEqual(packCheckOnly, [], 'pack-check and schema top-level fields must not differ');
    assert.deepEqual(packCheckTopLevel.slice().sort(), schemaTopLevel.slice().sort(),
        'pack-check TOP_LEVEL_FIELDS must equal schema properties');
});

test('pack-check.html and schema agree on tasks and deviceProfile field-for-field', () => {
    const parserTaskFields = kotlinStringSet(parserSource, 'TASK_FIELDS').sort();
    const htmlTaskFields = htmlConstArray('TASK_FIELDS').sort();
    assert.deepEqual(htmlTaskFields, parserTaskFields,
        'pack-check TASK_FIELDS must equal PackManifestParser.TASK_FIELDS');
    const schemaTask = schema.$defs.task;
    const schemaTaskFields = Object.keys(schemaTask.properties).sort();
    assert.deepEqual(schemaTaskFields, parserTaskFields,
        'schema task properties must equal PackManifestParser.TASK_FIELDS');
    assert.equal(schema.properties.tasks.items.$ref, '#/$defs/task');
    assert.equal(schemaTask.additionalProperties, false);
    assert.deepEqual(schemaTask.required.slice().sort(), ['command', 'cron', 'name'],
        'schema task required fields must match PackManifestParser.parseTask');
    assert.equal(schemaTask.properties.name.$ref, '#/$defs/commandName');
    assert.equal(schemaTask.properties.command.$ref, '#/$defs/commandName');
    assert.equal(schemaTask.properties.cron.type, 'string');
    assert.equal(schemaTask.properties.description.type, 'string');
    assert.equal(schemaTask.properties.description.maxLength, 512);

    const taskConstants = kotlinTaskConstants(packManifestSource);
    assert.equal(taskConstants.maxPerPack, 8);
    assert.equal(taskConstants.maxCronChars, 64);
    assert.equal(taskConstants.maxCronFieldChars, 16);
    assert.equal(schema.properties.tasks.maxItems, taskConstants.maxPerPack,
        'schema tasks maxItems must equal TaskSpec.MAX_PER_PACK');
    assert.equal(schemaTask.properties.cron.maxLength, taskConstants.maxCronChars,
        'schema task cron maxLength must equal TaskSpec.MAX_CRON_CHARS');

    const parserDeviceProfileFields = kotlinStringSet(parserSource, 'DEVICE_PROFILE_FIELDS').sort();
    const htmlDeviceProfileFields = htmlConstArray('DEVICE_PROFILE_FIELDS').sort();
    assert.deepEqual(htmlDeviceProfileFields, parserDeviceProfileFields,
        'pack-check DEVICE_PROFILE_FIELDS must equal PackManifestParser.DEVICE_PROFILE_FIELDS');
    const schemaDeviceProfileFields = Object.keys(schema.properties.deviceProfile.properties).sort();
    assert.deepEqual(schemaDeviceProfileFields, parserDeviceProfileFields,
        'schema deviceProfile properties must equal PackManifestParser.DEVICE_PROFILE_FIELDS');
    assert.equal(schema.properties.deviceProfile.additionalProperties, false);
    assert.equal(schema.properties.deviceProfile.required, undefined,
        'deviceProfile is optional and all its fields are optional');

    const parserPropertyKeys = kotlinDeviceProfilePropertyKeys(deviceProfileSource).sort();
    const htmlPropertyKeys = htmlConstArray('DEVICE_PROFILE_PROPERTY_KEYS').sort();
    assert.deepEqual(htmlPropertyKeys, parserPropertyKeys,
        'pack-check DEVICE_PROFILE_PROPERTY_KEYS must equal PackDeviceProfile.PROPERTY_KEYS');
    const schemaPropertyKeys = Object.keys(
        schema.properties.deviceProfile.properties.properties.properties
    ).sort();
    assert.deepEqual(schemaPropertyKeys, parserPropertyKeys,
        'schema deviceProfile.properties keys must equal PackDeviceProfile.PROPERTY_KEYS');
    assert.equal(schema.properties.deviceProfile.properties.properties.additionalProperties, false);

    const profileConstants = kotlinDeviceProfileConstants(deviceProfileSource);
    assert.equal(profileConstants.maxValueChars, 256);
    assert.equal(schema.$defs.deviceProfileValue.type, 'string');
    assert.equal(schema.$defs.deviceProfileValue.maxLength, profileConstants.maxValueChars,
        'schema deviceProfileValue maxLength must equal PackDeviceProfile.MAX_VALUE_CHARS');
});

test('positive fixtures validate against docs/pack.schema.json', () => {
    for (const name of [
        'valid-minimal.json',
        'valid-full.json',
        'valid-tls-modern.json',
        'valid-tls-compatible.json',
        'valid-tls-restricted.json',
        'valid-tls-none-restricted.json'
    ]) {
        const errors = validate(schema, parseFixture(name));
        assert.deepEqual(errors, [], name + ' must be valid, got ' + JSON.stringify(errors));
    }
    for (const preset of ['modern', 'compatible', 'restricted']) {
        assert.equal(parseFixture('valid-tls-' + preset + '.json').network.tlsPolicy, preset);
    }
    assert.equal(parseFixture('valid-tls-none-restricted.json').network.mode, 'none');
});

test('negative fixtures fail the schema at the expected path', () => {
    const cases = [
        ['invalid-tls-uppercase.json', '$.network.tlsPolicy'],
        ['invalid-tls-unknown.json', '$.network.tlsPolicy'],
        ['invalid-missing-required.json', '$'],
        ['invalid-unknown-field.json', '$.proxy'],
        ['invalid-network-none-patterns.json', '$.network'],
        ['invalid-ui-page-both.json', '$.ui.pages[0]'],
        ['invalid-capability-gate.json', '$.capabilities']
    ];
    for (const [name, expectedPath] of cases) {
        const errors = validate(schema, parseFixture(name));
        assert.ok(errors.length > 0, name + ' must be rejected');
        assert.ok(
            errors.some(error => error.path === expectedPath ||
                (expectedPath === '$' && error.message.startsWith('missing required'))),
            name + ' must fail at ' + expectedPath + ', got ' + JSON.stringify(errors)
        );
    }
});

test('TLS fixtures match the shared pack-check core (three presets, none combo, invalid/uppercase/duplicate)', () => {
    const core = loadSharedCore();

    for (const preset of ['modern', 'compatible', 'restricted']) {
        const name = 'valid-tls-' + preset + '.json';
        const result = validateWithPackCheckCore(core, readFixture(name));
        assert.equal(result.ok, true, name + ' must pass pack-check, diagnostics=' + JSON.stringify(result.diagnostics));
        assert.equal(result.manifest.network.tlsPolicy, preset);
    }

    const noneRestricted = validateWithPackCheckCore(core, readFixture('valid-tls-none-restricted.json'));
    assert.equal(noneRestricted.ok, true, 'none + tlsPolicy must pass pack-check');
    assert.equal(noneRestricted.manifest.network.mode, 'none');
    assert.equal(noneRestricted.manifest.network.tlsPolicy, 'restricted');

    for (const name of ['invalid-tls-uppercase.json', 'invalid-tls-unknown.json']) {
        const result = validateWithPackCheckCore(core, readFixture(name));
        assert.equal(result.ok, false, name + ' must fail pack-check');
        assert.ok(
            result.diagnostics.some(item => item.code === 'MANIFEST_INVALID' && item.path === '$.network.tlsPolicy'),
            name + ' diagnostics=' + JSON.stringify(result.diagnostics)
        );
    }

    // Duplicate JSON keys are rejected by the strict parser before the model is built.
    const duplicateText = readFixture('invalid-tls-duplicate-key.json');
    assert.ok((duplicateText.match(/"tlsPolicy"/g) || []).length === 2, 'fixture must contain a duplicate key');
    let failure = null;
    try {
        validateWithPackCheckCore(core, duplicateText);
    } catch (error) {
        failure = error;
    }
    assert.ok(failure, 'duplicate tlsPolicy key must be rejected by the strict parser');
    assert.equal(failure.path, '$.network.tlsPolicy');
    assert.ok(String(failure.message).includes('duplicate'), 'got: ' + failure.message);
});

test('positive and negative fixtures agree with the shared pack-check core', () => {
    const core = loadSharedCore();

    for (const name of ['valid-minimal.json', 'valid-full.json']) {
        const result = validateWithPackCheckCore(core, readFixture(name));
        assert.equal(result.ok, true, name + ' must pass pack-check, diagnostics=' + JSON.stringify(result.diagnostics));
    }
    const full = validateWithPackCheckCore(core, readFixture('valid-full.json'));
    assert.equal(full.manifest.tasks.length, 1, 'valid-full tasks must be parsed');
    assert.equal(full.manifest.tasks[0].name, 'tick');
    assert.equal(full.manifest.tasks[0].cron, '* * * * *');
    assert.equal(full.manifest.deviceProfile.packageName, 'io.example.pack');
    assert.equal(full.manifest.deviceProfile.properties['ro.build.version.sdk'], '36');

    for (const name of [
        'invalid-unknown-field.json',
        'invalid-missing-required.json',
        'invalid-network-none-patterns.json',
        'invalid-ui-page-both.json',
        'invalid-capability-gate.json'
    ]) {
        const result = validateWithPackCheckCore(core, readFixture(name));
        assert.equal(result.ok, false, name + ' must fail pack-check');
        assert.ok(result.diagnostics.some(item => item.severity === 'bad'),
            name + ' diagnostics=' + JSON.stringify(result.diagnostics));
    }
});

test('fixtures cover valid/invalid families required by the schema delivery', () => {
    const files = readdirSync(FIXTURE_DIR).sort();
    for (const required of [
        'valid-minimal.json',
        'valid-full.json',
        'valid-tls-modern.json',
        'valid-tls-compatible.json',
        'valid-tls-restricted.json',
        'invalid-tls-uppercase.json',
        'invalid-tls-unknown.json',
        'invalid-tls-duplicate-key.json',
        'invalid-missing-required.json',
        'invalid-unknown-field.json'
    ]) {
        assert.ok(files.includes(required), 'missing fixture ' + required);
    }
});
