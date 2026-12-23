package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/** 声明技能建议的只读查询与经用户授权的忽略工具。 */
internal object AgentEvolutionToolCatalog {
    const val STATUS_TOOL_NAME = "evolution_status"
    const val DELETE_TOOL_NAME = "evolution_delete"

    val names = setOf(STATUS_TOOL_NAME, DELETE_TOOL_NAME)

    fun appendTo(tools: JSONArray) {
        tools
            .put(
                AgentToolSchema.function(
                    name = STATUS_TOOL_NAME,
                    description = "Read the skill suggestions produced from earlier completed runs: name, summary, when to use, " +
                        "reusable steps, evidence references, independent-review reason, confidence, and status. " +
                        "Suggestions are never injected into conversations. Only after the user adopts one does a new conversation " +
                        "confirm the plan and create or update the skill. " +
                        "Paging: when has_more=true, call again with offset=next_offset.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "target",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("all").put("pending").put("adopted").put("dismissed"))
                                        .put("description", "Suggestion set to read; default all."),
                                )
                                .put(
                                    "limit",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 1)
                                        .put("maximum", 200)
                                        .put("description", "Maximum records per page, 1-200, default 50."),
                                )
                                .put(
                                    "offset",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 0)
                                        .put("maximum", 10000)
                                        .put("description", "Number of records to skip, default 0."),
                                ),
                        ),
                ),
            )
            .put(
                AgentToolSchema.function(
                    name = DELETE_TOOL_NAME,
                    description = "Mark one skill suggestion as dismissed after the user has approved this request. " +
                        "Dismissed suggestions are not recommended again for 30 days; the append-only record is retained as evidence. " +
                        "This tool does not create, update, or delete any skill. Use evolution_status first to obtain the exact id. " +
                        "Only call this after the user has asked to dismiss that suggestion.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "target",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("suggestion"))
                                        .put("description", "Record type to dismiss."),
                                )
                                .put(
                                    "id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 200)
                                        .put("description", "Exact suggestion id returned by evolution_status."),
                                ),
                        )
                        .put("required", JSONArray().put("target").put("id")),
                ),
            )
    }
}
