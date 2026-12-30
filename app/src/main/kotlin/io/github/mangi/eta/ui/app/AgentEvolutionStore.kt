package io.github.mangi.eta.ui.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.evolution.AgentEvolutionNotification
import io.github.mangi.eta.agent.evolution.EvolutionLesson
import io.github.mangi.eta.agent.evolution.EvolutionLessonKind
import io.github.mangi.eta.agent.evolution.EvolutionRuntime
import io.github.mangi.eta.agent.evolution.EvolutionStatus
import io.github.mangi.eta.agent.evolution.EvolutionSkillSuggestion
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.model.AgentEvolutionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 技能建议页的读取与状态操作；建议库是唯一事实源，页面每次操作都重新读一遍。 */
internal class AgentEvolutionStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var state by mutableStateOf(AgentEvolutionUiState())
        private set

    fun refresh() {
        state = state.copy(isLoading = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching {
                Snapshot(
                    suggestions = EvolutionRuntime.createSuggestionStore(appContext).all(),
                    failureLessons = EvolutionRuntime.createLessonStore(appContext).all()
                        .filter { it.kind == EvolutionLessonKind.Failure && it.status == EvolutionStatus.Active },
                    enabled = Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_ENABLED),
                    suggestionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED),
                )
            }.fold(
                onSuccess = { snapshot ->
                    withContext(Dispatchers.Main) {
                        state = state.copy(
                            enabled = snapshot.enabled,
                            suggestionEnabled = snapshot.suggestionEnabled,
                            isLoading = false,
                            suggestions = snapshot.suggestions,
                            failureLessons = snapshot.failureLessons,
                        )
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("evolution_ui_load_failed") {
                        "Evolution UI load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        state = state.copy(
                            isLoading = false,
                            notice = appContext.getString(R.string.evolution_load_failed),
                        )
                    }
                },
            )
        }
    }

    fun setEnabled(enabled: Boolean) = saveSwitch(
        key = Prefs.Keys.AGENT_EVOLUTION_ENABLED,
        enabled = enabled,
    ) { state = state.copy(enabled = enabled, notice = null) }

    fun setSuggestionEnabled(enabled: Boolean) = saveSwitch(
        key = Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED,
        enabled = enabled,
    ) { state = state.copy(suggestionEnabled = enabled, notice = null) }

    /** 采纳只改建议状态并交回给页面去开新会话；这里不写任何技能文件。 */
    fun adopt(id: String, onAdopted: (EvolutionSkillSuggestion) -> Unit) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val store = EvolutionRuntime.createSuggestionStore(appContext)
                val suggestion = checkNotNull(store.get(id)) { "suggestion not found: $id" }
                checkNotNull(store.adopt(id)) { "suggestion not found: $id" }
                suggestion to store.all()
            }.fold(
                onSuccess = { (suggestion, suggestions) ->
                    withContext(Dispatchers.Main) {
                        AgentEvolutionNotification.cancel(appContext)
                        state = state.copy(
                            suggestions = suggestions,
                            notice = appContext.getString(R.string.evolution_notice_suggestion_adopted),
                        )
                        onAdopted(suggestion)
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("evolution_ui_adopt_failed") {
                        "Evolution suggestion adopt failed: id=$id, type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        state = state.copy(notice = appContext.getString(R.string.evolution_notice_suggestion_failed))
                    }
                },
            )
        }
    }

    fun dismiss(id: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val store = EvolutionRuntime.createSuggestionStore(appContext)
                checkNotNull(store.dismiss(id)) { "suggestion not found: $id" }
                store.all()
            }.fold(
                onSuccess = { suggestions ->
                    withContext(Dispatchers.Main) {
                        AgentEvolutionNotification.cancel(appContext)
                        state = state.copy(
                            suggestions = suggestions,
                            notice = appContext.getString(R.string.evolution_notice_suggestion_dismissed),
                        )
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("evolution_ui_dismiss_failed") {
                        "Evolution suggestion dismiss failed: id=$id, type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        state = state.copy(notice = appContext.getString(R.string.evolution_notice_suggestion_failed))
                    }
                },
            )
        }
    }

    fun revokeLesson(id: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val store = EvolutionRuntime.createLessonStore(appContext)
                checkNotNull(store.revoke(id)) { "lesson not found: $id" }
                store.all().filter { it.kind == EvolutionLessonKind.Failure && it.status == EvolutionStatus.Active }
            }.fold(
                onSuccess = { lessons ->
                    withContext(Dispatchers.Main) {
                        state = state.copy(
                            failureLessons = lessons,
                            notice = appContext.getString(R.string.evolution_notice_lesson_revoked),
                        )
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("evolution_ui_revoke_lesson_failed") {
                        "Evolution lesson revoke failed: id=$id, type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        state = state.copy(notice = appContext.getString(R.string.evolution_notice_lesson_revoke_failed))
                    }
                },
            )
        }
    }

    fun dismissNotice() {
        state = state.copy(notice = null)
    }

    private fun saveSwitch(key: String, enabled: Boolean, onSaved: () -> Unit) {
        val preferences = Prefs.localAgentPreferences()
        val saved = preferences != null && runCatching {
            preferences.edit().putBoolean(key, enabled).commit()
        }.getOrDefault(false)
        if (!saved) {
            state = state.copy(notice = appContext.getString(R.string.evolution_notice_switch_save_failed))
            return
        }
        Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
        onSaved()
    }

    private data class Snapshot(
        val suggestions: List<EvolutionSkillSuggestion>,
        val failureLessons: List<EvolutionLesson>,
        val enabled: Boolean,
        val suggestionEnabled: Boolean,
    )
}
