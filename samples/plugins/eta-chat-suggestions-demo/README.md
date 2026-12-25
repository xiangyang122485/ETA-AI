# Eta Chat Suggestions Demo

向空聊天页贡献两张快捷建议卡片。只使用声明式文案，不执行脚本、不注入 UI 树、不联网。

## 清单字段

- `manifest.capabilities` 必须包含 `ui`。
- `chatSuggestions`：最多 8 项，每项包含 `id`（2–64 位小写字母、数字、点、下划线或连字符，包内唯一）、`title`（1–48 字）、`prompt`（1–2000 字），可选 `icon`（`sparkles` / `code` / `search` / `edit` / `extension` / `chat`）与 `priority`（-1000–1000）。
- 宿主把已启用插件的建议按 `priority` 降序排在内置建议之前，合计最多展示 4 张卡片；停用或撤销 `ui` 能力后立即撤下。

## 验证

用 `tools/etap-devkit/etap.py validate samples/plugins/eta-chat-suggestions-demo/manifest.json` 检查清单，再在 Eta 中授予 `ui` 能力并启用；空聊天页应出现“帮我规划今天”“总结一段笔记”。
