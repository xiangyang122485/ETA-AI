package io.github.mangi.eta.plugin.builtin

import io.github.mangi.eta.agent.team.AgentTeamToolCatalog
import io.github.mangi.eta.agent.team.SuperAgentToolCatalog
import io.github.mangi.eta.agent.team.TeamNativeToolBridge
import io.github.mangi.eta.plugin.AgentControlContribution
import io.github.mangi.eta.plugin.AgentToolContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.PluginToolRisk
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
                description = "精简指令集：把同一套系统规则压缩到约一半，尽量关闭思考（模型强制思考时自动用最低档）与子代理，以最少 Token 完成任务。",
                order = 3,
                promptGuidance = "",
                disableReasoning = true,
                disableSubagent = true,
                compactInstructions = true,
            ),
        )
    }
}

/**
 * 内置插件「智能体团队」：向 Agent 模式页贡献团队协作开关与提示词。
 * 工具 schema 与执行仍由宿主的 agent_team 通道承接；插件停用后开关、提示与工具一并撤回。
 */
internal object CoreAgentTeamPlugin : EtaPlugin {
    const val ID = "core.agent_team"

    val manifest = PluginManifest(
        id = ID,
        name = "智能体团队",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.AGENT_CONTROLS, PluginCapability.AGENT_TOOLS),
    )

    override fun enable(context: PluginContext) {
        context.contribute(
            ExtensionPoints.AGENT_TOOLS,
            AgentToolContribution(
                name = AgentTeamToolCatalog.NAME,
                schema = AgentTeamToolCatalog.schema(),
                risk = PluginToolRisk.ACTION,
                trustedNative = true,
                handler = { argumentsJson -> TeamNativeToolBridge.executeAgentTeam(argumentsJson) },
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "team_mode",
                title = "智能体团队",
                description = "共享任务板与具名 teammate：主代理拆分任务、依赖与写入范围，在同一轮并行派发子代理协作；“邀请智能体”可把角色登记为团队成员。",
                order = 4,
                promptGuidance = "Agent Team mode is on. Use agent_team as the shared task board: first call " +
                    "agent_team(action=\"members\") to see invited roles and active teammates (328 bundled expert roles are available: " +
                    "call agent_team(action=\"roles\", query=\"...\") to search by department/specialty), then lead creates concrete tasks with " +
                    "dependencies and disjoint write_scopes, launches named subagents in the same round so they run in parallel " +
                    "(invited-role members: subagent(name=member.name, subagent_type=member.role_id, ...); library experts: use roles' name as subagent_type), " +
                    "then tracks them with agent_team(list). Teammates run agent_team(list) first, claim a ready task with its " +
                    "expected_revision, do the work, then complete it with a concise result; use send_message to report blockers or " +
                    "findings to lead and inbox to read messages. Use wait_agent to wait for a named teammate (or all active teammates) " +
                    "with a bounded timeout instead of busy polling, and interrupt_agent only when a teammate is stuck or its work " +
                    "is no longer needed; interrupted tasks are released back to pending. Respect dependencies and write_scopes; " +
                    "never overwrite another teammate's files. Keep task updates short and factual, and make the final answer yours.",
            ),
        )
    }
}

/**
 * 内置插件「Super Agent」：向 Agent 模式页贡献总控模式开关与提示词。
 * 任务状态与团队任务板持久化由宿主保存；插件停用后不再出现该模式。
 */
internal object CoreSuperAgentPlugin : EtaPlugin {
    const val ID = "core.super_agent"

    val manifest = PluginManifest(
        id = ID,
        name = "Super Agent",
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = setOf(PluginCapability.AGENT_CONTROLS, PluginCapability.AGENT_TOOLS),
    )

    override fun enable(context: PluginContext) {
        context.contribute(
            ExtensionPoints.AGENT_TOOLS,
            AgentToolContribution(
                name = SuperAgentToolCatalog.NAME,
                schema = SuperAgentToolCatalog.schema(),
                risk = PluginToolRisk.ACTION,
                trustedNative = true,
                handler = { argumentsJson -> TeamNativeToolBridge.executeSuperAgent(argumentsJson) },
            ),
        )
        context.contribute(
            ExtensionPoints.AGENT_CONTROLS,
            AgentControlContribution(
                id = "super_agent_mode",
                title = "Super Agent",
                description = "总控模式：把当前会话交给 Super Agent 统筹，自动拆解目标、调度智能体团队、核验结果并持续汇报；任务状态可跨重启恢复。",
                order = 5,
                promptGuidance = "SUPER AGENT MODE: you are the orchestrator for a persistent mission. Start with " +
                    "super_agent(action=\"get\") to recover mission and team state after a restart, then decompose the objective " +
                    "into agent_team tasks with clear owners, dependencies, write_scopes and acceptance criteria. Dispatch the ready " +
                    "workers as named subagents in parallel (invited-role members use name=member.name and subagent_type=member.role_id; " +
                    "use agent_team(action=\"roles\", query=...) to find matching experts from the bundled 328-role library), review their results against evidence, resolve blockers and keep working " +
                    "until the objective is verified. Record the plan with super_agent(action=\"plan\") and progress with progress; " +
                    "only call request_user when a real decision or missing credential blocks you, and call " +
                    "super_agent(action=\"complete\") with a verified final report. super_agent(get) exposes mission.workspace, " +
                    "an isolated per-mission directory for intermediate files. For multi-source tasks use " +
                    "super_agent(action=\"add_work_item\") or import_work_items to ingest GitHub issue/PR links " +
                    "(public REST, optional token), Feishu links or manual items, then plan_work_items to materialize " +
                    "queued items as agent_team tasks and update_work_item to close them. Do not stop at a plan or generic advice.",
            ),
        )
    }
}
