package io.github.mangi.eta.ui.components.pane

import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.PopupLayout
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.glassPopupAnchorRow
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import kotlinx.coroutines.delay
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.app.LocalTopLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.Rect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.RowScope
import top.yukonga.miuix.kmp.basic.Icon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.plugin.AgentWorkflowDescriptor
import io.github.mangi.eta.plugin.ContextSourceDescriptor
import io.github.mangi.eta.ui.model.AgentModelOptionUi
import io.github.mangi.eta.ui.components.chat.DshGoSessionActionsSection
import io.github.mangi.eta.ui.model.latestContextUsage
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ConversationInfoPane(
    title: String?,
    sessionId: String? = null,
    model: AgentModelOptionUi?,
    agentPreset: io.github.mangi.eta.agent.model.AgentPresetProfile? = null,
    onSelectAgentPreset: (String) -> Unit = {},
    onRenameConversation: (String) -> Unit = {},
    messages: List<AgentChatMessageUi>,
    isStreaming: Boolean,
    surfaceRevision: Long,
    workflows: List<AgentWorkflowDescriptor>,
    selectedWorkflowId: String?,
    contextSources: List<ContextSourceDescriptor>,
    selectedContextSource: ContextSourceDescriptor?,
    onOpenModels: () -> Unit,
    onRunFeature: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val pages = remember(surfaceRevision) { EtaKernel.uiPages() }
    val features = remember(surfaceRevision) { EtaKernel.features() }
    val usage = remember(messages, model) { latestContextUsage(messages, model) }
    val stats = usage.sessionStats
    Column(
        modifier = modifier.fillMaxHeight()
            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top))
            .clip(RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp)),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            GlassSegmentedTabRow(
                tabs = listOf(stringResource(R.string.conversation_info_tab), stringResource(R.string.conversation_extensions_tab)),
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
                backdrop = currentGlassOverlayBackdrop() ?: rememberLayerBackdrop(),
                surfaceAlpha = 0f,
                modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth(),
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val contextRatio = if (usage.contextTokens != null && usage.contextWindow != null && usage.contextWindow > 0) {
                (usage.contextTokens.toFloat() / usage.contextWindow.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            if (selectedTab == 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title?.takeIf(String::isNotBlank) ?: stringResource(R.string.action_new_conversation),
                        style = MiuixTheme.textStyles.title2,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!sessionId.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) { onRenameConversation(sessionId) }
                                .padding(6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = stringResource(R.string.conversation_rename_title),
                                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                PaneSection(stringResource(R.string.conversation_info_section_session)) {
                    InfoCard {
                        AgentPresetInfoRow(agentPreset, onSelectAgentPreset, surfaceRevision)
                        HorizontalDivider()
                        InfoModelRow(
                            label = stringResource(R.string.conversation_dock_models),
                            value = model?.displayName ?: stringResource(R.string.conversation_model_unconfigured),
                            onClick = onOpenModels,
                        )
                        HorizontalDivider()
                        InfoRow(
                            label = stringResource(R.string.conversation_info_status),
                            value = if (isStreaming) stringResource(R.string.chat_queue_interrupting) else stringResource(R.string.conversation_info_idle),
                        )
                    }
                }

                PaneSection(stringResource(R.string.conversation_info_section_usage)) {
                    InfoCard {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                StatValue(stats.turns.toString(), stringResource(R.string.conversation_info_turns), Modifier.weight(1f))
                                StatValue(stats.steps.toString(), stringResource(R.string.conversation_info_steps), Modifier.weight(1f))
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                StatValue(if (stats.hasTokenUsage) "${stats.totalTokens}" else "—", stringResource(R.string.conversation_info_token_usage), Modifier.weight(1f))
                                StatValue(
                                    if (stats.decodeMs > 0 && stats.decodeTokens > 0) "${(stats.decodeTokens * 1000.0 / stats.decodeMs).toInt()} tok/s" else "—",
                                    stringResource(R.string.conversation_info_output_speed),
                                    Modifier.weight(1f),
                                )
                            }
                        }
                        HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_contextual_usage_d12810),
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (usage.contextTokens != null && usage.contextWindow != null && usage.contextWindow > 0) {
                                        "${usage.contextTokens} / ${usage.contextWindow} · ${(contextRatio!! * 100).toInt()}%"
                                    } else {
                                        "—"
                                    },
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                            }
                            if (contextRatio != null) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(MiuixTheme.colorScheme.surfaceContainerHigh),
                                ) {
                                    if (contextRatio > 0f) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(contextRatio)
                                                .height(6.dp)
                                                .background(MiuixTheme.colorScheme.primary),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!sessionId.isNullOrBlank()) {
                    PaneSection(stringResource(R.string.conversation_info_section_session_actions)) {
                        DshGoSessionActionsSection(ownerId = "dshgo-chat-ui", sessionId = sessionId)
                    }
                }

                // 插件 uiPages/features 同时渲染到信息页与拓展页：信息面板和插件面板都可被插件自定义。
                if (pages.isNotEmpty() || features.isNotEmpty()) {
                    PaneSection(stringResource(R.string.conversation_info_section_plugins)) {
                        pages.forEach { page ->
                            InfoCard {
                                Text(page.title, style = MiuixTheme.textStyles.title3, modifier = Modifier.padding(bottom = 8.dp))
                                page.resolvedSections().forEach { section ->
                                    ExtensionSection(section, onRunFeature)
                                }
                            }
                        }
                        features.forEach { feature ->
                            InfoCard {
                                Text(feature.title, style = MiuixTheme.textStyles.title3)
                                if (feature.description.isNotBlank()) Text(feature.description, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                Text(stringResource(R.string.conversation_extension_run), color = MiuixTheme.colorScheme.primary, modifier = Modifier.clickable { onRunFeature(feature.id) }.padding(top = 8.dp))
                            }
                        }
                    }
                }
            } else {
                // Agent 预设只在「信息」页展示与切换，拓展页专注插件贡献内容。
                if (pages.isEmpty() && features.isEmpty() && workflows.isEmpty() && contextSources.isEmpty()) {
                    Text(stringResource(R.string.conversation_extensions_empty), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                if (workflows.isNotEmpty()) {
                    PaneSection(stringResource(R.string.conversation_info_workflows)) {
                        InfoCard {
                            workflows.forEach { workflow ->
                                InfoRow(
                                    workflow.workflowId,
                                    if (selectedWorkflowId == "${workflow.ownerId}/${workflow.workflowId}" || selectedWorkflowId == workflow.workflowId) {
                                        stringResource(R.string.conversation_info_selected)
                                    } else {
                                        workflow.ownerId
                                    },
                                )
                            }
                        }
                    }
                }
                if (contextSources.isNotEmpty()) {
                    PaneSection(stringResource(R.string.conversation_info_context_sources)) {
                        InfoCard {
                            contextSources.forEach { source ->
                                InfoRow(
                                    source.title,
                                    if (selectedContextSource == source) stringResource(R.string.conversation_info_selected) else source.ownerId,
                                )
                            }
                        }
                    }
                }
                if (pages.isNotEmpty() || features.isNotEmpty()) {
                    PaneSection(stringResource(R.string.conversation_info_section_plugins)) {
                        pages.forEach { page ->
                            InfoCard {
                                Text(page.title, style = MiuixTheme.textStyles.title3, modifier = Modifier.padding(bottom = 8.dp))
                                page.resolvedSections().forEach { section ->
                                    ExtensionSection(section, onRunFeature)
                                }
                            }
                        }
                        features.forEach { feature ->
                            InfoCard {
                                Text(feature.title, style = MiuixTheme.textStyles.title3)
                                if (feature.description.isNotBlank()) Text(feature.description, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                Text(stringResource(R.string.conversation_extension_run), color = MiuixTheme.colorScheme.primary, modifier = Modifier.clickable { onRunFeature(feature.id) }.padding(top = 8.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentPresetInfoRow(
    agentPreset: io.github.mangi.eta.agent.model.AgentPresetProfile?,
    onSelectAgentPreset: (String) -> Unit,
    surfaceRevision: Long,
) {
    val presets = remember(surfaceRevision) { io.github.mangi.eta.agent.model.AgentPresetCatalog.all() }
    val current = agentPreset?.takeIf { active ->
        presets.any { it.id == active.id }
    } ?: presets.firstOrNull() ?: io.github.mangi.eta.agent.model.AgentPresetCatalog.find(null)
    // 与 DSH Go 信息页一致：左侧标签、右侧当前模式，点击后由 Miuix 原生锚点形变下拉面板选择。
    var expanded by remember { mutableStateOf(false) }
    val present = remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    val anchor = rememberGlassPopupAnchor()
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    LaunchedEffect(expanded) {
        if (expanded) {
            // 先以收起态组合一帧，再触发展开，保证形变从锚点开始。
            withFrameNanos { }
            shown = true
        } else {
            shown = false
            if (present.value) {
                delay(420L)
                present.value = false
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glassPopupAnchorRow(anchor)
            .onGloballyPositioned { rowBounds = it.boundsInWindow() }
            .clickable(role = Role.DropdownList) {
                if (!expanded) present.value = true
                expanded = !expanded
            }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Agent 预设",
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = current.name,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Row(modifier = Modifier.glassPopupAnchorValue(anchor)) {
            DropdownArrowEndAction(actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions)
        }
    }
    val popupBody: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {
        GlassDropdownPopup(
            show = shown,
            onDismissRequest = { expanded = false },
            anchorBounds = rowBounds,
            backdrop = currentGlassOverlayBackdrop(),
            anchor = anchor,
            sizing = GlassPopupSizing(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                presets.forEach { preset ->
                    val selected = preset.id == current.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                                else Color.Transparent,
                            )
                            .clickable(role = Role.Button) {
                                expanded = false
                                onSelectAgentPreset(preset.id)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = preset.name,
                                style = MiuixTheme.textStyles.body1,
                                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = MiuixTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Text(
                            text = preset.description,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
    if (LocalTopLayer.current != null) {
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

@Composable
private fun PaneSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 4.dp),
        )
        content()
    }
}

@Composable
private fun InfoCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun StatValue(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(value, style = MiuixTheme.textStyles.title2, color = MiuixTheme.colorScheme.onSurface)
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
private fun InfoModelRow(label: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Text(value, color = MiuixTheme.colorScheme.onSurface)
    }
}

@Composable
private fun InfoStackedRow(label: String, value: String) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Text(value, color = MiuixTheme.colorScheme.onSurface)
    }
}

@Composable
private fun InfoRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)),
    ) {
        if (maxWidth < 320.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                Text(value, color = MiuixTheme.colorScheme.onSurface)
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.weight(0.38f))
                Text(
                    value,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(0.62f),
                    textAlign = TextAlign.End,
                )
            }
        }
    }
}

@Composable
private fun ExtensionSection(section: org.json.JSONObject, onRunFeature: (String) -> Unit) {
    when (section.optString("kind")) {
        "text" -> Text(section.optString("text"))
        "list" -> {
            val items = section.optJSONArray("items")
            if (items != null) for (index in 0 until items.length()) Text("· ${items.optString(index)}")
        }
        "button" -> {
            val featureId = section.optString("feature")
            Text(
                section.optString("label").ifBlank { featureId },
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier.clickable { onRunFeature(featureId) }.padding(vertical = 8.dp),
            )
        }
        "group" -> {
            Text(section.optString("text"), style = MiuixTheme.textStyles.title3)
            val children = section.optJSONArray("children")
            if (children != null) for (index in 0 until children.length()) {
                children.optJSONObject(index)?.let { child -> ExtensionSection(child, onRunFeature) }
            }
        }
    }
}
