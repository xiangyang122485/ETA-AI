# 可选辅内核：Node 侧车

Eta 的主内核仍然是 Kotlin + QuickJS，负责插件运行时、声明式 UI 与宿主服务。辅内核不是第二个进程内主内核，而是**可插拔的外部执行侧车**：主内核通过受控协议调用，侧车不可用时主内核照常工作。侧车是次级运行时，不能直接访问 Android API、数据库或 UI 树。

## 已落地内容

- `kernel/EtaSidecarKernel.kt`
  - `EtaSidecarKernel`：辅内核最小契约（`health()` / `call(method, paramsJson)`）。
  - `EtaSidecarHealth`：健康状态、版本、协议版本、能力集合 `capabilities` 与错误摘要。
  - `EtaSidecarRegistry`：挂在 `EtaCoreKernel.sidecars`，按 id 注册/查询。
  - `EtaNodeSidecarKernel`：Node 侧车 HTTP 客户端，只允许 `http://127.0.0.1|localhost|[::1]:端口`，禁止 userInfo，使用 `X-Eta-Sidecar-Token` 认证，解析 `{ok,result|error}` 信封，限制请求 256KB、响应 512KB、默认超时 5 秒。
  - `EtaSidecarCatalog`：通过宿主服务键 `EtaHostServiceKeys.SIDECARS` 暴露；`list()` 只读列出摘要，`health(ownerId)` / `call(ownerId, …)` 供已授权插件受控调用，不泄露地址与 token。
- `kernel/EtaSidecarRuntime.kt` + `EtaSidecarManager`
  - 配置：`enabled`（默认关闭）、回环 `endpoint`、`timeoutMs`（500–15000，默认 5000）、`allowScriptEval`（默认关闭）。
  - 状态：`enabled/configured/available/version/protocol/capabilities/lastError/circuitOpen`。
  - 白名单：默认只允许 `node.info`、`sidecar.echo`；`js.eval` 需显式开启 `allowScriptEval`。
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
  - 方法：`node.info`（返回 `version/protocol/platform/arch/capabilities`）、`sidecar.echo`、`js.eval`（`node:vm`，单次最长 5 秒，同步执行，返回结果与捕获日志）。
- 宿主 RPC 与能力
  - `sidecar.list`：`[{id,displayName,kind}]`，只读。
  - `sidecar.health`：经 `AndroidSidecarCatalog` 校验插件已声明并获授 `sidecar` 能力且处于激活状态。
  - `sidecar.call`：`method` 必须符合 `^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$`，`params` 必须是 JSON 对象，结果解析为 JSON 后回传。
  - 授权失败错误码：`SIDECAR_UNAVAILABLE`（宿主未就绪）、`PLUGIN_DISABLED`（插件未激活）、`CAPABILITY_DENIED`（未声明/未获授 `sidecar`）。
- 测试：`EtaSidecarKernelTest` 覆盖认证头、响应解包、能力解析、地址校验、注册表去重；`EtaSidecarRuntimeTest` 覆盖关闭即失败、白名单、`js.eval` 开关、重新配置、限流、连续失败熔断、探活重置；`EtaHostRpcTest` 覆盖 `sidecar.list/health/call` 与错误信封；`ZhHantStringLocaleGuardTest` 覆盖内置模式新增三语文案。

## 在 Android 上使用（推荐：Eta Linux 内置模式）

1. 打开 Eta：设置 → 扩展 → 辅内核，保持“Eta Linux（内置）”运行位置。
2. 点击“安装 Node 运行时”：Eta 在自己的 Linux 环境里安装基础环境、公共工具与 Node profile（已安装则跳过），安装完成后自动启动侧车并探活。
3. 也可以先手动在 Eta 的 Linux 环境/终端里安装 `node` profile，再回到本页点击“重新检测”。
4. 状态应显示“已连接”、Node 版本、协议版本与能力列表；Linux 环境、Node、侧车进程三行均显示“已就绪/运行中”。
5. 需要 `js.eval` 时单独开启开关；插件清单必须声明 `capabilities: ["sidecar"]` 并由用户授予该能力，脚本内通过 `hostCall("sidecar.health", "{}")` / `hostCall("sidecar.call", "{\"method\":\"sidecar.echo\",\"params\":{}}")` 调用。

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
- 后续如要让 Node/Cordis 插件复用 ETAP 清单，需要再定义侧车侧插件加载、服务图与能力授权协议；当前侧车仍是无插件图的受控 RPC 运行时。
- 可扩展方向：Python/Cordis 侧车、按能力路由、侧车插件市场；这些都在同一 `EtaSidecarKernel` 契约之下，不改主内核。
