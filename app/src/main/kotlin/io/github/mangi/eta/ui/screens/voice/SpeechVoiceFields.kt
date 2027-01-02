package io.github.mangi.eta.ui.screens.voice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelSpec
import io.github.mangi.eta.agent.voice.local.SpeechModelFamily
import io.github.mangi.eta.agent.voice.local.ttsSpec
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.data.provider.SpeechVoiceCatalog
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal fun SpeechVoiceSection(store: SpeechSettingsStore) {
    val settings = store.settings
    if (settings.tts == TtsProvider.PIPER || settings.tts == TtsProvider.MATCHA) {
        SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
            SpeechDeliveryFields(store, SpeechModelCatalog.resolveTts(store.settings))
        }
        return
    }
    if (settings.tts == TtsProvider.KOKORO) {
        KokoroVoiceSection(store)
        return
    }
    if (settings.tts == TtsProvider.LOCAL_MODEL) {
        val spec = ttsSpec(settings)
        when {
            spec.family == SpeechModelFamily.KOKORO -> KokoroVoiceSection(store)
            spec.voices > 1 -> LocalMarketVoiceSection(store, spec)
            else -> SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
                SpeechDeliveryFields(store, SpeechModelCatalog.resolveTts(store.settings))
            }
        }
        return
    }
    val voice = when (settings.tts) {
        TtsProvider.NONE -> return
        TtsProvider.SYSTEM -> {
            SystemVoiceSection(store)
            SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
                SpeechDeliveryFields(store, SpeechModelCatalog.resolveTts(store.settings))
            }
            return
        }
        TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL ->
            store.settings.localSpeech.ttsVoice
        TtsProvider.EDGE -> store.settings.edgeTts.voice.apiId
        TtsProvider.QWEN -> settings.qwenVoice
        TtsProvider.DOUBAO -> settings.doubaoVoice
        TtsProvider.GEMINI -> settings.geminiTts.voice
        TtsProvider.MINIMAX -> settings.minimaxTts.voice
        TtsProvider.MIMO -> settings.mimoTts.voice
        TtsProvider.DEEPSEEK -> settings.deepseekTts.voice
        TtsProvider.OPENAI_COMPATIBLE -> settings.openaiTts.voice
    }
    val resolved = SpeechModelCatalog.resolveTts(settings)
    val presets: List<io.github.mangi.eta.data.provider.SpeechVoicePreset> =
        if (settings.tts == TtsProvider.EDGE) {
            SpeechVoicePresets.forProvider(settings.tts).map {
                io.github.mangi.eta.data.provider.SpeechVoicePreset(it.id, it.name, it.summary)
            }
        } else {
            SpeechVoiceCatalog.presetsForGroup(resolved.voiceGroup)
        }
    val presetIndex = presets.indexOfFirst { it.id == voice }
    var editingCustom by rememberSaveable(settings.tts, resolved.voiceGroup) { mutableStateOf(false) }
    LaunchedEffect(store.accountVoicePickCount) {
        if (store.accountVoicePickCount > 0 && presetIndex >= 0) {
            editingCustom = false
        }
    }
    val custom = presets.isEmpty() || editingCustom || presetIndex < 0
    val change: (String) -> Unit = {
        store.edit(
            when (settings.tts) {
                TtsProvider.NONE -> settings
                TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL ->
                    settings.copy(localSpeech = settings.localSpeech.copy(ttsVoice = it))
                TtsProvider.EDGE -> settings.copy(edgeTts = settings.edgeTts.copy(voice = it.let { _ ->
                    io.github.mangi.eta.data.model.EdgeVoice.entries.firstOrNull { voice -> voice.apiId == it }
                        ?: io.github.mangi.eta.data.model.EdgeVoice.XIAOXIAO
                }))
                TtsProvider.QWEN -> settings.copy(qwenVoice = it)
                TtsProvider.DOUBAO -> settings.copy(doubaoVoice = it)
                TtsProvider.GEMINI -> settings.copy(geminiTts = settings.geminiTts.copy(voice = it))
                TtsProvider.MINIMAX -> settings.copy(minimaxTts = settings.minimaxTts.copy(voice = it))
                TtsProvider.MIMO -> settings.copy(mimoTts = settings.mimoTts.copy(voice = it))
                TtsProvider.DEEPSEEK -> settings.copy(deepseekTts = settings.deepseekTts.copy(voice = it))
                TtsProvider.OPENAI_COMPATIBLE -> settings.copy(openaiTts = settings.openaiTts.copy(voice = it))
            },
        )
    }
    val customLabel = stringResource(
        if (settings.tts == TtsProvider.MIMO) R.string.speech_voice_manual else R.string.speech_voice_custom,
    )

    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
            if (presets.isNotEmpty()) {
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_voice),
                    backdrop = currentGlassOverlayBackdrop(),
                    entry = DropdownEntry(
                        presets.mapIndexed { index, preset ->
                            DropdownItem(
                                text = stringResource(preset.name),
                                summary = preset.summary?.let { stringResource(it) },
                                selected = !custom && index == presetIndex,
                                onClick = {
                                    editingCustom = false
                                    change(preset.id)
                                },
                            )
                        } + DropdownItem(
                            text = customLabel,
                            selected = custom,
                            onClick = {
                                editingCustom = true
                                if (!custom) change("")
                            },
                        ),
                    ),
                )
            }
            AnimatedVisibility(visible = custom) {
                SpeechFieldColumn {
                    SettingsTextField(
                        label = stringResource(R.string.speech_voice_id),
                        value = voice,
                        onChange = { change(it.trim()) },
                    )
                }
            }
            if (resolved.capabilities.supportsAccountVoices) {
                ArrowPreference(
                    title = stringResource(R.string.speech_account_voices_action),
                    summary = stringResource(R.string.speech_account_voices_summary),
                    onClick = { store.openAccountVoices() },
                )
            }
            SpeechDeliveryFields(store, resolved)
        }
        SpeechNote(voiceNoteText(settings.tts, resolved.modelId, resolved.voiceGroup))
    }
}

@Composable
private fun voiceNoteText(provider: TtsProvider, modelId: String, voiceGroup: String): String = when (provider) {
    TtsProvider.QWEN -> stringResource(
        R.string.speech_qwen_voice_note_dynamic,
        modelId.ifBlank { SpeechModelCatalog.DEFAULT_QWEN_TTS_MODEL },
    )
    TtsProvider.DOUBAO -> when (voiceGroup) {
        SpeechVoiceCatalog.GROUP_DOUBAO_V3 -> stringResource(
            R.string.speech_doubao_v3_voice_note,
            modelId.ifBlank { SpeechModelCatalog.DOUBAO_TTS_3_MODEL_ID },
        )
        SpeechVoiceCatalog.GROUP_DOUBAO_ICL -> stringResource(
            R.string.speech_doubao_icl_voice_note,
            modelId.ifBlank { SpeechModelCatalog.DOUBAO_TTS_ICL_2_RESOURCE_ID },
        )
        else -> stringResource(
            R.string.speech_doubao_voice_note_dynamic,
            modelId.ifBlank { SpeechModelCatalog.DEFAULT_DOUBAO_TTS_RESOURCE_ID },
        )
    }
    TtsProvider.GEMINI -> stringResource(R.string.speech_gemini_voice_note)
    TtsProvider.MINIMAX -> stringResource(R.string.speech_minimax_voice_note)
    TtsProvider.MIMO -> stringResource(R.string.speech_mimo_voice_note)
    TtsProvider.DEEPSEEK -> stringResource(R.string.speech_deepseek_voice_note)
    TtsProvider.OPENAI_COMPATIBLE -> stringResource(R.string.speech_openai_voice_note)
    TtsProvider.NONE, TtsProvider.SYSTEM, TtsProvider.KOKORO, TtsProvider.PIPER,
    TtsProvider.MATCHA, TtsProvider.EDGE, TtsProvider.LOCAL_MODEL -> ""
}

@Composable
private fun LocalMarketVoiceSection(store: SpeechSettingsStore, spec: LocalSpeechModelSpec) {
    val settings = store.settings
    val selected = settings.localSpeech.ttsVoice.trim().toIntOrNull()
        ?.takeIf { it in 0 until spec.voices } ?: 0
    SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
        GlassSpinnerPreference(
            title = stringResource(R.string.speech_voice),
            items = (0 until spec.voices).map {
                DropdownItem(text = stringResource(R.string.speech_voice_number, it + 1))
            },
            selectedIndex = selected,
            onSelectedIndexChange = { index ->
                if (index in 0 until spec.voices) {
                    store.edit(
                        settings.copy(localSpeech = settings.localSpeech.copy(ttsVoice = index.toString())),
                    )
                }
            },
        )
        SpeechDeliveryFields(store, SpeechModelCatalog.resolveTts(store.settings))
    }
}

@Composable
private fun KokoroVoiceSection(store: SpeechSettingsStore) {
    val settings = store.settings
    val voices = SpeechVoicePresets.kokoroVoices
    val selected = settings.localSpeech.ttsVoice.toIntOrNull()?.takeIf { it in voices.indices } ?: 3
    SpeechGroupCard(title = stringResource(R.string.speech_group_voice)) {
        GlassSpinnerPreference(
            title = stringResource(R.string.speech_voice),
            items = voices.mapIndexed { index, voice ->
                DropdownItem(text = voice, summary = stringResource(R.string.speech_voice_number, index))
            },
            selectedIndex = selected,
            onSelectedIndexChange = { index ->
                voices.getOrNull(index)?.let {
                    store.edit(settings.copy(localSpeech = settings.localSpeech.copy(ttsVoice = index.toString())))
                }
            },
        )
        SpeechDeliveryFields(store, SpeechModelCatalog.resolveTts(store.settings))
    }
}
