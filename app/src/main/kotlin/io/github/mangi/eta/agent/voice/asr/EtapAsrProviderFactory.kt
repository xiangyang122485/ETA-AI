package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.plugin.AsrProviderContribution
import io.github.mangi.eta.plugin.PluginAsrProvider
import io.github.mangi.eta.plugin.PluginAsrRequest
import java.util.Locale
import org.json.JSONObject

/** Host-owned adapter of an ETAP ASR script; the audio handle is issued per invocation. */
internal object EtapAsrProviderFactory {
    fun contribution(
        id: String,
        name: String,
        script: String,
        execute: (script: String, argumentsJson: String, audio: ByteArray, isCancelled: () -> Boolean) -> String,
    ): AsrProviderContribution {
        require(script.isNotBlank()) { "ETAP_ASR_SCRIPT_EMPTY" }
        return AsrProviderContribution(
            id = id,
            name = name,
            provider = PluginAsrProvider { request, isCancelled ->
                transcribe(script, request, execute, isCancelled)
            },
        )
    }

    private fun transcribe(
        script: String,
        request: PluginAsrRequest,
        execute: (String, String, ByteArray, () -> Boolean) -> String,
        isCancelled: () -> Boolean,
    ): String {
        val metadata = JSONObject()
            .put("mimeType", request.mimeType)
            .put("sampleRate", 16_000)
            .put("channels", 1)
            .put("bitsPerSample", 16)
        val arguments = JSONObject()
            .put("audio", metadata)
            .put("language", request.language.take(32))
            .put("locale", Locale.getDefault().toLanguageTag())
        val raw = execute(script, arguments.toString(), request.audio, isCancelled)
        val response = runCatching { JSONObject(raw) }.getOrElse {
            throw SpeechFailure(SpeechErrorCode.PROTOCOL, "插件语音识别返回了无法解析的数据")
        }
        if (!response.optBoolean("ok", false)) {
            val message = response.optString("message").trim().take(240)
            throw SpeechFailure(
                SpeechErrorCode.PROTOCOL,
                message.ifBlank { "插件语音识别失败" },
            )
        }
        val text = response.optString("text").trim()
        if (text.isEmpty()) {
            throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "插件没有返回识别文本")
        }
        if (text.length > 50_000) {
            throw SpeechFailure(SpeechErrorCode.PROTOCOL, "插件返回的识别文本过长")
        }
        return text
    }
}
