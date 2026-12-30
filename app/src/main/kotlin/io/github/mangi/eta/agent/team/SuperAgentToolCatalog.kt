package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONArray
import org.json.JSONObject

/** Super Agent 原生编排工具：只更新任务状态与计划/报告，复用现有 Agent Runtime 与 Team 任务板。 */
internal object SuperAgentToolCatalog {
    const val NAME = "super_agent"

    val names: Set<String> = setOf(NAME)

    fun appendTo(tools: JSONArray) {
        tools.put(schema())
    }

    fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", NAME)
                .put(
                    "description",
                    "Super Agent mission state for this conversation. Use action=plan after decomposing the objective " +
                        "into team tasks, action=progress to record progress or switch status, action=request_user when a " +
                        "real blocker needs the user, action=complete with a verified final report, and action=get to recover " +
                        "state after restart. Always drive work through agent_team and parallel subagents, not by chatting here.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "action",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray(listOf("get", "plan", "progress", "request_user", "complete", "fail")))
                                        .put("description", "get/plan/progress/request_user/complete/fail"),
                                )
                                .put("plan", JSONObject().put("type", "string").put("description", "Concise plan: tasks, owners, dependencies and verification."))
                                .put("report", JSONObject().put("type", "string").put("description", "Progress summary or final verified report with evidence."))
                                .put("question", JSONObject().put("type", "string").put("description", "Only the decision or missing input the user must provide."))
                                .put("status", JSONObject().put("type", "string").put("description", "Optional explicit status for progress: running, waiting_user, paused.")),
                        )
                        .put("required", JSONArray(listOf("action"))),
                ),
        )

    fun execute(
        context: Context,
        conversationId: String?,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val mission = SuperAgentRepository.findActiveByConversation(context, conversationId)
            ?: return error("MISSION_NOT_FOUND", "当前会话没有绑定 Super Agent 任务；只有从 Super Agent 入口启动的会话才可使用。")
        val action = arguments.optString("action").trim().lowercase()
        val now = System.currentTimeMillis()
        val updated = when (action) {
            "get" -> mission
            "plan" -> {
                val plan = arguments.optString("plan").trim().ifEmpty { mission.planSummary }
                if (plan.isEmpty()) return error("PLAN_REQUIRED", "plan 不能为空：先写出任务拆分、负责人和验收方式。")
                SuperAgentRepository.update(
                    context, mission.id, now,
                    status = SuperAgentStatus.RUNNING,
                    planSummary = plan,
                    question = "",
                )
            }
            "progress" -> {
                val status = when (arguments.optString("status").trim().lowercase()) {
                    "waiting_user" -> SuperAgentStatus.WAITING_USER
                    "paused" -> SuperAgentStatus.PAUSED
                    "running", "" -> SuperAgentStatus.RUNNING
                    else -> null
                }
                SuperAgentRepository.update(
                    context, mission.id, now,
                    status = status,
                    planSummary = arguments.optString("plan").takeIf { it.isNotBlank() },
                    report = arguments.optString("report").takeIf { it.isNotBlank() },
                )
            }
            "request_user" -> {
                val question = arguments.optString("question").trim()
                if (question.isEmpty()) return error("QUESTION_REQUIRED", "request_user 需要明确写出需要用户决定的问题。")
                SuperAgentRepository.update(
                    context, mission.id, now,
                    status = SuperAgentStatus.WAITING_USER,
                    question = question,
                    report = arguments.optString("report").takeIf { it.isNotBlank() },
                )
            }
            "complete" -> {
                val report = arguments.optString("report").trim()
                if (report.isEmpty()) return error("REPORT_REQUIRED", "complete 需要给出经过验证的最终报告。")
                SuperAgentRepository.update(
                    context, mission.id, now,
                    status = SuperAgentStatus.COMPLETED,
                    report = report,
                    question = "",
                )
            }
            "fail" -> SuperAgentRepository.update(
                context, mission.id, now,
                status = SuperAgentStatus.FAILED,
                report = arguments.optString("report").ifBlank { mission.report },
                question = arguments.optString("question").takeIf { it.isNotBlank() },
            )
            else -> return error("UNKNOWN_ACTION", "未知的 super_agent 动作：$action")
        } ?: return error("MISSION_NOT_FOUND", "Super Agent 任务不存在或已被删除。")
        return AgentModelClient.ToolResult(missionJson(context, updated).toString())
    }

    private fun missionJson(context: Context, mission: SuperAgentMission): JSONObject {
        val board = mission.scopeKey?.let { TeamBoardRepository.snapshot(context, it)?.board }
        return JSONObject()
            .put("ok", true)
            .put("scope", "super_agent")
            .put("mission", JSONObject()
                .put("id", mission.id)
                .put("title", mission.title)
                .put("objective", mission.objective)
                .put("status", mission.status.wire)
                .put("plan", mission.planSummary)
                .put("report", mission.report)
                .put("question", mission.question)
                .put("workspace", mission.workspacePath.ifBlank {
                    SuperAgentRepository.workspaceDir(context, mission.id).absolutePath
                })
                .put("updated_at", mission.updatedAt))
            .put("team", JSONObject()
                .put("pending", board?.tasks?.count { it.status == TeamTaskStatus.PENDING } ?: 0)
                .put("in_progress", board?.tasks?.count { it.status == TeamTaskStatus.IN_PROGRESS } ?: 0)
                .put("completed", board?.tasks?.count { it.status == TeamTaskStatus.COMPLETED } ?: 0)
                .put("tasks", JSONArray().also { array ->
                    board?.views()?.take(40)?.forEach { view ->
                        array.put(JSONObject()
                            .put("id", view.task.id)
                            .put("subject", view.task.subject)
                            .put("status", view.task.status.wire)
                            .put("owner", view.task.owner ?: "")
                            .put("ready", view.ready)
                            .put("revision", view.task.revision))
                    }
                }))
    }

    private fun error(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("scope", "super_agent").put("code", code).put("message", message).toString(),
        )
}
