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
- `plugin/SidecarSettingsRepository.kt` + `ui/screens/settings/SidecarSettingsScreen.kt`
  - 设置 → 扩展 → 辅内核：启用开关、回环地址、访问令牌（密文显示/隐藏）、`js.eval` 开关、状态与能力展示、保存并应用、测试连接。
  - 普通配置存入应用私有 `SharedPreferences("eta_sidecar")`；访问令牌复用 `McpSecretStore` 的 Android Keystore AES/GCM 加密。
  - 设置保存时重新注册并异步探活；关闭开关即注销侧车、释放调用面。
- `sidecar/node/eta-sidecar.mjs`
  - Node 22 参考侧车：仅监听 `127.0.0.1`；`GET /health`；`POST /rpc` 需 token。
  - 方法：`node.info`（返回 `version/protocol/platform/arch/capabilities`）、`sidecar.echo`、`js.eval`（`node:vm`，单次最长 5 秒，同步执行，返回结果与捕获日志）。
- 宿主 RPC 与能力
  - `sidecar.list`：`[{id,displayName,kind}]`，只读。
  - `sidecar.health`：经 `AndroidSidecarCatalog` 校验插件已声明并获授 `sidecar` 能力且处于激活状态。
  - `sidecar.call`：`method` 必须符合 `^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$`，`params` 必须是 JSON 对象，结果解析为 JSON 后回传。
  - 授权失败错误码：`SIDECAR_UNAVAILABLE`（宿主未就绪）、`PLUGIN_DISABLED`（插件未激活）、`CAPABILITY_DENIED`（未声明/未获授 `sidecar`）。
- 测试：`EtaSidecarKernelTest` 覆盖认证头、响应解包、能力解析、地址校验、注册表去重；`EtaSidecarRuntimeTest` 覆盖关闭即失败、白名单、`js.eval` 开关、重新配置、限流、连续失败熔断、探活重置；`EtaHostRpcTest` 覆盖 `sidecar.list/health/call` 与错误信封。

## 在 Android 上使用（Termux 示例）

1. 在 Termux 安装 Node：`pkg install nodejs`。
2. 把仓库里的 `sidecar/node/eta-sidecar.mjs` 复制到手机，运行：
   `node eta-sidecar.mjs --port 17890 --token <自己生成的长随机串>`
3. 打开 Eta：设置 → 扩展 → 辅内核，启用开关，地址保持 `http://127.0.0.1:17890`，填入相同令牌并保存。
4. 点击“测试连接”，状态应显示“已连接”、Node 版本、协议版本与能力列表。
5. 需要 `js.eval` 时单独开启开关；插件清单必须声明 `capabilities: ["sidecar"]` 并由用户授予该能力，脚本内通过 `hostCall("sidecar.health", "{}")` / `hostCall("sidecar.call", "{\"method\":\"sidecar.echo\",\"params\":{}}")` 调用。
6. 也可以在调试环境直接使用：`EtaCoreKernel.sidecars.register(EtaNodeSidecarKernel(endpoint = "http://127.0.0.1:17890", token = "<同一个 token>"))`。

## 边界与后续

- 目前没有内置 Node 二进制，App 不自动拉起外部进程，侧车进程需要用户自行在 Termux 等环境启动，避免 Android 沙箱、SELinux 与后台限制造成的不可控行为。
- 侧车默认关闭，设置页关闭开关即注销并停止调用；主内核在侧车不可用、超时或熔断时直接返回结构化错误，不阻塞聊天主链路。
- `js.eval` 运行在外部 Node 进程、拥有 Termux 用户权限；不要在未受控环境下执行不可信代码。
- 后续如要让 Node/Cordis 插件复用 ETAP 清单，需要再定义侧车侧插件加载、服务图与能力授权协议；当前侧车仍是无插件图的受控 RPC 运行时。
- 可扩展方向：Python/Cordis 侧车、按能力路由、侧车插件市场；这些都在同一 `EtaSidecarKernel` 契约之下，不改主内核。
