package io.github.mangi.eta.agent.device

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject

/**
 * 节点树的模型投影：只写非默认字段。
 *
 * 一屏四五十个节点里绝大多数是没有文本的容器。以前每个节点都带货真价实的
 * `"desc":"","view_id":"","clickable":false,"long_clickable":false,…`，
 * 真机会话里一次 observe_screen 平均 13k 字符，其中七成是这种零信息量字段：
 * 模型每走一步都要把上一屏再读一遍，这些字符既拖慢首字，也把真正的控件文本挤到角落。
 * 现在空文本、空 view_id、false 布尔一律不写；class 用短类名、view_id 用最后一段——
 * 模型认的是 Button/EditText，不是包名。
 */
internal object UiNodeModelJson {
    /**
     * 一屏节点投影的字符硬预算：超过就整条略去并在摘要里报数。
     * 真机一屏 60 个节点的紧凑投影约 5k 字符，正常界面碰不到这条线；
     * 它是给 120 节点上限下的异常密集界面兜底的，防止一次识屏把上下文吃掉。
     */
    const val NODE_CHAR_BUDGET = 8_000

    data class Projection(val nodes: JSONArray, val summary: JSONObject) {
        val omitted: Boolean get() = summary.optInt("omitted_nodes") > 0
    }

    /**
     * 只把"有效节点"交给模型：有文字/描述、可点、可编辑、可滚动、有状态或缺省可用性异常的节点。
     * 纯容器（只有类名和坐标）在模型眼里没有信息量，留在列表里只会挤占预算。
     * index 仍是原生序号，空洞没关系——动作工具按 index 在完整节点表里查，不会错位。
     */
    fun project(built: List<JSONObject>, budget: Int = NODE_CHAR_BUDGET): Projection {
        val useful = built.filter(::isUseful)
        val nodes = JSONArray()
        var used = 0
        var shown = 0
        for (node in useful) {
            val size = node.toString().length
            if (used + size > budget) break
            nodes.put(node)
            used += size
            shown += 1
        }
        val summary = JSONObject()
            .put("native_nodes", built.size)
            .put("shown_nodes", shown)
            .put("omitted_nodes", useful.size - shown)
            .put("collapsed_nodes", built.size - useful.size)
        return Projection(nodes, summary)
    }

    private fun isUseful(node: JSONObject): Boolean =
        node.has("text") || node.has("desc") || node.has("view_id") || node.has("hint") ||
            node.has("clickable") || node.has("long_clickable") || node.has("scrollable") ||
            node.has("focused") || node.has("editable") || node.has("password") ||
            node.has("checked") || node.has("selected") || node.has("enabled")

    fun build(
        index: Int,
        text: String,
        desc: String,
        className: String,
        viewId: String,
        bounds: Rect,
        centerX: Int,
        centerY: Int,
        clickable: Boolean,
        longClickable: Boolean,
        scrollable: Boolean,
        focused: Boolean,
        editable: Boolean,
        password: Boolean,
        enabled: Boolean,
        checked: Boolean?,
        selected: Boolean,
        hint: String,
        includeBounds: Boolean,
    ): JSONObject = JSONObject()
        .put("index", index)
        .apply {
            if (text.isNotBlank()) put("text", text)
            if (desc.isNotBlank()) put("desc", desc)
            if (className.isNotBlank()) put("class", className.substringAfterLast('.'))
            if (viewId.isNotBlank()) put("view_id", viewId.substringAfterLast('/'))
            put("center", JSONObject().put("x", centerX).put("y", centerY))
            // 坐标动作（tap_area）要按矩形算落点，识屏这一版保留；动作附带观察不需要。
            if (includeBounds) put("bounds", bounds.toShortString())
            if (clickable) put("clickable", true)
            if (longClickable) put("long_clickable", true)
            if (scrollable) put("scrollable", true)
            if (focused) put("focused", true)
            if (editable) put("editable", true)
            if (password) put("password", true)
            if (!enabled) put("enabled", false)
            if (checked != null) put("checked", checked)
            if (selected) put("selected", true)
            if (hint.isNotBlank()) put("hint", hint)
        }
}
