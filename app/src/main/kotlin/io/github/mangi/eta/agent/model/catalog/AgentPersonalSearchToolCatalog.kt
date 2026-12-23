package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

internal object AgentPersonalSearchToolCatalog {
    fun appendTo(tools: JSONArray) {
        PersonalSearchTools.searches
            .filterNot { it.name in AgentConsolidatedTools.legacyToolNames }
            .forEach { spec ->
            tools.put(
                function(
                    spec.name,
                    spec.description + " Results come from a historical index and may lag; a returned ref reads the full detail.",
                    searchProperties(),
                )
            )
        }
        tools.put(
            function(
                "read_personal_item",
                "Read indexed details with a ref returned by a personal-data search; the ref cannot modify the original record.",
                JSONObject().put("ref", string("ref from a search result", 160)),
                "ref",
            )
        )
        val summary =
            searchProperties().also {
                it.remove("limit")
                it.remove("offset")
                it.remove("sort")
            }
        tools.put(
            function(
                "summarize_bills",
                "Aggregate matching bill records exactly, separating income, expense, transfer and unknown kinds; at most 1000 records are fully aggregated, and a range that is too wide fails instead of returning a partial total.",
                summary,
            )
        )
    }

    fun searchProperties(): JSONObject =
        JSONObject()
            .put("query", string("Optional keywords", 200))
            .put("start_time", string("Inclusive start time, written as local time like \"${DeviceLocalTime.EXAMPLE}\"; ISO 8601 with an offset is also accepted", 64))
            .put("end_time", string("Exclusive end time, same format as start_time: local time like \"${DeviceLocalTime.EXAMPLE}\", or ISO 8601 with an offset", 64))
            .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 30))
            .put(
                "offset",
                JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 10000),
            )
            .put(
                "sort",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("newest", "oldest"))),
            )

    fun function(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name,
            description,
            JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false),
        )

    private fun string(description: String, max: Int) =
        JSONObject().put("type", "string").put("description", description).put("maxLength", max)
}
