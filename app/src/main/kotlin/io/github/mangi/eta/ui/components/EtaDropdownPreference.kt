package io.github.mangi.eta.ui.components

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import io.github.mangi.eta.ui.app.LocalTopLayer
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassPopupVisuals
import top.yukonga.miuix.kmp.glass.glassPopupAnchorRow
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.PopupLayout

/**
 * 设置页下拉行。弹层使用 Miuix 原生 [GlassDropdownPopup]：
 * 值区域作为形变锚点，展开时直接由该区域弹性长成选项面板。
 */
@Composable
internal fun EtaDropdownPreference(
    title: String,
    items: List<DropdownItem>,
    selectedIndex: Int,
    startAction: (@Composable () -> Unit)? = null,
    summary: String? = null,
    modifier: Modifier = Modifier,
    bottomAction: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    @Suppress("UNUSED_PARAMETER") useWindow: Boolean = true,
    infoAction: (() -> Unit)? = null,
    backdrop: Backdrop? = currentGlassOverlayBackdrop(),
    onSelectedIndexChange: (Int) -> Unit,
) {
    // 不用 rememberSaveable：进程重建后不应把上次打开的下拉原样恢复，
    // 否则弹层会在首帧就带着玻璃背景展开，容易触发渲染层自引用。
    var expanded by remember { mutableStateOf(false) }
    val present = remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    val anchor = rememberGlassPopupAnchor()
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val available = enabled && items.isNotEmpty()
    val haptics = LocalHapticFeedback.current
    val currentOnSelected by rememberUpdatedState(onSelectedIndexChange)
    LaunchedEffect(available) {
        if (!available) expanded = false
    }
    LaunchedEffect(expanded) {
        if (expanded) {
            // 先让弹层以收起状态组合一帧，再触发展开，保证形变动画从锚点开始。
            withFrameNanos { }
            shown = true
        } else {
            shown = false
            if (present.value) {
                delay(DropdownPopupExitDelayMs)
                present.value = false
            }
        }
    }
    val color = if (available) MiuixTheme.colorScheme.onSurfaceVariantActions
        else MiuixTheme.colorScheme.disabledOnSurface

    EtaPreferenceRow(
        title = title,
        summary = summary,
        modifier = modifier
            .glassPopupAnchorRow(anchor)
            .onGloballyPositioned { rowBounds = it.boundsInWindow() },
        bottomAction = bottomAction,
        startAction = startAction,
        enabled = available,
        holdDownState = expanded && available,
        interaction = Modifier.clickable(enabled = available, role = Role.DropdownList) {
            if (!expanded) present.value = true
            expanded = !expanded
            if (expanded) {
                haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            }
        },
    ) {
        items.getOrNull(selectedIndex)?.text?.let { value ->
            Text(
                text = value,
                modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
                style = MiuixTheme.textStyles.body2,
                color = color,
                textAlign = TextAlign.End,
            )
        }
        Row(modifier = Modifier.glassPopupAnchorValue(anchor)) {
            if (infoAction != null) EtaInfoBadge(onClick = infoAction)
            DropdownArrowEndAction(actionColor = color)
        }
    }

    val popupBody: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {
        GlassDropdownPopup(
            show = shown && available,
            onDismissRequest = { expanded = false },
            anchorBounds = rowBounds,
            backdrop = backdrop,
            anchor = anchor,
            sizing = GlassPopupSizing(),
            visuals = GlassPopupDefaults.visuals(),
        ) {
            items.forEachIndexed { index, item ->
                GlassPopupItem(
                    text = item.text,
                    summary = item.summary,
                    enabled = item.enabled,
                    selected = index == selectedIndex,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        expanded = false
                        currentOnSelected(index)
                        item.onClick?.invoke()
                    },
                )
            }
        }
    }

    if (LocalTopLayer.current != null) {
        // 仅在展开/退场期间挂载弹层，避免一页里每个下拉都常驻一个玻璃层导致渲染树过深。
        if (present.value) TopLayer(content = popupBody)
    } else if (present.value) {
        PopupLayout(
            visible = present,
            enableWindowDim = false,
            enableBackHandler = false,
            enterTransition = EnterTransition.None,
            exitTransition = ExitTransition.None,
            renderInRootScaffold = true,
        ) {
            Box(modifier = Modifier.fillMaxSize(), content = popupBody)
        }
    }
}

private const val DropdownPopupExitDelayMs = 420L

@Composable
internal fun EtaInfoBadge(onClick: () -> Unit) {
    val color = MiuixTheme.colorScheme.onSurfaceVariantActions
    Box(
        modifier = Modifier
            .padding(end = 8.dp)
            .size(18.dp)
            .clip(CircleShape)
            .border(1.dp, color, CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "!",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = color,
        )
    }
}

@Composable
internal fun EtaWindowSpinnerPreference(
    title: String,
    items: List<DropdownItem>,
    selectedIndex: Int,
    summary: String? = null,
    startAction: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    onSelectedIndexChange: (Int) -> Unit,
) = EtaDropdownPreference(
    title = title, items = items, selectedIndex = selectedIndex, summary = summary,
    startAction = startAction, enabled = enabled, useWindow = true,
    onSelectedIndexChange = onSelectedIndexChange,
)

@Composable
internal fun EtaOverlayDropdownPreference(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    summary: String? = null,
    startAction: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    infoAction: (() -> Unit)? = null,
    onSelectedIndexChange: (Int) -> Unit,
) = EtaDropdownPreference(
    title = title, items = items.map { DropdownItem(text = it) }, selectedIndex = selectedIndex,
    summary = summary, startAction = startAction, enabled = enabled, useWindow = false,
    infoAction = infoAction,
    onSelectedIndexChange = onSelectedIndexChange,
)
