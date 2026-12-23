package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 发给模型的历史投影：只有最近两次界面快照保留完整节点，更早的降级为界面文字。
 *
 * 运行时只认最近一次观察的 observation_id，更早的节点、坐标本来就点不动，留在历史里只是每轮重付一遍
 * 前缀费用。真机会话里观察与动作后的节点占历史总量七成，长任务因此越跑越慢。
 *
 * 这份投影只改请求，不改 [AgentLoop] 的 messages 与持久 transcript：会话记录仍保留完整节点，
 * 用户回看与重新接续拿到的都是原文。
 */
internal object AgentObservationHistoryProjection {
    private const val LIVE_SNAPSHOTS = 2
    private const val DIGEST_MAX_CHARS = 1_200
    private const val ELIDED_NOTE =
        "这份快照已过期：节点、坐标与动作属性已省略，只保留界面文字；需要操作或核对当前界面时重新 observe_screen。"

    fun project(messages: JSONArray): JSONArray {
        val snapshots = ArrayList<Int>()
        var lastAssistant = -1
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            when (message.optString("role")) {
                "assistant" -> lastAssistant = index
                "tool" -> if (message.optString("content").contains("\"ui_nodes\"")) snapshots += index
            }
        }
        // 当前批次尚未回传完的工具链留在原位：它们带签名，改了就废掉整轮。
        val targets = snapshots.dropLast(LIVE_SNAPSHOTS).filter { it < lastAssistant }.toSet()
        if (targets.isEmpty()) return messages
        return JSONArray().also { projected ->
            for (index in 0 until messages.length()) {
                val original = messages.getJSONObject(index)
                if (index !in targets) {
                    projected.put(original)
                    continue
                }
                val elided = runCatching { elide(original.optString("content")) }.getOrNull()
                if (elided == null) {
                    projected.put(original)
                } else {
                    projected.put(JSONObject(original.toString()).put("content", elided))
                }
            }
        }
    }

    fun elide(content: String): String? {
        if (!content.contains("\"ui_nodes\"")) return null
        val result = runCatching { JSONObject(content) }.getOrNull() ?: return null
        var touched = elidedNodes(result.optJSONArray("ui_nodes"))
            ?.let { result.put("ui_nodes_elided", it); result.remove("ui_nodes"); true }
            ?: false
        result.optJSONObject("after")?.let { after ->
            elidedNodes(after.optJSONArray("ui_nodes"))?.let {
                after.put("ui_nodes_elided", it)
                after.remove("ui_nodes")
                touched = true
            }
        }
        return if (touched) result.toString() else null
    }

    private fun elidedNodes(nodes: JSONArray?): JSONObject? {
        if (nodes == null || nodes.length() == 0) return null
        val texts = JSONArray()
        var used = 0
        for (index in 0 until nodes.length()) {
            val node = nodes.optJSONObject(index) ?: continue
            val text = node.optString("text").ifBlank { node.optString("desc") }.trim()
            if (text.isEmpty() || text == texts.optString(texts.length() - 1)) continue
            if (used + text.length > DIGEST_MAX_CHARS) break
            texts.put(text)
            used += text.length
        }
        return JSONObject()
            .put("count", nodes.length())
            .put("texts", texts)
            .put("note", ELIDED_NOTE)
    }
}
