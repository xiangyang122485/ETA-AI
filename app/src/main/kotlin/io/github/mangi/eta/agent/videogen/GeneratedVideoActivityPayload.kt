package io.github.mangi.eta.agent.videogen

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** 通过工具活动消息 command 字段传递的视频生成展示负载。 */
@Immutable
@Serializable
internal data class GeneratedVideoActivityPayload(
    val version: Int = VERSION,
    val mediaKind: String = "video",
    val prompt: String = "",
    val aspectRatio: String = "16:9",
    val durationSeconds: Int = 8,
    val resolution: String = "720p",
    val model: String = "",
    val backend: String = "",
    val filePath: String = "",
    val mimeType: String = "video/mp4",
    val bytes: Long = 0L,
    val errorMessage: String? = null,
) {
    fun encode(): String = json.encodeToString(this)

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(raw: String?): GeneratedVideoActivityPayload? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return runCatching {
                json.decodeFromString<GeneratedVideoActivityPayload>(trimmed)
            }.getOrNull()
        }

        fun initialFromArguments(argumentsJson: String): GeneratedVideoActivityPayload? =
            runCatching {
                val args = JSONObject(argumentsJson)
                val prompt = args.optString("prompt").trim().take(400)
                val ratio = args.optString("aspect_ratio").trim().ifEmpty { "16:9" }
                val duration = args.optInt("duration", 0).let { if (it > 0) it else 8 }
                val resolution = args.optString("resolution").trim().ifEmpty { "720p" }
                GeneratedVideoActivityPayload(
                    prompt = prompt,
                    aspectRatio = ratio,
                    durationSeconds = duration,
                    resolution = resolution,
                )
            }.getOrNull()
    }
}