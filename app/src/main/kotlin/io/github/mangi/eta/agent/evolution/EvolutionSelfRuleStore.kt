package io.github.mangi.eta.agent.evolution

import java.io.File
import java.util.UUID
import org.json.JSONObject

/**
 * 自附加规则库：追加式 JSONL，一行一条 version/status 记录。
 *
 * 每次学到新规则追加一版完整快照，旧的生效版改记 superseded；**同时只有一个生效版本**，
 * 回滚就是把目标版设为生效并把其它生效版标记为已被取代。正文不改写、旧记录不删除。
 */
internal class EvolutionSelfRuleStore(
    private val file: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { "rule_" + UUID.randomUUID() },
) {
    private val lock = Any()
    private val versions: LinkedHashMap<String, EvolutionSelfRuleVersion> = replay()

    fun all(): List<EvolutionSelfRuleVersion> = synchronized(lock) {
        versions.values.sortedByDescending { it.number }
    }

    fun get(id: String): EvolutionSelfRuleVersion? = synchronized(lock) { versions[id] }

    fun active(): EvolutionSelfRuleVersion? = synchronized(lock) { activeLocked() }

    fun activeRules(): List<String> = synchronized(lock) {
        activeLocked()?.rules.orEmpty()
    }

    /** 新规则并入当前生效版；达到条数上限时移出最旧一条并记在 [EvolutionSelfRuleVersion.droppedRule]。 */
    fun remember(rule: EvolutionSelfAppendedRule, sourceRunId: String): EvolutionSelfRuleResult =
        synchronized(lock) {
            val text = EvolutionSelfRulePrecheck.normalize(rule.text)
            EvolutionSelfRulePrecheck.rejection(text)?.let {
                return EvolutionSelfRuleResult.Rejected("self_appended_rule: $it")
            }
            val current = activeLocked()
            val existing = current?.rules.orEmpty()
            if (existing.any { it.equals(text, ignoreCase = true) }) {
                return EvolutionSelfRuleResult.Rejected("self_appended_rule: duplicate rule")
            }
            val rules = existing.toMutableList()
            val dropped = if (rules.size >= EvolutionSelfRuleVersion.MAX_RULES) {
                rules.removeAt(0)
            } else {
                null
            }
            rules += text
            val evidence = (current?.evidenceRefs.orEmpty() + rule.evidenceRefs)
                .distinct()
                .take(EvolutionSelfRuleVersion.MAX_EVIDENCE_REFS)
            versions.values
                .filter { it.status == EvolutionSelfRuleStatus.Active }
                .forEach { supersede(it.id) }
            val version = EvolutionSelfRuleVersion(
                id = newId(),
                number = (versions.values.maxOfOrNull { it.number } ?: 0) + 1,
                rules = rules,
                evidenceRefs = evidence,
                sourceRunId = sourceRunId,
                createdAtMillis = nowMillis(),
                droppedRule = dropped,
            )
            append(JSONObject().put("op", "version").put("version", version.toJson()))
            versions[version.id] = version
            EvolutionSelfRuleResult.Appended(version)
        }

    fun revoke(id: String): EvolutionSelfRuleVersion? = setStatus(id, EvolutionSelfRuleStatus.Revoked)

    /** 回滚：目标版设为生效，其它生效版一律标记为已被取代；已撤销的历史版也可借此恢复。 */
    fun rollback(id: String): EvolutionSelfRuleVersion? = synchronized(lock) {
        val target = versions[id] ?: return null
        if (target.status == EvolutionSelfRuleStatus.Active) return target
        versions.values
            .filter { it.status == EvolutionSelfRuleStatus.Active && it.id != id }
            .forEach { supersede(it.id) }
        writeStatus(id, EvolutionSelfRuleStatus.Active)
        val updated = target.copy(status = EvolutionSelfRuleStatus.Active)
        versions[id] = updated
        updated
    }

    private fun activeLocked(): EvolutionSelfRuleVersion? =
        versions.values.filter { it.status == EvolutionSelfRuleStatus.Active }
            .maxByOrNull { it.number }

    private fun supersede(id: String) {
        writeStatus(id, EvolutionSelfRuleStatus.Superseded)
        versions[id]?.let { versions[id] = it.copy(status = EvolutionSelfRuleStatus.Superseded) }
    }

    private fun setStatus(id: String, status: EvolutionSelfRuleStatus): EvolutionSelfRuleVersion? =
        synchronized(lock) {
            val current = versions[id] ?: return null
            writeStatus(id, status)
            val updated = current.copy(status = status)
            versions[id] = updated
            updated
        }

    private fun writeStatus(id: String, status: EvolutionSelfRuleStatus) {
        append(JSONObject().put("op", "status").put("id", id).put("status", status.wire))
    }

    private fun replay(): LinkedHashMap<String, EvolutionSelfRuleVersion> {
        val restored = LinkedHashMap<String, EvolutionSelfRuleVersion>()
        if (!file.exists()) return restored
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val record = try {
                JSONObject(line)
            } catch (_: Exception) {
                return@forEachLine
            }
            when (record.optString("op")) {
                "version" -> record.optJSONObject("version")?.let(EvolutionSelfRuleVersion::from)?.let {
                    restored[it.id] = it
                }
                "status" -> {
                    val id = record.optString("id")
                    val status = EvolutionSelfRuleStatus.from(record.optString("status"))
                        ?: return@forEachLine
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
}
