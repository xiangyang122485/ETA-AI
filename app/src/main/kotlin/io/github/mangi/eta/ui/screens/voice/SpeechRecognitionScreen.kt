package io.github.mangi.eta.ui.screens.voice

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.audio.validateSpeechSettings
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.provider.SpeechModelCatalog
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.SpeechLifecycle
import io.github.mangi.eta.ui.components.rememberSpeechPermission
import androidx.compose.runtime.getValue
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
internal fun SpeechRecognitionScreen(
    onBack: () -> Unit,
    onOpenOss: () -> Unit,
    onOpenModelMarket: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SpeechSettingsStore(context, scope) }
    SpeechLifecycle { store.stop() }
    val settings = store.settings
    val asrProviders = AsrProvider.entries.filterNot {
        it == AsrProvider.LOCAL_SENSEVOICE || it == AsrProvider.LOCAL_WHISPER
    }
    val capabilities = SpeechModelCatalog.asrCapabilities(settings.asr)
    val asrLabels = asrProviders.map { it.label() }
    val asrNoteRes = when (settings.asr) {
        AsrProvider.QWEN_REALTIME, AsrProvider.DOUBAO -> R.string.speech_asr_note_streaming
        AsrProvider.QWEN_FLASH -> R.string.speech_asr_note_flash
        AsrProvider.QWEN_FILE -> R.string.speech_asr_note_file
        AsrProvider.MIMO -> R.string.speech_asr_note_mimo
        AsrProvider.DEEPSEEK -> R.string.speech_asr_note_deepseek
        AsrProvider.SYSTEM_NATIVE -> R.string.speech_asr_note_system
        AsrProvider.SILICONFLOW -> R.string.speech_siliconflow_asr_note
        AsrProvider.CLOUDFLARE -> R.string.speech_cloudflare_asr_note
        AsrProvider.GROQ -> R.string.speech_groq_asr_note
        AsrProvider.LOCAL_SENSEVOICE, AsrProvider.LOCAL_WHISPER, AsrProvider.LOCAL_MODEL -> null
        AsrProvider.OPENAI_COMPATIBLE -> R.string.speech_asr_note_openai
        AsrProvider.SYSTEM_NATIVE -> R.string.speech_asr_note_system
        AsrProvider.SILICONFLOW -> R.string.speech_siliconflow_asr_note
        AsrProvider.CLOUDFLARE -> R.string.speech_cloudflare_asr_note
        AsrProvider.GROQ -> R.string.speech_groq_asr_note
        AsrProvider.LOCAL_SENSEVOICE, AsrProvider.LOCAL_WHISPER, AsrProvider.LOCAL_MODEL -> R.string.speech_local_market
    }
    val showLanguage = when (settings.asr) {
        AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE,
        AsrProvider.SYSTEM_NATIVE, AsrProvider.LOCAL_SENSEVOICE, AsrProvider.LOCAL_WHISPER,
        AsrProvider.LOCAL_MODEL -> true
        AsrProvider.DOUBAO, AsrProvider.MIMO, AsrProvider.DEEPSEEK,
        AsrProvider.SILICONFLOW, AsrProvider.CLOUDFLARE, AsrProvider.GROQ,
        AsrProvider.OPENAI_COMPATIBLE -> false
    }

    ScaffoldPage(
        title = stringResource(R.string.speech_recognition_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        if (!store.loaded) {
            item(key = "loading") { SpeechLoadingState(store.message) }
            return@ScaffoldPage
        }
        item(key = "recognition_enabled") {
            SpeechGroupCard {
                SwitchPreference(
                    title = stringResource(R.string.speech_recognition_enabled),
                    checked = settings.recognitionEnabled,
                    onCheckedChange = { store.edit(settings.copy(recognitionEnabled = it)) },
                )
            }
        }
        if (settings.recognitionEnabled) {
            item(key = "service") {
                Column {
                    SpeechGroupCard(title = stringResource(R.string.speech_group_service)) {
                        GlassDropdownPreference(
                            title = stringResource(R.string.speech_service_and_model),
                            items = asrLabels,
                            selectedIndex = asrProviders.indexOf(settings.asr)
                                .takeIf { it >= 0 } ?: asrProviders.indexOf(AsrProvider.LOCAL_MODEL),
                            backdrop = currentGlassOverlayBackdrop(),
                            onSelectedIndexChange = { index ->
                                asrProviders.getOrNull(index)?.let { store.edit(settings.copy(asr = it)) }
                            },
                        )
                        SpeechAsrModelRow(store)
                    }
                    if (asrNoteRes != null) SpeechNote(stringResource(asrNoteRes))
                }
            }
            item(key = "plugin") {
                PluginAsrSection(store)
            }
            item(key = "connection") {
                SpeechConnectionSection(store, synthesis = false, onOpenModelMarket = onOpenModelMarket)
            }
            if (capabilities.supportsOpenAiLanguage) {
                item(key = "openai_language") {
                    SpeechGroupCard {
                        SpeechFieldColumn {
                            SettingsTextField(
                                label = stringResource(R.string.speech_language_hint),
                                value = settings.openaiAsr.language,
                                onChange = {
                                    store.edit(settings.copy(openaiAsr = settings.openaiAsr.copy(language = it.trim())))
                                },
                            )
                        }
                    }
                }
            }
            if (showLanguage || settings.asrPluginKey.isNotBlank()) {
                item(key = "language") {
                    SpeechGroupCard {
                        SpeechFieldColumn {
                            SettingsTextField(
                                label = stringResource(R.string.speech_language_hint),
                                value = settings.language,
                                onChange = { store.edit(settings.copy(language = it.trim())) },
                            )
                        }
                    }
                }
            }
            item(key = "result") {
                SpeechResultSection(store, streaming = capabilities.streaming && settings.asrPluginKey.isBlank())
            }
            if (capabilities.requiresOss) {
                item(key = "oss") {
                    SpeechGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.speech_oss_title),
                            summary = settings.oss.bucket.ifBlank { stringResource(R.string.speech_oss_configure) },
                            onClick = onOpenOss,
                        )
                    }
                }
            }
            item(key = "test") {
                SpeechRecognitionTestSection(store)
            }
        } else {
            item(key = "recognition_disabled_note") {
                SpeechNote(stringResource(R.string.speech_recognition_disabled_note))
            }
        }
        item(key = "save") {
            SpeechSaveBlock(store) {
                validateSpeechSettings(
                    store.settings,
                    store.credentials,
                    synthesis = false,
                    hasProviderDeepSeekKey = store.hasProviderDeepSeekKey,
                )
            }
        }
    }
}

@Composable
private fun SpeechResultSection(store: SpeechSettingsStore, streaming: Boolean) {
    val settings = store.settings
    val options = SpeechSettings.AUTO_SEND_SILENCE_OPTIONS
    val optionLabels = options.map { millis ->
        if (millis == 0) {
            stringResource(R.string.speech_auto_send_off)
        } else {
            stringResource(R.string.speech_auto_send_seconds, (millis / 1_000f).toString().removeSuffix(".0"))
        }
    }
    val selectedOptionIndex = options.indexOf(settings.autoSendSilenceMs)
        .takeIf { it >= 0 }
        ?: options.indexOf(SpeechSettings.DEFAULT_AUTO_SEND_SILENCE_MS)

    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_result)) {
            if (streaming) {
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_auto_send_title),
                    items = optionLabels,
                    selectedIndex = selectedOptionIndex,
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        options.getOrNull(index)?.let { store.edit(settings.copy(autoSendSilenceMs = it)) }
                    },
                )
            }
            SwitchPreference(
                title = stringResource(R.string.speech_refine_title),
                summary = stringResource(R.string.speech_refine_summary),
                checked = settings.refineTranscript,
                onCheckedChange = { store.edit(settings.copy(refineTranscript = it)) },
            )
        }
        if (streaming) SpeechNote(stringResource(R.string.speech_auto_send_note))
    }
}

@Composable
private fun SpeechRecognitionTestSection(store: SpeechSettingsStore) {
    val state by store.recognition.state.collectAsStateWithLifecycle()
    val request = rememberSpeechPermission { store.recognition.start(store.settings, store.credentials) }
    val summary = state.error
        ?: state.preview.take(200).ifBlank { state.progress }.ifBlank { null }
    val title = stringResource(if (state.active) R.string.speech_test_finish else R.string.speech_test_recognition)

    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_test_recognition)) {
            BasicComponent(
                title = title,
                summary = summary,
                summaryColor = BasicComponentDefaults.summaryColor(
                    color = if (state.error != null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                ),
                enabled = !store.saving,
                onClick = { if (state.active) store.recognition.finish() else request() },
                endActions = if (state.active) {
                    {
                        TextButton(
                            text = stringResource(R.string.action_cancel),
                            onClick = { store.recognition.cancel() },
                            minWidth = 0.dp,
                            minHeight = 32.dp,
                            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                } else null,
            )
        }
        SpeechNote(stringResource(R.string.speech_test_note))
    }
}

private data class ActiveAsrPlugin(val key: String, val label: String)

private fun activeAsrPlugins(): List<ActiveAsrPlugin> {
    val host = EtaKernel.pluginHost() ?: return emptyList()
    return host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS).map { (ownerId, contribution) ->
        ActiveAsrPlugin(
            key = "$ownerId/${contribution.id}",
            label = "$ownerId · ${contribution.name}",
        )
    }
}

@Composable
private fun PluginAsrSection(store: SpeechSettingsStore) {
    val settings = store.settings
    val host = remember { EtaKernel.pluginHost() }
    val revisionFlow = remember(host) { host?.surfaceRevision ?: MutableStateFlow(0L) }
    val revision by revisionFlow.collectAsState()
    val plugins = remember(host, revision) { activeAsrPlugins() }
    val labels = buildList {
        add(stringResource(R.string.speech_asr_plugin_none))
        plugins.forEach { add(it.label) }
    }
    val selectedIndex = plugins.indexOfFirst { it.key == settings.asrPluginKey }
        .let { if (it >= 0) it + 1 else 0 }
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_plugin)) {
            GlassDropdownPreference(
                title = stringResource(R.string.speech_asr_plugin),
                items = labels,
                selectedIndex = selectedIndex,
                backdrop = currentGlassOverlayBackdrop(),
                onSelectedIndexChange = { index ->
                    if (index == 0) {
                        store.edit(settings.copy(asrPluginKey = ""))
                    } else {
                        plugins.getOrNull(index - 1)?.let { plugin ->
                            store.edit(settings.copy(asrPluginKey = plugin.key))
                        }
                    }
                },
            )
        }
        when {
            plugins.isEmpty() -> SpeechNote(stringResource(R.string.speech_asr_plugin_empty))
            settings.asrPluginKey.isNotBlank() && selectedIndex == 0 ->
                SpeechNote(stringResource(R.string.speech_asr_plugin_missing))
            selectedIndex > 0 -> SpeechNote(stringResource(R.string.speech_asr_plugin_note))
        }
    }
}
