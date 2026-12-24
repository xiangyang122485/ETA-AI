package io.github.mangi.eta.agent.audiogen

import android.util.Base64
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.repository.AudioGenRuntimeConfig
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal data class AudioGenRequest(
    val prompt: String,
    val voice: String = "",
    val speed: Float = 1.0f,
)

internal data class AudioGenOutput(
    val tempFile: File,
    val mimeType: String = "audio/mpeg",
    val durationSeconds: Int = 0,
)

internal class AudioGenException(
    val code: String,
    override val message: String,
    val httpCode: Int? = null,
) : RuntimeException(message)

/** 多后端语音 / 音频生成：文本转语音，下载或解码成可直接播放的本地音频文件。 */
internal object AudioGenClient {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val MAX_JSON_BYTES = 2 * 1024 * 1024
    private const val MAX_AUDIO_BYTES = 120L * 1024L * 1024L

    private val client: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun generate(
        config: AudioGenRuntimeConfig,
        request: AudioGenRequest,
        cacheDir: File,
        runController: AgentRunController? = null,
    ): AudioGenOutput {
        runController?.throwIfCancelled()
        if (!config.enabled) throw AudioGenException("AUDIO_GEN_DISABLED", "多模态生成的音频生成尚未启用，请前往「设置 → 多模态生成」开启")
        if (config.apiKey.isBlank()) throw AudioGenException("AUDIO_GEN_MISSING_API_KEY", "音频生成尚未配置 API Key，请前往「设置 → 多模态生成」填写")
        if (config.model.isBlank()) throw AudioGenException("AUDIO_GEN_MISSING_MODEL", "未配置音频模型 ID")
        ImageGenSettingsRepository.validateEndpointUrl(config.baseUrl)?.let { error ->
            throw AudioGenException("AUDIO_GEN_INVALID_URL", error)
        }
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) throw AudioGenException("AUDIO_GEN_EMPTY_PROMPT", "音频生成提示词不能为空")
        val voice = request.voice.trim().ifEmpty { config.defaultVoice }
        val speed = request.speed.takeIf { it > 0f }?.coerceIn(0.5f, 2.0f) ?: config.defaultSpeed
        cacheDir.mkdirs()
        return when (config.backend) {
            AudioGenBackend.OPENAI_COMPATIBLE, AudioGenBackend.SILICONFLOW ->
                generateOpenAiSpeech(config, prompt, voice, speed, cacheDir, runController)
            AudioGenBackend.GEMINI ->
                generateGeminiSpeech(config, prompt, voice, cacheDir, runController)
        }
    }

    private fun generateOpenAiSpeech(
        config: AudioGenRuntimeConfig,
        prompt: String,
        voice: String,
        speed: Float,
        cacheDir: File,
        runController: AgentRunController?,
    ): AudioGenOutput {
        val body = JSONObject()
            .put("model", config.model)
            .put("input", prompt)
            .put("voice", voice)
            .put("response_format", "mp3")
            .put("speed", speed.toDouble())
        val request = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/audio/speech")
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", "audio/mpeg, audio/wav, application/octet-stream")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runController?.throwIfCancelled()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw AudioGenException("AUDIO_GEN_HTTP_${response.code}", readableError(response), response.code)
            }
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            val mime = when {
                contentType.contains("wav") -> "audio/wav"
                contentType.contains("ogg") -> "audio/ogg"
                contentType.contains("mpeg") || contentType.contains("mp3") -> "audio/mpeg"
                else -> "audio/mpeg"
            }
            val extension = when (mime) {
                "audio/wav" -> "wav"
                "audio/ogg" -> "ogg"
                else -> "mp3"
            }
            val target = File(cacheDir, "audio_${System.currentTimeMillis()}.$extension")
            try {
                val bytes = streamToFile(response, target, runController)
                if (bytes <= 0L) throw AudioGenException("AUDIO_GEN_EMPTY_RESPONSE", "音频接口返回了空文件")
                return AudioGenOutput(tempFile = target, mimeType = mime)
            } catch (error: Exception) {
                target.delete()
                throw error
            }
        }
    }

    private fun generateGeminiSpeech(
        config: AudioGenRuntimeConfig,
        prompt: String,
        voice: String,
        cacheDir: File,
        runController: AgentRunController?,
    ): AudioGenOutput {
        val body = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))),
            ))
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voice),
                            ),
                        ),
                    ),
            )
        val request = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/models/${config.model}:generateContent")
            .header("x-goog-api-key", config.apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        runController?.throwIfCancelled()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw AudioGenException("AUDIO_GEN_HTTP_${response.code}", readableError(response), response.code)
            }
            val raw = readBounded(response, MAX_JSON_BYTES.toLong())?.toString(Charsets.UTF_8)
                ?: throw AudioGenException("AUDIO_GEN_BAD_RESPONSE", "音频接口返回内容过大")
            val json = runCatching { JSONObject(raw) }.getOrNull()
                ?: throw AudioGenException("AUDIO_GEN_BAD_RESPONSE", "音频接口返回了无法解析的 JSON")
            val parts = json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            var inlineData: JSONObject? = null
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val data = parts.optJSONObject(i)?.optJSONObject("inlineData")
                    if (data != null && data.optString("data").isNotBlank()) {
                        inlineData = data
                        break
                    }
                }
            }
            val encoded = inlineData?.optString("data").orEmpty()
            if (encoded.isBlank()) throw AudioGenException("AUDIO_GEN_BAD_RESPONSE", "模型没有返回音频数据")
            val pcm = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                ?: throw AudioGenException("AUDIO_GEN_BAD_RESPONSE", "音频数据 Base64 无效")
            val mime = inlineData?.optString("mimeType").orEmpty().lowercase()
            val target = File(cacheDir, "audio_${System.currentTimeMillis()}.wav")
            val bytes = if (mime.contains("wav") || mime.startsWith("audio/x-wav")) {
                target.writeBytes(pcm); pcm.size.toLong()
            } else {
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 24_000
                val wav = wrapPcmAsWav(pcm, sampleRate = rate, channels = 1, bitsPerSample = 16)
                target.writeBytes(wav); wav.size.toLong()
            }
            if (bytes <= 0L) {
                target.delete()
                throw AudioGenException("AUDIO_GEN_EMPTY_RESPONSE", "模型返回了空音频")
            }
            val durationSeconds = (pcm.size / (24_000 * 2)).coerceAtLeast(0)
            return AudioGenOutput(tempFile = target, mimeType = "audio/wav", durationSeconds = durationSeconds)
        }
    }

    private fun streamToFile(response: Response, target: File, runController: AgentRunController?): Long {
        val body = response.body ?: throw AudioGenException("AUDIO_GEN_BAD_RESPONSE", "音频接口没有响应体")
        var total = 0L
        body.byteStream().use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    runController?.throwIfCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_AUDIO_BYTES) throw AudioGenException("AUDIO_GEN_TOO_LARGE", "音频文件超过大小上限")
                    output.write(buffer, 0, read)
                }
            }
        }
        return total
    }

    private fun readBounded(response: Response, maxBytes: Long): ByteArray? {
        val body = response.body ?: return null
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size().toLong() + read > maxBytes) return null
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun readableError(response: Response): String {
        val raw = runCatching { readBounded(response, MAX_JSON_BYTES.toLong())?.toString(Charsets.UTF_8) }.getOrNull().orEmpty()
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        val message = parsed?.optJSONObject("error")?.optString("message")?.trim()
            ?: parsed?.optString("message")?.trim()
            ?: raw.trim().take(240)
        return message.ifEmpty { "音频接口请求失败（HTTP ${response.code}）" }.take(400)
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val dataSize = pcm.size
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }
        return header.array() + pcm
    }
}
