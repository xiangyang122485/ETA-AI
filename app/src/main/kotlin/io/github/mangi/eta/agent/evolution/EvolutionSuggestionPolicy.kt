package io.github.mangi.eta.agent.evolution

/**
 * 分析前的硬闸门：先证明这次运行值得花两轮模型请求，再谈提炼。
 *
 * 条件刻意偏严：只有正常完成、没有用户中途纠正、工具步骤足够多且至少跨两个工具的运行，
 * 才可能包含一套可复用的多步流程。任何一个条件不满足都直接跳过，不产生建议。
 */
internal object EvolutionSuggestionPolicy {
    const val MIN_TURNS = 2
    const val MIN_TOOL_CALLS = 4
    const val MIN_SUCCESSFUL_TOOL_CALLS = 3
    const val CONVERSATION_COOLDOWN_MS = 30 * 60 * 1000L
    const val DAILY_SUGGESTION_LIMIT = 3

    /**
     * 返回 null 表示可以分析；返回字符串是跳过的原因，只写日志，不进入用户对话。
     */
    fun decide(
        evidence: EvolutionRunEvidence,
        conversationId: String,
        lastAnalyzedAtMillis: Long?,
        pendingSuggestionCount: Int,
        suggestionsLast24h: Int,
        nowMillis: Long,
    ): String? {
        if (evidence.status != EvolutionRunEvidence.STATUS_COMPLETED) return "run_not_completed"
        if (conversationId.isBlank()) return "no_conversation"
        if (evidence.userCorrection != null) return "user_corrected"
        if (evidence.turns < MIN_TURNS) return "too_few_turns"
        if (evidence.toolEvents.size < MIN_TOOL_CALLS) return "too_few_tool_calls"
        val successful = evidence.toolEvents.filter { it.ok }
        if (successful.size < MIN_SUCCESSFUL_TOOL_CALLS) return "too_few_successful_tool_calls"
        val distinctTools = successful.map { it.toolName }.distinct().size
        val repeatableTool = successful.groupingBy { it.toolName }.eachCount().values.any { it >= 3 }
        if (distinctTools < 2 && !repeatableTool) return "not_a_multi_step_flow"
        if (pendingSuggestionCount > 0) return "pending_suggestion_waiting"
        if (suggestionsLast24h >= DAILY_SUGGESTION_LIMIT) return "daily_suggestion_limit"
        if (lastAnalyzedAtMillis != null && nowMillis - lastAnalyzedAtMillis < CONVERSATION_COOLDOWN_MS) {
            return "conversation_cooldown"
        }
        return null
    }
}
