package io.github.mangi.eta.agent.evolution

import org.json.JSONArray
import org.json.JSONObject

internal data class EvolutionSelfAppendedRule(
    val text: String,
    val evidenceRefs: List<String>,
)

internal enum class EvolutionSelfRuleStatus(val wire: String) {
    Active("active"),
    Superseded("superseded"),
    Revoked("revoked"),
    ;

    companion object {
        fun from(wire: String): EvolutionSelfRuleStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 一版模型自附加规则：每次从运行里学到新规则就追加一版，注入时只取生效中的最高版本。
 *
 * 历史版本保留完整快照，回滚就是把旧版本重新设为生效——不重写正文，也不删旧记录。
 * [droppedRule] 是条数上限挤出去的那一条，只在当前版本出现；它仍在旧版本快照里，页面可回滚找回。
 */
internal data class EvolutionSelfRuleVersion(
    val id: String,
    val number: Int,
    val rules: List<String>,
    val evidenceRefs: List<String>,
    val sourceRunId: String,
    val createdAtMillis: Long,
    val status: EvolutionSelfRuleStatus = EvolutionSelfRuleStatus.Active,
    val droppedRule: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("number", number)
        .put("rules", JSONArray().apply { rules.forEach(::put) })
        .put("evidence_refs", JSONArray().apply { evidenceRefs.forEach(::put) })
        .put("source_run", sourceRunId)
        .put("created_at", createdAtMillis)
        .put("status", status.wire)
        .apply { if (droppedRule != null) put("dropped_rule", droppedRule) }

    companion object {
        const val MAX_RULES = 6
        const val MAX_EVIDENCE_REFS = 8

        fun from(json: JSONObject): EvolutionSelfRuleVersion? {
            val id = json.optString("id").trim().takeIf { it.isNotEmpty() } ?: return null
            val number = json.optInt("number", 0)
            if (number <= 0) return null
            val rules = readArray(json.optJSONArray("rules"))
            if (rules.isEmpty()) return null
            return EvolutionSelfRuleVersion(
                id = id,
                number = number,
                rules = rules.take(MAX_RULES),
                evidenceRefs = readArray(json.optJSONArray("evidence_refs")).take(MAX_EVIDENCE_REFS),
                sourceRunId = json.optString("source_run"),
                createdAtMillis = json.optLong("created_at", 0L),
                status = EvolutionSelfRuleStatus.from(json.optString("status"))
                    ?: EvolutionSelfRuleStatus.Active,
                droppedRule = json.optString("dropped_rule").oneLine().takeIf { it.isNotEmpty() },
            )
        }

        private fun readArray(array: JSONArray?): List<String> = buildList {
            if (array == null) return@buildList
            for (index in 0 until array.length()) {
                array.optString(index).oneLine().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
}

internal sealed interface EvolutionSelfRuleResult {
    data class Appended(val version: EvolutionSelfRuleVersion) : EvolutionSelfRuleResult

    data class Rejected(val reason: String) : EvolutionSelfRuleResult
}
