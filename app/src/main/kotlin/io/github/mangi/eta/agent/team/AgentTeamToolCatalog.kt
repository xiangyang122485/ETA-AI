package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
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
                                                    "roles", "wait_agent", "interrupt_agent",
                                                ),
                                            ),
                                        )
                                        .put(
                                            "description",
                                            "create/update/claim/release/complete/reopen/delete mutate tasks; " +
                                                "list/get/inbox/members/roles read; roles searches the bundled expert role library by query/group; send_message sends a note to lead or a teammate; " +
                                                "wait_agent waits for a named teammate (or all when lead omits name) to finish, bounded by timeout_ms; " +
                                                "interrupt_agent cancels a running teammate and releases its in-progress tasks back to pending.",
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
                                .put("limit", JSONObject().put("type", "integer").put("description", "Max inbox messages, default 20."))
                                .put("name", JSONObject().put("type", "string").put("description", "Teammate name / subagent id for wait_agent or interrupt_agent; omit name in wait_agent as lead to wait for all active teammates."))
                                .put("timeout_ms", JSONObject().put("type", "integer").put("description", "wait_agent timeout in milliseconds, default 20000, max 60000."))
                                .put("query", JSONObject().put("type", "string").put("description", "For roles: keyword matched against expert role id / Chinese name / department / description, e.g. 代码审查, SEO, 财务."))
                                .put("group", JSONObject().put("type", "string").put("description", "For roles: optional department filter."))
                                .put("reason", JSONObject().put("type", "string").put("description", "Optional reason when deleting a task (kept in tombstone).")),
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
            "roles" -> rolesJson(arguments)
            "wait_agent" -> waitAgentJson(context, scopeKey, member, arguments)
            "interrupt_agent" -> interruptAgentJson(context, scopeKey, arguments, now)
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
                    .put("name", invited.name)
                    .put("display_name", invited.displayName.ifBlank { invited.name })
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
            .put("available_experts", expertRoles().size)
            .put("hint", "派发成员：subagent(name=\"<成员 name>\", subagent_type=\"<角色 id>\", prompt=..., description=...)。" +
                "invited-role 的 name 就是合法 subagent 名称，role_id 是角色档案 id（subagent_type 用它）；" +
                "还没有邀请时，可先用 agent_team(action=\"roles\", query=\"部门或专长\") 从内置专家库检索，再把返回的 name 作为 subagent_type 派发并指定一个 kebab-case name。")
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun expertRoles() = runCatching {
        SubagentProfileCatalog.listAll().filter { it.group != null }
    }.getOrDefault(emptyList())

    private fun rolesJson(arguments: JSONObject): AgentModelClient.ToolResult {
        val all = expertRoles()
        val query = arguments.optString("query").trim().lowercase()
        val group = arguments.optString("group").trim()
        val limit = arguments.optInt("limit", 12).coerceIn(1, 30)
        val matched = all.filter { role ->
            (group.isEmpty() || role.group == group) &&
                (query.isEmpty() || role.matchesQuery(query))
        }
        val items = JSONArray()
        matched.take(limit).forEach { role ->
            items.put(
                JSONObject()
                    .put("name", role.name)
                    .put("display_name", role.displayName)
                    .put("group", role.group.orEmpty())
                    .put("description", role.summary.take(240))
                    .put("when_to_use", role.whenToUse.take(240)),
            )
        }
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "team")
            .put("total_roles", all.size)
            .put("matched", matched.size)
            .put("roles", items)
            .put("hint", if (all.isEmpty()) "内置专家角色库尚未补种完成，稍后重试或直接用通用 subagent 类型。" else
                "把 role.name 作为 subagent(subagent_type=role.name, name=\"<kebab-case 成员名>\", prompt=..., description=...) 并行派发；需要固定团队成员时可在团队页邀请该专家。")
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun targetAgentName(arguments: JSONObject): String =
        arguments.optString("name").ifBlank { arguments.optString("agent") }.trim().take(64)

    private fun activeSubagentIds(scopeKey: String, target: String = ""): List<String> = runCatching {
        SubagentSessionStore.activeSummaries()
            .filter { it.sessionScopeKey == scopeKey && (target.isEmpty() || it.subagentId == target) }
            .map { it.subagentId }
    }.getOrDefault(emptyList())

    private fun waitAgentJson(
        context: Context,
        scopeKey: String,
        member: String,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val target = targetAgentName(arguments)
        if (target == "lead") return error("TARGET_IS_LEAD", "wait_agent 用于等待 teammate；lead 不需要等待自己。")
        if (target.isEmpty() && member != "lead") {
            return error("NAME_REQUIRED", "teammate 使用 wait_agent 需要填写 name。")
        }
        if (target.isNotEmpty()) {
            val snapshot = TeamBoardRepository.snapshot(context, scopeKey)
            val known = activeSubagentIds(scopeKey, target).isNotEmpty() ||
                snapshot?.invitedAgents?.any { it.name == target } == true ||
                snapshot?.board?.tasks?.any { it.owner == target } == true
            if (!known) {
                return error("AGENT_NOT_FOUND", "当前团队没有名为 $target 的成员；先用 members 查看成员名册。")
            }
        }
        val timeoutMs = arguments.optLong("timeout_ms", 20_000L).coerceIn(100L, 60_000L)
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + timeoutMs
        var timedOut = false
        while (true) {
            if (activeSubagentIds(scopeKey, target).isEmpty()) break
            val nowMs = System.currentTimeMillis()
            if (nowMs >= deadline) {
                timedOut = true
                break
            }
            try {
                Thread.sleep(minOf(120L, deadline - nowMs).coerceAtLeast(1L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val stillActive = activeSubagentIds(scopeKey, target)
        val board = TeamBoardRepository.snapshot(context, scopeKey)?.board
        val inProgressTasks = board?.tasks.orEmpty()
            .filter { it.status == TeamTaskStatus.IN_PROGRESS && (target.isEmpty() || it.owner == target) }
            .map { it.id }
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "team")
            .put("agent", target.ifEmpty { "all" })
            .put("timed_out", timedOut)
            .put("waited_ms", System.currentTimeMillis() - startedAt)
            .put("active", JSONArray(stillActive))
            .put("in_progress_tasks", JSONArray(inProgressTasks))
            .put(
                "message",
                if (timedOut) {
                    "等待超时：${stillActive.joinToString()} 仍在运行，可继续工作或稍后再 wait_agent。"
                } else {
                    "目标已空闲，可以读取其任务结果或 inbox 消息。"
                },
            )
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun interruptAgentJson(
        context: Context,
        scopeKey: String,
        arguments: JSONObject,
        now: Long,
    ): AgentModelClient.ToolResult {
        val target = targetAgentName(arguments)
        if (target.isEmpty()) return error("NAME_REQUIRED", "interrupt_agent 需要填写要中断的 teammate 名称。")
        if (target == "lead") return error("TARGET_IS_LEAD", "不能中断 lead。")
        val interrupted = runCatching { SubagentSessionStore.interruptActive(scopeKey, target) }.getOrDefault(false)
        if (!interrupted) {
            return AgentModelClient.ToolResult(
                JSONObject()
                    .put("ok", false)
                    .put("scope", "team")
                    .put("code", "AGENT_NOT_RUNNING")
                    .put("message", "当前没有名为 $target 的运行中 teammate；可用 members 查看状态。")
                    .put("active", JSONArray(activeSubagentIds(scopeKey)))
                    .toString(),
            )
        }
        val released = TeamBoardRepository.releaseOwnedBy(context, scopeKey, target, now)
        return AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", true)
                .put("scope", "team")
                .put("agent", target)
                .put("interrupted", true)
                .put("released_tasks", JSONArray(released.map { it.id }))
                .put(
                    "message",
                    "已中断 $target" + if (released.isNotEmpty()) {
                        "；已把它名下的进行中任务 ${released.joinToString { it.id }} 释放回待认领。"
                    } else {
                        "。"
                    },
                )
                .toString(),
        )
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
        .put("tombstones", board.tombstones.size)

    private fun error(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("scope", "team").put("code", code).put("message", message).toString(),
        )
}
