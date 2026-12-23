package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechHttp
import io.github.mangi.eta.agent.voice.audio.speechBaseUrl
import io.github.mangi.eta.agent.voice.audio.validatedSpeechApiKey

internal suspend fun recognizeFreeCloudSpeech(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    wav: ByteArray,
    onProgress: (String) -> Unit,
): String = withContext(Dispatchers.IO) {
    onProgress(AppStrings.get(R.string.voice_i18n_progress_uploading_audio, "正在上传录音"))
    when (settings.asr) {
        AsrProvider.SILICONFLOW -> recognizeSiliconFlow(settings, credentials.siliconflowAsr, wav)
        AsrProvider.CLOUDFLARE -> recognizeCloudflare(settings, credentials.cloudflareToken, wav)
        AsrProvider.GROQ -> recognizeGroq(settings, credentials.groqAsr, wav)
        else -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "当前设置不是免费云端识别服务")
    }
}

internal fun siliconFlowAsrRequest(settings: SpeechSettings, key: String, wav: ByteArray): Request {
    val body = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
        .addFormDataPart("model", settings.siliconflowAsr.model.apiId)
        .build()
    return Request.Builder()
        .url(speechBaseUrl(settings.siliconflowAsr.baseUrl) + "/audio/transcriptions")
        .header("Authorization", "Bearer ${key.trim()}")
        .post(body)
        .build()
}

internal fun cloudflareAsrRequest(settings: SpeechSettings, token: String, wav: ByteArray): Request {
    val base = speechBaseUrl(settings.cloudflareAsr.baseUrl)
    val account = settings.cloudflareAsr.accountId
    return Request.Builder()
        .url("$base/accounts/$account/ai/models/${settings.cloudflareAsr.model.apiId}")
        .header("Authorization", "Bearer ${token.trim()}")
        .header("Content-Type", "audio/wav")
        .header("X-Request-Id", UUID.randomUUID().toString())
        .post(wav.toRequestBody("audio/wav".toMediaType()))
        .build()
}

internal fun groqAsrRequest(settings: SpeechSettings, key: String, wav: ByteArray): Request {
    val body = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
        .addFormDataPart("model", settings.groqAsr.model.apiId)
        .build()
    return Request.Builder()
        .url(speechBaseUrl(settings.groqAsr.baseUrl) + "/audio/transcriptions")
        .header("Authorization", "Bearer ${validatedSpeechApiKey(key)}")
        .post(body)
        .build()
}

private suspend fun recognizeSiliconFlow(settings: SpeechSettings, key: String, wav: ByteArray): String {
    return SpeechHttp.json(siliconFlowAsrRequest(settings, key, wav)).getString("text").trim()
}

private suspend fun recognizeCloudflare(settings: SpeechSettings, token: String, wav: ByteArray): String {
    val response = SpeechHttp.json(cloudflareAsrRequest(settings, token, wav))
    return response.getJSONObject("result").getString("text").trim()
}

private suspend fun recognizeGroq(settings: SpeechSettings, key: String, wav: ByteArray): String {
    return groqAsrTranscript(SpeechHttp.json(groqAsrRequest(settings, key, wav)))
}

internal fun groqAsrTranscript(response: JSONObject): String {
    if (response.has("error")) {
        throw SpeechFailure(
            SpeechErrorCode.SERVER,
            AppStrings.get(R.string.voice_i18n_groq_transcription_failed, "Groq 识别失败，请稍后重试"),
        )
    }
    val text = response.opt("text") as? String ?: throw SpeechFailure(
        SpeechErrorCode.PROTOCOL,
        AppStrings.get(R.string.voice_i18n_service_unreadable_data, "语音服务返回了无法处理的数据"),
    )
    return text.trim()
}
