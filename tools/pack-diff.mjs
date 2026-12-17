#!/usr/bin/env node
/*
 * SPDX-License-Identifier: GPL-3.0-only
 * Part of the Legado fork; see LICENSE in the repository root.
 * Field-level cross-environment diff CLI for X1.
 *
 *   node tools/pack-diff.mjs \
 *     --left <App原件> --left-format mcp \
 *     --right <工具原件> --right-format pack-check \
 *     --corpus <vectors.json> --binding <采集绑定JSON> --out <diff.json>
 *
 * Formats:
 *   mcp        JSON-RPC/CallToolResult carrying PackJson.report
 *              (text envelope and structuredContent must agree)
 *   codec      SelfTestCodec.encode disk report (packRef/dataJson)
 *   pack-check tools/pack-check.mjs --json output
 *
 * Exit codes:
 *   0  every comparable case matches the corpus and any difference is an
 *      explicitly declared environment difference (allVerified may be false)
 *   1  product/input mismatch, unexpected App status, missing case, or an
 *      empty comparison surface
 *   2  usage error, unreadable input, schema error, binding/corpus/artifact
 *      mismatch
 *
 * The CLI only reads local files and never rewrites an input. It never
 * performs network I/O and never executes pack code.
 */
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
    EXCHANGE_KIND,
    EXCHANGE_SCHEMA_VERSION,
    MAX_INPUT_BYTES,
    SchemaError,
    adaptReportText,
    buildExchange,
    finishSide,
    parseBindingText,
    parseCorpusText,
    stableStringify
} from './pack-diff-core.mjs';

class UsageError extends Error {}

const FORMATS = new Set(['mcp', 'codec', 'app-codec', 'pack-check']);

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

    let exitCode = 2;
    try {
        const corpusText = readInput(options.corpus, 'corpus');
        const bindingText = readInput(options.binding, 'binding');
        const leftText = readInput(options.left, 'left');
        const rightText = readInput(options.right, 'right');

        const corpus = parseCorpusText(corpusText);
        const binding = parseBindingText(bindingText);
        const packId = binding.app.packId;

        const left = finishSide(adaptReportText(leftText, options.leftFormat, { packId }), leftText);
        const right = finishSide(adaptReportText(rightText, options.rightFormat, { packId }), rightText);

        const { exchange, exitCode: verdictExit } = buildExchange({ left, right, corpus, binding });
        const text = stableStringify(exchange, 2) + '\n';
        if (options.out) {
            writeFileSync(options.out, text);
            process.stdout.write(summaryText(exchange, options.out) + '\n');
        } else {
            process.stdout.write(text);
        }
        exitCode = verdictExit;
    } catch (error) {
        const payload = {
            schemaVersion: EXCHANGE_SCHEMA_VERSION,
            kind: EXCHANGE_KIND,
            error: error instanceof SchemaError
                ? { code: error.code, path: error.path, message: error.message }
                : { code: 'INTERNAL', path: '$', message: error && error.message ? error.message : String(error) }
        };
        const text = stableStringify(payload, 2) + '\n';
        if (options.out) {
            try {
                writeFileSync(options.out, text);
            } catch (writeError) {
                process.stderr.write('cannot write out file: ' + writeError.message + '\n');
            }
        } else {
            process.stderr.write(text);
        }
        process.stderr.write(`pack-diff: ${payload.error.code} at ${payload.error.path}: ${payload.error.message}\n`);
        exitCode = 2;
    }
    return exitCode;
}

function parseArgs(argv) {
    const options = {
        left: null,
        leftFormat: null,
        right: null,
        rightFormat: null,
        corpus: null,
        binding: null,
        out: null,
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
            if (index >= argv.length) throw new UsageError(`选项 ${arg} 需要一个值`);
            return argv[index];
        };
        if (arg === '--left') options.left = next();
        else if (arg === '--left-format') options.leftFormat = next();
        else if (arg === '--right') options.right = next();
        else if (arg === '--right-format') options.rightFormat = next();
        else if (arg === '--corpus') options.corpus = next();
        else if (arg === '--binding') options.binding = next();
        else if (arg === '--out') options.out = next();
        else if (arg.startsWith('-')) throw new UsageError('未知选项：' + arg);
        else throw new UsageError('不接受位置参数：' + arg);
    }
    if (options.help) return options;
    for (const key of ['left', 'leftFormat', 'right', 'rightFormat', 'corpus', 'binding']) {
        if (!options[key]) throw new UsageError(`缺少必需选项 --${kebab(key)}`);
    }
    if (!FORMATS.has(options.leftFormat)) throw new UsageError(`不支持的 --left-format：${options.leftFormat}`);
    if (!FORMATS.has(options.rightFormat)) throw new UsageError(`不支持的 --right-format：${options.rightFormat}`);
    return options;
}

function kebab(name) {
    return name.replace(/[A-Z]/g, letter => '-' + letter.toLowerCase());
}

function readInput(path, label) {
    let bytes;
    try {
        bytes = readFileSync(resolve(process.cwd(), path));
    } catch (error) {
        throw new SchemaError('INPUT_UNREADABLE', '$', `cannot read ${label} file: ${error.message}`);
    }
    if (bytes.length > MAX_INPUT_BYTES) {
        throw new SchemaError('INPUT_TOO_LARGE', '$', `${label} file exceeds ${MAX_INPUT_BYTES} bytes`);
    }
    const text = bytes.toString('utf8');
    if (!Buffer.from(text, 'utf8').equals(bytes)) {
        throw new SchemaError('INPUT_NOT_UTF8', '$', `${label} file is not valid UTF-8`);
    }
    return text;
}

function summaryText(exchange, outPath) {
    const summary = exchange.summary;
    return [
        `pack-diff: corpus=${exchange.corpus.id} ${exchange.corpus.sha256.slice(0, 12)}…`,
        `  left=${exchange.left.sourceSchema}/${exchange.left.environment} right=${exchange.right.sourceSchema}/${exchange.right.environment}`,
        `  comparable=${summary.comparableCases} matched=${summary.matchedCases} mismatches=${summary.mismatches} ` +
            `environmentDifferences=${summary.environmentDifferences} missing=${summary.missingCases}`,
        `  equal=${summary.equal} compatible=${summary.compatible} allVerified=${summary.allVerified}`,
        `  rawAppPassed=${summary.rawAppPassed} rawToolOk=${summary.rawToolOk}`,
        `  exit=${exchange.verdict.exitCode} reasons=${exchange.verdict.reasons.length ? exchange.verdict.reasons.join(',') : '(none)'}`,
        `  out=${outPath}`
    ].join('\n');
}

function printUsage(stream) {
    stream.write(
        '用法：\n' +
        '  node tools/pack-diff.mjs --left <文件> --left-format <mcp|codec|pack-check> \\\n' +
        '      --right <文件> --right-format <mcp|codec|pack-check> \\\n' +
        '      --corpus <vectors.json> --binding <采集绑定JSON> [--out <diff.json>]\n\n' +
        '退出码：0 共同可比项全部符合向量且仅有明确环境差异；1 实际差异/非预期 App\n' +
        '错误/缺 case/空比较面；2 输入或 schema 错误。\n\n' +
        '说明：只读本地文件；不执行包代码、不联网；原始报告不修改。\n'
    );
}

const invokedPath = process.argv[1] ? resolve(process.argv[1]) : '';
if (invokedPath && invokedPath === resolve(fileURLToPath(import.meta.url))) {
    main().then(code => { process.exitCode = code; }).catch(error => {
        process.stderr.write((error && error.stack ? error.stack : String(error)) + '\n');
        process.exitCode = 2;
    });
}