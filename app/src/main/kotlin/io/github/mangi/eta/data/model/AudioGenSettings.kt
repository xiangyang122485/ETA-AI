package io.github.mangi.eta.data.model

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import kotlinx.serialization.Serializable

/** 语音 / 音频生成后端；与图片、视频设置并列保存在“多模态生成”中。 */
@Serializable
internal enum class AudioGenBackend(
    val wireValue: String,
    @StringRes val displayNameRes: Int,
    private val fallbackDisplayName: String,
) {
    OPENAI_COMPATIBLE("openai_compatible", R.string.audiogen_backend_openai, "OpenAI 兼容语音接口"),
    GEMINI("gemini", R.string.audiogen_backend_gemini, "Google Gemini TTS"),
    SILICONFLOW("siliconflow", R.string.audiogen_backend_siliconflow, "SiliconFlow 语音合成");

    val displayName: String
        get() = AppStrings.get(displayNameRes, fallbackDisplayName)

    companion object {
        fun fromWireValue(value: String?): AudioGenBackend =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: OPENAI_COMPATIBLE
    }
}

@Serializable
internal data class AudioGenProviderConfig(
    val model: String = "",
    val baseUrl: String = "",
)

@Serializable
internal data class AudioGenSettings(
    val enabled: Boolean = false,
    val backend: AudioGenBackend = AudioGenBackend.OPENAI_COMPATIBLE,
    /** 非空时由对应插件服务商接管；为空表示使用内置 `backend` 通道。 */
    val providerId: String = "",
    val defaultVoice: String = "alloy",
    val defaultSpeed: Float = 1.0f,
    val openAi: AudioGenProviderConfig = AudioGenProviderConfig(
        model = "gpt-4o-mini-tts",
        baseUrl = "https://api.openai.com/v1",
    ),
    val gemini: AudioGenProviderConfig = AudioGenProviderConfig(
        model = "gemini-2.5-flash-preview-tts",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta",
    ),
    val siliconFlow: AudioGenProviderConfig = AudioGenProviderConfig(
        model = "FunAudioLLM/CosyVoice2-0.5B",
        baseUrl = "https://api.siliconflow.cn/v1",
    ),
) {
    fun provider(backend: AudioGenBackend): AudioGenProviderConfig = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> openAi
        AudioGenBackend.GEMINI -> gemini
        AudioGenBackend.SILICONFLOW -> siliconFlow
    }

    fun withProvider(backend: AudioGenBackend, config: AudioGenProviderConfig): AudioGenSettings = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> copy(openAi = config)
        AudioGenBackend.GEMINI -> copy(gemini = config)
        AudioGenBackend.SILICONFLOW -> copy(siliconFlow = config)
    }

    companion object {
        val DEFAULT_PROVIDER_CONFIGS: Map<AudioGenBackend, AudioGenProviderConfig> = AudioGenBackend.entries
            .associateWith { AudioGenSettings().provider(it) }
    }
}

@Serializable
internal data class AudioGenCredentials(
    val openAiApiKey: String = "",
    val geminiApiKey: String = "",
    val siliconFlowApiKey: String = "",
) {
    fun apiKey(backend: AudioGenBackend): String = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> openAiApiKey
        AudioGenBackend.GEMINI -> geminiApiKey
        AudioGenBackend.SILICONFLOW -> siliconFlowApiKey
    }.trim()

    fun withApiKey(backend: AudioGenBackend, value: String): AudioGenCredentials = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> copy(openAiApiKey = value)
        AudioGenBackend.GEMINI -> copy(geminiApiKey = value)
        AudioGenBackend.SILICONFLOW -> copy(siliconFlowApiKey = value)
    }

    override fun toString(): String = "AudioGenCredentials(redacted)"
}

internal data class AudioGenModelPreset(
    val id: String,
    @StringRes val noteRes: Int,
    val fallbackNote: String,
)

internal object AudioGenModelPresets {
    val OPENAI_COMPATIBLE: List<AudioGenModelPreset> = listOf(
        AudioGenModelPreset("gpt-4o-mini-tts", R.string.audiogen_preset_note_gpt_4o_mini_tts, "gpt-4o-mini-tts · 自然表达"),
        AudioGenModelPreset("tts-1", R.string.audiogen_preset_note_tts_1, "tts-1 · 低延迟"),
        AudioGenModelPreset("tts-1-hd", R.string.audiogen_preset_note_tts_1_hd, "tts-1-hd · 高音质"),
    )
    val GEMINI: List<AudioGenModelPreset> = listOf(
        AudioGenModelPreset("gemini-2.5-flash-preview-tts", R.string.audiogen_preset_note_gemini_flash_tts, "Gemini 2.5 Flash TTS · 多音色"),
        AudioGenModelPreset("gemini-2.5-pro-preview-tts", R.string.audiogen_preset_note_gemini_pro_tts, "Gemini 2.5 Pro TTS · 高表现力"),
    )
    val SILICONFLOW: List<AudioGenModelPreset> = listOf(
        AudioGenModelPreset("FunAudioLLM/CosyVoice2-0.5B", R.string.audiogen_preset_note_cosyvoice, "CosyVoice2 · 中文自然"),
        AudioGenModelPreset("IndexTeam/IndexTTS-2", R.string.audiogen_preset_note_indextts, "IndexTTS-2 · 情绪细腻"),
    )

    fun forBackend(backend: AudioGenBackend): List<AudioGenModelPreset> = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> OPENAI_COMPATIBLE
        AudioGenBackend.GEMINI -> GEMINI
        AudioGenBackend.SILICONFLOW -> SILICONFLOW
    }
}

internal fun audioGenVoiceOptions(backend: AudioGenBackend): List<String> = when (backend) {
    AudioGenBackend.OPENAI_COMPATIBLE -> listOf("alloy", "ash", "coral", "echo", "fable", "nova", "onyx", "sage", "shimmer")
    AudioGenBackend.GEMINI -> listOf("Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Zephyr")
    AudioGenBackend.SILICONFLOW -> listOf("FunAudioLLM/CosyVoice2-0.5B:anna", "FunAudioLLM/CosyVoice2-0.5B:alex", "FunAudioLLM/CosyVoice2-0.5B:bella")
}
