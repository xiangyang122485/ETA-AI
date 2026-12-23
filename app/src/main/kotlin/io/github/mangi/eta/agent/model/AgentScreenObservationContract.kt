package io.github.mangi.eta.agent.model

import org.json.JSONObject

/** 屏幕观察工具在模型 schema、执行器与运行轨迹之间共享的默认合同。 */
internal object AgentScreenObservationContract {
    const val DEFAULT_INCLUDE_SCREENSHOT = false
    const val DEFAULT_INCLUDE_UI_TREE = true
    const val DEFAULT_MAX_NODES = 60
    const val MIN_MAX_NODES = 1
    const val MAX_MAX_NODES = 120

    data class Options(
        val includeScreenshot: Boolean,
        val includeUiTree: Boolean,
        val maxNodes: Int,
        /** 非空时只返回 text/list/form 紧凑记录，节点树仍完整保留在本地供动作使用。 */
        val extractMode: String? = null,
    )

    fun resolve(arguments: JSONObject): Options {
        val mode = arguments.optString("mode").takeIf { it in EXTRACT_MODES }
        return Options(
            includeScreenshot = arguments.optBoolean(
                "include_screenshot",
                DEFAULT_INCLUDE_SCREENSHOT,
            ),
            // 抽取记录本身就是读树，mode 给了就不允许 include_ui_tree=false 把记录变成空列表。
            includeUiTree = mode != null || arguments.optBoolean(
                "include_ui_tree",
                DEFAULT_INCLUDE_UI_TREE,
            ),
            maxNodes = arguments.optInt("max_nodes", DEFAULT_MAX_NODES),
            extractMode = mode,
        )
    }

    const val MODE_TEXT = "text"
    const val MODE_LIST = "list"
    const val MODE_FORM = "form"
    val EXTRACT_MODES = setOf(MODE_TEXT, MODE_LIST, MODE_FORM)
}
