package io.github.mangi.eta.ui.screens.evolution

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
private fun FailureLessonsGroup(lessons: List<EvolutionLesson>) {
    EtaPreferenceGroup(
        modifier = Modifier
            .padding(horizontal = CardHorizontalPadding)
            .padding(bottom = EtaPreferenceDefaults.GroupSpacing),
    ) {
        lessons.forEachIndexed { index, lesson ->
            if (index > 0) EtaPreferenceDivider()
            EtaPreference(
                title = lesson.trigger,
                summary = "${lesson.mistake}\n改进：${lesson.correction}",
                startAction = {
                    EtaPreferenceIcon(Icons.Rounded.ErrorOutline, tint = EtaPreferenceColors.Orange)
                },
            )
        }
    }
}

@Composable
internal fun AgentEvolutionScreen(
    state: AgentEvolutionUiState,
    onAction: (AgentEvolutionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var detailId by remember { mutableStateOf<String?>(null) }
    // 列表刷新后按 id 取最新一份：对话框开着时状态被别处改过，就不再显示旧状态对应的动作。
    val detail = detailId?.let { id -> state.suggestions.firstOrNull { it.id == id } }

    ScaffoldPage(
        title = stringResource(R.string.route_evolution),
        onBack = { onAction(AgentEvolutionAction.NavigateBack) },
        modifier = modifier,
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
                    FailureLessonsGroup(state.failureLessons)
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
