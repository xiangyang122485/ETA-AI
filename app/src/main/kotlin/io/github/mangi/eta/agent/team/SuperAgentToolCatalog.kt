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
                    "Super Agent mission state and multi-source work inbox for this conversation. Use action=plan after " +
                        "decomposing the objective into team tasks, action=progress to record progress or switch status, " +
                        "action=request_user when a real blocker needs the user, action=complete with a verified final report, " +
                        "and action=get to recover state after restart. Work items: add_work_item/import_work_items ingest " +
                        "GitHub issue/PR links (public REST, optional token), Feishu links, or manual items; list_work_items " +
                        "reads the inbox; plan_work_items turns queued items into agent_team tasks; update_work_item marks " +
                        "them completed/dismissed. Always drive work through agent_team and parallel subagents.",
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
                                                    "get", "plan", "progress", "request_user", "complete", "fail",
                                                    "add_work_item", "import_work_items", "list_work_items",
                                                    "plan_work_items", "update_work_item",
                                                ),
                                            ),
                                        )
                                        .put("description", "Mission lifecycle actions plus native work-item inbox actions."),
                                )
                                .put("plan", JSONObject().put("type", "string").put("description", "Concise plan: tasks, owners, dependencies and verification."))
                                .put("report", JSONObject().put("type", "string").put("description", "Progress summary or final verified report with evidence."))
                                .put("question", JSONObject().put("type", "string").put("description", "Only the decision or missing input the user must provide."))
                                .put("status", JSONObject().put("type", "string").put("description", "Optional explicit status for progress: running, waiting_user, paused; or work item status: queued, planned, completed, dismissed."))
                                .put("source", JSONObject().put("type", "string").put("description", "Work item source: github, feishu, manual. Inferred from url when omitted."))
                                .put("title", JSONObject().put("type", "string").put("description", "Work item title."))
                                .put("body", JSONObject().put("type", "string").put("description", "Work item details / acceptance notes."))
                                .put("url", JSONObject().put("type", "string").put("description", "GitHub issue/PR URL, Feishu link, or other source URL."))
                                .put("external_id", JSONObject().put("type", "string").put("description", "Optional stable id such as owner/repo#12 for dedupe."))
                                .put("urls", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Batch of URLs to import as work items."))
                                .put("items", JSONObject().put("type", "array").put("items", JSONObject().put("type", "object")).put("description", "Batch of work item objects {source,title,body,url}."))
                                .put("item_id", JSONObject().put("type", "string").put("description", "Work item id for update_work_item or plan_work_items."))
                                .put("task_id", JSONObject().put("type", "string").put("description", "Optional linked agent_team task id."))
                                .put("fetch", JSONObject().put("type", "boolean").put("description", "For GitHub URLs, fetch issue title/body via public REST (default true).")),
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
            "add_work_item" -> return addWorkItemTool(context, mission, arguments, now)
            "import_work_items" -> return importWorkItemsTool(context, mission, arguments, now)
            "list_work_items" -> return listWorkItemsTool(context, mission, arguments)
            "plan_work_items" -> return planWorkItemsTool(context, mission, arguments, now)
            "update_work_item" -> return updateWorkItemTool(context, mission, arguments, now)
            else -> return error("UNKNOWN_ACTION", "未知的 super_agent 动作：$action")
        } ?: return error("MISSION_NOT_FOUND", "Super Agent 任务不存在或已被删除。")
        return AgentModelClient.ToolResult(missionJson(context, updated).toString())
    }

    private fun addWorkItemTool(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
        now: Long,
    ): AgentModelClient.ToolResult {
        val result = addWorkItem(context, mission, arguments, now, defaultFetch = true)
        val json = result.json
        result.warning?.takeIf { it.isNotBlank() }?.let { json.put("warning", it) }
        return AgentModelClient.ToolResult(json.toString())
    }

    private data class AddResult(val json: JSONObject, val warning: String? = null)

    private fun addWorkItem(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
        now: Long,
        defaultFetch: Boolean,
    ): AddResult {
        val url = arguments.optString("url").trim()
        val title = arguments.optString("title").trim()
        val body = arguments.optString("body").trim()
        val sourceArg = arguments.optString("source").trim().lowercase()
        val sourceHint = WorkItemSource.entries.firstOrNull { it.wire == sourceArg }
        val fetch = arguments.optBoolean("fetch", defaultFetch)
        val draft = if (url.isNotEmpty()) {
            WorkItemImporter.draftFromUrl(
                rawUrl = url,
                sourceHint = sourceHint,
                titleHint = title,
                bodyHint = body,
                fetchGitHub = fetch,
            )
        } else {
            WorkItemDraft(
                source = sourceHint ?: WorkItemSource.MANUAL,
                externalId = arguments.optString("external_id").trim(),
                title = title.ifEmpty { "未命名工作项" },
                body = body,
                url = "",
            )
        }
        val externalId = arguments.optString("external_id").trim().ifEmpty { draft.externalId }
        val saved = SuperAgentWorkItemRepository.upsert(
            context = context,
            missionId = mission.id,
            source = draft.source,
            externalId = externalId,
            title = draft.title,
            body = draft.body,
            url = draft.url,
            now = now,
        ) ?: return AddResult(
            json = JSONObject()
                .put("ok", false)
                .put("scope", "super_agent")
                .put("code", "WORK_ITEM_LIMIT")
                .put("message", "工作项收件箱已满（最多 120 条）；先完成或忽略旧条目再导入。"),
        )
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "super_agent")
            .put("created", saved.second)
            .put("item", workItemJson(saved.first))
        return AddResult(json, draft.warning)
    }

    private fun importWorkItemsTool(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
        now: Long,
    ): AgentModelClient.ToolResult {
        val urls = arguments.optJSONArray("urls")
        val items = arguments.optJSONArray("items")
        val savedItems = JSONArray()
        val warnings = JSONArray()
        val failed = JSONArray()
        var processed = 0
        val maxPerCall = 12
        if (urls != null) {
            for (index in 0 until urls.length()) {
                if (processed >= maxPerCall) break
                val url = urls.optString(index).trim()
                if (url.isEmpty()) continue
                processed += 1
                val result = addWorkItem(context, mission, JSONObject().put("url", url).put("fetch", true), now, defaultFetch = true)
                if (result.json.optBoolean("ok")) savedItems.put(result.json.optJSONObject("item")) else failed.put(result.json)
                result.warning?.let { warnings.put(it) }
            }
        }
        if (items != null) {
            for (index in 0 until items.length()) {
                if (processed >= maxPerCall) break
                val item = items.optJSONObject(index) ?: continue
                processed += 1
                val payload = JSONObject(item.toString())
                if (!payload.has("fetch")) payload.put("fetch", false)
                val result = addWorkItem(context, mission, payload, now, defaultFetch = false)
                if (result.json.optBoolean("ok")) savedItems.put(result.json.optJSONObject("item")) else failed.put(result.json)
                result.warning?.let { warnings.put(it) }
            }
        }
        val json = JSONObject()
            .put("ok", true)
            .put("scope", "super_agent")
            .put("processed", processed)
            .put("items", savedItems)
            .put("failed", failed)
            .put("truncated", ((urls?.length() ?: 0) + (items?.length() ?: 0)) > maxPerCall)
        if (warnings.length() > 0) json.put("warnings", warnings)
        return AgentModelClient.ToolResult(json.toString())
    }

    private fun listWorkItemsTool(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
    ): AgentModelClient.ToolResult {
        val statusArg = arguments.optString("status").trim().lowercase()
        val statusFilter = if (statusArg.isEmpty()) null else WorkItemStatus.fromWire(statusArg)
        val items = SuperAgentWorkItemRepository.list(context, mission.id)
            .filter { statusFilter == null || it.status == statusFilter }
        return AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", true)
                .put("scope", "super_agent")
                .put("mission_id", mission.id)
                .put("items", JSONArray().also { array -> items.forEach { array.put(workItemJson(it)) } })
                .put("counts", workItemCounts(context, mission.id))
                .toString(),
        )
    }

    private fun planWorkItemsTool(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
        now: Long,
    ): AgentModelClient.ToolResult {
        val scopeKey = mission.scopeKey?.takeIf { it.isNotBlank() }
            ?: return error("MISSION_NOT_SCOPED", "Super Agent 任务尚未绑定工作会话，无法创建团队任务。")
        val itemId = arguments.optString("item_id").trim()
        val candidates = SuperAgentWorkItemRepository.list(context, mission.id)
            .filter { it.status == WorkItemStatus.QUEUED && (itemId.isEmpty() || it.id == itemId) }
        if (candidates.isEmpty()) {
            return AgentModelClient.ToolResult(
                JSONObject()
                    .put("ok", true)
                    .put("scope", "super_agent")
                    .put("planned", 0)
                    .put("message", "没有待规划的工作项；先用 add_work_item / import_work_items 导入。")
                    .toString(),
            )
        }
        val planned = JSONArray()
        val failed = JSONArray()
        for (item in candidates.take(12)) {
            val description = buildString {
                appendLine("来源：${item.source.wire} ${item.externalId}")
                if (item.url.isNotBlank()) appendLine("链接：${item.url}")
                appendLine("工作项：${item.id}")
                if (item.body.isNotBlank()) append(item.body)
            }.trim()
            val createArgs = JSONObject()
                .put("action", "create")
                .put("subject", item.title.take(TeamTaskBoard.MAX_SUBJECT_CHARS))
                .put("description", description)
            val result = TeamBoardRepository.apply(context, scopeKey, "lead", "create", createArgs, now)
            val task = result.task
            if (result.ok && task != null) {
                val updated = SuperAgentWorkItemRepository.update(
                    context, mission.id, item.id,
                    status = WorkItemStatus.PLANNED,
                    taskId = task.id,
                    now = now,
                )
                planned.put(
                    JSONObject()
                        .put("item_id", item.id)
                        .put("task_id", task.id)
                        .put("subject", task.subject)
                        .also { if (updated != null) it.put("item", workItemJson(updated)) },
                )
            } else {
                failed.put(
                    JSONObject()
                        .put("item_id", item.id)
                        .put("code", result.code)
                        .put("message", result.message),
                )
            }
        }
        return AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", true)
                .put("scope", "super_agent")
                .put("planned", planned.length())
                .put("tasks", planned)
                .put("failed", failed)
                .put("remaining_queued", SuperAgentWorkItemRepository.list(context, mission.id)
                    .count { it.status == WorkItemStatus.QUEUED })
                .toString(),
        )
    }

    private fun updateWorkItemTool(
        context: Context,
        mission: SuperAgentMission,
        arguments: JSONObject,
        now: Long,
    ): AgentModelClient.ToolResult {
        val itemId = arguments.optString("item_id").trim()
        if (itemId.isEmpty()) return error("ITEM_ID_REQUIRED", "update_work_item 需要 item_id。")
        val statusArg = arguments.optString("status").trim().lowercase()
        val status = if (statusArg.isEmpty()) null else WorkItemStatus.fromWire(statusArg)
        val updated = SuperAgentWorkItemRepository.update(
            context = context,
            missionId = mission.id,
            itemId = itemId,
            status = status,
            taskId = arguments.optString("task_id").takeIf { it.isNotBlank() },
            title = arguments.optString("title").takeIf { it.isNotBlank() },
            body = arguments.optString("body").takeIf { it.isNotBlank() },
            now = now,
        ) ?: return error("WORK_ITEM_NOT_FOUND", "工作项 $itemId 不存在；先用 list_work_items 查看。")
        return AgentModelClient.ToolResult(
            JSONObject()
                .put("ok", true)
                .put("scope", "super_agent")
                .put("item", workItemJson(updated))
                .toString(),
        )
    }

    private fun workItemJson(item: SuperAgentWorkItem): JSONObject = JSONObject()
        .put("id", item.id)
        .put("source", item.source.wire)
        .put("external_id", item.externalId)
        .put("title", item.title)
        .put("body", item.body)
        .put("url", item.url)
        .put("status", item.status.wire)
        .put("task_id", item.taskId.orEmpty())
        .put("updated_at", item.updatedAt)

    private fun workItemCounts(context: Context, missionId: String): JSONObject {
        val items = SuperAgentWorkItemRepository.list(context, missionId)
        return JSONObject()
            .put("total", items.size)
            .put("queued", items.count { it.status == WorkItemStatus.QUEUED })
            .put("planned", items.count { it.status == WorkItemStatus.PLANNED })
            .put("completed", items.count { it.status == WorkItemStatus.COMPLETED })
            .put("dismissed", items.count { it.status == WorkItemStatus.DISMISSED })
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
                .put("pending_approval", mission.status == SuperAgentStatus.WAITING_USER && mission.question.isNotBlank())
                .put("updated_at", mission.updatedAt))
            .put("work_items", JSONArray().also { array ->
                SuperAgentWorkItemRepository.list(context, mission.id).take(60).forEach { array.put(workItemJson(it)) }
            })
            .put("work_item_counts", workItemCounts(context, mission.id))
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
