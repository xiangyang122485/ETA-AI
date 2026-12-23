package io.github.mangi.eta.agent.evolution

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EvolutionLoopTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var suggestionStore: EvolutionSuggestionStore
    private lateinit var analysisState: EvolutionAnalysisState
    private var proposals = mutableListOf<EvolutionRunEvidence>()
    private var reviews = mutableListOf<EvolutionSkillProposal>()
    private var proposalOutcome: EvolutionProposalOutcome? = null
    private var reviewOutcome: EvolutionReviewOutcome? = null

    private fun loop(): EvolutionLoop {
        suggestionStore = EvolutionSuggestionStore(File(temporary.root, "suggestions.jsonl"))
        analysisState = EvolutionAnalysisState(File(temporary.root, "analysis-state.json"))
        return EvolutionLoop(
            suggestionStore = suggestionStore,
            analysisState = analysisState,
            propose = { evidence, _ ->
                proposals += evidence
                proposalOutcome ?: EvolutionProposalOutcome(PROPOSAL, emptyList())
            },
            review = { _, proposal ->
                reviews += proposal
                reviewOutcome ?: EvolutionReviewOutcome(REVIEW, emptyList())
            },
            installedSkillNames = { listOf("已有技能") },
            installedSkillKeys = { setOf("已有技能") },
        )
    }

    private fun tool(name: String, ok: Boolean = true) =
        EvolutionToolEvent(name, ok, null, 0, durationMillis = 10)

    private fun evidence(
        runId: String = "r1",
        status: String = EvolutionRunEvidence.STATUS_COMPLETED,
        tools: List<EvolutionToolEvent> = listOf(
            tool("read_file"), tool("read_file"), tool("write_file"), tool("terminal"),
        ),
        turns: Int = 3,
        correction: String? = null,
    ) = EvolutionRunEvidence(
        runId = runId,
        status = status,
        startedAtMillis = 0,
        finishedAtMillis = 1_000,
        turns = turns,
        toolEvents = tools,
        approvalWaits = 0,
        approvalWaitMillis = 0,
        userCorrection = correction,
        firstUserMessage = "把日志里的报错找出来",
    )

    @Test
    fun aThinRunIsSkippedWithoutAnyModelCall() = runBlocking {
        val outcome = loop().onRunFinished(evidence(tools = listOf(tool("terminal"))), "c1")

        assertTrue("工具步骤太少不该花两轮请求，实际=$outcome", outcome is EvolutionLoopOutcome.Skipped)
        assertTrue(proposals.isEmpty())
        assertTrue(reviews.isEmpty())
    }

    @Test
    fun aCorrectedOrFailedRunIsSkipped() = runBlocking {
        val loop = loop()

        assertTrue(loop.onRunFinished(evidence(runId = "r1", correction = "方向不对"), "c1")
            is EvolutionLoopOutcome.Skipped)
        assertTrue(loop.onRunFinished(
            evidence(runId = "r2", status = EvolutionRunEvidence.STATUS_FAILED), "c1",
        ) is EvolutionLoopOutcome.Skipped)
        assertTrue(proposals.isEmpty())
    }

    @Test
    fun noProposalMeansNoReviewAndNoSuggestion() = runBlocking {
        proposalOutcome = EvolutionProposalOutcome(null, listOf("not reusable"))

        val outcome = loop().onRunFinished(evidence(), "c1")

        assertTrue(outcome is EvolutionLoopOutcome.NoSuggestion)
        assertEquals("proposal", (outcome as EvolutionLoopOutcome.NoSuggestion).stage)
        assertTrue("提案不成立时不该再花一轮复核", reviews.isEmpty())
        assertTrue(suggestionStore.pending().isEmpty())
    }

    @Test
    fun aRejectedReviewNeverReachesTheSuggestionStore() = runBlocking {
        reviewOutcome = EvolutionReviewOutcome(
            EvolutionProposalReview(
                accepted = false,
                reason = "第三步没有成功证据",
                attribution = "insufficient_evidence",
                confidence = 0.9,
            ),
            emptyList(),
        )

        val outcome = loop().onRunFinished(evidence(), "c1")

        assertEquals("review", (outcome as EvolutionLoopOutcome.NoSuggestion).stage)
        assertTrue(suggestionStore.pending().isEmpty())
    }

    @Test
    fun anAcceptedReviewStillNeedsReusableAttributionAndConfidence() = runBlocking {
        val loop = loop()
        reviewOutcome = EvolutionReviewOutcome(
            EvolutionProposalReview(
                accepted = true,
                reason = "只是模型自己先犯错后补救",
                attribution = "agent_self_recovery",
                confidence = 0.95,
            ),
            emptyList(),
        )

        val outcome = loop.onRunFinished(evidence(), "c1")

        assertEquals("review", (outcome as EvolutionLoopOutcome.NoSuggestion).stage)
        assertTrue(suggestionStore.pending().isEmpty())
    }

    @Test
    fun lowConfidenceAcceptanceIsRejected() = runBlocking {
        reviewOutcome = EvolutionReviewOutcome(
            EvolutionProposalReview(
                accepted = true,
                reason = "证据一般",
                attribution = "reusable_method",
                confidence = 0.5,
            ),
            emptyList(),
        )

        val outcome = loop().onRunFinished(evidence(), "c1")

        assertEquals("review", (outcome as EvolutionLoopOutcome.NoSuggestion).stage)
        assertTrue(suggestionStore.pending().isEmpty())
    }

    @Test
    fun aPassingReviewProducesOnePendingSuggestionAndStartsTheCooldown() = runBlocking {
        val loop = loop()

        val first = loop.onRunFinished(evidence(), "c1")

        assertTrue("应产生建议，实际=$first", first is EvolutionLoopOutcome.Suggested)
        val suggestion = (first as EvolutionLoopOutcome.Suggested).suggestion
        assertEquals("日志排错流程", suggestion.name)
        assertEquals(listOf(suggestion), suggestionStore.pending())
        assertNotNull(analysisState.lastAnalyzedAt("c1"))

        val second = loop.onRunFinished(evidence(runId = "r2"), "c1")

        assertTrue("同一会话冷却期内不该再次分析，实际=$second", second is EvolutionLoopOutcome.Skipped)
        assertEquals(1, proposals.size)
    }

    @Test
    fun aPendingSuggestionBlocksAnotherOneButNotAfterHandling() = runBlocking {
        val loop = loop()
        assertTrue(loop.onRunFinished(evidence(), "c1") is EvolutionLoopOutcome.Suggested)
        assertNull("已有待处理建议时不再分析", analysisState.lastAnalyzedAt("c2"))

        val blocked = loop.onRunFinished(evidence(runId = "r2"), "c2")
        assertTrue(blocked is EvolutionLoopOutcome.Skipped)
        assertEquals("pending_suggestion_waiting", (blocked as EvolutionLoopOutcome.Skipped).reason)
    }

    @Test
    fun theStoreStillRejectsASkillThatAlreadyExists() = runBlocking {
        proposalOutcome = EvolutionProposalOutcome(PROPOSAL.copy(name = "已有技能"), emptyList())

        val outcome = loop().onRunFinished(evidence(), "c1")

        assertEquals("store", (outcome as EvolutionLoopOutcome.NoSuggestion).stage)
        assertTrue(suggestionStore.pending().isEmpty())
    }

    private companion object {
        val PROPOSAL = EvolutionSkillProposal(
            name = "日志排错流程",
            summary = "按顺序读取日志、定位报错并给出修复",
            whenToUse = "需要从应用日志里定位报错原因时",
            whyReusable = "流程只依赖日志读取与终端命令，不依赖本次的具体文件内容",
            steps = listOf("读取目标日志文件", "用终端筛选错误行", "写出修复建议"),
            evidenceRefs = listOf("run:r1/tool:read_file", "run:r1/tool:terminal"),
            confidence = 0.82,
        )

        val REVIEW = EvolutionProposalReview(
            accepted = true,
            reason = "每一步都有成功调用，流程可脱离本次数据复用",
            attribution = "reusable_method",
            confidence = 0.86,
        )
    }
}
