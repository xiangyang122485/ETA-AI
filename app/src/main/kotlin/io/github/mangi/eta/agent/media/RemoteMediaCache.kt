package io.github.mangi.eta.agent.media

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Request

/**
 * 聊天富媒体（Markdown 图片、图集卡片、视频封面）的远程资源缓存。
 *
 * 远程图片按 URL 哈希落到 `cacheDir/chat_media/`，同一张图在缩略图、图集、全屏预览与保存/分享
 * 之间共享一次下载结果；缓存目录超过上限时按最近访问时间清理。只接受 http/https 地址。
 */
internal object RemoteMediaCache {
    private const val DIR_NAME = "chat_media"
    private const val MAX_CACHE_BYTES = 180L * 1024L * 1024L
    private const val MAX_IMAGE_BYTES = 24L * 1024L * 1024L
    private val lastCleanupAt = ConcurrentHashMap<String, Long>()

    private val client by lazy {
        AgentHttpClient.client.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun isRemote(source: String): Boolean {
        val trimmed = source.trim().lowercase()
        return trimmed.startsWith("https://") || trimmed.startsWith("http://")
    }

    fun isAllowedMediaSource(source: String): Boolean {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) return false
        val lower = trimmed.lowercase()
        return lower.startsWith("https://") ||
            lower.startsWith("http://") ||
            lower.startsWith("file://") ||
            lower.startsWith("content://") ||
            lower.startsWith("data:image/") ||
            trimmed.startsWith("/")
    }

    fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, DIR_NAME).apply { mkdirs() }

    fun cachedFile(context: Context, url: String): File? = runCatching {
        val file = File(cacheDir(context), cacheKey(url))
        file.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()

    /** 下载（或命中磁盘缓存）图片字节；失败返回 null，不抛出。 */
    fun fetchImageBytes(
        context: Context,
        url: String,
        referer: String? = null,
        maxBytes: Long = MAX_IMAGE_BYTES,
    ): ByteArray? {
        val trimmed = url.trim()
        if (!isRemote(trimmed)) return null
        cachedFile(context, trimmed)?.let { return runCatching { it.readBytes() }.getOrNull() }
        return runCatching {
            val builder = Request.Builder()
                .url(trimmed)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            if (!referer.isNullOrBlank()) builder.header("Referer", referer.trim())
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val body = response.body ?: return@runCatching null
                val length = body.contentLength()
                if (length > maxBytes) return@runCatching null
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size.toLong() > maxBytes) return@runCatching null
                val target = File(cacheDir(context), cacheKey(trimmed))
                runCatching {
                    val temp = File(target.parentFile, target.name + ".tmp")
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(target)) {
                        target.writeBytes(bytes)
                        temp.delete()
                    }
                }
                cleanupIfNeeded(context)
                bytes
            }
        }.getOrNull()
    }

    /** 供视频生成下载结果等大文件使用的流式落盘，支持取消检查。 */
    fun downloadToFile(
        url: String,
        target: File,
        referer: String? = null,
        maxBytes: Long = 400L * 1024L * 1024L,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {},
    ): File {
        val trimmed = url.trim()
        require(trimmed.startsWith("https://") || trimmed.startsWith("http://")) { "不支持的下载地址" }
        target.parentFile?.mkdirs()
        val builder = Request.Builder()
            .url(trimmed)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
        if (!referer.isNullOrBlank()) builder.header("Referer", referer.trim())
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) error("下载失败：HTTP ${response.code}")
            val body = response.body ?: error("下载响应为空")
            val length = body.contentLength()
            if (length > maxBytes) error("文件超过大小限制")
            val temp = File(target.parentFile, target.name + ".part")
            var total = 0L
            body.byteStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            temp.delete()
                            error("已取消")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            temp.delete()
                            error("文件超过大小限制")
                        }
                        output.write(buffer, 0, read)
                        onProgress(total)
                    }
                }
            }
            if (total <= 0L) {
                temp.delete()
                error("下载内容为空")
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }
        return target
    }

    private fun cacheKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun cleanupIfNeeded(context: Context) {
        val dir = cacheDir(context)
        val now = System.currentTimeMillis()
        val last = lastCleanupAt[dir.absolutePath] ?: 0L
        if (now - last < 60_000L) return
        lastCleanupAt[dir.absolutePath] = now
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= MAX_CACHE_BYTES) return@forEach
            val size = file.length()
            if (file.delete()) total -= size
        }
    }
}