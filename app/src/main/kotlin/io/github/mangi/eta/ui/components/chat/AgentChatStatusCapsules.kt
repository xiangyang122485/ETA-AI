package io.github.mangi.eta.ui.components.chat

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.border
import androidx.compose.ui.draw.rotate
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.plan.PlanItem
import io.github.mangi.eta.agent.plan.PlanSnapshot
import io.github.mangi.eta.agent.plan.PlanStatus
import io.github.mangi.eta.agent.subagent.SubagentActivitySnapshot
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.subagentNameLabel
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class SubagentCapsuleUi(
    val messageId: String,
    val snapshot: SubagentActivitySnapshot,
    val running: Boolean,
)

/**
 * 输入框上方的悬浮胶囊行：计划账、运行中的子智能体，以及「回到最底部」圆球。
 *
 * 整行以屏幕中线为轴居中，成员按需出现/让位；[statusHidden] 为 true 时（语音输入、
 * 排队条在场）只让出状态胶囊，圆球保持可用。
 */
@Composable
internal fun AgentChatStatusCapsules(
    plan: PlanSnapshot?,
    subagents: List<SubagentCapsuleUi>,
    onOpenSubagent: (SubagentCapsuleUi) -> Unit,
    showBackToBottom: Boolean,
    onBackToBottom: () -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    statusHidden: Boolean = false,
    isRunning: Boolean = false,
) {
    // 已完成的计划保留为归档摘要（显示「全部完成」），不再一完成就消失。
    val visiblePlan = plan?.takeIf { snapshot -> snapshot.items.isNotEmpty() }
    val showPlan = !statusHidden && visiblePlan != null
    val showSubagents = !statusHidden && subagents.isNotEmpty()
    // 计划胶囊是主状态条；有它时把子智能体收进胶囊详情，避免输入框上方挂一排胶囊。
    val showSubagentCapsule = showSubagents && !showPlan
    val anyVisible = showPlan || showSubagentCapsule || showBackToBottom
    val bottomGap by animateDpAsState(
        targetValue = if (anyVisible) 8.dp else 0.dp,
        animationSpec = tween(180),
        label = "capsuleRowGap",
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = bottomGap),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(
            visible = showBackToBottom,
            enter = capsuleEnter(),
            exit = capsuleExit(),
        ) {
            Box {
                GlassIconButton(
                    onClick = onBackToBottom,
                    backdrop = backdrop,
                    size = 40.dp,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowDownward,
                        contentDescription = stringResource(R.string.ui_back_to_bottom_32282e),
                        modifier = Modifier.size(18.dp),
                        tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = showPlan,
            enter = capsuleEnter(),
            exit = capsuleExit(),
        ) {
            Box {
                visiblePlan?.let {
                    PlanCapsule(
                        plan = it,
                        backdrop = backdrop,
                        isRunning = isRunning,
                        subagents = subagents,
                        onOpenSubagent = onOpenSubagent,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = showSubagentCapsule,
            enter = capsuleEnter(),
            exit = capsuleExit(),
        ) {
            Box {
                SubagentCapsule(
                    subagents = subagents,
                    onOpenSubagent = onOpenSubagent,
                    backdrop = backdrop,
                )
            }
        }
    }
}

/** 胶囊出现/消失时从底部弹起、缩回底部，保持 ETA 的弹性手感。 */
@Composable
private fun capsuleEnter(): EnterTransition =
    fadeIn(animationSpec = tween(120)) +
        scaleIn(
            animationSpec = spring(
                dampingRatio = 0.62f,
                stiffness = 700f,
            ),
            initialScale = 0.6f,
            transformOrigin = TransformOrigin(0.5f, 1f),
        )

@Composable
private fun capsuleExit(): ExitTransition =
    fadeOut(animationSpec = tween(90)) +
        scaleOut(
            animationSpec = tween(120),
            targetScale = 0.86f,
            transformOrigin = TransformOrigin(0.5f, 1f),
        )

private enum class PlanCapsuleState {
    IDLE,
    RUNNING,
    COMPLETED,
    PAUSED,
}

@Composable
private fun PlanCapsule(
    plan: PlanSnapshot,
    backdrop: Backdrop?,
    isRunning: Boolean,
    subagents: List<SubagentCapsuleUi>,
    onOpenSubagent: (SubagentCapsuleUi) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var anchorHeightPx by remember { mutableIntStateOf(0) }
    val anchor = rememberGlassPopupAnchor()
    val total = plan.items.size
    val done = plan.items.count { it.status == PlanStatus.DONE }
    val currentTitle = plan.items.firstOrNull { it.status == PlanStatus.DOING }?.title?.trim().orEmpty()
    val state = when {
        total > 0 && done == total -> PlanCapsuleState.COMPLETED
        isRunning && currentTitle.isNotEmpty() -> PlanCapsuleState.RUNNING
        isRunning -> PlanCapsuleState.IDLE
        else -> PlanCapsuleState.PAUSED
    }
    val label = when (state) {
        PlanCapsuleState.COMPLETED -> stringResource(R.string.agent_status_plan_capsule_completed, done, total)
        PlanCapsuleState.RUNNING -> stringResource(R.string.agent_status_plan_capsule_running, done, total, currentTitle)
        PlanCapsuleState.PAUSED -> stringResource(R.string.agent_status_plan_capsule_paused, done, total)
        PlanCapsuleState.IDLE -> stringResource(R.string.agent_status_plan_capsule, done, total)
    }
    val progress by animateFloatAsState(
        targetValue = if (total > 0) done.toFloat() / total else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 300f),
        label = "planCapsuleProgress",
    )
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxLabelWidth = (screenWidthDp - 150).coerceIn(96, 236).dp
    val chevronRotation by animateFloatAsState(
        targetValue = if (open) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 380f),
        label = "planCapsuleChevron",
    )
    val detail = when (state) {
        PlanCapsuleState.COMPLETED -> stringResource(R.string.agent_status_plan_detail_completed, done, total)
        PlanCapsuleState.RUNNING -> stringResource(R.string.agent_status_plan_detail_running, done, total, currentTitle)
        PlanCapsuleState.PAUSED -> stringResource(R.string.agent_status_plan_detail_paused, done, total)
        PlanCapsuleState.IDLE -> stringResource(R.string.agent_status_plan_detail, done, total)
    }
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .height(30.dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Checklist,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = pillTint(open),
            )
            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                modifier = Modifier.widthIn(max = maxLabelWidth),
                style = capsuleTextStyle(),
                color = pillTint(open),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            androidx.compose.foundation.layout.Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (dark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.10f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(MiuixTheme.colorScheme.primary),
                )
            }
            androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(chevronRotation),
                tint = pillTint(open),
            )
        }
    }
    Box(
        modifier = modifier
            .onSizeChanged { anchorHeightPx = it.height }
            .glassPopupAnchor(anchor = anchor, cornerRadius = 16.dp)
            .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f))
            .clip(RoundedCornerShape(16.dp))
            .background(if (open) activePillBackground() else MiuixTheme.colorScheme.surfaceContainer)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = { open = !open },
            )
            .glassPopupAnchorContent(anchor),
    ) {
        content()
        CapsulePopup(
            show = open,
            onDismiss = { open = false },
            anchor = anchor,
            anchorContent = content,
            backdrop = backdrop,
            anchorHeightPx = anchorHeightPx,
            estimatedHeight = (plan.items.size * 29 + (plan.items.size - 1).coerceAtLeast(0) * 2 + 72 + if (subagents.isNotEmpty()) 44 else 0).dp,
            content = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Checklist,
                        contentDescription = null,
                        modifier = Modifier.size(21.dp),
                        tint = MiuixTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = stringResource(R.string.agent_status_plan_title),
                            style = MiuixTheme.textStyles.title3.copy(fontSize = 17.sp, lineHeight = 22.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = detail,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "$done/$total",
                        modifier = Modifier
                            .clip(RoundedCornerShape(11.dp))
                            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.13f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(MiuixTheme.colorScheme.primary),
                    )
                }
                if (subagents.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.08f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.Button,
                            ) {
                                open = false
                                subagents.firstOrNull()?.let(onOpenSubagent)
                            }
                            .padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Hub,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MiuixTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.agent_status_plan_subagents, subagents.size),
                            modifier = Modifier.weight(1f),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MiuixTheme.colorScheme.primary.copy(alpha = 0.72f),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .background(if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.08f)),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    plan.items.forEach { item -> PlanRow(item) }
                }
            },
        )
    }
}

@Composable
private fun PlanRow(item: PlanItem) {
    val doing = item.status == PlanStatus.DOING
    val done = item.status == PlanStatus.DONE
    val color = when (item.status) {
        PlanStatus.DONE -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f)
        PlanStatus.BLOCKED -> StatusError
        else -> MiuixTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (doing) MiuixTheme.colorScheme.primary.copy(alpha = 0.07f) else Color.Transparent)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.padding(top = 1.dp)) {
            PlanStatusMark(item.status)
        }
        Text(
            text = item.title,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2.copy(
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = if (doing) FontWeight.Medium else FontWeight.Normal,
            ),
            color = color,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlanStatusMark(status: PlanStatus) {
    AnimatedContent(
        targetState = status,
        transitionSpec = {
            (fadeIn(tween(150)) + scaleIn(initialScale = 0.65f, animationSpec = spring(dampingRatio = 0.72f, stiffness = 520f))) togetherWith
                (fadeOut(tween(100)) + scaleOut(targetScale = 0.8f, animationSpec = tween(100)))
        },
        label = "planRowStatusMark",
    ) { current ->
        val size = 14.dp
        when (current) {
            PlanStatus.DONE -> Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(9.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
            }
            PlanStatus.DOING -> Box(
                modifier = Modifier
                    .size(size)
                    .border(1.8.dp, MiuixTheme.colorScheme.primary.copy(alpha = 0.65f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(MiuixTheme.colorScheme.primary),
                )
            }
            PlanStatus.BLOCKED -> Box(
                modifier = Modifier
                    .size(size)
                    .border(1.8.dp, StatusError.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(StatusError),
                )
            }
            PlanStatus.PENDING -> Box(
                modifier = Modifier
                    .size(size)
                    .border(1.5.dp, MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.5f), CircleShape),
            )
        }
    }
}

@Composable
private fun SubagentCapsule(
    subagents: List<SubagentCapsuleUi>,
    onOpenSubagent: (SubagentCapsuleUi) -> Unit,
    backdrop: Backdrop?,
) {
    var open by remember { mutableStateOf(false) }
    var anchorHeightPx by remember { mutableIntStateOf(0) }
    val anchor = rememberGlassPopupAnchor()
    val label = stringResource(R.string.agent_status_subagent_capsule, subagents.size)
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .height(32.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Hub,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = pillTint(open),
            )
            Text(
                text = label,
                style = capsuleTextStyle(),
                color = pillTint(open),
                maxLines = 1,
            )
        }
    }
    Box(
        modifier = Modifier
            .onSizeChanged { anchorHeightPx = it.height }
            .glassPopupAnchor(anchor = anchor, cornerRadius = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (open) activePillBackground() else MiuixTheme.colorScheme.surfaceContainer)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = { open = !open },
            )
            .glassPopupAnchorContent(anchor),
    ) {
        content()
        CapsulePopup(
            show = open,
            onDismiss = { open = false },
            anchor = anchor,
            anchorContent = content,
            backdrop = backdrop,
            anchorHeightPx = anchorHeightPx,
            estimatedHeight = (subagents.size * 44 + 52).dp,
            content = {
                Text(
                    text = stringResource(R.string.agent_status_subagent_title),
                    style = MiuixTheme.textStyles.title3,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    subagents.forEach { item ->
                        SubagentRow(
                            item = item,
                            onClick = {
                                open = false
                                onOpenSubagent(item)
                            },
                        )
                    }
                }
            },
        )
    }
}

@Composable
private fun SubagentRow(item: SubagentCapsuleUi, onClick: () -> Unit) {
    val snapshot = item.snapshot
    val title = snapshot.description.ifBlank { snapshot.subagentType.ifBlank { "子智能体" } }
    val typeLabel = subagentNameLabel(snapshot.subagentType).ifBlank { "子智能体" }
    val subtitle = snapshot.currentAction.takeIf { it.isNotBlank() }
        ?: if (snapshot.toolStepCount > 0) {
            stringResource(R.string.agent_status_subagent_steps, snapshot.toolStepCount)
        } else {
            stringResource(R.string.subagent_status_running)
        }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = typeLabel,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                )
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.8f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun CapsulePopup(
    show: Boolean,
    onDismiss: () -> Unit,
    anchor: GlassPopupAnchor,
    anchorContent: @Composable () -> Unit,
    backdrop: Backdrop?,
    anchorHeightPx: Int,
    estimatedHeight: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    // GlassTransformPopup 的 gap 是“面板顶边相对锚点顶边”的位移：
    // 面板在上方展开时，底边对齐原胶囊底边（即锚点底边），只替换胶囊所在的一格高度。
    var measuredHeightPx by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val resolvedAnchorHeightPx = if (anchorHeightPx > 0) {
        anchorHeightPx.toFloat()
    } else {
        with(density) { 34.dp.toPx() }
    }
    val effectiveHeightPx = if (measuredHeightPx > 0f) measuredHeightPx else with(density) { estimatedHeight.toPx() }
    val aboveGap = with(density) { -((effectiveHeightPx - resolvedAnchorHeightPx) / density.density).dp }
    val overlayBackdrop = currentGlassOverlayBackdrop() ?: backdrop
    if (overlayBackdrop != null) {
        TopLayer {
            GlassTransformPopup(
                show = show,
                onDismissRequest = onDismiss,
                anchor = anchor,
                backdrop = overlayBackdrop,
                gap = aboveGap,
                sizing = GlassPopupSizing(
                    minWidth = 300.dp,
                    maxWidth = 340.dp,
                    maxHeight = 448.dp,
                ),
                onMeasured = { measuredHeightPx = it.height },
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                anchorContent = anchorContent,
                content = content,
            )
        }
    } else {
        FallbackCapsulePopup(
            show = show,
            onDismiss = onDismiss,
            anchor = anchor,
            anchorContent = anchorContent,
            backdrop = backdrop,
            content = content,
        )
    }
}

@Composable
private fun FallbackCapsulePopup(
    show: Boolean,
    onDismiss: () -> Unit,
    anchor: GlassPopupAnchor,
    anchorContent: @Composable () -> Unit,
    backdrop: Backdrop?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val visibleState = remember { MutableTransitionState(false) }
    visibleState.targetState = show
    if (!show && !visibleState.currentState) return
    val density = LocalDensity.current
    val popupWidth = (LocalConfiguration.current.screenWidthDp - 48).coerceIn(280, 340).dp
    val enter = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enter.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 420f))
    }
    Popup(
        popupPositionProvider = remember(density) { CapsulePositionProvider(density) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        AnimatedVisibility(
            visibleState = visibleState,
            enter = fadeIn(animationSpec = tween(60)),
            exit = fadeOut(animationSpec = tween(90)) +
                scaleOut(
                    animationSpec = tween(110),
                    targetScale = 0.9f,
                    transformOrigin = TransformOrigin(0.5f, 1f),
                ),
        ) {
            val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
            val panelShape = RoundedCornerShape(22.dp)
            val panelColor = if (dark) Color(0xFF1C1C1E) else Color.White
            val panelBorder = if (dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
            Column(
                modifier = Modifier
                    .width(popupWidth)
                    .heightIn(max = 448.dp)
                    .graphicsLayer {
                        val p = enter.value.coerceIn(0f, 1f)
                        alpha = p
                        scaleX = 0.94f + 0.06f * p
                        scaleY = 0.18f + 0.82f * p
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    }
                    .dropShadow(
                        shape = panelShape,
                        shadow = Shadow(radius = 24.dp, color = Color.Black, alpha = 0.22f),
                    )
                    .clip(panelShape)
                    .background(panelColor)
                    .border(1.dp, panelBorder, panelShape)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun pillTint(open: Boolean): Color = if (open) {
    MiuixTheme.colorScheme.primary
} else {
    MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.82f)
}

@Composable
private fun activePillBackground(): Color = MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)

@Composable
private fun capsuleTextStyle(): TextStyle = MiuixTheme.textStyles.footnote1.copy(
    fontSize = 13.sp,
    lineHeight = 18.sp,
    fontWeight = FontWeight.Medium,
)

private class CapsulePositionProvider(
    density: Density,
) : PopupPositionProvider {
    private val marginPx = with(density) { 12.dp.roundToPx() }
    private val verticalGapPx = with(density) { 8.dp.roundToPx() }

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val minX = marginPx
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(minX)
        val centeredX = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        val x = centeredX.coerceIn(minX, maxX)
        val aboveY = anchorBounds.top - popupContentSize.height - verticalGapPx
        val y = aboveY.coerceAtLeast(marginPx)
        return IntOffset(x, y)
    }
}
