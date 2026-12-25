package io.github.mangi.eta.data.model

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import kotlinx.serialization.Serializable

@Serializable
internal enum class VideoGenBackend(
    val wireValue: String,
    @StringRes val displayNameRes: Int,
    private val fallbackDisplayName: String,
) {
    GEMINI_VEO("gemini_veo", R.string.videogen_backend_veo, "Google Gemini · Veo"),
    OPENAI_COMPATIBLE("openai_compatible", R.string.videogen_backend_openai, "OpenAI Sora / 兼容接口"),
    DOUBAO_ARK("doubao_ark", R.string.videogen_backend_doubao, "火山方舟 · 豆包 Seedance"),
    KLING("kling", R.string.videogen_backend_kling, "快手可灵 Kling"),
    ALIYUN_BAILIAN_WAN("aliyun_bailian_wan", R.string.videogen_backend_wan, "阿里云百炼 · 通义万相");

    val displayName: String
        get() = AppStrings.get(displayNameRes, fallbackDisplayName)

    companion object {
        fun fromWireValue(value: String?): VideoGenBackend =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: GEMINI_VEO
    }
}

@Serializable
internal data class VideoGenProviderConfig(
    val model: String = "",
    val baseUrl: String = "",
)

@Serializable
internal data class VideoGenSettings(
    val enabled: Boolean = false,
    val backend: VideoGenBackend = VideoGenBackend.GEMINI_VEO,
    /** 非空时由对应插件服务商接管；为空表示使用内置 `backend` 通道。 */
    val providerId: String = "",
    val defaultAspectRatio: ImageGenAspectRatio = ImageGenAspectRatio.RATIO_16_9,
    val defaultDurationSeconds: Int = 8,
    val defaultResolution: String = "720p",
    val veo: VideoGenProviderConfig = VideoGenProviderConfig(
        model = "veo-3.1-generate-preview",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta",
    ),
    val openAi: VideoGenProviderConfig = VideoGenProviderConfig(
        model = "sora-2",
        baseUrl = "https://api.openai.com/v1",
    ),
    val doubao: VideoGenProviderConfig = VideoGenProviderConfig(
        model = "doubao-seedance-2-0-260128",
        baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
    ),
    val kling: VideoGenProviderConfig = VideoGenProviderConfig(
        model = "kling-video-v3",
        baseUrl = "https://api-beijing.klingai.com",
    ),
    val wan: VideoGenProviderConfig = VideoGenProviderConfig(
        model = "wan2.6-t2v",
        baseUrl = "https://dashscope.aliyuncs.com",
    ),
) {
    fun provider(backend: VideoGenBackend): VideoGenProviderConfig = when (backend) {
        VideoGenBackend.GEMINI_VEO -> veo
        VideoGenBackend.OPENAI_COMPATIBLE -> openAi
        VideoGenBackend.DOUBAO_ARK -> doubao
        VideoGenBackend.KLING -> kling
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> wan
    }

    fun withProvider(backend: VideoGenBackend, config: VideoGenProviderConfig): VideoGenSettings = when (backend) {
        VideoGenBackend.GEMINI_VEO -> copy(veo = config)
        VideoGenBackend.OPENAI_COMPATIBLE -> copy(openAi = config)
        VideoGenBackend.DOUBAO_ARK -> copy(doubao = config)
        VideoGenBackend.KLING -> copy(kling = config)
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> copy(wan = config)
    }

    companion object {
        val DEFAULT_PROVIDER_CONFIGS: Map<VideoGenBackend, VideoGenProviderConfig> = VideoGenBackend.entries
            .associateWith { VideoGenSettings().provider(it) }
    }
}

/** 独立凭据不随普通设置写入明文 DataStore，统一使用 AndroidKeyStore AES-GCM 加密。 */
@Serializable
internal data class VideoGenCredentials(
    val veoApiKey: String = "",
    val openAiApiKey: String = "",
    val doubaoApiKey: String = "",
    val klingApiKey: String = "",
    val wanApiKey: String = "",
) {
    fun apiKey(backend: VideoGenBackend): String = when (backend) {
        VideoGenBackend.GEMINI_VEO -> veoApiKey
        VideoGenBackend.OPENAI_COMPATIBLE -> openAiApiKey
        VideoGenBackend.DOUBAO_ARK -> doubaoApiKey
        VideoGenBackend.KLING -> klingApiKey
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> wanApiKey
    }.trim()

    fun withApiKey(backend: VideoGenBackend, value: String): VideoGenCredentials = when (backend) {
        VideoGenBackend.GEMINI_VEO -> copy(veoApiKey = value)
        VideoGenBackend.OPENAI_COMPATIBLE -> copy(openAiApiKey = value)
        VideoGenBackend.DOUBAO_ARK -> copy(doubaoApiKey = value)
        VideoGenBackend.KLING -> copy(klingApiKey = value)
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> copy(wanApiKey = value)
    }

    override fun toString(): String = "VideoGenCredentials(redacted)"
}

internal data class VideoGenModelPreset(
    val id: String,
    val noteRes: Int,
    val fallbackNote: String,
)

internal object VideoGenModelPresets {
    val GEMINI_VEO: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset("veo-3.1-generate-preview", R.string.videogen_preset_note_veo_3_1, "Veo 3.1 · 原生音频与 4/6/8 秒"),
        VideoGenModelPreset("veo-3.1-fast-generate-preview", R.string.videogen_preset_note_veo_3_1_fast, "Veo 3.1 Fast · 更快出片"),
        VideoGenModelPreset("veo-3.0-generate-001", R.string.videogen_preset_note_veo_3_0, "Veo 3.0 · 稳定通用"),
    )

    val OPENAI_COMPATIBLE: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset("sora-2", R.string.videogen_preset_note_sora_2, "Sora 2 · 支持 16:9 / 9:16"),
        VideoGenModelPreset("sora-2-pro", R.string.videogen_preset_note_sora_2_pro, "Sora 2 Pro · 更高画质"),
    )

    val DOUBAO_ARK: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset("doubao-seedance-2-0-260128", R.string.videogen_preset_note_seedance_2_0, "Seedance 2.0 · 主力推荐"),
        VideoGenModelPreset("seedance-2.5", R.string.videogen_preset_note_seedance_2_5, "Seedance 2.5 · 最新一代"),
        VideoGenModelPreset("doubao-seedance-1-0-pro-250528", R.string.videogen_preset_note_seedance_1_0, "Seedance 1.0 Pro · 经典稳定"),
    )

    val KLING: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset("kling-video-v3", R.string.videogen_preset_note_kling_v3, "可灵 Video v3 · 最新"),
        VideoGenModelPreset("kling-v2-6", R.string.videogen_preset_note_kling_v2_6, "可灵 v2.6 · 5/10 秒"),
    )

    val ALIYUN_BAILIAN_WAN: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset("wan2.6-t2v", R.string.videogen_preset_note_wan_2_6, "通义万相 2.6 · 文生视频"),
        VideoGenModelPreset("wan2.5-t2v-preview", R.string.videogen_preset_note_wan_2_5, "通义万相 2.5 · 稳定通用"),
    )

    fun forBackend(backend: VideoGenBackend): List<VideoGenModelPreset> = when (backend) {
        VideoGenBackend.GEMINI_VEO -> GEMINI_VEO
        VideoGenBackend.OPENAI_COMPATIBLE -> OPENAI_COMPATIBLE
        VideoGenBackend.DOUBAO_ARK -> DOUBAO_ARK
        VideoGenBackend.KLING -> KLING
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> ALIYUN_BAILIAN_WAN
    }
}

internal fun videoGenDurationOptions(backend: VideoGenBackend): List<Int> = when (backend) {
    VideoGenBackend.GEMINI_VEO -> listOf(4, 6, 8)
    VideoGenBackend.OPENAI_COMPATIBLE -> listOf(4, 8, 12)
    VideoGenBackend.DOUBAO_ARK -> listOf(5, 10)
    VideoGenBackend.KLING -> listOf(5, 10)
    VideoGenBackend.ALIYUN_BAILIAN_WAN -> listOf(2, 5, 8, 10)
}

internal val videoGenAspectRatioOptions: List<ImageGenAspectRatio> = listOf(
    ImageGenAspectRatio.RATIO_16_9,
    ImageGenAspectRatio.RATIO_9_16,
    ImageGenAspectRatio.RATIO_1_1,
    ImageGenAspectRatio.RATIO_4_3,
    ImageGenAspectRatio.RATIO_3_4,
)