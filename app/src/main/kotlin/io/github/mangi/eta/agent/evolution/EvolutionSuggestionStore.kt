package io.github.mangi.eta.agent.evolution

import io.github.mangi.eta.agent.skill.SkillParser
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal sealed interface EvolutionSuggestionResult {
    data class Stored(val suggestion: EvolutionSkillSuggestion) : EvolutionSuggestionResult

    data class Rejected(val reason: String) : EvolutionSuggestionResult
}

/** 名称归一化后的指纹：同一个名字被采纳或忽略后不再重复推荐。 */
internal fun EvolutionSkillSuggestion.fingerprint(): String = name.lowercase().trim()

/**
 * 技能建议库：追加式 JSONL，一行一条 suggest/status 记录。
 *
 * 建议只落在这里，不写技能目录；用户采纳后由新会话按确认过的方案创建或更新技能。
 */
internal class EvolutionSuggestionStore(
    private val file: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { "suggestion_" + UUID.randomUUID() },
) {
    private val lock = Any()
    private val suggestions: LinkedHashMap<String, EvolutionSkillSuggestion> = replay()

    fun all(): List<EvolutionSkillSuggestion> = synchronized(lock) {
        suggestions.values.sortedByDescending { it.createdAtMillis }
    }

    fun pending(): List<EvolutionSkillSuggestion> = synchronized(lock) {
        suggestions.values.filter { it.status == EvolutionSuggestionStatus.Pending }
            .sortedByDescending { it.createdAtMillis }
    }

    fun get(id: String): EvolutionSkillSuggestion? = synchronized(lock) { suggestions[id] }

    fun suggestedLast24h(now: Long = nowMillis()): Int = synchronized(lock) {
        suggestions.values.count { now - it.createdAtMillis in 0 until DAY_MILLIS }
    }

    fun remember(
        proposal: EvolutionSkillProposal,
        review: EvolutionProposalReview,
        evidenceRefs: List<String>,
        sourceRunId: String,
        conversationId: String,
        installedSkillKeys: Set<String>,
    ): EvolutionSuggestionResult = synchronized(lock) {
        val name = proposal.name.trim().oneLine().take(EvolutionSkillSuggestion.MAX_NAME_CHARS)
        val summary = proposal.summary.trim().oneLine().take(EvolutionSkillSuggestion.MAX_SUMMARY_CHARS)
        val whenToUse = proposal.whenToUse.trim().take(EvolutionSkillSuggestion.MAX_WHEN_CHARS)
        val whyReusable = proposal.whyReusable.trim().take(EvolutionSkillSuggestion.MAX_WHY_CHARS)
        val steps = proposal.steps.mapNotNull {
            it.trim().oneLine().take(EvolutionSkillSuggestion.MAX_STEP_CHARS).takeIf(String::isNotEmpty)
        }.take(EvolutionSkillSuggestion.MAX_STEPS)
        if (name.isEmpty() || summary.isEmpty() || steps.size < MIN_STEPS) {
            return EvolutionSuggestionResult.Rejected("empty_name_summary_or_steps")
        }
        if (EvolutionTextSafety.isSensitive("$name $summary $whenToUse $whyReusable ${steps.joinToString(" ")}")) {
            return EvolutionSuggestionResult.Rejected("sensitive_content")
        }
        val lookup = SkillParser.normalizeSkillLookup(name)
        if (lookup in installedSkillKeys) {
            return EvolutionSuggestionResult.Rejected("skill_already_installed")
        }
        val now = nowMillis()
        val sameName = suggestions.values.filter { it.fingerprint() == name.lowercase().trim() }
        if (sameName.any { it.status == EvolutionSuggestionStatus.Pending }) {
            return EvolutionSuggestionResult.Rejected("same_suggestion_pending")
        }
        if (sameName.any { it.status == EvolutionSuggestionStatus.Adopted }) {
            return EvolutionSuggestionResult.Rejected("already_adopted")
        }
        if (sameName.any {
                it.status == EvolutionSuggestionStatus.Dismissed &&
                    now - it.createdAtMillis in 0 until DISMISS_SUPPRESS_MILLIS
            }
        ) {
            return EvolutionSuggestionResult.Rejected("dismissed_recently")
        }
        val skillId = SkillParser.sanitizeSkillId(name, name)
            .take(MAX_SKILL_ID_CHARS)
            .ifBlank { "eta-skill" }
        val suggestion = EvolutionSkillSuggestion(
            id = newId(),
            skillId = skillId,
            name = name,
            summary = summary,
            whenToUse = whenToUse,
            whyReusable = whyReusable,
            steps = steps,
            evidenceRefs = evidenceRefs.distinct().take(EvolutionSkillSuggestion.MAX_EVIDENCE_REFS),
            sourceRunId = sourceRunId,
            sourceConversationId = conversationId,
            createdAtMillis = now,
            confidence = proposal.confidence.coerceIn(0.0, 1.0),
            reviewReason = review.reason.trim().take(EvolutionSkillSuggestion.MAX_REVIEW_REASON_CHARS),
        )
        append(JSONObject().put("op", "suggest").put("suggestion", suggestion.toJson()))
        suggestions[suggestion.id] = suggestion
        EvolutionSuggestionResult.Stored(suggestion)
    }

    fun adopt(id: String): EvolutionSkillSuggestion? = setStatus(id, EvolutionSuggestionStatus.Adopted)

    fun dismiss(id: String): EvolutionSkillSuggestion? = setStatus(id, EvolutionSuggestionStatus.Dismissed)

    private fun setStatus(id: String, status: EvolutionSuggestionStatus): EvolutionSkillSuggestion? =
        synchronized(lock) {
            val current = suggestions[id] ?: return null
            if (current.status == status) return current
            append(JSONObject().put("op", "status").put("id", id).put("status", status.wire))
            val updated = current.copy(status = status)
            suggestions[id] = updated
            updated
        }

    private fun replay(): LinkedHashMap<String, EvolutionSkillSuggestion> {
        val restored = LinkedHashMap<String, EvolutionSkillSuggestion>()
        if (!file.isFile) return restored
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val record = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
            when (record.optString("op")) {
                "suggest" -> record.optJSONObject("suggestion")
                    ?.let(EvolutionSkillSuggestion::from)
                    ?.let { restored[it.id] = it }
                "status" -> {
                    val id = record.optString("id")
                    val status = EvolutionSuggestionStatus.from(record.optString("status")) ?: return@forEachLine
                    restored[id]?.let { restored[id] = it.copy(status = status) }
                }
            }
        }
        return restored
    }

    private fun append(record: JSONObject) {
        file.parentFile?.mkdirs()
        file.appendText(record.toString() + "\n")
    }

    private companion object {
        const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        const val DISMISS_SUPPRESS_MILLIS = 30 * DAY_MILLIS
        const val MIN_STEPS = 2
        const val MAX_SKILL_ID_CHARS = 48
    }
}
