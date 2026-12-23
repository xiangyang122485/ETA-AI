package io.github.mangi.eta.agent.browser

import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 下载落点的名字与扩展名。页面给的 `content-disposition` 可以带路径分隔符，
 * 这里只留下一个安全的文件名；目录永远由宿主决定。
 */
internal object BrowserDownloadNames {
    private val MIME_EXTENSIONS = mapOf(
        "audio/aac" to "aac",
        "audio/flac" to "flac",
        "audio/mp4" to "m4a",
        "audio/mpeg" to "mp3",
        "audio/ogg" to "ogg",
        "audio/opus" to "opus",
        "audio/wav" to "wav",
        "audio/webm" to "webm",
        "audio/x-m4a" to "m4a",
        "audio/x-wav" to "wav",
        "application/vnd.apple.mpegurl" to "m3u8",
        "application/x-mpegurl" to "m3u8",
        "application/dash+xml" to "mpd",
        "video/mp2t" to "ts",
        "video/mp4" to "mp4",
        "video/quicktime" to "mov",
        "video/webm" to "webm",
        "video/x-matroska" to "mkv",
        "video/x-msvideo" to "avi",
    )

    fun sanitize(raw: String?, fallback: String = "download"): String {
        val cleaned = raw.orEmpty()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("[^\\p{L}\\p{N}._ \\-()]"), "_")
            .replace(Regex("_{2,}"), "_")
            .trim()
            .trim('.')
            .take(96)
        return cleaned.ifBlank { fallback }
    }

    fun withExtension(rawName: String?, mimeType: String?): String {
        val name = sanitize(rawName)
        if (name.lastIndexOf('.') > 0) return name
        val extension = extensionFor(mimeType) ?: return name
        return "$name.$extension"
    }

    fun extensionFor(mimeType: String?): String? {
        val value = mimeType.orEmpty().substringBefore(';').trim().lowercase()
        if (value.isEmpty()) return null
        MIME_EXTENSIONS[value]?.let { return it }
        if (value.startsWith("audio/")) return "m4a"
        if (value.startsWith("video/")) return "mp4"
        return null
    }

    /** 合并出来的文件：容器扩展名跟着实际 MIME 走，页面给错名字也不影响播放。 */
    fun mediaFileName(rawName: String?, mimeType: String, fallbackExtension: String): String {
        val stem = sanitize(stripContainer(rawName.orEmpty())).trimEnd('.').take(90)
        val extension = extensionFor(mimeType) ?: fallbackExtension
        return sanitize("$stem.$extension")
    }

    private fun stripContainer(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return name
        return if (name.substring(dot + 1).lowercase() in CONTAINER_EXTENSIONS) name.substring(0, dot) else name
    }

    fun fromUrl(rawUrl: String?): String? {
        val value = rawUrl.orEmpty().trim()
        if (value.isEmpty() || value.startsWith("blob:", ignoreCase = true)) return null
        val path = runCatching { URI(value).path }.getOrNull().orEmpty()
        val last = path.substringAfterLast('/')
        if (last.isBlank()) return null
        return runCatching { URLDecoder.decode(last, StandardCharsets.UTF_8.name()) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /** 同名时补 ` (1)`、` (2)`；只检查宿主自己的目录，不碰页面给的路径。 */
    fun unique(directory: File, name: String): String {
        val safe = sanitize(name)
        val candidate = File(directory, safe)
        if (!candidate.exists()) return safe
        val dot = safe.lastIndexOf('.')
        val base = if (dot > 0) safe.substring(0, dot) else safe
        val extension = if (dot > 0) safe.substring(dot) else ""
        for (index in 1..999) {
            val next = "$base ($index)$extension"
            if (!File(directory, next).exists()) return next
        }
        return "$base-${System.currentTimeMillis()}$extension"
    }

    private val CONTAINER_EXTENSIONS = setOf(
        "m3u8", "mpd", "mp4", "m4v", "m4s", "ts", "webm", "mkv", "mov", "m4a", "mp3", "aac", "flac", "ogg", "wav",
    )
}
