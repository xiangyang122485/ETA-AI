# ETAP 示例插件：Wikipedia Search Demo

这个示例演示外部插件如何**真正接管核心 `web_search`**，而不是追加一个旁路工具。

- 清单声明 `web_search` 与 `network`，并通过 `webSearchProviders` 注册 `wikipedia` 搜索服务。
- 脚本接收宿主传入的 `query` / `maxResults` / `locale`，使用 `hostCall("http.request", ...)` 请求中文维基百科搜索 API，并返回 `{ ok: true, results: [...] }`。
- 在 Eta 中安装并启用插件、授予 `web_search` 与 `network` 后，进入「设置 → 联网与搜索 → 网页搜索 → 插件搜索接管」，选择 `demo.wikipedia.search · 维基百科搜索`。
- 此后模型调用核心 `web_search` 会返回 `provider: "plugin:demo.wikipedia.search/wikipedia"`。停用、卸载插件或插件请求失败时，宿主自动回退到上方已配置的搜索服务，并在结果中写入 `fallback_from` 与 `fallback_reason`。

说明：这是带网络请求的最小示例源码，不包含离线构建的 `.etap` 包；需要密钥的正式搜索 API 可以按同样结构在插件设置中声明 secret 字段，并在脚本里通过 `args.settings` 读取。
