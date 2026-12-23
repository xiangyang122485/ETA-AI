package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.mcp.BuiltinHomeMcp
import org.json.JSONArray
import org.json.JSONObject

/**
 * 设备空间的原生工具目录。
 *
 * 不放进 MCP 懒加载：mcp_tools / mcp_call 只服务外部 MCP 服务器。设备工具直接进
 * 常驻目录，模型一轮就能调用，不额外多一次目录查询往返；目录字节稳定，也吃得到前缀缓存。
 */
internal object AgentHomeToolCatalog {

    val names: Set<String> = BuiltinHomeMcp.TOOLS.map { it.name }.toSet()

    fun appendTo(tools: JSONArray) {
        BuiltinHomeMcp.TOOLS.forEach { tool ->
            val parameters = JSONObject(tool.inputSchemaJson)
            if (tool.name == "home_list_devices") {
                parameters.optJSONObject("properties")
                    ?.optJSONObject("platform")
                    ?.put("enum", JSONArray().put("tuya").put("home_assistant"))
            }
            tools.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", parameters),
                    ),
            )
        }
    }
}
