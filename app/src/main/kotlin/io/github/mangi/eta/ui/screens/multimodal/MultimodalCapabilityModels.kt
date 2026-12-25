package io.github.mangi.eta.ui.screens.multimodal

import io.github.mangi.eta.data.model.AudioGenSettings
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.VideoGenSettings

/** 多模态总览展示当前启用后端所对应的模型，避免只看到开关却不知道实际会调用哪个模型。 */
internal fun ImageGenSettings.currentModel(): String = when (backend) {
    ImageGenBackend.GEMINI -> gemini.model
    ImageGenBackend.OPENAI_COMPATIBLE -> openAi.model
    ImageGenBackend.XAI -> xai.model
    ImageGenBackend.DOUBAO -> doubao.model
    ImageGenBackend.QWEN -> qwen.model
    ImageGenBackend.SILICONFLOW -> siliconFlow.model
}.trim()

internal fun VideoGenSettings.currentModel(): String = provider(backend).model.trim()

internal fun AudioGenSettings.currentModel(): String = provider(backend).model.trim()
