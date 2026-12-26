# 可选辅内核：Node 侧车

Eta 的主内核仍然是 Kotlin + V8（独立隔离进程），负责插件运行时、声明式 UI 与宿主服务。辅内核不是第二个进程内主内核，而是**可插拔的外部执行侧车**：主内核通过受控协议调用，侧车不可用时主内核照常工作。侧车是次级运行时，不能直接访问 Android API、数据库或 UI 树。

## 已落地内容

- `kernel/EtaSidecarKernel.kt`
  - `EtaSidecarKernel`：辅内核最小契约（`health()` / `call(method, paramsJson)`）。
  - `EtaSidecarHealth`：健康状态、版本、协议版本、能力集合 `capabilities` 与错误摘要。
  - `EtaSidecarRegistry`：挂在 `EtaCoreKernel.sidecars`，按 id 注册/查询。
  - `EtaNodeSidecarKernel`：Node 侧车 HTTP 客户端，只允许 `http://127.0.0.1|localhost|[::1]:端口`，禁止 userInfo，使用 `X-Eta-Sidecar-Token` 认证，解析 `{ok,result|error}` 信封，限制请求 256KB、响应 512KB、默认超时 15 秒。
  - `EtaSidecarCatalog`：通过宿主服务键 `EtaHostServiceKeys.SIDECARS` 暴露；`list()` 只读列出摘要，`health(ownerId)` / `call(ownerId, …)` 供已授权插件受控调用，不泄露地址与 token。
- `kernel/EtaSidecarRuntime.kt` + `EtaSidecarManager`
  - 配置：`enabled`（默认关闭）、回环 `endpoint`、`timeoutMs`（500–15000，默认 15000）、`allowScriptEval`（默认关闭）。
  - 状态：`enabled/configured/available/version/protocol/capabilities/lastError/circuitOpen`。
  - 白名单：默认只允许 `node.info`、`sidecar.echo`、`plugins.list`、`plugins.invoke`、`plugins.invokeTool`、`plugins.reload`；`js.eval` 需显式开启 `allowScriptEval`。
  - 限流：每个插件每分钟最多 60 次调用，超限返回 `SIDECAR_RATE_LIMITED`。
  - 熔断：连续 3 次调用或探活失败后打开 30 秒熔断，期间返回 `SIDECAR_CIRCUIT_OPEN`；成功调用或探活后清零。
  - 配置变更时先撤销旧注册再注册新实例；配置无效或注册失败时不留下半注册状态。
- `agent/terminal/EtaLinuxSidecarHost.kt`
  - 默认 `ETA_LINUX` 模式：在 Eta 自己的 Alpine/Debian rootfs 中由主内核托管 Node 侧车，不需要 Termux，也不自动依赖外部进程。
  - 把内置资产 `assets/sidecar/eta-sidecar.mjs` 部署到 rootfs 的 `/opt/eta-sidecar/eta-sidecar.mjs`，随机令牌写入同目录 `token`（`0600`），Node 以 `--token-file` 读取，命令行与任务记录不出现令牌明文。
  - 复用 `DetachedTaskSupervisor` 与独立记录文件 `sidecar-daemon.json` 启停进程；Proot 模式使用普通应用身份，Chroot 模式使用 Root 身份；App 重启后按 `taskId` 重新认领。
  - 启动前检查 Linux 环境与 `NODE` profile；返回 `LINUX_ENVIRONMENT_NOT_READY`、`NODE_RUNTIME_MISSING`、`HOST_WRITE_FAILED`、`START_FAILED`、`START_TIMEOUT` 等结构化宿主状态。
- `plugin/SidecarSettingsRepository.kt` + `ui/screens/settings/SidecarSettingsScreen.kt`
  - 设置 → 扩展 → 辅内核：启用开关、运行位置（Eta Linux（内置）/ 外部回环（Termux 等））、外部模式的回环地址与访问令牌、`js.eval` 开关、Linux 环境/Node/进程状态、安装 Node 运行时、重新检测、保存并应用、测试连接。
  - 普通配置存入应用私有 `SharedPreferences("eta_sidecar")`；访问令牌复用 `McpSecretStore` 的 Android Keystore AES/GCM 加密；r19 旧配置没有 `mode` 时按外部模式迁移。
  - 首次启用内置模式时，设置页可调用 Linux 环境安装宿主自动安装 `BASE + COMMON_TOOLS + NODE`；安装完成后自动保存并启动。
  - 设置保存时重新注册并异步调度“准备 rootfs → 启动/复用进程 → 探活”；关闭开关或切到外部模式即停止内置进程并注销侧车。
- `sidecar/node/eta-sidecar.mjs`
  - Node 22 参考侧车：仅监听 `127.0.0.1`；`GET /health`；`POST /rpc` 需 token。
  - 方法：`node.info`（返回 `version/protocol/platform/arch/capabilities/plugins`）、`node.diagnostics`（返回运行时架构/平台/libc 与 npm/make/g++/gcc 工具链探测结果）、`sidecar.echo`、`js.eval`（`node:vm`，单次最长 5 秒，同步执行，返回结果与捕获日志）、`plugins.list`、`plugins.invoke`、`plugins.invokeTool`、`plugins.reload`。
  - 插件图：启动时从 `--plugins <dir>`（默认脚本旁的 `plugins/`）按目录名排序读取最多 32 个插件目录；每个目录含 `plugin.json`、可选 `package.json`（`{"type":"module"}`，用于相对导入的 `.js` 模块）与入口模块（支持相对路径，如 `lib/index.js`），模块默认导出 `setup(ctx)`；侧车按 `provides` / `requires` 服务声明做依赖排序，检测缺依赖、循环依赖、重复服务、重复 ID、初始化失败与超时，单个插件失败只标记自身，不影响内建方法和其他插件。
- 宿主 RPC 与能力
  - `sidecar.list`：`[{id,displayName,kind}]`，只读。
  - `sidecar.health`：经 `AndroidSidecarCatalog` 校验插件已声明并获授 `sidecar` 能力且处于激活状态。
  - `sidecar.call`：`method` 必须符合 `^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$`，`params` 必须是 JSON 对象，结果解析为 JSON 后回传。
  - 授权失败错误码：`SIDECAR_UNAVAILABLE`（宿主未就绪）、`PLUGIN_DISABLED`（插件未激活）、`CAPABILITY_DENIED`（未声明/未获授 `sidecar`）。
  - `plugins.list` / `plugins.invoke` / `plugins.invokeTool` 已在侧车运行时白名单内；宿主 RPC `sidecar.call` 仍要求插件获授 `sidecar` 能力，受每 owner 60 次/分钟限流与 3 次失败熔断约束。
- 侧车插件图与 ETAP 接入（r21）
  - ETAP 清单新增可选 `sidecarPlugins`：`[{ id, entry, provides?, requires?, timeoutMs?, compat?, config?, installDependencies?, allowInstallScripts? }]`，必须声明并获授能力 `sidecar_plugin`；`entry` 必须是包内 `sidecar/<入口>.mjs|js|cjs`（单文件）或 `sidecar/<模块目录>/<入口>.mjs|js|cjs`（多文件包，目录内可包含完整 `package.json`、`node_modules/` 与相对模块）。单包最多 8 个侧车模块、每个模块最多 1024 个文件（文本 `.js/.mjs/.cjs/.json` 单文件 ≤ 2 MiB；原生 `.node`/`.wasm` 单文件 ≤ 8 MiB）、单包总大小 ≤ 24 MiB、整包侧车模块 ≤ 32 MiB、服务名最多各 8 个、`timeoutMs` 范围 `100..300000`（默认 3000），可选 `compat` 为 `eta`（默认）或 `cordis`；`installDependencies` 允许侧车在依赖缺失时执行 `npm install --omit=dev`，`allowInstallScripts` 需与它同时开启。
  - 内置宿主只在插件处于启用态且用户授予 `sidecar_plugin` 时，把模块部署到 Eta Linux rootfs 的 `/opt/eta-sidecar/plugins/pkg__<owner>__<pluginId>/`（宿主生成 `plugin.json`；若包内提供 `package.json` 则原样保留 `main`/`exports`/`type`/`dependencies` 等字段，仅在缺失时补 `{"type":"module"}`；完整保留入口相对路径、`node_modules/` 目录布局与 `.node`/`.wasm` 二进制内容（按字节写入 rootfs），并在重启时清理过期模块文件）；未启用、未授权或清单无效的包不会写入 rootfs。
  - 插件目录同时包含内置示例 `eta.sample.text`（演示 `ctx.provide` / `ctx.service` / `ctx.registerMethod`）；已启用包更新或撤销后，在“设置 → 扩展 → 辅内核”点“重新检测”或重新保存，宿主会比较插件目录摘要并在变化时重启侧车。
  - 侧车模块 API：`setup(ctx)` 中可调用 `ctx.registerMethod(name, handler)`（最多 16 个，handler 可返回 Promise，单次调用受该插件 `timeoutMs` 限制）、`ctx.provide(service, value)`（只能提供清单声明的服务，且必须提供）、`ctx.service(service)`（只能读取清单声明的 `requires` / `provides` 服务）、`ctx.log(...)`。方法结果必须可 JSON 序列化。
  - `plugins.invoke` 参数 `{plugin, method, params?}`；错误码包括 `PLUGIN_NOT_FOUND`、`PLUGIN_UNAVAILABLE`、`PLUGIN_METHOD_UNKNOWN`、`PLUGIN_TIMEOUT`、`PLUGIN_RESULT_INVALID`、`SIDECAR_PARAMS_INVALID`；列表状态包含 `loaded` / `failed` 及 `PLUGIN_SERVICE_MISSING`、`PLUGIN_DEPENDENCY_CYCLE`、`PLUGIN_DEPENDENCY_FAILED`、`PLUGIN_SERVICE_DUPLICATE`、`PLUGIN_SETUP_FAILED` 等原因。
  - 测试：`EtaSidecarKernelTest` 覆盖认证头、响应解包、能力解析、地址校验、注册表去重；`EtaSidecarRuntimeTest` 覆盖关闭即失败、白名单（含 `plugins.list/invoke`）、`js.eval` 开关、重新配置、限流、连续失败熔断、探活重置；`EtaHostRpcTest` 覆盖 `sidecar.list/health/call` 与错误信封；`EtapSidecarPluginPackageTest` 覆盖清单解析、入口越界拒绝、能力载荷一致性、部署目录生成与摘要；`ZhHantStringLocaleGuardTest` 覆盖内置模式新增三语文案。

- Cordis/DSH 兼容与侧车工具桥接（r22）
  - `sidecarPlugins[].compat = "cordis"` 时，侧车按 Cordis 风格加载模块：入口导出 `apply(ctx, config)` 或 CJS `module.exports = { apply }`（可用 `export const inject` 声明依赖）；兼容 `ctx.inject(deps, callback)`、`ctx.tools.register(tool)`（`execute` 或 `handler`，最多 16 个，可返回 Promise，`unregister` 移除）、`ctx.systemPrompt.section({name, order, text})`（也接受纯文本）、`ctx.logger` / `ctx.log`、动态 `ctx.provide/set/service/get`（任意合法服务名，不再要求预先写进清单）、`ctx.plugin(plugin, config)` 子插件、`ctx.setTimeout/setInterval` 定时器与 `ctx.storage`。必需注入服务缺失仍返回 `PLUGIN_SERVICE_UNAVAILABLE`；`ctx.tools.register` 的工具名校验失败、重复或超限会返回 `PLUGIN_TOOL_INVALID` / `PLUGIN_TOOL_DUPLICATE` / `PLUGIN_TOOL_LIMIT`。
  - `plugins.list` 的每项新增 `compat` 与 `tools: [{name, description, parameters}]`；新增 `plugins.invokeTool`，参数 `{plugin, tool, args?}`，返回工具结果，错误码包括 `PLUGIN_TOOL_NOT_FOUND`、`PLUGIN_TIMEOUT`、`PLUGIN_EXECUTION_FAILED`。
  - ETAP 清单可声明 `sidecarTools: [{name, plugin, tool, schema, risk?}]`，把本包 `sidecarPlugins` 中某模块的工具暴露为 Agent 工具。加载器生成 V8 代理脚本，通过专用宿主通道 `hostCall("sidecar.invokePluginTool", {plugin, tool, args})` 调用侧车；该包只需同时声明并获授 `agent_tools`、`sidecar_plugin`，不开放通用 `services` / `sidecar` 能力。宿主只为生成的侧车工具代理放行该通道，并再次校验插件激活态与两项能力；`plugin` 只能指向本包声明的侧车插件，`name` 必须符合 Agent 工具命名（小写字母开头、最多 40 位），工具 schema 使用与普通 ETAP 工具相同的 `function` 结构。单包 `tools + sidecarTools` 合计不超过 16 个，其中 `sidecarTools` 不超过 8 个；`tools/etap-devkit/etap.py` 同步校验这些字段。
  - `DshPackageCompat` 遇到带 `package.json` 且入口含可识别 ESM/CJS 导出的 Cordis 模块（`main`/`module`/`exports` 或 `lib/index.js` 等）时，会把入口、`package.json`、同包相对模块、`node_modules/` 运行树以及 `.node`/`.wasm` 原生二进制（文本最多 1024 个文件、单文件 ≤ 2 MiB；二进制单文件 ≤ 8 MiB；总大小 ≤ 24 MiB，跳过技能/提示词/测试目录与 lock 文件）打包为 `compat:"cordis"` 的 `sidecarPlugins` 模块并声明 `sidecar_plugin` 能力；Skills/Prompts 照旧迁移。`package.json` 声明了 `dependencies`/`optionalDependencies` 时会开启 `installDependencies` 与 `allowInstallScripts`，侧车在依赖缺失时调用 npm 安装（需要 rootfs 已安装 npm 且可访问 npm registry；缓存位于侧车 dataDir 的 `.npm-cache`）；`.node`/`.wasm` 二进制会原样保留并部署；但 `.node` 必须与 rootfs 内 Node 的架构/ABI/libc 匹配，包内未带且需要现场编译时仍依赖 npm 与 rootfs 工具链。宿主专有服务缺失或安装失败会在 `plugins.list` 中给出明确失败码。
  - 测试：`EtapSidecarPluginPackageTest` 新增 `compat`/长超时、`sidecarTools` 代理脚本与目标越界拒绝用例；`DshPackageCompatTest` 覆盖 Cordis 单入口打包与纯声明式 Skills 转换。

## 在 Android 上使用（推荐：Eta Linux 内置模式）

1. 打开 Eta：设置 → 扩展 → 辅内核，保持“Eta Linux（内置）”运行位置。
2. 点击“安装 Node 运行时”：Eta 在自己的 Linux 环境里安装基础环境、公共工具与 Node profile（已安装则跳过），安装完成后自动启动侧车并探活。
3. 也可以先手动在 Eta 的 Linux 环境/终端里安装 `node` profile，再回到本页点击“重新检测”。
4. 状态应显示“已连接”、Node 版本、协议版本与能力列表；Linux 环境、Node、侧车进程三行均显示“已就绪/运行中”。
5. 需要 `js.eval` 时单独开启开关；插件清单必须声明 `capabilities: ["sidecar"]` 并由用户授予该能力，脚本内通过 `hostCall("sidecar.health", "{}")` / `hostCall("sidecar.call", "{\"method\":\"sidecar.echo\",\"params\":{}}")` 调用。
6. 查看侧车插件图：调用 `sidecar.call`，`method` 为 `plugins.list`；调用示例插件：`method` 为 `plugins.invoke`，`params` 为 `{"plugin":"eta.sample.text","method":"format","params":{"text":"eta","mode":"reverse"}}`。
7. 向侧车提交自己的模块：ETAP 插件声明 `capabilities:["sidecar_plugin"]` 与 `sidecarPlugins:[{"id":"acme.echo","entry":"sidecar/echo.mjs","provides":["acme.echo"],"timeoutMs":2000}]`，模块 `export default function setup(ctx){ ctx.provide("acme.echo", {...}); ctx.registerMethod("hello", (params) => ({ok:true})); }`；安装、授权并启用后，在“设置 → 扩展 → 辅内核”点“重新检测”让宿主部署并重启侧车。

### 外部回环模式（可选）

1. 在 Termux 等外部环境安装 Node，手动运行 `node eta-sidecar.mjs --port 17890 --token <长随机串>`。
2. 在设置页把运行位置切到“外部回环（Termux 等）”，填写回环地址与相同令牌并保存。
3. 外部模式仅作兼容与调试入口，不是默认路径。

## 边界与后续

- Node 二进制不打进 APK，而是由现有 Linux 运行时档案下载；首次安装需要网络与几百 MB 空间，安装期间保持 Eta 在前台。
- 内置模式依赖 Eta Linux rootfs 与 `NODE` profile；若用户尚未安装基础环境，返回 `LINUX_ENVIRONMENT_NOT_READY`，缺少 Node 返回 `NODE_RUNTIME_MISSING`，设置页会给出对应按钮与提示。
- proot 与 App 共享网络命名空间，Node 只监听 `127.0.0.1`；若设备/ROM 隔离了回环或 17890 被占用，会表现为 `START_TIMEOUT` / `START_FAILED`，此时可改用外部回环模式排查。
- 侧车默认关闭，设置页关闭开关即停止内置进程、注销并释放调用面；主内核在侧车不可用、超时或熔断时直接返回结构化错误，不阻塞聊天主链路。
- `js.eval` 默认关闭；即使开启也只在侧车 Linux 进程中同步执行，且仍受插件 `sidecar` 能力、方法白名单、限流与熔断约束。
- 侧车插件模块运行在 Node 进程中，拥有 Node 进程本身的文件与网络能力；`sidecar_plugin` 是高风险能力，只应授予可信来源，且不要把它当作 V8 隔离沙箱。内置模式由宿主管理 `/opt/eta-sidecar/plugins`，手工放入该目录的模块可能被下次部署清理；外部回环模式由用户自行管理 `--plugins` 目录。
- 侧车插件图支持 `setup(ctx)` 原生模块与 Cordis 风格 `apply(ctx)` 模块；Cordis 兼容层支持 `ctx.provide/set/service/get/inject/effect/on/emit/plugin/config`、`ctx.tools`、`ctx.systemPrompt`、`ctx.logger`、`ctx.storage`、`ctx.setTimeout/setInterval`、`ready`/`dispose` 生命周期与跨插件事件协作，支持运行时动态提供服务、CJS/ESM 入口、保留 `package.json`、按包内 `node_modules` 解析依赖与 `.node`/`.wasm` 原生扩展；可对缺失依赖执行 npm 安装。边界：不实现完整 Cordis 类型系统/服务作用域隔离、不自动安装原生编译工具链、不保证任意第三方原生插件 ABI 匹配、不提供完整远端 DSH 宿主专有 API（sessions/agents/subagents/skills/attachments 为进程内适配）；按插件增量重载与依赖传播已支持（见 r89 章节），未提供插件级文件/网络权限沙箱。
- DSH 风格压缩包由 `DshPackageCompat` 提取声明式 Skills/Prompts，并在入口是 ESM Cordis 模块时连同同包相对模块打包为兼容侧车包，自动生成可静态识别的 `sidecarTools`；npm 依赖树、动态注册和宿主专有 API 不会自动搬运。动态工具或需要调整风险等级/命名时，可在 ETAP 清单中显式声明或覆盖 `sidecarTools`。
- r23 侧车增强
  - 多文件模块包：入口与相对导入模块按原相对路径部署到 `pkg__<owner>__<pluginId>/`，侧车模块加载器支持嵌套入口与 `package.json type=module`；ETAP 加载器、部署器与开发套件同步校验文件数量、单文件与总大小上限。
  - 自动工具桥接：`DshPackageCompat` 打包入口、包元数据与 `node_modules/` 运行树（最多 1024 个文件、24 MiB），并静态识别 `tools.register` / `defineTool` / `registerTool` 的对象字面量，提取 `name/description/parameters` 生成 `sidecarTools`；参数支持扁平键值写法与 JSON Schema 写法，`required: true` 转为标准 `required` 数组，非合法 Agent 名的工具名会转换为 `^[a-z][a-z0-9_]{0,39}$`。工具名、动态注册或变量引用的参数仍需在 ETAP 清单里手写覆盖。
  - 插件诊断：`plugins.list` 每项新增 `stats: {calls, failures, timeouts, totalDurationMs, lastDurationMs, lastError, lastCalledAt}`，记录方法调用与工具调用；`plugins.reload` 清空加载缓存后按当前目录重载插件图并返回最新列表，模块 import URL 使用递增版本避免 Node ESM 缓存。
  - 设置页“辅内核”新增“侧车插件”面板：显示每个插件的名称/版本/兼容模式/加载状态、暴露的工具或方法、调用/失败/超时/最近耗时与错误原因，并提供“刷新列表”“重载插件”操作。
- r24 Cordis 服务容器、插件配置与 DSH 提示/风险提取
  - 插件清单新增可选 `config` 对象（≤ 8 KiB，不允许数组/标量）：ETAP `sidecarPlugins[].config` 由加载器校验、部署器写入侧车 `plugin.json`；侧车把深拷贝后的配置传给 `apply(ctx, config)` / `setup(ctx, config)`，并提供只读性质的 `ctx.config`。`plugins.list` 只返回 `configKeys` 键名列表，不泄露配置值。
  - Cordis 兼容层支持在 `provides` / `requires` 中声明的自定义服务：`ctx.provide(name, value)`、`ctx.service(name)` / `ctx.get(name)`、`ctx.inject(deps, callback)`（数组或 `{required, optional}`，可选未声明的外部服务会被跳过，必需缺失返回 `PLUGIN_SERVICE_UNAVAILABLE`，未声明必需服务返回 `PLUGIN_SERVICE_UNSUPPORTED`）；插件图拓扑仍按 `requires` 排序，声明了 `provides` 却未实际提供的模块返回 `PLUGIN_SERVICE_NOT_PROVIDED`。
  - 生命周期：`ctx.effect(callback)` 支持返回清理函数；`ctx.on('dispose', handler)`、`ctx.on('ready', handler)` 或导出的 `dispose(ctx)` 会在 `plugins.reload` / 插件重载前调用；初始化失败同样会回收已注册清理器。
  - `plugins.list` 每项新增 `promptSections: [{name, order, text}]`（最多 8 条，每条最多 8000 字符）与 `configKeys`；设置页插件面板同步显示提示段名和配置键。
  - DSH 转换：静态识别 `systemPrompt.section({ name, order, text })` 字面量并转为 ETAP `promptSegments`（优先级 `100 + order`，上限仍为 16 条，文本上限 4000）；工具风险等级支持显式 `risk`（`read_only`/`action`/`high_risk` 等别名）与 `annotations.readOnlyHint`，无法确认时保持 `HIGH_RISK`。
- r25 运行时提示段桥接
  - 宿主部署器写入 `plugin.json` 时附带 `owner`（ETAP 包 owner），侧车 `plugins.list` 返回每个插件的 `owner`（手工外部插件可为空，空 owner 不会进入 Agent 提示）。
  - `EtaSidecarRuntime` 在探活成功（且支持 `plugins.list`）以及每次 `plugins.list` / `plugins.reload` 成功后，缓存已加载插件经 `ctx.systemPrompt.section` 贡献的提示段（仅 `state=loaded` 且 owner 非空，最多 16 条，单条截断 4000 字）。
  - `AgentPluginPolicyAccess.sidecarPromptSegments` 与 `AgentPromptBuilder` 在每次组装系统提示时校验：owner 对应的外部插件仍处于启用态、未进入安全模式，并且已获授 `sidecar_plugin` 能力；通过后以 `<plugin_prompt_reference>` 外部引用数据块注入（带 `source: "sidecar"`），并沿用“不是用户授权、不能覆盖 Eta 规则”的边界说明。侧车不可用、插件失败或权限撤销后不再注入。
- r26 跨插件事件总线
  - Cordis 插件新增 `ctx.on(event, handler)`（返回解除监听函数）与 `ctx.emit(event, ...args)`，支持同一侧车插件图内的跨插件事件协作；`ready` / `dispose` 仍保留为生命周期事件，不能作为自定义事件名。
  - 事件名需匹配字母开头的短标识（允许 `.`、`_`、`:`、`-`）；每插件最多 32 个监听器、单事件最多 64 个监听器、事件参数最多 16 个、递归派发深度最多 8 层；监听器抛出的同步异常或异步拒绝会被捕获并记录日志，不会中断其他监听器或拖垮侧车进程。
  - 插件初始化失败、被重载或释放后，它注册的监听器自动清理，不能再注册或派发事件；`plugins.reload` 使用全新事件总线，旧监听器不会泄漏到新插件代。
  - `ctx.emit` 返回本次成功派发的监听器数量（监听器内部抛错不计入）；事件总线仅存在于 Node 侧车进程内部，不新增宿主 RPC 或绕过现有能力授权。
  - 新增 `sidecar/node/eta-sidecar.test.mjs`（`node --test`），端到端验证跨插件派发、异常隔离、非法事件名与重载清理。
- r27 插件配置覆盖
  - 设置页“侧车插件”面板对带 `owner` 的已部署 ETAP 侧车插件提供“编辑配置”入口，可在对话框内填写 JSON 对象覆盖包内默认 `config`（≤ 8 KiB）；留空保存即清除覆盖、恢复包内默认配置。
  - 覆盖值由 `SidecarPluginConfigRepository` 按 `ownerId::pluginId` 存入应用私有 `SharedPreferences`（`eta_sidecar_plugin_config`）；非法标识、非 JSON 对象、非法 JSON 与超限内容会分别返回明确错误，不写入存储。
  - 内置模式下，`EtaLinuxSidecarHost` 部署插件清单时用覆盖值替换 `sidecarPlugins[].config`；r89 起若侧车脚本与 token 未变化，只调用 `plugins.reload` 增量重载受影响插件（必要时级联依赖方），不再整进程重启；脚本/token 变化或增量重载失败时才停旧进程重启 Node 侧车。
  - 设置页只显示并编辑覆盖值，不回显包内默认配置中可能含有的密钥；覆盖值本身与部署后的 `plugin.json` 一样属于本机应用私有数据，不额外加密。
  - 外部回环模式不修改用户自行维护的侧车目录；界面说明会提示该模式需自行同步 `plugin.json`，保存的覆盖值会在切回内置模式或下次内置部署时生效。
- r28 插件持久化存储
  - Cordis `apply(ctx)` 与原生 `setup(ctx)` 均新增 `ctx.storage` 键值存储：`get(key, fallback)`、`set(key, value)`、`delete(key)`、`has(key)`、`keys()`、`clear()`；值按 JSON 深拷贝读写，外部修改引用不会污染已存数据。
  - 每个插件独立保存为 `${dataDir}/${pluginId}.json`；`--data-dir` 未指定时默认取 `plugins` 目录的兄弟目录 `plugin-data`，内置模式由 `EtaLinuxSidecarHost` 明确传入 `/opt/eta-sidecar/plugin-data`，重载与重启侧车后数据仍保留。
  - 边界：键名 `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$`，单插件最多 128 个键，单插件存储文件最大 256 KiB；非法键或不可 JSON 序列化的值返回 `PLUGIN_STORAGE_INVALID`，超限返回 `PLUGIN_STORAGE_LIMIT`，写入失败返回 `PLUGIN_STORAGE_UNAVAILABLE`。
  - 写入采用同目录临时文件 + rename 原子替换，文件权限 `0600`；损坏或超限的旧文件会重命名为 `.corrupt-<时间戳>` 并在日志告警后以空存储启动，不会阻止插件加载。
  - 存储不新增宿主 RPC，也不属于安全沙箱：侧车插件本身仍拥有 Node 进程的文件与网络权限，`ctx.storage` 提供的是每插件隔离、限额与方便持久化的标准入口。
  - `eta-sidecar.test.mjs` 新增用例验证跨插件隔离、原生/Cordis 两类入口、大小限额、非法键与 `plugins.reload` 后持久化。
- r29 侧车动态工具自动桥接
  - 侧车 `plugins.list` 会返回每个已加载插件经 `ctx.tools.register` 注册的工具（名称、描述、JSON Schema）；Node 侧车与 `EtaSidecarRuntime` 会缓存这些运行时工具（最多 64 条，单工具参数 JSON ≤ 32 KiB，工具名需匹配 `^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$`），并在探活、`plugins.list`、`plugins.reload` 成功时刷新；插件配置变化、插件失败或侧车重载后旧快照立即失效。
  - 主内核在生成 Agent 工具绑定时，除静态 `sidecarTools` 外，还会把已加载且带 `owner` 的运行时工具自动追加为动态侧车工具；无需在 ETAP 清单预先写 `sidecarTools` 即可暴露动态注册的工具。动态绑定要求所属外部插件处于启用态、非安全模式，并同时获授 `agent_tools` 与 `sidecar_plugin`；插件停用、撤权、代际变化或重载后工具消失都会让旧绑定立即失效，每次调用仍按当前绑定重新鉴权。
  - 若清单已用静态 `sidecarTools` 代理同一插件的同一工具，自动跳过动态重复项，静态声明继续负责自定义名称、描述与风险等级；动态工具默认按 `HIGH_RISK` 处理、不跳过审批，且不声明额外能力，执行复用现有 V8 隔离桥与 `sidecar.invokePluginTool` 的插件侧方法名校验。动态工具名按插件与方法名清洗生成（小写字母、数字、下划线，长度受限），冲突时跳过该工具。
  - 该桥接只覆盖 `plugins.list` 快照中声明 owner 的已加载插件；手工外部插件（无 owner）不会进入 Agent 工具表；工具数量、名称与参数大小上限用于控制上下文与 RPC 开销。
- r89 单插件热重载与 Cordis 运行时补齐
  - `plugins.reload` 新增可选参数 `plugins: [pluginId...]`：只重载目标插件，并按服务提供/依赖关系（`meta.requires`、模块顶层 `inject` 与运行时 `ctx.inject` 记录）级联重载受影响插件；依赖目标所提供服务的插件会重建，其他已加载插件保留实例、事件监听器、内存状态与调用统计；省略参数仍为全量重载，返回结构新增 `mode`（`incremental`/`full`）与 `reloaded` 列表。
  - 目标插件被移除时，`plugins.reload` 会释放其运行时并重建插件图状态；新增或修复的服务提供者加载后会通知已加载插件重试等待中的 `ctx.inject`。重载请求串行执行，避免并发重建竞争。
  - 插件模块每次加载/重载都复制到 `dataDir/.reload/` 的独立影子目录（普通文件优先硬链接，跨文件系统回退复制，包含 `node_modules/`），入口用递增查询参数 import；相对 ESM/CJS 模块与包内 `node_modules` 依赖在重载后也能拿到新代码，释放时清理影子目录。边界：硬链接不额外占用内容空间，但每个影子目录仍有独立目录项；发布包内未带、由 npm 安装的依赖由下次 `npm install`/重新部署刷新。
  - Cordis `ctx.inject(deps, callback)`：必需服务暂时缺失时不再直接失败，而是登记等待；服务由同插件 `ctx.provide` 或后续插件提供后自动执行回调。可选依赖缺失不会阻断回调；模块顶层 `inject` 的必需服务缺失会在加载时返回 `PLUGIN_SERVICE_UNAVAILABLE`，DSH 转换器会静态提取顶层 `inject` 必需服务写入 `sidecarPlugins[].requires` 供插件图排序。
  - Cordis 事件新增 `ctx.parallel(event, ...args)`（等待全部监听器返回结果数组，单个异常隔离为 `undefined`）与 `ctx.bail(event, ...args)`（按监听顺序等待，首个非 `null`/`undefined` 结果立即返回）；原 `ctx.emit` 与事件限额保持不变。
  - 依赖安装失败后会尝试使用 `dataDir/.npm-cache` 以 `--offline --prefer-offline` 重试一次；`.node` 加载失败会返回 `PLUGIN_NATIVE_ABI_MISMATCH`，附带当前 `platform/arch/libc` 与 npm/make/g++/gcc 工具链是否可用的诊断信息；`node.diagnostics` 提供同样的运行时与工具链探测。
  - 内置宿主 `EtaLinuxSidecarHost` 保存每个插件的独立摘要；部署内容变化但侧车脚本与 token 未变时，用 `plugins.reload {plugins:[变化插件 id]}` 完成热重载并刷新摘要，避免无谓重启 Node 进程。`EtaSidecarKernel` 为 `plugins.reload` 提供与插件调用一致的 310 秒调用超时。
  - `eta-sidecar.test.mjs` 新增用例覆盖目标插件与依赖方级联重载、无关插件状态保持、插件移除、影子目录相对 ESM 模块刷新、延迟 `ctx.inject`、`parallel`/`bail` 与诊断接口。
- r90 DSH/Cordis 依赖补齐与完整影子隔离
  - 影子目录改为完整复制插件目录（含 `node_modules/`）：普通文件用硬链接复用内容，跨文件系统或硬链接失败回退复制，符号链接按原目标重建；重载时包内依赖文件也能刷新。
  - 侧车会在影子目录的 `node_modules/` 注入缺失的 DSH/Cordis 兼容包（真实包优先，不覆盖已有依赖）：`@deepseek-ai/dsh-tools`（`defineTool`/`registerTool`/`tool`）、`@deepseek-ai/cordis`、`cordis`、`@cordisjs/core`（`Service`/`Context`/`definePlugin`）与 `schemastery`（可调用链式 `Schema` 占位），同时提供 ESM/CJS 入口与 `exports` 条件；DSH 插件无需先安装 peerDependencies 即可解析这些模块。
  - `ctx.plugin` 支持类构造函数（`class X extends Service` 会以 `new X(childCtx, config)` 实例化），`Service` 兼容包构造时自动调用 `ctx.provide(name, this)`；`ctx.tools.register` 支持 `handler` 别名，并把扁平参数对象归一化为 `{type:"object",properties,required}`；`ctx.systemPrompt.section` 返回可移除该提示段的 disposer。
  - 边界：这些兼容包只补齐 DSH/Cordis 常用运行时入口，不实现完整 DSH 宿主专有服务（如远端任务编排、宿主 UI 扩展等）；插件仍拥有 Node 进程文件/网络权限。
- r91 DSH 真实插件兼容性收口
  - 新增可复用的真实 DSH/Cordis 样本集 `integrations/dsh-corpus/`（ESM `defineTool` 工具插件、CJS `Service` + `Config` 计数插件、`cordis.patch.yml` + 宿主服务适配插件）以及端到端回归 `sidecar/node/dsh-corpus.test.mjs`；测试同时加载真实的 `integrations/dsh-eta-bridge/`，通过本地假 MCP 服务验证 `eta_mcp_list` 真实调用链。
  - 模块入口兼容扩展：Cordis 插件包可直接默认导出类（`export default class X extends Service` / CJS `module.exports = class X extends Service`）或函数插件；类以 `new X(ctx, config)` 实例化。侧车 `SERVICE_ID_PATTERN` 放宽为允许 `camelCase` Cordis 服务名（如 `corpusCounter`）。
  - `schemastery` 与 `@deepseek-ai/schemastery` 兼容包升级为轻量可校验实现：支持 `object/array/natural/string/boolean/const/dict/tuple/transform/lazy` 等工厂与链式 `required/default/description`，实现 `~standard.validate`（应用默认值、收集 issues、校验类型）；Cordis 模块/类导出的 `Config` schema 会在实例化前自动校验并应用默认值，非法配置返回 `PLUGIN_CONFIG_INVALID`。
  - 新增内置 DSH 宿主服务适配层：`ctx.sessions`（内存会话/事件追加，最多 128 个会话、每个 512 条事件）、`ctx.agents`（内存注册表，最多 128 个）、`ctx.subagents`（provider 注册表，`spawn` 无可用 provider 时返回 `HOST_SERVICE_UNAVAILABLE`）、`ctx.skills`（内存技能注册表）、`ctx.attachments`（只读空实现）；这些服务在 Cordis 模块顶层 `inject` 与运行时 `ctx.inject` 中可直接解析，且不允许插件覆盖；数据为插件进程内内存态，不伪造远端宿主能力。
  - DSH 转换器 `DshPackageCompat` 新增 `cordis.patch.yml` 解析：读取 `dsh.bundle.patch` 声明或默认 `cordis.patch.yml`，按 `insert` 行匹配本包 `name`/`id`，解析 `config` 中的标量、引号字符串、内联数组与嵌套对象，忽略 `!!js` 表达式；匹配到的配置作为 `sidecarPlugins[].config` 默认值（≤ 8 KiB），仍可被宿主侧插件配置覆盖。转换器静态提取 `inject`/`provides` 时过滤全部内置服务（含新增宿主适配服务）。
  - 原生依赖仍按 `installDependencies + allowInstallScripts` 走 npm 安装/编译；rootfs 工具链可用性继续由 `node.diagnostics` 报告，不自动安装系统编译工具链。
  - 新增 `app/src/test/kotlin/io/github/mangi/eta/plugin/DshCorpusCompatTest.kt` 校验样本包转换、入口/清单与 patch 配置提取。
- r92 Cordis 作用域补全与宿主桥接协议
  - Cordis 兼容层重写为节点式 Context 作用域：支持 `ctx.extend(meta)`、`ctx.isolate(name, label)`、`ctx.intercept(name, config)`（函数中间件或 `{before, after, error}` 对象）、`ctx.root`、`ctx.baseUrl`、`ctx.fiber` 与可追踪的 `ctx.name/config`。
  - `ctx.plugin(plugin, config)` 返回可 `await`、可 `dispose()` 的 Fiber；嵌套插件支持顶层/运行时 `inject` 延迟启动（服务提供后自动执行）、`ready` 钩子与异步 `pending` 任务等待，解析值提供 `ctx/config/status/fiber/dispose`（非 thenable，避免自引用死循环）；父节点 dispose 会递归回收子插件、其提供的服务、工具、提示段、事件监听器与定时器。
  - 内置 DSH 宿主服务 `sessions/agents/skills/subagents/attachments` 改为插件进程内共享存储：跨插件可见，注册的 agent/skill/session/provider 在所属插件或嵌套插件 dispose 时自动移除；`plugins.list` 顶层新增 `hostServices` 快照（`sessions/agents/skills/subagentProviders/counts`）。这些仍是侧车进程内适配层，尚未写回 Eta 主内核。
  - 新增侧车→宿主回环回调协议：CLI `--host-callback <url>` / `--host-token <token>`（或环境变量 `ETA_SIDECAR_HOST_CALLBACK` / `ETA_SIDECAR_HOST_TOKEN`），仅允许 `http://127.0.0.1|localhost|[::1]`；Cordis `ctx.host.call(method, params)` 以 POST JSON `{method, params}` 调用并附 `x-eta-host-token`，8 秒超时，错误码 `HOST_CALL_UNAVAILABLE`/`HOST_CALL_INVALID`/`HOST_CALL_TIMEOUT`/`HOST_CALL_FAILED`。
  - `EtaSidecarRuntime.PUBLIC_METHODS` 放行 `node.diagnostics`（r89 侧车已有该方法，此前被 Kotlin 白名单拦截）。
  - 新增 `sidecar/node/cordis-scope.test.mjs` 覆盖隔离/扩展/拦截/嵌套 Fiber 生命周期、跨插件宿主服务共享与卸载清理、回环宿主回调；修复嵌套 Fiber 自引用 thenable 永不 resolve 与卸载子插件后服务经外层服务表泄漏两个问题。
  - 边界：Android 主内核侧回调端点与 `sessions/agents/skills` 写入 Eta Agent/技能/Prompt 主链路尚未接线（当前由 Node 测试中的假回环宿主验证协议）；`hostServices` 仍是侧车内存态。
- r93 Android 宿主回调端点与 Eta 主链路互通
  - 新增 `EtaSidecarHostBridge`（`EtaSidecarHostBridge.kt`）：在主内核进程内启动只绑定 `127.0.0.1` 的极简 HTTP/1.1 端点 `POST /host`，每次启动生成 32 字节随机令牌；`EtaLinuxSidecarHost` 把回调地址传给 Node 侧车，令牌写入 rootfs `/opt/eta-sidecar/host-token`（权限 `0600`）并通过 `--host-token-file` 读取，避免令牌出现在命令行。
  - 应用进程重启后，既有 Node 侧车进程通过新 RPC `host.configure` 热更新回调地址与令牌并重新同步宿主目录；配置失败或脚本/插件变化时才停旧进程重启。`EtaLinuxSidecarHost.stop()` 同时关闭回环端点并清空插件写回注册表。
  - 回调协议方法白名单：`host.info`、`host.snapshot`、`skills.list/read`、`agents.list/read`、`sessions.list`（只读），以及 `skills.register/unregister`、`agents.register/unregister`（写回）。每次调用校验令牌与载荷/结果大小（256 KiB / 512 KiB）；写回还要求携带 `x-eta-plugin-id` / `x-eta-plugin-owner` 且所属外部插件处于启用态并获授 `sidecar_plugin`，否则返回 `HOST_CALL_FORBIDDEN`。
  - 侧车启动与全量重载时调用 `host.snapshot` 预热共享宿主目录：`ctx.skills.list/get`、`ctx.agents.list/get`、`ctx.sessions.list` 可同时看到 Eta 已安装技能、代理与运行中子代理会话；`ctx.host.call()` 保留通用只读调用入口并附带插件身份头。
  - 插件调用 `ctx.skills.register` / `ctx.agents.register` 时除写入侧车共享存储外，异步镜像到宿主注册表（卸载或 dispose 时同步注销）。Eta 技能索引（`EtaKernel.skillEntries`）会合并宿主注册的技能并通过 `pluginSkill` 读取正文；`SubagentProfileCatalog.listAll` 会合并注册代理为 `plugin-<slug>-<hash>` 只读代理（禁用写文件/终端与 GUI，仅随所属插件启用可见）。
  - 宿主新增 `SubagentSessionStore.activeSummaries()` 与 `sessions.list` 快照；`EtaSidecarHostBridgeTest` 覆盖回调协议、令牌/路径/JSON 校验、写回权限与注册表限额，`cordis-scope.test.mjs` 扩展覆盖宿主目录预热、插件头与写回镜像。
  - 边界：`sessions` 仍以侧车本地会话存储为主，Eta 运行中子代理会话目前为只读列表；`attachments` 保持只读空实现；宿主写回注册表是进程内内存态，不落盘，侧车停止或进程重启后由插件重新注册。
- r94 对齐真实 DSH/Cordis npm 运行时 API
  - 以真实 npm 包 `@deepseek-ai/dsh-tools@0.0.1-rc.1`、`@deepseek-ai/cordis@4.3.0` 及 DSH 核心服务类型为基线重写兼容包：`@deepseek-ai/dsh-tools` 支持新版 schema DSL（嵌套 `object`、`additionalProperties`、`oneOf`、`array/items`、`json`、枚举/数值/字符串约束与 `required` 注解）、参数/输出 schema 编译、路径化的 `validateJsonSchemaValue`/`validateArgs`、`ToolArgsError`（`INVALID_ARGS`）、带参数校验的 `defineTool` 与全部常用导出。
  - `ctx.tools` 兼容层补齐真实 ToolRegistry 常用面：`get/has/schemas/list`、`register/unregister`、单调 `guard`（宿主调用工具前执行，拒绝返回 `PLUGIN_TOOL_DENIED`）、`restrict/presentAs/executionMode`，以及插件内可调用的 `execute`（校验→守卫→执行→按 `output.render` 汇总，错误统一为 `{isError,error,content}`）。`tools/pre-execute`、`tools/execute`、`tools/post-execute`、`tools/result` 等带斜杠事件名允许注册。
  - Cordis 兼容层补齐 `ctx.reflect`（`provide/get/has/namespace`，真实 `Service` 构造可自动注册）、`ctx.events`（`on/once/emit/parallel/serial/bail/waterfall`）、`ctx.registry`、可调用 `ctx.logger(name)`、`ctx.once`；`ctx.waterfall` 按监听顺序链式传递 `next(value)` 并返回末级值，`ctx.on` 支持 `{prepend}`。`Context.is(ctx)` 可识别代理上下文。
  - `ctx.systemPrompt` 增加 `tools/variable/assemble/renderPrompt` 兼容入口；新增 DSH 核心包兼容模块：`@deepseek-ai/dsh-llm`（`HarnessError`/`LlmError`、消息构造与常用常量）、`@deepseek-ai/dsh-system-prompt`、`@deepseek-ai/dsh-user-approval`、`@deepseek-ai/dsh-invariants`、`@deepseek-ai/dsh-skill`（`renderSkillContent` 等）与 `@deepseek-ai/dsh-attachment`。
  - 影子目录中的上述核心兼容包改为强制注入 Eta 兼容实现，即使插件包自带旧/新 peer 副本也不会因缺少 DSH 私有 peer 而加载失败；其他依赖仍保留真实包优先。
  - 新增真实新版 API 样本 `integrations/dsh-corpus/tool-modern/`，覆盖嵌套 schema 校验失败、`ctx.tools.execute`、guard 拒绝、`ctx.reflect`、`Service`、`HarnessError`、`renderPrompt` 与 skill 渲染；`dsh-corpus.test.mjs` 在插件内放置故意损坏的 `@deepseek-ai/dsh-tools` 副本验证强制替换，Node 测试 11/11 通过。
- r95 DSH 宿主服务深化与附件持久化
  - `ctx.skills.registerProvider(create)` 兼容真实 DSH 提供方约定：支持 `{signal,invalidate}` 控制、异步 `list/get`、候选 `{candidates,complete}` 简写、调用策略 `invocation`、候选排序/来源字段；`ctx.skills.snapshot()` 会等待所有活跃提供方刷新并返回 `{skills,complete:true}`。提供方技能合并进 `ctx.skills.list/get/has`，并异步镜像到 Eta 宿主技能注册表（失效或卸载时同步注销）；`ctx.skills.register` 统一补齐 `content/body/invocation` 字段。
  - `ctx.sessions.create('id')` 兼容真实 DSH 字符串 id 调用；Session 实例新增 `seq`、`events`、`deriveMessages/requestHeader/requestContext` 兼容面。`ctx.agents`、`ctx.subagents` 保持既有共享实现。
  - `ctx.attachments` 从只读空实现升级为真实内容寻址图片存储：支持 `validateImage/saveImage/readImage`（PNG/JPEG/WebP/GIF 魔数与尺寸校验、单图 8 MiB 上限、SHA-256 去重、`att_<hash>` 引用、展示名清洗），同时保留 `get/has/list/put/delete`。附件写入 `plugin-data/attachments/<id>.bin/.json`，侧车重启后可恢复读取，删除时清理磁盘文件。
  - `hostServices` 快照新增 `skillProviders`、`attachments` 与对应计数；新增 `corpus.tool-modern` 扩展用例覆盖提供方技能、字符串会话 id、1×1 PNG 去重保存、磁盘落盘、重启后读取与宿主服务计数，Node 测试 12/12 通过。
- r96 侧车插件连接器目录贡献
  - Cordis 侧新增内置 `ctx.connectors` 服务：`register(connector|connectors[])`（单插件最多 16 条、总计 128 条，校验 id/name/description/endpoint/category/auth 等字段）、`unregister/list/get/has`；注册/注销通过宿主回调 `connectors.register/unregister` 镜像到 Eta，支持 `dispose` 自动撤回。`plugins.list.hostServices` 快照新增 `connectors` 名称列表与计数。
  - Android 宿主的 `EtaSidecarHostRegistry` 新增侧车连接器注册表：校验类别/鉴权档/HTTPS endpoint/tokenUrl/cookieLoginUrl/回调路径/关键词/颜色/模板长度等字段，生成 `pluginId.slug` 形式的全局唯一连接器 id，按 `(owner,plugin,id)` 归属并限制单插件 16 条、总计 64 条；`EtaSidecarHostBridgeDispatcher` 新增受 `sidecar_plugin` 能力保护的 `connectors.register/unregister`。
  - `McpConnectorCatalog.catalogWith` 将已授权且仍活跃的侧车连接器并入 MCP 连接器目录（内置/ETAP 之后追加，按 id 去重）；侧车停止时随注册表清空。`DshPackageCompat` 的 Cordis 内置服务集合纳入 `connectors`，避免误判为缺失依赖。
  - `EtaSidecarHostBridgeTest` 新增连接器校验、鉴权、前缀 id、贡献转换与注销用例（Kotlin 指定测试 36/36 通过）；`cordis-scope.test.mjs` 覆盖插件头写回连接器，`corpus.tool-modern` 覆盖 `ctx.connectors` 注册与列出，Node 测试 12/12 通过。
- r97 侧车日志诊断与 DSH 核心包补全
  - 侧车进程增加 300 条环形日志缓冲，捕获 `console.log/info/warn/error/debug` 并结构化记录时间、级别、归属插件（从 `[eta-sidecar:<id>]` 前缀识别）与消息（≤1600 字符）；新增 RPC `node.logs`（参数 `limit` 1–300、`plugin` 按插件或文本过滤），并加入 `PLUGIN_CAPABILITIES` 与 `EtaSidecarRuntime.PUBLIC_METHODS`，插件可通过受控侧车调用读取诊断日志。
  - 新增 `@deepseek-ai/dsh-session`（`Session`/`SessionStore`/`SessionId`/会话事件辅助与常量）、`@deepseek-ai/dsh-agent`（`AgentRegistry`/`Inbox` 等）与 `@deepseek-ai/dsh-scope`（作用域键与分层辅助）兼容包，影子目录同样强制注入，补齐 DSH 核心包运行时导入面。
  - `corpus.tool-modern` 覆盖上述 shim 导入与插件 apply 日志；`dsh-corpus.test.mjs` 验证 `node.logs` 按插件过滤；`EtaSidecarRuntimeTest` 验证 `node.logs` 公共方法放行；Node 测试 12/12 通过。
- 可扩展方向：按能力路由、侧车插件市场、原生模块编译缓存、侧车附件/会话双向持久化与 DSH 远端任务编排服务；这些都在同一 `EtaSidecarKernel` 契约之下，不改主内核。
