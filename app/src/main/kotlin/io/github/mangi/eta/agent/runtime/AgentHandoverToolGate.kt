package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.approval.AgentApprovalCenter
import io.github.mangi.eta.agent.approval.AgentApprovalOutcome
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

internal class AgentHandoverToolGate(
    runId: String,
    private val isCancelled: () -> Boolean,
    private val currentEpisode: () -> Long? = {
        VirtualScreenCoordinator.handoverEpisode.takeIf { VirtualScreenCoordinator.handoverIsOpen() }
    },
    private val awaitAnswer: (Long) -> AgentApprovalOutcome = { episode ->
        AgentApprovalCenter.awaitHandoverResume(
            runId, episode, VirtualScreenCoordinator.handoverDetail(), isCancelled,
        )
    },
    private val resume: (Long) -> Boolean = { episode ->
        runBlocking { VirtualScreenCoordinator.resumeHandover(episode) }
    },
    private val end: (Long) -> Unit = { episode -> VirtualScreenCoordinator.endHandover(episode) },
    private val endedEpisode: () -> Long = { VirtualScreenCoordinator.endedHandoverEpisode },
) {
    private val endedEpisodeAtStart = endedEpisode()

    /** 并发派发子任务时，写这一侧在 IO 线程、读那一侧在别的兄弟协程上；不加 volatile 会读到旧值， latch 形同没生效。 */
    @Volatile
    private var terminalOutcome: AgentApprovalOutcome? = null

    @Volatile
    private var returnUnconfirmed = false

    fun beforeTool(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult? {
        terminalOutcome?.let { return answer(it, call) }
        if (endedEpisode() > endedEpisodeAtStart) {
            terminalOutcome = AgentApprovalOutcome.DENY
            return answer(AgentApprovalOutcome.DENY, call)
        }
        if (returnUnconfirmed) return unconfirmedReturn(call)
        val episode = currentEpisode() ?: return null
        val outcome = awaitAnswer(episode).let {
            if (isCancelled()) AgentApprovalOutcome.CANCELLED else it
        }
        if (outcome == AgentApprovalOutcome.ALLOW) {
            if (!resume(episode)) {
                returnUnconfirmed = true
                return unconfirmedReturn(call)
            }
            return null
        }
        terminalOutcome = outcome
        if (outcome == AgentApprovalOutcome.DENY) end(episode)
        return answer(outcome, call)
    }

    private fun unconfirmedReturn(call: AgentModelClient.ToolCall) = AgentModelClient.ToolResult(
        content = JSONObject()
            .put("ok", false)
            .put("executed", false)
            .put("tool", call.name)
            .put("code", "HANDOVER_RETURN_UNCONFIRMED")
            .put("message", "未能确认应用已返回虚拟屏，本轮剩余工具均未执行。请说明当前进展和阻塞原因，结束本轮；不要宣称回屏成功。")
            .toString(),
    )

    private fun answer(
        outcome: AgentApprovalOutcome,
        call: AgentModelClient.ToolCall,
    ): AgentModelClient.ToolResult {
        val message = when (outcome) {
            AgentApprovalOutcome.DENY ->
                "用户按了「结束」：按用户判断，这件事已经做完。本轮剩余工具均不再执行；" +
                    "请如实说明已经完成的部分和结果，正常结束本轮。"
            AgentApprovalOutcome.NOT_ANSWERED ->
                "交接尚未收到答复，操作未执行。请说明当前进展和阻塞原因，结束本轮。"
            else -> "用户在交接等待期间停止了本次运行，操作未执行。"
        }
        return AgentModelClient.ToolResult(
            content = JSONObject()
                // 三条出口都没有把工具执行掉，所以 `ok` 与相邻的 HANDOVER_RETURN_UNCONFIRMED 同一口径。
                // 「按用户判断已做完」是本轮怎么收尾的指令，不是这一次调用的结果——写回 true 会让模型把
                // 没跑过的动作说成成功。
                .put("ok", false)
                .put("executed", false)
                .put("tool", call.name)
                .put("handover", outcome.name)
                .put(
                    "code",
                    when (outcome) {
                        AgentApprovalOutcome.DENY -> "USER_MARKED_DONE"
                        AgentApprovalOutcome.NOT_ANSWERED -> "HANDOVER_NOT_ANSWERED"
                        else -> "RUN_CANCELLED"
                    },
                )
                .put("message", message)
                .toString(),
        )
    }
}