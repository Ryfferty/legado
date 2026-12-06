// demo-task-tick 包正文（ES5，Rhino 沙箱）。
//
// tasks 示范：manifest 声明每分钟一次的 tick 任务，命令 run-tick 由宿主既有
// 自动任务调度器（AutoTaskScheduler/AutoTaskRunner → PackTaskRunner）在到期时
// 直调。每次执行把计数与时间写进包自身 KV（files/packs/<id>/kv/）并写一条
// 包日志；status 只读回这两个值，供设置页/设备测试核对真实触发。
//
// 导入与启用只登记元数据；首次到期才加载本组件。停用任务行或关闭总开关后
// 宿主不再调用 run-tick；错过周期不补跑。
globalThis.__packExports = {
    "run-tick": function (arg) {
        var raw = __packApi.kvGet("ticks");
        var ticks = raw ? parseInt(raw, 10) : 0;
        if (!isFinite(ticks) || ticks < 0) ticks = 0;
        ticks += 1;
        var now = new Date().getTime();
        __packApi.kvPut("ticks", String(ticks));
        __packApi.kvPut("lastTickAt", String(now));
        __packApi.log("info", "demo-task-tick fired: tick=" + ticks + " at=" + now);
        return {
            ok: true,
            tick: ticks,
            at: now,
            trigger: "scheduled"
        };
    },

    status: function (arg) {
        var raw = __packApi.kvGet("ticks");
        var ticks = raw ? parseInt(raw, 10) : 0;
        if (!isFinite(ticks) || ticks < 0) ticks = 0;
        var at = __packApi.kvGet("lastTickAt");
        return {
            ok: true,
            ticks: ticks,
            lastTickAt: at ? parseInt(at, 10) : null
        };
    },

    reset: function (arg) {
        __packApi.kvPut("ticks", "0");
        __packApi.kvRemove("lastTickAt");
        __packApi.log("info", "demo-task-tick counter reset");
        return { ok: true, ticks: 0, lastTickAt: null };
    }
};