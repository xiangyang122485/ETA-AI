package io.github.mangi.eta.agent.videogen

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.videoGenDurationOptions
import io.github.mangi.eta.data.model.videoGenAspectRatioOptions
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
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
        if (!config.enabled) {
            return failure(
                "VIDEO_GEN_DISABLED",
                "AI 视频生成尚未启用，请前往「设置 → AI 视频生成」开启",
                prompt = prompt,
                config = config,
            )
        }
        if (config.apiKey.isBlank()) {
            return failure(
                "VIDEO_GEN_MISSING_API_KEY",
                "AI 视频生成尚未配置 API Key，请前往「设置 → AI 视频生成」填写",
                prompt = prompt,
                config = config,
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
            val cacheDir = File(appContext.cacheDir, "video_gen_tmp")
            val generated = VideoGenClient.generate(
                config = config,
                request = VideoGenRequest(
                    prompt = prompt,
                    aspectRatio = aspect,
                    durationSeconds = duration,
                    resolution = resolution,
                ),
                cacheDir = cacheDir,
                runController = runController,
            )
            runController.throwIfCancelled()
            val saved = GeneratedVideoStore.saveGeneratedVideo(
                context = appContext,
                tempFile = generated.tempFile,
                mimeType = generated.mimeType,
                durationSeconds = generated.durationSeconds,
            )
            val payload = GeneratedVideoActivityPayload(
                prompt = prompt.take(600),
                aspectRatio = aspect,
                durationSeconds = generated.durationSeconds,
                resolution = resolution,
                model = config.model,
                backend = config.backend.wireValue,
                filePath = saved.filePath,
                mimeType = saved.mimeType,
                bytes = saved.bytes,
            )
            val resultJson = JSONObject()
                .put("ok", true)
                .put("model", config.model)
                .put("backend", config.backend.wireValue)
                .put("aspect_ratio", aspect)
                .put("duration_seconds", generated.durationSeconds)
                .put("bytes", saved.bytes)
                .put(
                    "display_note",
                    "视频已直接显示在用户聊天界面中，支持播放、保存和分享；无需在回复中输出视频链接、Markdown 或本地路径。",
                )
                .toString()
            AgentModelClient.ToolResult(content = resultJson, command = payload.encode())
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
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
    ): AgentModelClient.ToolResult {
        val payload = if (config == null && prompt.isEmpty()) null else GeneratedVideoActivityPayload(
            prompt = prompt.take(600),
            aspectRatio = aspect,
            durationSeconds = duration,
            resolution = resolution,
            model = config?.model.orEmpty(),
            backend = config?.backend?.wireValue.orEmpty(),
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