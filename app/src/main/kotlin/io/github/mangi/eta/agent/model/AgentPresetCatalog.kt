package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.EtaKernel

/**
 * 会话级 Agent 预设（模式）：预先定义一组工具能力开关与行为提示。
 * 预设绑定在会话创建/选择时，并随会话持久化；修改预设只影响之后新建的会话。
 * 对比 DSH 的 Agent Preset：模式 = 该会话挂载的插件、工具与提示词组合。
 */
data class AgentPresetProfile(
    val id: String,
    val name: String,
    val description: String,
    val order: Int,
    /** null 表示沿用用户在设置里的能力开关；false 为强制关闭；true 为强制开启。 */
    val terminalTools: Boolean? = null,
    val browserTools: Boolean? = null,
    val deviceDirectTools: Boolean? = null,
    val deviceSensitiveReadTools: Boolean? = null,
    val deviceSensitiveActionTools: Boolean? = null,
    val subagentTools: Boolean? = null,
    /** 追加到系统提示词末尾的模式说明；空字符串不追加。 */
    val promptGuidance: String = "",
)

object AgentPresetCatalog {
    const val DEFAULT_ID = "standard"

    val builtins: List<AgentPresetProfile> = listOf(
        AgentPresetProfile(
            id = DEFAULT_ID,
            name = "标准模式",
            description = "完整能力：设备、终端、文件、网页与子代理均按设置启用。",
            order = 1,
        ),
        AgentPresetProfile(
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
        AgentPresetProfile(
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

    /** 插件贡献的预设 id 带插件 owner 命名空间，卸载/停用后自动消失。 */
    fun pluginPresetId(ownerId: String, presetId: String): String = "plugin:$ownerId:$presetId"

    fun pluginPresets(): List<AgentPresetProfile> =
        EtaKernel.agentPresetContributions().map { (ownerId, preset) ->
            AgentPresetProfile(
                id = pluginPresetId(ownerId, preset.id),
                name = preset.name,
                description = preset.description,
                order = preset.order,
                terminalTools = preset.terminalTools,
                browserTools = preset.browserTools,
                deviceDirectTools = preset.deviceDirectTools,
                deviceSensitiveReadTools = preset.deviceSensitiveReadTools,
                deviceSensitiveActionTools = preset.deviceSensitiveActionTools,
                subagentTools = preset.subagentTools,
                promptGuidance = preset.promptGuidance,
            )
        }

    /** 内置预设 + 当前启用插件贡献的预设，按 order 稳定排序。 */
    fun all(): List<AgentPresetProfile> =
        (builtins + pluginPresets()).sortedBy(AgentPresetProfile::order)

    fun find(id: String?): AgentPresetProfile =
        all().firstOrNull { it.id == id } ?: builtins.first()
}
