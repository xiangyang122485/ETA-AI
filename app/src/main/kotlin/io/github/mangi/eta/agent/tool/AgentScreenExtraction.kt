package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.ShellDeviceController.UiNode
import io.github.mangi.eta.agent.model.AgentScreenObservationContract.MODE_FORM
import io.github.mangi.eta.agent.model.AgentScreenObservationContract.MODE_LIST
import io.github.mangi.eta.agent.model.AgentScreenObservationContract.MODE_TEXT
import org.json.JSONArray
import org.json.JSONObject

/**
 * 按用途把可见节点抽成紧凑记录，供模型一次读完文字、列表行或表单字段。
 *
 * 节点表是平铺的（无障碍遍历时没有保留父子链），列表行与字段的归属用几何包含关系还原：
 * 落在可滚动容器矩形内的文字节点就是它当前可见的行，同一行里纵向重叠的节点合并为一条记录。
 * 记录里的 index 仍是原生节点序号，可直接交给节点动作工具；observation_id 与同一次识屏一致。
 */
internal object AgentScreenExtraction {
    private const val MAX_ITEMS = 100
    private const val MAX_TEXT_CHARS = 2_000

    fun extract(mode: String, nodes: List<UiNode>, maxItems: Int = MAX_ITEMS): JSONObject {
        val items = when (mode) {
            MODE_TEXT -> textItems(nodes, maxItems)
            MODE_FORM -> formItems(nodes, maxItems)
            MODE_LIST -> listItems(nodes, maxItems)
            else -> JSONArray()
        }
        return JSONObject()
            .put("mode", mode)
            .put("items", items)
            .put("count", items.length())
            .put("truncated", items.length() >= maxItems)
    }

    private fun textItems(nodes: List<UiNode>, maxItems: Int): JSONArray = JSONArray().also { items ->
        textLoop@ for (node in nodes) {
            for (value in node.visibleTexts()) {
                if (items.length() >= maxItems) break@textLoop
                items.put(JSONObject().put("text", value).put("index", node.index))
            }
        }
    }

    /** 表单只报字段身份与当前值；密码框只报"有值/为空"，不把内容写进模型上下文。 */
    private fun formItems(nodes: List<UiNode>, maxItems: Int): JSONArray = JSONArray().also { items ->
        for (node in nodes) {
            if (items.length() >= maxItems) break
            if (!node.editable) continue
            items.put(
                JSONObject()
                    .put("index", node.index)
                    .apply {
                        if (node.className.isNotBlank()) put("class", node.className.substringAfterLast('.'))
                        if (node.viewId.isNotBlank()) put("view_id", node.viewId.substringAfterLast('/'))
                        if (node.hint.isNotBlank()) put("hint", node.hint.take(MAX_TEXT_CHARS))
                        if (node.password) {
                            put("secret", true).put("filled", node.text.isNotBlank())
                        } else if (node.text.isNotBlank()) {
                            put("value", node.text.take(MAX_TEXT_CHARS))
                        }
                        if (!node.enabled) put("enabled", false)
                    },
            )
        }
    }

    /**
     * 可滚动容器按行输出：容器本身定位，容器内纵向重叠的文字节点合并成一行。
     * 没有可滚动容器时退回类名判断（RecyclerView/ListView/GridView 常报 scrollable=false）。
     */
    private fun listItems(nodes: List<UiNode>, maxItems: Int): JSONArray = JSONArray().also { items ->
        val containers = nodes.filter(::isListContainer)
        for (container in containers) {
            if (items.length() >= maxItems) break
            val rows = nodes
                .filter { it !== container && container.bounds.contains(it.bounds) && it.visibleTexts().isNotEmpty() }
                .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            if (rows.isEmpty()) continue
            val grouped = mutableListOf<MutableList<UiNode>>()
            var rowBottom = Int.MIN_VALUE
            for (node in rows) {
                if (grouped.isEmpty() || node.bounds.top >= rowBottom) {
                    grouped += mutableListOf(node)
                    rowBottom = node.bounds.bottom
                } else {
                    grouped.last() += node
                    rowBottom = maxOf(rowBottom, node.bounds.bottom)
                }
            }
            for (row in grouped) {
                if (items.length() >= maxItems) break
                items.put(
                    JSONObject()
                        .put("container", container.index)
                        .put("index", row.first().index)
                        .put("texts", JSONArray().also { values ->
                            row.sortedBy { it.bounds.left }.forEach { node ->
                                node.visibleTexts().forEach { value ->
                                    if (values.length() < MAX_ROW_TEXTS) values.put(value)
                                }
                            }
                        }),
                )
            }
        }
    }

    private fun isListContainer(node: UiNode): Boolean =
        node.scrollable || node.className.substringAfterLast('.') in LIST_CLASSES

    private fun UiNode.visibleTexts(): List<String> =
        listOf(text, desc)
            .filter { it.isNotBlank() }
            .distinct()
            .map { it.take(MAX_TEXT_CHARS) }

    private const val MAX_ROW_TEXTS = 8

    private val LIST_CLASSES = setOf("RecyclerView", "ListView", "GridView", "LazyColumn")
}
