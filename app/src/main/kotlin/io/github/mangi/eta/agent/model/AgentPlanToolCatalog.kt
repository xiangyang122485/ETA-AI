package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/** 计划账工具：只记录步骤进度，不在这里执行任何东西。 */
internal object AgentPlanToolCatalog {
    const val TOOL_NAME = "task_plan"

    val names = setOf(TOOL_NAME)

    fun schema(): JSONObject = AgentToolSchema.function(
        name = TOOL_NAME,
        description = "Track up to 12 steps of a multi-step task so progress survives interruptions; " +
            "bookkeeping only, never a substitute for doing the work. Read it first after a resumed run. " +
            "update replaces the plan, read fetches it, clear removes it.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "action",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("update").put("read").put("clear"))
                            .put("description", "Operation to perform."),
                    )
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "array")
                            .put("maxItems", 12)
                            .put("description", "Full checklist for update, 1-12 steps.")
                            .put(
                                "items",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put(
                                                "title",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 80)
                                                    .put("description", "Step text."),
                                            )
                                            .put(
                                                "status",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put(
                                                        "enum",
                                                        JSONArray().put("pending").put("doing").put("done").put("blocked"),
                                                    )
                                                    .put("description", "pending, doing, done or blocked."),
                                            ),
                                    )
                                    .put("required", JSONArray().put("title").put("status")),
                            ),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )
}
