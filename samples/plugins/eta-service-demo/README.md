# Eta Service Demo

演示“插件互相提供服务”：本包声明 `demo.greeter` 服务与 `hello` 方法，并提供 `call_demo_service` 工具，经由宿主 `services.call` 调用该服务。

## 试用

1. 将本目录打包为 `.etap`（`manifest.json` 位于包根目录）并导入 Eta。
2. 在插件页显式授予 **services** 与 **Agent Tools** 能力，然后启用。
3. 让 Agent 调用 `call_demo_service`，参数示例：`{"name":"Eta"}`。返回中的 `response.result.message` 应为 `Hello, Eta!`。

## 给插件开发者的约定

- 提供方在 `manifest.json` 顶层声明 `serviceProviders`：`id`、`methods`（1–16 个）、`script`（`tools|hooks|events/*.js`），同时声明 `services` capability。
- 服务脚本接收 `{ caller, service, method, args }`，返回可 JSON 序列化的结果；每次调用都运行在隔离 V8 中，并共用 30 秒执行预算、32 次宿主调用上限与 128 MB 堆上限。
- 调用方同样必须声明并被授予 `services`；通过 `hostCall("services.call", JSON.stringify({service, method, args}))` 调用，或先用 `services.list` 查看当前可用服务。
- 服务 ID 全局唯一；同一时间只允许一个已启用提供方占用同一 ID。递归调用深度上限为 4。
