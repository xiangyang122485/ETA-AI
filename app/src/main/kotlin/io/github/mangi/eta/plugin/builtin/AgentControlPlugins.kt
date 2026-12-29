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
                description = "开启后，对话将不会修改文件，而是先向用户确认一个计划，批准后才开始实施。",
                order = 1,
                promptGuidance = "当前会话处于「计划模式」：先充分只读调查并明确目标、约束与风险，再向用户给出可执行的计划并等待确认；" +
                    "在用户明确批准前，不得写入或删除文件、执行修改型终端命令、启动会改变设备或服务状态的操作。",
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "goal_mode",
                title = "目标模式",
                description = "将开启后的下一条消息作为当前聊天的任务目标，持续围绕目标推进并验证完成。",
                order = 2,
                promptGuidance = "当前会话处于「目标模式」：把开启目标模式后的第一条用户消息视为当前会话任务目标；" +
                    "后续每轮都围绕该目标推进，避免偏离目标，并在收尾前核对目标是否真正完成。",
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "token_saver",
                title = "省 Token 模式",
                description = "极致节省 Token：关闭思考与子代理，压缩提示与回复，只保留必要调查和工具调用。",
                order = 3,
                promptGuidance = "当前会话处于「省 Token 模式」：极致压缩上下文与输出。回答尽量简短直接，不复述用户问题，不重复已知信息；" +
                    "优先使用已有上下文和最小必要工具调用，避免长篇推理与冗余解释。",
                disableReasoning = true,
                disableSubagent = true,
            ),
        )
    }
}
