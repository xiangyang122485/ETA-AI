package io.github.mangi.eta.ui.app

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunAutoResumeTest {
    private val now = 1_000_000_000_000L

    @Test
    fun eligibleInterruptedChatGetsOneResumeAtTheNextCount() {
        val payload = AgentUiHandoffPayload(conversationId = "conv-1", autoResumeCount = 1).toJson()
        val candidates = plan(listOf(checkpoint("run-1", payload = payload)))

        assertEquals(1, candidates.size)
        assertEquals("conv-1", candidates.single().conversationId)
        assertEquals("续跑次数要加一，进程再死一次也停得住", 2, candidates.single().resumeCount)
    }

    @Test
    fun legacyPayloadDefaultsToZeroAndStillResumes() {
        val candidates = plan(listOf(checkpoint("run-1", payload = "conv-1")))

        assertEquals(1, candidates.single().resumeCount)
    }

    @Test
    fun ineligibleRunsAreLeftForTheUser() {
        val cases = mapOf(
            "换回复" to checkpoint("run-rewrite", operation = AgentRuntimeWire.OP_REWRITE_REPLY),
            "太久以前" to checkpoint("run-old", updatedAt = now - AgentRunAutoResume.WINDOW_MS - 1),
            "没有轨迹" to checkpoint("run-empty", transcript = emptyList(), contextSnapshot = null),
            "会话已删" to checkpoint("run-gone", payload = "conv-deleted"),
            "会话还在跑" to checkpoint("run-busy", payload = "conv-busy"),
            "模型未配置" to checkpoint("run-nomodel", payload = "conv-nomodel"),
            "次数已满" to checkpoint(
                "run-full",
                payload = AgentUiHandoffPayload(conversationId = "conv-1", autoResumeCount = 2).toJson(),
            ),
        )
        cases.forEach { (label, checkpoint) ->
            assertTrue(label, plan(listOf(checkpoint)).isEmpty())
        }
    }

    @Test
    fun payloadRoundTripKeepsTheResumeCount() {
        val decoded = AgentUiHandoffPayload.from(
            AgentUiHandoffPayload(conversationId = "conv-9", autoResumeCount = 1).toJson(),
        )

        assertEquals("conv-9", decoded.conversationId)
        assertEquals(1, decoded.autoResumeCount)
        assertEquals("旧载荷没有这个字段时按 0 处理", 0, AgentUiHandoffPayload.from("conv-9").autoResumeCount)
        assertEquals(0, AgentUiHandoffPayload.from(AgentUiHandoffPayload("conv-9").toJson()).autoResumeCount)
    }

    private fun plan(interrupted: List<AgentRunCheckpointStore.Checkpoint>): List<AgentRunAutoResume.Candidate> =
        AgentRunAutoResume.plan(
            interrupted = interrupted,
            now = now,
            conversationIds = setOf("conv-1", "conv-busy", "conv-nomodel"),
            busyConversationIds = setOf("conv-busy"),
            resumableConversationIds = setOf("conv-1", "conv-busy"),
        )

    private fun checkpoint(
        runId: String,
        payload: String = "conv-1",
        operation: String = AgentRuntimeWire.OP_CHAT,
        updatedAt: Long = now - 60_000,
        transcript: List<AgentModelClient.ConversationMessage> =
            listOf(AgentModelClient.ConversationMessage(role = "assistant", content = "部分输出")),
        contextSnapshot: io.github.mangi.eta.agent.model.AgentContextSnapshot? = null,
    ): AgentRunCheckpointStore.Checkpoint =
        AgentRunCheckpointStore.Checkpoint(
            runId = runId,
            ownerInstanceId = "instance",
            handoff = AgentRuntimeWire.EntryHandoff(
                id = runId,
                source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = payload,
            ),
            events = emptyList(),
            createdAt = updatedAt,
            updatedAt = updatedAt,
            contextSnapshot = contextSnapshot,
            operation = operation,
            transcript = transcript,
        )
}
