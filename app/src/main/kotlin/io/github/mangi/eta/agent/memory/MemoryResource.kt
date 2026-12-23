package io.github.mangi.eta.agent.memory

import java.io.File
import java.io.FileInputStream
import java.net.URI

/** 被记住的是资源本身还是指向它的地址；正文只写"为什么值得记住"。 */
internal enum class MemoryResourceType(val wire: String) {
    Image("image"),
    File("file"),
    Link("link"),
    ;

    companion object {
        fun from(wire: String): MemoryResourceType? = entries.firstOrNull { it.wire == wire }
    }
}

internal enum class MemoryArchiveSource(val wire: String) {
    User("user"),
    Agent("agent"),
    ;

    companion object {
        fun from(wire: String): MemoryArchiveSource? = entries.firstOrNull { it.wire == wire }
    }
}

/** 用户直接添加的条目立即生效；Agent 主动记下的资源先等用户确认。 */
internal enum class MemoryArchiveStatus(val wire: String) {
    Active("active"),
    Pending("pending"),
    ;

    companion object {
        fun from(wire: String): MemoryArchiveStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 一条资源记忆的索引。[locator] 对本地图片/文件是本应用私有目录里的副本路径，
 * 对链接是规范化后的 URL——原始文件被移动或删除不会让它悄悄指向别的东西。
 */
internal data class MemoryResource(
    val type: MemoryResourceType,
    val locator: String,
    val title: String,
    val mime: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
)

internal object MemoryResourcePolicy {
    const val MIN_DESCRIPTION_CHARS = 8
    const val MAX_LINK_CHARS = 2_048
    const val MAX_TITLE_CHARS = 120
    const val MAX_DISPLAY_NAME_CHARS = 80

    private val IMAGE_SIGNATURES = listOf("jpg", "png", "gif", "webp", "bmp", "tif", "heic", "avif")
    private val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff", "heic", "heif", "avif",
    )
    private val SENSITIVE_QUERY_NAMES = setOf(
        "token", "access_token", "refresh_token", "id_token", "api_key", "apikey", "key",
        "password", "passwd", "pwd", "secret", "signature", "sig", "auth", "code",
    )
    private val MIME_EXTENSIONS = mapOf(
        "application/pdf" to "pdf",
        "text/plain" to "txt",
        "text/markdown" to "md",
        "application/json" to "json",
        "application/zip" to "zip",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/gif" to "gif",
        "image/webp" to "webp",
        "image/bmp" to "bmp",
        "image/tiff" to "tif",
        "image/heic" to "heic",
        "image/heif" to "heic",
        "image/avif" to "avif",
    )

    /** 返回规范化后的 URL；凭据型参数与非法地址在这里就被挡住，不等到召回时才暴露。 */
    fun normalizeLink(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw invalid("链接为空")
        if (trimmed.length > MAX_LINK_CHARS) {
            throw invalid("链接最多 $MAX_LINK_CHARS 个字符，这次有 ${trimmed.length} 个")
        }
        if (trimmed.any(Char::isWhitespace)) throw invalid("链接里不能有空格或换行")
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw invalid("链接格式无法解析")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") throw invalid("只接受 http 或 https 链接")
        if (uri.host.isNullOrBlank()) throw invalid("链接缺少有效的主机名")
        if (uri.userInfo != null) throw invalid("链接里不能带用户名或口令")
        uri.rawQuery.orEmpty().split('&').forEach { pair ->
            val name = pair.substringBefore('=').lowercase()
            val value = pair.substringAfter('=', "")
            if (name in SENSITIVE_QUERY_NAMES && value.isNotEmpty()) {
                throw invalid("链接里的 $name 参数看起来是凭据，不能存进长期记忆")
            }
        }
        return trimmed
    }

    fun linkTitle(normalizedUrl: String): String {
        val uri = runCatching { URI(normalizedUrl) }.getOrNull()
        val host = uri?.host.orEmpty()
        val path = uri?.rawPath.orEmpty().trimEnd('/')
        val composed = (host + path).ifEmpty { normalizedUrl }
        return composed.take(MAX_TITLE_CHARS)
    }

    fun sanitizeDisplayName(raw: String, fallback: String = "资源"): String {
        val name = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return name.take(MAX_DISPLAY_NAME_CHARS).ifEmpty { fallback }
    }

    fun extensionFor(type: MemoryResourceType, mime: String?, displayName: String): String {
        if (type == MemoryResourceType.Image) {
            return IMAGE_EXTENSIONS.firstOrNull { displayName.substringAfterLast('.', "").equals(it, true) }
                ?: MIME_EXTENSIONS[mime?.lowercase()]
                ?: "img"
        }
        val fromName = displayName.substringAfterLast('.', "").lowercase()
        if (fromName.matches(Regex("[a-z0-9]{1,10}"))) return fromName
        return MIME_EXTENSIONS[mime?.lowercase()] ?: "bin"
    }

    /**
     * 按文件头判断位图格式。
     *
     * 只看扩展名或客户端给的 MIME，等于让上传方自己声明"这是图片"；把一段任意二进制存成图片，
     * 等到需要时才在 read_image 那边失败，用户已经为它付过存储与确认成本。
     */
    fun imageFormat(file: File): String? {
        val header = ByteArray(16)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)
        if (read < 4) return null
        fun byte(index: Int): Int = header[index].toInt() and 0xFF
        return when {
            byte(0) == 0xFF && byte(1) == 0xD8 && byte(2) == 0xFF -> "jpg"
            byte(0) == 0x89 && byte(1) == 0x50 && byte(2) == 0x4E && byte(3) == 0x47 -> "png"
            byte(0) == 0x47 && byte(1) == 0x49 && byte(2) == 0x46 && byte(3) == 0x38 -> "gif"
            read >= 12 && byte(0) == 0x52 && byte(1) == 0x49 && byte(2) == 0x46 && byte(3) == 0x46 &&
                byte(8) == 0x57 && byte(9) == 0x45 && byte(10) == 0x42 && byte(11) == 0x50 -> "webp"
            byte(0) == 0x42 && byte(1) == 0x4D -> "bmp"
            (byte(0) == 0x49 && byte(1) == 0x49 && byte(2) == 0x2A && byte(3) == 0x00) ||
                (byte(0) == 0x4D && byte(1) == 0x4D && byte(2) == 0x00 && byte(3) == 0x2A) -> "tif"
            read >= 12 && byte(4) == 0x66 && byte(5) == 0x74 && byte(6) == 0x79 && byte(7) == 0x70 -> {
                val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase()
                if (brand == "avif") "avif" else "heic"
            }
            else -> null
        }
    }

    fun isKnownImageFormat(format: String): Boolean = format in IMAGE_SIGNATURES

    fun sensitiveError(): MemoryArchiveException = invalid("内容里出现了凭据或验证码形态的文本")

    private fun invalid(message: String): MemoryArchiveException =
        MemoryArchiveException("MEMORY_RESOURCE_INVALID", message)
}
