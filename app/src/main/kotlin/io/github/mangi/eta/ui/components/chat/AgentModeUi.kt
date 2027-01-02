package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.model.AgentControlCatalog
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.blur.Backdrop

/** 会话级 Agent 模式面板的状态与回调，由聊天首屏提供，输入栏直接读取。 */
internal data class AgentModeUi(
    val selectedPresetId: String = AgentPresetCatalog.DEFAULT_ID,
    val enabledControlIds: Set<String> = emptySet(),
    val goal: String = "",
    val onSelectPreset: (String) -> Unit = {},
    val onToggleControl: (String, Boolean) -> Unit = { _, _ -> },
    val onClearGoal: () -> Unit = {},
    val onOpenRoleLibrary: () -> Unit = {},
)

internal val LocalAgentModeUi = compositionLocalOf { AgentModeUi() }

@Composable
internal fun AgentModesDialog(
    show: Boolean,
    onDismissRequest: () -> Unit,
    backdrop: Backdrop? = null,
) {
    if (!show) return
    val ui = LocalAgentModeUi.current
    val presets = remember { AgentPresetCatalog.all() }
    val controls = remember { AgentControlCatalog.all() }
    GlassDialog(
        show = show,
        backdrop = backdrop,
        title = "Agent 模式",
        summary = "选择会话预设与扩展控制项；预设由内置或已启用的插件提供。",
        onDismissRequest = onDismissRequest,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (presets.isNotEmpty()) {
                ModeSectionLabel("Agent 预设")
                presets.forEach { preset ->
                    val selected = preset.id == ui.selectedPresetId
                    ModeRow(
                        title = preset.name + if (selected) "  ✓" else "",
                        summary = preset.description,
                        highlighted = selected,
                        onClick = { ui.onSelectPreset(preset.id) },
                    )
                }
            }
            ModeSectionLabel("会话")
            ModeRow(
                title = "角色库 / 绑定会话角色",
                summary = "选择内置或自定义角色，收窄本次会话的能力范围并切换角色提示",
                highlighted = false,
                onClick = { onDismissRequest(); ui.onOpenRoleLibrary() },
            )
            if (ui.goal.isNotBlank()) {
                ModeRow(
                    title = "清除当前目标",
                    summary = ui.goal,
                    highlighted = true,
                    onClick = { ui.onClearGoal() },
                )
            }
            if (controls.isNotEmpty()) {
                ModeSectionLabel("扩展控制项")
                controls.forEach { control ->
                    val enabled = control.id in ui.enabledControlIds
                    ModeRow(
                        title = control.title + if (enabled) "  · 已开启" else "",
                        summary = control.description,
                        highlighted = enabled,
                        onClick = { ui.onToggleControl(control.id, !enabled) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeSectionLabel(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 4.dp),
    )
}

@Composable
private fun ModeRow(
    title: String,
    summary: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                color = if (highlighted) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
            )
            if (summary.isNotBlank()) {
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
