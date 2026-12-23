// demo-account-pool 包正文（ES5，Rhino 沙箱）。
//
// 双账号轮换示范：同一个包里用两个命名 Cookie 罐（cookieJar: "acct-a" /
// "acct-b"）保存两份登录态，A→B→A 依次请求同一个 /me 端点，服务端每次看到
// 的 Cookie 都只来自当前请求指定的罐；不传 cookieJar 的请求继续使用默认罐
// （cookies.json），与旧版行为一致。
//
// 本包只访问 manifest 白名单里的 127.0.0.1：设备测试会在本机启动 NanoHTTPD
// mock 服务，逐条记录收到的 Cookie 头。样例不访问任何真实站点，也不把账号
// 数据写进包 KV 以外的任何地方（KV 只记录最近一次轮换的摘要，供 last 命令
// 回读）。
var JARS = { a: "acct-a", b: "acct-b" };
var B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

function fail(message) {
    return { ok: false, error: message };
}

function b64decode(text) {
    var bytes = [];
    var buffer = 0;
    var bits = 0;
    for (var i = 0; i < text.length; i++) {
        var ch = text.charAt(i);
        if (ch === "=") break;
        var value = B64_CHARS.indexOf(ch);
        if (value < 0) continue;
        buffer = (buffer << 6) | value;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            bytes.push((buffer >> bits) & 0xff);
        }
    }
    // mock 响应都是 ASCII；这里仍按 UTF-8 解一遍，避免样例只能演示英文。
    var result = "";
    var index = 0;
    while (index < bytes.length) {
        var first = bytes[index++];
        if (first < 0x80) {
            result += String.fromCharCode(first);
        } else if (first >= 0xc0 && first < 0xe0 && index < bytes.length) {
            result += String.fromCharCode(((first & 0x1f) << 6) | (bytes[index++] & 0x3f));
        } else if (first >= 0xe0 && first < 0xf0 && index + 1 < bytes.length) {
            result += String.fromCharCode(
                ((first & 0x0f) << 12) | ((bytes[index++] & 0x3f) << 6) | (bytes[index++] & 0x3f)
            );
        } else {
            result += "?";
        }
    }
    return result;
}

function baseUrlOf(arg) {
    var value = arg && arg.baseUrl ? String(arg.baseUrl) : "";
    if (!value) return null;
    while (value.length > 1 && value.charAt(value.length - 1) === "/") {
        value = value.substring(0, value.length - 1);
    }
    return value;
}

function request(method, url, jar) {
    var req = {
        method: method,
        url: url,
        followRedirects: true,
        maxResponseBytes: 65536
    };
    // 省略 cookieJar 即默认罐；显式命名才进入独立罐。
    if (jar) req.cookieJar = jar;
    var response = __packApi.http(req);
    return {
        status: response.statusCode,
        body: response.bodyBase64 ? b64decode(response.bodyBase64) : ""
    };
}

function login(baseUrl, jar, account) {
    var url = baseUrl + "/login?account=" + encodeURIComponent(account);
    var response = request("POST", url, jar);
    return {
        action: "login",
        jar: jar ? jar : "default",
        account: account,
        status: response.status,
        body: response.body
    };
}

function me(baseUrl, jar) {
    var response = request("GET", baseUrl + "/me", jar);
    return {
        action: "me",
        jar: jar ? jar : "default",
        status: response.status,
        body: response.body
    };
}

globalThis.__packExports = {
    describe: function (arg) {
        return {
            pack: "demo-account-pool",
            jars: [JARS.a, JARS.b],
            defaultJar: "cookies.json",
            rotation: "A -> B -> A",
            network: "127.0.0.1 only"
        };
    },

    // 默认罐（不传 cookieJar）单独建立一份会话，用来证明命名罐不会串到默认罐。
    "login-default": function (arg) {
        var baseUrl = baseUrlOf(arg);
        if (!baseUrl) return fail("baseUrl is required, e.g. http://127.0.0.1:8099");
        var account = arg && arg.account ? String(arg.account) : "default-user";
        return login(baseUrl, null, account);
    },

    // 核心验收：A -> B -> A。每次请求显式指定命名罐，服务端在响应里回显
    // 它实际收到的 Cookie 头，因此返回的 steps 就是逐请求证据。
    rotate: function (arg) {
        var baseUrl = baseUrlOf(arg);
        if (!baseUrl) return fail("baseUrl is required, e.g. http://127.0.0.1:8099");
        var accounts = arg && arg.accounts ? arg.accounts : ["alice", "bob"];
        if (!accounts || accounts.length < 2) return fail("accounts must contain at least two names");
        var first = String(accounts[0]);
        var second = String(accounts[1]);
        var steps = [];
        steps.push(login(baseUrl, JARS.a, first));
        steps.push(login(baseUrl, JARS.b, second));
        steps.push(me(baseUrl, JARS.a));
        steps.push(me(baseUrl, JARS.b));
        steps.push(me(baseUrl, JARS.a));
        var summary = {
            baseUrl: baseUrl,
            accounts: [first, second],
            jars: [JARS.a, JARS.b],
            // KV 只留动作摘要，不持久化服务端回显的 Cookie 值。
            steps: [
                { action: steps[0].action, jar: steps[0].jar, account: steps[0].account, status: steps[0].status },
                { action: steps[1].action, jar: steps[1].jar, account: steps[1].account, status: steps[1].status },
                { action: steps[2].action, jar: steps[2].jar, status: steps[2].status },
                { action: steps[3].action, jar: steps[3].jar, status: steps[3].status },
                { action: steps[4].action, jar: steps[4].jar, status: steps[4].status }
            ]
        };
        __packApi.kvPut("lastRotation", JSON.stringify(summary));
        __packApi.log("info", "account rotation A -> B -> A completed for jars " + JARS.a + "/" + JARS.b);
        return { ok: true, jars: [JARS.a, JARS.b], steps: steps };
    },

    me: function (arg) {
        var baseUrl = baseUrlOf(arg);
        if (!baseUrl) return fail("baseUrl is required, e.g. http://127.0.0.1:8099");
        var jar = arg && arg.jar ? String(arg.jar) : null;
        return me(baseUrl, jar);
    },

    "me-default": function (arg) {
        var baseUrl = baseUrlOf(arg);
        if (!baseUrl) return fail("baseUrl is required, e.g. http://127.0.0.1:8099");
        return me(baseUrl, null);
    },

    // clear({jar:"acct-a"}) / clear({jars:["acct-a","acct-b"]}) / clear({})（默认罐）。
    // 语义就是 __packApi.cookieClear：内存与磁盘同时清空，写回空 {"cookies":[]}。
    clear: function (arg) {
        var names = [];
        if (arg && arg.jar) {
            names.push(String(arg.jar));
        } else if (arg && arg.jars && arg.jars.length) {
            for (var i = 0; i < arg.jars.length; i++) names.push(String(arg.jars[i]));
        }
        if (names.length === 0) {
            __packApi.cookieClear();
            return { ok: true, cleared: ["default"] };
        }
        for (var j = 0; j < names.length; j++) __packApi.cookieClear(names[j]);
        return { ok: true, cleared: names };
    },

    last: function (arg) {
        var raw = __packApi.kvGet("lastRotation");
        return raw ? JSON.parse(raw) : null;
    },

    // 包自建账号实体管理页（manifest ui.pages 中 accounts-page 的 command）:
    // 账号实体由本包自己存放在包 KV 键 "accounts"（JSON 对象 jar -> 账号名），
    // 不是宿主预置的账号模型；表单页字段表与提交回读全部来自包 KV。
    // submit 时按开关调用 cookieClear 清空对应命名罐（动作作用于本包 Cookie 存储）。
    accounts: function (arg) {
        var action = arg && arg.action ? String(arg.action) : "schema";
        if (action === "submit") {
            var values = arg && arg.values && typeof arg.values === "object" ? arg.values : {};
            var nameA = values.nameA == null ? "" : String(values.nameA).replace(/^\s+|\s+$/g, "");
            var nameB = values.nameB == null ? "" : String(values.nameB).replace(/^\s+|\s+$/g, "");
            if (!nameA) return fail("nameA is required");
            if (!nameB) return fail("nameB is required");
            var stored = {};
            stored[JARS.a] = nameA;
            stored[JARS.b] = nameB;
            __packApi.kvPut("accounts", JSON.stringify(stored));
            var cleared = [];
            if (values.clearA === true) {
                __packApi.cookieClear(JARS.a);
                cleared.push(JARS.a);
            }
            if (values.clearB === true) {
                __packApi.cookieClear(JARS.b);
                cleared.push(JARS.b);
            }
            return {
                message: "saved accounts to pack KV; cleared jars: " +
                    (cleared.length ? cleared.join(",") : "none")
            };
        }
        if (action !== "schema") return fail("unsupported action: " + action);
        var existing = {};
        var raw = __packApi.kvGet("accounts");
        if (raw) {
            try {
                var parsed = JSON.parse(raw);
                if (parsed && typeof parsed === "object") {
                    if (parsed[JARS.a] != null) existing[JARS.a] = String(parsed[JARS.a]);
                    if (parsed[JARS.b] != null) existing[JARS.b] = String(parsed[JARS.b]);
                }
            } catch (e) {
                // 损坏的账号实体不崩溃：按未保存回落到示例账号名，重新提交即可覆盖。
            }
        }
        return {
            fields: [
                {
                    name: "nameA",
                    label: "账号 A（" + JARS.a + " 罐）",
                    type: "text",
                    value: existing[JARS.a] != null ? existing[JARS.a] : "alice",
                    required: true
                },
                {
                    name: "nameB",
                    label: "账号 B（" + JARS.b + " 罐）",
                    type: "text",
                    value: existing[JARS.b] != null ? existing[JARS.b] : "bob",
                    required: true
                },
                {
                    name: "clearA",
                    label: "提交时清空 " + JARS.a + " 罐 Cookie",
                    type: "switch",
                    value: false
                },
                {
                    name: "clearB",
                    label: "提交时清空 " + JARS.b + " 罐 Cookie",
                    type: "switch",
                    value: false
                }
            ],
            submitLabel: "保存账号池（写入包 KV）"
        };
    }
};