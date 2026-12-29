package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.EtaKernel

/**
 * 会话级 Agent 控制项（由插件通过 agent.controls 扩展点贡献）。
 * 开关状态按会话持久化；启用时提示词与运行策略由宿主统一解释，不在宿主写死具体控制项。
 */
data class AgentControlProfile(
    val id: String,
    val title: String,
    val description: String,
    val order: Int,
    val promptGuidance: String = "",
    val disableReasoning: Boolean = false,
    val disableSubagent: Boolean = false,
    val compactInstructions: Boolean = false,
    val goalMode: Boolean = false,
)

object AgentControlCatalog {
    fun pluginControlId(ownerId: String, controlId: String): String = "plugin:$ownerId:$controlId"

    fun all(): List<AgentControlProfile> =
        EtaKernel.agentControlContributions()
            .map { (ownerId, control) ->
                AgentControlProfile(
                    id = pluginControlId(ownerId, control.id),
                    title = control.title,
                    description = control.description,
                    order = control.order,
                    promptGuidance = control.promptGuidance,
                    disableReasoning = control.disableReasoning,
                    disableSubagent = control.disableSubagent,
                    compactInstructions = control.compactInstructions,
                    goalMode = control.goalMode,
                )
            }
            .sortedWith(compareBy<AgentControlProfile> { it.order }.thenBy { it.id })

    fun active(enabledIds: Set<String>): List<AgentControlProfile> =
        if (enabledIds.isEmpty()) emptyList() else all().filter { it.id in enabledIds }
}
