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
        description = "Connector catalog tool (one tool, two actions). Whenever the user asks to connect, enable or add a " +
            "service or MCP connector by name (GitHub, Gmail, Notion, Slack, maps, email, payments, databases, etc.), call " +
            "this first instead of asking for a server URL or endpoint: action=search with the service name, or action=suggest " +
            "directly with a short query or connector_id to show the one-tap connect card. Also use it when a task needs a " +
            "capability current tools lack. Suggesting never connects anything: never claim connected, never wait for the user, " +
            "and skip when existing tools suffice or in fictional scenes.",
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
