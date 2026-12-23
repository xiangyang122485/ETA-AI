package io.github.mangi.eta.ui.components.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.config.AgentSendMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.model.QueuedMessageUi
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.label
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

private val QueueContainerCornerRadius = 16.dp
private val QueueMenuActionSize = 26.dp
private val QueueExpandedMaxHeight = 148.dp
private val WHITESPACE_REGEX = Regex("\\s+")

/**
 * 悬浮在输入栏正上方的排队消息胶囊。
 *
 * - 单条时保持单行极简形态；多条时默认展示队首预览与计数，点击计数可展开管理全部条目。
 * - 发送方式为「系统默认」时，每条消息都可用「打断 / 引导 / 排队」逐条决定去向；
 *   设置里固定了打断、引导或排队之后，三种逐条按钮不再展示，只保留 ⋮ 菜单的编辑与撤回。
 * - 点击任意排队消息正文即可将其撤回输入框继续修改，无需内嵌二次输入框。
 */
@Composable
internal fun AgentChatQueueStrip(
    queuedMessages: List<QueuedMessageUi>,
    isStreaming: Boolean,
    onInterrupt: (String) -> Unit,
    onGuide: (String) -> Unit,
    onQueue: (String) -> Unit,
    onEdit: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
    sendMode: AgentSendMode = Prefs.agentSendMode(),
) {
    if (queuedMessages.isEmpty()) return

    var expanded by rememberSaveable { mutableStateOf(false) }
    val hasMultiple = queuedMessages.size > 1
    LaunchedEffect(hasMultiple) {
        if (!hasMultiple) expanded = false
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "queue_chevron",
    )
    val first = queuedMessages.first()
    val showModeActions = sendMode == AgentSendMode.SYSTEM

    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(
                color = MiuixTheme.colorScheme.surfaceContainer,
                cornerRadius = QueueContainerCornerRadius,
            )
            .squircleBorder(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f),
                cornerRadius = QueueContainerCornerRadius,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .then(
                        if (hasMultiple) {
                            Modifier.clickable { expanded = !expanded }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 2.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MiuixTheme.colorScheme.primary),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = when {
                        first.immediateInterrupt -> stringResource(R.string.chat_queue_interrupting)
                        hasMultiple -> stringResource(R.string.chat_queue_status_count, queuedMessages.size)
                        else -> stringResource(R.string.chat_queue_status)
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                )
                if (hasMultiple) {
                    Spacer(modifier = Modifier.width(2.dp))
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier
                            .size(14.dp)
                            .rotate(chevronRotation),
                        tint = MiuixTheme.colorScheme.primary,
                    )
                }
            }

            if (!expanded) {
                Spacer(modifier = Modifier.width(6.dp))
                QueuedMessagePreviewText(
                    item = first,
                    onClick = { onEdit(first.id) },
                    modifier = Modifier.weight(1f),
                )
                QueueItemActions(
                    item = first,
                    isStreaming = isStreaming,
                    showModeActions = showModeActions,
                    onInterrupt = { onInterrupt(first.id) },
                    onGuide = { onGuide(first.id) },
                    onQueue = { onQueue(first.id) },
                    onEdit = { onEdit(first.id) },
                    onRemove = { onRemove(first.id) },
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
        }

        AnimatedVisibility(
            visible = expanded && hasMultiple,
            enter = fadeIn(tween(150)) + expandVertically(tween(180)),
            exit = fadeOut(tween(110)) + shrinkVertically(tween(150)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = QueueExpandedMaxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 4.dp),
            ) {
                queuedMessages.forEachIndexed { index, item ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .height(0.5.dp)
                            .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.25f)),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${index + 1}",
                            style = MiuixTheme.textStyles.footnote2,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        QueuedMessagePreviewText(
                            item = item,
                            onClick = { onEdit(item.id) },
                            modifier = Modifier.weight(1f),
                        )
                        QueueItemActions(
                            item = item,
                            isStreaming = isStreaming,
                            showModeActions = showModeActions,
                            onInterrupt = { onInterrupt(item.id) },
                            onGuide = { onGuide(item.id) },
                            onQueue = { onQueue(item.id) },
                            onEdit = { onEdit(item.id) },
                            onRemove = { onRemove(item.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedMessagePreviewText(
    item: QueuedMessageUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val singleLine = item.content.replace(WHITESPACE_REGEX, " ").trim()
    val attachmentCount = item.pendingImages.size + item.pendingFileReferences.size
    val displayText = when {
        singleLine.isNotEmpty() -> singleLine
        item.pendingImages.isNotEmpty() -> stringResource(R.string.chat_queue_images_only, item.pendingImages.size)
        item.pendingFileReferences.isNotEmpty() -> stringResource(R.string.chat_queue_files_only, item.pendingFileReferences.size)
        else -> ""
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Text(
            text = displayText,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (singleLine.isNotEmpty() && attachmentCount > 0) {
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "+$attachmentCount",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun QueueItemActions(
    item: QueuedMessageUi,
    isStreaming: Boolean,
    showModeActions: Boolean,
    onInterrupt: () -> Unit,
    onGuide: () -> Unit,
    onQueue: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (showModeActions) {
            val canGuide = isStreaming &&
                item.content.isNotBlank() &&
                item.pendingImages.isEmpty() &&
                item.pendingFileReferences.isEmpty()
            QueueModeAction(
                text = stringResource(R.string.chat_queue_action_interrupt),
                onClick = onInterrupt,
                highlighted = item.immediateInterrupt,
            )
            QueueModeAction(
                text = stringResource(R.string.chat_queue_action_guide),
                onClick = onGuide,
                enabled = canGuide,
            )
            QueueModeAction(
                text = stringResource(R.string.chat_queue_action_queue),
                onClick = onQueue,
                highlighted = !item.immediateInterrupt,
            )
        }
        Box {
            val menuAnchor = rememberGlassPopupAnchor()
            var menuOpen by remember { mutableStateOf(false) }
            val menuIcon: @Composable () -> Unit = {
                Box(
                    modifier = Modifier.size(QueueMenuActionSize),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.chat_queue_more),
                        modifier = Modifier.size(16.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .padding(start = 2.dp)
                    .clickable { menuOpen = true }
                    .glassPopupAnchor(anchor = menuAnchor, cornerRadius = 13.dp)
                    .glassPopupAnchorContent(menuAnchor),
            ) {
                menuIcon()
            }
            val menuBackdrop = currentGlassOverlayBackdrop()
            if (menuBackdrop != null) {
                TopLayer {
                    GlassTransformPopup(
                        show = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        anchor = menuAnchor,
                        backdrop = menuBackdrop,
                        sizing = GlassPopupSizing(
                            minWidth = 180.dp,
                            maxWidth = 280.dp,
                            safeMargin = 96.dp,
                        ),
                        horizontalAlignment = Alignment.End,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        anchorContent = menuIcon,
                    ) {
                        GlassPopupItem(
                            text = stringResource(R.string.chat_queue_menu_edit),
                            onClick = {
                                menuOpen = false
                                onEdit()
                            },
                        )
                        GlassPopupItem(
                            text = stringResource(R.string.chat_queue_menu_withdraw),
                            onClick = {
                                menuOpen = false
                                onRemove()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueModeAction(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        fontWeight = FontWeight.Medium,
        color = when {
            !enabled -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.35f)
            highlighted -> MiuixTheme.colorScheme.primary
            else -> MiuixTheme.colorScheme.onSurfaceVariantActions
        },
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 4.dp),
    )
}
