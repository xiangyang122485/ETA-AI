package io.github.mangi.eta.agent.multimodal

import android.content.Context
import io.github.mangi.eta.agent.audiogen.GeneratedAudioActivityPayload
import io.github.mangi.eta.agent.audiogen.GeneratedAudioStore
import io.github.mangi.eta.agent.imagegen.GeneratedImageActivityPayload
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.videogen.GeneratedVideoActivityPayload
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import java.io.File
import org.json.JSONObject

/**
 * 插件工具的多模态生成结果桥。
 *
 * 插件只需要在工具返回 JSON 中放入 `media_request`（image/video/audio），
 * 宿主负责 HTTPS 下载、尺寸/类型校验、落盘到受管目录，并回传聊天卡片所需的展示负载。
 * 旧的 `image_request` 继续兼容为图片请求。
 */
internal object PluginMultimodalToolBridge {
    fun adapt(
        result: AgentModelClient.ToolResult,
        binding: EtaKernel.AgentToolBinding,
        context: Context,
        sessionKey: String,
        runController: AgentRunController,
    ): AgentModelClient.ToolResult {
        val required = binding.contribution.requiredCapabilities
        if (PluginCapability.MULTIMODAL_GENERATION !in required &&
            PluginCapability.IMAGE_GENERATION !in required
        ) return result
        val root = runCatching { JSONObject(result.content) }.getOrNull() ?: return result
        val backend = "plugin:${binding.ownerId}"
        return when (val parsed = PluginMultimodalRequestParser.parse(root, backend)) {
            PluginMediaRequestParse.Absent -> result
            is PluginMediaRequestParse.Invalid -> failure(root, parsed.code, parsed.message)
            is PluginMediaRequestParse.Valid -> execute(root, parsed.request, context, sessionKey, runController)
        }
    }

    private fun execute(
        root: JSONObject,
        request: PluginMediaRequest,
        context: Context,
        sessionKey: String,
        runController: AgentRunController,
    ): AgentModelClient.ToolResult {
        var tempFile: File? = null
        return try {
            val downloaded = PluginMediaDownloader.download(request.kind, request.url, context.applicationContext, runController)
            tempFile = downloaded.file
            when (request.kind) {
                PluginMediaKind.IMAGE -> publishImage(root, request, downloaded, context.applicationContext, sessionKey)
                PluginMediaKind.VIDEO -> publishVideo(root, request, downloaded, context.applicationContext)
                PluginMediaKind.AUDIO -> publishAudio(root, request, downloaded, context.applicationContext)
            }
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: Throwable) {
            runCatching { tempFile?.delete() }
            failure(
                root = root,
                code = "MEDIA_DOWNLOAD_FAILED",
                message = failure.message.orEmpty().take(300).ifBlank { "媒体下载或保存失败" },
                payload = errorPayload(request, failure.message.orEmpty().take(300).ifBlank { "媒体下载或保存失败" }),
            )
        } finally {
            runCatching { tempFile?.delete() }
        }
    }

    private fun publishImage(
        root: JSONObject,
        request: PluginMediaRequest,
        downloaded: DownloadedMedia,
        context: Context,
        sessionKey: String,
    ): AgentModelClient.ToolResult {
        val record = GeneratedImageStore.saveGeneratedImage(
            context = context,
            bytes = downloaded.file.readBytes(),
            mimeType = downloaded.mimeType,
            prompt = request.prompt,
            model = request.model,
            backend = request.backend,
            sessionKey = sessionKey,
        )
        val payload = GeneratedImageActivityPayload(
            prompt = request.prompt,
            aspectRatio = request.aspectRatio,
            resolution = request.resolution,
            model = request.model,
            backend = request.backend,
            images = listOf(
                GeneratedImageActivityPayload.GeneratedImageItem(
                    id = record.id,
                    filePath = record.filePath,
                    mimeType = record.mimeType,
                    width = record.width,
                    height = record.height,
                ),
            ),
        )
        val content = root
            .put("ok", true)
            .put("media_kind", PluginMediaKind.IMAGE.wire)
            .put("media_id", record.id)
            .put("image_id", record.id)
            .put("model", request.model)
            .put("backend", request.backend)
            .put("display_note", "图片已下载并展示在聊天界面中；原始 URL 不作为本地文件路径使用。")
        return AgentModelClient.ToolResult(content = content.toString(), command = payload.encode())
    }

    private fun publishVideo(
        root: JSONObject,
        request: PluginMediaRequest,
        downloaded: DownloadedMedia,
        context: Context,
    ): AgentModelClient.ToolResult {
        val record = GeneratedVideoStore.saveGeneratedVideo(
            context = context,
            tempFile = downloaded.file,
            mimeType = downloaded.mimeType,
            durationSeconds = request.durationSeconds,
        )
        val payload = GeneratedVideoActivityPayload(
            prompt = request.prompt,
            aspectRatio = request.aspectRatio,
            durationSeconds = request.durationSeconds,
            resolution = request.resolution,
            model = request.model,
            backend = request.backend,
            filePath = record.filePath,
            mimeType = record.mimeType,
            bytes = record.bytes,
        )
        val content = root
            .put("ok", true)
            .put("media_kind", PluginMediaKind.VIDEO.wire)
            .put("media_id", record.id)
            .put("video_id", record.id)
            .put("mime_type", record.mimeType)
            .put("bytes", record.bytes)
            .put("duration_seconds", request.durationSeconds)
            .put("model", request.model)
            .put("backend", request.backend)
            .put("display_note", "视频已直接显示在用户聊天界面中，支持播放、保存和分享；无需在回复中输出视频链接或本地路径。")
        return AgentModelClient.ToolResult(content = content.toString(), command = payload.encode())
    }

    private fun publishAudio(
        root: JSONObject,
        request: PluginMediaRequest,
        downloaded: DownloadedMedia,
        context: Context,
    ): AgentModelClient.ToolResult {
        val record = GeneratedAudioStore.saveGeneratedAudio(
            context = context,
            tempFile = downloaded.file,
            mimeType = downloaded.mimeType,
        )
        val payload = GeneratedAudioActivityPayload(
            prompt = request.prompt,
            voice = request.voice,
            speed = request.speed,
            model = request.model,
            backend = request.backend,
            filePath = record.filePath,
            mimeType = record.mimeType,
            bytes = record.bytes,
            durationSeconds = request.durationSeconds,
        )
        val content = root
            .put("ok", true)
            .put("media_kind", PluginMediaKind.AUDIO.wire)
            .put("media_id", record.id)
            .put("audio_id", record.id)
            .put("mime_type", record.mimeType)
            .put("bytes", record.bytes)
            .put("model", request.model)
            .put("backend", request.backend)
            .put("display_note", "音频已直接显示在用户聊天界面中，支持播放、保存和分享；无需在回复中输出音频链接或本地路径。")
        return AgentModelClient.ToolResult(content = content.toString(), command = payload.encode())
    }

    private fun errorPayload(request: PluginMediaRequest, message: String): String? = when (request.kind) {
        PluginMediaKind.IMAGE -> GeneratedImageActivityPayload(
            prompt = request.prompt,
            aspectRatio = request.aspectRatio,
            resolution = request.resolution,
            model = request.model,
            backend = request.backend,
            errorMessage = message,
        ).encode()
        PluginMediaKind.VIDEO -> GeneratedVideoActivityPayload(
            prompt = request.prompt,
            aspectRatio = request.aspectRatio,
            durationSeconds = request.durationSeconds,
            resolution = request.resolution,
            model = request.model,
            backend = request.backend,
            errorMessage = message,
        ).encode()
        PluginMediaKind.AUDIO -> GeneratedAudioActivityPayload(
            prompt = request.prompt,
            voice = request.voice,
            speed = request.speed,
            model = request.model,
            backend = request.backend,
            errorMessage = message,
        ).encode()
    }

    private fun failure(root: JSONObject, code: String, message: String, payload: String? = null) =
        AgentModelClient.ToolResult(
            content = root
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            command = payload,
        )

}