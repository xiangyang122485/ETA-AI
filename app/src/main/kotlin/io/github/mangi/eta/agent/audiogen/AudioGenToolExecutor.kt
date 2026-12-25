package io.github.mangi.eta.agent.audiogen

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.multimodal.MultimodalProviderEngine
import io.github.mangi.eta.agent.multimodal.MultimodalProviderKeys
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.AudioGenRuntimeConfig
import io.github.mangi.eta.data.repository.AudioGenSettingsRepository
import io.github.mangi.eta.plugin.MultimodalProviderException
import io.github.mangi.eta.plugin.MultimodalProviderKind
import io.github.mangi.eta.plugin.MultimodalProviderRequest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal class AudioGenToolExecutor(
    context: Context,
    private val runController: AgentRunController,
) {
    private val appContext = context.applicationContext

    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        runController.throwIfCancelled()
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return failure("INVALID_ARGUMENTS", "音频生成工具参数不是合法的 JSON")
        }
        val prompt = args.optString("prompt").trim()
        if (prompt.isEmpty()) return failure("EMPTY_PROMPT", "缺少 prompt 文本参数")
        val config = runBlocking { AudioGenSettingsRepository.resolveRuntimeConfig(appContext) }
        val usingPluginProvider = config.providerId.isNotBlank()
        val providerKey = config.providerId.ifBlank { MultimodalProviderKeys.builtinAudio(config.backend) }
        val providerBackend = if (usingPluginProvider) {
            "plugin:${MultimodalProviderKeys.parsePlugin(providerKey)?.first.orEmpty()}"
        } else {
            config.backend.wireValue
        }
        if (!config.enabled) {
            return failure("AUDIO_GEN_DISABLED", "多模态生成的音频生成尚未启用，请前往「设置 → 多模态生成」开启", prompt = prompt, config = config, backend = providerBackend)
        }
        if (!usingPluginProvider && config.apiKey.isBlank()) {
            return failure("AUDIO_GEN_MISSING_API_KEY", "音频生成尚未配置 API Key，请前往「设置 → 多模态生成」填写", prompt = prompt, config = config, backend = providerBackend)
        }
        val voice = args.optString("voice").trim().ifEmpty { config.defaultVoice }
        val speed = args.optDouble("speed", config.defaultSpeed.toDouble()).toFloat().coerceIn(0.5f, 2.0f)

        return try {
            runController.throwIfCancelled()
            val generated = MultimodalProviderEngine.invoke(
                kind = MultimodalProviderKind.AUDIO,
                providerKey = providerKey,
                request = MultimodalProviderRequest(
                    kind = MultimodalProviderKind.AUDIO,
                    prompt = prompt,
                    voice = voice,
                    speed = speed,
                    runController = runController,
                ),
                runController = runController,
            ).first()
            runController.throwIfCancelled()
            val tempFile = generated.tempFile ?: run {
                val bytes = generated.bytes ?: throw AudioGenException("AUDIO_GEN_EMPTY_RESULT", "服务商没有返回音频内容")
                File.createTempFile("eta_audio_provider_", ".part", appContext.cacheDir).apply { writeBytes(bytes) }
            }
            val saved = GeneratedAudioStore.saveGeneratedAudio(
                context = appContext,
                tempFile = tempFile,
                mimeType = generated.mimeType,
            )
            val effectiveModel = generated.model.ifBlank { config.model.ifBlank { if (usingPluginProvider) "plugin" else "" } }
            val payload = GeneratedAudioActivityPayload(
                prompt = prompt.take(600),
                voice = voice,
                speed = speed,
                model = effectiveModel,
                backend = providerBackend,
                filePath = saved.filePath,
                mimeType = saved.mimeType,
                bytes = saved.bytes,
                durationSeconds = generated.durationSeconds,
            )
            val resultJson = JSONObject()
                .put("ok", true)
                .put("model", effectiveModel)
                .put("backend", providerBackend)
                .put("voice", voice)
                .put("speed", speed.toDouble())
                .put("bytes", saved.bytes)
                .put("duration_seconds", generated.durationSeconds)
                .put("display_note", "音频已直接显示在用户聊天界面中，支持播放、保存和分享；无需在回复中输出音频链接、Markdown 或本地路径。")
                .toString()
            AgentModelClient.ToolResult(content = resultJson, command = payload.encode())
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (error: MultimodalProviderException) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_audio provider failed: code=${error.code}")
            failure(error.code, error.message, prompt = prompt, config = config, voice = voice, speed = speed, backend = providerBackend)
        } catch (error: AudioGenException) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_audio failed: code=${error.code}, http=${error.httpCode}")
            failure(error.code, error.message, prompt = prompt, config = config, voice = voice, speed = speed, backend = providerBackend)
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_audio unexpected error: type=${throwable.safeLogType()}")
            failure("AUDIO_GEN_ERROR", "音频生成失败（${throwable.javaClass.simpleName}）", prompt = prompt, config = config, voice = voice, speed = speed, backend = providerBackend)
        }
    }

    private fun failure(
        code: String,
        message: String,
        prompt: String = "",
        config: AudioGenRuntimeConfig? = null,
        voice: String = "",
        speed: Float = 1.0f,
        backend: String? = null,
    ): AgentModelClient.ToolResult {
        val payload = if (config == null && prompt.isEmpty()) null else GeneratedAudioActivityPayload(
            prompt = prompt.take(600),
            voice = voice,
            speed = speed,
            model = config?.model.orEmpty(),
            backend = backend ?: config?.backend?.wireValue.orEmpty(),
            errorMessage = message,
        )
        return AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            command = payload?.encode(),
        )
    }
}
