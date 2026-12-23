package io.github.mangi.eta.agent.imagegen

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import java.io.IOException
import okhttp3.Request
import org.json.JSONObject

internal object PluginImageToolBridge {
    private const val IMAGE_REQUEST_KEY = "image_request"
    private const val MAX_IMAGE_BYTES = 20L * 1024L * 1024L
    private const val MAX_ATTEMPTS = 3

    fun adapt(
        result: AgentModelClient.ToolResult,
        binding: EtaKernel.AgentToolBinding,
        context: android.content.Context,
        sessionKey: String,
        runController: AgentRunController,
    ): AgentModelClient.ToolResult {
        if (PluginCapability.IMAGE_GENERATION !in binding.contribution.requiredCapabilities) return result
        val root = runCatching { JSONObject(result.content) }.getOrNull() ?: return result
        val request = root.optJSONObject(IMAGE_REQUEST_KEY) ?: return result
        val url = request.optString("url").trim()
        if (!url.startsWith("https://", ignoreCase = true) || url.length > 4096) {
            return failure("IMAGE_REQUEST_URL_INVALID", "图片请求必须使用 HTTPS URL")
        }
        val prompt = request.optString("prompt").trim().take(1200)
        val model = request.optString("model").trim().take(200)
        return try {
            val downloaded = download(url, runController)
            val record = GeneratedImageStore.saveGeneratedImage(
                context = context.applicationContext,
                bytes = downloaded.bytes,
                mimeType = downloaded.mimeType,
                prompt = prompt,
                model = model,
                backend = "plugin:${binding.ownerId}",
                sessionKey = sessionKey,
            )
            val payload = GeneratedImageActivityPayload(
                prompt = prompt,
                model = model,
                backend = "plugin:${binding.ownerId}",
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
            AgentModelClient.ToolResult(
                content = root
                    .put("display_note", "图片已下载并展示在聊天界面中；原始 URL 不作为本地文件路径使用。")
                    .put("image_id", record.id)
                    .toString(),
                command = payload.encode(),
            )
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: Throwable) {
            AgentModelClient.ToolResult(
                content = root
                    .put("ok", false)
                    .put("code", "IMAGE_DOWNLOAD_FAILED")
                    .put("message", failure.message.orEmpty().take(300))
                    .toString(),
            )
        }
    }

    private fun download(url: String, runController: AgentRunController): DownloadedImage {
        val client = AgentHttpClient.toolClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var lastFailure: Throwable? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            runController.throwIfCancelled()
            try {
                val request = Request.Builder().url(url).get().build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("图片服务返回 HTTP ${response.code}")
                    val body = response.body ?: throw IOException("图片服务没有返回内容")
                    val length = body.contentLength()
                    if (length > MAX_IMAGE_BYTES) throw IOException("图片超过 20 MiB 限制")
                    val bytes = body.bytes()
                    if (bytes.isEmpty() || bytes.size.toLong() > MAX_IMAGE_BYTES) {
                        throw IOException("图片内容为空或超过 20 MiB 限制")
                    }
                    val mimeType = body.contentType()?.toString()?.substringBefore(';')?.trim()?.lowercase()
                    if (mimeType?.startsWith("image/") != true) throw IOException("响应不是图片内容")
                    return DownloadedImage(bytes, mimeType)
                }
            } catch (failure: Throwable) {
                if (failure is AgentRunCancelledException) throw failure
                lastFailure = failure
                if (attempt + 1 < MAX_ATTEMPTS) Thread.sleep(750L)
            }
        }
        throw IOException(lastFailure?.message ?: "图片下载失败")
    }

    private fun failure(code: String, message: String) = AgentModelClient.ToolResult(
        content = JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
    )

    private data class DownloadedImage(val bytes: ByteArray, val mimeType: String)
}
