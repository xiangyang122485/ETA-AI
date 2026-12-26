package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/** 连接器能力缺口工具：按能力搜索目录，并把匹配的未连接连接器落成聊天里的连接卡片。 */
internal object AgentConnectorToolCatalog {
    const val TOOL_NAME = "connector_recommend"

    val names = setOf(TOOL_NAME)

    fun schema(): JSONObject = AgentToolSchema.function(
        name = TOOL_NAME,
        description = "Search Eta's connector catalog for an unconnected service that fills a capability gap in the current task, " +
            "and surface a one-tap connect banner in the chat. Call action=search with a short capability description " +
            "(cloud docs, issue tracker, design files, maps, email, payments, database, etc.); when a result is clearly needed " +
            "and not already available, call action=suggest with connector_id and a brief reason. Suggesting never connects " +
            "anything or grants access; never claim the connector is connected, never stop the task while waiting for the user, " +
            "and do not call this when the exposed tools already cover the task or in fictional scenes.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "action",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray().put("search").put("suggest"))
                            .put("description", "search finds catalog entries; suggest shows the connect banner."),
                    )
                    .put(
                        "query",
                        JSONObject()
                            .put("type", "string")
                            .put("maxLength", 300)
                            .put("description", "Short capability description for search, e.g. cloud documents or issue tracker."),
                    )
                    .put(
                        "connector_id",
                        JSONObject()
                            .put("type", "string")
                            .put("maxLength", 120)
                            .put("description", "Exact connector id returned by search, for suggest."),
                    )
                    .put(
                        "reason",
                        JSONObject()
                            .put("type", "string")
                            .put("maxLength", 120)
                            .put("description", "One short sentence explaining what connecting it enables."),
                    )
                    .put(
                        "limit",
                        JSONObject()
                            .put("type", "integer")
                            .put("minimum", 1)
                            .put("maximum", 8)
                            .put("default", 5)
                            .put("description", "Maximum results for search, 1-8, default 5."),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )
}