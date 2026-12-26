# ETAP 示例插件：Groq Whisper ASR Demo

演示外部插件**接管核心语音输入（ASR）**：

- 清单声明 `asr`、`network`、`secrets`，通过 `asrProviders` 注册 `groq` 识别服务；`settings.fields` 中保存 API Key 与模型。
- 录音结束后，宿主把本次 WAV 绑定为一次性音频句柄传入脚本。脚本调用 `hostCall("http.request", ...)`，用 `audio` 多部分上传字段把 WAV 发到 Groq `audio/transcriptions`，解析响应返回 `{"ok":true,"text":"..."}`。
- 在 Eta 中安装并启用插件、授予 `asr` 与 `network` 能力并填写 API Key 后，进入「设置 → 语音 → 语音识别 → 插件识别接管」，选择 `demo.groq.asr · Groq Whisper`。
- 此后录音会返回插件转写结果；插件失败、停用或卸载时回退到上方配置的内置识别服务（仅支持文件识别的服务；若内置为流式识别则直接报错提示）。音频句柄只在本次执行有效，执行结束或插件撤销即失效。

说明：这是示例源码，不包含离线构建的 `.etap` 包。
