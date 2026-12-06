# demo-device-profile · 设备档案（覆盖与透传）

演示项 17 的 manifest `deviceProfile`：声明 `packageName`、`filesDir` 与两个
系统属性后，本包自己的 `__packApi.device` 读到覆盖值；没有声明的 `dataDir`、
`ro.product.manufacturer`、`ro.product.brand`、`ro.build.version.release`
继续透传宿主真机值。该段只影响本包，不改变宿主、其他包或存量书源。

## 文件

| 文件 | 说明 |
| --- | --- |
| `pack.json` | ZIP 包 manifest，含 `deviceProfile` 段（仅 ZIP 包支持） |
| `main.js` | 包正文（ES5），只读 `__packApi.device` |
| `demo-device-profile.zip` | 可直接导入的 ZIP（根条目仅 `pack.json`、`main.js`） |

## manifest 覆盖值

```json
"deviceProfile": {
  "packageName": "io.example.device-profile",
  "filesDir": "/data/local/tmp/demo-device-profile/files",
  "properties": {
    "ro.product.model": "Profiled Model X",
    "ro.build.version.sdk": "33"
  }
}
```

## 命令

| 命令 | 参数 | 行为 |
| --- | --- | --- |
| `probe` | 无 | 返回 `overrides`（manifest 覆盖值）与 `passthrough`（未声明字段的宿主真机值） |
| `snapshot` | 无 | 返回 8 个闭合键的全量只读快照 |

## 可核验点

- `probe.overrides.packageName` = `io.example.device-profile`（覆盖值），
  `probe.passthrough.ro.product.brand` = 真机 `Build.BRAND`（如 `google`）。
- `probe.passthrough.dataDir` = 宿主真实 data 目录（未声明，透传）。
- `snapshot` 固定包含 8 个键：`packageName`、`filesDir`、`dataDir`、
  `ro.product.model`、`ro.product.manufacturer`、`ro.product.brand`、
  `ro.build.version.release`、`ro.build.version.sdk`。
- `__packApi.device.get(name)` 对闭合键外名称报 `INVALID_REQUEST`；快照每次
  新建并 sealed，脚本写入不回写宿主。
- 本包不声明网络，没有 DEX/native 组件。

## 信任边界

JS 包在 Rhino 沙箱中运行；`device` 是只读显示视图，不是权限，也不是安全
隔离。`filesDir`/`dataDir` 覆盖值只用于展示，**不重定向真实存储**：包真实
文件仍经 `context.storage`/`data/` 读写。DEX/native 的 fake `ApplicationInfo`
是进程内可信代码的兼容载体，与本 JS 样例无关。