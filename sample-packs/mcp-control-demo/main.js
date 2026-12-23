// mcp-control-demo 包正文（ES5，Rhino 沙箱；不访问网络、不读写包外文件、不使用用户数据）。
//
// 批九 MCP 调试控制面离线演示包：
//   * source_echo   source:true（SOURCE_COMMANDS），供 java.engineCall / pack:// 演示；
//   * internal_echo source:false 的内部声明命令，只能经 pack_call（宿主命令授权）或宿主直调；
//   * alias_read / alias_write  分别被 mcpTools 的读别名 mcpctl_read（write:false）
//     与写别名 mcpctl_write（write:true）映射；alias_write 声明为写效果但离线无副作用
//     （不写 KV、不写文件、不触碰用户数据），只返回确定性确认 JSON；
//   * slow_bounded  有限退出慢命令：durationMs<=2000 且 iterations<=2000000 双上限，
//     绝不无限循环；宿主超时/取消由 Rhino 指令观察者协作中止，worker 随后继续服务；
//   * tts_say       mock TTS 合成命令（ttsEngines mock-wav），固定返回内嵌短 WAV 的
//     audioBase64（与包内 mock-tts.wav 字节一致），format=wav；
//   * selfcheck     自检命令：返回命令/别名/WAV 元数据并校验内嵌 base64 长度。
//
// 所有命令无副作用、确定性、不触网；返回值仅是可 JSON 序列化的纯值。
var PACK_ID = "mcp-control-demo";

// mock-tts.wav（8kHz / 16-bit PCM / mono，0.2 秒，1600 采样，3244 字节）的 Base64。
// 由包内 mock-tts.wav 原样编码得到；tts_say 只返回这段固定音频，不随 text 变化。
var WAV_BASE64 = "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" +
    "musp9Q==";
var WAV_BASE64_LENGTH = 4328;
var WAV_BYTE_LENGTH = 3244;

function isArray(value) {
    return Object.prototype.toString.call(value) === "[object Array]";
}

// 空 argJson（自检/空参数）在宿主解析为 null；显式 undefined 也归一为 null，保证确定性。
function normalizeArg(arg) {
    return arg === undefined ? null : arg;
}

function argKind(value) {
    if (value === null) return "null";
    if (isArray(value)) return "array";
    return typeof value;
}

function packUrl(command, arg) {
    return "pack://" + PACK_ID + "/" + command + "?arg=" +
        encodeURIComponent(JSON.stringify(normalizeArg(arg)));
}

function summaryOf(command, value) {
    return PACK_ID + "/" + command + ":" + JSON.stringify(value);
}

// 读取可选整数参数；缺省返回 fallback；非整数/越界显式抛错（不静默截断）。
function optionalInt(value, name, fallback, min, max) {
    if (value === null || typeof value !== "object" || isArray(value)) return fallback;
    var raw = value[name];
    if (raw === undefined || raw === null) return fallback;
    var number = Number(raw);
    if (!isFinite(number) || Math.floor(number) !== number || number < min || number > max) {
        throw new Error("slow_bounded: " + name + " must be an integer " + min + ".." + max);
    }
    return number;
}

globalThis.__packExports = {
    // source-only 命令（source:true）：返回含 packId/command/arg/route 的确定性 JSON。
    // 额外给出 keyword/page/summary/route，便于离线规则源用 JSONPath 演示 pack:// 路由。
    source_echo: function (arg) {
        var value = normalizeArg(arg);
        var keyword = "";
        var page = 1;
        if (value !== null && typeof value === "object" && !isArray(value)) {
            if (value.keyword !== undefined && value.keyword !== null) {
                keyword = String(value.keyword);
            }
            if (value.page !== undefined && value.page !== null) {
                var p = Number(value.page);
                if (isFinite(p) && Math.floor(p) === p && p >= 1) page = p;
            }
        }
        return {
            packId: PACK_ID,
            command: "source_echo",
            sourceExported: true,
            arg: value,
            argKind: argKind(value),
            keyword: keyword,
            page: page,
            summary: summaryOf("source_echo", value),
            route: packUrl("source_echo", value)
        };
    },

    // 内部声明命令（source:false）：书源 engineCall / pack:// 不得调用；
    // 只能经 pack_call（需宿主命令授权）或宿主 DirectCommand 调用。
    internal_echo: function (arg) {
        var value = normalizeArg(arg);
        return {
            packId: PACK_ID,
            command: "internal_echo",
            sourceExported: false,
            internalOnly: true,
            arg: value,
            argKind: argKind(value),
            summary: summaryOf("internal_echo", value)
        };
    },

    // mcpTools 读别名 mcpctl_read（write:false）的目标命令：确定性只读回显。
    alias_read: function (arg) {
        var value = normalizeArg(arg);
        return {
            packId: PACK_ID,
            command: "alias_read",
            toolAlias: "mcpctl_read",
            declaredWrite: false,
            arg: value,
            summary: summaryOf("alias_read", value),
            result: "read-alias-ok"
        };
    },

    // mcpTools 写别名 mcpctl_write（write:true）的目标命令：声明为写效果，但离线无副作用
    // （不写 KV/文件/用户数据），返回确定性确认 JSON，便于设备测试重复调用。
    alias_write: function (arg) {
        var value = normalizeArg(arg);
        return {
            packId: PACK_ID,
            command: "alias_write",
            toolAlias: "mcpctl_write",
            declaredWrite: true,
            persisted: false,
            arg: value,
            summary: summaryOf("alias_write", value),
            result: "write-alias-ack"
        };
    },

    // 有限退出慢命令：durationMs（0..2000，默认 1000）与 iterations（1..2000000，默认
    // 2000000）双上限；每 1024 次迭代检查一次经过时间，满足任一上限即退出。
    // 宿主超时/取消时 Rhino 指令观察者会按调用 deadline/取消信号协作中止（worker 不会永久占用）。
    // 传入较小 iterations（如 500）且 durationMs 足够大时返回完全确定的 JSON。
    slow_bounded: function (arg) {
        var value = normalizeArg(arg);
        var durationMs = optionalInt(value, "durationMs", 1000, 0, 2000);
        var iterations = optionalInt(value, "iterations", 2000000, 1, 2000000);
        var start = new Date().getTime();
        var i = 0;
        var acc = 17;
        var finish = "iterations";
        while (i < iterations) {
            acc = (acc * 131 + i) % 2147483647;
            i++;
            if ((i & 1023) === 0 && new Date().getTime() - start >= durationMs) {
                finish = "elapsed";
                break;
            }
        }
        return {
            packId: PACK_ID,
            command: "slow_bounded",
            bounded: true,
            durationMs: durationMs,
            iterationsLimit: iterations,
            iterationsDone: i,
            finish: finish,
            checksum: acc
        };
    },

    // mock TTS 合成：只返回固定短 WAV 的 audioBase64 与 format=wav。
    // 宿主 PackReadAloudService 传 {"text":..., "speechRate":...}，这里不依赖其内容。
    tts_say: function (arg) {
        if (WAV_BASE64.length !== WAV_BASE64_LENGTH) {
            throw new Error("tts_say: embedded WAV base64 length mismatch");
        }
        return {
            audioBase64: WAV_BASE64,
            format: "wav"
        };
    },

    // 自检/冒烟：确定性元数据；校验内嵌 base64 长度。
    selfcheck: function (arg) {
        if (WAV_BASE64.length !== WAV_BASE64_LENGTH) {
            throw new Error("selfcheck: embedded WAV base64 length mismatch");
        }
        return {
            packId: PACK_ID,
            ok: true,
            commands: [
                "source_echo",
                "internal_echo",
                "alias_read",
                "alias_write",
                "slow_bounded",
                "tts_say",
                "selfcheck"
            ],
            aliases: [
                { name: "mcpctl_read", command: "alias_read", write: false },
                { name: "mcpctl_write", command: "alias_write", write: true }
            ],
            tts: {
                engine: "mock-wav",
                command: "tts_say",
                format: "wav",
                bytes: WAV_BYTE_LENGTH,
                base64Length: WAV_BASE64_LENGTH
            }
        };
    }
};
