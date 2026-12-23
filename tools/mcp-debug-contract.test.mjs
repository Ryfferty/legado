// W4-A F-script: offline protocol contract cross-check for the 24 new host MCP
// tools (批九 O8 / docs/mcp-debug.md) against the source of truth.
//
// Pure Node built-ins only; no network, no Gradle, no mutation. Run from the
// repository root (or anywhere) with:
//   node --test tools/mcp-debug-contract.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function read(rel) {
  return fs.readFileSync(path.join(ROOT, rel), 'utf8');
}

function readJson(rel) {
  return JSON.parse(read(rel));
}

function isPlainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

// ---------------------------------------------------------------------------
// Source parsers
// ---------------------------------------------------------------------------

function parseHostToolNames() {
  const source = read('app/src/main/java/io/legado/app/help/pack/HostMcpToolNames.kt');
  const groups = {};
  const groupRe = /val\s+([A-Za-z0-9_]+)\s*:\s*Set<String>\s*=\s*linkedSetOf\(([\s\S]*?)\)/g;
  let match;
  while ((match = groupRe.exec(source))) {
    const name = match[1];
    const body = match[2];
    const names = [...body.matchAll(/"([a-z0-9_]+)"/g)].map((m) => m[1]);
    groups[name] = names;
  }
  const waveBody = source.match(/val\s+WAVE_NINE\s*:[\s\S]*?apply\s*\{([\s\S]*?)\}/);
  const reservedBody = source.match(/val\s+RESERVED\s*:[\s\S]*?apply\s*\{([\s\S]*?)\}/);
  return {
    source,
    groups,
    waveBody: waveBody ? waveBody[1] : '',
    reservedBody: reservedBody ? reservedBody[1] : '',
  };
}

function parseMcpLayerConstants() {
  const source = read('app/src/main/java/io/legado/app/web/mcp/McpLayerPolicy.kt');
  const objectBlock = source.match(/^object\s+McpLayer\s*\{([\s\S]*?)^\}/m);
  assert.ok(objectBlock, 'McpLayer object block must be parseable');
  const constants = {};
  const constRe = /const\s+val\s+([A-Za-z0-9_]+)\s*=\s*"((?:[^"\\]|\\.)*)"/g;
  let match;
  while ((match = constRe.exec(objectBlock[1]))) {
    constants[match[1]] = match[2].replace(/\\"/g, '"');
  }
  const gateStart = source.indexOf('object McpLayerGate');
  const controlStart = source.indexOf('fun controlLayerLocked()', gateStart);
  const builtinStart = source.indexOf('fun builtinToolDisabled(', controlStart);
  const controlBlock = source.slice(controlStart, builtinStart > controlStart ? builtinStart : source.length);
  const messageMatch = controlBlock.match(/message\s*=\s*"((?:[^"\\]|\\.)*)"/);
  return {
    source,
    constants,
    controlMessage: messageMatch ? messageMatch[1].replace(/\\"/g, '"') : null,
  };
}

function parseCodeObject(rel, objectName) {
  const source = read(rel);
  const block = source.match(
    new RegExp(`^\\s*(?:(?:internal|private|public)\\s+)?object\\s+${objectName}\\s*\\{([\\s\\S]*?)^\\}`, 'm'),
  );
  assert.ok(block, `${objectName} object block must be parseable in ${rel}`);
  const codes = {};
  const constRe = /const\s+val\s+([A-Za-z0-9_]+)\s*=\s*"([^"]+)"/g;
  let match;
  while ((match = constRe.exec(block[1]))) {
    codes[match[1]] = match[2];
  }
  return codes;
}

function parseImportToolCodes() {
  const source = read('app/src/main/java/io/legado/app/web/mcp/McpPackImportTools.kt');
  const codes = {};
  const constRe = /const\s+val\s+(CODE_[A-Z0-9_]+)\s*=\s*"([^"]+)"/g;
  let match;
  while ((match = constRe.exec(source))) {
    codes[match[1]] = match[2];
  }
  return codes;
}

function parseDocToolSections() {
  const doc = read('docs/mcp-debug.md');
  const lines = doc.split(/\r?\n/);
  const sections = [];
  for (let i = 0; i < lines.length; i++) {
    const m = lines[i].match(/^###\s+(\d+\.\d+)\s+`([a-z][a-z0-9_]*)`/);
    if (!m) continue;
    let end = i + 1;
    while (end < lines.length && !/^###?\s/.test(lines[end])) end++;
    sections.push({ number: m[1], name: m[2], start: i, end });
  }
  return { doc, lines, sections };
}

// ---------------------------------------------------------------------------
// 1. HostMcpToolNames five groups: 17/9/13/10/1 = 50 unique; 24 new = 13+10+1
// ---------------------------------------------------------------------------

test('HostMcpToolNames declares five groups 17/9/13/10/1 = 50 unique, 24 new = 13 R + 10 C + 1 E', () => {
  const parsed = parseHostToolNames();
  const g = parsed.groups;
  const expectedCounts = {
    BUILTIN: 17,
    PACK_MANAGEMENT: 9,
    READ_DIAGNOSTIC: 13,
    CONTROL: 10,
    EXECUTION: 1,
  };
  assert.deepEqual(Object.keys(g).sort(), Object.keys(expectedCounts).sort());
  for (const [name, count] of Object.entries(expectedCounts)) {
    assert.equal(g[name].length, count, `${name} count`);
    assert.equal(new Set(g[name]).size, count, `${name} must be unique`);
  }
  const all = [
    ...g.BUILTIN,
    ...g.PACK_MANAGEMENT,
    ...g.READ_DIAGNOSTIC,
    ...g.CONTROL,
    ...g.EXECUTION,
  ];
  assert.equal(all.length, 50);
  assert.equal(new Set(all).size, 50, 'all 50 static host tool names must be unique');
  assert.equal(
    new Set(all.map((n) => n.toLowerCase())).size,
    50,
    'all 50 names must be unique case-insensitively',
  );
  const waveNine = [...g.READ_DIAGNOSTIC, ...g.CONTROL, ...g.EXECUTION];
  assert.equal(waveNine.length, 24);
  assert.equal(new Set(waveNine).size, 24);
  assert.ok(parsed.waveBody.includes('READ_DIAGNOSTIC'), 'WAVE_NINE adds READ_DIAGNOSTIC');
  assert.ok(parsed.waveBody.includes('CONTROL'), 'WAVE_NINE adds CONTROL');
  assert.ok(parsed.waveBody.includes('EXECUTION'), 'WAVE_NINE adds EXECUTION');
  for (const group of ['BUILTIN', 'PACK_MANAGEMENT', 'WAVE_NINE']) {
    assert.ok(parsed.reservedBody.includes(group), `RESERVED adds ${group}`);
  }
});

// ---------------------------------------------------------------------------
// 2. docs/mcp-debug.md: each of 24 new tools has a ### section, exact names
// ---------------------------------------------------------------------------

test('docs/mcp-debug.md has exactly one ### section for each of the 24 new tools and no extras', () => {
  const g = parseHostToolNames().groups;
  const { sections } = parseDocToolSections();
  const names = sections.map((s) => s.name);
  assert.equal(names.length, 24, `expected 24 tool sections, got ${names.length}: ${names.join(',')}`);
  assert.equal(new Set(names).size, 24, `duplicate tool sections: ${names.join(',')}`);
  const expected = new Set([
    ...g.READ_DIAGNOSTIC,
    ...g.CONTROL,
    ...g.EXECUTION,
  ]);
  const actual = new Set(names);
  const missing = [...expected].filter((n) => !actual.has(n));
  const extra = [...actual].filter((n) => !expected.has(n));
  assert.deepEqual(missing, [], `missing doc sections: ${missing.join(',')}`);
  assert.deepEqual(extra, [], `extra doc sections not in WAVE_NINE: ${extra.join(',')}`);

  // Group alignment: 3.x are the 13 R tools, 4.1..4.10 the 10 C tools, pack_call E.
  const readSections = sections.filter((s) => s.number.startsWith('3.')).map((s) => s.name);
  const controlSections = sections
    .filter((s) => s.number.startsWith('4.') && s.name !== 'pack_call')
    .map((s) => s.name);
  const executionSections = sections.filter((s) => s.number.startsWith('4.') && s.name === 'pack_call');
  assert.deepEqual(new Set(readSections), new Set(g.READ_DIAGNOSTIC));
  assert.deepEqual(new Set(controlSections), new Set(g.CONTROL));
  assert.equal(executionSections.length, 1);
  assert.deepEqual(new Set(g.EXECUTION), new Set(['pack_call']));
});

// ---------------------------------------------------------------------------
// 3. Frozen old-26 descriptor snapshot
// ---------------------------------------------------------------------------

test('old26-tools-descriptors.json has 26 unique descriptors matching BUILTIN+PACK_MANAGEMENT', () => {
  const g = parseHostToolNames().groups;
  const snapshot = readJson('app/src/test/resources/mcp/old26-tools-descriptors.json');
  assert.ok(Array.isArray(snapshot), 'snapshot must be a JSON array');
  assert.equal(snapshot.length, 26);
  const names = snapshot.map((entry) => entry.name);
  assert.equal(new Set(names).size, 26, 'snapshot names must be unique');
  const expectedOld = [...g.BUILTIN, ...g.PACK_MANAGEMENT];
  assert.equal(expectedOld.length, 26);
  assert.deepEqual(new Set(names), new Set(expectedOld));
  for (const entry of snapshot) {
    assert.equal(typeof entry.name, 'string');
    assert.ok(isPlainObject(entry.inputSchema), `${entry.name}: inputSchema must be an object`);
    assert.equal(entry.inputSchema.type, 'object', `${entry.name}: inputSchema.type must be object`);
    assert.equal(typeof entry.description, 'string', `${entry.name}: description`);
    assert.ok(entry.description.trim().length > 0, `${entry.name}: description must be non-empty`);
    assert.ok(isPlainObject(entry.annotations), `${entry.name}: annotations`);
  }
});

// ---------------------------------------------------------------------------
// 4. pack-check.html HOST_RESERVED_TOOLS mirror
// ---------------------------------------------------------------------------

test('tools/pack-check.html HOST_RESERVED_TOOLS matches HostMcpToolNames.RESERVED (50, case-insensitive unique)', () => {
  const g = parseHostToolNames().groups;
  const html = read('tools/pack-check.html');
  const block = html.match(/const\s+HOST_RESERVED_TOOLS\s*=\s*Object\.freeze\(\s*\[([\s\S]*?)\]\s*\)\s*;/);
  assert.ok(block, 'HOST_RESERVED_TOOLS definition not found in tools/pack-check.html');
  const names = [...block[1].matchAll(/'([^']+)'|"([^"]+)"/g)].map((m) => m[1] ?? m[2]);
  assert.equal(names.length, 50, 'HOST_RESERVED_TOOLS must contain 50 names');
  assert.equal(new Set(names).size, 50, 'HOST_RESERVED_TOOLS names must be unique');
  assert.equal(
    new Set(names.map((n) => n.toLowerCase())).size,
    50,
    'HOST_RESERVED_TOOLS must be case-insensitively unique',
  );
  const expected = [
    ...g.BUILTIN,
    ...g.PACK_MANAGEMENT,
    ...g.READ_DIAGNOSTIC,
    ...g.CONTROL,
    ...g.EXECUTION,
  ];
  assert.equal(expected.length, 50);
  assert.deepEqual(names, expected, 'HOST_RESERVED_TOOLS must match HostMcpToolNames.RESERVED item by item');
});

// ---------------------------------------------------------------------------
// 5. New MCP error codes appear in docs error enum / fixed failure bodies
// ---------------------------------------------------------------------------

test('new MCP codes from source appear in docs/mcp-debug.md error enum and fixed failure bodies', () => {
  const doc = read('docs/mcp-debug.md');
  const layer = parseMcpLayerConstants();
  const diagnosticCodes = Object.values(
    parseCodeObject('app/src/main/java/io/legado/app/web/mcp/McpDiagnosticsSource.kt', 'McpDiagnosticCodes'),
  );
  const controlCodes = Object.values(
    parseCodeObject('app/src/main/java/io/legado/app/web/mcp/McpControlTools.kt', 'McpControlCodes'),
  );
  const importCodes = Object.values(parseImportToolCodes());
  assert.ok(importCodes.includes('IMPORT_PREVIEW_EXPIRED'));
  assert.ok(importCodes.includes('IMPORT_CONFIRMATION_MISMATCH'));

  // Error-enum table rows of §2.2.
  const enumSection = doc.slice(doc.indexOf('### 2.2'), doc.indexOf('\n## 3.'));
  assert.ok(enumSection.length > 0, '§2.2 error enum section must exist');
  const tableCodes = new Set(
    [...enumSection.matchAll(/^\|\s*`?([A-Z][A-Z0-9_]*)`?\s*\|/gm)].map((m) => m[1]),
  );
  const fixedSection = doc.slice(doc.indexOf('### 1.2'), doc.indexOf('### 1.3'));
  assert.ok(fixedSection.length > 0, '§1.2 authorization section must exist');

  const errorCodes = [
    layer.constants.CONTROL_LAYER_LOCKED,
    layer.constants.TOOL_DISABLED,
    ...diagnosticCodes,
    ...controlCodes,
    ...importCodes,
  ];
  const missingRows = errorCodes.filter((code) => !tableCodes.has(code));
  assert.deepEqual(
    missingRows,
    [],
    `error codes missing from docs §2.2 error enum: ${missingRows.join(',')}`,
  );

  // Fixed reason codes must appear in the §1.2 fixed failure body prose/JSON.
  const fixedReasons = [
    layer.constants.TOKEN_PROTECTION_REQUIRED,
    layer.constants.BUILTIN_TOOL_DISABLED,
    layer.constants.PERMISSION_STORE_UNAVAILABLE,
  ];
  const missingReasons = fixedReasons.filter((reason) => !fixedSection.includes(reason));
  assert.deepEqual(
    missingReasons,
    [],
    `fixed reason codes missing from docs §1.2: ${missingReasons.join(',')}`,
  );
});

// ---------------------------------------------------------------------------
// 6. CONTROL_LAYER_LOCKED / TOOL_DISABLED fixed failure bodies verbatim
// ---------------------------------------------------------------------------

test('CONTROL_LAYER_LOCKED and TOOL_DISABLED fixed guidance/reason match source constants verbatim', () => {
  const doc = read('docs/mcp-debug.md');
  const layer = parseMcpLayerConstants();
  const c = layer.constants;

  // CONTROL_LAYER_LOCKED fixed failure body JSON block in §1.2.
  const controlHeading = doc.search(/\*\*`CONTROL_LAYER_LOCKED`\s*固定失败体\*\*/);
  assert.ok(controlHeading >= 0, 'CONTROL_LAYER_LOCKED fixed failure body heading missing');
  const afterHeading = doc.slice(controlHeading);
  const jsonBlock = afterHeading.match(/```json\s*\n([\s\S]*?)\n```/);
  assert.ok(jsonBlock, 'CONTROL_LAYER_LOCKED fixed failure body JSON block missing');
  const fixedBody = JSON.parse(jsonBlock[1]);
  assert.equal(fixedBody.code, c.CONTROL_LAYER_LOCKED);
  assert.equal(fixedBody.isError, true);
  assert.equal(typeof fixedBody.message, 'string');
  assert.ok(fixedBody.message.trim().length > 0, 'fixed message must be non-empty');
  assert.equal(fixedBody.message, layer.controlMessage, 'fixed message must match McpLayerGate.controlLayerLocked');
  assert.deepEqual(Object.keys(fixedBody).sort(), ['code', 'data', 'isError', 'message']);
  assert.deepEqual(Object.keys(fixedBody.data).sort(), ['guidance', 'reason', 'schemaVersion']);
  assert.equal(fixedBody.data.schemaVersion, 1);
  assert.equal(fixedBody.data.reason, c.TOKEN_PROTECTION_REQUIRED);
  assert.equal(fixedBody.data.guidance, c.CONTROL_GUIDANCE);
  assert.ok(
    doc.includes(`"reason": "${c.TOKEN_PROTECTION_REQUIRED}"`),
    'fixed JSON reason must match TOKEN_PROTECTION_REQUIRED verbatim',
  );
  assert.ok(doc.includes(`"guidance": "${c.CONTROL_GUIDANCE}"`), 'CONTROL_GUIDANCE must appear verbatim');

  // TOOL_DISABLED fixed failure body: code + both reasons + both guidance texts.
  assert.ok(doc.includes(`code="${c.TOOL_DISABLED}"`), 'TOOL_DISABLED code must appear verbatim');
  assert.ok(
    doc.includes(`reason="${c.BUILTIN_TOOL_DISABLED}"`),
    'BUILTIN_TOOL_DISABLED reason must appear verbatim',
  );
  assert.ok(
    doc.includes(`"${c.PERMISSION_STORE_UNAVAILABLE}"`),
    'PERMISSION_STORE_UNAVAILABLE reason must appear verbatim',
  );
  assert.ok(
    doc.includes(c.PERMISSION_STORE_GUIDANCE),
    'PERMISSION_STORE_GUIDANCE must appear verbatim in docs/mcp-debug.md',
  );
  assert.ok(
    doc.includes(c.TOOL_DISABLED_GUIDANCE),
    `TOOL_DISABLED_GUIDANCE must appear verbatim in docs/mcp-debug.md: ${c.TOOL_DISABLED_GUIDANCE}`,
  );
  // The fixed failure body must also be referenced in §2.2 enum rows.
  assert.match(doc, /\|\s*`CONTROL_LAYER_LOCKED`\s*\|[^\n]*TOKEN_PROTECTION_REQUIRED/);
  assert.match(doc, /\|\s*`TOOL_DISABLED`\s*\|[^\n]*BUILTIN_TOOL_DISABLED/);
});

// ---------------------------------------------------------------------------
// 7. Input JSON Schema blocks parse and follow the documented strict shape
// ---------------------------------------------------------------------------

function extractInputSchema(lines, section) {
  let marker = -1;
  for (let i = section.start; i < section.end; i++) {
    if (lines[i].includes('输入 JSON Schema')) {
      marker = i;
      break;
    }
  }
  assert.notEqual(marker, -1, `${section.name}: missing "输入 JSON Schema"`);
  const line = lines[marker];
  const inline = line.match(/`(\{[\s\S]*\})`/);
  if (inline) return inline[1];
  let i = marker + 1;
  while (i < section.end && !lines[i].trim().startsWith('```')) i++;
  assert.ok(i < section.end, `${section.name}: missing fenced JSON schema block`);
  i++;
  const buffer = [];
  while (i < section.end && !lines[i].trim().startsWith('```')) {
    buffer.push(lines[i]);
    i++;
  }
  assert.ok(i < section.end, `${section.name}: unterminated fenced JSON schema block`);
  return buffer.join('\n');
}

function validateSchemaNode(node, pointer, isRoot, errors) {
  if (!isPlainObject(node)) {
    errors.push(`${pointer}: schema node must be an object`);
    return;
  }
  const hasShapeKey = ['type', 'anyOf', 'oneOf', 'allOf', 'enum', '$ref'].some((k) =>
    Object.prototype.hasOwnProperty.call(node, k),
  );
  if (!hasShapeKey) {
    errors.push(`${pointer}: schema node lacks type/anyOf/enum/$ref`);
  }
  const types = Array.isArray(node.type) ? node.type : node.type !== undefined ? [node.type] : [];
  if (node.type !== undefined && types.some((t) => typeof t !== 'string')) {
    errors.push(`${pointer}: type must be a string or array of strings`);
  }

  const walkChild = (child, childPointer) => validateSchemaNode(child, childPointer, false, errors);

  if (types.includes('object')) {
    const hasProperties = Object.prototype.hasOwnProperty.call(node, 'properties');
    const hasAdditional = Object.prototype.hasOwnProperty.call(node, 'additionalProperties');
    if (isRoot) {
      if (node.type !== 'object') errors.push(`${pointer}: root type must be "object"`);
      if (!hasProperties || !isPlainObject(node.properties)) {
        errors.push(`${pointer}: root properties must be an object`);
      }
      if (!Array.isArray(node.required)) {
        errors.push(`${pointer}: root required must be an array`);
      }
      if (hasAdditional) {
        errors.push(`${pointer}: top-level input schema must not declare additionalProperties (docs §3 convention)`);
      }
    } else if (hasProperties) {
      // Fixed-shape nested object: strict declaration per docs §3.
      if (!isPlainObject(node.properties)) {
        errors.push(`${pointer}: properties must be an object`);
      }
      if (!Array.isArray(node.required)) {
        errors.push(`${pointer}: nested fixed-shape object must declare required array`);
      }
      if (node.additionalProperties !== false) {
        errors.push(`${pointer}: nested fixed-shape object must declare additionalProperties:false`);
      }
    } else {
      // Map-style nested object (e.g. toolPermissions/routePermissions).
      if (!hasAdditional || !isPlainObject(node.additionalProperties)) {
        errors.push(`${pointer}: nested object without properties must declare an additionalProperties schema`);
      }
      if (Object.prototype.hasOwnProperty.call(node, 'required')) {
        errors.push(`${pointer}: map-style object must not declare required`);
      }
    }
    if (hasProperties && isPlainObject(node.properties)) {
      const propKeys = Object.keys(node.properties);
      if (node.required !== undefined) {
        if (!Array.isArray(node.required)) {
          errors.push(`${pointer}: required must be an array`);
        } else {
          for (const key of node.required) {
            if (typeof key !== 'string') errors.push(`${pointer}: required entries must be strings`);
            else if (!propKeys.includes(key)) {
              errors.push(`${pointer}: required "${key}" is not declared in properties`);
            }
          }
        }
      }
      for (const [key, value] of Object.entries(node.properties)) {
        if (!isPlainObject(value)) {
          errors.push(`${pointer}.properties.${key}: property schema must be an object`);
          continue;
        }
        walkChild(value, `${pointer}.properties.${key}`);
      }
    }
  }

  if (hasShapeKey && node.type === 'array') {
    if (!Object.prototype.hasOwnProperty.call(node, 'items') || !isPlainObject(node.items)) {
      errors.push(`${pointer}: array must declare items schema`);
    }
  }
  if (isPlainObject(node.items)) walkChild(node.items, `${pointer}[]`);
  for (const comb of ['anyOf', 'oneOf', 'allOf']) {
    if (node[comb] !== undefined) {
      if (!Array.isArray(node[comb]) || node[comb].length === 0) {
        errors.push(`${pointer}.${comb}: must be a non-empty array`);
      } else {
        node[comb].forEach((child, index) => walkChild(child, `${pointer}.${comb}[${index}]`));
      }
    }
  }
  if (isPlainObject(node.additionalProperties)) {
    walkChild(node.additionalProperties, `${pointer}.additionalProperties`);
  }
  if (node.definitions !== undefined) {
    if (!isPlainObject(node.definitions)) {
      errors.push(`${pointer}.definitions: must be an object`);
    } else {
      for (const [key, value] of Object.entries(node.definitions)) {
        walkChild(value, `${pointer}.definitions.${key}`);
      }
    }
  }
}

test('each of the 24 documented input JSON Schemas parses and follows strict object conventions', () => {
  const { lines, sections } = parseDocToolSections();
  assert.equal(sections.length, 24);
  const failures = [];
  for (const section of sections) {
    let raw;
    try {
      raw = extractInputSchema(lines, section);
    } catch (error) {
      failures.push(`${section.name}: ${error.message}`);
      continue;
    }
    let schema;
    try {
      schema = JSON.parse(raw);
    } catch (error) {
      failures.push(`${section.name}: input schema is not valid JSON: ${error.message}`);
      continue;
    }
    const errors = [];
    validateSchemaNode(schema, section.name, true, errors);
    if (Object.prototype.hasOwnProperty.call(schema, 'required')) {
      if (!Array.isArray(schema.required)) {
        errors.push(`${section.name}: root required must be an array`);
      } else {
        const props = isPlainObject(schema.properties) ? Object.keys(schema.properties) : [];
        for (const key of schema.required) {
          if (!props.includes(key)) {
            errors.push(`${section.name}: required "${key}" is not in properties`);
          }
        }
      }
    }
    for (const error of errors) failures.push(error);
  }
  assert.deepEqual(failures, [], `input schema validation failures:\n${failures.join('\n')}`);
});

// ---------------------------------------------------------------------------
// 8. Documented counts (50 static / 24 new / 26 old) match source sets
// ---------------------------------------------------------------------------

test('documented tool counts (24 new, 50 static, 26 old, 13 R + 10 C + 1 E) match source', () => {
  const g = parseHostToolNames().groups;
  const doc = read('docs/mcp-debug.md');
  const newCount = g.READ_DIAGNOSTIC.length + g.CONTROL.length + g.EXECUTION.length;
  const oldCount = g.BUILTIN.length + g.PACK_MANAGEMENT.length;
  const staticCount = oldCount + newCount;
  assert.equal(newCount, 24);
  assert.equal(oldCount, 26);
  assert.equal(staticCount, 50);

  const newMatch = doc.match(/新增\s*\*\*(\d+)\s*个宿主 MCP 工具\*\*/);
  assert.ok(newMatch, 'docs must declare the number of new host MCP tools');
  assert.equal(Number(newMatch[1]), newCount);

  const splitMatch = doc.match(/（(\d+)\s*个 R 只读内省\/观测\s*\+\s*(\d+)\s*个 C 控制\s*\+\s*(\d+)\s*个 E 执行）/);
  assert.ok(splitMatch, 'docs must declare the 13 R + 10 C + 1 E split');
  assert.equal(Number(splitMatch[1]), g.READ_DIAGNOSTIC.length);
  assert.equal(Number(splitMatch[2]), g.CONTROL.length);
  assert.equal(Number(splitMatch[3]), g.EXECUTION.length);

  const oldStaticMatch = doc.match(/(\d+)\s*个旧工具与\s*(\d+)\s*静态工具总表/);
  assert.ok(oldStaticMatch, 'docs must declare old + static totals');
  assert.equal(Number(oldStaticMatch[1]), oldCount);
  assert.equal(Number(oldStaticMatch[2]), staticCount);

  const reservedMatch = doc.match(/含全部\s*(\d+)\s*个静态宿主工具名/);
  assert.ok(reservedMatch, 'docs must declare the 50 reserved static host tool names');
  assert.equal(Number(reservedMatch[1]), staticCount);

  const totalMatch = doc.match(/(\d+)\s*个静态工具总表（(\d+)\s*旧\s*\+\s*(\d+)\s*新）/);
  assert.ok(totalMatch, 'docs must declare the 50 static = 26 old + 24 new table');
  assert.equal(Number(totalMatch[1]), staticCount);
  assert.equal(Number(totalMatch[2]), oldCount);
  assert.equal(Number(totalMatch[3]), newCount);
});
