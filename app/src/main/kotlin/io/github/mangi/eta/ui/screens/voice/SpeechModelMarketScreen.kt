package io.github.mangi.eta.ui.screens.voice

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelManager
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelSpec
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelStatus
import io.github.mangi.eta.agent.voice.local.PendingSpeechModelImport
import io.github.mangi.eta.agent.voice.local.SpeechModelFamily
import io.github.mangi.eta.agent.voice.local.SpeechModelKind
import io.github.mangi.eta.agent.voice.local.asrSpec
import io.github.mangi.eta.agent.voice.local.ttsSpec
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SpeechAsrModelMarketScreen(onBack: () -> Unit) {
    SpeechModelMarketScreen(kind = SpeechModelKind.ASR, onBack = onBack)
}

@Composable
internal fun SpeechTtsModelMarketScreen(onBack: () -> Unit) {
    SpeechModelMarketScreen(kind = SpeechModelKind.TTS, onBack = onBack)
}

// 离开页面不应取消已选择的落盘；与页面生命周期解耦。
private val marketSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
private fun SpeechModelMarketScreen(kind: SpeechModelKind, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SpeechSettingsStore(context, scope) }
    val manager = remember { LocalSpeechModelManager(context) }
    var importGeneration by remember { mutableIntStateOf(0) }
    val specs = remember(kind, importGeneration) { manager.specs(kind) }
    var importing by remember { mutableStateOf<String?>(null) }
    var pendingImport by remember { mutableStateOf<PendingSpeechModelImport?>(null) }

    fun discardPending() {
        pendingImport?.let { manager.discardImport(it) }
        pendingImport = null
        importing = null
    }

    fun commitImport(pending: PendingSpeechModelImport, family: SpeechModelFamily) {
        pendingImport = null
        val name = pending.displayName
            .substringBeforeLast(".tar").substringBeforeLast(".zip").substringBeforeLast(".tgz")
            .trim().ifBlank { pending.displayName }
        scope.launch {
            try {
                val spec = manager.commitImport(pending, family, name)
                importing = null
                importGeneration++
                Toast.makeText(
                    context,
                    context.getString(R.string.speech_import_success, spec.name),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                manager.discardImport(pending)
                importing = null
                Toast.makeText(
                    context,
                    context.getString(R.string.speech_import_failed, error.message.orEmpty()),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val label = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "..."
        importing = label
        scope.launch {
            try {
                val pending = manager.prepareImport(uri)
                if (pending.detection.ambiguous) {
                    pendingImport = pending
                } else {
                    commitImport(pending, pending.detection.family)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                importing = null
                Toast.makeText(
                    context,
                    context.getString(R.string.speech_import_failed, error.message.orEmpty()),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    ScaffoldPage(
        title = stringResource(
            if (kind == SpeechModelKind.ASR) R.string.speech_model_download else R.string.speech_voice_download,
        ),
        onBack = onBack,
    ) {
        if (!store.loaded) {
            item(key = "loading") { SpeechLoadingState(store.message) }
            return@ScaffoldPage
        }
        val settings = store.settings
        val current = if (kind == SpeechModelKind.ASR) asrSpec(settings) else ttsSpec(settings)
        val apply: (LocalSpeechModelSpec) -> Unit = { spec ->
            val next = if (kind == SpeechModelKind.ASR) {
                settings.copy(
                    asr = AsrProvider.LOCAL_MODEL,
                    localSpeech = settings.localSpeech.copy(asrModelId = spec.id),
                )
            } else {
                val config = settings.localSpeech
                val voice = config.ttsVoice.trim().toIntOrNull()
                val normalized = when {
                    spec.voices <= 1 -> config.ttsVoice
                    voice == null || voice !in 0 until spec.voices -> "0"
                    else -> config.ttsVoice
                }
                settings.copy(
                    tts = TtsProvider.LOCAL_MODEL,
                    localSpeech = config.copy(ttsModelId = spec.id, ttsVoice = normalized),
                )
            }
            store.edit(next)
            marketSaveScope.launch { runCatching { SpeechSettingsRepository.save(next) } }
        }
        item(key = "market") {
            SpeechGroupCard(
                title = stringResource(
                    if (kind == SpeechModelKind.ASR) R.string.speech_local_market else R.string.speech_local_voice_market,
                ),
            ) {
                specs.forEach { spec ->
                    LocalSpeechModelRow(
                        spec = spec,
                        manager = manager,
                        selected = spec.id == current.id,
                        onSelect = { apply(spec) },
                        onDeleted = { importGeneration++ },
                    )
                }
            }
        }
        item(key = "import") {
            SpeechGroupCard(title = stringResource(R.string.speech_import_group)) {
                BasicComponent(
                    title = stringResource(R.string.speech_import_title),
                    summary = importing?.let { stringResource(R.string.speech_import_running, it) }
                        ?: stringResource(R.string.speech_import_summary),
                    enabled = importing == null,
                    endActions = if (importing != null) {
                        { InfiniteProgressIndicator(size = 20.dp) }
                    } else {
                        null
                    },
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                )
            }
        }
    }

    EtaWindowDialog(
        show = pendingImport != null,
        title = stringResource(R.string.speech_import_choose),
        summary = pendingImport?.displayName,
        onDismissRequest = { discardPending() },
    ) {
        Column {
            pendingImport?.detection?.families?.forEach { family ->
                BasicComponent(
                    title = family.label,
                    onClick = {
                        val pending = pendingImport ?: return@BasicComponent
                        commitImport(pending, family)
                    },
                )
            }
            BasicComponent(
                title = stringResource(R.string.action_cancel),
                onClick = { discardPending() },
            )
        }
    }
}

private val SpeechModelFamily.label: String
    get() = when (this) {
        SpeechModelFamily.SENSEVOICE -> "SenseVoice"
        SpeechModelFamily.WHISPER -> "Whisper"
        SpeechModelFamily.PARAFORMER -> "Paraformer"
        SpeechModelFamily.MOONSHINE -> "Moonshine"
        SpeechModelFamily.ZIPFORMER -> "Zipformer"
        SpeechModelFamily.KOKORO -> "Kokoro"
        SpeechModelFamily.VITS -> "VITS"
        SpeechModelFamily.MATCHA -> "Matcha"
    }

@Composable
private fun LocalSpeechModelRow(
    spec: LocalSpeechModelSpec,
    manager: LocalSpeechModelManager,
    selected: Boolean,
    onSelect: () -> Unit,
    onDeleted: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val status by remember(manager, spec.id) { manager.status(spec.id) }
        .collectAsState(initial = LocalSpeechModelStatus(installed = manager.installed(spec.id)))
    LaunchedEffect(spec.id) { manager.refresh(spec.id) }
    val sizeMiB = spec.downloadBytes / 1024 / 1024
    BasicComponent(
        title = spec.name,
        summary = when {
            status.downloading -> stringResource(
                R.string.speech_model_downloading_mib,
                status.downloadedBytes / 1024 / 1024,
                status.totalBytes / 1024 / 1024,
            )
            status.error != null -> status.error
            selected && status.installed -> stringResource(R.string.speech_model_in_use)
            status.installed -> stringResource(R.string.speech_model_tap_to_use)
            spec.imported -> spec.detail
            else -> stringResource(R.string.speech_model_detail_download, spec.detail, sizeMiB)
        },
        summaryColor = if (status.error != null) {
            BasicComponentDefaults.summaryColor(color = MiuixTheme.colorScheme.error)
        } else {
            BasicComponentDefaults.summaryColor()
        },
        enabled = !status.downloading,
        onClick = {
            if (status.installed) {
                onSelect()
            } else {
                scope.launch {
                    manager.install(spec.id)
                    if (manager.installed(spec.id)) onSelect()
                }
            }
        },
        endActions = when {
            status.downloading -> {
                { InfiniteProgressIndicator(size = 20.dp) }
            }
            status.installed && !selected -> {
                {
                    TextButton(
                        text = stringResource(R.string.speech_model_delete),
                        onClick = {
                            scope.launch {
                                manager.delete(spec.id)
                                onDeleted()
                            }
                        },
                        minWidth = 0.dp,
                        minHeight = 32.dp,
                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            else -> null
        },
    )
}
