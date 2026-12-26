# ETAP 示例插件：OCR.Space Knowledge Parser Demo

演示外部插件**接管核心知识库文件解析**：

- 清单声明 `knowledge`、`network`、`secrets`，通过 `knowledgeParsers` 注册 `ocrspace` 解析器；`settings.fields` 中保存 OCR.Space API Key 与识别语言。
- 导入文件时，宿主把待解析文件绑定为一次性文档句柄传入脚本。脚本调用 `hostCall("http.request", ...)`，用 `document` 多部分上传把 PDF 或图片发到 OCR.Space，解析响应返回 `{"ok":true,"format":"pdf","segments":[{"locator":"第1页","text":"..."}]}`。
- 在 Eta 中安装并启用插件、授予 `knowledge` 与 `network` 能力并填写 API Key 后，进入「设置 → 知识库 → 插件文档解析接管」，选择 `demo.ocr.knowledge · OCR.Space`。
- 此后新导入的文件会先走插件解析（可用于扫描版 PDF、图片 OCR 等内置解析不支持的格式）；插件失败、停用、卸载或超出限制时自动回退内置解析链。文档句柄只在本次执行有效，执行结束或插件撤销即失效。

说明：这是示例源码，不包含离线构建的 `.etap` 包。
