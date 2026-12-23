package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 工具自省：把"这台设备当前真正注册了哪些工具"交给模型。
 *
 * 结构参照 Operit2 的 `read_tool_sources`（StandardCatalogTools.rs:13）：读的是注册管线里的
 * 真实目录，而不是按名字猜分类。Eta 没有 JS 工具包，因此条目来自内置目录、已安装技能与
 * 已配置的 MCP 服务器；目的是让模型写技能或宏时复用现成工具，而不是另造一套。
 */
internal object AgentToolSourceToolCatalog {
    const val TOOL_NAME = "read_tool_sources"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "List the tools this app actually registers right now: built-in tools, installed skills, " +
                    "and configured MCP servers. Call it before writing a new skill or macro so the result reuses existing " +
                    "tools instead of re-implementing them. Entries carry name and description; pass tool=\"<name>\" to get " +
                    "that one tool's full description and parameter schema. Skills list ids and capabilities; read a body " +
                    "with skills_read instead of copying it from here.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "kind",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("all").put("builtin").put("skills").put("mcp"))
                                    .put("description", "Optional section filter, default all."),
                            )
                            .put(
                                "tool",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 120)
                                    .put("description", "Exact built-in, MCP or skill name; returns that entry's full schema."),
                            )
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 120)
                                    .put("description", "Optional case-insensitive substring filter on names and descriptions."),
                            ),
                    ),
            ),
        )
    }
}
