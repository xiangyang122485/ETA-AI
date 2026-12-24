package io.github.mangi.eta.agent.evolution

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.UUID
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
     * 旧机制写入的技能类教训与自附加规则不再自动注入提示层，启动时一次性收回。
     * 失败经验（kind=failure）是新机制从真实工具失败中提炼的长期记忆，必须保留。
     */
    fun retireLegacyPromptEntries(context: Context) {
        runCatching {
            val lessons = createLessonStore(context).active()
                .filter { it.kind == EvolutionLessonKind.Skill }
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
                val failureCount = runCatching { recordFailureLessons(appContext, evidence) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.warn("Evolution failure lesson recording failed: type=${throwable.safeLogType()}")
                    }
                    .getOrDefault(0)
                if (failureCount > 0) {
                    AndroidAgentLogger.info(
                        "Evolution failure lessons: run=${evidence.runId}, recorded=$failureCount",
                    )
                }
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

    /**
     * 从一次运行的真实失败事件中提炼可复用的失败经验；纯本地确定性规则，不额外消耗模型请求。
     * 同一工具、同一原因的失败按归一化键合并并累加命中次数。
     */
    internal fun recordFailureLessons(context: Context, evidence: EvolutionRunEvidence): Int {
        val failures = evidence.toolEvents.filter { !it.ok }
        if (failures.isEmpty()) return 0
        val store = createLessonStore(context)
        val now = System.currentTimeMillis()
        var recorded = 0
        failures.groupBy { EvolutionRunEvidence.failureKey(it) }.values.forEach { group ->
            val event = group.first()
            val key = EvolutionRunEvidence.failureKey(event)
            val reason = key.substringAfterLast(':')
            val ids = listOf("run:${evidence.runId}", "run:${evidence.runId}/tool:${event.toolName}")
            val trigger = "调用工具 ${event.toolName} 失败（${failureReasonLabel(reason)}）"
            val args = event.argumentsHint?.trim()?.takeIf { it.isNotEmpty() }
            val mistake = buildString {
                append("上次执行 ${event.toolName} 返回 ${failureReasonLabel(reason)}")
                if (args != null) append("，参数摘要：${args.take(MAX_FAILURE_ARGS_CHARS)}")
            }
            val correction = failureCorrection(event.toolName, reason)
            val id = "failure-${UUID.nameUUIDFromBytes("${evidence.runId}|$key".toByteArray()).toString()}"
            val candidate = EvolutionLesson(
                id = id,
                scope = EvolutionScope.Conversation,
                trigger = trigger,
                mistake = mistake,
                correction = correction,
                evidenceRefs = ids,
                confidence = FAILURE_LESSON_CONFIDENCE,
                hits = group.size,
                createdAtMillis = now,
                lastSeenMillis = now,
                status = EvolutionStatus.Active,
                kind = EvolutionLessonKind.Failure,
            )
            runCatching { store.remember(candidate) }
                .onSuccess { recorded += 1 }
        }
        return recorded
    }

    private fun failureReasonLabel(reason: String): String = when {
        reason.startsWith("error=") -> reason.removePrefix("error=")
        reason.startsWith("exit=") -> "退出码 ${reason.removePrefix("exit=")}"
        else -> "执行失败"
    }

    private fun failureCorrection(toolName: String, reason: String): String {
        val upper = reason.uppercase()
        return when {
            upper.contains("TOOL_DISABLED") ->
                "先确认工具 $toolName 已在工具列表开启，或先用 tools_enable 启用所属工具族，再调用。"
            upper.contains("TIMEOUT") || upper.contains("DEADLINE") ->
                "先检查网络或被调用服务的状态，缩小单次任务范围；超时后按新参数重试一次，不要原样重复。"
            upper.contains("API_KEY") || upper.contains("AUTH") || upper.contains("401") || upper.contains("403") ->
                "先检查对应服务的 API Key、地址与模型配置，补齐或更换凭据后再重试。"
            upper.contains("PERMISSION") || upper.contains("ROOT_REQUIRED") || upper.contains("ADB") ||
                upper.contains("ACCESSIBILITY") || upper.contains("FORBIDDEN") ->
                "先检查当前执行身份、权限或无障碍状态；缺少权限时向用户说明并走授权入口，不要直接重放原调用。"
            upper.contains("NOT_FOUND") || upper.contains("NO_SUCH") ->
                "先核对目标路径、标识或名称是否存在，再使用确认后的参数重新调用。"
            else ->
                "先读取错误信息并核对工具参数、前置条件与配置；调整后再试，不要原样重复同一调用。"
        }
    }

    private fun installedSkills(context: Context) =
        SkillRuntime.createIndexService(context).listSkillsForManagement().filter { it.installed }

    private const val MAX_FAILURE_ARGS_CHARS = 180
    private const val FAILURE_LESSON_CONFIDENCE = 0.72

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