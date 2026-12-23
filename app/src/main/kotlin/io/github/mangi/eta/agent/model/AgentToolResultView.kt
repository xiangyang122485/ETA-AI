package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 工具结果的双视图（结构参考 Operit2 的 ConversationMarkupManager，按 Eta 的通道重写）：
 *
 * - 模型侧拿完整正文，与官方一致，不按字符预算截断；
 * - 界面侧另拿 result_data 与渲染声明，由工具卡片按声明渲染成可读列表。
 *
 * 声明由 [viewFor] 按工具名从结构里推导，避免每个工具各自拼一套渲染协议。
 */
internal object AgentToolResultView {
    /** 界面侧完整 result_data 的留存上限；再大就只留渲染声明，模型文本仍是权威。 */
    const val MAX_DISPLAY_DATA_CHARS = 24_000

    /** 命令/展示通道的识别前缀：工具卡片据此区分"这是渲染声明"与"这是一条命令"。 */
    const val ENVELOPE_KEY = "eta_tool_view"

    /**
     * 给一条已完成的结果做双视图包装：返回模型文本与展示通道。
     * 工具自己已经写了 command（终端命令、Subagent 快照）时不覆盖展示通道。
     */
    fun decorate(toolName: String, content: String, command: String?): Pair<String, String?> {
        if (!command.isNullOrBlank()) return content to command
        val view = viewFor(toolName, content) ?: return content to command
        return content to encode(view, content)
    }

    /**
     * 声明只覆盖结构稳定、用户看得懂的结果；其余工具保持原样。
     * 行是"主行 + 次行"而不是表格：窄屏下两行比多列更容易读。
     */
    fun viewFor(toolName: String, content: String): JSONObject? {
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return null
        if (!json.optBoolean("ok", true)) return null
        val items = json.optJSONArray("items") ?: return null
        val rows = when (toolName) {
            "app_usage_summary" -> rowsOf(items) { row ->
                primaryOf(row) to listOf(
                    duration(row.optLong("foreground_ms")),
                    displayTime(row.optString("last_used_at_local")),
                ).filter { it.isNotBlank() }.joinToString(" · ")
            }

            "recent_app_activity" -> rowsOf(items) { row ->
                primaryOf(row) to listOf(
                    row.optString("activity").substringAfterLast('.').take(48),
                    displayTime(row.optString("resumed_at_local")),
                ).filter { it.isNotBlank() }.joinToString(" · ")
            }

            else -> return null
        }
        if (rows.length() == 0) return null
        return JSONObject()
            .put("renderer", "list")
            .put("rows", rows)
    }

    /** 工具卡片侧的解析：不是声明信封就返回 null，保持原有命令块行为。 */
    fun decode(command: String?): ToolResultView? {
        val text = command?.trim().orEmpty()
        if (!text.startsWith("{\"$ENVELOPE_KEY\"")) return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val view = json.optJSONObject(ENVELOPE_KEY) ?: return null
        if (view.optString("renderer") != "list") return null
        val rawRows = view.optJSONArray("rows") ?: return null
        val rows = ArrayList<ToolResultRow>(rawRows.length())
        for (index in 0 until rawRows.length()) {
            val row = rawRows.optJSONObject(index) ?: continue
            val primary = row.optString("primary")
            if (primary.isBlank()) continue
            rows += ToolResultRow(primary, row.optString("secondary"))
        }
        if (rows.isEmpty()) return null
        return ToolResultView(
            rows = rows,
            resultData = json.optString("result_data").takeIf { it.isNotBlank() },
        )
    }

    private fun encode(view: JSONObject, content: String): String {
        val envelope = JSONObject().put(ENVELOPE_KEY, view)
        if (content.length <= MAX_DISPLAY_DATA_CHARS) envelope.put("result_data", content)
        return envelope.toString()
    }

    private fun rowsOf(items: JSONArray, build: (JSONObject) -> Pair<String, String>): JSONArray =
        JSONArray().also { rows ->
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val (primary, secondary) = build(item)
                if (primary.isBlank()) continue
                rows.put(
                    JSONObject()
                        .put("primary", primary)
                        .put("secondary", secondary),
                )
            }
        }

    private fun primaryOf(row: JSONObject): String =
        row.optString("app_name").ifBlank { row.optString("package_name") }

    /** 毫秒转成 h:mm:ss / m:ss 的紧凑写法，不依赖界面语言。 */
    private fun duration(millis: Long): String {
        if (millis <= 0L) return ""
        val totalSeconds = millis / 1_000
        val hours = totalSeconds / 3_600
        val minutes = (totalSeconds % 3_600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    /** 展示只留到分钟：偏移仍完整保存在 result_data 里。 */
    private fun displayTime(local: String): String {
        val trimmed = local.trim()
        if (trimmed.isEmpty()) return ""
        val withoutOffset = trimmed.substringBeforeLast(' ').trim()
        return if (withoutOffset.length >= 16) withoutOffset.take(16) else withoutOffset
    }
}

internal data class ToolResultRow(val primary: String, val secondary: String)

internal data class ToolResultView(
    val rows: List<ToolResultRow>,
    val resultData: String?,
)
