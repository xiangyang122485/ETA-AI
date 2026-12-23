# Pollinations Image Generator

这是一个外部 ETAP 示例插件，使用 Pollinations 兼容的匿名图片 URL 路径生成请求地址：

`https://image.pollinations.ai/prompt/{prompt}`

插件只返回 URL，不在 ETAP JS 沙箱内下载图片、不写入设备文件、不执行远程内容，也不会把 API Key 写入包内。

## 与 DSH 的区别

DSH 截图中的 `generate_image` 是宿主级工具：它负责重试、下载、保存到设备并渲染图片卡片。当前 Eta 外部 ETAP 只能贡献受宿主管理的 Agent Tool，不能直接调用 Android 文件系统或注入聊天图片卡片，因此本插件是“生成请求 URL”版本，不声称已经实现 DSH 的完整图片交付闭环。

## 使用

1. 导入 `eta-pollinations-image.etap`。
2. 显式授予 Agent Tools、Skills；如果要保存用户自己的 Pollinations Key，再授予 Secrets。
3. 启用插件。
4. 让 Agent 调用 `pollinations_image_url`，参数示例：

```json
{"prompt":"a rainy cyberpunk street at night","width":768,"height":1152,"model":"flux"}
```

匿名兼容路径可能受服务端限流、模型下线或策略变化影响。若 Pollinations 当前 API 要求认证，用户可在插件设置填写自己的 Key；插件不会显示或返回 Key。当前脚本仍只构造兼容 URL，宿主下载/认证适配需要 Eta 后续图片扩展点支持。
