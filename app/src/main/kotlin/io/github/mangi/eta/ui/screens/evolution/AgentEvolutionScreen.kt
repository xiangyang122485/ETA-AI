package io.github.mangi.eta.ui.screens.evolution

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.evolution.EvolutionLesson
import io.github.mangi.eta.agent.evolution.EvolutionLessonKind
import io.github.mangi.eta.agent.evolution.EvolutionSkillSuggestion
import io.github.mangi.eta.agent.evolution.EvolutionSuggestionStatus
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceDefaults
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.model.AgentEvolutionAction
import io.github.mangi.eta.ui.model.AgentEvolutionUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CardHorizontalPadding = 16.dp

@Composable
private fun FailureLessonsGroup(
    lessons: List<EvolutionLesson>,
    onOpen: (EvolutionLesson) -> Unit,
) {
    EtaPreferenceGroup(
        modifier = Modifier
            .padding(horizontal = CardHorizontalPadding)
            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
    ) {
        lessons.forEachIndexed { index, lesson ->
            if (index > 0) EtaPreferenceDivider()
            EtaPreference(
                title = lesson.trigger,
                summary = "${lesson.mistake}\n改进：${lesson.correction}\n${failureLessonMeta(lesson)}",
                startAction = {
                    EtaPreferenceIcon(Icons.Rounded.ErrorOutline, tint = EtaPreferenceColors.Orange)
                },
                onClick = { onOpen(lesson) },
            )
        }
    }
}

@Composable
private fun EvolutionStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = value,
            style = MiuixTheme.textStyles.title4,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun failureLessonMeta(lesson: EvolutionLesson): String {
    val lastSeen = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(lesson.lastSeenMillis))
    return stringResource(
        R.string.evolution_lesson_meta,
        lesson.hits,
        (lesson.confidence.coerceIn(0.0, 1.0) * 100).toInt(),
        lastSeen,
    )
}

private fun failureLessonDetail(lesson: EvolutionLesson): String {
    val lastSeen = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(lesson.lastSeenMillis))
    val createdAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(lesson.createdAtMillis))
    val evidence = lesson.evidenceRefs.joinToString("\n").ifBlank { "-" }
    return buildString {
        appendLine("触发：${lesson.trigger}")
        appendLine()
        appendLine("问题：${lesson.mistake}")
        appendLine()
        appendLine("改进：${lesson.correction}")
        appendLine()
        appendLine("命中：${lesson.hits} 次 · 置信度：${(lesson.confidence.coerceIn(0.0, 1.0) * 100).toInt()}%")
        appendLine("最近出现：$lastSeen · 创建：$createdAt")
        appendLine()
        append("证据：\n$evidence")
    }
}

@Composable
internal fun AgentEvolutionScreen(
    state: AgentEvolutionUiState,
    onAction: (AgentEvolutionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var detailId by remember { mutableStateOf<String?>(null) }
    var lessonDetailId by remember { mutableStateOf<String?>(null) }
    var guideOpen by remember { mutableStateOf(false) }
    // 列表刷新后按 id 取最新一份：对话框开着时状态被别处改过，就不再显示旧状态对应的动作。
    val detail = detailId?.let { id -> state.suggestions.firstOrNull { it.id == id } }
    val lessonDetail = lessonDetailId?.let { id -> state.failureLessons.firstOrNull { it.id == id } }

    ScaffoldPage(
        title = stringResource(R.string.route_evolution),
        onBack = { onAction(AgentEvolutionAction.NavigateBack) },
        modifier = modifier,
        actions = {
            EtaTextButton(
                text = stringResource(R.string.evolution_refresh),
                enabled = !state.isLoading,
                onClick = { onAction(AgentEvolutionAction.Refresh) },
            )
        },
    ) {
        item(key = "switch") {
            EtaPreferenceGroup(
                modifier = Modifier
                    .padding(horizontal = CardHorizontalPadding)
                    .padding(top = 8.dp, bottom = EtaPreferenceDefaults.GroupSpacing),
            ) {
                EtaSwitchPreference(
                    title = stringResource(R.string.evolution_enabled_title),
                    summary = stringResource(R.string.evolution_enabled_summary),
                    checked = state.enabled,
                    enabled = !state.isLoading,
                    onCheckedChange = { onAction(AgentEvolutionAction.ToggleEnabled(it)) },
                )
                EtaPreferenceDivider()
                EtaSwitchPreference(
                    title = stringResource(R.string.evolution_suggestion_enabled_title),
                    summary = stringResource(R.string.evolution_suggestion_enabled_summary),
                    checked = state.suggestionEnabled,
                    enabled = !state.isLoading && state.enabled,
                    onCheckedChange = { onAction(AgentEvolutionAction.ToggleSuggestion(it)) },
                )
            }
        }

            item(key = "overview") {
            val adopted = state.suggestions.count { it.status == EvolutionSuggestionStatus.Adopted }
            val dismissed = state.suggestions.count { it.status == EvolutionSuggestionStatus.Dismissed }
            EtaPreferenceGroup(
                modifier = Modifier
                    .padding(horizontal = CardHorizontalPadding)
                    .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (state.enabled) R.string.evolution_overview_summary_on else R.string.evolution_overview_summary_off,
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EvolutionStat(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.evolution_suggestion_status_pending),
                            value = state.pending.size.toString(),
                        )
                        EvolutionStat(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.evolution_suggestion_status_adopted),
                            value = adopted.toString(),
                        )
                        EvolutionStat(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.evolution_suggestion_status_dismissed),
                            value = dismissed.toString(),
                        )
                        EvolutionStat(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.evolution_failure_title),
                            value = state.failureLessons.size.toString(),
                        )
                    }
                }
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.evolution_guide_entry),
                    summary = stringResource(R.string.evolution_guide_entry_summary),
                    startAction = { EtaPreferenceIcon(Icons.Rounded.AutoAwesome) },
                    endActions = {
                        Text(
                            text = stringResource(R.string.evolution_guide_entry_action),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    },
                    onClick = { guideOpen = true },
                )
            }
        }

        item(key = "failure-title") {
                EtaPreferenceGroupTitle(stringResource(R.string.evolution_failure_title))
            }
            if (state.failureLessons.isEmpty()) {
                item(key = "failure-empty") {
                    ListEmptyState(
                        title = stringResource(R.string.evolution_failure_empty_title),
                        summary = stringResource(R.string.evolution_failure_empty_summary),
                    )
                }
            } else {
                item(key = "failure-list") {
                    FailureLessonsGroup(
                        lessons = state.failureLessons,
                        onOpen = { lessonDetailId = it.id },
                    )
                }
            }

        if (state.isLoading && state.suggestions.isEmpty()) {
            item(key = "loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(size = 24.dp)
                }
            }
        } else {
            item(key = "pending-title") {
                EtaPreferenceGroupTitle(stringResource(R.string.evolution_suggestion_pending_title))
            }
            if (state.pending.isEmpty()) {
                item(key = "pending-empty") {
                    ListEmptyState(
                        title = stringResource(R.string.evolution_suggestion_empty_title),
                        summary = stringResource(R.string.evolution_suggestion_empty_summary),
                    )
                }
            } else {
                item(key = "pending") {
                    SuggestionGroup(
                        suggestions = state.pending,
                        onOpen = { detailId = it.id },
                    )
                }
            }

            item(key = "history-title") {
                EtaPreferenceGroupTitle(stringResource(R.string.evolution_suggestion_history_title))
            }
            if (state.history.isEmpty()) {
                item(key = "history-empty") {
                    ListEmptyState(
                        title = stringResource(R.string.evolution_suggestion_history_empty_title),
                        summary = stringResource(R.string.evolution_suggestion_history_empty_summary),
                    )
                }
            } else {
                item(key = "history") {
                    SuggestionGroup(
                        suggestions = state.history,
                        onOpen = { detailId = it.id },
                    )
                }
            }
        }
    }

    detail?.let { suggestion ->
        val close = { detailId = null }
        val pending = suggestion.status == EvolutionSuggestionStatus.Pending
        val detailScroll = rememberScrollState()
        EtaWindowDialog(
            show = true,
            title = suggestion.name,
            onDismissRequest = close,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = suggestionSummary(suggestion),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(detailScroll),
                )
                if (pending) {
                    DialogActions(
                        confirmText = stringResource(R.string.evolution_action_adopt),
                        cancelText = stringResource(R.string.evolution_action_dismiss),
                        onCancel = {
                            close()
                            onAction(AgentEvolutionAction.Dismiss(suggestion.id))
                        },
                        onConfirm = {
                            close()
                            onAction(AgentEvolutionAction.Adopt(suggestion.id))
                        },
                    )
                } else {
                    EtaTextButton(
                        text = stringResource(R.string.action_close),
                        onClick = close,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }

    lessonDetail?.let { lesson ->
        val close = { lessonDetailId = null }
        EtaWindowDialog(
            show = true,
            title = lesson.trigger,
            onDismissRequest = close,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = failureLessonDetail(lesson),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                )
                Text(
                    text = stringResource(R.string.evolution_lesson_revoke_note),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                DialogActions(
                    confirmText = stringResource(R.string.evolution_lesson_revoke),
                    cancelText = stringResource(R.string.action_close),
                    onCancel = close,
                    onConfirm = {
                        close()
                        onAction(AgentEvolutionAction.RevokeLesson(lesson.id))
                    },
                )
            }
        }
    }

    if (guideOpen) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.evolution_guide_title),
            onDismissRequest = { guideOpen = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.evolution_guide_summary),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            EtaTextButton(
                text = stringResource(R.string.action_close),
                onClick = { guideOpen = false },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    state.notice?.let { notice ->
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.route_evolution),
            summary = notice,
            onDismissRequest = { onAction(AgentEvolutionAction.DismissNotice) },
        ) {
            EtaTextButton(
                text = stringResource(R.string.ui_knew_cb63c6),
                onClick = { onAction(AgentEvolutionAction.DismissNotice) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun StatusLabel(status: EvolutionSuggestionStatus) {
    Text(
        text = stringResource(status.labelRes()),
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

@Composable
private fun SuggestionGroup(
    suggestions: List<EvolutionSkillSuggestion>,
    onOpen: (EvolutionSkillSuggestion) -> Unit,
) {
    EtaPreferenceGroup(
        modifier = Modifier
            .padding(horizontal = CardHorizontalPadding)
            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
    ) {
        suggestions.forEachIndexed { index, suggestion ->
            if (index > 0) EtaPreferenceDivider()
            EtaPreference(
                title = suggestion.name,
                summary = suggestion.summary,
                startAction = {
                    EtaPreferenceIcon(Icons.Rounded.AutoAwesome, tint = suggestion.status.iconTint())
                },
                endActions = {
                    StatusLabel(suggestion.status)
                },
                onClick = { onOpen(suggestion) },
            )
        }
    }
}

@Composable
private fun suggestionSummary(suggestion: EvolutionSkillSuggestion): String {
    val status = stringResource(suggestion.status.labelRes())
    val createdAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(suggestion.createdAtMillis))
    val steps = suggestion.steps.mapIndexed { index, step -> "${index + 1}. $step" }.joinToString("\n")
    val confidence = String.format(Locale.ROOT, "%.2f", suggestion.confidence)
    val template = stringResource(
        R.string.evolution_suggestion_detail_template,
        status,
        suggestion.summary,
        suggestion.whenToUse.ifBlank { "-" },
        suggestion.whyReusable.ifBlank { "-" },
        steps,
        stringResource(
            R.string.evolution_suggestion_review_line,
            suggestion.reviewReason.ifBlank { "-" },
            confidence,
        ),
        createdAt,
    )
    val note = stringResource(
        if (suggestion.status == EvolutionSuggestionStatus.Pending) {
            R.string.evolution_suggestion_detail_note_pending
        } else {
            R.string.evolution_suggestion_detail_note_history
        },
    )
    return "$template\n\n$note"
}

private fun EvolutionSuggestionStatus.labelRes(): Int = when (this) {
    EvolutionSuggestionStatus.Pending -> R.string.evolution_suggestion_status_pending
    EvolutionSuggestionStatus.Adopted -> R.string.evolution_suggestion_status_adopted
    EvolutionSuggestionStatus.Dismissed -> R.string.evolution_suggestion_status_dismissed
}

@Composable
private fun EvolutionSuggestionStatus.iconTint() = when (this) {
    EvolutionSuggestionStatus.Pending -> EtaPreferenceColors.Orange
    EvolutionSuggestionStatus.Adopted -> EtaPreferenceColors.Green
    EvolutionSuggestionStatus.Dismissed -> MiuixTheme.colorScheme.onSurfaceVariantSummary
}
