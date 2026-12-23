package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.ShellDeviceController.UiNode
import org.json.JSONObject

/**
 * `do_steps` 的"按文字找目标"。
 *
 * 为什么不让模型继续写节点序号：序号只对某一次观察有效，而批量执行里每一步之后界面多半已经变了。
 * 文字是人在同样场景下也会用的定位方式，而且**找错了会报歧义而不是乱点**——批量执行最怕的是
 * 第二步点在一张已经翻页的界面的同一序号上。
 *
 * 只做纯匹配，不碰设备：调用方拿 [Match.Found] 里的节点去走正常的元素动作。
 */
internal object AgentStepTargetResolver {

    enum class Preference { CLICK, EDIT, SCROLL }

    sealed interface Match {
        data class Found(val node: UiNode) : Match
        data class NotFound(val query: String) : Match
        data class Ambiguous(val query: String, val candidates: List<Candidate>) : Match
    }

    data class Candidate(val index: Int, val label: String, val centerX: Int, val centerY: Int) {
        fun toJson(): JSONObject = JSONObject()
            .put("index", index)
            .put("label", label)
            .put("center", org.json.JSONArray().put(centerX).put(centerY))
    }

    /** 歧义时最多列几个候选：再多模型也读不完，反而挤占界面节点的位置。 */
    private const val CANDIDATE_LIMIT = 8

    fun resolve(
        nodes: List<UiNode>,
        query: String,
        preference: Preference = Preference.CLICK,
    ): Match {
        val needle = query.trim()
        if (needle.isBlank()) return Match.NotFound(query)
        val scored = nodes.mapNotNull { node -> score(node, needle)?.let { node to it } }
        if (scored.isEmpty()) return Match.NotFound(needle)
        val best = scored.maxOf { it.second }
        val top = scored.filter { it.second == best }.map { it.first }
        // 动作偏好只用来在并列里挑，不用来淘汰：很多可点目标是包住文字的父节点，文字节点自身不可点，
        // 而点击实现会沿父链找可点目标，所以两个候选都可能是对的。
        val preferred = when (preference) {
            Preference.CLICK -> top.filter { it.clickable }.ifEmpty { top }
            Preference.EDIT -> top.filter { it.editable }.ifEmpty { top }
            Preference.SCROLL -> top.filter { it.scrollable }.ifEmpty { top }
        }
        // 文字节点与包住它的行常常同心：同一个落点就是同一个目标。
        val distinct = preferred.distinctBy { it.centerX to it.centerY }
        if (distinct.size == 1) return Match.Found(distinct.single())
        return Match.Ambiguous(
            query = needle,
            candidates = distinct.take(CANDIDATE_LIMIT).map {
                Candidate(it.index, labelOf(it), it.centerX, it.centerY)
            },
        )
    }

    fun labelOf(node: UiNode): String =
        node.text.trim().ifBlank { node.desc.trim() }.ifBlank { node.hint.trim() }

    private fun score(node: UiNode, needle: String): Int? {
        if (!node.enabled) return null
        if (node.password) return null
        if (node.bounds.width() <= 0 || node.bounds.height() <= 0) return null
        val text = node.text.trim()
        val desc = node.desc.trim()
        val hint = node.hint.trim()
        var score = when {
            text.equals(needle, ignoreCase = true) -> 100
            desc.equals(needle, ignoreCase = true) -> 94
            text.contains(needle, ignoreCase = true) -> 60
            desc.contains(needle, ignoreCase = true) -> 52
            hint.contains(needle, ignoreCase = true) -> 40
            node.viewId.substringAfterLast('/').equals(needle, ignoreCase = true) -> 30
            else -> return null
        }
        if (node.clickable) score += 6
        return score
    }
}
