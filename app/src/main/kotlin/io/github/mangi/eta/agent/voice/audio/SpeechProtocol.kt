package io.github.mangi.eta.agent.voice.audio

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.repository.SpeechCredentialsUnavailable
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class SpeechErrorCode {
    CONFIGURATION, CREDENTIALS, PERMISSION, AUDIO, NETWORK, TIMEOUT, AUTHENTICATION,
    RATE_LIMITED, SERVER, PROTOCOL, NO_SPEECH, BACKPRESSURE, STORAGE,
}

internal class SpeechFailure(val code: SpeechErrorCode, val userMessage: String) : IOException(code.name)

internal fun Throwable.speechFailure(): SpeechFailure = when (this) {
    is SpeechFailure -> this
    is SpeechCredentialsUnavailable -> SpeechFailure(
        SpeechErrorCode.CREDENTIALS,
        AppStrings.get(R.string.voice_i18n_credentials_decrypt_failed, "语音凭据无法解密，请重新填写并保存"),
    )
    is SecurityException -> SpeechFailure(
        SpeechErrorCode.PERMISSION,
        AppStrings.get(R.string.voice_i18n_mic_permission_required, "请允许 Eta 使用麦克风"),
    )
    is kotlinx.coroutines.TimeoutCancellationException -> SpeechFailure(
        SpeechErrorCode.TIMEOUT,
        AppStrings.get(R.string.voice_i18n_service_timeout, "语音服务响应超时，请重试"),
    )
    is IOException -> SpeechFailure(
        SpeechErrorCode.NETWORK,
        AppStrings.get(R.string.voice_i18n_network_unavailable, "无法连接语音服务，请检查网络"),
    )
    else -> SpeechFailure(
        SpeechErrorCode.PROTOCOL,
        AppStrings.get(R.string.voice_i18n_service_unreadable_data, "语音服务返回了无法处理的数据"),
    )
}

internal fun validateSpeechSettings(
    settings: SpeechSettings,
    secrets: SpeechCredentials,
    synthesis: Boolean,
    hasProviderDeepSeekKey: Boolean = false,
) {
    if (!synthesis && !settings.recognitionEnabled) return
    fun required(value: String, nameResId: Int, fallbackName: String) {
        if (value.isBlank()) {
            val name = AppStrings.get(nameResId, fallbackName)
            throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(R.string.voice_i18n_config_required_field, "请先配置%1\$s", name),
            )
        }
    }
    if (synthesis) {
        // 选中插件朗读接管时，凭据与模型由插件自身设置负责；插件失败由播放控制器回退到内置播报。
        if (settings.ttsPluginKey.isNotBlank()) return
        val resolved = SpeechModelCatalog.resolveTts(settings)
        when (settings.tts) {
            TtsProvider.NONE -> throw SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(R.string.voice_i18n_config_tts_required, "请先在设置中配置语音播报"),
            )
            TtsProvider.QWEN -> {
                required(secrets.qwenTts, R.string.voice_i18n_field_qwen_tts_api_key, "千问播报 API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "语音模型")
                required(settings.qwenVoice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.qwenTts.endpoint())
            }
            TtsProvider.DOUBAO -> {
                required(secrets.doubaoTts, R.string.voice_i18n_field_doubao_tts_credentials, "豆包播报凭据")
                required(resolved.modelId, R.string.voice_i18n_field_doubao_resource_id, "资源 ID")
                required(settings.doubaoVoice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.doubaoTts.baseUrl)
                if (settings.doubaoTts.legacyAuth) {
                    required(settings.doubaoTts.appId, R.string.voice_i18n_field_doubao_app_id, "豆包 App ID")
                }
            }
            TtsProvider.GEMINI -> {
                required(secrets.geminiTts, R.string.voice_i18n_field_gemini_tts_api_key, "Gemini 播报 API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "语音模型")
                required(settings.geminiTts.voice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.geminiTts.baseUrl)
                if (settings.geminiTts.style.length > 500) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "朗读风格请控制在 500 字以内"),
                    )
                }
            }
            TtsProvider.MINIMAX -> {
                required(secrets.minimaxTts, R.string.voice_i18n_field_minimax_tts_api_key, "MiniMax 播报 API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "语音模型")
                required(settings.minimaxTts.voice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.minimaxTts.baseUrl)
                if (settings.minimaxTts.speed !in 0.5f..2f) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_minimax_speed_range, "MiniMax 语速须在 0.5～2 倍之间"),
                    )
                }
            }
            TtsProvider.MIMO -> {
                required(secrets.mimoTts, R.string.voice_i18n_field_mimo_tts_api_key, "MiMo 播报 API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "语音模型")
                required(settings.mimoTts.voice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.mimoTts.baseUrl)
                if (settings.mimoTts.style.length > 500) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "朗读风格请控制在 500 字以内"),
                    )
                }
            }
            TtsProvider.DEEPSEEK -> {
                if (!hasProviderDeepSeekKey) {
                    required(secrets.deepseekTts, R.string.voice_i18n_field_deepseek_tts_api_key, "DeepSeek 播报 API Key")
                }
                required(settings.deepseekTts.voice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.deepseekTts.baseUrl)
            }
            TtsProvider.OPENAI_COMPATIBLE -> {
                required(secrets.openaiTts, R.string.voice_i18n_field_openai_tts_api_key, "OpenAI 兼容播报 API Key")
                required(resolved.modelId, R.string.voice_i18n_field_tts_model, "语音模型")
                required(settings.openaiTts.voice, R.string.voice_i18n_field_voice, "音色")
                speechBaseUrl(settings.openaiTts.baseUrl)
                if (settings.openaiTts.speed !in 0.25f..4f) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_openai_speed_range, "语速须在 0.25～4 倍之间"),
                    )
                }
                if (settings.openaiTts.instructions.length > 500) {
                    throw SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_config_style_too_long, "朗读风格请控制在 500 字以内"),
                    )
                }
            }
            TtsProvider.SYSTEM -> validateSpeed(settings.systemTts.speed)
            TtsProvider.EDGE -> {
                edgeBaseUrl(settings.edgeTts.baseUrl)
                validateSpeed(settings.edgeTts.speed)
            }
            TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL ->
                validateLocalSpeech(settings)
        }
    } else {
        // 选中插件语音识别接管时，由插件自身设置负责模型与凭据；失败时由识别链路回退到内置服务。
        if (settings.asrPluginKey.isNotBlank()) return
        val resolved = SpeechModelCatalog.resolveAsr(settings)
        when (settings.asr) {
        AsrProvider.OPENAI_COMPATIBLE -> {
            required(secrets.openaiAsr, R.string.voice_i18n_field_openai_asr_api_key, "OpenAI 兼容识别 API Key")
            required(resolved.modelId, R.string.voice_i18n_field_asr_model, "识别模型")
            speechBaseUrl(settings.openaiAsr.baseUrl)
        }
        AsrProvider.MIMO -> {
            required(secrets.mimoAsr, R.string.voice_i18n_field_mimo_asr_api_key, "MiMo 识别 API Key")
            required(resolved.modelId, R.string.voice_i18n_field_asr_model, "识别模型")
            speechBaseUrl(settings.mimoAsr.baseUrl)
        }
        AsrProvider.SILICONFLOW -> {
            required(secrets.siliconflowAsr, R.string.voice_i18n_field_api_key, "API Key")
            speechBaseUrl(settings.siliconflowAsr.baseUrl)
        }
        AsrProvider.CLOUDFLARE -> {
            required(secrets.cloudflareToken, R.string.voice_i18n_field_api_key, "Cloudflare Token")
            required(settings.cloudflareAsr.accountId, R.string.voice_i18n_field_cloudflare_account, "Cloudflare Account ID")
            if (!Regex("[A-Za-z0-9-]{1,64}").matches(settings.cloudflareAsr.accountId)) {
                throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "Cloudflare Account ID 格式无效")
            }
            speechBaseUrl(settings.cloudflareAsr.baseUrl)
        }
        AsrProvider.GROQ -> {
            required(secrets.groqAsr, R.string.voice_i18n_field_groq_asr_api_key, "Groq API Key")
            validatedSpeechApiKey(secrets.groqAsr)
            speechBaseUrl(settings.groqAsr.baseUrl)
        }
        AsrProvider.LOCAL_SENSEVOICE, AsrProvider.LOCAL_WHISPER, AsrProvider.LOCAL_MODEL ->
            validateLocalSpeech(settings)
        AsrProvider.SYSTEM_NATIVE -> Unit
        AsrProvider.DEEPSEEK -> {
            if (!hasProviderDeepSeekKey) {
                required(secrets.deepseekAsr, R.string.voice_i18n_field_deepseek_asr_api_key, "DeepSeek 识别 API Key")
            }
            speechBaseUrl(settings.deepseekAsr.baseUrl)
        }
        AsrProvider.DOUBAO -> {
            required(secrets.doubaoAsr, R.string.voice_i18n_field_doubao_asr_credentials, "豆包识别凭据")
            required(resolved.modelId, R.string.voice_i18n_field_doubao_resource_id, "资源 ID")
            speechBaseUrl(settings.doubaoAsr.baseUrl)
            if (settings.doubaoAsr.legacyAuth) {
                required(settings.doubaoAsr.appId, R.string.voice_i18n_field_doubao_app_id, "豆包 App ID")
            }
        }
        AsrProvider.QWEN_REALTIME,
        AsrProvider.QWEN_FLASH,
        AsrProvider.QWEN_FILE,
        -> {
            required(secrets.qwenAsr, R.string.voice_i18n_field_qwen_asr_api_key, "千问识别 API Key")
            required(resolved.modelId, R.string.voice_i18n_field_asr_model, "识别模型")
            speechBaseUrl(settings.qwenAsr.endpoint())
            if (settings.asr == AsrProvider.QWEN_FILE) {
                required(settings.oss.bucket, R.string.voice_i18n_field_oss_bucket, "OSS Bucket")
                required(settings.oss.region, R.string.voice_i18n_field_oss_region, "OSS 地域")
                required(secrets.ossAccessKeyId, R.string.voice_i18n_field_oss_access_key_id, "OSS AccessKey ID")
                required(
                    secrets.ossAccessKeySecret,
                    R.string.voice_i18n_field_oss_access_key_secret,
                    "OSS AccessKey Secret",
                )
                speechBaseUrl(settings.oss.endpoint)
                if (!Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]").matches(settings.oss.bucket) ||
                    settings.oss.prefix.split('/').any { it == ".." || it == "." }
                ) throw SpeechFailure(
                    SpeechErrorCode.CONFIGURATION,
                    AppStrings.get(R.string.voice_i18n_config_oss_bucket_prefix_invalid, "请检查 OSS Bucket 和目录前缀"),
                )
            }
        }
    }
}
}

private fun validateSpeed(speed: Float) {
    if (speed !in 0.5f..2f || !speed.isFinite()) {
        throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "语速须在 0.5～2 倍之间")
    }
}

internal fun validatedSpeechApiKey(value: String): String {
    val key = value.trim()
    if (key.isEmpty() || key.length > 4096 || key.any { it.isWhitespace() || it.isISOControl() }) {
        throw SpeechFailure(
            SpeechErrorCode.CREDENTIALS,
            AppStrings.get(R.string.voice_i18n_config_api_key_invalid, "请填写有效的 API Key"),
        )
    }
    return key
}

private fun validateLocalSpeech(settings: SpeechSettings) {
    if (settings.localSpeech.threads !in 1..4) {
        throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地语音线程数须为 1～4")
    }
    validateSpeed(settings.localSpeech.ttsSpeed)
}

internal fun edgeBaseUrl(value: String): String = edgeWebSocketUrl(value).toString()

internal fun edgeWebSocketUrl(value: String): HttpUrl {
    val normalized = value.trim().replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
    val url = normalized.toHttpUrlOrNull()
    if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.fragment != null
    ) {
        throw SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            AppStrings.get(R.string.voice_i18n_config_base_url_invalid, "服务地址须为不含认证信息和查询参数的 HTTPS 地址"),
        )
    }
    return url
}

internal fun speechBaseUrl(value: String): String {
    val url = value.trim().toHttpUrlOrNull()
    if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.query != null || url.fragment != null
    ) throw SpeechFailure(
        SpeechErrorCode.CONFIGURATION,
        AppStrings.get(R.string.voice_i18n_config_base_url_invalid, "服务地址须为不含认证信息和查询参数的 HTTPS 地址"),
    )
    return url.toString().trimEnd('/')
}
