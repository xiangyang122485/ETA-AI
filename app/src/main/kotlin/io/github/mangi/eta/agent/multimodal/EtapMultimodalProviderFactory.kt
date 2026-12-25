package io.github.mangi.eta.agent.multimodal

import android.content.Context
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.plugin.EtapMultimodalProviderDefinition
import io.github.mangi.eta.plugin.MultimodalProviderCancellation
import io.github.mangi.eta.plugin.MultimodalProviderContribution
import io.github.mangi.eta.plugin.MultimodalProviderException
import io.github.mangi.eta.plugin.MultimodalProviderKind
import io.github.mangi.eta.plugin.MultimodalProviderRequest
import io.github.mangi.eta.plugin.MultimodalProviderResult
import io.github.mangi.eta.plugin.PluginException
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginMultimodalProvider
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * 把 ETAP 清单 `multimodalProviders` 转成宿主扩展点贡献。
 *
 * 脚本只负责“根据请求参数拼出可下载的 HTTPS 媒体地址”，真正的网络下载、MIME 校验、
 * 尺寸限制与落盘仍由宿主完成，脚本拿不到任意网络权限，也无法把文件写出受管目录。
 */
internal object EtapMultimodalProviderFactory {
    private const val MAX_URL_LENGTH = 4096

    fun contributions(
        ownerId: String,
        definition: EtapMultimodalProviderDefinition,
        context: Context,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
    ): List<MultimodalProviderContribution> = definition.kinds.map { kind ->
        MultimodalProviderContribution(
            id = definition.id,
            kind = kind,
            label = definition.label,
            summary = definition.summary,
            provider = PluginMultimodalProvider { request, cancellation ->
                listOf(generateViaScript(ownerId, definition, kind, context, request, cancellation, execute))
            },
        )
    }

    private fun generateViaScript(
        ownerId: String,
        definition: EtapMultimodalProviderDefinition,
        kind: MultimodalProviderKind,
        context: Context,
        request: MultimodalProviderRequest,
        cancellation: MultimodalProviderCancellation,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
    ): MultimodalProviderResult {
        if (request.referenceImages.isNotEmpty()) {
            throw MultimodalProviderException(
                "MULTIMODAL_PROVIDER_REFERENCES_UNSUPPORTED",
                "当前插件服务商暂不支持参考图，请切换到内置服务或关闭参考图后重试",
            )
        }
        cancellation.throwIfCancelled()
        val runController = request.runController
        val isCancelled: () -> Boolean = {
            runCatching { runController?.throwIfCancelled() }.isFailure
        }
        val arguments = JSONObject()
            .put("providerId", definition.id)
            .put("kind", kind.wire)
            .put("prompt", request.prompt)
            .put("aspectRatio", request.aspectRatio)
            .put("resolution", request.resolution)
            .put("count", request.count)
            .put("durationSeconds", request.durationSeconds)
            .put("voice", request.voice)
            .put("speed", request.speed.toDouble())
            .toString()
        val raw = try {
            PluginCrashGuard.run(ownerId) { execute(definition.script, arguments, isCancelled) }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: MultimodalProviderException) {
            throw failure
        } catch (failure: PluginException) {
            val code = if (failure.code in setOf("PLUGIN_DISABLED", "PLUGIN_UNKNOWN", "RUNTIME_UNAVAILABLE")) {
                "MULTIMODAL_PROVIDER_UNAVAILABLE"
            } else {
                "MULTIMODAL_PROVIDER_FAILED"
            }
            throw MultimodalProviderException(code, "插件服务商暂不可用：${failure.message.orEmpty().take(200).ifBlank { "执行失败" }}")
        } catch (failure: Throwable) {
            throw MultimodalProviderException(
                "MULTIMODAL_PROVIDER_FAILED",
                "插件服务商执行失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}",
            )
        }
        cancellation.throwIfCancelled()
        val root = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw MultimodalProviderException("MULTIMODAL_PROVIDER_RESPONSE_INVALID", "插件服务商返回的不是合法 JSON")
        if (!root.optBoolean("ok", false)) {
            val code = root.optString("code").trim().take(64)
                .takeIf { it.matches(Regex("^[A-Za-z0-9_.-]{1,64}$")) }
                ?: "MULTIMODAL_PROVIDER_FAILED"
            val message = root.optString("message").trim().take(300).ifBlank { "插件服务商返回失败" }
            throw MultimodalProviderException(code, message)
        }
        val url = root.optString("url").trim()
        val parsedUrl = url.toHttpUrlOrNull()
        if (url.length > MAX_URL_LENGTH || parsedUrl == null || !parsedUrl.isHttps) {
            throw MultimodalProviderException("MULTIMODAL_PROVIDER_URL_INVALID", "插件服务商必须返回不超过 4096 字符的 HTTPS 媒体地址")
        }
        val mediaKind = when (kind) {
            MultimodalProviderKind.IMAGE -> PluginMediaKind.IMAGE
            MultimodalProviderKind.VIDEO -> PluginMediaKind.VIDEO
            MultimodalProviderKind.AUDIO -> PluginMediaKind.AUDIO
        }
        val controller = runController ?: AgentRunController()
        val downloaded = try {
            PluginMediaDownloader.download(mediaKind, url, context.applicationContext, controller)
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw MultimodalProviderException(
                "MULTIMODAL_MEDIA_DOWNLOAD_FAILED",
                "生成结果下载失败：${failure.message.orEmpty().take(200).ifBlank { "媒体下载或保存失败" }}",
            )
        }
        cancellation.throwIfCancelled()
        val model = root.optString("model").trim().take(200)
        val revisedPrompt = root.optString("revised_prompt").trim().take(1200).takeIf { it.isNotEmpty() }
        val duration = when (kind) {
            MultimodalProviderKind.VIDEO -> root.optInt("duration_seconds", request.durationSeconds).coerceIn(1, 60)
            MultimodalProviderKind.AUDIO -> root.optInt("duration_seconds", request.durationSeconds).coerceIn(0, 600)
            MultimodalProviderKind.IMAGE -> 0
        }
        return when (kind) {
            MultimodalProviderKind.VIDEO -> MultimodalProviderResult(
                mimeType = downloaded.mimeType,
                tempFile = downloaded.file,
                durationSeconds = duration,
                model = model,
                revisedPrompt = revisedPrompt,
            )
            MultimodalProviderKind.IMAGE, MultimodalProviderKind.AUDIO -> {
                val bytes = runCatching { downloaded.file.readBytes() }.getOrElse { failure ->
                    runCatching { downloaded.file.delete() }
                    throw MultimodalProviderException("MULTIMODAL_PROVIDER_FAILED", "读取生成结果失败：${failure.message.orEmpty()}")
                }
                runCatching { downloaded.file.delete() }
                MultimodalProviderResult(
                    mimeType = downloaded.mimeType,
                    bytes = bytes,
                    durationSeconds = duration,
                    model = model,
                    revisedPrompt = revisedPrompt,
                )
            }
        }
    }
}