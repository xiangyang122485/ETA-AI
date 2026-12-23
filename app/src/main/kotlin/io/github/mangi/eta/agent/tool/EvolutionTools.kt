package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.evolution.EvolutionRuntime
import io.github.mangi.eta.agent.evolution.EvolutionSkillSuggestion
import io.github.mangi.eta.agent.evolution.EvolutionSuggestionStatus
import io.github.mangi.eta.agent.evolution.EvolutionSuggestionStore
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * 技能建议的查询与忽略。
 *
 * 建议只是提案：查询不改变运行行为，忽略才写入状态。采纳不在这里发生——
 * 采纳会打开一条新会话，由用户与模型确认方案后再创建或更新技能。
 */
internal class EvolutionTools(
    private val suggestionStore: EvolutionSuggestionStore,
    private val masterEnabled: () -> Boolean = { true },
) {
    constructor(context: Context) : this(
        suggestionStore = EvolutionRuntime.createSuggestionStore(context),
        masterEnabled = { Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_ENABLED) },
    )

    fun status(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, MAX_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return error("INVALID_ARGUMENT", "$it；翻页请用同一集合的 next_offset") }
        val target = args.optString("target").trim().lowercase().ifBlank { TARGET_ALL }
        if (target !in TARGETS) {
            return error("INVALID_ARGUMENT", "target 只接受 all、pending、adopted、dismissed")
        }
        val window = DeviceListPaging.window(args, defaultLimit = DEFAULT_LIMIT, maxLimit = MAX_LIMIT)
        val filtered = suggestionStore.all().filter {
            when (target) {
                TARGET_PENDING -> it.status == EvolutionSuggestionStatus.Pending
                TARGET_ADOPTED -> it.status == EvolutionSuggestionStatus.Adopted
                TARGET_DISMISSED -> it.status == EvolutionSuggestionStatus.Dismissed
                else -> true
            }
        }
        val page = filtered.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < filtered.size
        return JSONObject()
            .put("ok", true)
            .put("enabled", masterEnabled())
            .put("injection", "技能建议不会注入任何对话；只有用户采纳并在新会话确认后，才会创建或更新技能。")
            .put("items", JSONArray().apply { page.forEach { put(suggestionJson(it)) } })
            .put("count", page.size)
            .put("total", filtered.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .toString()
    }

    fun delete(args: JSONObject): String {
        if (!masterEnabled()) {
            return error("EVOLUTION_DISABLED", "技能建议功能当前已关闭，没有可忽略的建议")
        }
        val target = args.optString("target").trim().lowercase()
        if (target != TARGET_SUGGESTION) {
            return error("INVALID_ARGUMENT", "target 只接受 suggestion")
        }
        val id = args.optString("id").trim()
        if (id.isEmpty()) return error("MISSING_PARAM", "缺少 id")
        val current = suggestionStore.get(id)
            ?: return error("NOT_FOUND", "没有找到建议：$id。先调用 evolution_status 取准确的 id。")
        if (current.status == EvolutionSuggestionStatus.Dismissed) {
            return JSONObject()
                .put("ok", true)
                .put("target", TARGET_SUGGESTION)
                .put("id", id)
                .put("changed", false)
                .put("already_dismissed", true)
                .put("message", "该建议此前已忽略，本次没有改动。")
                .toString()
        }
        suggestionStore.dismiss(id)
        return JSONObject()
            .put("ok", true)
            .put("target", TARGET_SUGGESTION)
            .put("id", id)
            .put("changed", true)
            .put("already_dismissed", false)
            .put("record_retained", true)
            .put("message", "已忽略该建议；30 天内不会重复推荐同名建议，原始记录保留作为证据。")
            .toString()
    }

    private fun suggestionJson(suggestion: EvolutionSkillSuggestion): JSONObject = JSONObject()
        .put("id", suggestion.id)
        .put("skill_id", suggestion.skillId)
        .put("name", suggestion.name)
        .put("summary", suggestion.summary)
        .put("when_to_use", suggestion.whenToUse)
        .put("why_reusable", suggestion.whyReusable)
        .put("steps", JSONArray().apply { suggestion.steps.forEach(::put) })
        .put("status", suggestion.status.wire)
        .put("confidence", suggestion.confidence)
        .put("review_reason", suggestion.reviewReason)
        .put("evidence_refs", JSONArray().apply { suggestion.evidenceRefs.forEach(::put) })
        .put("source_run", suggestion.sourceRunId)
        .put("source_conversation", suggestion.sourceConversationId)
        .put("created_at", localTime(suggestion.createdAtMillis))

    /** 没写时间（0）就报 null：1970 年不是一个可以拿来判断「生成于何时」的有效时刻。 */
    private fun localTime(millis: Long): Any =
        if (millis > 0) DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS) else JSONObject.NULL

    private fun error(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()

    private companion object {
        const val TARGET_ALL = "all"
        const val TARGET_PENDING = "pending"
        const val TARGET_ADOPTED = "adopted"
        const val TARGET_DISMISSED = "dismissed"
        const val TARGET_SUGGESTION = "suggestion"
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        val TARGETS = setOf(TARGET_ALL, TARGET_PENDING, TARGET_ADOPTED, TARGET_DISMISSED)
    }
}
