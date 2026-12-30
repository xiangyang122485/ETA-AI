package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.subagent.SubagentSessionStore
import org.json.JSONArray
import org.json.JSONObject

/** 当前团队工具调用者身份：主 Agent 固定为 lead，并行的 Subagent 在 scoped worker 上写入自己的名字。 */
internal object TeamExecutionContext {
    private val member = ThreadLocal<String>()

    fun currentMember(): String = member.get()?.takeIf { it.isNotBlank() } ?: "lead"

    fun <T> withMember(name: String, block: () -> T): T {
        val previous = member.get()
        member.set(name.ifBlank { "lead" })
        return try {
            block()
        } finally {
            if (previous == null) member.remove() else member.set(previous)
        }
    }
}

/**
 * 原生 Agent Team 的统一工具入口（单工具多 action，和 Eta 现有合并工具风格一致，省上下文）。
 *
 * 语义对齐 DeepSeek Harness Agent Teams 的共享任务板：create/update/claim/release/complete/
 * reopen/delete/list/get + send_message/inbox/members。所有状态落本地文件，不启常驻进程。
 */
internal object AgentTeamToolCatalog {
    const val NAME = "agent_team"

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
                    "Agent Team shared task board and teammate messages. In team mode the lead breaks work into tasks " +
                        "(with dependencies and non-overlapping write_scopes), launches named subagents in the same round " +
                        "so they run in parallel, and tracks their progress here. Teammates list/claim their task, do the work, " +
                        "then complete it with a concise result; use send_message/inbox for findings. Always list before " +
                        "claiming and pass expected_revision on updates to avoid overwriting another teammate.",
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
                                        .put(
                                            "enum",
                                            JSONArray(
                                                listOf(
                                                    "create", "update", "claim", "release", "complete",
                                                    "reopen", "delete", "list", "get", "send_message", "inbox", "members",
                                                ),
                                            ),
                                        )
                                        .put(
                                            "description",
                                            "create/update/claim/release/complete/reopen/delete mutate tasks; " +
                                                "list/get/inbox/members read; send_message sends a note to lead or a teammate.",
                                        ),
                                )
                                .put("task_id", JSONObject().put("type", "string").put("description", "Target task id such as task-1."))
                                .put("expected_revision", JSONObject().put("type", "integer").put("description", "Revision you read from list/get; required for safe updates/claims/completions."))
                                .put("subject", JSONObject().put("type", "string").put("description", "Short task title."))
                                .put("description", JSONObject().put("type", "string").put("description", "Detailed instructions, acceptance criteria and known clues."))
                                .put("dependencies", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Task ids that must complete before this task is ready."))
                                .put("write_scopes", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "File paths/directories this task may modify; keep disjoint between parallel workers."))
                                .put("owner", JSONObject().put("type", "string").put("description", "Optional owner: lead or a teammate name."))
                                .put("result", JSONObject().put("type", "string").put("description", "Completion report for complete."))
                                .put("to", JSONObject().put("type", "string").put("description", "Message recipient: lead, a teammate name, or all."))
                                .put("message", JSONObject().put("type", "string").put("description", "Message body or question."))
                                .put("limit", JSONObject().put("type", "integer").put("description", "Max inbox messages, default 20.")),
                        )
                        .put("required", JSONArray(listOf("action"))),
                ),
        )

    fun execute(
        context: Context,
        scopeKey: String,
        conversationId: String?,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val action = arguments.optString("action").trim().lowercase()
        if (action.isEmpty()) return error("ACTION_REQUIRED", "action 不能为空。")
        val member = TeamExecutionContext.currentMember()
        val now = System.currentTimeMillis()
        TeamBoardRepository.bindConversation(context, scopeKey, conversationId, now)
        return when (action) {
            "create", "update", "claim", "release", "complete", "reopen", "delete" -> {
                val result = TeamBoardRepository.apply(context, scopeKey, member, action, arguments, now)
                resultJson(result)
            }
            "list", "get" -> listJson(context, scopeKey, action, arguments)
            "send_message" -> {
                val result = TeamBoardRepository.sendMessage(
                    context = context,
                    scopeKey = scopeKey,
                    from = member,
                    to = arguments.optString("to"),
                    content = arguments.optString("message").ifBlank { arguments.optString("content") },
                    now = now,
                )
                resultJson(result)
            }
            "inbox" -> inboxJson(context, scopeKey, member, arguments.optInt("limit", 20))
            "members" -> membersJson(context, scopeKey, conversationId)
            else -> error("UNKNOWN_ACTION", "未知的 agent_team 动作：$action")
        }
    }

    private fun listJson(
        context: Context,
        scopeKey: String,
        action: String,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val snapshot = TeamBoardRepository.snapshot(context, scopeKey)
        val board = snapshot?.board ?: TeamTaskBoard()
        if (action == "get") {
            val taskId = arguments.optString("task_id").trim()
            val view = board.views().firstOrNull { it.task.id == taskId }
                ?: return error("TASK_NOT_FOUND", "任务 $taskId 不存在；先 list 查看当前任务板。")
            val json = JSONObject()
                .put("ok", true)
                .put("scope", "team")
                .put("task", viewJson(view))
                .put("counts", countsJson(board))
            return AgentModelClient.ToolResult(json.toString())
        }
        val views = board.views()
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "team")
            .put("tasks", JSONArray().also { array -> views.forEach { array.put(viewJson(it)) } })
            .put("counts", countsJson(board))
            .put("hint", if (views.isEmpty()) "任务板为空：由 lead 用 action=create 拆分任务并标注 dependencies/write_scopes。" else "认领前先看 ready / blocked_by；更新、认领、完成都带上 expected_revision。")
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun inboxJson(
        context: Context,
        scopeKey: String,
        member: String,
        limit: Int,
    ): AgentModelClient.ToolResult {
        val messages = TeamBoardRepository.inbox(context, scopeKey, member, limit)
        val json = JSONObject()
            .put("ok", true)
            .put("member", member)
            .put(
                "messages",
                JSONArray().also { array ->
                    messages.forEach { message ->
                        array.put(
                            JSONObject()
                                .put("id", message.id)
                                .put("from", message.from)
                                .put("to", message.to)
                                .put("message", message.content)
                                .put("timestamp", message.timestamp),
                        )
                    }
                },
            )
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun membersJson(
        context: Context,
        scopeKey: String,
        conversationId: String?,
    ): AgentModelClient.ToolResult {
        val ids = LinkedHashMap<String, JSONObject>()
        ids["lead"] = JSONObject().put("id", "lead").put("role", "lead").put("status", "active").put("source", "main")
        val active = runCatching {
            SubagentSessionStore.activeSummaries()
                .filter { it.sessionScopeKey == scopeKey }
        }.getOrDefault(emptyList())
        for (summary in active) {
            ids[summary.subagentId] = JSONObject()
                .put("id", summary.subagentId)
                .put("role", "teammate")
                .put("status", "running")
                .put("source", "active-subagent")
        }
        val snapshot = TeamBoardRepository.snapshot(context, scopeKey)
        snapshot?.invitedAgents?.forEach { invited ->
            if (invited.name !in ids) {
                ids[invited.name] = JSONObject()
                    .put("id", invited.name)
                    .put("role", "teammate")
                    .put("status", "invited")
                    .put("source", "invited-role")
                    .put("role_id", invited.roleId)
            }
        }
        snapshot?.board?.tasks?.forEach { task ->
            val owner = task.owner ?: return@forEach
            if (owner !in ids) {
                ids[owner] = JSONObject()
                    .put("id", owner)
                    .put("role", if (owner == "lead") "lead" else "teammate")
                    .put("status", if (task.status == TeamTaskStatus.IN_PROGRESS) "working" else "idle")
                    .put("source", "task-board")
            }
        }
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "team")
            .put("conversation_id", conversationId.orEmpty())
            .put("members", JSONArray().also { array -> ids.values.forEach(array::put) })
            .put("hint", "lead 通过 subagent 工具在同一轮并行派发 teammate；invited-role 条目是用户通过「邀请智能体」登记的角色，可直接按 name 作为 teammate 名称派发，名称需匹配 subagent 的 name 参数。")
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun resultJson(result: TeamActionResult): AgentModelClient.ToolResult {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("scope", "team")
        if (!result.ok && result.code.isNotBlank()) json.put("code", result.code)
        if (result.message.isNotBlank()) json.put("message", result.message)
        result.task?.let { task ->
            json.put(
                "task",
                JSONObject()
                    .put("id", task.id)
                    .put("subject", task.subject)
                    .put("status", task.status.wire)
                    .put("owner", task.owner ?: "")
                    .put("revision", task.revision)
                    .put("dependencies", JSONArray(task.dependencies))
                    .put("write_scopes", JSONArray(task.writeScopes)),
            )
        }
        if (result.warnings.isNotEmpty()) json.put("warnings", JSONArray(result.warnings))
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun viewJson(view: TeamTaskView): JSONObject = JSONObject()
        .put("id", view.task.id)
        .put("subject", view.task.subject)
        .put("description", view.task.description)
        .put("status", view.task.status.wire)
        .put("owner", view.task.owner ?: "")
        .put("dependencies", JSONArray(view.task.dependencies))
        .put("write_scopes", JSONArray(view.task.writeScopes))
        .put("revision", view.task.revision)
        .put("ready", view.ready)
        .put("blocked_by", JSONArray(view.blockedBy))
        .put("write_scope_warnings", JSONArray(view.writeScopeWarnings))
        .put("result", view.task.result)

    private fun countsJson(board: TeamTaskBoard): JSONObject = JSONObject()
        .put("pending", board.tasks.count { it.status == TeamTaskStatus.PENDING })
        .put("in_progress", board.tasks.count { it.status == TeamTaskStatus.IN_PROGRESS })
        .put("completed", board.tasks.count { it.status == TeamTaskStatus.COMPLETED })

    private fun error(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("scope", "team").put("code", code).put("message", message).toString(),
        )
}
