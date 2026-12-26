# Eta 外部插件开发指南（ETAP）

这份指南带你从空目录制作第一个可导入的 Eta 插件。通常只需要编辑 `manifest.json` 和一个 JavaScript 文件；不需要 Android Studio、Kotlin 或服务端。

## 先选对插件类型

本文讲的是 **外部 ETAP 插件**：以 `.etap` ZIP 文件安装。脚本插件由 Eta 的 **V8 隔离进程**运行（标准 ETAP JS 运行时，单档统一为 V8），并与宿主扩展点协作；它不提供 DEX/原生字节码通道，不开放 Compose/View 注入、任意 Android API、任意进程或 Web runtime。需要 Node/Cordis 生态的包可走默认关闭的可选 Node 侧车兼容层。

外部插件默认不启用；使用者必须在 Eta 中明确授予清单声明的能力，再手动启用。只申请完成任务所需的最小能力。撤销授权会影响运行时可见的贡献，但不要把本地 SHA-256 内容 pin 当作发布者身份认证。

## 五分钟起步

需要 Python 3；开发工具只使用 Python 标准库，不安装第三方包。

在仓库根目录运行：

```text
python tools/etap-devkit/etap.py init com.example.hello "Hello Eta" --out hello-eta
python tools/etap-devkit/etap.py validate hello-eta
python tools/etap-devkit/etap.py pack hello-eta --out hello-eta.etap
```

将 `hello-eta.etap` 复制到设备，在 Eta 的「设置 → 插件 → 导入插件」中选择它。对模板显式授权 **Agent Tools**，手动启用，然后让 Agent 调用 `hello_eta`。导入通过只表示包结构被接受；仍需在目标 Eta 版本/设备验证实际行为。

## 只需理解两个文件

### `manifest.json`

- `manifest.id`：稳定、唯一、反向域名风格 ID；限定小写字母、数字、点、下划线、连字符。
- `manifest.version`：插件版本字符串。升级时递增版本，但当前本地重复导入需要先卸载旧包。
- 脚本包 `runtime` 必须为 `V8`，不再接受 `JS` / `QUICKJS` 等旧运行时名；`defaultEnabled`、`essential` 必须为 `false`；`maxCrashes` 必须为 `1`；不要添加 `entry`。
- V8 打包配额按层限制：`.etap` 压缩包 ≤ 32 MB、解压总大小 ≤ 64 MB、单个脚本 ≤ 4 MB、包内条目 ≤ 256 个。语法为 ES5/SES 风格受限脚本；V8 内置 Node 兼容层（见后文）提供常用同步内置模块、CommonJS/ESM 壳、包内/`node_modules` 纯 JS 模块解析，以及虚拟时钟定时器与 Promise/async 异步泵、`fetch`/`Headers`/`Response`/`AbortController`、`timers/promises`（经授权宿主网络代理）、`package.json` `exports`/`imports` 条件导出、动态 `import()`/`import.meta` 以及纯 JS `crypto` 哈希/HMAC/PBKDF2；但不提供真实异步 I/O、DOM、Compose、完整 Node 运行时或原生扩展。
- `capabilities` 是插件申请的能力，不是自动授予。工具的 `requiredCapabilities` 也必须包含在清单能力里。
- 工具 schema 的 function 名称必须与工具 `name` 相同；必须声明唯一执行器：`script`、受限 `browserAction` 或受限 `fileOperation`。

### `tools/*.js`

脚本作为隔离执行器运行，输入通过 `args` 提供，返回值交给宿主。模板只做纯输入/输出处理，不接触 Android API、文件、网络或用户数据。可使用 Node 兼容层的同步内置模块（如 `path`、`buffer`、`util`）、`module.exports` 写法与 `v8ModuleRoots` 声明的包内模块，但不要假设完整 Node.js、DOM、Compose 或含原生扩展的 npm 包存在。

## 本地检查与打包

`tools/etap-devkit/etap.py` 提供三个命令：

- `init <id> <name> [--out 目录]`：只在空目录创建最小模板，不覆盖已有文件。
- `validate <目录>`：检查 ZIP 路径白名单、大小限制、manifest 基础字段、capability 配对、工具 schema、脚本存在性及 Skill 大小。
- `pack <目录> [--out 文件.etap]`：检查成功后生成 `.etap` ZIP。

这个轻量工具用于降低常见格式错误，不是 Eta Kotlin loader 的完整副本。任何未覆盖、运行时依赖或版本差异仍以目标 Eta 版本导入结果为准。错误会指出文件或字段；修复后重新执行 `validate`。

## 可用扩展面概览

| 外部扩展面 | 清单能力 | payload | 备注 |
| --- | --- | --- | --- |
| Agent 工具 | `agent_tools` | `tools` | JS、受限浏览器动作或受限文件操作三选一；单包最多 16 个 |
| Skills | `skills` | `skills` | instructions 随包内嵌；不是任意 Skill 文件系统访问 |
| UI 页面/功能/主题 | `ui` | `uiPages`、`features`、`browserUi`、`themes`、`startupAnimations` | 宿主声明式渲染；不能注入 Compose/View/WebView |
| 空聊天页快捷建议 | `ui` | `chatSuggestions` | 最多 8 项，声明 `id/title/prompt`，可选 `icon/priority`；宿主与内置建议合并后最多展示 4 张卡片，纯文案不执行脚本 |
| MCP server | `mcp` + `network` | `mcpServers` | 远端 HTTP 定义；不是在插件中启动任意本地服务 |
| MCP 连接器目录 | `mcp` + `network` | `connectorCatalog` | 向连接器市场追加预填条目（名称、分类、认证方式、端点、提示与令牌入口）；只展示与预填，不自动创建连接 |
| 连接器目录接管 | `connectors` + `network` | `connectorCatalogProviders` + `providers/*.js` | 外部插件脚本动态返回整份连接器目录，在「连接应用」页选择后接管内置目录；失败/停用/卸载自动回退内置目录 |
| 静态上下文 | `context` | `context` | 包作者提供的固定文本，不会自动获得会话/历史数据 |
| Prompt | `prompt` / `prompt_override` | `promptSegments` / `promptPresets` | 分别为片段与预设；谨慎避免覆盖用户意图 |
| Hooks/observer/workflow | 对应 `agent_hooks`、`agent_observer`、`agent_workflow` | 对应 payload | 事件与脚本须遵循 loader 白名单及运行时合同 |
| 调度/后台事件 | `scheduler`、`event` + `background_events` | `scheduler` | 事件类型与订阅受限，任务必须匹配已声明订阅 |
| Provider adapter | `model` + `network` | `providerAdapters` | base URL 与脚本由宿主 broker/策略控制 |
| 执行环境/backend | 对应 `execution_environment`、`execution_backend` 等 | 对应 payload | 部分能力受宿主功能、profile 和用户授权限制；backend 不接受 command=true |
| TTS | `tts` | `tts` | 外部插件可接管核心朗读：设置 → 语音 → 播报服务 → 插件朗读接管中选择；失败/停用/卸载自动回退到已配置播报服务（或系统朗读） |
| ASR | `asr` + `network` | `asrProviders` + `providers/*.js` | 外部插件可接管核心语音识别：设置 → 语音 → 语音识别 → 插件识别接管中选择；通过宿主一次性音频句柄 multipart 上传，失败/停用/卸载自动回退支持文件识别的内置服务 |
| 知识库文档解析 | `knowledge` + `network` | `knowledgeParsers` + `providers/*.js` | 外部插件可接管核心知识库导入解析：知识库页选择插件解析器；通过宿主一次性文档句柄 multipart 上传，支持扫描版 PDF/OCR；失败/停用/卸载自动回退内置解析链 |
| 档案记忆工具 | `memory` + `network` | `memoryProviders` + `providers/*.js` | 外部插件可接管核心 `memory_remember` / `memory_recall` / `memory_forget`：记忆页选择插件记忆服务；失败/停用/卸载自动回退本地档案存储 |
| Secret 设置 | `secrets` | `settings.fields` 中 `type=secret` | secret 默认值必须为空，由宿主存储与授权处理 |
| 侧车插件模块 | `sidecar_plugin` | `sidecarPlugins` | 包内 `sidecar/*.mjs|js|cjs` 单文件或 `sidecar/<目录>/...` 多文件包（可含 `package.json`、`node_modules/`、`.json` 与 `.node`/`.wasm` 二进制，最多 1024 文件/24 MiB），在 Node 侧车进程中运行（支持 `setup(ctx)`、CJS/ESM 或 `compat:"cordis"` 的 `apply(ctx)`）；需用户明确授予，未授予/未启用不会部署到 rootfs |
| 侧车工具桥接 | `agent_tools` + `sidecar_plugin` | `sidecarTools` | 把本包侧车模块注册的工具映射为 Agent 工具，加载器生成 V8 `hostCall("sidecar.invokePluginTool")` 代理；`plugin` 必须指向本包 `sidecarPlugins` |
| 多模态生成结果桥 | `agent_tools` + `multimodal_generation` + `network` | 工具返回 `media_request` | 支持 image/video/audio 的 HTTPS 下载、落盘与聊天原生卡片展示；旧 `image_generation` + `image_request` 继续兼容 |
| 多模态服务商 | `multimodal_generation` + `network` | `multimodalProviders` + `providers/*.js` | 注册 image/video/audio 生成服务商，设置页可与内置服务商并列选择；内置服务商也通过同一扩展点贡献 |
| 网页搜索服务 | `web_search` + `network` | `webSearchProviders` + `providers/*.js` | 真正接管核心 `web_search`：设置页可选择插件搜索，插件失败/停用/卸载自动回退到已配置的内置搜索 |
| 网页读取服务 | `web_fetch` + `network` | `webFetchProviders` + `providers/*.js` | 真正接管核心 `fetch_url`：设置页可选择插件读取，插件失败/停用/卸载自动回退到已配置的读取链路 |
| 插件间服务 | `services` | `serviceProviders` | 外部 V8 插件声明 JSON 服务供其他插件经 `services.list` / `services.call` 消费；调用方与提供方都必须获授 `services` |
| 第三方运行时 | `runtime_families` | `runtimeFamilies` | 向 Linux 运行时市场贡献 aarch64 运行时 family；制品为 HTTPS + SHA-256 钉死的 tar 包，启用后出现在市场，停用即撤下 |

完整字段合同、容量上限及校验顺序以 `app/src/main/kotlin/io/github/mangi/eta/plugin/EtapPackageLoader.kt`、`PluginManifest.kt`、`EtapPluginSettings.kt` 为准。样例在 `samples/plugins/`。不要把单元测试断言或静态 payload 解析当成真机端到端支持证明。

## MCP 连接器目录契约（connectorCatalog）

插件可以向 MCP 连接器市场追加预填条目，让第三方或自建服务出现在“连接器目录”里，而不用改宿主代码：

```json
{
  "manifest": {
    "capabilities": ["mcp", "network"]
  },
  "connectorCatalog": [
    {
      "id": "demo_notes",
      "name": "Demo Notes",
      "description": "Example third-party MCP connector contributed by a plugin.",
      "category": "office",
      "auth": "bearer",
      "keywords": ["demo notes", "demo笔记"],
      "endpoint": "https://mcp.example.com/mcp",
      "monogram": "DN",
      "color": "#5B6CFF",
      "tokenUrl": "https://example.com/account/tokens",
      "hint": "Create a personal access token, then paste it here."
    }
  ]
}
```

- 声明 `connectorCatalog` 时必须同时声明 `mcp` 与 `network` capability，并在插件页显式授予；单包最多 16 条。
- 必填字段：`id`（包内唯一，不能覆盖内置目录 ID）、`name`、`description`、`category`、`auth`。
- `category`：`office`、`email`、`dev`、`data`、`collab`、`design`、`commerce`、`cloud`、`bot`、`local`。
- `auth`：`oauth`、`bearer`、`headers`、`url_key`、`public`、`command`、`manual`、`custom`。`oauth`/`bearer`/`headers`/`url_key`/`public` 必须提供 `https://` 的 `endpoint`；`headers` 必须提供 `headersTemplate`；`command` 必须提供 `command`。
- 可选字段：`monogram`（最多 4 字符）、`color`（`#RRGGBB` 或 `#AARRGGBB`）、`domestic`、`tokenUrl`、`hint`、`keywords`、`keyParam`、`environmentTemplate`、`optionalEnvironmentTemplate`、`cookieLoginUrl`、`cookieEnvKey`、`oauthCallbackPath`。
- `keywords`：最多 8 个触发词（2–24 字、不含控制字符、大小写不敏感去重）。聊天页仅在用户消息明确命中服务名称、id、内置别名或 `keywords` 且该连接器未连接时，在输入框上方显示一条轻量推荐；全局最多 24 小时一次，同一连接器 7 天一次，点“去连接”直接进入对应连接流程，点忽略后该连接器永久不再推荐。角色扮演会话不触发。
- 目录条目只负责展示和预填表单，不会自动创建 MCP 服务器、不会执行脚本、也不会替用户连接；真正保存仍走 MCP 设置页统一的发现/授权流程。
- 内置目录仍然优先；插件条目停用后立即从市场消失。`oauth` 条目若服务端不支持动态注册，保存失败后会回退到令牌/自定义表单。
- 静态 `connectorCatalog` 条目仍只追加、不覆盖内置 ID；如需整份接管目录，请使用下方的 `connectorCatalogProviders`。

## 插件接管中心

「设置 → 扩展 → 插件接管中心」把目前可由外部插件接管的核心链路集中到一处：

- 覆盖网页搜索、网页读取、朗读播报、语音识别、知识库文档解析、档案记忆工具、连接器目录 7 个域。
- 每个域可选择内置实现或任一当前已启用、已授权的插件提供者；选择会写回对应业务原有设置，插件页/语音页/知识库页/记忆页/连接应用页各自的下拉选择保持同步。
- 每项显示当前接管状态：内置实现、已由所选插件接管，或所选插件不可用（此时业务侧自动回退内置实现）。
- 记录搜索、读取、知识库解析、档案记忆与连接器目录提供者的最近运行结果（最近失败原因、最近成功耗时）；重复失败不会越过插件既有的崩溃隔离与自动停用规则。
- 统一入口只负责展示与切换，不替代各业务已有的权限校验、一次性上传句柄、网络代理与回退逻辑。

## 核心连接器目录接管（connectorCatalogProviders）

外部插件可以通过脚本动态返回整份 MCP 连接器目录，在「连接应用」页选择后真正接管内置目录来源：

```json
{
  "manifest": {
    "capabilities": ["connectors", "network"]
  },
  "connectorCatalogProviders": [
    {
      "id": "remote",
      "name": "远程连接器目录",
      "script": "providers/catalog.js"
    }
  ]
}
```

- 每个插件最多 4 个目录提供者；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且包内唯一；`name` 1–48 字符；脚本路径必须匹配 `providers/<名称>.js`。插件必须同时声明并获授 `connectors` 与 `network`。
- 脚本入参：`args.locale` 为系统语言，声明 `secrets` 时 `args.settings` 包含插件配置；脚本可通过 `hostCall("http.request", ...)` 拉取远端目录（仍沿用公网 HTTPS + 443 + 公网 IP 校验与响应体积上限）。
- 脚本返回 `{"ok":true,"entries":[...]}`，或直接返回条目数组；每个条目使用与 `connectorCatalog` 同一套字段校验规则，单次最多 64 条且至少 1 条；失败返回 `{"ok":false,"message":"可读原因"}`。
- 在「连接应用」页顶部「连接器目录来源」选择 `owner/id` 后，目录改由该插件返回的整份列表提供，允许插件条目复用/覆盖内置 ID，仅保留内置“自定义”入口与静态追加条目；未选择、加载中、加载失败、插件停用或卸载时自动回退内置目录。
- `samples/plugins/eta-connector-catalog-demo` 提供可选 HTTPS 远端目录的示例。


## 第三方运行时契约（runtimeFamilies）

插件可以通过 `runtimeFamilies` 向 Eta Linux 运行时市场添加新的工具链 family（例如 Deno、Bun、Ruby 等），而不用改宿主代码：

```json
{
  "manifest": {
    "capabilities": ["runtime_families"]
  },
  "runtimeFamilies": [
    {
      "id": "deno",
      "displayName": "Deno",
      "versions": [
        {
          "version": "2.5.0",
          "stripComponents": 0,
          "installBytes": 150000000,
          "commands": ["deno"],
          "versionArgs": ["deno", "--version"],
          "versionExpect": "deno 2.5.0",
          "artifacts": [
            {
              "id": "deno-2.5.0",
              "fileName": "deno-aarch64-unknown-linux-gnu.tar.gz",
              "url": "https://downloads.example.com/deno/deno-aarch64-unknown-linux-gnu.tar.gz",
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
              "sizeBytes": 12345678
            }
          ]
        }
      ]
    }
  ]
}
```

- 声明 `runtimeFamilies` 时必须同时声明 `runtime_families` capability，并在插件页显式授予。启用插件后 family 立即出现在运行时市场与 `linux_environment` 的 runtime 枚举中；停用插件即撤下。
- 单包最多 4 个 family，每个 family 最多 8 个版本；每个版本可含 1–4 个制品。`id` 不能与内置的 `python`、`node`、`jdk`、`go`、`rust`、`android`、`gradle` 冲突，也不能被其他已启用插件占用。
- 制品只接受 HTTPS、公网主机、带小写 64 位 SHA-256 与精确字节数的 tar 压缩包（gzip/xz 由 guest tar 自动识别），`stripComponents` 仅允许 0 或 1；单制品上限 1.5 GiB，`installBytes` 上限 6 GiB 且不得小于制品总大小。
- 外部运行时**不支持**宿主包装脚本（`wrappers`）、`buildProbe`、`environment` 或自定义环境变量；命令必须放在解包后版本目录的 `bin/<command>` 下。`versionArgs[0]` 必须属于 `commands`，安装器会在激活前运行它并核对 `versionExpect`，不符即回滚暂存目录。
- 上面的地址、摘要与大小仅为格式示意，必须替换成实际发行包的 HTTPS 地址、SHA-256 与字节数。
- 运行时安装仍需 Linux 环境就绪；制品下载、摘要校验、解包、自检与回滚沿用 `RuntimeInstaller`。插件停用或卸载不会自动删除已经安装的版本目录和 `/usr/local/bin` 命令链接；如不再需要，先在运行时市场卸载对应版本，再停用/卸载插件。
- 该能力允许插件指定可执行的第三方二进制，属于高风险能力；只在信任插件作者与制品来源时授予。

## 插件间服务契约（serviceProviders）

外部插件可以在 `manifest.json` 顶层声明 `serviceProviders`，把能力暴露给其他插件，而不必改写宿主 Kotlin 代码：

```json
{
  "manifest": {
    "capabilities": ["services"]
  },
  "serviceProviders": [
    {
      "id": "demo.greeter",
      "script": "tools/greeter.js",
      "methods": ["hello"]
    }
  ]
}
```

- 每个服务声明 `id`、`methods`（1–16 个不重复方法名）与 `script`（`tools/`、`hooks/` 或 `events/` 下的 `.js`）；单包最多 8 个服务。声明 `serviceProviders` 时必须同时声明 `services` capability，并在插件页显式授予。
- 服务脚本接收 `{ caller, service, method, args }`，返回可 JSON 序列化的结果；在隔离 V8 中运行，沿用 30 秒单次预算、128 MB 堆、2 MB 结果与 32 次宿主调用上限。嵌套服务调用深度上限为 4。
- 任何已启用且获授 `services` 的插件可用 `hostCall("services.list", "{}")` 查看当前可用服务，再用 `hostCall("services.call", JSON.stringify({ service, method, args }))` 调用；宿主返回信封中的 `result` 即提供方返回值。
- 服务 ID 全局唯一；同一时间出现多个已启用提供方时，调用会 fail-closed 返回冲突错误，而不是随机挑选。停用提供方或撤销其 `services` 授权后服务立即不可用。
- `services` 也是通用宿主 RPC 能力的门槛；外部包只有声明并获授它，才能调用 `host.info`、`skills.*`、`storage.*` 等宿主方法。参见 `samples/plugins/eta-service-demo/`。

## 多模态生成工具结果契约

需要把自己服务生成的图片、视频或音频直接渲染在聊天界面里时，在 `manifest.capabilities` 声明 `multimodal_generation` 与 `network`，并给工具声明 `requiredCapabilities: ["multimodal_generation"]`。工具脚本返回的 JSON 放入 `media_request`：

```json
{
  "ok": true,
  "media_request": {
    "kind": "video",
    "url": "https://example.com/generated.mp4",
    "prompt": "海边日落延时摄影",
    "model": "my-video-model",
    "aspect_ratio": "16:9",
    "resolution": "720p",
    "duration": 8
  }
}
```

- `kind` 必须是 `image`、`video` 或 `audio`；`url` 必须是 HTTPS 且不超过 4096 字符。
- 可选字段：`prompt`、`model`、`aspect_ratio`、`resolution`、`duration`（视频 1–60 秒；音频可用 `duration_seconds`）、`voice`、`speed`（0.5–2.0）。
- 宿主会校验响应 `Content-Type` 前缀（`image/`、`video/`、`audio/`）并限制大小（图片 20 MiB、视频 200 MiB、音频 50 MiB），下载后保存到受管目录并把结构化展示负载写入 `command`，聊天流会按媒体类型渲染原生图片、视频或音频卡片。
- 旧插件可继续使用 `image_generation` 能力和 `image_request` 字段，宿主会按图片请求兼容处理；新插件建议统一使用 `media_request`。
- 生成请求只是结果下载与展示桥，真正的生成 API 调用、密钥管理和参数逻辑仍由插件自己完成，并要遵守自己的能力声明与用户授权。

## 多模态生成服务商扩展（multimodalProviders）

除了用工具和结果桥展示媒体，插件还可以注册自己的图片、视频或音频生成服务商，直接出现在「设置 → 多模态生成」的服务商列表中：

```json
{
  "manifest": {
    "capabilities": ["multimodal_generation", "network"]
  },
  "multimodalProviders": [
    {
      "providerId": "my.media",
      "kinds": ["image", "video", "audio"],
      "label": "我的媒体服务",
      "summary": "由插件提供的多模态生成通道",
      "script": "providers/my.media.js"
    }
  ]
}
```

- 每个插件最多 8 个服务商、最多 3 种媒体类型；`providerId` 需匹配 `^[a-z][a-z0-9._-]{1,63}$` 且在包内唯一；`label` 1–64 字符，`summary` 可选且不超过 240 字符。
- 脚本路径必须是 `providers/<名称>.js`（≤ 128 KiB），脚本以 IIFE 或顶层表达式返回结果对象。宿主调用脚本时传入的 `args` 包含：`providerId`、`kind`（`image` / `video` / `audio`）、`prompt`、`aspectRatio`、`resolution`、`count`、`durationSeconds`、`voice`、`speed`；若插件声明了 `settings`，宿主还会附带非敏感配置（获授 `secrets` 时含 secret 字段），插件可在自己的设置页配置参数。
- 脚本返回对象。成功：`{"ok": true, "url": "https://...", "model": "可选", "duration_seconds": 8, "revised_prompt": "可选"}`；失败：`{"ok": false, "code": "MY_ERROR", "message": "可读原因"}`。
- 生成 API 调用通过宿主 HTTP broker 完成：脚本使用 `hostCall("http.request", JSON.stringify({...}))` 发起请求。成功返回宿主 RPC 信封，`result` 含 `status`（HTTP 状态码）、`contentType`、`body`（UTF-8 文本，最多 192 KiB）；HTTP 4xx/5xx 仍返回 `ok:true`，由脚本按 `status` 处理。网络失败或参数被拒绝时返回 `ok:false` 与 `error.code/message`。
- broker 请求字段：`method`（`GET` / `POST` / `PUT` / `PATCH` / `DELETE`，默认 `GET`）、`url`、`headers`（对象，可选）、`body`（字符串或 JSON 对象/数组，可选）、`delayMs`（0–10000，进入请求前在宿主侧等待，用于异步任务轮询且可响应取消）。单次脚本执行最多 32 次 `hostCall`（含 `http.request`），每次请求有连接/读写超时（10s / 30s / 15s，总 45s）且不自动重试。
- broker 安全边界：只允许 `https://` 且端口必须是 443，拒绝 URL 内嵌账号密码；目标主机的 DNS 解析结果必须全部是公网单播地址，阻断 `localhost`、`.local` / `.internal` / `.home.arpa`、私网、回环、链路本地、CGNAT、组播、文档保留地址及云元数据地址；不跟随重定向；`Host`、`Content-Length`、`Connection`、`Transfer-Encoding`、`Upgrade`、`Proxy-*`、`TE`、`Trailer`、`Keep-Alive`、`Expect`、`Accept-Encoding` 等传输层请求头禁止脚本设置（压缩编码由宿主 OkHttp 透明处理）；请求头最多 24 个、单个值最多 2048 字节、总量最多 8 KiB；请求体最多 128 KiB，响应体最多 192 KiB。
- broker 仅对同时声明并获授 `multimodal_generation`、`web_search` 或 `web_fetch` 与 `network` 的已激活 JS 插件开放；未授予、插件已停用或激活代际失效都会返回宿主 RPC 错误。获授 `secrets` 时脚本可通过 `args.settings` 使用密钥并自行放入 `Authorization` 请求头，但密钥只会发送给脚本指定的、通过上述校验的公网 HTTPS 地址。
- 脚本返回结果中的 `url` 必须是 HTTPS 且不超过 4096 字符，由宿主统一下载：不跟随重定向、严格校验 `Content-Type` 前缀、限制大小（图片 20 MiB、视频 200 MiB、音频 50 MiB）并写入受管目录。脚本自身的网络访问只能经过上面的 `http.request` broker，不能直连网络或写出受管目录。
- 脚本服务商暂不支持参考图；图片编辑请求请选用内置服务商，避免静默丢弃参考图。

下面是一个通过 POST 提交异步任务并轮询结果的最小脚本示例（返回对象，不需要 `JSON.stringify` 结果）：

```js
(function () {
  function call(req) {
    var envelope = JSON.parse(hostCall("http.request", JSON.stringify(req)));
    if (!envelope.ok) throw new Error(envelope.error.code + ": " + envelope.error.message);
    return envelope.result;
  }
  var settings = args.settings || {};
  var submit = call({
    method: "POST",
    url: "https://api.example.com/v1/generations",
    headers: {
      "Content-Type": "application/json",
      "Authorization": "Bearer " + (settings.api_key || "")
    },
    body: { kind: args.kind, prompt: args.prompt, duration: args.durationSeconds }
  });
  if (submit.status < 200 || submit.status >= 300) {
    return { ok: false, code: "SUBMIT_FAILED", message: "HTTP " + submit.status };
  }
  var job = JSON.parse(submit.body);
  for (var i = 0; i < 12; i += 1) {
    var poll = call({
      method: "GET",
      url: "https://api.example.com/v1/generations/" + encodeURIComponent(job.id),
      headers: { "Authorization": "Bearer " + (settings.api_key || "") },
      delayMs: 2000
    });
    if (poll.status !== 200) continue;
    var state = JSON.parse(poll.body);
    if (state.status === "succeeded") {
      return { ok: true, url: state.result_url, model: state.model, duration_seconds: args.durationSeconds };
    }
    if (state.status === "failed") {
      return { ok: false, code: "GENERATION_FAILED", message: state.error || "生成失败" };
    }
  }
  return { ok: false, code: "POLL_TIMEOUT", message: "生成任务轮询超时" };
})()
```
- 用户选择插件服务商后，设置会保存在对应多模态配置中；插件被停用、卸载或所选服务商不存在时，执行会返回明确错误卡片并提示重新选择，不会退回错误的第三方服务。
- 内置的图片（Gemini / OpenAI 兼容 / xAI / 豆包 / 千问 / 硅基流动）、视频（Veo / OpenAI 兼容 / 豆包 / 可灵 / 通义万相）与音频（OpenAI 兼容 / Gemini / 硅基流动）服务商现在由内置插件 `core.multimodal_providers` 通过同一扩展点注册，内置与第三方 Provider 共享统一请求、结果与错误处理。内置 Provider 可使用原生客户端的高级能力（参考图、自定义 Header、轮询和取消），并受同一份设置与授权控制。
- 服务商插件必须同时获授 `multimodal_generation` 与 `network`；未授权时不会注册任何 Provider。

## 核心网页搜索接管（webSearchProviders）

插件不需要另造一个搜索工具，而是可以直接接管核心 `web_search` 的搜索出口：

```json
{
  "manifest": {
    "capabilities": ["web_search", "network"]
  },
  "webSearchProviders": [
    {
      "id": "my.search",
      "name": "我的网页搜索",
      "script": "providers/my.search.js"
    }
  ]
}
```

- 每个插件最多 4 个搜索服务；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且在包内唯一；`name` 1–48 字符；脚本路径由 loader 按标准脚本规则校验。
- 脚本入参 `args`：`query`、`maxResults`（1–10）、`locale`，以及宿主合并的 `settings`（声明 `secrets` 时可含密钥）。通过 `hostCall("http.request", ...)` 调用搜索 API，改用上面同一套 HTTPS 公网 broker 安全边界。
- 脚本返回：`{"ok": true, "results": [{"title": "...", "url": "https://...", "snippet": "...", "summary": "可选", "site_name": "可选", "date": "可选", "authority": 0-100, "rerank_score": 0.0}]}`；失败返回 `{"ok": false, "code": "MY_ERROR", "message": "可读原因"}`。宿主会再次校验 URL、数量、标题/摘要长度与总字符数。
- 在「设置 → 联网与搜索 → 网页搜索」选择「插件搜索接管」后，核心 `web_search` 优先执行该插件，返回结果包含 `provider: "plugin:<owner>/<id>"`、`scope: "plugin"`。插件停用、卸载、崩溃、超时或返回失败时自动回退到上方搜索服务，并在结果里标注 `fallback_from` 与 `fallback_reason`。
- 插件必须同时声明并获授 `web_search` 与 `network`；未授予时不会注册，停用插件即撤回服务并恢复内置搜索。

## 核心网页读取接管（webFetchProviders）

插件也可以直接接管核心 `fetch_url` 的远程正文抽取：

```json
{
  "manifest": {
    "capabilities": ["web_fetch", "network"]
  },
  "webFetchProviders": [
    {
      "id": "my.reader",
      "name": "我的网页读取",
      "script": "providers/my.reader.js"
    }
  ]
}
```

- 每个插件最多 4 个读取服务；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且在包内唯一；`name` 1–48 字符；脚本路径由 loader 校验为 `providers/<名称>.js`。
- 脚本入参 `args`：`url`、`maxChars`、`locale`，以及宿主合并的 `settings`（声明 `secrets` 时可含密钥）。通过 `hostCall("http.request", ...)` 访问公网 HTTPS 读取 API，沿用同一套 broker 安全边界。
- 脚本返回：`{"ok": true, "content": "# Markdown 正文或 HTML", "format": "markdown" | "text" | "html", "url": "可选最终 URL", "title": "可选标题", "truncated": false}`；失败返回 `{"ok": false, "code": "MY_ERROR", "message": "可读原因"}`。`format` 默认 `markdown`，正文最多 512,000 字符，宿主会再调用 HTML 抽取/链接解析与分页逻辑。
- 在「设置 → 联网与搜索 → 网页读取」选择「插件读取接管」后，核心 `fetch_url` 优先执行该插件，返回 `provider: "plugin:<owner>/<id>"`、`format` 与 `final_url`。插件失败、停用、卸载或返回无效正文时自动回退到上方读取服务（远端失败再回退本地抓取），并在结果里标注 `fallback_from` 与 `fallback_reason`。
- 插件必须同时声明并获授 `web_fetch` 与 `network`；未授予时不会注册，停用插件即撤回服务并恢复默认读取链路。

## 核心朗读接管（TTS 插件选择）

TTS 扩展点上的外部插件不再只是“第一个激活的自动生效”：在「设置 → 语音 → 语音合成 → 插件朗读接管」可显式选择一个 `owner/id`。

- 清单继续使用既有 `tts` 能力与 `tts.providers` 字段；脚本入参包含 `text`、`language`、`voice`、`speed`（以及 `settings` 中的插件配置）。
- 脚本通过 `hostCall("http.request", ...)` 访问公网 HTTPS 语音服务（需同时声明并获授 `tts` + `network`），返回/流出的 PCM 以宿主流式协议交给播放器（24 kHz 单声道 S16LE，单块上限 32 KiB）。
- 选中插件后，朗读与实时播报优先走该插件；插件未激活、执行失败、未输出音频或被停用/卸载时，自动回退到当前配置的内置播报服务；若内置服务为 `SYSTEM`，直接使用系统朗读，不再递归进入插件路径。
- 当选择了插件朗读时，可以不配置内置播报凭据；插件使用自己声明的 `settings` 与 `secrets` 字段保存密钥。

## 核心语音识别接管（asrProviders）

外部插件可以接管核心语音输入的录音转写：

```json
{
  "manifest": {
    "capabilities": ["asr", "network"]
  },
  "asrProviders": [
    {
      "id": "my.asr",
      "name": "我的语音识别",
      "script": "providers/my.asr.js"
    }
  ]
}
```

- 每个插件最多 4 个识别服务；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且包内唯一；`name` 1–48 字符；脚本路径必须匹配 `providers/<名称>.js`。
- 脚本入参：`args.audio`（由宿主补入一次性 `handle`，并附带 `mimeType/sampleRate/channels/bitsPerSample`）、`args.language`、`args.locale` 以及 `args.settings`（声明 `secrets` 时包含密钥）。
- 脚本通过 `hostCall("http.request", ...)` 上传音频。请求中加入 `audio` 对象时，宿主把对应句柄的 WAV 以 `multipart/form-data` 发送：
  ```json
  {"method":"POST","url":"https://api.example.com/asr","headers":{"Authorization":"Bearer ..."},
   "audio":{"handle":"args.audio.handle","field":"file","filename":"speech.wav",
            "contentType":"audio/wav","fields":{"model":"whisper-large-v3-turbo"}}}
  ```
  `audio` 与 `body` 互斥；音频大小上限 16 MiB，`fields` 最多 16 个字段；URL 仍沿用公网 HTTPS + 443 + 公网 IP 校验，响应上限 192 KiB。音频句柄按 `owner + generation + 本次执行` 校验，执行结束即失效，不能复用旧录音。
- 脚本返回 `{"ok":true,"text":"识别文本"}`；失败返回 `{"ok":false,"code":"...","message":"可读原因"}`。文本最长 50,000 字符。
- 在「设置 → 语音 → 语音识别 → 插件识别接管」选择 `owner/id` 后，录音走所选插件。插件失败、停用、卸载或未返回文本时回退到上方内置识别服务（仅 QWEN_FILE、MIMO、DeepSeek、SiliconFlow、Cloudflare、Groq、OpenAI 兼容、本地模型等支持文件识别的服务；若内置是流式或系统识别，则直接返回配置/插件错误）。插件必须同时声明并获授 `asr` 与 `network`。

## 核心知识库文档解析接管（knowledgeParsers）

外部插件可以接管知识库导入文件的正文解析：

```json
{
  "manifest": {
    "capabilities": ["knowledge", "network"]
  },
  "knowledgeParsers": [
    {
      "id": "my.ocr",
      "name": "我的文档 OCR",
      "script": "providers/my.ocr.js"
    }
  ]
}
```

- 每个插件最多 4 个解析器；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且包内唯一；`name` 1–48 字符；脚本路径必须匹配 `providers/<名称>.js`。
- 脚本入参：`args.document`（由宿主补入一次性 `handle`，并附带 `displayName`、`mimeType`、`formatHint`、`sizeBytes`）、`args.locale` 以及 `args.settings`（声明 `secrets` 时包含密钥）。`formatHint` 为 `pdf/word/presentation/spreadsheet/text` 之一。
- 脚本可本地解析，也可通过 `hostCall("http.request", ...)` 调用外部 OCR/文档解析服务。请求中加入 `document` 对象时，宿主把对应句柄的文件以 `multipart/form-data` 发送：
  ```json
  {"method":"POST","url":"https://api.example.com/ocr","headers":{"Authorization":"Bearer ..."},
   "document":{"handle":"args.document.handle","field":"file","filename":"document.pdf",
               "contentType":"application/pdf","fields":{"language":"chi_sim+eng"}}}
  ```
  `document` 与 `body` 互斥；文件大小上限 32 MiB，`fields` 最多 16 个字段；URL 仍沿用公网 HTTPS + 443 + 公网 IP 校验，响应上限 192 KiB。文档句柄按 `owner + generation + 本次执行` 校验，执行结束即失效，不能复用旧文件。
- 脚本返回 `{"ok":true,"format":"pdf","segments":[{"locator":"第1页","text":"正文"}],"notes":["可选说明"]}`；也可返回 `{"ok":true,"text":"整段正文"}`（宿主按空行分段）。正文合计最长 1,500,000 字符，最多 2,000 段；失败返回 `{"ok":false,"code":"...","message":"可读原因"}`。
- 在「设置 → 知识库 → 插件文档解析接管」选择 `owner/id` 后，新导入的文件会优先交给所选插件解析。插件失败、停用、卸载或超过大小限制时自动回退到内置解析链；插件必须同时声明并获授 `knowledge` 与 `network`。`samples/plugins/eta-knowledge-ocr-demo` 提供 OCR.Space 接管示例。

## 核心档案记忆接管（memoryProviders）

外部插件可以接管核心档案记忆工具，把读写与检索转到外部记忆服务：

```json
{
  "manifest": {
    "capabilities": ["memory", "network"]
  },
  "memoryProviders": [
    {
      "id": "my.memory",
      "name": "我的记忆服务",
      "script": "providers/my.memory.js"
    }
  ]
}
```

- 每个插件最多 4 个记忆服务；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$` 且包内唯一；`name` 1–48 字符；脚本路径必须匹配 `providers/<名称>.js`。
- 脚本入参：`args.action` 为 `remember` / `recall` / `forget`，`args.arguments` 是对应工具收到的原始参数对象，`args.locale` 为系统语言，声明 `secrets` 时 `args.settings` 包含插件配置。
- 脚本可调用 `hostCall("http.request", ...)` 访问外部记忆服务；`http.request` 沿用公网 HTTPS + 443 + 公网 IP 校验、128 KiB 请求体与 192 KiB 响应上限。
- 脚本返回 `{"ok":true,"result":{...}}`：`result` 必须是完整工具结果对象（与内置 `memory_remember` / `memory_recall` / `memory_forget` 的返回字段一致，如 `ok`、`entry`、`entries`、`matched_total`、`count` 等），宿主将其直接作为工具结果返回给模型；失败返回 `{"ok":false,"message":"可读原因"}`。
- 在「设置 → 记忆 → 插件档案记忆接管」选择 `owner/id` 后，三个档案记忆工具优先交给所选插件；插件失败、停用、卸载或返回非法结果时自动回退本地档案存储。插件必须同时声明并获授 `memory` 与 `network`。`samples/plugins/eta-memory-webhook-demo` 提供通用 webhook 示例。

## 外部插件接管上下文压缩摘要（compaction）

- 清单能力：`compaction`（只做本地摘要可只声明它）；如果脚本还要用 `hostCall("http.request")` 调用外部摘要服务，则同时声明 `network`，宿主会按 `network` 配对规则校验授权。
- 清单字段 `compactionProviders: [{ id, name, script }]`，每包最多 4 个；`id` 匹配 `^[a-z][a-z0-9._-]{1,63}$`，`script` 位于 `providers/*.js`。声明 `compaction` 与 `compactionProviders` 必须同时出现，缺一或多余都会被 loader 拒绝。
- 插件启用时通过 `EtapCompactionProviderRegistrar.register(...)` 注册到扩展点 `ExtensionPoints.COMPACTION_PROVIDERS`；宿主配置 `compactionContributionFactory` 与 `executeEtapCompactionProviderScript(...)`，脚本只在宿主获授 `compaction` 后执行。
- 脚本入参（`args`）：`transcript`（有界对话历史文本，最多 20 万字符）、`previousSummary`（已有摘要文本，最多 5 万字符）、`targetChars`（当前 `CompactionSettings.maxSummaryChars`）、`roleplay`（是否角色扮演会话）、`locale`；声明 `secrets` 时 `args.settings` 包含插件配置。
- 脚本返回 `{"ok":true,"summary":"摘要正文"}`；`summary` 必须非空、无 NUL、去空白后不超过 40 万字符。失败返回 `{"ok":false,"message":"可读原因"}`。非 JSON、`ok` 非真、空摘要、超长摘要或脚本异常都会记为失败并自动回退内置 `AgentContextSummarizer` 模型摘要。
- 接管点在 `AgentContextCompactor` 的摘要阶段：外部摘要成功后跳过内置摘要模型请求（`usage=null`，`llmMs` 记录插件耗时），但仍保留 `pendingResponse` 保护、归档头、确定性工具账本、缩小校验、策略过期检查与取消检查；归档写入、账本内容与历史缩减规则不变。插件摘要同样会经过 `buildReducedResult` 校验，无法缩小上下文时仍按原逻辑报错并保留原文。
- 选择入口：插件接管中心「上下文压缩摘要」下拉（写入 `eta_compaction_settings/compaction_plugin_key`），留空即使用内置摘要。健康记录在接管中心显示最近成功耗时与失败原因。
- 停用、卸载插件或撤销 `compaction` 授权后，接管中心会把选择显示为不可用并自动回退内置摘要；示例见 `samples/plugins/eta-compaction-demo/`。

## 运行时模型与安全边界

- 标准 ETAP 脚本统一在独立隔离进程中由 **V8** 执行，脚本和结果通过文件描述符传递，宿主调用走 `hostCall(method, payload)` JSON 桥。V8 隔离进程拥有 128 MB 旧生代堆上限、30 秒单次执行预算、2 MB 结果上限、32 次宿主调用上限，以及 256 KB 请求 / 512 KB 返回的单次载荷上限。
- V8 只加载 JavaScript，不加载 DEX、Kotlin/Java 字节码或原生库；需要额外原生能力时应由宿主扩展点提供受控接口，而不是把原生代码塞进 `.etap`。
- V8 隔离运行时内置 **Node 兼容层 v1.5**（`V8NodeCompat`）：脚本可以使用 CommonJS 壳 `module`/`exports`/`require`/`__filename`/`__dirname`、原有 IIFE 返回值写法，以及同步内置模块 `assert`、`buffer`、`events`、`module`、`os`、`path`、`process`、`querystring`、`stream`（基础流）、`string_decoder`、`timers`、`url`、`util`；同时提供全局 `process` 最小同步子集、`Buffer`、`TextEncoder`/`TextDecoder`、`atob`/`btoa`、静默 `console`，`fetch`/`Headers`/`Response`/`Request`/`AbortController`/`AbortSignal`、`timers/promises`，以及 `setTimeout`/`setInterval`/`setImmediate`/`queueMicrotask` 与 Promise/`async` 异步泵。`module.exports = function (args) { ... }` 或 `async function (args)` 会被入口直接调用；返回 Promise 时由异步泵推进直到兑现/拒绝。包可在顶层声明 `v8ModuleRoots`（`lib` / `modules` / `node_modules` 的子集，最多 64 个 `.js/.cjs/.mjs/.json` 模块、单文件 ≤ 512 KiB、总计 ≤ 2 MiB），在 V8 内虚拟解析相对路径、裸包名、`package.json` 的 `main`、`exports` 条件导出/子路径/通配模式、`imports`（`#` 开头）与包名自引用，支持目录 `index` 与 `.mjs`/`"type":"module"` 包内 `.js` 的同步 ESM 语法子集（含 `import.meta.url` 与动态 `import()`）；不开放 `fs`/`http`/`https`/`net`/`child_process`/`zlib`/`vm` 等原生模块，网络与存储继续走获授权的宿主 RPC（`fetch` 由 `network` + `agent_tools`/`agent_workflow` 等网络提供方能力共同授权后走宿主 `http.request` 代理）；`crypto` 仅提供纯 JS 同步哈希/HMAC/PBKDF2，不伪造安全随机数或加密/签名能力；示例见 `samples/plugins/eta-node-compat-demo/`、`samples/plugins/eta-node-modules-demo/`、`samples/plugins/eta-node-esm-demo/`、`samples/plugins/eta-node-async-demo/`、`samples/plugins/eta-node-fetch-demo/`、`samples/plugins/eta-node-crypto-demo/` 与 `samples/plugins/eta-node-exports-demo/`。
- 需要 Node.js/Cordis 包时优先使用上面的 V8 Node 兼容层；只有确需原生扩展、`child_process` 或完整 Node 运行时且 V8 兼容层确实无法承载时，才使用默认关闭的 **Node 侧车兼容层**，在用户明确授予 `sidecar_plugin` 后作为外部进程运行；它不是主插件运行时，也不应依赖它承载所有插件。

## 空聊天页快捷建议契约（chatSuggestions）

插件可以让自己的常用入口直接出现在空聊天页建议卡片里，而不必改宿主界面：

```json
{
  "manifest": { "id": "com.example.starter", "capabilities": ["ui"] },
  "chatSuggestions": [
    { "id": "daily-plan", "title": "帮我规划今天", "prompt": "请根据我今天的待办和空闲时间，帮我安排一份清晰可执行的日程。", "icon": "sparkles", "priority": 50 }
  ]
}
```

- 需要声明并获授 `ui` 能力；停止插件或撤销 `ui` 后卡片自动消失。
- 最多 8 项，`id` 包内唯一；`title` 不超过 48 字，`prompt` 不超过 2000 字；`icon` 取 `sparkles`、`code`、`search`、`edit`、`extension`、`chat`，`priority` 取 -1000–1000。
- 点击卡片只会把 `prompt` 交给聊天发送入口，由用户确认发送；插件不能借此自动发送、读取历史或注入节点。
- 宿主将已启用插件的卡片按 `priority` 降序排在内置建议之前，总计最多展示 4 张；角色扮演会话不展示。

示例见 `samples/plugins/eta-chat-suggestions-demo/`。

## V8 Node 兼容层（v1.5：包解析、ESM 动态导入、网络与纯 JS crypto）

Eta 的外部 ETAP 插件不引入第二套主运行时：Node 生态优先在 V8 隔离进程内通过兼容层承接，辅内核只作为确需完整 Node 运行时的兜底。

- **CommonJS 入口**：入口脚本虚拟路径为 `__entry__.js`，可直接 `require("./lib/format")`、`require("node:path")`、`require("some-pure-js-pkg")`；支持 `module.exports = ...`、`exports.x = ...` 与 `module.exports = function (args) { ... }`（入口函数会以 `args` 调用，返回对象自动序列化）。原有 IIFE 返回 JSON 字符串的 ETAP 脚本保持不变。入口脚本本身仍按 CommonJS 执行，但可以直接 `require()` 或 `import` 加载包内 ESM 模块。
- **包内模块与纯 JS npm 包**：在清单顶层用 `v8ModuleRoots` 声明模块根，只允许 `lib`、`modules`、`node_modules`（最多 4 项、不可重复），加载器会把根目录下的 `.js` / `.cjs` / `.mjs` / `.json` 文件读入虚拟模块表（最多 64 个文件、单文件 ≤ 512 KiB、总计 ≤ 2 MiB），随包保存并在 V8 执行时注入；未在已声明根目录下的散落模块文件会被 `ETAP_UNREFERENCED_ENTRY` 拒绝，声明根内文件全部计入模块表。
- **解析规则**：支持相对路径 `./`、`../`、根路径 `/`，以及裸模块名（先当前路径再逐级向上查找 `node_modules/<name>`）；每个候选依次尝试原路径、`.js`、`.cjs`、`.mjs`、`.json`、`package.json` 的 `main`、目录 `index.js`/`index.cjs`/`index.mjs`/`index.json`；支持 `require.resolve`、循环依赖与模块缓存。支持打包在 `node_modules/` 下的纯 JS 包及其相互依赖（含 `@scope/pkg` 路径）；不扫描真实文件系统，也不从网络下载 npm 包，打包 ETAP 前需自行把纯 JS 依赖收进 `node_modules/`。
- **同步 ESM 子集**：`.mjs` 文件始终按 ESM 编译；`.js` 文件在最近的 `package.json` 声明 `"type": "module"` 时按 ESM 编译（`.cjs` 始终是 CommonJS）。支持默认导入、命名导入 `{ a, b as c }`、命名空间 `* as ns`、副作用导入、`export default`（表达式、函数、类、匿名函数/类）、`export function` / `async function` / `class`、`export const/let/var` 的简单标识符声明、`export { a as b }`、`export { ... } from`、`export * from` 与 `export * as ns from`；在 V8 内转换为同步 CommonJS 执行。CommonJS `require()` 加载 ESM 时返回命名空间对象，默认导出位于 `.default`；ESM 默认导入 CommonJS 时等价于 `module.exports`，命名导入读取其属性。ESM 解析为静态转换，不保留实时绑定（live binding）语义；导出声明必须是顶层简单标识符，不能使用解构导出。
- **异步泵与定时器**：支持 `async`/`await`、原生 `Promise`、`Promise.all`/`race` 等组合；入口返回 Promise 时，宿主会重复调用 `__etaAsyncStep()` 推进 JS 微任务、定时器与 V8 Promise 微任务，直到兑现、拒绝或预算耗尽。提供全局及 `timers` 内置模块的 `setTimeout`、`clearTimeout`、`setInterval`、`clearInterval`、`setImmediate`、`clearImmediate`、`queueMicrotask`；定时器按虚拟时钟立即推进，设置 10 秒延迟不会真实阻塞 10 秒，适合重试/退避逻辑。`async` 函数返回 Promise 时，兑现值按 JSON 序列化返回，拒绝会报 `ASYNC_REJECTED`；Promise 长时间不结束时报 `ASYNC_UNSETTLED`，超过约 25 秒异步泵预算（服务总看门狗 30 秒）报 `ASYNC_TIMEOUT`。`hostCall` 仍为同步调用，可在 `async` 函数中直接调用；`process.nextTick` 为兼容旧插件保持同步执行，需要让出执行权请用 `queueMicrotask`、`Promise.resolve().then` 或 `setTimeout(..., 0)`。不支持真实并发、异步 I/O 或事件循环等待外部回调，详见“尚未覆盖”。
- **fetch 与标准补全**：提供全局 `fetch(input, init)`、`Headers`、`Response`、`Request`、`AbortController` 与 `AbortSignal`（含 `AbortSignal.abort()`/`timeout()`），以及 `timers/promises`（`setTimeout`/`setImmediate`/`scheduler.wait`，支持 `signal`）。`fetch` 不直接联网：它把请求整理成宿主 `MultimodalHttpBroker` 契约后调用 `hostCall("http.request", ...)`，因此插件必须同时声明并获授 `network` 与至少一个网络提供方能力（工具/工作流插件对应 `agent_tools` 或 `agent_workflow`，其他如 `web_fetch` 等仍按原规则），否则 Promise 以带 `code = "CAPABILITY_DENIED"` 的 `Error` 拒绝。请求沿用宿主代理边界：仅 HTTPS 443、目标必须解析为公网单播地址、不跟随重定向、GET 不允许 body、禁止脚本设置 Host/Connection/Content-Length/Proxy-* 等请求头、请求体 ≤ 128 KiB、响应体 ≤ 192 KiB、每次执行最多 32 次宿主调用；响应头目前只回传 `content-type`。`response.ok`/`status`/`statusText`/`headers`/`url` 与 `text()`/`json()`/`arrayBuffer()`/`clone()` 均可用；4xx/5xx 仍返回 `Response` 而不是 reject，只有宿主错误信封（如 `HTTP_URL_BLOCKED`、`HTTP_TIMEOUT`）或网络失败才以带 `code` 的 `Error` 拒绝。`AbortSignal` 会在请求发起前与响应返回后检查，取消后以 `AbortError`/`ABORT_ERR` 拒绝，并以 `signal.reason` 作为原因；由于 `hostCall` 是同步 RPC，无法中途取消已发出的请求。`timers/promises` 基于虚拟定时器，`signal` 触发时会清除定时器并以 `AbortError` 拒绝，`AbortSignal.timeout(ms)` 同样由虚拟定时器驱动。响应体是整体文本，不支持流式 `ReadableStream`，也不伪造安全随机数或 `crypto`。
- **包解析补全**：`package.json` 的 `exports` 支持字符串、条件对象（`import`/`require`/`node`/`default`，按 exports 声明顺序匹配条件）、子路径映射与 `./*` 通配模式；CommonJS `require` 使用 `require` 条件，ESM 静态/动态 `import` 使用 `import` 条件；未导出的子路径抛出 `ERR_PACKAGE_PATH_NOT_EXPORTED`，逃逸包根或引用 `node_modules` 的目标抛出 `ERR_INVALID_PACKAGE_TARGET`。同时支持 `package.json` 的 `imports`（`#` 开头，含通配模式）与包名自引用。exports/imports 目标仍在虚拟模块表内解析，不接触真实文件系统，也不从网络下载包。
- **ESM 动态导入与 `import.meta`**：`import.meta.url` 返回虚拟地址 `eta://plugin/<模块路径>`；动态 `import(spec)` 转换为返回 Promise 的同步加载，可被异步泵等待，并遵循当前 ESM 的 `import` 条件；仍不支持 `import.meta.resolve` 等扩展属性、顶层 `await` 与 live binding。`export` 声明可出现在前一语句以 `;` 或顶层 `}` 结束之后，不再要求必须另起一行。
- **纯 JS `crypto` 子集**：`require("node:crypto")` 提供 `createHash`（`md5`/`sha1`/`sha256`/`sha384`/`sha512`，支持 `sha-256` 等别名）、`createHmac`、`hash`、`timingSafeEqual`、`getHashes` 与同步 `pbkdf2Sync`（迭代次数上限 100 万，防止沙箱长时间阻塞）；`update` 接受字符串/Buffer/Uint8Array/ArrayBuffer，`digest` 支持 `hex`/`base64`/`latin1` 或返回 Buffer，并支持 `copy()`。不伪造安全随机数：`randomBytes`/`randomFillSync`/`randomUUID`/`webcrypto.getRandomValues` 明确抛出 `ERR_CRYPTO_RANDOM_UNAVAILABLE`；对称加密、公钥签名/验签与密钥生成抛出 `ERR_CRYPTO_UNSUPPORTED`，需要时经获授权宿主能力完成。哈希算法为纯 JS 实现，适合配置校验、缓存键、签名摘要等中小输入；大文件摘要不适合在 30 秒执行预算内完成。
- **明确失败而不是假装成功**：`require("fs")`、`require("http")`、`require("child_process")`、`require("crypto")` 等会抛出 `ERR_NODE_BUILTIN_UNSUPPORTED`；找不到相对/裸模块抛出 `MODULE_NOT_FOUND` 并提示检查 `v8ModuleRoots` 或 `node_modules`；JSON 模块非法会在加载期报 `ETAP_V8_MODULE_JSON_INVALID`；ESM 语法不支持、动态 `import()`、`import.meta` 或转换/编译失败会抛出 `ERR_ESM_TRANSFORM_FAILED`（报错含模块路径）；异步拒绝报 `ASYNC_REJECTED`，未结算报 `ASYNC_UNSETTLED`，超时报 `ASYNC_TIMEOUT`。这些错误会作为插件执行错误返回给调用方/回退链路。
- **安全边界不变**：模块表只承载包内纯文本源码，定时器只是 V8 内部虚拟队列，不授予文件、网络、设备或进程权限；需要外部能力仍须声明能力并经 `hostCall` 走宿主授权。脚本仍受 128 MB 堆、30 秒执行、2 MB 结果、32 次宿主调用限制，单次执行随模块表注入最多额外传输 2 MiB 包内模块，异步泵单次执行最多 200,000 步且 25 秒预算。
- **尚未覆盖**：真实异步 I/O（`fs`/`net`/`http`/`child_process` 等）、`zlib`/`vm`/`worker_threads`/原生 `.node` 扩展、流式响应 `ReadableStream`、请求中途取消、顶层 `await`、ESM 实时绑定、`import.meta.resolve`、安全随机数、对称加密、公钥签名与密钥生成不在 V8 兼容范围；需要让出后等待外部系统回调或依赖文件系统、原生绑定的场景不适用（宿主 `hostCall` 本身是同步 RPC）。这类依赖仍通过获授权宿主 RPC 或默认关闭的 Node 侧车兼容层兜底。示例见 `samples/plugins/eta-node-modules-demo/`、`samples/plugins/eta-node-esm-demo/`、`samples/plugins/eta-node-async-demo/`、`samples/plugins/eta-node-fetch-demo/`、`samples/plugins/eta-node-crypto-demo/` 与 `samples/plugins/eta-node-exports-demo/`。

## 安全与发布清单

- 只声明当前插件实际使用的 capability；解释为什么需要每项权限。需要调用可选 Node 侧车时声明并获授 `sidecar`，通过宿主 RPC `sidecar.health` / `sidecar.call` 访问，默认仅 `node.info`、`sidecar.echo`、`plugins.list`、`plugins.invoke`、`plugins.invokeTool` 可用，`js.eval` 还需用户在“设置 → 扩展 → 辅内核”中显式开启。
- 需要把自己的 Node 模块交给侧车运行时，声明并获授 `sidecar_plugin`，在清单中提供 `sidecarPlugins: [{ id, entry, provides?, requires?, timeoutMs?, compat?, config?, installDependencies?, allowInstallScripts? }]`（`compat` 为 `eta` 或 `cordis`，`timeoutMs` 100..300000，`config` 为最多 8 KiB 的 JSON 对象，会原样传给插件 `setup(ctx, config)` / `apply(ctx, config)`），入口可放 `sidecar/<name>.mjs|js|cjs`（单文件），或多文件包放 `sidecar/<目录>/lib/index.js`（可同时打包 `package.json`、`node_modules/`、`.json` 与 `.node`/`.wasm`；文本单文件 2 MiB、二进制单文件 8 MiB、单包 24 MiB、整包侧车 32 MiB，最多 1024 个文件）：`eta` 默认导出 `setup(ctx)`（也支持 CJS `module.exports = { setup }`），`cordis` 导出 `apply(ctx, config)`（支持 ESM 或 CJS `module.exports = { apply }`）并可使用 `ctx.inject`（必需/可选依赖）、动态 `ctx.provide` / `set` / `service` / `get`、`ctx.reflect`、`ctx.plugin` 子插件、`ctx.tools`（`register`/`guard`/`schemas`/`execute` 等，兼容 DSH 新版 schema DSL 与 `defineTool`）、`ctx.systemPrompt`（`section`/`variable`/`assemble`）、`ctx.skills`（含 `registerProvider`/`snapshot`）、`ctx.sessions`/`ctx.agents`/`ctx.subagents`/`ctx.attachments`（含持久化图片 `saveImage/readImage`）、`ctx.connectors`（贡献 MCP 连接器目录）、`ctx.effect`、`ctx.setTimeout` / `ctx.setInterval`、`ctx.on('ready'|'dispose')`、跨插件事件 `ctx.on(event, handler, {prepend})` / `once` / `emit` / `parallel` / `bail` / `serial` / `waterfall`、持久化键值存储 `ctx.storage` 与 `ctx.config`；侧车 RPC `node.logs` 可读取最近 300 条插件日志；开启 `installDependencies` 时侧车会在 `package.json` 依赖缺失时执行 `npm install --omit=dev`（`allowInstallScripts` 同时开启时才运行安装脚本；需 rootfs 有 npm 与网络）；该能力会在 Node 进程中执行代码，不等同于 V8 隔离沙箱，只授予可信插件。启用后在“设置 → 扩展 → 辅内核”点“重新检测”以部署并启动模块；内置模式下还可在“侧车插件”面板对单个插件编辑 JSON 配置覆盖，保存后会重建侧车并把覆盖值作为 `config` 传入插件。
- 需要把侧车模块里的工具交给 Agent 调用时，在同一清单声明 `sidecarTools: [{ name, plugin, tool, schema, risk? }]`，并同时具备并获授 `agent_tools`、`sidecar_plugin`；`plugin` 必须是本包 `sidecarPlugins` 声明的 id，`name` 必须匹配 `^[a-z][a-z0-9_]{0,39}$`，`schema` 与普通 ETAP 工具相同（`function.name` 等于 `name`、`parameters.type` 为 `object`）。工具执行经宿主专用通道 `sidecar.invokePluginTool`，不会因此放开通用 `services` 或 `sidecar` 能力。`tools` 与 `sidecarTools` 合计最多 16 个，其中 `sidecarTools` 最多 8 个。 未在 `sidecarTools` 中声明的侧车运行时工具也会自动桥接（最多 64 条，单工具参数 JSON ≤ 32 KiB，名称匹配 `^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$`）；动态工具默认 `HIGH_RISK`，模型侧名称由插件与方法名生成，超过上限或名称冲突时跳过。
- 工具 schema 使用 `additionalProperties: false`，输入只做必要处理；拒绝默认执行写入/网络/设备操作。
- 所有外部输入都视为不可信；不得将凭据写入 manifest、脚本、Skill 正文、日志或发布仓库。
- 不提交真实 API key、访问令牌、私钥、设备地址、个人数据或本机路径。
- 本地 SHA-256 pin 用于安装后的内容完整性，不是发布者签名。发布者认证/信任状态须按市场实际流程另行验证。
- 在 Eta 中导入、审阅能力请求、明确授权、启用后逐项验证；撤权、停用和卸载也要验证。
- 发布 `.etap`、可读源码、清单与版本说明；对第三方代码/资源保留许可证与署名。

## 常见问题

- **ETAP 里能直接写 Kotlin/Java 或 DEX 吗？** 不能。外部脚本包统一使用 `runtime: "V8"`，旧 `JS`/`QUICKJS` 声明会被直接拒绝；DEX 通道已移除，需要原生能力请走宿主内置扩展点或受控桥接。
- **为何 `validate` 通过，Eta 仍拒绝？** 校验工具只覆盖高频合同子集；loader 对 payload schema、字段白名单、ID、URL、容量及能力组合还有更细检查。以 Eta 错误码和 loader 实现为准。
- **插件导入后为什么没出现工具？** 检查是否已明确授予 `agent_tools`、手动启用插件，并确认脚本/manifest 中名称完全一致。
- **我想新增 SDK API 或原生界面？** 这是宿主产品能力/架构提案，不是当前 ETAP 插件的可用能力；先确认外部合同与安全边界，再扩展 loader 和宿主运行时。

## 兼容 DSH 风格插件包

Eta 的插件页支持直接选择 `.etap`、`.zip` 或 `.tgz` 包。若压缩包中没有 `manifest.json`，但 `package.json` 带有 `dsh` 字段（或带 `cordis.patch.yml`），安装时会进入 DSH 兼容转换：

- 提取 `skills/*/SKILL.md`，保留 frontmatter 中的名称与简介，写入 ETAP 的 `skills` 载荷。
- 提取 `prompts/*.md`、`prompt/*.md`、`context/*.md`，写入 `promptSegments`。
- 如果入口是 ESM 或 CJS Cordis 模块（解析 `package.json` 的 `main`/`module`/`exports` 及 `lib/index.js`、`index.js`、`dist/index.*` 等候选，单文件 ≤ 2 MiB），转换器会把入口、`package.json`、同包运行模块与完整 `node_modules/` 运行树（文本 `.js/.mjs/.cjs/.json` 单文件 2 MiB；`.node`/`.wasm` 原生二进制单文件 8 MiB；最多 1024 个文件、总大小 24 MiB；跳过技能、提示词、测试目录与 lock 文件）打包为 `compat:"cordis"` 的 `sidecarPlugins` 多文件模块并声明 `sidecar_plugin`；保留原始 `package.json` 供 Node 按 `exports`/`type`/`dependencies` 解析；包内 `.node`/`.wasm` 会按字节原样打包并部署（`.node` 需匹配 rootfs 内 Node 的架构/ABI/libc）；`package.json` 有依赖时开启 `installDependencies` 与 `allowInstallScripts`，缺失依赖会由侧车执行 npm 安装，未自带且需现场编译的原生模块仍依赖 rootfs 编译工具链；侧车影子目录会注入缺失的 `@deepseek-ai/dsh-tools`、`@deepseek-ai/cordis`、`cordis`、`@cordisjs/core`、`schemastery` 与 `@deepseek-ai/schemastery` 兼容包（真实依赖优先）；`schemastery` shim 支持 `Config` `~standard.validate` 默认值/校验，`defineTool` 与扁平参数会自动归一化。侧车内置 `tools/systemPrompt/sessions/agents/subagents/skills/attachments` 宿主适配服务，Cordis 模块可默认导出类或函数，`cordis.patch.yml` 中匹配本包的 `config` 会作为默认配置注入（`!!js` 表达式不执行）。真实样本与回归见 `integrations/dsh-corpus/`、`sidecar/node/dsh-corpus.test.mjs` 与 `DshCorpusCompatTest`。同时静态识别 `tools.register` / `defineTool` / `registerTool` 的对象字面量声明，自动生成 `sidecarTools`（最多 8 个）并补充 `agent_tools` 能力；工具风险等级读取显式 `risk` 或 `annotations.readOnlyHint`，无法确认时默认 `HIGH_RISK`。扁平参数对象会转成标准 JSON Schema，`required: true` 会转成 `required` 数组，工具名按 Agent 工具规范清洗。还会静态识别 `systemPrompt.section({ name, order, text })` 字面量并转为 `promptSegments`（最多 16 条、单条 4000 字，优先级 `100 + order`）。DSH 转换器会静态提取模块顶层 `inject` 的必需服务（过滤全部内置服务）写入 `sidecarPlugins[].requires`，侧车插件图按此排序；运行时 `ctx.inject` 缺失的必需服务会延迟等待，待服务提供后自动执行回调；内置宿主在脚本与 token 未变时对变化插件调用 `plugins.reload` 增量重载（并级联依赖方），不再整进程重启。动态调用 `ctx.systemPrompt.section` 的运行时提示段会随 `plugins.list` 缓存，在所属 ETAP 包仍启用并获授 `sidecar_plugin` 时由主内核以外部引用数据注入系统提示（最多 16 条、单条 4000 字）。运行时通过 `ctx.tools.register` 动态注册的工具（含以变量引用的声明）会在侧车 `plugins.list` 后自动桥接为 Agent 动态工具，无需预先写 `sidecarTools`：要求所属外部包已启用、非安全模式并获授 `agent_tools` 与 `sidecar_plugin`，默认按高风险处理且不跳过审批；若清单中已有静态 `sidecarTools` 指向同一插件工具，则优先使用静态声明（可自定义名称、描述与风险），不会重复生成。需要 Node 原生扩展、完整 Cordis 宿主专有 API 或复杂动态依赖时，仍可能需要在侧车 rootfs 中补装依赖或适配宿主服务。
- 转换后的包 id 使用 `dsh.<package-name>` 前缀，默认禁用，安装后仍需在插件页审阅并手动启用。

如果要把 Eta 手机能力反向提供给 DSH 宿主，可使用 `integrations/dsh-eta-bridge/` 生成的 `dsh-eta-bridge-1.0.0.tgz`。它通过 Eta 内置 MCP 服务（设置 → MCP 服务，默认端口 8790，需开启局域网访问与对应工具分级）调用 `eta_mcp_list`、`eta_generate_media` 和 `eta_mcp_call`。多模态生成对应 Eta 的「多模态生成」工具分级；未开启时返回 `TOOL_NOT_AVAILABLE`，不会绕过主机授权。
