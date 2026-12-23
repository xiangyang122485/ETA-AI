package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.skill.SkillContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelClient

class AgentPromptHistoryGuardTest {
    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "固定约束",
    )

    @Test
    fun snapshotRoundTripKeepsSummaryAndEndsWithTheCurrentUserTurn() {
        val summary = AgentModelClient.ConversationMessage(
            role = "assistant",
            content = "[Eta 上下文摘要 · 归档 fold-1] 已完成 B 站三连评论任务。",
            contextSummary = true,
            compactedUserTurns = 3,
            summaryThroughUserTurn = 3,
            compactionArchiveId = "fold-1",
        )
        val snapshot = AgentContextSnapshot(operationId = "run-1", messages = listOf(summary))
        val decoded = checkNotNull(AgentContextSnapshot.decode(snapshot.encode()))
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "继续",
            images = emptyList(),
            history = decoded.messages,
            skillContext = SkillContext.EMPTY,
        )
        assertTrue(messages.toString().contains("B 站三连评论"))
        assertEquals("user", messages.getJSONObject(messages.length() - 1).optString("role"))
    }

    @Test
    fun onlyTheLatestSummaryIsSentAndItStaysAheadOfOrdinaryHistory() {
        val messages = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "新问题",
            images = emptyList(),
            history = listOf(
                AgentModelClient.ConversationMessage(
                    "assistant", "旧摘要 fold-1", contextSummary = true, compactionArchiveId = "fold-1",
                ),
                AgentModelClient.ConversationMessage("user", "普通提问"),
                AgentModelClient.ConversationMessage(
                    "assistant", "新摘要 fold-2", contextSummary = true,
                    compactedUserTurns = 1, compactionArchiveId = "fold-2",
                ),
                AgentModelClient.ConversationMessage("user", "继续"),
            ),
            skillContext = SkillContext.EMPTY,
        )
        val summarized = (0 until messages.length()).map { messages.getJSONObject(it) }
            .filter { it.optBoolean("_eta_context_summary") }
        assertEquals(1, summarized.size)
        assertTrue(summarized.single().optString("content").contains("fold-2"))
        val summaryIndex = (0 until messages.length()).indexOfFirst {
            messages.getJSONObject(it).optBoolean("_eta_context_summary")
        }
        val firstHistoryIndex = (0 until messages.length()).indexOfFirst {
            messages.getJSONObject(it).optString("role") == "user"
        }
        assertTrue(summaryIndex < firstHistoryIndex)
        assertFalse(messages.toString().contains("旧摘要 fold-1"))
    }
}
