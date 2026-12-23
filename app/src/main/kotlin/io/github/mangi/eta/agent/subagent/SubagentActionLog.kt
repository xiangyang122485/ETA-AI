package io.github.mangi.eta.agent.subagent

import org.json.JSONArray
import org.json.JSONObject

/**
 * GUI 子代理交回主 Agent 的动作日志与终态屏幕。
 *
 * 主 Agent 看不到子代理的中间过程，但需要在接回控制权时知道三件事：
 * 它实际做了哪些动作、每一步成没成、屏幕最后停在哪个界面的哪个控件上。
 * 这里只保留最近若干条，字段都是从工具结果里读出来的既成事实，不做推断。
 */
internal class SubagentActionLog(private val limit: Int = MAX_ACTIONS) {
    data class Action(val tool: String, val ok: Boolean, val detail: String)

    private val actions = ArrayDeque<Action>()
    private var observationId: String? = null
    private var packageName: String = ""
    private var component: String = ""
    private var focusedNode: JSONObject? = null

    fun record(tool: String, content: String?) {
        val json = runCatching { JSONObject(content.orEmpty()) }.getOrNull()
        val ok = json?.optBoolean("ok", true) ?: true
        val detail = json?.let(::detailOf).orEmpty().take(MAX_DETAIL_CHARS)
        actions.addLast(Action(tool, ok, detail))
        while (actions.size > limit) actions.removeFirst()
        json?.let(::captureTerminal)
    }

    fun putInto(target: JSONObject) {
        val log = JSONArray()
        actions.forEach { action ->
            log.put(
                JSONObject()
                    .put("tool", action.tool)
                    .put("ok", action.ok)
                    .apply { if (action.detail.isNotBlank()) put("detail", action.detail) },
            )
        }
        val terminal = JSONObject()
            .put("observation_id", observationId ?: JSONObject.NULL)
        if (packageName.isNotBlank()) terminal.put("package", packageName)
        activityOf(component).takeIf { it.isNotBlank() }?.let { terminal.put("activity", it) }
        focusedNode?.let { terminal.put("focused_node", it) }
        target.put("action_log", log)
        target.put("terminal", terminal)
    }

    private fun captureTerminal(json: JSONObject) {
        val id = json.optString("observation_id")
            .takeIf { it.isNotBlank() && it != "null" }
        val focus = json.optJSONObject("focus")
        val observedPackage = json.optString("package")
            .ifBlank { focus?.optString("package").orEmpty() }
        id?.let { observationId = it }
        observedPackage.takeIf { it.isNotBlank() }?.let { packageName = it }
        focus?.optString("component")?.takeIf { it.isNotBlank() }?.let { component = it }
        json.optJSONArray("ui_nodes")?.let { nodes ->
            for (index in 0 until nodes.length()) {
                val node = nodes.optJSONObject(index) ?: continue
                if (node.optBoolean("focused")) {
                    focusedNode = focusedNodeOf(node)
                    break
                }
            }
        }
    }

    /** 光标所在控件：密码框只交位置与类名，绝不把已输入的内容写进日志。 */
    private fun focusedNodeOf(node: JSONObject): JSONObject = JSONObject()
        .apply {
            if (node.has("index")) put("index", node.optInt("index"))
            if (!node.optBoolean("password")) {
                val text = node.optString("text")
                if (text.isNotBlank()) put("text", text)
                val desc = node.optString("desc")
                if (desc.isNotBlank()) put("desc", desc)
            } else {
                put("password", true)
            }
            val viewId = node.optString("view_id")
            if (viewId.isNotBlank()) put("view_id", viewId)
            val className = node.optString("class")
            if (className.isNotBlank()) put("class", className)
        }

    private fun activityOf(component: String): String {
        if (component.isBlank()) return ""
        if ('/' !in component) return component
        val pkg = component.substringBefore('/')
        val activity = component.substringAfter('/')
        return if (activity.startsWith('.')) pkg + activity else activity
    }

    private fun detailOf(json: JSONObject): String {
        if (!json.optBoolean("ok", true)) {
            val code = json.optString("code")
            val message = json.optString("message").replace(WHITESPACE, " ")
            return listOf(code, message).filter { it.isNotBlank() }.joinToString(": ")
        }
        json.optString("change_verdict").takeIf { it.isNotBlank() }?.let { return it }
        json.optString("stopped_because").takeIf { it.isNotBlank() }?.let { return "stopped: $it" }
        json.optInt("shown_nodes", -1).takeIf { it >= 0 }?.let { return "nodes=$it" }
        json.optString("value").takeIf { it.isNotBlank() }?.let { return "value=$it" }
        if (json.has("reached")) return "reached=${json.optBoolean("reached")}"
        return ""
    }

    companion object {
        private const val MAX_ACTIONS = 30
        private const val MAX_DETAIL_CHARS = 120
        private val WHITESPACE = Regex("\\s+")
    }
}
