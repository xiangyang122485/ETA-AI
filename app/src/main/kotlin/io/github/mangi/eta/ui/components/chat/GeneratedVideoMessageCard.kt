package io.github.mangi.eta.ui.components.chat

import android.widget.Toast
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Share
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.videogen.GeneratedVideoActivityPayload
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 聊天流中的原生 AI 视频卡片：生成中占位、成片播放与保存分享。 */
@Composable
internal fun GeneratedVideoMessageCard(
    message: ToolActivityMessageUi,
    assistantOverlay: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val payload = remember(message.command) { GeneratedVideoActivityPayload.decode(message.command) }
    val horizontalPad = if (assistantOverlay) 14.dp else 20.dp
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPad, vertical = 6.dp),
    ) {
        when (message.status) {
            ToolActivityStatusUi.Running -> VideoGeneratingCard(message.id, payload)
            ToolActivityStatusUi.Success -> {
                if (payload != null && payload.filePath.isNotBlank() && File(payload.filePath).isFile) {
                    GeneratedVideoResultCard(payload)
                } else {
                    VideoStatusNotice(
                        isError = false,
                        title = message.resultSummary ?: stringResource(R.string.videogen_card_completed),
                        detail = payload?.prompt,
                    )
                }
            }
            ToolActivityStatusUi.Failed, ToolActivityStatusUi.Unknown -> {
                VideoStatusNotice(
                    isError = true,
                    title = stringResource(R.string.videogen_card_failed),
                    detail = payload?.errorMessage
                        ?: message.outcomeLine()
                        ?: message.resultSummary
                        ?: stringResource(R.string.videogen_card_failed),
                )
            }
        }
    }
}

@Composable
private fun VideoGeneratingCard(
    messageId: String,
    payload: GeneratedVideoActivityPayload?,
) {
    var elapsedSeconds by remember(messageId) { mutableIntStateOf(0) }
    LaunchedEffect(messageId) {
        while (true) {
            delay(1_000L)
            elapsedSeconds += 1
        }
    }
    val transition = rememberInfiniteTransition(label = "gen_video_placeholder")
    val pulse by transition.animateFloat(
        initialValue = 0.42f,
        targetValue = 0.95f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "gen_video_pulse",
    )
    val meta = listOfNotNull(
        payload?.aspectRatio?.takeIf { it.isNotBlank() },
        payload?.durationSeconds?.takeIf { it > 0 }?.let { "${it}s" },
        payload?.resolution?.takeIf { it.isNotBlank() && it != "720p" },
    ).joinToString(" · ")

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
                    imageVector = Icons.Rounded.Movie,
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
                    text = stringResource(R.string.videogen_card_generating),
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.videogen_card_elapsed, elapsedSeconds),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        if (!payload?.prompt.isNullOrBlank()) {
            Text(
                text = payload?.prompt.orEmpty(),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun GeneratedVideoResultCard(payload: GeneratedVideoActivityPayload) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val subtitle = listOfNotNull(
        payload.model.takeIf { it.isNotBlank() },
        payload.aspectRatio.takeIf { it.isNotBlank() },
        payload.durationSeconds.takeIf { it > 0 }?.let { "${it}s" },
    ).joinToString(" · ")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RichVideoCard(
            source = payload.filePath,
            title = stringResource(R.string.videogen_card_result_title),
            subtitle = subtitle.takeIf { it.isNotBlank() },
            poster = null,
            durationSeconds = payload.durationSeconds,
            modifier = Modifier.fillMaxWidth(),
        )
        if (payload.prompt.isNotBlank()) {
            Text(
                text = payload.prompt,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VideoCardAction(
                icon = Icons.Rounded.Download,
                label = stringResource(R.string.videogen_card_save),
                onClick = {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            GeneratedVideoStore.saveToSystemGallery(context, payload.filePath)
                        }
                        Toast.makeText(
                            context,
                            if (result.isSuccess) {
                                context.getString(R.string.videogen_card_saved)
                            } else {
                                context.getString(R.string.videogen_card_save_failed)
                            },
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
            VideoCardAction(
                icon = Icons.Rounded.Share,
                label = stringResource(R.string.videogen_card_share),
                onClick = {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            GeneratedVideoStore.shareVideo(context, payload.filePath)
                        }
                        if (result.isFailure) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.videogen_card_share_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun VideoCardAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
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

@Composable
private fun VideoStatusNotice(isError: Boolean, title: String, detail: String?) {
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
                imageVector = if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.Movie,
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
    }
}