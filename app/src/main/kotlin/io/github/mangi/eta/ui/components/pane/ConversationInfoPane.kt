package io.github.mangi.eta.ui.components.pane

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
import androidx.compose.foundation.layout.heightIn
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
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Row(
                modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    .selectableGroup()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(stringResource(R.string.conversation_info_tab), stringResource(R.string.conversation_extensions_tab))
                    .forEachIndexed { index, label ->
                        val selected = selectedTab == index
                        Box(
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) MiuixTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent)
                                .selectable(
                                    selected = selected,
                                    role = Role.Tab,
                                    onClick = { selectedTab = index },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body1,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (selectedTab == 0) {
                Text(title?.takeIf(String::isNotBlank) ?: stringResource(R.string.action_new_conversation), style = MiuixTheme.textStyles.title2)
                AgentPresetInfoCard(agentPreset, onSelectAgentPreset)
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
                    val contextLabel = if (usage.contextTokens != null && usage.contextWindow != null && usage.contextWindow > 0) {
                        "${usage.contextTokens} / ${usage.contextWindow}"
                    } else {
                        "—"
                    }
                    InfoStackedRow(stringResource(R.string.ui_contextual_usage_d12810), contextLabel)
                    HorizontalDivider()
                    InfoStackedRow(stringResource(R.string.conversation_info_status), if (isStreaming) stringResource(R.string.chat_queue_interrupting) else stringResource(R.string.conversation_info_idle))
                    HorizontalDivider()
                    InfoModelRow(
                        label = stringResource(R.string.conversation_dock_models),
                        value = model?.displayName ?: stringResource(R.string.conversation_model_unconfigured),
                        onClick = onOpenModels,
                    )
                }
                if (!sessionId.isNullOrBlank()) {
                    DshGoSessionActionsSection(ownerId = "dshgo-chat-ui", sessionId = sessionId)
                }
                // 插件 uiPages 同时渲染到信息页与拓展页：信息面板和插件面板都可被插件自定义。
                pages.forEach { page ->
                    InfoCard {
                        Text(page.title, style = MiuixTheme.textStyles.title3, modifier = Modifier.padding(bottom = 8.dp))
                        page.resolvedSections().forEach { section ->
                            ExtensionSection(section, onRunFeature)
                        }
                    }
                }
            } else {
                // Agent 预设只在「信息」页展示与切换，拓展页专注插件贡献内容。
                if (pages.isEmpty() && features.isEmpty() && workflows.isEmpty() && contextSources.isEmpty()) {
                    Text(stringResource(R.string.conversation_extensions_empty), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                if (workflows.isNotEmpty()) {
                    InfoCard {
                        Text(stringResource(R.string.conversation_info_workflows), style = MiuixTheme.textStyles.title3)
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
                if (contextSources.isNotEmpty()) {
                    InfoCard {
                        Text(stringResource(R.string.conversation_info_context_sources), style = MiuixTheme.textStyles.title3)
                        contextSources.forEach { source ->
                            InfoRow(
                                source.title,
                                if (selectedContextSource == source) stringResource(R.string.conversation_info_selected) else source.ownerId,
                            )
                        }
                    }
                }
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

@Composable
private fun AgentPresetInfoCard(
    agentPreset: io.github.mangi.eta.agent.model.AgentPresetProfile?,
    onSelectAgentPreset: (String) -> Unit,
) {
    val current = agentPreset ?: io.github.mangi.eta.agent.model.AgentPresetCatalog.find(null)
    InfoCard {
        Text("Agent 预设", style = MiuixTheme.textStyles.title3)
        Text(
            "切换会真实改变本会话后续消息的工具权限与模式提示。",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        io.github.mangi.eta.agent.model.AgentPresetCatalog.builtins.forEach { preset ->
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .clickable { onSelectAgentPreset(preset.id) }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (preset.id == current.id) "✓ " else "",
                    color = MiuixTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(preset.name, color = MiuixTheme.colorScheme.onSurface, style = MiuixTheme.textStyles.body1)
                    Text(preset.description, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, style = MiuixTheme.textStyles.footnote1)
                }
            }
        }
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
