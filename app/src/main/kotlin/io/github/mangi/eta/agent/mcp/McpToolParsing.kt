package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.core.boundedAt
import io.github.mangi.eta.data.model.McpToolDefinition
import org.json.JSONArray
import org.json.JSONObject

/**
 * http 与 stdio 两条传输共用一份工具解析与翻页。
 *
 * 分开放就会出现「同一条说明在两条路里被掐成不同长度」，而模型看不出差别。
 */
internal object McpToolParsing {
    const val MAX_TITLE_CHARS = 160
    const val MAX_DESCRIPTION_CHARS = 2_000
    // 单个服务器的目录上限只防失控（Gitee 一个就有 136 个工具）；翻页数按同样量级放宽。
    const val MAX_DISCOVERED_TOOLS = 512
    const val MAX_LIST_PAGES = 16

    fun parse(source: JSONObject): McpToolDefinition {
        val annotations = source.optJSONObject("annotations")
        return McpToolDefinition(
            name = source.optText("name").trim(),
            title = source.optText("title").ifBlank {
                annotations?.optText("title").orEmpty()
            }.boundedAt(MAX_TITLE_CHARS),
            // 目录里没有续读游标：说明被掐尾后模型只剩前半句，却看不出后面还有内容。
            description = source.optText("description").boundedAt(MAX_DESCRIPTION_CHARS),
            inputSchemaJson = (source.optJSONObject("inputSchema") ?: JSONObject()).toString(),
            readOnlyHint = annotations.optionalBoolean("readOnlyHint"),
            destructiveHint = annotations.optionalBoolean("destructiveHint"),
            idempotentHint = annotations.optionalBoolean("idempotentHint"),
            openWorldHint = annotations.optionalBoolean("openWorldHint"),
        )
    }

    /**
     * 按 `nextCursor` 翻页收工具，最多 [MAX_LIST_PAGES] 页、[MAX_DISCOVERED_TOOLS] 条。
     *
     * [requestPage] 拿到游标（首页为 null）并返回该页的 result；解析与上限都在这里收口，
     * 传输层只负责把自己的分页字段（如 ttlMs、resultType）读掉。
     */
    fun collect(requestPage: (cursor: String?) -> JSONObject): List<McpToolDefinition> {
        val tools = mutableListOf<McpToolDefinition>()
        val seenNames = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_LIST_PAGES) {
            val result = requestPage(cursor)
            val page = result.optJSONArray("tools") ?: JSONArray()
            for (index in 0 until page.length()) {
                if (tools.size >= MAX_DISCOVERED_TOOLS) break
                val parsed = page.optJSONObject(index)?.let(::parse) ?: continue
                // 服务端把同一页重发或游标回绕时，重复工具名会让请求里的 function 重名，部分服务商直接 400。
                if (parsed.name.isNotBlank() && !seenNames.add(parsed.name)) continue
                tools += parsed
            }
            // Android 的 optString 会把 JSON null 读成字面 "null"，当游标用会连翻十几页空目录。
            cursor = if (result.isNull("nextCursor")) {
                null
            } else {
                result.optString("nextCursor").takeIf { it.isNotBlank() }
            }
            if (cursor == null || tools.size >= MAX_DISCOVERED_TOOLS) return tools
        }
        return tools
    }

    /** [JSONObject.optString] 对 JSON null 返回字面 "null"，工具名/标题/说明里出现就是脏数据。 */
    private fun JSONObject.optText(key: String): String = if (isNull(key)) "" else optString(key)

    private fun JSONObject?.optionalBoolean(key: String): Boolean? =
        this?.takeIf { it.has(key) && !it.isNull(key) }?.optBoolean(key)
}
