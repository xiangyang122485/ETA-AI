package io.github.mangi.eta.ui.screens.voice

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelManager
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelSpec
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelStatus
import io.github.mangi.eta.agent.voice.local.asrSpec
import io.github.mangi.eta.agent.voice.local.ttsSpec
import io.github.mangi.eta.data.model.CloudflareAsrConfig
import io.github.mangi.eta.data.model.GroqAsrModel
import io.github.mangi.eta.data.model.LocalSpeechConfig
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.data.model.SiliconFlowAsrConfig
import io.github.mangi.eta.data.model.WhisperModel
import top.yukonga.miuix.kmp.basic.DropdownItem
import io.github.mangi.eta.ui.components.GlassSpinnerPreference
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable
internal fun SiliconFlowAsrConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.siliconflowAsr
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.siliconflowAsr,
        onBaseUrl = { store.edit(store.settings.copy(siliconflowAsr = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.SILICONFLOW_ASR, it) },
        note = stringResource(R.string.speech_siliconflow_asr_note),
    )
}

@Composable
internal fun GroqAsrConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.groqAsr
    val models = GroqAsrModel.entries
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.groqAsr,
        onBaseUrl = { store.edit(store.settings.copy(groqAsr = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.GROQ_ASR, it) },
        note = stringResource(R.string.speech_groq_asr_note),
    ) {
        GlassDropdownPreference(
            title = stringResource(R.string.speech_asr_model),
            items = models.map {
                stringResource(
                    when (it) {
                        GroqAsrModel.WHISPER_LARGE_V3_TURBO -> R.string.speech_groq_model_turbo
                        GroqAsrModel.WHISPER_LARGE_V3 -> R.string.speech_groq_model_large
                    },
                )
            },
            selectedIndex = config.model.ordinal,
            backdrop = currentGlassOverlayBackdrop(),
            onSelectedIndexChange = { index -> models.getOrNull(index)?.let {
                store.edit(store.settings.copy(groqAsr = config.copy(model = it)))
            } },
        )
    }
}

@Composable
internal fun CloudflareAsrConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.cloudflareAsr
    val models = WhisperModel.entries
    Column {
        SpeechApiKeyConnectionSection(
            baseUrl = config.baseUrl,
            apiKey = store.credentials.cloudflareToken,
            onBaseUrl = { store.edit(store.settings.copy(cloudflareAsr = config.copy(baseUrl = it))) },
            onApiKey = { store.credential(SpeechCredentialField.CLOUDFLARE_TOKEN, it) },
            note = stringResource(R.string.speech_cloudflare_asr_note),
        ) {
            GlassDropdownPreference(
                title = stringResource(R.string.speech_asr_model),
                items = models.map { stringResource(if (it == WhisperModel.TINY) R.string.speech_whisper_tiny else R.string.speech_whisper_base) },
                selectedIndex = config.model.ordinal,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index -> models.getOrNull(index)?.let {
                    store.edit(store.settings.copy(cloudflareAsr = config.copy(model = it)))
                } },
            )
        }
        SpeechGroupCard {
            SettingsTextField(
                label = stringResource(R.string.speech_cloudflare_account),
                value = config.accountId,
                onChange = { store.edit(store.settings.copy(cloudflareAsr = config.copy(accountId = it.trim()))) },
            )
        }
    }
}

@Composable
internal fun LocalAsrModelSection(store: SpeechSettingsStore, onOpenMarket: () -> Unit) {
    val spec = asrSpec(store.settings)
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_local_market)) {
            LocalMarketEntry(
                title = stringResource(R.string.speech_model_download),
                spec = spec,
                onOpen = onOpenMarket,
            )
        }
        SpeechGroupCard {
            LocalSpeechThreads(store.settings.localSpeech) {
                store.edit(store.settings.copy(localSpeech = it))
            }
        }
    }
}

@Composable
internal fun LocalTtsModelSection(store: SpeechSettingsStore, onOpenMarket: () -> Unit) {
    val spec = ttsSpec(store.settings)
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_local_voice_market)) {
            LocalMarketEntry(
                title = stringResource(R.string.speech_voice_download),
                spec = spec,
                onOpen = onOpenMarket,
            )
        }
        SpeechGroupCard {
            LocalSpeechThreads(store.settings.localSpeech) {
                store.edit(store.settings.copy(localSpeech = it))
            }
        }
    }
}

@Composable
private fun LocalMarketEntry(
    title: String,
    spec: LocalSpeechModelSpec,
    onOpen: () -> Unit,
) {
    val context = LocalContext.current
    val manager = remember { LocalSpeechModelManager(context) }
    val status by remember(manager, spec.id) { manager.status(spec.id) }
        .collectAsState(initial = LocalSpeechModelStatus(installed = manager.installed(spec.id)))
    LifecycleResumeEffect(spec.id) {
        manager.refresh(spec.id)
        onPauseOrDispose { }
    }
    ArrowPreference(
        title = title,
        summary = if (status.installed) {
            spec.name
        } else {
            stringResource(R.string.speech_model_entry_missing, spec.name)
        },
        onClick = onOpen,
    )
}

@Composable
private fun LocalSpeechThreads(config: LocalSpeechConfig, onChange: (LocalSpeechConfig) -> Unit) {
    val options = listOf(1, 2, 3, 4)
    GlassDropdownPreference(
        title = stringResource(R.string.speech_local_threads),
        items = options.map { it.toString() },
        selectedIndex = options.indexOf(config.threads).coerceAtLeast(0),
        backdrop = currentGlassOverlayBackdrop(),
        onSelectedIndexChange = { index -> options.getOrNull(index)?.let { onChange(config.copy(threads = it)) } },
    )
}

@Composable
internal fun SystemVoiceSection(store: SpeechSettingsStore) {
    val context = LocalContext.current
    var voices by remember { mutableStateOf<List<Voice>>(emptyList()) }
    LaunchedEffect(Unit) {
        var engine: TextToSpeech? = null
        try {
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
            engine = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) voices = engine?.voices?.toList().orEmpty()
                ready.complete(Unit)
            }
            ready.await()
        } finally {
            engine?.shutdown()
        }
    }
    val config = store.settings.systemTts
    val voiceNames = voices.map { it.name }.distinct()
    GlassSpinnerPreference(
        title = stringResource(R.string.speech_voice),
        items = voiceNames.map { DropdownItem(text = it) } + DropdownItem(text = stringResource(R.string.speech_system_default_voice)),
        selectedIndex = if (config.voice.isBlank()) voiceNames.size else voiceNames.indexOf(config.voice).coerceAtLeast(voiceNames.size),
        onSelectedIndexChange = { index ->
            val value = voiceNames.getOrNull(index).orEmpty()
            store.edit(store.settings.copy(systemTts = config.copy(voice = value)))
        },
    )
}
