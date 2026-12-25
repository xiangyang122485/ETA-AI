package io.github.mangi.eta.agent.multimodal

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.File
import java.io.IOException
import okhttp3.Request

internal data class DownloadedMedia(val file: File, val mimeType: String)

/**
 * 宿主中介的媒体下载器：仅允许 HTTPS、不跟随重定向、严格匹配 MIME 前缀并限制大小。
 * 插件工具结果桥与插件服务商共用同一套安全下载与落盘规则。
 */
internal object PluginMediaDownloader {
    private const val MAX_ATTEMPTS = 3
    private const val MAX_IMAGE_BYTES = 20L * 1024L * 1024L
    private const val MAX_VIDEO_BYTES = 200L * 1024L * 1024L
    private const val MAX_AUDIO_BYTES = 50L * 1024L * 1024L

    fun download(
        kind: PluginMediaKind,
        url: String,
        context: Context,
        runController: AgentRunController,
    ): DownloadedMedia {
        val limit = when (kind) {
            PluginMediaKind.IMAGE -> MAX_IMAGE_BYTES
            PluginMediaKind.VIDEO -> MAX_VIDEO_BYTES
            PluginMediaKind.AUDIO -> MAX_AUDIO_BYTES
        }
        val client = AgentHttpClient.toolClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var lastFailure: Throwable? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            runController.throwIfCancelled()
            var tempFile: File? = null
            try {
                val call = client.newCall(Request.Builder().url(url).get().build())
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("媒体服务返回 HTTP ${response.code}")
                    val body = response.body ?: throw IOException("媒体服务没有返回内容")
                    val length = body.contentLength()
                    if (length > limit) throw IOException("媒体内容超过 ${limit / (1024 * 1024)} MiB 限制")
                    val mimeType = body.contentType()?.toString()?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    if (!mimeType.startsWith(kind.mimePrefix)) {
                        throw IOException("响应不是 ${kind.mimePrefix}* 媒体内容")
                    }
                    val targetFile = File.createTempFile("eta_plugin_media_", ".part", context.cacheDir)
                    tempFile = targetFile
                    var total = 0L
                    body.byteStream().use { input ->
                        targetFile.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                runController.throwIfCancelled()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > limit) throw IOException("媒体内容超过 ${limit / (1024 * 1024)} MiB 限制")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    if (total <= 0L) throw IOException("媒体内容为空")
                    return DownloadedMedia(targetFile, mimeType)
                }
            } catch (cancelled: AgentRunCancelledException) {
                runCatching { tempFile?.delete() }
                throw cancelled
            } catch (failure: Throwable) {
                runCatching { tempFile?.delete() }
                lastFailure = failure
                if (attempt + 1 < MAX_ATTEMPTS) Thread.sleep(750L)
            }
        }
        throw IOException(lastFailure?.message ?: "媒体下载失败")
    }
}
