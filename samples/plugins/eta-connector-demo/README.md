# Eta Connector Demo

演示插件向 MCP 连接器市场贡献一条目录项。该包不包含 MCP 服务器，也不会自动建立连接。

## 试用

1. 将本目录打包为 `.etap` 并导入 Eta。
2. 在插件页显式授予 **MCP** 与 **Network** 能力，然后启用。
3. 打开 MCP 连接器市场，列表末尾会出现 **Demo Notes**；点 `+` 会按 `auth: "bearer"` 打开已预填地址的通用表单。
4. 示例地址 `https://mcp.example.com/mcp` 仅用于演示，不会真正连上；请替换成实际可用的 MCP 服务端点。

## 字段说明

- 必填：`id`、`name`、`description`、`category`、`auth`。
- `category`：`office`、`email`、`dev`、`data`、`collab`、`design`、`commerce`、`cloud`、`bot`、`local`。
- `auth`：`oauth`、`bearer`、`headers`、`url_key`、`public`、`command`、`manual`、`custom`。
- `keywords`：可选，最多 8 个触发词（2-24 字，不区分大小写去重）；用户对话里明确提到服务名或其中某个词、且尚未连接时，聊天输入框上方最多给一次轻量推荐（24 小时全局冷却，忽略后永久不再提示）。不填时只按名称与 id 匹配。
- 可选：`endpoint`、`monogram`、`color`（`#RRGGBB` / `#AARRGGBB`）、`domestic`、`tokenUrl`、`hint`、`headersTemplate`、`keyParam`、`command`、`environmentTemplate`、`optionalEnvironmentTemplate`、`cookieLoginUrl`、`cookieEnvKey`、`oauthCallbackPath`。
- 同一 ID 内置目录优先；插件不能覆盖内置条目。停用插件后其目录项立即从市场消失。
