package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.data.model.EdgeVoice
import io.github.mangi.eta.data.model.SpeechBroadcastType
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.broadcastFor

/** 按类型覆盖服务/音色/语速；未覆盖的字段一律跟随语音设置里的默认值。 */
internal fun SpeechSettings.applyBroadcastOverrides(type: SpeechBroadcastType): SpeechSettings {
    val config = broadcastFor(type)
    val provider = config.tts ?: tts
    val voice = config.voice.trim()
    val speed = config.speed
    if (provider == tts && voice.isEmpty() && speed == null) return this
    val next = copy(tts = provider)
    return when (provider) {
        TtsProvider.SYSTEM -> next.copy(
            systemTts = systemTts.copy(
                voice = voice.ifEmpty { systemTts.voice },
                speed = speed ?: systemTts.speed,
            ),
        )
        TtsProvider.EDGE -> next.copy(
            edgeTts = edgeTts.copy(
                voice = EdgeVoice.entries.firstOrNull { it.apiId == voice } ?: edgeTts.voice,
                speed = speed ?: edgeTts.speed,
            ),
        )
        TtsProvider.GEMINI -> next.copy(
            geminiTts = geminiTts.copy(voice = voice.ifEmpty { geminiTts.voice }),
        )
        TtsProvider.MINIMAX -> next.copy(
            minimaxTts = minimaxTts.copy(
                voice = voice.ifEmpty { minimaxTts.voice },
                speed = speed ?: minimaxTts.speed,
            ),
        )
        TtsProvider.MIMO -> next.copy(mimoTts = mimoTts.copy(voice = voice.ifEmpty { mimoTts.voice }))
        TtsProvider.DEEPSEEK -> next.copy(
            deepseekTts = deepseekTts.copy(voice = voice.ifEmpty { deepseekTts.voice }),
        )
        TtsProvider.OPENAI_COMPATIBLE -> next.copy(
            openaiTts = openaiTts.copy(
                voice = voice.ifEmpty { openaiTts.voice },
                speed = speed ?: openaiTts.speed,
            ),
        )
        TtsProvider.QWEN -> next.copy(qwenVoice = voice.ifEmpty { qwenVoice })
        TtsProvider.DOUBAO -> next.copy(doubaoVoice = voice.ifEmpty { doubaoVoice })
        TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL -> next.copy(
            localSpeech = localSpeech.copy(
                ttsVoice = voice.ifEmpty { localSpeech.ttsVoice },
                ttsSpeed = speed ?: localSpeech.ttsSpeed,
            ),
        )
        TtsProvider.NONE -> next
    }
}

internal fun SpeechSettings.broadcastBody(type: SpeechBroadcastType, text: String): String =
    if (broadcastFor(type).summaryOnly) SpeechText.summary(text) else text

/** 本地模型逐段重建引擎代价太高，增量播报只在能按需合成的服务上开启。 */
internal fun SpeechSettings.supportsLiveBroadcast(): Boolean = tts !in setOf(
    TtsProvider.NONE, TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL,
)
