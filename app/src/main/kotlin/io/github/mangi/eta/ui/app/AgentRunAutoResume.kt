package io.github.mangi.eta.ui.app

import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload

/**
 * 进程重启后的自动续跑判定。
 *
 * 只续跑用户界面发起、近期中断、还有 transcript 或上下文快照的普通对话；
 * 同一会话已续跑 [MAX_RESUMES] 次后不再自动启动，交给用户决定。
 */
internal object AgentRunAutoResume {
    const val MAX_RESUMES = 2
    const val WINDOW_MS = 30 * 60 * 1000L

    data class Candidate(
        val checkpoint: AgentRunCheckpointStore.Checkpoint,
        val conversationId: String,
        val resumeCount: Int,
    )

    fun plan(
        interrupted: List<AgentRunCheckpointStore.Checkpoint>,
        now: Long,
        conversationIds: Set<String>,
        busyConversationIds: Set<String>,
        resumableConversationIds: Set<String>,
    ): List<Candidate> = interrupted
        .asSequence()
        .filter { it.operation == AgentRuntimeWire.OP_CHAT }
        .mapNotNull { checkpoint ->
            val payload = AgentUiHandoffPayload.from(checkpoint.handoff.payload)
            val conversationId = payload.conversationId
            val eligible = conversationId.isNotBlank() &&
                conversationId in conversationIds &&
                conversationId !in busyConversationIds &&
                conversationId in resumableConversationIds &&
                payload.autoResumeCount < MAX_RESUMES &&
                now - checkpoint.updatedAt <= WINDOW_MS &&
                (checkpoint.transcript.isNotEmpty() || checkpoint.contextSnapshot != null)
            if (!eligible) {
                null
            } else {
                Candidate(checkpoint, conversationId, payload.autoResumeCount + 1)
            }
        }
        .toList()

    /** 续跑请求里写给模型的那段话：先核对已生效的副作用，再按计划账继续。 */
    const val RESUME_PROMPT: String =
        "（自动续跑）上一次运行因进程中断而停止，此前的工具结果已经保留。" +
            "请先调用 task_plan 读取计划账，核对已完成的步骤和已经产生的副作用，不要重复已经生效的操作；" +
            "然后从剩余步骤继续，直到任务完成或确实无法继续。无法继续时给出明确原因。"
}