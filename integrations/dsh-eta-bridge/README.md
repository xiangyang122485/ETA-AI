# dsh-eta-bridge

把 DeepSeek Harness（DSH）与手机上的 Eta 连起来：通过 Eta 内置 MCP 服务发现并调用手机已开放的能力，包括多模态生成（图片 / 视频 / 音频）、设备信息、搜索、文件与终端等。

## 在 Eta 手机上准备

1. 打开 Eta → 设置 → MCP 服务，启用服务并开启局域网访问（电脑与手机同一 Wi-Fi）。
2. 在工具分级里按需打开「多模态生成」等分组；生成前先在「设置 → 多模态生成」配置对应服务与 API Key。
3. 复制页面显示的 MCP URL（如 `http://192.168.x.x:8790/mcp`）与 Bearer Token。

## 在 DSH 中配置

把本目录（或 `dsh-eta-bridge-1.0.0.tgz`）安装到 DSH 插件目录，并在插件配置中填写：

```json
{
  "url": "http://192.168.x.x:8790/mcp",
  "token": "在 Eta MCP 页面复制的令牌",
  "timeoutMs": 300000
}
```

也可以用环境变量 `ETA_MCP_URL`、`ETA_MCP_TOKEN`。

## 注册的工具

- `eta_mcp_list`：列出 Eta 当前向外部开放的工具。
- `eta_generate_media`：`kind` 为 `image` / `video` / `audio`，调用 Eta 的多模态生成。
- `eta_mcp_call`：调用任意已开放的 Eta MCP 工具。

生成结果保存在 Eta 手机端，本插件会返回 Eta 的工具结果 JSON。若 Eta 弹出敏感操作确认或在手机上拒绝，会原样返回错误，不会自动重试。
