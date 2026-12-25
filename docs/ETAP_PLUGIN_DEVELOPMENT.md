# Eta 外部插件开发指南（ETAP）

这份指南带你从空目录制作第一个可导入的 Eta 插件。通常只需要编辑 `manifest.json` 和一个 JavaScript 文件；不需要 Android Studio、Kotlin 或服务端。

## 先选对插件类型

本文讲的是 **外部 ETAP 插件**：以 `.etap` ZIP 文件安装。默认形态由 Eta 的 JS 沙箱与宿主扩展点运行；另有一条受限的 **可信 DEX 插件** 实验通道，只允许 `agent_tools` 能力与单个 `dex/*.dex` 载荷，详见下文「可信 DEX 插件」。它不是随 Eta 编译的 Kotlin 内置插件，也不开放 Compose/View 注入、任意 Android API、任意进程或 Web runtime。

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
- 普通脚本包 `runtime` 必须为 `JS`；`defaultEnabled`、`essential` 必须为 `false`；`maxCrashes` 必须为 `1`；不要添加 `entry`。可信 DEX 包使用 `runtime: "DEX"` 与 `entry: "dex/<name>.dex"`，规则见下节。
- `capabilities` 是插件申请的能力，不是自动授予。工具的 `requiredCapabilities` 也必须包含在清单能力里。
- 工具 schema 的 function 名称必须与工具 `name` 相同；必须声明唯一执行器：`script`、受限 `browserAction` 或受限 `fileOperation`。

### `tools/*.js`

脚本作为隔离执行器运行，输入通过 `args` 提供，返回值交给宿主。模板只做纯输入/输出处理，不接触 Android API、文件、网络或用户数据。不要假设 Node.js、DOM、Compose 或任意 npm 包存在。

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
| MCP server | `mcp` + `network` | `mcpServers` | 远端 HTTP 定义；不是在插件中启动任意本地服务 |
| 静态上下文 | `context` | `context` | 包作者提供的固定文本，不会自动获得会话/历史数据 |
| Prompt | `prompt` / `prompt_override` | `promptSegments` / `promptPresets` | 分别为片段与预设；谨慎避免覆盖用户意图 |
| Hooks/observer/workflow | 对应 `agent_hooks`、`agent_observer`、`agent_workflow` | 对应 payload | 事件与脚本须遵循 loader 白名单及运行时合同 |
| 调度/后台事件 | `scheduler`、`event` + `background_events` | `scheduler` | 事件类型与订阅受限，任务必须匹配已声明订阅 |
| Provider adapter | `model` + `network` | `providerAdapters` | base URL 与脚本由宿主 broker/策略控制 |
| 执行环境/backend | 对应 `execution_environment`、`execution_backend` 等 | 对应 payload | 部分能力受宿主功能、profile 和用户授权限制；backend 不接受 command=true |
| TTS | `tts` | `tts` | 外部注册路径；需目标版本与设备验证 |
| Secret 设置 | `secrets` | `settings.fields` 中 `type=secret` | secret 默认值必须为空，由宿主存储与授权处理 |
| 侧车插件模块 | `sidecar_plugin` | `sidecarPlugins` | 包内 `sidecar/*.mjs` 单文件或 `sidecar/<目录>/...` 多文件 ESM 包，在 Node 侧车进程中运行（支持 `setup(ctx)` 或 `compat:"cordis"` 的 `apply(ctx)`）；需用户明确授予，未授予/未启用不会部署到 rootfs |
| 侧车工具桥接 | `agent_tools` + `sidecar_plugin` | `sidecarTools` | 把本包侧车模块注册的工具映射为 Agent 工具，加载器生成 QuickJS `hostCall("sidecar.invokePluginTool")` 代理；`plugin` 必须指向本包 `sidecarPlugins` |
| 可信 DEX 插件 | `agent_tools` | `tools` + `dex/className` + `dex/*.dex` | 仅信任来源；宿主进程内 `DexClassLoader` 加载，只支持模型工具，无沙箱/能力强制隔离 |
| 多模态生成结果桥 | `agent_tools` + `multimodal_generation` + `network` | 工具返回 `media_request` | 支持 image/video/audio 的 HTTPS 下载、落盘与聊天原生卡片展示；旧 `image_generation` + `image_request` 继续兼容 |
| 多模态服务商 | `multimodal_generation` + `network` | `multimodalProviders` + `providers/*.js` | 注册 image/video/audio 生成服务商，设置页可与内置服务商并列选择；内置服务商也通过同一扩展点贡献 |

完整字段合同、容量上限及校验顺序以 `app/src/main/kotlin/io/github/mangi/eta/plugin/EtapPackageLoader.kt`、`PluginManifest.kt`、`EtapPluginSettings.kt` 为准。样例在 `samples/plugins/`。不要把单元测试断言或静态 payload 解析当成真机端到端支持证明。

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
- broker 仅对同时声明并获授 `multimodal_generation` 与 `network` 的已激活 JS 插件开放；未授予、插件已停用或激活代际失效都会返回宿主 RPC 错误。获授 `secrets` 时脚本可通过 `args.settings` 使用密钥并自行放入 `Authorization` 请求头，但密钥只会发送给脚本指定的、通过上述校验的公网 HTTPS 地址。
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

## 可信 DEX 插件（实验）

DEX 插件用于把已经信任的原生 Kotlin/Java 逻辑接成 Eta 工具，但它的隔离模型与 QuickJS 不同：**DEX 代码在 Eta 进程内运行，共享 Eta 的 Android 权限，宿主无法对其强制隔离能力**。因此当前只开放 `agent_tools` 单一能力、只有工具处理器一个入口，并且只应安装你信任来源的 `.etap` 包。

包结构：

```text
manifest.json
dex/plugin.dex
```

`manifest.json` 关键字段：

- `manifest.runtime` 为 `DEX`，`manifest.entry` 必须指向包内的 `dex/<name>.dex`，例如 `dex/plugin.dex`。
- `manifest.capabilities` 只能是 `["agent_tools"]`；`defaultEnabled=false`、`essential=false`、`maxCrashes=1`。
- 根对象 `dex.className` 指向实现 `io.github.mangi.eta.plugin.dex.EtaDexPlugin` 的类，类名需为完整包名。
- `tools` 声明名称、schema 与可选 `risk`（默认 `HIGH_RISK`），不能使用 `script`、`browserAction`、`fileOperation`、`requiredCapabilities` 或 `sidecarTools`；每个工具调用统一进入 `EtaDexPlugin.invoke(toolName, argumentsJson)`，最多 16 个工具。
- 包内只允许 `manifest.json`、一个 `dex/*.dex`（≤ 3 MiB）与 `tools`/`dex` 声明，不接受设置、Skills、Hooks、UI 等其他载荷。

原生插件实现 `EtaDexPlugin`：

```kotlin
class DexSamplePlugin : EtaDexPlugin {
    private lateinit var context: EtaDexPluginContext

    override fun onLoad(context: EtaDexPluginContext) {
        this.context = context
    }

    override fun invoke(toolName: String, argumentsJson: String): String {
        return "{\"ok\":true,\"tool\":\"$toolName\"}"
    }

    override fun onUnload() {}
}
```

宿主启用时会把 dex 写入 `files/dex-plugins/<ownerId>/plugin.dex`，设为只读后用 `DexClassLoader` 加载，并通过每个插件独立的类加载器调用；不会把 `Activity`、`View` 或 `Context` 传给插件。加载失败、构造失败或 `onLoad` 抛错会走现有崩溃保护；停用/重载会调用 `onUnload`。这条通道仍是实验能力，能力声明用于审阅提示，不能替代用户对来源的信任判断。

## 安全与发布清单

- 只声明当前插件实际使用的 capability；解释为什么需要每项权限。需要调用可选 Node 侧车时声明并获授 `sidecar`，通过宿主 RPC `sidecar.health` / `sidecar.call` 访问，默认仅 `node.info`、`sidecar.echo`、`plugins.list`、`plugins.invoke`、`plugins.invokeTool` 可用，`js.eval` 还需用户在“设置 → 扩展 → 辅内核”中显式开启。
- 需要把自己的 Node 模块交给侧车运行时，声明并获授 `sidecar_plugin`，在清单中提供 `sidecarPlugins: [{ id, entry, provides?, requires?, timeoutMs?, compat?, config? }]`（`compat` 为 `eta` 或 `cordis`，`timeoutMs` 100..15000，`config` 为最多 8 KiB 的 JSON 对象，会原样传给插件 `setup(ctx, config)` / `apply(ctx, config)`），入口可放 `sidecar/<name>.mjs`（单文件），或多文件包放 `sidecar/<目录>/lib/index.js` 并通过相对路径导入同包模块（`.js` 需在包内提供 `package.json` 声明 `type: module`；单包最多 24 个文件、单文件 256 KiB、总大小 1 MiB）：`eta` 默认导出 `setup(ctx)`，`cordis` 导出 `apply(ctx, config)` 并可使用 `ctx.inject`（必需/可选依赖）、`ctx.provide` / `ctx.service` / `ctx.get`（自定义服务须在 `provides`/`requires` 声明）、`ctx.tools.register`、`ctx.systemPrompt.section`、`ctx.effect`、`ctx.on('ready'|'dispose')`、跨插件事件 `ctx.on(event, handler)` / `ctx.emit(event, ...args)`、持久化键值存储 `ctx.storage` 与 `ctx.config`；该能力会在 Node 进程中执行代码，不等同于 QuickJS 沙箱，只授予可信插件。启用后在“设置 → 扩展 → 辅内核”点“重新检测”以部署并启动模块；内置模式下还可在“侧车插件”面板对单个插件编辑 JSON 配置覆盖，保存后会重建侧车并把覆盖值作为 `config` 传入插件。
- 需要把侧车模块里的工具交给 Agent 调用时，在同一清单声明 `sidecarTools: [{ name, plugin, tool, schema, risk? }]`，并同时具备并获授 `agent_tools`、`sidecar_plugin`；`plugin` 必须是本包 `sidecarPlugins` 声明的 id，`name` 必须匹配 `^[a-z][a-z0-9_]{0,39}$`，`schema` 与普通 ETAP 工具相同（`function.name` 等于 `name`、`parameters.type` 为 `object`）。工具执行经宿主专用通道 `sidecar.invokePluginTool`，不会因此放开通用 `services` 或 `sidecar` 能力。`tools` 与 `sidecarTools` 合计最多 16 个，其中 `sidecarTools` 最多 8 个。 未在 `sidecarTools` 中声明的侧车运行时工具也会自动桥接（最多 64 条，单工具参数 JSON ≤ 32 KiB，名称匹配 `^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$`）；动态工具默认 `HIGH_RISK`，模型侧名称由插件与方法名生成，超过上限或名称冲突时跳过。
- 工具 schema 使用 `additionalProperties: false`，输入只做必要处理；拒绝默认执行写入/网络/设备操作。
- 所有外部输入都视为不可信；不得将凭据写入 manifest、脚本、Skill 正文、日志或发布仓库。
- 不提交真实 API key、访问令牌、私钥、设备地址、个人数据或本机路径。
- 本地 SHA-256 pin 用于安装后的内容完整性，不是发布者签名。发布者认证/信任状态须按市场实际流程另行验证。
- 在 Eta 中导入、审阅能力请求、明确授权、启用后逐项验证；撤权、停用和卸载也要验证。
- 发布 `.etap`、可读源码、清单与版本说明；对第三方代码/资源保留许可证与署名。

## 常见问题

- **ETAP 里能直接写 Kotlin/Java 吗？** 普通脚本包不能，必须 `runtime: "JS"`；需要可信原生逻辑时可使用上述实验性 `runtime: "DEX"` 包，但必须自担来源信任与进程内风险。
- **为何 `validate` 通过，Eta 仍拒绝？** 校验工具只覆盖高频合同子集；loader 对 payload schema、字段白名单、ID、URL、容量及能力组合还有更细检查。以 Eta 错误码和 loader 实现为准。
- **插件导入后为什么没出现工具？** 检查是否已明确授予 `agent_tools`、手动启用插件，并确认脚本/manifest 中名称完全一致。
- **DEX 插件能调用网络/文件/设备能力吗？** 原生代码在主机进程内运行，技术上可以访问 Eta 已有 Android 权限；当前 manifest 能力面只接受 `agent_tools`，不提供细粒度强制执行，因此这条通道只面向可信插件，不要用来运行来路不明的包。
- **我想新增 SDK API 或原生界面？** 这是宿主产品能力/架构提案，不是当前 ETAP 插件的可用能力；先确认外部合同与安全边界，再扩展 loader 和宿主运行时。

## 兼容 DSH 风格插件包

Eta 的插件页支持直接选择 `.etap`、`.zip` 或 `.tgz` 包。若压缩包中没有 `manifest.json`，但 `package.json` 带有 `dsh` 字段（或带 `cordis.patch.yml`），安装时会进入 DSH 兼容转换：

- 提取 `skills/*/SKILL.md`，保留 frontmatter 中的名称与简介，写入 ETAP 的 `skills` 载荷。
- 提取 `prompts/*.md`、`prompt/*.md`、`context/*.md`，写入 `promptSegments`。
- 如果入口是 ESM Cordis 模块（`package.json` 的 `main` 或 `lib/index.js` / `index.js` 等，≤ 256 KB），转换器会把入口及同包 `.js/.mjs` 相对模块（最多 24 个文件、总大小 1 MiB，跳过 `node_modules/`、技能与提示词目录）打包为 `compat:"cordis"` 的 `sidecarPlugins` 多文件模块并声明 `sidecar_plugin`；同时静态识别 `tools.register` / `defineTool` / `registerTool` 的对象字面量声明，自动生成 `sidecarTools`（最多 8 个）并补充 `agent_tools` 能力；工具风险等级读取显式 `risk` 或 `annotations.readOnlyHint`，无法确认时默认 `HIGH_RISK`。扁平参数对象会转成标准 JSON Schema，`required: true` 会转成 `required` 数组，工具名按 Agent 工具规范清洗。还会静态识别 `systemPrompt.section({ name, order, text })` 字面量并转为 `promptSegments`（最多 16 条、单条 4000 字，优先级 `100 + order`）。动态调用 `ctx.systemPrompt.section` 的运行时提示段会随 `plugins.list` 缓存，在所属 ETAP 包仍启用并获授 `sidecar_plugin` 时由主内核以外部引用数据注入系统提示（最多 16 条、单条 4000 字）。npm 依赖树不会自动解析；运行时通过 `ctx.tools.register` 动态注册的工具（含以变量引用的声明）会在侧车 `plugins.list` 后自动桥接为 Agent 动态工具，无需预先写 `sidecarTools`：要求所属外部包已启用、非安全模式并获授 `agent_tools` 与 `sidecar_plugin`，默认按高风险处理且不跳过审批；若清单中已有静态 `sidecarTools` 指向同一插件工具，则优先使用静态声明（可自定义名称、描述与风险），不会重复生成。
- 转换后的包 id 使用 `dsh.<package-name>` 前缀，默认禁用，安装后仍需在插件页审阅并手动启用。

如果要把 Eta 手机能力反向提供给 DSH 宿主，可使用 `integrations/dsh-eta-bridge/` 生成的 `dsh-eta-bridge-1.0.0.tgz`。它通过 Eta 内置 MCP 服务（设置 → MCP 服务，默认端口 8790，需开启局域网访问与对应工具分级）调用 `eta_mcp_list`、`eta_generate_media` 和 `eta_mcp_call`。多模态生成对应 Eta 的「多模态生成」工具分级；未开启时返回 `TOOL_NOT_AVAILABLE`，不会绕过主机授权。
