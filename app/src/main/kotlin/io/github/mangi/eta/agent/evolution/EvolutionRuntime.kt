package io.github.mangi.eta.agent.evolution

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking

internal object EvolutionRuntime {
    private const val DIRECTORY_NAME = "evolution"
    private const val LESSON_JOURNAL_NAME = "lessons.jsonl"
    private const val SKILL_DRAFTS_NAME = "skill-drafts.jsonl"
    private const val SELF_RULES_NAME = "self-rules.jsonl"
    private const val SUGGESTIONS_NAME = "suggestions.jsonl"
    private const val ANALYSIS_STATE_NAME = "analysis-state.json"

    /** 两轮模型请求串行排队；进程退出时未完成的部分直接丢弃，不阻塞收尾。 */
    private val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-evolution").apply { isDaemon = true }
    }

    fun createLessonStore(context: Context): EvolutionLessonStore =
        EvolutionLessonStore(File(directory(context), LESSON_JOURNAL_NAME))

    fun createSkillDraftStore(context: Context): EvolutionSkillDraftStore =
        EvolutionSkillDraftStore(File(directory(context), SKILL_DRAFTS_NAME))

    fun createSelfRuleStore(context: Context): EvolutionSelfRuleStore =
        EvolutionSelfRuleStore(File(directory(context), SELF_RULES_NAME))

    fun createSuggestionStore(context: Context): EvolutionSuggestionStore =
        EvolutionSuggestionStore(File(directory(context), SUGGESTIONS_NAME))

    fun createAnalysisState(context: Context): EvolutionAnalysisState =
        EvolutionAnalysisState(File(directory(context), ANALYSIS_STATE_NAME))

    /**
     * 旧机制把教训和自附加规则自动写进提示层；新机制不再注入。
     * 这里只把仍生效的旧记录一次性收回，历史记录保留供页面查看。
     */
    fun retireLegacyPromptEntries(context: Context) {
        runCatching {
            val lessons = createLessonStore(context).active()
            val rules = createSelfRuleStore(context).all()
                .filter { it.status == EvolutionSelfRuleStatus.Active }
            if (lessons.isEmpty() && rules.isEmpty()) return
            lessons.forEach { createLessonStore(context).revoke(it.id) }
            rules.forEach { createSelfRuleStore(context).revoke(it.id) }
            AndroidAgentLogger.info(
                "Legacy evolution prompt entries retired: lessons=${lessons.size}, rules=${rules.size}",
            )
        }.onFailure {
            AndroidAgentLogger.warn("Legacy evolution retirement failed: type=${it.safeLogType()}")
        }
    }

    fun scheduleAnalysis(
        context: Context,
        evidence: EvolutionRunEvidence,
        conversationId: String,
        config: AgentModelClient.ModelConfig,
    ) {
        val appContext = context.applicationContext
        analysisExecutor.execute {
            val startedAtMillis = System.currentTimeMillis()
            runCatching {
                // 排队期间开关可能被关掉；请求模型前按当前值再判一次。
                if (!Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_ENABLED)) return@runCatching
                if (!Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED)) return@runCatching

                val reflector = EvolutionReflector(config)
                val loop = EvolutionLoop(
                    suggestionStore = createSuggestionStore(appContext),
                    analysisState = createAnalysisState(appContext),
                    propose = reflector::propose,
                    review = reflector::review,
                    installedSkillNames = {
                        runCatching { installedSkills(appContext).map { it.name } }.getOrDefault(emptyList())
                    },
                    installedSkillKeys = {
                        runCatching {
                            installedSkills(appContext).flatMapTo(mutableSetOf()) {
                                listOf(
                                    SkillParser.normalizeSkillLookup(it.id),
                                    SkillParser.normalizeSkillLookup(it.name),
                                )
                            }
                        }.getOrDefault(emptySet())
                    },
                )
                val outcome = runBlocking { loop.onRunFinished(evidence, conversationId) }
                logOutcome(evidence, outcome, System.currentTimeMillis() - startedAtMillis)
                if (outcome is EvolutionLoopOutcome.Suggested) {
                    AgentEvolutionNotification.publish(appContext, outcome.suggestion)
                }
            }.onFailure { throwable ->
                val elapsedMillis = System.currentTimeMillis() - startedAtMillis
                AndroidAgentLogger.warnThrottled("evolution_analysis_failed") {
                    "Evolution analysis failed: run=${evidence.runId}, elapsed_ms=$elapsedMillis, " +
                        "limit_ms=${EvolutionReflector.TIMEOUT_MS}, type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun installedSkills(context: Context) =
        SkillRuntime.createIndexService(context).listSkillsForManagement().filter { it.installed }

    private fun logOutcome(evidence: EvolutionRunEvidence, outcome: EvolutionLoopOutcome, elapsedMillis: Long) {
        when (outcome) {
            is EvolutionLoopOutcome.Skipped -> AndroidAgentLogger.info(
                "Evolution analysis: run=${evidence.runId}, skipped=${outcome.reason}, " +
                    "elapsed_ms=$elapsedMillis, tools=${evidence.toolEvents.size}",
            )
            is EvolutionLoopOutcome.NoSuggestion -> AndroidAgentLogger.info(
                "Evolution analysis: run=${evidence.runId}, stage=${outcome.stage}, " +
                    "elapsed_ms=$elapsedMillis, rejected=${outcome.rejected.size}",
            )
            is EvolutionLoopOutcome.Suggested -> AndroidAgentLogger.info(
                "Evolution analysis: run=${evidence.runId}, suggestion=${outcome.suggestion.skillId}, " +
                    "elapsed_ms=$elapsedMillis, confidence=${outcome.suggestion.confidence}",
            )
        }
    }

    private fun directory(context: Context): File = File(context.filesDir, DIRECTORY_NAME)
}