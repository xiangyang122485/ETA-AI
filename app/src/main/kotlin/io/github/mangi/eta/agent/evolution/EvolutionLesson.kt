package io.github.mangi.eta.agent.evolution

import org.json.JSONArray
import org.json.JSONObject

internal enum class EvolutionScope(val wire: String) {
    User("user"),
    Device("device"),
    Conversation("conversation"),
    ;

    companion object {
        fun from(wire: String): EvolutionScope? = entries.firstOrNull { it.wire == wire }
    }
}

/** 教训类型：技能类属于旧提示层记录；失败类来自真实工具失败，会持续注入系统提示。 */
internal enum class EvolutionLessonKind(val wire: String) {
    Skill("skill"),
    Failure("failure"),
    ;

    companion object {
        fun from(wire: String): EvolutionLessonKind? = entries.firstOrNull { it.wire == wire }
    }
}

internal enum class EvolutionStatus(val wire: String) {
    Active("active"),
    Suspended("suspended"),
    Revoked("revoked"),
    ;

    companion object {
        fun from(wire: String): EvolutionStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/** 一条结构化教训；evidence_refs 必须指向真实运行记录，空证据的教训不许落盘。 */
internal data class EvolutionLesson(
    val id: String,
    val scope: EvolutionScope,
    val trigger: String,
    val mistake: String,
    val correction: String,
    val evidenceRefs: List<String>,
    val confidence: Double,
    val hits: Int,
    val createdAtMillis: Long,
    val lastSeenMillis: Long,
    val status: EvolutionStatus = EvolutionStatus.Active,
    val kind: EvolutionLessonKind = EvolutionLessonKind.Skill,
) {
    fun normalizedKey(): String =
        "${kind.wire}\u0000${scope.wire}\u0000${trigger.trim().lowercase()}\u0000${mistake.trim().lowercase()}"

    fun mergedWith(candidate: EvolutionLesson): EvolutionLesson = copy(
        confidence = maxOf(confidence, candidate.confidence).coerceIn(0.0, 1.0),
        hits = hits + candidate.hits.coerceAtLeast(1),
        lastSeenMillis = maxOf(lastSeenMillis, candidate.lastSeenMillis),
        evidenceRefs = (evidenceRefs + candidate.evidenceRefs).distinct().take(MAX_EVIDENCE_REFS),
        status = EvolutionStatus.Active,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("scope", scope.wire)
        .put("trigger", trigger)
        .put("mistake", mistake)
        .put("correction", correction)
        .put("evidence_refs", JSONArray().apply { evidenceRefs.forEach(::put) })
        .put("confidence", confidence)
        .put("hits", hits)
        .put("created_at", createdAtMillis)
        .put("last_seen", lastSeenMillis)
        .put("status", status.wire)
        .put("kind", kind.wire)

    companion object {
        const val MAX_EVIDENCE_REFS = 8

        fun from(json: JSONObject): EvolutionLesson? {
            val id = json.optString("id").trim().takeIf { it.isNotEmpty() } ?: return null
            val scope = EvolutionScope.from(json.optString("scope")) ?: return null
            val status = EvolutionStatus.from(json.optString("status")) ?: EvolutionStatus.Active
            val kind = EvolutionLessonKind.from(json.optString("kind")) ?: EvolutionLessonKind.Skill
            val trigger = json.optString("trigger").trim()
            val mistake = json.optString("mistake").trim()
            val correction = json.optString("correction").trim()
            if (trigger.isEmpty() || mistake.isEmpty() || correction.isEmpty()) return null
            val evidence = buildList {
                val array = json.optJSONArray("evidence_refs") ?: return@buildList
                for (index in 0 until array.length()) {
                    array.optString(index).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            return EvolutionLesson(
                id = id,
                scope = scope,
                trigger = trigger,
                mistake = mistake,
                correction = correction,
                evidenceRefs = evidence.take(MAX_EVIDENCE_REFS),
                confidence = json.optDouble("confidence", 0.5).coerceIn(0.0, 1.0),
                hits = json.optInt("hits", 1).coerceAtLeast(1),
                createdAtMillis = json.optLong("created_at", 0L),
                lastSeenMillis = json.optLong("last_seen", 0L),
                status = status,
                kind = kind,
            )
        }
    }
}
