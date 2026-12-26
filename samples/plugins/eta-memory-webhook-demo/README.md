# ETAP 示例插件：Webhook Memory Provider Demo

演示外部插件**接管核心档案记忆工具**（`memory_remember` / `memory_recall` / `memory_forget`）：

- 清单声明 `memory`、`network`、`secrets`，通过 `memoryProviders` 注册 `webhook` 记忆服务；`settings.fields` 保存外部 HTTPS endpoint 与可选 Bearer Token。
- 模型调用档案记忆工具时，宿主把 `action` 与原始工具参数交给所选插件脚本。脚本向配置的 webhook 发送 `POST {"action":"...","arguments":{...},"source":"eta-memory-plugin"}`，并把返回的 `{ "ok": true, "result": { ...完整工具结果... } }` 交回宿主。
- 在 Eta 中安装并启用插件、授予 `memory` 与 `network` 能力并填写 webhook 地址后，进入「设置 → 记忆 → 插件档案记忆接管」，选择 `demo.webhook.memory · Webhook 记忆服务`。
- 此后模型读写档案记忆由外部服务接管；插件失败、停用、卸载或返回非法结果时自动回退本地档案存储。外部服务应返回完整工具结果对象作为 `result`（例如 `memory_recall` 的 `ok/matched_total/count/entries` 等），字段约定与内置档案工具一致。

说明：这是示例源码，不包含离线构建的 `.etap` 包。
