package io.github.mangi.eta.agent.audiogen

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** 通过工具活动消息 command 字段传递的音频生成展示负载。 */
@Immutable
@Serializable
internal data class GeneratedAudioActivityPayload(
    val version: Int = VERSION,
    val mediaKind: String = "audio",
    val prompt: String = "",
    val voice: String = "",
    val speed: Float = 1.0f,
    val model: String = "",
    val backend: String = "",
    val filePath: String = "",
    val mimeType: String = "audio/mpeg",
    val bytes: Long = 0L,
    val durationSeconds: Int = 0,
    val errorMessage: String? = null,
) {
    fun encode(): String = json.encodeToString(this)

    companion object {
        const val VERSION = 1
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun decode(raw: String?): GeneratedAudioActivityPayload? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return runCatching { json.decodeFromString<GeneratedAudioActivityPayload>(trimmed) }.getOrNull()
        }

        fun initialFromArguments(argumentsJson: String): GeneratedAudioActivityPayload? =
            runCatching {
                val args = JSONObject(argumentsJson)
                GeneratedAudioActivityPayload(
                    prompt = args.optString("prompt").trim().take(400),
                    voice = args.optString("voice").trim(),
                    speed = args.optDouble("speed", 1.0).toFloat().coerceIn(0.5f, 2.0f),
                )
            }.getOrNull()
    }
}
