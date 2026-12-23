package io.github.mangi.eta.agent.evolution

import org.json.JSONArray
import org.json.JSONObject

internal enum class EvolutionSuggestionStatus(val wire: String) {
    Pending("pending"),
    Adopted("adopted"),
    Dismissed("dismissed"),
    ;

    companion object {
        fun from(wire: String): EvolutionSuggestionStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 一条等待用户处理的技能建议。
 *
 * 建议本身不是技能：只有用户采纳后，新的会话才会先确认方案再创建或更新技能。
 * [reviewReason] 是独立复核轮给出的通过理由，和提案轮的自评分开保存。
 */
internal data class EvolutionSkillSuggestion(
    val id: String,
    val skillId: String,
    val name: String,
    val summary: String,
    val whenToUse: String,
    val whyReusable: String,
    val steps: List<String>,
    val evidenceRefs: List<String>,
    val sourceRunId: String,
    val sourceConversationId: String,
    val createdAtMillis: Long,
    val confidence: Double,
    val reviewReason: String,
    val status: EvolutionSuggestionStatus = EvolutionSuggestionStatus.Pending,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("skill_id", skillId)
        .put("name", name)
        .put("summary", summary)
        .put("when_to_use", whenToUse)
        .put("why_reusable", whyReusable)
        .put("steps", JSONArray().apply { steps.forEach(::put) })
        .put("evidence_refs", JSONArray().apply { evidenceRefs.forEach(::put) })
        .put("source_run", sourceRunId)
        .put("source_conversation", sourceConversationId)
        .put("created_at", createdAtMillis)
        .put("confidence", confidence)
        .put("review_reason", reviewReason)
        .put("status", status.wire)

    companion object {
        const val MAX_STEPS = 12
        const val MAX_STEP_CHARS = 300
        const val MAX_EVIDENCE_REFS = 8
        const val MAX_NAME_CHARS = 60
        const val MAX_SUMMARY_CHARS = 300
        const val MAX_WHEN_CHARS = 240
        const val MAX_WHY_CHARS = 300
        const val MAX_REVIEW_REASON_CHARS = 300

        fun from(json: JSONObject): EvolutionSkillSuggestion? {
            val id = json.optString("id").trim().takeIf { it.isNotEmpty() } ?: return null
            val skillId = json.optString("skill_id").trim().takeIf { it.isNotEmpty() } ?: return null
            val name = json.optString("name").trim().takeIf { it.isNotEmpty() } ?: return null
            val summary = json.optString("summary").trim().takeIf { it.isNotEmpty() } ?: return null
            val steps = readArray(json.optJSONArray("steps"))
            if (steps.isEmpty()) return null
            return EvolutionSkillSuggestion(
                id = id,
                skillId = skillId,
                name = name,
                summary = summary,
                whenToUse = json.optString("when_to_use").trim(),
                whyReusable = json.optString("why_reusable").trim(),
                steps = steps,
                evidenceRefs = readArray(json.optJSONArray("evidence_refs")).take(MAX_EVIDENCE_REFS),
                sourceRunId = json.optString("source_run"),
                sourceConversationId = json.optString("source_conversation"),
                createdAtMillis = json.optLong("created_at", 0L),
                confidence = json.optDouble("confidence", 0.0).coerceIn(0.0, 1.0),
                reviewReason = json.optString("review_reason").trim(),
                status = EvolutionSuggestionStatus.from(json.optString("status"))
                    ?: EvolutionSuggestionStatus.Pending,
            )
        }

        private fun readArray(array: JSONArray?): List<String> = buildList {
            if (array == null) return@buildList
            for (index in 0 until array.length()) {
                array.optString(index).trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
}
