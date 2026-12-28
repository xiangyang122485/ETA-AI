package io.github.mangi.eta.plugin.builtin

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.audiogen.AudioGenClient
import io.github.mangi.eta.agent.audiogen.AudioGenException
import io.github.mangi.eta.agent.audiogen.AudioGenRequest
import io.github.mangi.eta.agent.imagegen.ImageGenClient
import io.github.mangi.eta.agent.imagegen.ImageGenException
import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.imagegen.ImageGenRequest
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.videogen.VideoGenClient
import io.github.mangi.eta.agent.videogen.VideoGenException
import io.github.mangi.eta.agent.videogen.VideoGenRequest
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenResolution
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.repository.AudioGenSettingsRepository
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MultimodalProviderContribution
import io.github.mangi.eta.plugin.MultimodalProviderException
import io.github.mangi.eta.plugin.MultimodalProviderKind
import io.github.mangi.eta.plugin.MultimodalProviderRequest
import io.github.mangi.eta.plugin.MultimodalProviderResult
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * 内置多模态服务商插件。
 *
 * 原先写死在设置页与工具里的生图 / 生视频 / 生音频通道，统一包装成
 * [ExtensionPoints.MULTIMODAL_PROVIDERS] 贡献；调用方按 Provider 键路由，
 * 第三方插件提供同类型贡献时无需改动执行器。
 */
internal class CoreMultimodalProvidersPlugin(
    private val appContext: Context,
) : EtaPlugin {
    override fun enable(context: PluginContext) {
        context.provide(NativeMultimodalFeature::class.java, NativeMultimodalFeature())
        ImageGenBackend.entries.forEach { backend ->
            context.contribute(
                ExtensionPoints.MULTIMODAL_PROVIDERS,
                MultimodalProviderContribution(
                    id = imageProviderId(backend),
                    kind = MultimodalProviderKind.IMAGE,
                    label = imageBackendLabel(backend),
                    provider = { request, cancellation ->
                        cancellation.throwIfCancelled()
                        generateImage(backend, request)
                    },
                ),
            )
        }
        VideoGenBackend.entries.forEach { backend ->
            context.contribute(
                ExtensionPoints.MULTIMODAL_PROVIDERS,
                MultimodalProviderContribution(
                    id = videoProviderId(backend),
                    kind = MultimodalProviderKind.VIDEO,
                    label = backend.displayName,
                    provider = { request, cancellation ->
                        cancellation.throwIfCancelled()
                        generateVideo(backend, request)
                    },
                ),
            )
        }
        AudioGenBackend.entries.forEach { backend ->
            context.contribute(
                ExtensionPoints.MULTIMODAL_PROVIDERS,
                MultimodalProviderContribution(
                    id = audioProviderId(backend),
                    kind = MultimodalProviderKind.AUDIO,
                    label = backend.displayName,
                    provider = { request, cancellation ->
                        cancellation.throwIfCancelled()
                        generateAudio(backend, request)
                    },
                ),
            )
        }
    }

    private fun generateImage(
        backend: ImageGenBackend,
        request: MultimodalProviderRequest,
    ): List<MultimodalProviderResult> {
        val config = runBlocking { ImageGenSettingsRepository.resolveRuntimeConfig(appContext) }
        if (!config.enabled) {
            throw MultimodalProviderException("IMAGE_GEN_DISABLED", AppStrings.get(R.string.multimodal_provider_error_disabled, "AI 图片生成尚未启用，请先开启"))
        }
        if (config.backend != backend) {
            throw MultimodalProviderException("MULTIMODAL_PROVIDER_MISMATCH", "服务商配置已切换，请重试")
        }
        val requestedRatio = ImageGenAspectRatio.fromWireValue(request.aspectRatio)
        val ratio = if (requestedRatio == ImageGenAspectRatio.AUTO) config.defaultAspectRatio else requestedRatio
        val resolution = if (request.resolution.isBlank()) {
            config.effectiveDefaultResolution
        } else {
            config.capability.clampResolution(ImageGenResolution.fromWireValue(request.resolution))
        }
        val references = request.referenceImages.map { image ->
            ImageGenInputImage(bytes = image.bytes, mimeType = image.mimeType)
        }
        return try {
            ImageGenClient.generate(
                config = config,
                request = ImageGenRequest(
                    prompt = request.prompt,
                    aspectRatio = ratio,
                    resolution = resolution,
                    count = request.count.coerceIn(1, 4),
                    referenceImages = references,
                ),
                runController = request.runController,
            ).map { output ->
                MultimodalProviderResult(
                    mimeType = output.mimeType,
                    bytes = output.bytes,
                    model = config.model,
                    revisedPrompt = output.revisedPrompt,
                )
            }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: ImageGenException) {
            throw MultimodalProviderException(failure.code, failure.message)
        }
    }

    private fun generateVideo(
        backend: VideoGenBackend,
        request: MultimodalProviderRequest,
    ): List<MultimodalProviderResult> {
        val config = runBlocking { VideoGenSettingsRepository.resolveRuntimeConfig(appContext) }
        if (!config.enabled) {
            throw MultimodalProviderException("VIDEO_GEN_DISABLED", "AI 视频生成尚未启用，请先开启")
        }
        if (config.backend != backend) {
            throw MultimodalProviderException("MULTIMODAL_PROVIDER_MISMATCH", "服务商配置已切换，请重试")
        }
        val cacheDir = File(appContext.cacheDir, "video_gen_tmp").apply { mkdirs() }
        return try {
            val output = VideoGenClient.generate(
                config = config,
                request = VideoGenRequest(
                    prompt = request.prompt,
                    aspectRatio = request.aspectRatio.ifBlank { config.defaultAspectRatio },
                    durationSeconds = request.durationSeconds.takeIf { it > 0 } ?: config.defaultDurationSeconds,
                    resolution = request.resolution.ifBlank { config.defaultResolution },
                ),
                cacheDir = cacheDir,
                runController = request.runController,
            )
            listOf(
                MultimodalProviderResult(
                    mimeType = output.mimeType,
                    tempFile = output.tempFile,
                    durationSeconds = output.durationSeconds,
                    model = config.model,
                ),
            )
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: VideoGenException) {
            throw MultimodalProviderException(failure.code, failure.message)
        }
    }

    private fun generateAudio(
        backend: AudioGenBackend,
        request: MultimodalProviderRequest,
    ): List<MultimodalProviderResult> {
        val config = runBlocking { AudioGenSettingsRepository.resolveRuntimeConfig(appContext) }
        if (!config.enabled) {
            throw MultimodalProviderException("AUDIO_GEN_DISABLED", "音频生成尚未启用，请先开启")
        }
        if (config.backend != backend) {
            throw MultimodalProviderException("MULTIMODAL_PROVIDER_MISMATCH", "服务商配置已切换，请重试")
        }
        val cacheDir = File(appContext.cacheDir, "audio_gen_tmp").apply { mkdirs() }
        return try {
            val output = AudioGenClient.generate(
                config = config,
                request = AudioGenRequest(
                    prompt = request.prompt,
                    voice = request.voice.ifBlank { config.defaultVoice },
                    speed = request.speed.takeIf { it > 0f } ?: config.defaultSpeed,
                ),
                cacheDir = cacheDir,
                runController = request.runController,
            )
            listOf(
                MultimodalProviderResult(
                    mimeType = output.mimeType,
                    tempFile = output.tempFile,
                    durationSeconds = output.durationSeconds,
                    model = config.model,
                ),
            )
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: AudioGenException) {
            throw MultimodalProviderException(failure.code, failure.message)
        }
    }

    companion object {
        const val ID = "core.multimodal_providers"

        val manifest = PluginManifest(
            id = ID,
            name = "内置多模态服务商",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(
                PluginCapability.SERVICES,
                PluginCapability.MULTIMODAL_GENERATION,
                PluginCapability.NETWORK,
            ),
        )

        fun imageProviderId(backend: ImageGenBackend): String = "image.${backend.wireValue}"

        fun videoProviderId(backend: VideoGenBackend): String = "video.${backend.wireValue}"

        fun audioProviderId(backend: AudioGenBackend): String = "audio.${backend.wireValue}"

        fun imageBackendLabel(backend: ImageGenBackend): String = AppStrings.get(
            when (backend) {
                ImageGenBackend.GEMINI -> R.string.imagegen_backend_gemini
                ImageGenBackend.OPENAI_COMPATIBLE -> R.string.imagegen_backend_openai
                ImageGenBackend.XAI -> R.string.imagegen_backend_xai
                ImageGenBackend.DOUBAO -> R.string.imagegen_backend_doubao
                ImageGenBackend.QWEN -> R.string.imagegen_backend_qwen
                ImageGenBackend.SILICONFLOW -> R.string.imagegen_backend_siliconflow
            },
            backend.wireValue,
        )
    }
}