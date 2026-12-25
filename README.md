<div align="center">

# Legado · 个人阅读器分支

Fork 自 [LegadoTeam/legado](https://github.com/LegadoTeam/legado) 的 Android 开源小说阅读器，
主线开发**通用扩展包框架**与 **MCP** 能力。

</div>

## 项目从哪来

- Fork 自 [LegadoTeam/legado](https://github.com/LegadoTeam/legado)（GPL-3.0），持续从上游同步
- 功能开发在 `feature/engine-2.0` 分支：扩展包框架（`modules/pack`）+ 宿主集成 + MCP 改进
- 感谢上游项目，以及它使用的开源库（jsoup、JsoupXpath、OkHttp、Glide、Markwon、Rhino、epublib 等，完整清单见上游仓库）

## 它能做什么

**原有阅读能力**：书源/订阅源、RSS、本地书籍（epub / txt / pdf 等）、规则解析与阅读界面，与上游一致。

**本分支新增 —— 通用扩展包框架**：

- 包支持 JS / DEX / native 组件自选与组合，manifest 能力声明后才挂载
- 导入/启用仅登记元数据，**首次调用才执行**（懒加载）；带超时、配额、协作取消与 epoch 回调失效机制
- **隔离模型**：文件、KV、日志、网络客户端互相隔离；包文件存应用私有 `files/packs/`；网络未声明即禁用，白名单支持域名模式，`network=open` 导入时明确确认
- 卸载撤销注册并输出残留报告；组件缺失/超时等显式红牌错误，禁止静默降级
- JS 运行在白名单沙箱；DEX/native 为进程内可信代码，不做同等沙箱承诺
- 自检（selftest）、诊断记录与环形日志（落盘上限 100 MB）

**MCP 与 Web 服务**：

- MCP 服务默认端口 **1236**、路径 `/mcp`、令牌头 `X-Legado-Token`；Web 服务默认端口 **1122**（WebSocket 1123），两者相互独立
- 宿主静态注册 **50** 个 MCP 工具（17 个旧内置 + 9 个旧包管理 + 13 个只读 + 10 个控制 + 1 个执行）；扩展包声明的 MCP 工具经注册表**原子注册/撤销**（命名冲突整体拒绝、启停/卸载联动、工具立即消失契约），写入工具默认关闭，需在管理界面显式授权
- 访问令牌由用户配置且保持稳定：不自动生成、不在服务启动时更换、不写入外部文件；“访问令牌保护”默认开启，保护开启且令牌为空时 MCP 服务拒绝启动
- Web 除书源/书架等既有接口外，还提供 `GET /llms.txt` 接口清单、`GET /searchBook`、`GET /backup`、`POST /restoreBackup`、`POST /restoreBackupFromUrl` 与 `POST /saveBookSources?mode=replace`；「危险操作开关」默认开启，相关接口无论保护开关是否开启都必须携带正确令牌；恢复失败或应用内恢复被取消时（进程被系统结束或断电除外），数据库、媒体与配置回到恢复前状态
- “自动开启 Web 服务”/“自动开启 MCP 服务”开关默认关闭，仅在冷启动后首个前台尝试一次、需已同意隐私政策，不注册开机广播
- 应用内帮助见 `mcpHelp.md`、`appHelp.md`，MCP 客户端可经 `legado://help/<文件名>` 读取

**自动任务**：普通任务与扩展包任务（`pack_task:<packId>:<taskName>`）共用每批 120 秒、每条 90 秒的预算并支持批次续跑与中断跳过；同一本书的目录刷新串行排队并保留最新阅读状态；诊断摘要写入 `AutoTaskDiag` 日志。

**版本与升级**：

- 应用身份为 `io.legado.ryz`；debug/release 共用同一私密 keystore（由本机 `RELEASE_STORE_*` / `RELEASE_KEY_*` 配置注入，密钥与口令不入库），同身份覆盖升级由系统按签名校验并保留数据；发布验签只核对 APK 证书 SHA256
- `versionCode` 由 `app/build.gradle` 计算：基准提交 `9639f02` 对应基值 37540，加上该提交之后的 Git 提交数（`--no-merges`）；同一 Git 历史下单调递增。没有 Git 的源码包回退 30000，仅用于本地源码构建，不作为发布或升级依据
- 更新检查指向本 fork 的 GitHub Releases（`Ryfferty/legado`）；发布资产文件名中的 `_vc<数字>` 用于筛选/展示，缺码时回退版本名比较。自动更新检查默认关闭，开启后按 24 小时节流在应用启动时检查，不常驻轮询
- 安装边界（App 更新下载完成后）读取下载 APK 的实际 `PackageInfo`（包名 + `longVersionCode`）并与当前实装版本比较：高于当前直接交系统安装器；相同或更低先弹确认，取消不发送安装 Intent；更低版本即使确认也仍由系统安装器最终裁决（系统可能拒绝降级）；无效 APK 或包名不符时提示错误且不发送安装 Intent。不使用发布元数据或本地记录代替实际版本，也不绕过平台降级限制

**本地日志与隐私**：

- 无遥测、无自动上传；崩溃记录与日志只保存在本机
- 关于页可主动保存日志 zip（应用日志、崩溃记录与 logcat），是否保存与保存位置由用户操作决定

## 文档

- `docs/pack-spec.md` —— 扩展包规范（manifest、能力声明、错误码）
- `docs/pack-api.md` —— 框架 API 与 wire 契约
- `docs/pack-authoring.md` —— 扩展包编写指南
- `docs/pack-mcp.md` —— 扩展包 MCP 工具接入与 50 个静态工具总表
- `docs/pack.schema.json` —— `pack.json` 编辑器 schema（配套 `docs/fixtures/pack-schema/` 与 `tools/pack-check.mjs`）
- `docs/mcp-debug.md` —— MCP 调试/控制面协议（批九 24 个新工具的 schema、授权矩阵与示例）
- `api.md` —— Web 服务 API（端口、令牌、新接口与备份恢复）
- `sample-packs/` —— 示例包（含 `demo-task-tick` 等自动任务样例）
- 应用内帮助 `app/src/main/assets/web/help/md/` —— `mcpHelp.md`、`appHelp.md`、`autoTaskHelp.md`、`ruleHelp.md`、`jsHelp.md` 等；也可经 MCP 资源 `legado://help/<文件名>` 读取

## 开发

- 分支：`feature/engine-2.0`（扩展包框架开发线）；`master` 跟随上游
- 构建：JDK 21 · Gradle 8.14.4 · AGP 8.13.2 · Kotlin 2.4.21 · KSP 2.3.13 · compile/target SDK 36 · minSdk 23
- 主要依赖：Gson 2.15.0 · AndroidX Fragment 1.9.1（Android 依赖版本集中在 `gradle/libs.versions.toml`）；Web 前端 `modules/web` 使用 Vue 3.5.45 · vue-router 5.5.0（见 `modules/web/package.json` 与 `pnpm-lock.yaml`；要求 Node >= 20、pnpm >= 9，实际 Node 版本需满足锁定的 Vite 要求）
- 常用命令：

  ```bash
  ./gradlew :modules:pack:testDebugUnitTest                        # 扩展包框架单测
  ./gradlew :app:testAppDebugUnitTest                              # app 全量 Debug 单测
  ./gradlew :app:testAppDebugUnitTest --tests 'io.legado.app.web.*'  # Web/MCP 契约测试
  ./gradlew :app:testAppReleaseUnitTest                            # app Release 单测
  ./gradlew :app:assembleAppDebug                                  # debug 构建
  ./gradlew :app:assembleAppRelease                                # release 构建（R8）
  ./gradlew :app:lintAppDebug                                      # Android Lint
  cd modules/web && pnpm install --frozen-lockfile && pnpm build    # 前端测试、类型检查与构建（build 串联 test/build-only/type-check/sync）
  ```

- 代码风格沿用上游 Kotlin 官方风格与 Gradle 结构，依赖版本集中在 `gradle/libs.versions.toml`
- 框架改动要求：`modules/pack` 单测保持全绿；涉及书源桥/沙箱的改动需跑对应兼容性测试，不放开 `RhinoClassShutter` 限制

## 许可

GPL-3.0（继承上游）。本项目继续遵守开源义务并保留来源声明。
