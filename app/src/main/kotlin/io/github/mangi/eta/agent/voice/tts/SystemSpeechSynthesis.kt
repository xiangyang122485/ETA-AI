package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SpeechSettings
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure

internal suspend fun speakWithSystemTts(context: Context, settings: SpeechSettings, text: String) =
    withTimeout(180_000) { suspendCancellableCoroutine { continuation ->
        var engine: TextToSpeech? = null
        var completed = false
        fun finish(error: SpeechFailure? = null) {
            if (completed || !continuation.isActive) return
            completed = true
            engine?.stop()
            engine?.shutdown()
            engine = null
            if (error == null) continuation.resume(Unit)
            else continuation.resumeWithException(error)
        }
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status != TextToSpeech.SUCCESS || !continuation.isActive || completed) {
                finish(SpeechFailure(
                    SpeechErrorCode.CONFIGURATION,
                    AppStrings.get(R.string.voice_i18n_system_tts_unavailable, "系统没有可用的朗读引擎，请改用其他播报入口"),
                ))
                return@TextToSpeech
            }
            val tts = engine ?: return@TextToSpeech
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = finish()
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finish(SpeechFailure(
                    SpeechErrorCode.AUDIO,
                    AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统朗读失败，请检查系统语音引擎"),
                ))
                override fun onError(utteranceId: String?, errorCode: Int) = finish(SpeechFailure(
                    SpeechErrorCode.AUDIO,
                    AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统朗读失败，请检查系统语音引擎"),
                ))
                override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(SpeechFailure(
                    SpeechErrorCode.AUDIO,
                    AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统朗读失败，请检查系统语音引擎"),
                ))
                override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) = Unit
            })
            tts.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            tts.setSpeechRate(settings.systemTts.speed)
            val requestedVoice = settings.systemTts.voice.trim()
            if (requestedVoice.isNotEmpty()) {
                val voice = tts.voices?.firstOrNull { it.name == requestedVoice }
                    ?: run {
                        finish(SpeechFailure(
                            SpeechErrorCode.CONFIGURATION,
                            AppStrings.get(R.string.voice_i18n_system_voice_unavailable, "所选系统音色已不可用，请重新选择"),
                        ))
                        return@TextToSpeech
                    }
                if (tts.setVoice(voice) != TextToSpeech.SUCCESS) {
                    finish(SpeechFailure(
                        SpeechErrorCode.CONFIGURATION,
                        AppStrings.get(R.string.voice_i18n_system_voice_unavailable, "所选系统音色已不可用，请重新选择"),
                    ))
                    return@TextToSpeech
                }
            }
            val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle.EMPTY, "eta-speech")
            if (result != TextToSpeech.SUCCESS) finish(SpeechFailure(
                SpeechErrorCode.AUDIO,
                AppStrings.get(R.string.voice_i18n_system_tts_failed, "系统朗读失败，请检查系统语音引擎"),
            ))
        }
        continuation.invokeOnCancellation {
            completed = true
            engine?.stop()
            engine?.shutdown()
            engine = null
        }
    }
}
