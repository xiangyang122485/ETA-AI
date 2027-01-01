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
    /** 完整系统提示词；非空时选中该预设后由它完整覆盖系统提示词。 */
    val systemPrompt: String = "",
    /** 按段覆盖系统提示词（key 为 AgentPromptSegmentIds.canonical 值）；空文本表示屏蔽该段。 */
    val promptOverrides: Map<String, String> = emptyMap(),
)

object AgentPresetCatalog {
    /** 历史/缺省预设 id；目录完全由插件贡献时仍用它作为兼容别名。 */
    const val DEFAULT_ID = "standard"

    /** 插件贡献的预设 id 带插件 owner 命名空间，卸载/停用后自动消失。 */
    fun pluginPresetId(ownerId: String, presetId: String): String = "plugin:$ownerId:$presetId"

    private fun profile(ownerId: String, preset: io.github.mangi.eta.plugin.AgentPresetContribution): AgentPresetProfile =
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
            systemPrompt = preset.systemPrompt,
            promptOverrides = preset.promptOverrides,
        )

    private fun sortedProfiles(
        contributions: List<Pair<String, io.github.mangi.eta.plugin.AgentPresetContribution>>,
    ): List<AgentPresetProfile> =
        contributions.map { (ownerId, preset) -> profile(ownerId, preset) }
            .sortedWith(compareBy<AgentPresetProfile> { it.order }.thenBy { it.id })
            .distinctBy { it.id }

    /** 当前启用插件（含内置插件）贡献的全部预设，宿主不再内置任何写死的预设列表。 */
    fun all(): List<AgentPresetProfile> =
        sortedProfiles(EtaKernel.agentPresetContributions())

    fun find(id: String?): AgentPresetProfile {
        val contributions = EtaKernel.agentPresetContributions()
        val profiles = sortedProfiles(contributions)
        profiles.firstOrNull { it.id == id }?.let { return it }
        // 兼容旧会话持久化的裸 id（如 standard/creator/chat）：按插件内局部 id 唯一匹配。
        if (!id.isNullOrBlank() && !id.startsWith("plugin:")) {
            val legacy = contributions.filter { (_, preset) -> preset.id == id }
            if (legacy.size == 1) {
                val (ownerId, preset) = legacy.single()
                return profile(ownerId, preset)
            }
        }
        // 预设所属插件被停用/卸载/替换后，会话里残留的 plugin:* id 不能成为悬空覆盖：
        // 优先回退到内置标准预设，内置提示词原样恢复。
        contributions.firstOrNull { (_, preset) -> preset.id == DEFAULT_ID }?.let { (ownerId, preset) ->
            return profile(ownerId, preset)
        }
        return profiles.firstOrNull() ?: AgentPresetProfile(
            id = id?.takeIf { it.isNotBlank() } ?: DEFAULT_ID,
            name = id?.takeIf { it.isNotBlank() } ?: DEFAULT_ID,
            description = "",
            order = Int.MAX_VALUE,
        )
    }
}
