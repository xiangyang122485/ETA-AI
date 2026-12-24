package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.agent.evolution.EvolutionLesson
import io.github.mangi.eta.agent.evolution.EvolutionSkillSuggestion
import io.github.mangi.eta.agent.evolution.EvolutionSuggestionStatus

@Immutable
internal data class AgentEvolutionUiState(
    val enabled: Boolean = true,
    val suggestionEnabled: Boolean = true,
    val isLoading: Boolean = true,
    val suggestions: List<EvolutionSkillSuggestion> = emptyList(),
    val failureLessons: List<EvolutionLesson> = emptyList(),
    val notice: String? = null,
) {
    val pending: List<EvolutionSkillSuggestion>
        get() = suggestions.filter { it.status == EvolutionSuggestionStatus.Pending }

    val history: List<EvolutionSkillSuggestion>
        get() = suggestions.filter { it.status != EvolutionSuggestionStatus.Pending }
}
