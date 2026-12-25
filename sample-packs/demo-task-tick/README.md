# demo-task-tick · 每分钟定时任务（真实调度）

演示项 18 的 manifest `tasks`：包声明一条每分钟执行的任务，宿主把它投影成
「设置 → 自动任务」里的一行（id 保留命名空间 `pack_task:demo-task-tick:tick`），
由既有 `AutoTaskScheduler`/`AutoTaskJobService`/`AutoTaskRunner` → `PackTaskRunner`
在到期时真实调用 `run-tick`。导入/启用只登记元数据，首次到期才加载组件。

## 文件

| 文件 | 说明 |
| --- | --- |
| `pack.json` | ZIP 包 manifest：`capabilities: ["SCHEDULER", ...]` + `tasks` |
| `main.js` | 包正文（ES5）；`run-tick` 写包 KV，`status` 只读 |
| `demo-task-tick.zip` | 可直接导入的 ZIP（根条目仅 `pack.json`、`main.js`） |

## manifest 任务声明

```json
"tasks": [
  { "name": "tick", "command": "run-tick", "cron": "* * * * *",
    "description": "每分钟真实触发一次；停用行后不再调用，错过不补跑。" }
]
```

## 命令

| 命令 | 参数 | 行为 |
| --- | --- | --- |
| `run-tick` | 无（宿主任意 `argJson`） | `ticks` +1、`lastTickAt` 写入包 KV，并写一条包日志；返回本次 tick |
| `status` | 无 | 只读返回 `ticks` / `lastTickAt` |
| `reset` | 无 | 清零（演示/测试用） |

## 使用与验证

1. 导入并启用本包，打开「设置 → 其它设置 → 自动任务」的总开关；
2. 「自动任务」列表出现 `定时任务示范（每分钟 tick） · tick`，行内开关可停用；
3. 每个整分边界（cron `* * * * *`）宿主真实调用一次 `run-tick`，行日志
   `lastResult` 出现 `{"ok":true,"tick":N,...}`；
4. 包内证据：`status` 返回的 `ticks` 递增，KV 落盘在
   `files/packs/demo-task-tick/kv/`；
5. 停用该行后不再产生新 tick；重新启用后从下一个周期继续，错过的周期不补跑；
6. 卸载扩展包删除投影行与包目录。

## 边界

- 不新增 jobId/Service/开机广播；完全复用既有自动任务的两个 JobScheduler 槽。
- 总开关关闭、行停用、包停用/需重启时不会执行（执行门红牌）。
- 任务超时/队列/红牌沿用包 worker（默认 10s、硬上限 30s）。与普通自动任务同属一个调度批次，受每条 90 秒、每批 120 秒预算约束，未开始的任务在下一批优先续跑；包命令得出定论后由宿主直接记录结果，批次不重复写。
- 本包是 JS 包，运行在 Rhino 沙箱；不是 DEX/native 进程内可信代码。