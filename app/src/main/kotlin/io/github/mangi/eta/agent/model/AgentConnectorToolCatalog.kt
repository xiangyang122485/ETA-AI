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
        description = "One connector tool with two actions: search finds unconnected connectors for a capability the current tools lack; " +
            "suggest shows a one-tap connect card using a connector_id from search (or a short query). Only call when a needed " +
            "capability is missing. Suggesting never connects anything: never claim connected, never wait for the user, and skip " +
            "when existing tools suffice or in fictional scenes.",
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
                            .put("description", "search or suggest."),
                    )
                    .put(
                        "query",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "Short capability keywords; used by search, optional auto-match for suggest."),
                    )
                    .put(
                        "connector_id",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "Connector id from search; optional if suggest uses query."),
                    )
                    .put(
                        "reason",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "One short sentence on what connecting enables, shown on the card."),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )
}
