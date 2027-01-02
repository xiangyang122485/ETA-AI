# ETA AI

**简体中文** | [English](README_EN.md)

> **本仓库是 [Mangi-11/Eta](https://github.com/Mangi-11/Eta) 的第三方 Fork（非官方衍生版），不是 Eta 官方仓库，也不代表原作者发布。** 原项目版权归原作者与贡献者所有，本仓库的修改同样按 GPL-3.0 许可发布。
>
> 本 Fork 当前 `versionName` 为 `4.0.0.r1`，与官方版共用 `applicationId = io.github.mangi.eta`（Debug 为 `.dev`）；如果要和官方版同时安装，请注意签名与包名冲突，安装前先备份数据。本仓库目前只提供源码，不提供 APK 下载；下文出现的“下载 APK / Releases”等链接均指向上游原版。

![minSdk 31](https://img.shields.io/badge/minSdk-31-3DDC84?logo=android&logoColor=white)
![Deep integrations for ColorOS and HyperOS](https://img.shields.io/badge/ROM%20Integrations-ColorOS%20%26%20HyperOS-1677FF)
[![Fork of Mangi-11/Eta](https://img.shields.io/badge/Fork%20of-Mangi--11%2FEta-1677FF)](https://github.com/Mangi-11/Eta)
[![GPL-3.0 License](https://img.shields.io/github/license/xiangyang122485/ETA-AI?color=1677FF)](LICENSE)

## 这个 Fork 有什么不同

本仓库在 Eta 原有系统级 Agent 能力之上，主要新增并强化了 **ETAP 开放插件架构**，并做了面向公开仓库的源码清理：

- **ETAP 外部插件系统**：插件以 `.etap` ZIP 包分发，通过 `manifest.json` 声明能力；默认不启用，必须由用户在 Eta 中显式授权并手动启用。支持崩溃阈值 `maxCrashes = 1` 自动停用、本地安装内容 SHA-256 校验、更新预检与回滚历史。
- **多种插件安装来源**：支持本地导入 `.etap` 包、HTTPS 直达 `.etap` 文件链接、GitHub 仓库（读取 latest Release 中唯一的 `.etap` 资产）、npm 包（`npm:包名` 或 `npm:包名@精确版本`，校验 registry 提供的 SHA-512 integrity），以及内置插件市场目录。
- **隔离 JS 插件运行时**：外部 ETAP 插件运行在独立隔离进程的 V8 沙箱中（标准 ETAP 运行时统一为 V8；DEX 通道已移除；Node/Cordis 侧车默认关闭，仅用于兼容 Node/DSH 生态）（不是 Kotlin 内置插件，也不能直接调用任意 Android API）；宿主提供 Agent 工具、Skills、UI 页面/功能/主题/启动动画、MCP、静态上下文、Prompt 与覆盖预设、Hooks/Observer/Workflow、定时与后台事件、Provider Adapter、执行环境/后端、TTS、Secret 设置等扩展点。
- **内置连接器目录（MCP Connectors）**：内置 193 条连接器目录（含自定义入口），分为办公文档、邮箱、开发工具、数据与云、协作任务、设计、商业支付、云盘、机器人/IM、本地工具等分类；支持 OAuth 浏览器登录（含动态注册与 PKCE 回环）、令牌/自定义 Header、Bearer、URL Key、公开端点、本机 stdio 命令、云盘账号登录、手动配置以及自定义 HTTP/命令。邮箱支持浏览器登录、密码、应用专用密码与授权码，并支持网页登录取 Cookie、内置云盘/机器人/云搜索等适配器。覆盖 Notion、Linear、Figma、Slack、GitHub、GitLab、Supabase、Vercel、腾讯文档、飞书、企业微信、钉钉、金数据、高德/百度地图、Gitee、支付宝等国内外服务。
- **ADB 无线执行身份（无需 Root）**：在「系统增强」中开启「ADB 无线执行身份」后，Eta 会查找本机 `adbd` 端口并完成无线调试配对（输入开发者选项里的 6 位配对码），以 adb shell 身份执行命令，获得写入系统设置、读取系统日志与系统统计等能力；支持自动重连、连接状态显示，并可作为后台虚拟屏等需要 root/adb 身份功能的执行身份。关闭开关时不生成密钥、不发起连接。
- **`image_generation` 能力与示例插件**：新增 `image_generation` 能力，插件工具可据此声明并调用联网生图能力；仓库附带 `samples/plugins/eta-pollinations-image`（Pollinations 生图示例）与 `samples/plugins/eta-text-checklist`。
- **插件开发工具链**：`tools/etap-devkit/etap.py` 提供 `init / validate / pack` 三个命令；开发说明、能力清单与安全发布要求见 [docs/ETAP_PLUGIN_DEVELOPMENT.md](docs/ETAP_PLUGIN_DEVELOPMENT.md)。
- **全局 Token 用量账本与看板**：每次助手回复与上下文压缩都会记录输入/输出/推理/缓存 Token、首字与解码耗时；设置 → 模型服务 → 用量统计可查看今日/累计、近 7 天柱状图、按模型聚合与最近记录，数据库从 43 自动迁移到 44。
- **任务清单胶囊细化**：聊天顶部的计划胶囊会显示当前步骤、完成进度，并区分执行中、已完成与暂停状态，完成后保留归档摘要。
- **聊天图片与多模态结果展示**：用户多图消息支持双图并排、三图大小拼贴与四图 2×2 拼贴（超出数量以 `+N` 角标提示，点击进入可缩放全屏查看器，保存与分享同时兼容 data URL、本地文件、远程图片与系统 content URI）；聊天流中的 AI 生成图片、视频与音频使用专用卡片展示，支持预览、播放、保存与分享；视频播放器内置播放/暂停、进度拖动、时间与静音控制、1x/1.5x/2x 倍速切换，并支持全屏播放；音频卡片支持播放/暂停、点击或拖动进度条定位，并显示已播放/总时长，生成中会展示耗时、音色/语速/模型参数与提示词；Markdown 图片、图集与视频块独立解析渲染。多模态生成设置页用统一的图片、视频、音频分段标签切换配置，保持页面简洁克制。
- **Doctor 崩溃自救**：在设置 → 开发者选项中可查看最近一次应用崩溃与插件崩溃、读取并分享诊断日志、清空日志，以及一键开启插件安全模式（立即停用全部插件且重启后不再加载）。
- **发布清理**：统一应用包名为 `io.github.mangi.eta`（Debug 为 `.dev`），移除内部应用标识、私有路径、真实设备型号等与开源无关的内容，并补齐随包第三方组件许可声明。

## 继承自上游 Eta 的核心能力

除上述 Fork 改动外，本仓库保留上游 Eta 的主要能力：

- **系统级助手与个人上下文**：通知、短信验证码、通话、日历、相册文字/画面搜图、录音摘要、剪贴板、健康数据、聊天图片，以及 ColorOS 小布记忆 / DMP 聚合搜索数据检索。
- **系统与一方应用原生操作**：日历日程、闹钟计时器、便签、亮度/音量/勿扰/手电筒/Wi-Fi/蓝牙/热点/NFC/应用冻结等系统控制；Root / LSPosed 下支持后台受信任虚拟屏跨应用执行与接管。
- **原生数字助理入口**：设为系统默认数字助理后长按电源键带屏直唤，支持 Android 16+ 实时活动/流体云、电源键路由与 Google 一圈即搜适配。
- **Agent Runtime 与移动工具箱**：并发 Subagent、定时任务、移动端 PTY 终端与 Alpine/Debian Linux（PRoot/chroot）、网页搜索与内置浏览器、AI 生图、长期记忆、Skills、MCP。
- **模型与交互**：BYOK、OpenAI/Anthropic/Gemini/Vertex AI 协议、12 家内置服务商、Codex/Grok 订阅登录、酒馆（SillyTavern）角色卡与情感陪伴、运行中插话/对话分支/LaTeX 渲染，以及基于 Miuix 的原生界面与简/繁/英三语。

---

> 以下为上游 Eta 的详细能力说明，随 Fork 保留以方便阅读。

**大模型时代的 Android 系统级 AI 助手与移动设备 Agent。**

**Eta** 是面向手机与移动设备设计的 AI Agent，结合了 [Codex](https://openai.com/codex/) 这类 Coding Agent 的自主规划与执行能力，以及[豆包手机助手](https://o.doubao.com/)的跨应用 GUI 操作体验。

Eta 对标手机厂商预装的一方系统助手，围绕 Android 系统服务、厂商 ROM 与个人数据做了深度适配，**目标是做出大模型时代真正的 AI 手机体验**：

- **全方位的手机个人上下文**：直连系统与厂商底层数据及**小布记忆**（含一键闪记或收藏的小红书、抖音、B站图文与视频摘要），按需检索通知、短信验证码、通话、相册（文字与画面搜图）、录音摘要、便签、健康、剪贴板、聊天图片，以及账单收支、行程与外卖快递订单等等。
- **系统与一方应用原生操作**：直接调用 Android API 与一方应用原生接口读写日历日程、管理闹钟与计时器、操作便签并控制各类系统开关；跨应用任务可在后台受信任**虚拟屏**静默执行。
- **原生数字助理与系统入口**：将系统默认数字助理切换为 Eta 后，长按电源键即可带屏直唤（早期曾通过 Xposed 接管小布助手与超级小爱，现已演进为原生数字助理），支持 Android 16+ 实时活动（Live Updates / 流体云），并在适配 ROM 上支持电源键路由（唤起 Eta 或 Gemini）与解锁 Google 一圈即搜。
- **完整的 Agent Runtime 与扩展**：独立实现 Agent Runtime 与 Agent Loop，内置并发 Subagent、定时任务、移动端 PTY 终端与 Linux、AI 生图、长期记忆、Skills、MCP 与酒馆角色陪伴。

支持自备 **API Key（BYOK）** 及 **Codex（ChatGPT）/ Grok 订阅登录**，模型由你自由选择。支持 **Android 14+** 设备，不限品牌，基础功能免 Root；Root 与 LSPosed 可进一步解锁后台虚拟屏、深层个人上下文与系统入口增强。

[下载 APK](https://github.com/Mangi-11/Eta/releases) · [使用场景](#你可以直接对-eta-说) · [核心能力](#核心能力) · [权限分层](#权限与设备支持) · [快速开始](#快速开始) · [为什么做 Eta](docs/WHY_ETA.md)

## 你可以直接对 Eta 说

- **电源键看屏问答与当前页代办** — *长按电源键直接针对当前屏幕提问，或让 Eta 原地帮你填表单信息、写外卖好评并提交等。*
- **真机玩机与模块制作** — *“检查我这台手机当前的系统环境和配置，帮我写一个 Magisk 模块，打包好直接刷入。”*
- **手机疑难杂症与排错分析** — *遇到异常耗电、通知不响、权限冲突或 App 闪退等手机疑难杂症，直接让 Eta 查系统状态、抓最近的 logcat 日志或分析安装包，快速定位并处理。*
- **手机上自由 Vibe Coding** — *随时随地在完整 Linux 环境与 Android 自身 Root Shell 里写代码、建项目、拉仓库、跑测试，或在触控 PTY 终端里直接运行 Claude Code、Codex；开发 Android 应用或系统模块时，还能直接查看真机状态、系统底层并反编译系统组件，贴着真实环境开发调试。*
- **打通小布记忆与个人数据** — *“翻一下我小布记忆里一键闪记或收藏的小红书攻略、抖音视频摘要、账单和机票订单，整理成下周出行计划写进日历，再定好出发当天的闹钟。”*
- **后台静默跨应用办事** — *在新装或不常用的 App 里省去翻菜单的麻烦——例如“去机票软件里帮我找到换座位并选个靠窗位置，我在看视频别打扰我，到确认页再交给我”。*
- **定时值守与多路调研** — *“每天早上 8 点整理昨天的通知和今日日程，有重要变化再提醒我；或者同时开几个 Subagent 并行调研资料。”*
- **情感陪伴与角色互动** — *创建专属角色或导入酒馆（SillyTavern）角色卡，在世界书与独立剧情记忆中日常陪伴；结合手机里全方位的个人上下文，角色更懂你的日常，也能直接帮你查日程、定闹钟、操作手机。*

## 界面预览

| 原生电源键全局唤醒 | 后台虚拟屏运行 | 虚拟屏实时预览与接管 |
| :---: | :---: | :---: |
| ![原生电源键全局唤醒](docs/Screenshots/assistant_wake.jpg) | ![后台虚拟屏运行](docs/Screenshots/virtual_display_capsule.jpg) | ![虚拟屏实时预览与接管](docs/Screenshots/virtual_display_preview.jpg) |

| 全方位个人上下文 | 手机端 Vibe Coding | 触控 PTY 终端 |
| :---: | :---: | :---: |
| ![全方位个人上下文](docs/Screenshots/personal_context.jpg) | ![手机端 Vibe Coding](docs/Screenshots/vibe_coding.jpg) | ![触控 PTY 终端](docs/Screenshots/terminal_tui.jpg) |

| 设置 | 接管小布（历史演示） | 角色与情感陪伴 |
| :---: | :---: | :---: |
| ![设置](docs/Screenshots/settings.jpg) | ![接管小布（历史演示）](docs/Screenshots/chat_breeno_analysis.jpg) | ![角色与情感陪伴](docs/Screenshots/characters.jpg) |

## 核心能力

### 系统级助手与个人生态

- **全方位个人上下文**：按需检索通知历史、日历、位置、短信验证码、通话与通讯录、相册（文字 OCR 与画面搜图）、录音、剪贴板、健康汇总与聊天图片；ColorOS 上更直接打通**小布记忆**与 **ColorOS 聚合搜索服务（DMP）**，将平时一键闪记或收藏的小红书 / 抖音 / B站图文与视频摘要、随口记灵感、记忆合集、账单、行程、外卖快递、便签、录音摘要及收藏地点，全部开放给你自选的大模型调用。
- **系统与一方原生操作**：直接调用 Android 与一方应用原生接口读写日历、管理闹钟与计时器、操作便签，并控制亮度、音量、勿扰、手电筒、Wi-Fi、蓝牙、热点、NFC、应用冻结等系统能力。
- **原生数字助理与系统入口**：设为系统默认数字助理即可长按电源键带屏直唤（早期曾通过 Xposed 接管小布与超级小爱，现已演进为原生方案）；支持 Android 16+ 实时活动（Live Updates / 流体云 / 超级岛）、聊天长按语音输入（千问 / 豆包 / MiMo / DeepSeek）与多引擎播报；适配 ROM 支持长按电源键路由（唤起 Eta、Gemini 或系统默认助手，并自动校正默认助理）与解锁 Google 一圈即搜（手势条长按 / 双指识屏）。
- **GUI 与后台虚拟屏**：结合无障碍与原图视觉跨应用操作；支持主屏原地接管，具备 Root 或 LSPosed 时跨应用任务默认在后台受信任虚拟屏静默运行，磁吸灵动浮窗内置实时微缩预览、贴边半隐与随时接管，到达收银台或二维码页时一键移交主屏。

### 自主编排与移动工具箱

- **并发 Subagent**：在隔离上下文中并行派发多个子任务，支持只读沙箱、继承父对话缓存前缀的 `fork` 派生与跨轮次续接，可指定轻量快速模型并行检索与编码执行，并在聊天中实时检视或单独停止。
- **定时任务**：支持单次、周期与 Cron 后台自动运行，支持仅在有变化时提醒或静默归档，对话中即可让 Eta 创建与管理。
- **移动端终端、Linux 与 Vibe Coding**：具备与桌面端 Coding Agent 同样完整的读写文件、代码编辑、搜索与命令执行能力，搭配 Alpine / Debian 完整 Linux 环境（免 Root PRoot / Root chroot），可在手机上自由写代码、做项目；同时提供为移动触控设备独立重新设计实现的 PTY 控制台，可直接运行 Claude Code、Codex 等 TUI，并支持后台常驻任务与文件管理。
- **网页浏览与 AI 生图**：提供网页搜索与可随时接管的内置浏览器；原生接入 Gemini、OpenAI、xAI、豆包、通义千问、硅基流动六大渠道文生图与图生图，聊天内直接出图并归档画廊。

### 模型、扩展与交互体验

- **模型生态**：支持 OpenAI（Chat Completions / Responses）、Anthropic、Gemini（含 Google Cloud Vertex AI）协议；内置 12 家主流服务商，支持自定义服务、`models.dev` 目录导入及 **Codex（ChatGPT）/ Grok 订阅登录**。
- **情感陪伴与酒馆生态**：支持创建角色并兼容酒馆（SillyTavern）生态，支持 PNG / JSON 角色卡导入导出、用户人设、内嵌世界书、独立剧情记忆与回复原位编辑重生成；角色会话同样可结合手机个人上下文并调用工具，兼顾情感陪伴与实际办事。
- **记忆与扩展**：支持 `MEMORY.md` 长期记忆、GitHub / ZIP 安装 Skills 与 Streamable HTTP MCP 远程工具。
- **日常体验**：支持运行中排队与实时插话（Steer）、对话分支、原生 LaTeX 数学公式渲染、基于 **Miuix** 的原生质感界面与简/繁/英三语界面。

## Eta 的定位

目前的手机端 AI 工具大致走向两个方向：

- **手机厂商预装的系统助手**拥有电源键入口、一方接口与私有数据生态，但模型和扩展能力相对封闭，通常绑定自家模型与预设场景。
- **常见第三方移动 Agent**在模型自由度、Linux 沙盒、Skills 与标准系统权限上已经很成熟，但大多停留在通用接口与独立 App 形态，较少深入 Android 系统底层、厂商 ROM 生态与系统级入口。

**Eta 试图把这两边打通**：一方面保留自由模型与完整 Agent 能力（并发 Subagent、定时任务、触控 PTY 终端与 Linux、AI 生图、Skills、MCP 与酒馆陪伴）；另一方面围绕 Android 系统服务、一方应用与厂商 ROM 做深度适配，将原生数字助理入口、后台受信任虚拟屏、全方位个人上下文与 Root 级真机控制真正接进同一个 Runtime。

> 想了解项目背后的思考、手机 AI 生态边界与长期愿景，欢迎阅读：[《为什么做 Eta》](docs/WHY_ETA.md)。

## 权限与设备支持

- **普通设备（免 Root）**：完整对话与模型、情感陪伴与酒馆角色卡、AI 生图、Subagent、定时任务、记忆 / Skills / MCP、网页与浏览器、普通终端与 PRoot Linux、日历 / 通知 / 位置 / 应用使用统计、主屏 GUI Agent、Eta 原生数字助理。
- **Root 设备**：后台虚拟屏、系统开关与一方应用原生操作（闹钟管理 / 便签等）、应用管理、深层个人上下文（短信 / 通话 / 相册搜图 / 健康 / 聊天图片等）、Root Shell & chroot。
- **LSPosed + 适配 ROM**：后台虚拟屏、ColorOS / HyperOS 电源键路由（唤起 Eta 或 Gemini）、小布记忆直连查询、解锁 Google 一圈即搜（手势条长按 / 双指识屏）。

完整权限与机型说明见 [设备支持与权限边界](docs/ROOTLESS_SUPPORT.md)。

## 快速开始

1. 从 [Releases](https://github.com/Mangi-11/Eta/releases) 下载安装 APK，在「模型提供商」配置 API Key（或登录 Codex / Grok 订阅）并添加模型。
2. 打开「权限管理」页面按需授予系统与工具权限，并在系统中为 Eta 开启自启动与后台锁定。
3. （可选）进入「Linux 工具环境」安装发行版与常用工具。
4. （可选，Root / LSPosed 设备）授予 Eta Root 权限，并在 LSPosed 管理器中激活 Eta 模块、勾选对应作用域后重启手机。

> **隐私提示**：任务所需的上下文、图片与工具结果会发送至你配置的模型服务；对话记录与工具上下文仅保存在本机应用私有数据库中，并支持对话导出与整库备份迁移。

## 更多文档

- [为什么做 Eta](docs/WHY_ETA.md)：项目初衷、手机 AI 生态观察与 Agentic OS 展望
- [设备支持与权限边界](docs/ROOTLESS_SUPPORT.md)：免 Root / Root / LSPosed 能力范围与后台说明
- [技术实现](docs/TECHNICAL.md)：设备工具、个人数据检索、浏览器、终端与系统集成
- [Agent Runtime](docs/AGENT_RUNTIME.md)：Agent Loop、Provider、Steer、文件工具与断线恢复
- [语音配置](docs/VOICE.md)：在线语音识别与语音播报配置
- [角色功能](docs/CHARACTERS.md)：酒馆角色卡兼容、世界书与独立记忆
- [HyperOS 系统入口](docs/HYPEROS_SYSTEM_ENTRY.md)：HyperOS 电源键与一圈即搜适配说明
- [终端原生组件](docs/TERMINAL_NATIVE.md)：PTY 与 PRoot 原生组件构建方式

## 关于 PR 与贡献

**本 Fork 接受 Pull Requests 和 Issues**，欢迎提交功能改进、Bug 修复、连接器/插件示例和文档补充。提 PR 前请：

- 说明改动目的、影响的模块和自测结果；
- 不要提交任何 API Key、访问令牌、私钥、个人信息或本机私有路径；
- 涉及第三方代码或素材的，请保留原始许可证与署名。

### 上传插件 / Skill

- **在 Eta 内**：插件市场右上角的上传图标可以选择插件（`.etap`）或 Skill（`.zip` / `.md`）；校验后 App 只把文件与 `submission.json` 暂存到本地并交给聊天里的模型。模型复用你在「连接器」里配置好的 GitHub 远程连接器，向本仓库的 `submissions/` 目录提交文件并创建 Pull Request，不需要在 App 里填写 GitHub 令牌。也可以直接把文件发到聊天里，说“帮我上传一下这个插件”或“帮我上传一下这个 Skill”。
- **手动 PR**：把同样的目录结构放进 `submissions/plugins/<pluginId>/` 或 `submissions/skills/<slug>/`，再提 PR。校验通过并合并到 `main` 后，工作流会自动把投稿同步到 `market` 分支。PR 校验结果会自动评论在 PR 上。
- **不经过 PR**：仍然支持 npm（`eta-plugin` / `eta-skill` 关键词）与 GitHub 公开仓库自动扫描，无需任何 PR。

上游 [Mangi-11/Eta](https://github.com/Mangi-11/Eta) 的 PR 政策以原仓库为准，与本 Fork 无关。问题反馈和功能建议可以直接在本仓库提 [Issue](https://github.com/xiangyang122485/ETA-AI/issues)。

## 参考与致谢

- [Pi Coding Agent](https://github.com/earendil-works/pi)：Eta Agent Runtime 的核心参考，包括 Agent Loop、Tool Calling、steering 与 transcript 状态管理。
- [OmniBot](https://github.com/omnimind-ai/OmniBot)：Android AI Agent 方向的参考项目。
- [libxposed API](https://github.com/libxposed/api)：现代 Xposed API。
- [Miuix](https://github.com/compose-miuix-ui/miuix)：UI 组件库。

## 许可证

Copyright © 2026 [蛮吉 (Mangi-11)](https://github.com/Mangi-11)

本项目基于 GPL-3.0 开源，详情请参阅 [LICENSE](LICENSE)。

<sub>社区：<a href="https://linux.do">LINUX DO</a></sub>
