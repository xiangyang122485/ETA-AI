package io.github.mangi.eta.agent.evolution

import io.github.mangi.eta.agent.skill.SkillParser
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class EvolutionSkillCandidate(
    val name: String,
    val summary: String,
    val steps: List<String>,
)

/** 一份由模型从运行证据里起草出来的技能；正文落到 skills/<skillId>/SKILL.md。 */
internal data class EvolutionSkillDraft(
    val id: String,
    val skillId: String,
    val name: String,
    val summary: String,
    val steps: List<String>,
    val evidenceRefs: List<String>,
    val sourceRunId: String,
    val createdAtMillis: Long,
    val status: EvolutionStatus = EvolutionStatus.Active,
) {
    /** 生成的技能文件。名字与说明必须是单行，否则 frontmatter 会把后半段读成正文。 */
    fun toSkillMarkdown(): String = buildString {
        appendLine("---")
        appendLine("name: ${name.oneLine()}")
        appendLine("description: ${summary.oneLine()}")
        appendLine("metadata:")
        appendLine("  eta-drafted: \"true\"")
        appendLine("  eta-draft-id: ${id.oneLine()}")
        if (sourceRunId.isNotBlank()) appendLine("  eta-source-run: ${sourceRunId.oneLine()}")
        if (evidenceRefs.isNotEmpty()) {
            appendLine("  eta-evidence: ${evidenceRefs.joinToString(",") { it.oneLine() }}")
        }
        appendLine("---")
        appendLine()
        appendLine("# ${name.oneLine()}")
        appendLine()
        appendLine(summary)
        if (steps.isNotEmpty()) {
            appendLine()
            appendLine("## 步骤")
            appendLine()
            steps.forEachIndexed { index, step ->
                appendLine("${index + 1}. ${step.oneLine()}")
            }
        }
        appendLine()
        appendLine("> 该技能由模型根据一次运行记录自动起草，可在「进化」页撤销。")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("skill_id", skillId)
        .put("name", name)
        .put("summary", summary)
        .put("steps", JSONArray().apply { steps.forEach(::put) })
        .put("evidence_refs", JSONArray().apply { evidenceRefs.forEach(::put) })
        .put("source_run", sourceRunId)
        .put("created_at", createdAtMillis)
        .put("status", status.wire)

    companion object {
        const val MAX_EVIDENCE_REFS = 8

        fun from(json: JSONObject): EvolutionSkillDraft? {
            val id = json.optString("id").trim().takeIf { it.isNotEmpty() } ?: return null
            val skillId = json.optString("skill_id").trim().takeIf { it.isNotEmpty() } ?: return null
            val name = json.optString("name").trim().takeIf { it.isNotEmpty() } ?: return null
            val summary = json.optString("summary").trim().takeIf { it.isNotEmpty() } ?: return null
            val steps = readArray(json.optJSONArray("steps"))
            if (steps.isEmpty()) return null
            val status = EvolutionStatus.from(json.optString("status")) ?: EvolutionStatus.Active
            return EvolutionSkillDraft(
                id = id,
                skillId = skillId,
                name = name,
                summary = summary,
                steps = steps,
                evidenceRefs = readArray(json.optJSONArray("evidence_refs")).take(MAX_EVIDENCE_REFS),
                sourceRunId = json.optString("source_run"),
                createdAtMillis = json.optLong("created_at", 0L),
                status = status,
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

internal sealed interface EvolutionDraftResult {
    data class Drafted(val draft: EvolutionSkillDraft, val updated: Boolean) : EvolutionDraftResult

    data class Rejected(val reason: String) : EvolutionDraftResult
}

/**
 * 起草记录：追加式 JSONL，一行一条 draft/status。
 *
 * 技能正文另存于 skills/<skillId>/SKILL.md；这里保留完整快照，撤销删掉目录后仍能按记录重建。
 * 同名已有技能时不接管——模型起草的技能不许覆盖用户自己装的那一份。
 */
internal class EvolutionSkillDraftStore(
    private val file: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { "draft_" + UUID.randomUUID() },
) {
    private val lock = Any()
    private val drafts: LinkedHashMap<String, EvolutionSkillDraft> = replay()

    fun all(): List<EvolutionSkillDraft> = synchronized(lock) {
        drafts.values.sortedByDescending { it.createdAtMillis }
    }

    fun get(id: String): EvolutionSkillDraft? = synchronized(lock) { drafts[id] }

    /**
     * [installedSkillIds] 是当前盘上已装技能的 id 快照；同名但属于别的来源时拒收，
     * 属于本库某份起草记录时按更新处理。
     */
    fun remember(
        candidate: EvolutionSkillCandidate,
        sourceRunId: String,
        evidenceRefs: List<String>,
        installedSkillIds: Set<String>,
    ): EvolutionDraftResult = synchronized(lock) {
        val name = candidate.name.trim().oneLine().take(MAX_NAME_CHARS)
        val summary = candidate.summary.trim().oneLine().take(MAX_SUMMARY_CHARS)
        val steps = candidate.steps.mapNotNull {
            it.trim().oneLine().take(MAX_STEP_CHARS).takeIf(String::isNotEmpty)
        }.take(MAX_STEPS)
        if (name.isEmpty() || summary.isEmpty() || steps.isEmpty()) {
            return EvolutionDraftResult.Rejected("skill_candidate: empty name/summary/steps")
        }
        val skillId = SkillParser.sanitizeSkillId(name, name)
            .take(MAX_SKILL_ID_CHARS)
            .trim('-')
            .ifBlank { "eta-draft" }
        val existing = drafts.values.firstOrNull { it.skillId == skillId }
        if (existing == null && skillId in installedSkillIds) {
            return EvolutionDraftResult.Rejected("skill_candidate: skill already exists: $skillId")
        }
        val draft = existing?.copy(
            name = name,
            summary = summary,
            steps = steps,
            evidenceRefs = evidenceRefs.take(EvolutionSkillDraft.MAX_EVIDENCE_REFS),
            sourceRunId = sourceRunId,
            status = EvolutionStatus.Active,
        ) ?: EvolutionSkillDraft(
            id = newId(),
            skillId = skillId,
            name = name,
            summary = summary,
            steps = steps,
            evidenceRefs = evidenceRefs.take(EvolutionSkillDraft.MAX_EVIDENCE_REFS),
            sourceRunId = sourceRunId,
            createdAtMillis = nowMillis(),
        )
        append(JSONObject().put("op", "draft").put("draft", draft.toJson()))
        drafts[draft.id] = draft
        return EvolutionDraftResult.Drafted(draft, updated = existing != null)
    }

    fun revoke(id: String): EvolutionSkillDraft? = setStatus(id, EvolutionStatus.Revoked)

    fun activate(id: String): EvolutionSkillDraft? = setStatus(id, EvolutionStatus.Active)

    private fun setStatus(id: String, status: EvolutionStatus): EvolutionSkillDraft? = synchronized(lock) {
        val current = drafts[id] ?: return null
        val updated = current.copy(status = status)
        append(JSONObject().put("op", "status").put("id", id).put("status", status.wire))
        drafts[id] = updated
        updated
    }

    private fun replay(): LinkedHashMap<String, EvolutionSkillDraft> {
        val restored = LinkedHashMap<String, EvolutionSkillDraft>()
        if (!file.exists()) return restored
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val record = try {
                JSONObject(line)
            } catch (_: Exception) {
                return@forEachLine
            }
            when (record.optString("op")) {
                "draft" -> record.optJSONObject("draft")?.let(EvolutionSkillDraft::from)?.let {
                    restored[it.id] = it
                }
                "status" -> {
                    val id = record.optString("id")
                    val status = EvolutionStatus.from(record.optString("status")) ?: return@forEachLine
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
        const val MAX_NAME_CHARS = 60
        const val MAX_SUMMARY_CHARS = 300
        const val MAX_STEP_CHARS = 300
        const val MAX_STEPS = 20
        const val MAX_SKILL_ID_CHARS = 48
    }
}

internal fun String.oneLine(): String = replace(Regex("[\\r\\n\\t]+"), " ").trim()
