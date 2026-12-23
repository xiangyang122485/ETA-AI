package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.SpeechSettings
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.core.AndroidAgentLogger

internal suspend fun recognizeSystemSpeech(
    context: Context,
    settings: SpeechSettings,
    holdToTalk: Boolean,
    onPreview: (String) -> Unit,
    registerFinish: ((() -> Unit) -> Unit),
): String = withTimeout(90_000) { suspendCancellableCoroutine { continuation ->
    val recognizer = SystemSpeechRecognizer.create(context)
        ?: run {
            continuation.resumeWithException(SpeechFailure(
                SpeechErrorCode.CONFIGURATION,
                AppStrings.get(R.string.voice_i18n_system_asr_unavailable, "系统没有可用的语音识别服务，请改用其他识别入口"),
            ))
            return@suspendCancellableCoroutine
        }
    var completed = false
    var finishRequested = false
    var pendingResult: String? = null
    fun complete(text: String?) {
        if (completed || !continuation.isActive) return
        completed = true
        recognizer.destroy()
        val result = text?.trim().orEmpty()
        if (result.isEmpty()) {
            continuation.resumeWithException(SpeechFailure(
                SpeechErrorCode.NO_SPEECH,
                AppStrings.get(R.string.voice_i18n_no_speech_recognized, "没有识别到语音，请重试"),
            ))
        } else continuation.resume(result)
    }
    fun fail(code: SpeechErrorCode, messageRes: Int, fallback: String) {
        if (completed || !continuation.isActive) return
        completed = true
        recognizer.destroy()
        continuation.resumeWithException(SpeechFailure(code, AppStrings.get(messageRes, fallback)))
    }
    val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            AndroidAgentLogger.info("Eta system recognizer ready")
        }
        override fun onBeginningOfSpeech() {
            AndroidAgentLogger.info("Eta system recognizer speech started")
        }
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            AndroidAgentLogger.info("Eta system recognizer speech ended")
        }
        override fun onPartialResults(results: Bundle?) {
            AndroidAgentLogger.info("Eta system recognizer partial=${results?.transcript()}")
            results?.transcript()?.let(onPreview)
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onResults(results: Bundle?) {
            val text = results?.transcript()
            AndroidAgentLogger.info("Eta system recognizer result=$text")
            if (holdToTalk && !finishRequested) pendingResult = text else complete(text)
        }
        override fun onError(error: Int) {
            AndroidAgentLogger.warn("Eta system recognizer error=$error")
            val (code, messageRes, fallback) = when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Triple(
                    SpeechErrorCode.PERMISSION, R.string.voice_i18n_mic_permission_required, "请允许 Eta 使用麦克风",
                )
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> Triple(
                    SpeechErrorCode.NETWORK, R.string.voice_i18n_network_unavailable, "系统语音识别服务无法联网",
                )
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Triple(
                    SpeechErrorCode.NO_SPEECH, R.string.voice_i18n_no_speech_recognized, "没有识别到语音，请重试",
                )
                else -> Triple(
                    SpeechErrorCode.SERVER, R.string.voice_i18n_system_asr_failed, "系统语音识别失败（%1\$d）",
                )
            }
            if (fallback.contains("%1\$d")) {
                if (!completed && continuation.isActive) {
                    completed = true
                    recognizer.destroy()
                    continuation.resumeWithException(SpeechFailure(code, AppStrings.get(messageRes, fallback, error)))
                }
            } else fail(code, messageRes, fallback)
        }
    }
    recognizer.setRecognitionListener(listener)
    registerFinish {
        if (!completed && continuation.isActive) {
            finishRequested = true
            val pending = pendingResult
            if (pending != null) complete(pending) else runCatching { recognizer.stopListening() }
        }
    }
    continuation.invokeOnCancellation {
        runCatching { recognizer.cancel() }
        recognizer.destroy()
    }
    try {
        recognizer.startListening(systemRecognitionIntent(settings, holdToTalk))
        AndroidAgentLogger.info("Eta system recognizer startListening called")
    } catch (error: Exception) {
        if (!completed && continuation.isActive) {
            completed = true
            recognizer.destroy()
            continuation.resumeWithException(error)
        }
    }
}
}

internal fun systemRecognitionIntent(settings: SpeechSettings, holdToTalk: Boolean) =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.language.trim().ifEmpty { java.util.Locale.getDefault().toLanguageTag() })
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        if (holdToTalk) {
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 85_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 85_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 85_000L)
        }
    }

private fun Bundle.transcript(): String? = getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()