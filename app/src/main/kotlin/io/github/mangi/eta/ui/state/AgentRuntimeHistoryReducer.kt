package io.github.mangi.eta.ui.state

import io.github.mangi.eta.agent.model.AgentContextSnapshot
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.UserMessageUi

/** live result 与 outbox recovery 共用的 history 幂等提交点。 */
internal object AgentRuntimeHistoryReducer {
    /** 幂等标记只需要覆盖最近的恢复窗口，避免长会话无限增长。 */
    private const val MAX_APPLIED_RUN_IDS = 200
    data class Outcome(
        val state: AgentChatHomeUiState,
        val alreadyApplied: Boolean,
    )

    fun apply(
        state: AgentChatHomeUiState,
        runId: String,
        additions: List<AgentModelClient.ConversationMessage>,
        snapshot: AgentContextSnapshot? = null,
        retainPendingSupplements: Boolean = snapshot != null,
    ): Outcome {
        if (runId in state.appliedRuntimeRunIds) {
            return Outcome(state, alreadyApplied = true)
        }
        val validSnapshot = snapshot?.takeIf { it.operationId == runId }
        val consumedSupplements = maxOf(additions.count { it.role == "user" }, validSnapshot?.consumedSupplementCount ?: 0)
        val pendingSupplements = if (!retainPendingSupplements) emptyList() else state.messages.filterIsInstance<UserMessageUi>()
            .filter { it.id.startsWith("user-$runId-supplement-") }
            .sortedBy { it.id.substringAfterLast('-').toIntOrNull() ?: 0 }
            .drop(consumedSupplements)
            .map { AgentModelClient.buildUserHistoryMessage(it.content, emptyList()).copy(messageId = it.id) }
        val history = if (validSnapshot != null) {
            val currentTurns = state.history.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }
            val extra = (currentTurns - validSnapshot.consumedUserTurns).coerceAtLeast(0)
            val users = state.history.indices.filter { state.history[it].role == "user" }
            val laterHistory = if (extra > 0) state.history.drop(users.takeLast(extra).first()) else emptyList()
            // 快照与 transcript 独立落盘；崩溃时仍须接上快照之后已完成的批次。
            // 边界大于本次增量时不能抛错，也不能把增量全丢掉：宁可重复一次，也不能让下一次请求失忆。
            val covered = (validSnapshot.consumedTranscriptMessages ?: additions.size)
                .takeIf { it in 0..additions.size } ?: 0
            val merged = validSnapshot.messages + additions.drop(covered) + laterHistory + pendingSupplements
            merged.retainingSnapshotSummary(validSnapshot.messages, pendingSupplements)
        } else state.history + additions + pendingSupplements
        return Outcome(
            state = state.copy(
                journal = AgentConversationCodec.trimJournal(
                    state.journal.ifEmpty { state.history } + additions + pendingSupplements,
                ),
                history = history,
                appliedRuntimeRunIds = (state.appliedRuntimeRunIds + runId).takeLast(MAX_APPLIED_RUN_IDS),
            ),
            alreadyApplied = false,
        )
    }

    fun wasApplied(state: AgentChatHomeUiState, runId: String): Boolean =
        runId in state.appliedRuntimeRunIds

    /**
     * 压缩快照里的摘要必须留在会话里：下一次请求靠它接上前文。
     *
     * 正常路径下摘要已经在 [merged] 里；只有历史被过滤到只剩系统消息时才需要回退，
     * 或补回快照摘要。任何情况下都不能把会话变成「只有系统提示 + 新用户消息」。
     */
    private fun List<AgentModelClient.ConversationMessage>.retainingSnapshotSummary(
        snapshotMessages: List<AgentModelClient.ConversationMessage>,
        pendingSupplements: List<AgentModelClient.ConversationMessage>,
    ): List<AgentModelClient.ConversationMessage> {
        val snapshotSummary = snapshotMessages.lastOrNull { it.contextSummary } ?: return this
        if (any { it.contextSummary }) return this
        val hasConversationContent = any {
            it.role == "user" || it.role == "assistant" || it.role == "tool"
        }
        return if (hasConversationContent) {
            listOf(snapshotSummary) + this
        } else {
            snapshotMessages + pendingSupplements
        }
    }
}
