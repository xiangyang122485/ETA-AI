package io.github.mangi.eta.plugin.builtin

import io.github.mangi.eta.plugin.AgentPresetContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime

/**
 * 内置 Agent 预设插件：标准/创造/聊天模式与外部插件一样通过 agent.presets 扩展点贡献，
 * 宿主目录和界面不再硬编码任何预设内容。
 */
internal object CoreAgentPresetsPlugin : EtaPlugin {
    const val ID = "core.agent_presets"

    val manifest = PluginManifest(
        id = ID,
        name = "Agent 预设",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.AGENT_PRESETS),
    )

    override fun enable(context: PluginContext) {
        context.contribute(
            ExtensionPoints.AGENT_PRESETS,
            AgentPresetContribution(
                id = "standard",
                name = "标准模式",
                description = "完整能力：设备、终端、文件、网页与子代理均按设置启用。",
                order = 1,
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_PRESETS,
            AgentPresetContribution(
                id = "creator",
                name = "创造模式",
                description = "面向 Eta 插件、ETAP 扩展、工作流与界面定制；启用终端与网页，关闭手机控制。",
                order = 2,
                terminalTools = true,
                browserTools = true,
                deviceDirectTools = false,
                deviceSensitiveReadTools = false,
                deviceSensitiveActionTools = false,
                subagentTools = true,
                promptGuidance = "当前会话处于「创造模式」：优先帮助用户扩展 Eta 本身（编写/调试 ETAP 插件、工作流、提示词预设、技能与界面定制）。" +
                    "先检查现有插件与文档，再给出可运行的实现并实际验证；不要复刻完整 DSH 运行时，保持 Eta 轻量、快、省电。" +
                    "只使用当前已暴露的工具，不虚构不存在的接口。",
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_PRESETS,
            AgentPresetContribution(
                id = "chat",
                name = "聊天模式",
                description = "轻量日常对话：关闭终端、网页、设备控制与子代理，只保留基础对话能力。",
                order = 3,
                terminalTools = false,
                browserTools = false,
                deviceDirectTools = false,
                deviceSensitiveReadTools = false,
                deviceSensitiveActionTools = false,
                subagentTools = false,
                promptGuidance = "当前会话处于「聊天模式」：直接、简洁地回答用户问题，优先纯文本对话。" +
                    "不要假设终端、文件、网页、设备控制或子代理工具可用；需要这些能力时，明确告诉用户可以新开「标准模式」或「创造模式」会话。",
            ),
        )
    }
}
