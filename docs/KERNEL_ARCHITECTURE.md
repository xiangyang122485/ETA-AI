# Eta 内核与插件架构

## 目标

Eta 采用「一个可信主内核 + 多个可插拔辅内核/运行时」的结构：

- 主内核负责状态所有权、权限、调度、持久化、UI 骨架和最终提交；
- 辅内核只通过受控能力协议工作，崩溃、超时或资源超限只影响自身；
- 官方功能与第三方插件使用同一套服务与扩展契约，避免“内置走直连、插件走另一套”。

字面意义上的“万物皆可插件”不把 Android 系统入口、安全边界和状态提交交给插件；目标是除最小可信内核外，所有功能扩展面均可通过插件接入、替换和组合。

## 分层

```text
Compose UI / Slots
        │
Agent 主循环 / 中间件
        │
主内核：服务容器 + 事件/瀑布 + 能力代理 + 进程监督 + 状态存储
        │
插件运行时适配层（PluginRuntime）
  ├─ V8 运行时（标准 ETAP JS 运行时，isolatedProcess 强隔离）
  ├─ Node/Cordis 侧车（可选，默认关闭，仅做 Node/DSH 生态兼容）
  └─ 其他运行时（后续扩展）
```

## 主内核原语

### 服务容器

`io.github.mangi.eta.kernel.EtaServiceContainer` 提供类型化服务键、依赖声明、懒加载、作用域、启动检查和逆序释放。所有跨模块依赖都应通过服务键解析，不再新增全局 `object` 或静态工厂入口。

### 所有者隔离的服务表

`EtaServiceRegistry` 是插件宿主使用的运行时服务表：同一个 owner 可以更新自己的服务，不同 owner 不能抢占同一类型，停用插件时按 owner 整体撤销。插件宿主不再直接维护 `HashMap<Class<*>, ...>`。

### 事件总线

`EtaEventBus` 支持按优先级同步派发、owner 批量撤销和监听器失败隔离；并保留有界历史（默认 256 条，可配置），支持按类型查询最近事件与不写历史的重放。插件 RPC `events.recent` 只返回序号、类型、是否送达与时间戳，不暴露事件载荷。Agent 中间件在事件总线之上提供可修改请求/结果的 waterfall 链。

### 根作用域

`EtaCoreKernel` 持有根服务容器和根事件总线，供主内核服务注册与诊断使用。

### ETAP v2 描述符

`EtaPluginDescriptor` 对应移动端 harness 的 9 元组声明面：必需服务、可选服务、提供服务、拥有/观察/包裹的 Hook、可发射事件前缀、配置类型和激活策略（eager/lazy/event）。`EtaPluginAssemblyValidator` 在插件装配前静态检查服务提供者唯一、必需服务齐全、Hook 所有者唯一、事件触发前缀有声明来源；旧插件未声明 descriptor 时保持兼容。

### L1 独占资源仲裁

`EtaResourceArbiter` 为摄像头、麦克风、音频焦点、聊天展示位等稀缺资源提供租约：单资源单持有者、多资源申请原子生效、高优先级可原子抢占并使旧租约失效、支持 defer/discard 策略和按插件整体撤销。

### ETAP v2 宿主服务 RPC

隔离 V8 进程通过 `hostCall(method, payload)` 调用宿主服务，返回 JSON 信封字符串（`ok/result` 或 `ok/error`）。宿主侧在独立 RPC 线程执行，不阻塞主线程或脚本进程主循环。

- 传输：`EXECUTE` 请求携带 `host_rpc_enabled`；脚本进程回发 `HOST_CALL`，宿主处理后以 `HOST_CALL_RESULT` 回传，按调用 id 匹配。
- 身份：owner 与 activation generation 由宿主绑定，脚本不能伪造命名空间；每次调用都重新校验插件激活状态。
- 权限：脚本必须声明并获授 `SERVICES` 能力，否则返回 `CAPABILITY_DENIED`。
- 配额：单次执行最多 32 次宿主调用；单次 payload 上限 256 KB，响应上限 512 KB，单次调用超时 15 秒。
- 当前方法：`host.info`、`skills.list`、`skills.read`、`storage.read/write/list/delete`、`settings.get`（仅插件自身非敏感设置）、`events.recent`（最近事件诊断摘要）、`sidecar.list`（已装配辅内核摘要）、`sidecar.health`（需 `sidecar` 能力）、`sidecar.call`（需 `sidecar` 能力；仅白名单方法，受配额与熔断约束）、`sidecar.invokePluginTool`（仅供获授 `agent_tools` + `sidecar_plugin` 的插件侧车工具代理使用，不要求通用 `services`）、`services.list` 与 `services.call`（外部插件间 JSON 服务发现与调用；调用方与提供方都必须获授 `services`，服务实现运行在提供方自己的隔离 V8 中，递归深度上限 4）。
- 错误隔离：宿主服务异常被转换为结构化错误信封，不会穿透到主内核。

### 聊天 UI Slots

`EtaUiSlotRegistry` 提供展示位租约表，`EtaUiSlotContribution` 用声明式节点描述内容，宿主负责映射为原生 Miuix 组件：

- 槽位：`chat.top`、`chat.composer.above`、`chat.composer.leading`、`chat.composer.trailing`、`chat.message.footer`、`chat.message.overlay`、`settings.section`。
- 共享槽位按优先级排序并有数量上限；独占槽位通过 `EtaResourceArbiter` 取得租约，同一时间只有一个持有者。
- 节点限制：最大深度 8、最多 64 个节点、单容器 12 个子节点、文本 500 字上限。
- 图片与 WebView 岛只接受 https 公网地址，拒绝 localhost、`.local` 与私有网段；WebView 岛由宿主固定关闭文件访问与 JS 桥。
- 插件只能提交声明式节点，不能注入 Compose 树、View 或脚本；按钮只返回 `actionId` 给宿主处理。
- ETAP 外部包可在 `package.json` 声明 `chatSlots`（最多 8 个），格式为 `{id, slot, priority?, exclusive?, messageRole?, messageId?, nodes}`；节点类型为 `row/column/text/badge/button/icon/spacer/image/webview`，按钮的 `feature` 必须引用已声明 feature。
- 消息级槽位支持按 `messageRole`（`any/user/assistant/system`，缺省按 `assistant`）与可选 `messageId` 精确匹配，用于在指定消息底部或右上角挂载声明式内容。
- 聊天页已接入全部七个槽位的 Compose 渲染：`chat.top`、`chat.composer.above`、`chat.composer.leading`（输入栏左侧紧凑内联）、`chat.composer.trailing`（输入栏右侧、发送前的紧凑动作位）、`chat.message.footer`、`chat.message.overlay`，以及设置页顶部的 `settings.section`；插件贡献随宿主 `surfaceRevision` 刷新。

### Agent 中间件链

`EtaMiddlewareChain` 提供 6 个阶段的受控执行链：`BEFORE_RUN / BEFORE_MODEL / AFTER_MODEL / BEFORE_TOOL / AFTER_TOOL / AFTER_RUN`。

- 处理器按优先级从高到低执行，同优先级按注册顺序；
- 四种决策：Continue、Replace（改写 JSON payload）、Deny（拒绝并返回错误码）、Retry（请求重试与延迟）；
- Replace 必须提供合法且未超限的 JSON，否则只记错误并保持原 payload；
- 单个处理器异常不会中断主链路，错误集中在结果的 `errors` 字段；
- 默认最多 16 个处理器，payload 上限 512 KB；支持按句柄或 owner 精确撤销。

运行时接入（`AgentRuntimeRunExecutor`）：

- `BEFORE_RUN` / `AFTER_RUN`：可观测并可 `Deny` 本次 run；`AFTER_RUN` 拒绝会把成功的 run 转为失败结果。
- `BEFORE_TOOL`：可改写下发参数（`arguments` 对象）或在工具执行前拒绝；支持有限次重试（最多 3 次，单次等待上限 1 秒）。
- `AFTER_TOOL`：可替换工具结果 `content` 或返回拒绝错误 JSON；重试不会重复执行工具本身，只记录告警。
- `BEFORE_MODEL`：支持在每次模型尝试前拒绝、请求重试（交给既有模型重试器与退避预算）或改写 `system_prompt_append`（追加系统消息，上限 8000 字）/ `max_output_tokens`。
- `AFTER_MODEL`：支持拒绝响应或将无工具调用的助手正文替换为 payload 的 `content`；重试告警忽略。
- `BEFORE_RUN` / `AFTER_RUN` 的 Replace 目前仅观测不改写。
- 中间件本身异常被隔离并记日志，不会穿透主链路；空链零注册时只有一次空快照检查。

外部包声明：

- ETAP 包在 `package.json` 中用 `middleware: [{id, stage, priority?, script}]` 声明中间件，需要 `AGENT_HOOKS` 能力；`stage` 支持六个阶段名（忽略大小写，连字符与下划线等价），`priority` 范围 `-1000..1000`，数量上限与 hook 上限一致。
- 启用后自动注册进内核中间件链，禁用、崩溃、撤销能力或安全模式时按 owner 精确撤销。
- 脚本收到的 payload 附带 `_etaMiddleware`（`id/stage/executionId/round/toolName/attempt`）元数据；脚本返回 `{decision:"continue"|"replace"|"deny"|"retry", payload?, payloadJson?, code?, message?, reason?, delayMs?}`，宿主负责校验、限时与错误隔离。

### 动态技能提供者

ETAP 外部包可在 `package.json` 中声明 `skillProviders: [{id, listScript, readScript}]`（需要 `SKILLS` 能力，最多 4 个），把技能枚举与正文读取交给隔离脚本按需生成：

- 列表脚本返回 `{ "skills": [{ "id", "name", "description"?, "hasScripts"?, "hasReferences"?, "hasAssets"?, "hasEvals"? }] }` 或直接返回数组；读取脚本返回 `{ "name"?, "description"?, "body", "references"? }`。
- 技能 id 由宿主命名空间化为 `<providerId>.<skillId>`；单个提供者最多 32 个技能，正文上限 64 KB，引用最多 32 条，列表输出上限 256 KB。
- 动态技能与静态插件技能、磁盘技能共用同一技能索引和读取路径；插件禁用、崩溃、撤销能力或代次变化后立即从索引消失。
- 脚本失败或输出不合法时失败关闭，不影响本轮其他技能。

### 插件 Web 路由

ETAP 外部包可在 `package.json` 声明 `webRoutes: [{id, method, path, script}]`（需要 `UI` 能力，最多 16 条；脚本必须位于 `tools/`、`hooks/` 或 `events/`）：

- 访问路径：`/plugins/<ownerId>/<path>`，复用 MCP HTTP 服务的访问控制（回环/私有网络/可选局域网、Host 校验、Bearer token、拒绝跨站 Origin）。
- 方法支持 `GET/POST/PUT/PATCH/DELETE`；同路径方法不匹配返回 405 与 `Allow`，插件未启用/撤销 UI 能力/路由不存在返回 404，请求体上限 256 KB，响应体上限 512 KB。
- 脚本 payload：`{method, routeId, path, query, headers:{content-type,accept,x-request-id}, body}`；返回值：`{status?, contentType?, headers?, body?}`。
- 响应头只允许 `x-*`（最多 16 条、无 CR/LF、值 ≤256 字符），宿主强制附加 `x-content-type-options: nosniff`；脚本异常或返回非法时返回 502 并记入插件崩溃记录。
- 路由随插件启停、撤销能力与代次变化立即失效；同 owner 下 id 或 method+path 重复会在校验阶段拒绝。

### 插件设置 Localization 与高级字段

- 设置 schema 字段支持 `localizedLabels` / `localizedDescriptions`（最多 8 种语言，键为 BCP 47 风格小写标签），设置页按系统语言选择文案并回退到默认 `label` / `description`。
- 新增 `number` 字段（`^-?[0-9]{1,15}(\.[0-9]{1,6})?$`，非必填可为空）与 `url` 字段（仅 http/https、必须有 host、禁止 userInfo、最长 2048）；统一经 `EtapSettingField.isValidValue` 校验，默认值与运行时保存都走同一规则。

### 可选辅内核：Node 侧车

主内核不内置第二个主循环，而是提供 `EtaSidecarKernel` 契约与 `EtaCoreKernel.sidecars` 注册表。`EtaNodeSidecarKernel` 只连接本机回环 HTTP（`127.0.0.1` / `localhost` / `[::1]`），用 `X-Eta-Sidecar-Token` 认证并解析 `{ok,result|error}`；`sidecar/node/eta-sidecar.mjs` 是参考侧车（`node.info`、`sidecar.echo`、`js.eval`、`plugins.list`、`plugins.invoke`、`plugins.invokeTool`、`plugins.reload`），并可从 `--plugins` 目录加载带 `provides/requires` 服务声明与 `setup(ctx)` 入口的 Node 插件模块。默认 `ETA_LINUX` 模式下，`EtaLinuxSidecarHost` 把脚本与私有令牌文件部署到 Eta 自己的 Alpine/Debian rootfs `/opt/eta-sidecar`，通过 `DetachedTaskSupervisor` 启动/认领/停止 Node 进程，设置页可直接安装 `NODE` 运行时并展示 Linux/Node/进程状态；外部回环模式保留 Termux 等手动启动方式。`EtaSidecarRuntime`/`EtaSidecarManager` 负责配置、探活、按插件限流（60 次/分钟）与连续失败熔断（3 次 / 30 秒）；`sidecar.health`/`sidecar.call` 只对声明并获授 `sidecar` 能力的激活插件开放；侧车插件同时支持原生 `setup(ctx)` 与 Cordis 风格 `apply(ctx)` 模块，ETAP 可用 `sidecarTools` 把侧车工具桥接为 Agent 工具，侧车运行时通过 `ctx.tools.register` 动态注册的工具也会在 `plugins.list` 快照中自动发现并桥接为受权限门槛约束的动态 Agent 工具（默认高风险、静态声明优先去重、重载或撤权即失效）。详见 `docs/SIDECAR_KERNEL.md`。Node 二进制不打入 APK，由现有 Linux 运行时档案按需下载安装。

## 扩展面规划

| 扩展面 | 状态 |
|---|---|
| 工具、Skills、Prompt、MCP、主题、UI 页面、Provider、TTS、执行环境 | 已有 ETAP 扩展点 |
| 类型化服务容器、所有者隔离服务表、事件总线 | 已落地 |
| ETAP v2 描述符与静态装配校验、L1 独占资源仲裁器 | 已落地 |
| 宿主服务契约与默认实现（主机信息、只读 Skills、作用域存储、事件总线、插件设置只读目录、辅内核目录） | 已落地 |
| ETAP v2 宿主服务 RPC（hostCall/能力校验/配额） | 已落地 |
| 外部 V8 插件间 JSON 服务（`serviceProviders` + `services.list/call`） | 已落地（构建验证，待真机验收） |
| 外部插件贡献 Linux 运行时 family（`runtimeFamilies` + 运行时市场/工具清单动态刷新） | 已落地（构建验证，待真机验收） |
| 外部插件贡献 MCP 连接器目录（`connectorCatalog` + 插件停用自动撤下） | 已落地（构建验证，待真机验收） |
| 对话内连接器轻量推荐（显式关键词命中 + 未连接过滤 + 24h/7d 冷却 + 忽略永久关闭） | 已落地（构建验证，待真机验收） |
| 插件贡献配额展示（插件详情页显示各贡献项已用/硬上限） | 已落地（构建验证，待真机验收） |
| 外部插件贡献空聊天页快捷建议（`chatSuggestions`，与内置建议合并、最多 4 张） | 已落地（构建验证，待真机验收） |
| 插件贡献配额总览（已用类别 + 展开查看全部配额类别） | 已落地（构建验证，待真机验收） |
| 聊天 UI Slots：声明式节点/槽位校验/租约表 | 已落地 |
| 聊天 UI Slots 的 Compose 渲染与动作回传 | 已落地（全部 7 个槽位，含输入栏尾部动作位） |
| Agent 中间件链原语（6 阶段 / Replace / Deny / Retry） | 已落地 |
| Agent 中间件接入运行时模型/工具边界 | 已落地 |
| 外部 ETAP 包声明并注册 Agent 中间件 | 已落地 |
| 动态 Skill Provider（脚本枚举与按需读取） | 已落地 |
| 插件 Web 路由（`/plugins/<owner>/<path>`、方法/体积/响应头约束） | 已落地 |
| 插件设置 Locale、设置字段高级类型（number/url） | 已落地 |
| Cordis/Node 可选辅内核 | 侧车配置页、加密令牌、探活、受控 RPC、能力授权、限流与熔断已落地；默认由 Eta Linux 托管 Node 进程并可按需安装 Node 运行时；侧车侧插件图（服务依赖排序、方法注册、`plugins.list/invoke/invokeTool`、按插件增量热重载与依赖传播）、Cordis/DSH 风格 `apply(ctx)` 兼容层、ETAP `sidecarPlugins` 部署与 `sidecarTools` Agent 工具桥接已落地；ESM/CJS DSH 插件可连同 `package.json`、相对模块、`node_modules/` 与 `.node`/`.wasm` 二进制转换为侧车包并自动生成 `sidecarTools`/`promptSegments`，Cordis 兼容层支持自定义服务、延迟 `ctx.inject`、配置、跨插件事件（`emit`/`parallel`/`bail`）、每插件持久化存储与生命周期释放；内置宿主在脚本/token 未变时优先调用 `plugins.reload` 热重载变化插件；运行时提示段与动态工具桥接已落地；兼容包注入（dsh-tools/cordis 及 dsh-llm/system-prompt/session/agent/scope/skill/attachment 等核心包，核心包强制替换为 Eta 兼容实现）与包内 `node_modules` 热刷新已落地；Cordis 作用域/反射/事件（含 serial/waterfall/once）、真实 DSH 工具 schema 与 ToolRegistry 常用面、技能提供方、会话/代理/附件/连接器宿主回环桥接（含图片附件持久化与侧车插件连接器目录并入）以及 `node.logs` 诊断均已落地；原生工具链自动安装、DSH 远端任务编排/宿主 UI 私有扩展与严格文件/网络沙箱仍属边界 |

## 性能原则

- 主内核热路径在进程内直接调用；只有不可信脚本和重任务跨进程。
- 流式输出合帧刷新，大文件走内容 URI/文件描述符，不塞进 JSON。
- 插件运行时按需激活并复用 worker；空闲回收，资源配额由主内核监督。
- 辅内核默认关闭时不占常驻内存；启用后不得阻塞聊天主链路。

## 安全原则

- 能力默认不授予，按清单和用户确认发放。
- 辅内核不能直接访问 Android API、数据库或 UI 树，只能调用受控能力。
- 插件 UI 由宿主渲染或运行在受控 WebView 岛内，不加载任意 Compose 代码。
- 插件异常只归因到插件自身，达到阈值自动停用并保留回滚历史。