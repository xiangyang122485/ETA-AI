package io.github.mangi.eta.agent.multimodal

import org.json.JSONObject

internal enum class PluginMediaKind(val wire: String, val mimePrefix: String, val defaultAspectRatio: String, val defaultResolution: String) {
    IMAGE("image", "image/", "auto", ""),
    VIDEO("video", "video/", "16:9", "720p"),
    AUDIO("audio", "audio/", "", ""),
}

internal data class PluginMediaRequest(
    val kind: PluginMediaKind,
    val url: String,
    val prompt: String,
    val model: String,
    val backend: String,
    val aspectRatio: String,
    val resolution: String,
    val durationSeconds: Int,
    val voice: String,
    val speed: Float,
)

internal sealed interface PluginMediaRequestParse {
    data object Absent : PluginMediaRequestParse
    data class Invalid(val code: String, val message: String) : PluginMediaRequestParse
    data class Valid(val request: PluginMediaRequest) : PluginMediaRequestParse
}

/**
 * 解析插件工具返回的多模态生成请求。
 *
 * 新协议使用 `media_request`（kind=image/video/audio）；旧的 `image_request` 继续兼容，
 * 统一映射为 IMAGE，避免已有生图插件失效。
 */
internal object PluginMultimodalRequestParser {
    private const val MEDIA_REQUEST_KEY = "media_request"
    private const val LEGACY_IMAGE_REQUEST_KEY = "image_request"
    private const val MAX_URL_LENGTH = 4096

    fun parse(root: JSONObject, backend: String): PluginMediaRequestParse {
        val modern = root.optJSONObject(MEDIA_REQUEST_KEY)
        val legacy = root.optJSONObject(LEGACY_IMAGE_REQUEST_KEY)
        val body = modern ?: legacy ?: return PluginMediaRequestParse.Absent
        val kind = if (modern != null) {
            when (body.optString("kind").trim().lowercase()) {
                "image" -> PluginMediaKind.IMAGE
                "video" -> PluginMediaKind.VIDEO
                "audio" -> PluginMediaKind.AUDIO
                "" -> return PluginMediaRequestParse.Invalid("MEDIA_KIND_REQUIRED", "media_request 必须指定 kind=image/video/audio")
                else -> return PluginMediaRequestParse.Invalid("MEDIA_KIND_INVALID", "media_request.kind 仅支持 image、video、audio")
            }
        } else {
            PluginMediaKind.IMAGE
        }
        val url = body.optString("url").trim()
        if (!url.startsWith("https://", ignoreCase = true) || url.length > MAX_URL_LENGTH) {
            return PluginMediaRequestParse.Invalid("MEDIA_URL_INVALID", "媒体请求必须使用不超过 4096 字符的 HTTPS URL")
        }
        val prompt = body.optString("prompt").trim().take(1200)
        val model = body.optString("model").trim().take(200)
        val aspectRatio = body.optString("aspect_ratio").trim().take(16).ifBlank { kind.defaultAspectRatio }
        val resolution = body.optString("resolution").trim().take(16).ifBlank { kind.defaultResolution }
        val duration = when (kind) {
            PluginMediaKind.VIDEO -> body.optInt("duration", 8).coerceIn(1, 60)
            PluginMediaKind.AUDIO -> body.optInt("duration_seconds", 0).coerceIn(0, 600)
            PluginMediaKind.IMAGE -> 0
        }
        val voice = body.optString("voice").trim().take(80)
        val speed = body.optDouble("speed", 1.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.5f, 2.0f) ?: 1.0f
        return PluginMediaRequestParse.Valid(
            PluginMediaRequest(
                kind = kind,
                url = url,
                prompt = prompt,
                model = model,
                backend = backend,
                aspectRatio = aspectRatio,
                resolution = resolution,
                durationSeconds = duration,
                voice = voice,
                speed = speed,
            ),
        )
    }
}