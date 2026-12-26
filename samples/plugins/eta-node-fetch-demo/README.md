# V8 Node Fetch Demo

演示 V8 Node 兼容层 v1.4 的网络与标准补全：

- 插件声明 `agent_tools` + `network`，两个能力都被授予后，`fetch()` 才能通过宿主 `hostCall("http.request")` 发起请求；只授予其中之一或未授权会拒绝并返回 `CAPABILITY_DENIED`。
- 脚本使用全局 `fetch`、`Headers`、`Response`、`Request`、`AbortController`/`AbortSignal`，以及 `node:timers/promises` 的 `setTimeout`/`setImmediate`/`scheduler.wait`。
- 宿主网络代理只允许 HTTPS 443 公网单播地址，不跟随重定向，GET 不能带请求体，请求头禁止 Host/Connection/Content-Length 等受限字段，请求体 ≤ 128 KiB、响应体 ≤ 192 KiB，响应只提供 `content-type` 头。
- `AbortSignal` 会在请求前与响应返回后检查取消；由于宿主 RPC 同步执行，无法中途打断已发出的请求。`timers/promises` 的 `signal` 取消与虚拟定时器配合正常。
- 失败信封（如 `CAPABILITY_DENIED`、`HTTP_URL_BLOCKED`、`HTTP_TIMEOUT` 等）会转换为带 `code` 的 `Error` 并 reject。
