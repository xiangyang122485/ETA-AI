package io.github.mangi.eta.agent.evolution

/** 一次运行收尾的分析结果；只用于日志与建议页，不进入对话，也不改任何提示词。 */
internal sealed interface EvolutionLoopOutcome {
    data class Skipped(val reason: String) : EvolutionLoopOutcome

    data class NoSuggestion(val stage: String, val rejected: List<String>) : EvolutionLoopOutcome

    data class Suggested(val suggestion: EvolutionSkillSuggestion) : EvolutionLoopOutcome
}

/**
 * 运行收尾的进化决策：硬闸门 → 提案 → 独立复核 → 建议入库。
 *
 * 任何一个环节不通过都不产生结果；这里不写技能目录、不写教训、不改系统提示。
 * 采纳与创建由用户在建议页发起，走一条单独的新会话。
 */
internal class EvolutionLoop(
    private val suggestionStore: EvolutionSuggestionStore,
    private val analysisState: EvolutionAnalysisState,
    private val propose: suspend (EvolutionRunEvidence, List<String>) -> EvolutionProposalOutcome,
    private val review: suspend (EvolutionRunEvidence, EvolutionSkillProposal) -> EvolutionReviewOutcome,
    private val installedSkillNames: () -> List<String> = { emptyList() },
    private val installedSkillKeys: () -> Set<String> = { emptySet() },
    private val minConfidence: Double = MIN_CONFIDENCE,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    suspend fun onRunFinished(
        evidence: EvolutionRunEvidence,
        conversationId: String,
    ): EvolutionLoopOutcome {
        val now = nowMillis()
        val skip = EvolutionSuggestionPolicy.decide(
            evidence = evidence,
            conversationId = conversationId,
            lastAnalyzedAtMillis = analysisState.lastAnalyzedAt(conversationId),
            pendingSuggestionCount = suggestionStore.pending().size,
            suggestionsLast24h = suggestionStore.suggestedLast24h(now),
            nowMillis = now,
        )
        if (skip != null) return EvolutionLoopOutcome.Skipped(skip)

        // 先记时刻再请求模型：分析失败或未通过也要吃满冷却，避免每次运行都重复烧两轮请求。
        analysisState.recordAnalysis(conversationId)

        val proposalOutcome = propose(evidence, installedSkillNames())
        val proposal = proposalOutcome.proposal
            ?: return EvolutionLoopOutcome.NoSuggestion("proposal", proposalOutcome.rejected)

        val reviewOutcome = review(evidence, proposal)
        val review = reviewOutcome.review
            ?: return EvolutionLoopOutcome.NoSuggestion("review", reviewOutcome.rejected)

        if (!review.accepted) {
            return EvolutionLoopOutcome.NoSuggestion("review", listOf(review.reason))
        }
        if (review.attribution != ATTRIBUTION_REUSABLE) {
            return EvolutionLoopOutcome.NoSuggestion(
                "review",
                listOf("attribution=${review.attribution}: ${review.reason}"),
            )
        }
        if (review.confidence < minConfidence) {
            return EvolutionLoopOutcome.NoSuggestion(
                "review",
                listOf("confidence below $minConfidence: ${review.reason}"),
            )
        }

        return when (
            val stored = suggestionStore.remember(
                proposal = proposal,
                review = review,
                evidenceRefs = proposal.evidenceRefs,
                sourceRunId = evidence.runId,
                conversationId = conversationId,
                installedSkillKeys = installedSkillKeys(),
            )
        ) {
            is EvolutionSuggestionResult.Rejected ->
                EvolutionLoopOutcome.NoSuggestion("store", listOf(stored.reason))
            is EvolutionSuggestionResult.Stored -> EvolutionLoopOutcome.Suggested(stored.suggestion)
        }
    }

    companion object {
        const val MIN_CONFIDENCE = 0.7
        const val ATTRIBUTION_REUSABLE = "reusable_method"
    }
}
