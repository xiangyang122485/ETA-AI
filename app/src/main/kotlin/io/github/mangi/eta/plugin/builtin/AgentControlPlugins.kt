package io.github.mangi.eta.plugin.builtin

import io.github.mangi.eta.plugin.AgentControlContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime

/**
 * 内置 Agent 控制项插件：计划模式、目标模式、省 Token 模式与外部插件一样通过 agent.controls 扩展点贡献，
 * Agent 模式页直接渲染这些开关，宿主不硬编码具体控制项名称。
 */
internal object CoreAgentControlsPlugin : EtaPlugin {
    const val ID = "core.agent_controls"

    val manifest = PluginManifest(
        id = ID,
        name = "Agent 控制",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.AGENT_CONTROLS),
    )

    override fun enable(context: PluginContext) {
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "plan_mode",
                title = "计划模式",
                description = "任务自动拆解为分步计划并逐步执行：根据进展自动更新计划状态，直到全部步骤完成。",
                order = 1,
                promptGuidance = "当前会话处于「计划模式」：收到任务后立即用 task_plan 拆解为可执行的有序分步计划（每步可验证），" +
                    "不要等待用户批准，直接按计划逐步执行；每完成一步立即用 task_plan 更新状态，遇到阻塞记录 blocked 并调整后续步骤，全部完成后核对结果并收尾。",
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "goal_mode",
                title = "目标模式",
                description = "当前输入会成为会话目标，显示在输入框上方；Agent 会持续工作直到目标真正完成，期间仍可正常对话。",
                order = 2,
                promptGuidance = "当前会话处于「目标模式」：会话目标会明确列在用户指令中。每轮围绕目标持续推进并验证结果；" +
                    "用户仍可随时插入新要求或纠正方向，但不要偏离目标。只有目标经实际验证真正完成时，才在最终回复末尾单独输出 <!--GOAL_DONE-->；" +
                    "若本轮尚未完成，说明当前进展与下一步，不要输出该标记。",
                goalMode = true,
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "token_saver",
                title = "省 Token 模式",
                description = "精简指令集：把同一套系统规则压缩到约一半，同时关闭思考与子代理，以最少 Token 完成任务。",
                order = 3,
                promptGuidance = "当前会话处于「省 Token 模式」：系统规则已压缩为精简指令集但仍须完整遵守。回答简短直接，不复述问题，不重复已知信息；" +
                    "优先使用已有上下文和最小必要工具调用，避免长篇推理与冗余解释。",
                disableReasoning = true,
                disableSubagent = true,
                compactInstructions = true,
            ),
        )
    }
}
