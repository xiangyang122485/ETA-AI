package io.github.mangi.eta.agent.videogen

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.multimodal.MultimodalProviderEngine
import io.github.mangi.eta.agent.multimodal.MultimodalProviderKeys
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.videoGenDurationOptions
import io.github.mangi.eta.data.model.videoGenAspectRatioOptions
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
import io.github.mangi.eta.plugin.MultimodalProviderException
import io.github.mangi.eta.plugin.MultimodalProviderKind
import io.github.mangi.eta.plugin.MultimodalProviderRequest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal class VideoGenToolExecutor(
    context: Context,
    private val runController: AgentRunController,
) {
    private val appContext = context.applicationContext

    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        runController.throwIfCancelled()
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return failure("INVALID_ARGUMENTS", "视频生成工具参数不是合法的 JSON")
        }
        val prompt = args.optString("prompt").trim()
        if (prompt.isEmpty()) {
            return failure("EMPTY_PROMPT", "缺少 prompt 提示词参数")
        }
        val config = runBlocking { VideoGenSettingsRepository.resolveRuntimeConfig(appContext) }
        val usingPluginProvider = config.providerId.isNotBlank()
        val providerKey = config.providerId.ifBlank { MultimodalProviderKeys.builtinVideo(config.backend) }
        val providerBackend = if (usingPluginProvider) {
            "plugin:${MultimodalProviderKeys.parsePlugin(providerKey)?.first.orEmpty()}"
        } else {
            config.backend.wireValue
        }
        if (!config.enabled) {
            return failure(
                "VIDEO_GEN_DISABLED",
                "AI 视频生成尚未启用，请前往「设置 → AI 视频生成」开启",
                prompt = prompt,
                config = config,
                backend = providerBackend,
            )
        }
        if (!usingPluginProvider && config.apiKey.isBlank()) {
            return failure(
                "VIDEO_GEN_MISSING_API_KEY",
                "AI 视频生成尚未配置 API Key，请前往「设置 → AI 视频生成」填写",
                prompt = prompt,
                config = config,
                backend = providerBackend,
            )
        }

        val ratioOptions = videoGenAspectRatioOptions.map { it.wireValue }.toSet()
        val requestedRatio = args.optString("aspect_ratio").trim()
        val aspect = when {
            requestedRatio in ratioOptions -> requestedRatio
            else -> config.defaultAspectRatio.takeIf { it in ratioOptions } ?: "16:9"
        }
        val durationOptions = videoGenDurationOptions(config.backend)
        val requestedDuration = args.optInt("duration", 0)
        val duration = if (requestedDuration > 0) {
            durationOptions.firstOrNull { it == requestedDuration }
                ?: durationOptions.minByOrNull { kotlin.math.abs(it - requestedDuration) }
                ?: config.defaultDurationSeconds
        } else {
            config.defaultDurationSeconds
        }
        val resolution = args.optString("resolution").trim().takeIf { it.isNotEmpty() } ?: config.defaultResolution

        return try {
            runController.throwIfCancelled()
            val generated = MultimodalProviderEngine.invoke(
                kind = MultimodalProviderKind.VIDEO,
                providerKey = providerKey,
                request = MultimodalProviderRequest(
                    kind = MultimodalProviderKind.VIDEO,
                    prompt = prompt,
                    aspectRatio = aspect,
                    resolution = resolution,
                    durationSeconds = duration,
                    runController = runController,
                ),
                runController = runController,
            ).first()
            runController.throwIfCancelled()
            val tempFile = generated.tempFile ?: run {
                val bytes = generated.bytes ?: throw VideoGenException("VIDEO_GEN_EMPTY_RESULT", "服务商没有返回视频内容")
                File.createTempFile("eta_video_provider_", ".part", appContext.cacheDir).apply { writeBytes(bytes) }
            }
            val saved = GeneratedVideoStore.saveGeneratedVideo(
                context = appContext,
                tempFile = tempFile,
                mimeType = generated.mimeType,
                durationSeconds = generated.durationSeconds.takeIf { it > 0 } ?: duration,
            )
            val effectiveModel = generated.model.ifBlank { config.model.ifBlank { if (usingPluginProvider) "plugin" else "" } }
            val effectiveDuration = generated.durationSeconds.takeIf { it > 0 } ?: duration
            val payload = GeneratedVideoActivityPayload(
                prompt = prompt.take(600),
                aspectRatio = aspect,
                durationSeconds = effectiveDuration,
                resolution = resolution,
                model = effectiveModel,
                backend = providerBackend,
                filePath = saved.filePath,
                mimeType = saved.mimeType,
                bytes = saved.bytes,
            )
            val resultJson = JSONObject()
                .put("ok", true)
                .put("model", effectiveModel)
                .put("backend", providerBackend)
                .put("aspect_ratio", aspect)
                .put("duration_seconds", effectiveDuration)
                .put("bytes", saved.bytes)
                .put(
                    "display_note",
                    "视频已直接显示在用户聊天界面中，支持播放、保存和分享；无需在回复中输出视频链接、Markdown 或本地路径。",
                )
                .toString()
            AgentModelClient.ToolResult(content = resultJson, command = payload.encode())
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (error: MultimodalProviderException) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_video provider failed: code=${error.code}")
            failure(
                code = error.code,
                message = error.message,
                prompt = prompt,
                config = config,
                aspect = aspect,
                duration = duration,
                resolution = resolution,
                backend = providerBackend,
            )
        } catch (error: VideoGenException) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_video failed: code=${error.code}, http=${error.httpCode}")
            failure(
                code = error.code,
                message = error.message,
                prompt = prompt,
                config = config,
                aspect = aspect,
                duration = duration,
                resolution = resolution,
                backend = providerBackend,
            )
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AndroidAgentLogger.warn("generate_video unexpected error: type=${throwable.safeLogType()}")
            val message = "视频生成失败（${throwable.javaClass.simpleName}）"
            failure(
                code = "VIDEO_GEN_ERROR",
                message = message,
                prompt = prompt,
                config = config,
                aspect = aspect,
                duration = duration,
                resolution = resolution,
                backend = providerBackend,
            )
        }
    }

    private fun failure(
        code: String,
        message: String,
        prompt: String = "",
        config: io.github.mangi.eta.data.repository.VideoGenRuntimeConfig? = null,
        aspect: String = "16:9",
        duration: Int = 8,
        resolution: String = "720p",
        backend: String? = null,
    ): AgentModelClient.ToolResult {
        val payload = if (config == null && prompt.isEmpty()) null else GeneratedVideoActivityPayload(
            prompt = prompt.take(600),
            aspectRatio = aspect,
            durationSeconds = duration,
            resolution = resolution,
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