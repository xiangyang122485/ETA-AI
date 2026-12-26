# ETAP 示例插件：Jina Reader Demo

这个示例演示外部插件如何**真正接管核心 `fetch_url`**：

- 清单声明 `web_fetch` 与 `network`，通过 `webFetchProviders` 注册 `jina` 读取服务。
- 脚本调用 `hostCall("http.request", ...)` 请求 `r.jina.ai` 公网读取服务，把目标页面转成 Markdown 返回给宿主。
- 在 Eta 中安装并启用插件、授予 `web_fetch` 与 `network` 后，进入「设置 → 联网与搜索 → 网页读取 → 插件读取接管」，选择 `demo.jina.reader · Jina Reader`。
- 此后模型调用核心 `fetch_url` 会返回 `provider: "plugin:demo.jina.reader/jina"`。停用、卸载插件或请求失败时，宿主自动回退到上方已配置的读取服务（远端失败再回退本地抓取），并写入 `fallback_from` 与 `fallback_reason`。

说明：这是最小示例源码，不包含离线构建的 `.etap` 包；`r.jina.ai` 响应超过宿主 192 KiB broker 限制时会触发失败并回退。
