package io.github.mangi.eta.ui.screens.voice

import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.ScreenBroadcastText
import io.github.mangi.eta.agent.voice.tts.BroadcastSpeechPlayer
import io.github.mangi.eta.data.model.SpeechBroadcastConfig
import io.github.mangi.eta.data.model.SpeechBroadcastType
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.broadcastFor
import io.github.mangi.eta.data.model.broadcastMaster
import io.github.mangi.eta.data.model.migrateLegacyBroadcasts
import io.github.mangi.eta.data.model.withBroadcastConfig
import io.github.mangi.eta.data.model.withBroadcastMaster
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun SpeechBroadcastScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by remember { SpeechSettingsRepository.settingsFlow() }
        .collectAsStateWithLifecycle(initialValue = null)
    val current = settings

    ScaffoldPage(
        title = stringResource(R.string.speech_broadcast_title),
        onBack = onBack,
    ) {
        if (current == null) {
            item(key = "loading") { SpeechLoadingState(failure = null) }
            return@ScaffoldPage
        }
        val save: (SpeechSettings) -> Unit = { next ->
            scope.launch { SpeechSettingsRepository.save(next) }
        }
        item(key = "master") {
            Column {
                SpeechGroupCard(title = stringResource(R.string.speech_broadcast_group)) {
                    SwitchPreference(
                        title = stringResource(R.string.speech_broadcast_master),
                        summary = stringResource(
                            if (current.tts == TtsProvider.NONE) {
                                R.string.speech_broadcast_master_no_service
                            } else {
                                R.string.speech_broadcast_master_summary
                            },
                        ),
                        checked = current.broadcastMaster,
                        onCheckedChange = { enabled ->
                            save(current.migrateLegacyBroadcasts().withBroadcastMaster(enabled))
                        },
                    )
                }
            }
        }
        // 团队发言要等角色库接上才有产出，先不摆一个什么都不做的开关。
        for (type in SpeechBroadcastType.entries.filter { it != SpeechBroadcastType.TEAM }) {
            item(key = "type:${type.name}") {
                BroadcastTypeCard(
                    settings = current,
                    type = type,
                    save = save,
                )
            }
        }
        item(key = "note") { SpeechNote(stringResource(R.string.speech_broadcast_note)) }
    }
}

@Composable
private fun BroadcastTypeCard(
    settings: SpeechSettings,
    type: SpeechBroadcastType,
    save: (SpeechSettings) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config = settings.broadcastFor(type)
    val update: (SpeechBroadcastConfig) -> Unit = { next ->
        save(settings.migrateLegacyBroadcasts().withBroadcastConfig(type, next))
    }
    val typeTitle = stringResource(type.titleRes())
    val providers = listOf(null) + TtsProvider.entries.filter { it != TtsProvider.NONE }
    val providerLabels = providers.map { provider ->
        provider?.let { it.label() } ?: stringResource(
            R.string.speech_broadcast_follow_service,
            settings.tts.label(),
        )
    }
    val speeds = listOf<Float?>(null, 0.8f, 1f, 1.25f, 1.5f)
    val speedLabels = speeds.map { speed ->
        speed?.let { stringResource(R.string.speech_broadcast_speed_value, it) }
            ?: stringResource(R.string.speech_broadcast_follow)
    }

    Column {
        SpeechGroupCard(title = typeTitle) {
            SwitchPreference(
                title = stringResource(R.string.speech_broadcast_enabled),
                summary = stringResource(type.summaryRes()),
                checked = config.enabled,
                onCheckedChange = { update(config.copy(enabled = it)) },
            )
            if (config.enabled) {
                SwitchPreference(
                    title = stringResource(R.string.speech_broadcast_summary_only),
                    checked = config.summaryOnly,
                    onCheckedChange = { update(config.copy(summaryOnly = it)) },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_broadcast_service),
                    items = providerLabels,
                    selectedIndex = providers.indexOf(config.tts).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        update(config.copy(tts = providers.getOrNull(index)))
                    },
                )
                SpeechFieldColumn {
                    var voiceDraft by remember(type) { mutableStateOf(config.voice) }
                    SettingsTextField(
                        label = stringResource(R.string.speech_broadcast_voice),
                        value = voiceDraft,
                        onChange = { voiceDraft = it },
                    )
                    if (voiceDraft.trim() != config.voice) {
                        BasicComponent(
                            title = stringResource(R.string.speech_broadcast_apply_voice),
                            onClick = { update(config.copy(voice = voiceDraft.trim())) },
                        )
                    }
                }
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_broadcast_speed),
                    items = speedLabels,
                    selectedIndex = speeds.indexOf(config.speed).coerceAtLeast(0),
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        update(config.copy(speed = speeds.getOrNull(index)))
                    },
                )
            }
            when (type) {
                SpeechBroadcastType.CLIPBOARD -> BasicComponent(
                    title = stringResource(R.string.speech_broadcast_read_clipboard),
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        val text = clipboard?.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(context)
                            ?.toString()
                            ?.trim()
                        if (text.isNullOrEmpty()) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.speech_broadcast_clipboard_empty),
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            BroadcastSpeechPlayer.speak(context, "broadcast:clipboard", text, type)
                        }
                    },
                )
                SpeechBroadcastType.SCREEN -> BasicComponent(
                    title = stringResource(R.string.speech_broadcast_read_screen),
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val text = ScreenBroadcastText.read()
                            launch(Dispatchers.Main.immediate) {
                                if (text.isNullOrBlank()) {
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.speech_broadcast_screen_unavailable),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                } else {
                                    BroadcastSpeechPlayer.speak(context, "broadcast:screen", text, type)
                                }
                            }
                        }
                    },
                )
                SpeechBroadcastType.NOTIFICATION -> SpeechNote(
                    stringResource(R.string.speech_broadcast_notification_note),
                )
                else -> Unit
            }
        }
    }
}

private fun SpeechBroadcastType.titleRes(): Int = when (this) {
    SpeechBroadcastType.REPLY -> R.string.speech_broadcast_reply
    SpeechBroadcastType.INCREMENTAL -> R.string.speech_broadcast_incremental
    SpeechBroadcastType.NOTIFICATION -> R.string.speech_broadcast_notification
    SpeechBroadcastType.CLIPBOARD -> R.string.speech_broadcast_clipboard
    SpeechBroadcastType.SCREEN -> R.string.speech_broadcast_screen
    SpeechBroadcastType.TEAM -> R.string.speech_broadcast_team
}

private fun SpeechBroadcastType.summaryRes(): Int = when (this) {
    SpeechBroadcastType.REPLY -> R.string.speech_broadcast_reply_summary
    SpeechBroadcastType.INCREMENTAL -> R.string.speech_broadcast_incremental_summary
    SpeechBroadcastType.NOTIFICATION -> R.string.speech_broadcast_notification_summary
    SpeechBroadcastType.CLIPBOARD -> R.string.speech_broadcast_clipboard_summary
    SpeechBroadcastType.SCREEN -> R.string.speech_broadcast_screen_summary
    SpeechBroadcastType.TEAM -> R.string.speech_broadcast_team_summary
}
