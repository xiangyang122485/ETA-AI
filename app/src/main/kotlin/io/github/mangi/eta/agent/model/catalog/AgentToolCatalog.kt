package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray
import io.github.mangi.eta.agent.model.AgentGuiFunctionToolCatalog
import io.github.mangi.eta.agent.model.AgentToolSourceToolCatalog
import io.github.mangi.eta.agent.model.AgentMainScreenReturnToolCatalog
import io.github.mangi.eta.agent.model.AgentEvolutionToolCatalog
import io.github.mangi.eta.agent.model.AgentUserAssistanceToolCatalog
import io.github.mangi.eta.agent.model.AgentPlanToolCatalog
import io.github.mangi.eta.agent.model.AgentConnectorToolCatalog
import io.github.mangi.eta.agent.model.AgentCloudDriveToolCatalog
import io.github.mangi.eta.agent.model.AgentKnowledgeToolCatalog
import io.github.mangi.eta.agent.model.AgentBrowserDevtoolsToolCatalog
import io.github.mangi.eta.agent.model.AgentAskUserToolCatalog
import io.github.mangi.eta.agent.model.AgentLinuxEnvironmentToolCatalog
import io.github.mangi.eta.agent.model.AgentFridaToolCatalog
import io.github.mangi.eta.agent.model.AgentGuiModeToolCatalog
import io.github.mangi.eta.agent.model.AgentHomeToolCatalog
import io.github.mangi.eta.agent.team.AgentTeamToolCatalog
import io.github.mangi.eta.agent.team.SuperAgentToolCatalog

/**
 * 声明模型可见的工具及其 JSON Schema；不包含任何执行逻辑。
 *
 * 一次请求的前缀（工具 schema 加系统提示）每轮都要重发，而未命中上游缓存时整段前缀要先预填：
 * 实测 30k 未命中 token 约 8 秒、60k 约 16–30 秒，命中时只要 1 秒左右。目录因此不分组、
 * 不做按需加载：每一轮发同一份完整目录，靠字节稳定拿满上游缓存；体量本身靠压缩描述控制。
 */
/**
 * 决定这一轮目录内容的全部输入。运行内这些输入没变时目录逐字节相同，
 * 可以直接复用上一轮的 [JSONArray]，不必每轮重建 13 万字符的对象树。
 */
internal data class AgentToolCatalogInputs(
    val capabilities: AgentToolCapabilities,
    val knowledgeEnabled: Boolean,
    val cloudDriveEnabled: Boolean,
    val disabledTools: Set<String>,
    val dynamicToolNames: Set<String>,
    /** 本次 run 已启用的冷工具与冷族；变化时目录要整体重建。 */
    val enabledCold: Set<String> = emptySet(),
)

internal object AgentToolCatalog {
    fun build(
        terminalTools: Boolean,
        browserTools: Boolean,
        deviceDirectTools: Boolean = true,
        deviceSensitiveReadTools: Boolean = false,
        deviceSensitiveActionTools: Boolean = false,
        skillGitHubDiscovery: Boolean = false,
        skillGitHubInstall: Boolean = false,
        memoryTools: Boolean = false,
        memoryWritable: Boolean = true,
        knowledgeTools: Boolean = false,
        knowledgeWritable: Boolean = true,
        cloudDriveTools: Boolean = false,
        capabilities: AgentToolCapabilities = AgentToolCapabilities(rootAvailable = true),
        localWebSearch: Boolean = true,
        evolutionTools: Boolean = false,
        teamTools: Boolean = false,
        superAgentTools: Boolean = false,
        disabledTools: Set<String> = emptySet(),
    ): JSONArray =
        capabilities.project(JSONArray().also { tools ->
            AgentContextAppToolCatalog.appendTo(tools)
            AgentMainScreenReturnToolCatalog.appendTo(tools)
            AgentGestureToolCatalog.appendTo(tools)
            AgentGuiModeToolCatalog.appendTo(tools)
            AgentTextSystemToolCatalog.appendTo(tools)
            tools.put(AgentAskUserToolCatalog.schema())
            // 计划账与界面无关，核心目录常备：长任务续跑要靠它。
            tools.put(AgentPlanToolCatalog.schema())
            // 连接器能力缺口推荐同样与界面无关，核心目录常备，避免模型只能认定当前工具做不到。
            tools.put(AgentConnectorToolCatalog.schema())
            AgentDeviceToolCatalog.appendCapabilityStatus(tools)
            AgentToolSourceToolCatalog.appendTo(tools)
            AgentGuiFunctionToolCatalog.appendTo(tools)
            AgentDeviceToolCatalog.appendTo(
                tools,
                directTools = deviceDirectTools,
                sensitiveReadTools = deviceSensitiveReadTools,
                sensitiveActionTools = deviceSensitiveActionTools,
            )
            // 设备空间走原生目录：不经过 mcp_tools / mcp_call，少一次目录往返。
            AgentHomeToolCatalog.appendTo(tools)
            if (browserTools) {
                AgentWebToolCatalog.appendTo(tools, includeSearch = localWebSearch)
                AgentBrowserToolCatalog.appendTo(tools)
                AgentBrowserDevtoolsToolCatalog.appendTo(tools)
                // 私密步骤交回用户：它与浏览器配套出现，但不是调试能力。
                AgentUserAssistanceToolCatalog.appendTo(tools)
            }
            AgentSkillToolCatalog.appendTo(
                tools,
                githubDiscovery = skillGitHubDiscovery,
                githubInstall = skillGitHubInstall,
            )
            if (memoryTools) AgentMemoryToolCatalog.appendTo(tools, writable = memoryWritable)
            if (knowledgeTools) AgentKnowledgeToolCatalog.appendTo(tools, writable = knowledgeWritable)
            if (cloudDriveTools) AgentCloudDriveToolCatalog.appendTo(tools)
            if (evolutionTools) AgentEvolutionToolCatalog.appendTo(tools)
            if (teamTools) AgentTeamToolCatalog.appendTo(tools)
            if (superAgentTools) SuperAgentToolCatalog.appendTo(tools)
            if (terminalTools) {
                AgentFileVisionToolCatalog.appendTo(tools)
                AgentTerminalToolCatalog.appendTo(tools)
                AgentLinuxEnvironmentToolCatalog.appendTo(tools)
                AgentFridaToolCatalog.appendTo(tools)
                AgentFileToolCatalog.appendTo(tools)
            }
        }).let { projected ->
            if (disabledTools.isEmpty()) {
                projected
            } else {
                JSONArray().also { filtered ->
                    for (index in 0 until projected.length()) {
                        val tool = projected.getJSONObject(index)
                        val name = tool.getJSONObject("function").getString("name")
                        if (AgentConsolidatedTools.find(name) != null) {
                            AgentConsolidatedTools.filterTool(tool) { member ->
                                Prefs.isToolEnabledInSet(member.legacyName, disabledTools)
                            }?.let(filtered::put)
                        } else if (Prefs.isToolEnabledInSet(name, disabledTools)) {
                            filtered.put(tool)
                        }
                    }
                }
            }
        }
}
