package io.github.mangi.eta.ui.components.chat

import android.media.MediaPlayer
import android.widget.Toast
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.audiogen.GeneratedAudioActivityPayload
import io.github.mangi.eta.agent.audiogen.GeneratedAudioStore
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 聊天流中的原生音频卡片：生成中占位、播放控制、保存与分享。 */
@Composable
internal fun GeneratedAudioMessageCard(
    message: ToolActivityMessageUi,
    assistantOverlay: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val payload = remember(message.command) { GeneratedAudioActivityPayload.decode(message.command) }
    val horizontalPad = if (assistantOverlay) 14.dp else 20.dp
    Box(modifier = modifier.fillMaxWidth().padding(horizontal = horizontalPad, vertical = 6.dp)) {
        when (message.status) {
            ToolActivityStatusUi.Running -> AudioGeneratingCard(message.id, payload)
            ToolActivityStatusUi.Success -> {
                if (payload != null && payload.filePath.isNotBlank() && File(payload.filePath).isFile) {
                    GeneratedAudioResultCard(payload)
                } else {
                    AudioNoticeCard(
                        isError = false,
                        title = message.resultSummary ?: stringResource(R.string.audiogen_card_completed),
                        detail = payload?.prompt,
                    )
                }
            }
            ToolActivityStatusUi.Failed, ToolActivityStatusUi.Unknown -> AudioNoticeCard(
                isError = true,
                title = stringResource(R.string.audiogen_card_failed),
                detail = payload?.errorMessage ?: message.outcomeLine() ?: message.resultSummary
                    ?: stringResource(R.string.audiogen_card_failed),
            )
        }
    }
}

@Composable
private fun GeneratedAudioResultCard(payload: GeneratedAudioActivityPayload) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var player by remember(payload.filePath) { mutableStateOf<MediaPlayer?>(null) }
    var ready by remember(payload.filePath) { mutableStateOf(false) }
    var playing by remember(payload.filePath) { mutableStateOf(false) }
    var durationMs by remember(payload.filePath) { mutableIntStateOf(0) }
    var positionMs by remember(payload.filePath) { mutableIntStateOf(0) }
    var scrubbing by remember(payload.filePath) { mutableStateOf(false) }
    var failed by remember(payload.filePath) { mutableStateOf(false) }
    val progress = if (durationMs > 0) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    DisposableEffect(payload.filePath) {
        onDispose {
            runCatching { player?.stop() }
            runCatching { player?.release() }
        }
    }
    LaunchedEffect(player, ready) {
        if (!ready) return@LaunchedEffect
        while (true) {
            delay(200L)
            val current = player ?: break
            if (current.isPlaying && !scrubbing) {
                val duration = runCatching { current.duration }.getOrDefault(durationMs)
                if (duration > 0) durationMs = duration
                val pos = runCatching { current.currentPosition }.getOrDefault(positionMs)
                positionMs = if (duration > 0) pos.coerceIn(0, duration) else pos.coerceAtLeast(0)
            }
        }
    }

    val subtitle = listOfNotNull(
        payload.model.trim().takeIf { it.isNotBlank() },
        payload.voice.trim().takeIf { it.isNotBlank() },
        formatAudioSpeed(payload.speed),
        payload.durationSeconds.takeIf { it > 0 }?.let { "${it}s" },
    ).joinToString(" · ")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainerHigh, cornerRadius = 18.dp)
                .squircleBorder(0.8.dp, MiuixTheme.colorScheme.primary.copy(alpha = 0.22f), 18.dp)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                        .clickable {
                            if (failed) return@clickable
                            val current = player
                            if (current == null) {
                                val created = MediaPlayer()
                                try {
                                    created.setDataSource(payload.filePath)
                                    created.setOnPreparedListener { mp ->
                                        player = mp
                                        ready = true
                                        durationMs = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
                                        mp.start()
                                        playing = true
                                    }
                                    created.setOnCompletionListener {
                                        playing = false
                                        positionMs = 0
                                        runCatching { it.seekTo(0) }
                                    }
                                    created.setOnErrorListener { _, _, _ ->
                                        failed = true
                                        playing = false
                                        true
                                    }
                                    created.prepareAsync()
                                    player = created
                                } catch (_: Exception) {
                                    failed = true
                                    runCatching { created.release() }
                                }
                            } else if (ready) {
                                if (current.isPlaying) {
                                    current.pause()
                                    positionMs = runCatching { current.currentPosition }.getOrDefault(positionMs)
                                    playing = false
                                } else {
                                    if (durationMs > 0 && positionMs >= durationMs - 150) {
                                        current.seekTo(0)
                                        positionMs = 0
                                    }
                                    current.start()
                                    playing = true
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (playing) R.string.audiogen_card_pause else R.string.audiogen_card_play,
                        ),
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.size(26.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = stringResource(R.string.audiogen_card_result_title),
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (failed) stringResource(R.string.audiogen_card_play_failed)
                        else subtitle.ifBlank { stringResource(R.string.audiogen_card_result_title) },
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (failed) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = formatPlaybackTime(positionMs, durationMs),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .pointerInput(player, ready, durationMs) {
                            awaitEachGesture {
                                fun seekAt(x: Float) {
                                    val current = player ?: return
                                    if (!ready || durationMs <= 0) return
                                    val target = seekTargetMs(seekFractionAt(x, size.width), durationMs)
                                    positionMs = target
                                    runCatching { current.seekTo(target) }
                                }
                                val down = awaitFirstDown(requireUnconsumed = false)
                                if (ready && durationMs > 0) {
                                    scrubbing = true
                                    seekAt(down.position.x)
                                }
                                down.consume()
                                var active = true
                                while (active) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change != null && change.pressed) {
                                        seekAt(change.position.x)
                                        change.consume()
                                    } else {
                                        active = false
                                    }
                                }
                                scrubbing = false
                                if (ready) {
                                    player?.let { current ->
                                        positionMs = runCatching { current.currentPosition }
                                            .getOrDefault(positionMs)
                                            .coerceAtLeast(0)
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f)),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MiuixTheme.colorScheme.primary),
                    )
                }
            }
            if (payload.prompt.isNotBlank()) {
                Text(
                    text = payload.prompt,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AudioCardAction(
                icon = Icons.Rounded.Download,
                label = stringResource(R.string.audiogen_card_save),
                onClick = {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            GeneratedAudioStore.saveToSystemAudio(context, payload.filePath)
                        }
                        Toast.makeText(
                            context,
                            if (result.isSuccess) context.getString(R.string.audiogen_card_saved)
                            else context.getString(R.string.audiogen_card_save_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
            AudioCardAction(
                icon = Icons.Rounded.Share,
                label = stringResource(R.string.audiogen_card_share),
                onClick = {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            GeneratedAudioStore.shareAudio(context, payload.filePath)
                        }
                        if (result.isFailure) {
                            Toast.makeText(context, context.getString(R.string.audiogen_card_share_failed), Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun AudioCardAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 生成中的音频卡片：与图片、视频占位保持一致的耗时、参数摘要与提示词反馈。 */
@Composable
private fun AudioGeneratingCard(
    messageId: String,
    payload: GeneratedAudioActivityPayload?,
) {
    var elapsedSeconds by remember(messageId) { mutableIntStateOf(0) }
    LaunchedEffect(messageId) {
        while (true) {
            delay(1_000L)
            elapsedSeconds += 1
        }
    }
    val transition = rememberInfiniteTransition(label = "gen_audio_placeholder")
    val pulse by transition.animateFloat(
        initialValue = 0.42f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "gen_audio_pulse",
    )
    val meta = remember(payload) { audioGenerationMeta(payload) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainerHigh, cornerRadius = 18.dp)
            .squircleBorder(0.8.dp, MiuixTheme.colorScheme.primary.copy(alpha = 0.22f), 18.dp)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                    .alpha(pulse),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.audiogen_card_generating),
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.audiogen_card_elapsed, elapsedSeconds),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!payload?.prompt.isNullOrBlank()) {
            Text(
                text = payload?.prompt.orEmpty(),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                text = stringResource(R.string.audiogen_card_generating_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

internal fun formatAudioSpeed(speed: Float): String? {
    if (!speed.isFinite() || abs(speed - 1f) <= 0.01f) return null
    return String.format(Locale.US, "%.1fx", speed)
}

internal fun audioGenerationMeta(payload: GeneratedAudioActivityPayload?): String {
    if (payload == null) return ""
    return listOfNotNull(
        payload.voice.trim().takeIf { it.isNotBlank() },
        formatAudioSpeed(payload.speed),
        payload.model.trim().takeIf { it.isNotBlank() },
    ).joinToString(" · ")
}

@Composable
private fun AudioNoticeCard(
    isError: Boolean,
    title: String,
    detail: String?,
    showProgress: Boolean = false,
) {
    val tint = if (isError) StatusError else MiuixTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainer, cornerRadius = 16.dp)
            .squircleBorder(0.6.dp, tint.copy(alpha = 0.24f), 16.dp)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Medium),
                color = MiuixTheme.colorScheme.onSurface,
            )
        }
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showProgress) {
            Text(
                text = stringResource(R.string.audiogen_card_generating_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
