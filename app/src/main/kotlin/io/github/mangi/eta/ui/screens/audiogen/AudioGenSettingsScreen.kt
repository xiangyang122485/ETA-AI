package io.github.mangi.eta.ui.screens.audiogen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.AudioGenModelPresets
import io.github.mangi.eta.data.model.audioGenVoiceOptions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AudioGenSettingsScreen(
    onBack: () -> Unit,
    embedded: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { AudioGenSettingsStore(context, scope) }
    val settings = store.settings
    val backend = settings.backend
    var apiKeyVisible by remember(backend) { mutableStateOf(false) }
    val backendList = AudioGenBackend.entries
    val pluginProviders = store.providerOptions
    val usingPluginProvider = settings.providerId.isNotBlank()
    val selectedPluginProvider = pluginProviders.firstOrNull { it.key == settings.providerId }
    val channelLabels = backendList.map { it.displayName } + pluginProviders.map { option ->
        stringResource(R.string.multimodal_provider_plugin_label, option.label)
    }
    val selectedChannelIndex = if (usingPluginProvider) {
        pluginProviders.indexOfFirst { it.key == settings.providerId }
            .takeIf { it >= 0 }
            ?.let { backendList.size + it }
            ?: backendList.indexOf(backend).coerceAtLeast(0)
    } else {
        backendList.indexOf(backend).coerceAtLeast(0)
    }
    val currentConfig = settings.provider(backend)
    val presets = AudioGenModelPresets.forBackend(backend)
    val presetLabels = presets.map { "${it.id} · ${stringResource(it.noteRes)}" } +
        stringResource(R.string.audiogen_preset_custom)
    val selectedPresetIndex = presets.indexOfFirst { it.id == currentConfig.model.trim() }
        .let { if (it >= 0) it else presets.size }
    val voices = audioGenVoiceOptions(backend)
    val selectedVoiceIndex = voices.indexOf(settings.defaultVoice).coerceAtLeast(0)
    val modelField = key(backend) {
        rememberDraftTextFieldState(currentConfig.model) { value ->
            store.edit(settings.withProvider(backend, currentConfig.copy(model = value)))
        }
    }
    val baseUrlField = key(backend) {
        rememberDraftTextFieldState(currentConfig.baseUrl) { value ->
            store.edit(settings.withProvider(backend, currentConfig.copy(baseUrl = value)))
        }
    }
    val apiKeyField = key(backend) {
        rememberDraftTextFieldState(store.apiKey(backend)) { value ->
            store.editApiKey(backend, value)
        }
    }

    val pageContent: LazyListScope.() -> Unit = content@{
        if (store.loading) {
            item(key = "audiogen_loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) { InfiniteProgressIndicator() }
            }
            return@content
        }
        item(key = "audiogen_enable") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 6.dp, bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.audiogen_enable_title),
                    summary = stringResource(R.string.audiogen_enable_summary),
                    checked = settings.enabled,
                    onCheckedChange = { store.edit(settings.copy(enabled = it)) },
                )
            }
        }
        item(key = "audiogen_service") {
            SmallTitle(text = stringResource(R.string.audiogen_section_service))
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.audiogen_provider_channel),
                    items = channelLabels,
                    selectedIndex = selectedChannelIndex,
                    onSelectedIndexChange = { idx ->
                        if (idx >= backendList.size) {
                            pluginProviders.getOrNull(idx - backendList.size)?.let { option ->
                                store.edit(settings.copy(providerId = option.key))
                            }
                        } else {
                            val nextBackend = backendList[idx]
                            store.edit(
                                settings.copy(
                                    backend = nextBackend,
                                    providerId = "",
                                    defaultVoice = audioGenVoiceOptions(nextBackend).first(),
                                ),
                            )
                        }
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                if (usingPluginProvider) {
                    val message = selectedPluginProvider?.let { option ->
                        val summary = option.summary.ifBlank { stringResource(R.string.multimodal_provider_plugin_summary_fallback) }
                        summary + "\n" + stringResource(R.string.multimodal_provider_plugin_hint, option.label)
                    } ?: stringResource(R.string.multimodal_provider_unavailable)
                    Text(
                        text = message,
                        fontSize = 13.sp,
                        color = if (selectedPluginProvider == null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                } else {
                GlassDropdownPreference(
                    title = stringResource(R.string.audiogen_model_preset),
                    items = presetLabels,
                    selectedIndex = selectedPresetIndex,
                    onSelectedIndexChange = { idx ->
                        presets.getOrNull(idx)?.let { preset ->
                            store.edit(settings.withProvider(backend, currentConfig.copy(model = preset.id)))
                        }
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.audiogen_default_voice),
                    items = voices,
                    selectedIndex = selectedVoiceIndex,
                    onSelectedIndexChange = { idx ->
                        store.edit(settings.copy(defaultVoice = voices.getOrElse(idx) { voices.first() }))
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TextField(
                        state = modelField,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.audiogen_field_model_id),
                    )
                    TextField(
                        state = baseUrlField,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.audiogen_field_base_url),
                    )
                    SecureTextField(
                        state = apiKeyField,
                        label = stringResource(R.string.audiogen_field_api_key),
                        visible = apiKeyVisible,
                        trailingIcon = {
                            IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                                Icon(
                                    imageVector = if (apiKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = stringResource(R.string.audiogen_toggle_api_key_visibility),
                                )
                            }
                        },
                    )
                    Text(
                        text = stringResource(R.string.audiogen_api_key_autolink_hint),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                }
            }
        }
        item(key = "audiogen_feedback") {
            AudioGenFeedbackBlock(store)
        }
        item(key = "audiogen_actions") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = stringResource(
                        if (store.saving) R.string.audiogen_action_saving else R.string.audiogen_action_save,
                    ),
                    onClick = store::save,
                    enabled = !store.saving,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (embedded) {
        LazyColumn(modifier = Modifier.fillMaxSize(), content = pageContent)
    } else {
        ScaffoldPage(
            title = stringResource(R.string.audiogen_settings_title),
            onBack = onBack,
            modifier = Modifier.imePadding(),
            content = pageContent,
        )
    }
}

@Composable
private fun AudioGenFeedbackBlock(store: AudioGenSettingsStore) {
    val error = store.errorMessage
    val status = store.statusMessage
    if (error == null && status == null) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!error.isNullOrBlank()) {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(StatusError.copy(alpha = 0.12f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) { Text(text = error, fontSize = 13.sp, color = StatusError) }
        }
        if (!status.isNullOrBlank()) {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(StatusSuccess.copy(alpha = 0.12f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) { Text(text = status, fontSize = 13.sp, color = StatusSuccess) }
        }
    }
}
