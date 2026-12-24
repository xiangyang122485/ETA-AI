# 可选辅内核：Node 侧车（PoC）

Eta 的主内核仍然是 Kotlin + QuickJS，负责插件运行时、声明式 UI 与宿主服务。辅内核不是第二个进程内主内核，而是**可插拔的外部执行侧车**：主内核通过受控协议调用，侧车不可用时主内核照常工作。

## 已落地内容

- `kernel/EtaSidecarKernel.kt`
  - `EtaSidecarKernel`：辅内核最小契约（`health()` / `call(method, paramsJson)`）。
  - `EtaSidecarRegistry`：挂在 `EtaCoreKernel.sidecars`，按 id 注册/查询，默认空。
  - `EtaNodeSidecarKernel`：Node 侧车 HTTP 客户端，只允许 `http://127.0.0.1|localhost|[::1]:端口`，使用 `X-Eta-Sidecar-Token` 认证，解析 `{ok,result|error}` 信封，限制请求 256KB、响应 512KB、默认超时 5 秒。
  - `EtaSidecarCatalog`：通过宿主服务键 `EtaHostServiceKeys.SIDECARS` 暴露，ETAP 脚本可调用宿主 RPC `sidecar.list` 只读查询已装配辅内核（不泄露地址与 token）。
- `sidecar/node/eta-sidecar.mjs`
  - Node 22 参考侧车：仅监听 `127.0.0.1`；`GET /health`；`POST /rpc` 需 token。
  - 方法：`node.info`、`sidecar.echo`、`js.eval`（`node:vm`，单次最长 5 秒，同步执行，返回结果与捕获日志）。
- `EtaHostRpc`：新增 `sidecar.list`，返回 `[{id,displayName,kind}]`。
- 测试：`kernel/EtaSidecarKernelTest.kt` 覆盖认证头、响应解包、错误码、非回环地址拒绝、注册表去重；`EtaHostRpcTest` 覆盖 `sidecar.list`。

## 在 Android 上使用（Termux 示例）

1. 在 Termux 安装 Node：`pkg install nodejs`。
2. 把仓库里的 `sidecar/node/eta-sidecar.mjs` 复制到手机，运行：
   `node eta-sidecar.mjs --port 17890 --token <自己生成的长随机串>`
3. 在 App/调试入口创建客户端并注册：
   `EtaCoreKernel.sidecars.register(EtaNodeSidecarKernel(endpoint = "http://127.0.0.1:17890", token = "<同一个 token>"))`
4. 之后可调用 `health()` 或 `call("js.eval", "{\"code\":\"1+1\"}")`；插件里可通过 `hostCall("sidecar.list", "{}")` 判断辅内核是否存在。

## 边界与后续

- 目前没有内置 Node 二进制，也没有设置页里的侧车开关；侧车进程需要用户自行在 Termux 等环境启动。App 不自动拉起外部进程，避免 Android 沙箱、SELinux 与后台限制造成的不可控行为。
- `js.eval` 是参考能力，运行在外部 Node 进程、拥有 Termux 用户权限；不要执行不可信代码。后续如要让 Node 插件复用 ETAP 清单，需要再定义侧车侧的插件加载与能力授权协议，并接入 App 的设置页与审批流。
- 可扩展方向：Python 侧车、局域网/ADB 侧车、侧车能力声明（`sidecar.capabilities`）与按能力路由；这些都在同一 `EtaSidecarKernel` 契约之下，不改主内核。
