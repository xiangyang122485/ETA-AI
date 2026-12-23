package io.github.mangi.eta.agent.evolution

import java.io.File
import org.json.JSONObject

/**
 * 教训库：追加式 JSONL，一行一条 remember/status 记录。
 *
 * 与档案记忆分开存：教训要带 confidence/hits/evidence_refs/status，档案条目装不下；
 * 混进用户记忆正文也会让「记了多少」和「注入了多少」重新耦合。
 */
internal class EvolutionLessonStore(
    private val file: File,
) {
    private val lock = Any()
    private val lessons: LinkedHashMap<String, EvolutionLesson> = replay()

    fun all(): List<EvolutionLesson> = synchronized(lock) {
        lessons.values.sortedByDescending { it.lastSeenMillis }
    }

    fun active(): List<EvolutionLesson> = synchronized(lock) {
        lessons.values.filter { it.status == EvolutionStatus.Active }
            .sortedByDescending { it.lastSeenMillis }
    }

    fun get(id: String): EvolutionLesson? = synchronized(lock) { lessons[id] }

    fun remember(candidate: EvolutionLesson): EvolutionLesson = synchronized(lock) {
        require(candidate.evidenceRefs.isNotEmpty()) { "lesson evidence_refs is empty" }
        val existing = lessons.values.firstOrNull {
            it.status != EvolutionStatus.Revoked && it.normalizedKey() == candidate.normalizedKey()
        }
        val merged = existing?.mergedWith(candidate) ?: candidate
        append(JSONObject().put("op", "remember").put("lesson", merged.toJson()))
        lessons[merged.id] = merged
        merged
    }

    fun activate(id: String): EvolutionLesson? = setStatus(id, EvolutionStatus.Active)

    fun suspend(id: String): EvolutionLesson? = setStatus(id, EvolutionStatus.Suspended)

    fun revoke(id: String): EvolutionLesson? = setStatus(id, EvolutionStatus.Revoked)

    private fun setStatus(id: String, status: EvolutionStatus): EvolutionLesson? = synchronized(lock) {
        val current = lessons[id] ?: return null
        val updated = current.copy(status = status)
        append(JSONObject().put("op", "status").put("id", id).put("status", status.wire))
        lessons[id] = updated
        updated
    }

    private fun replay(): LinkedHashMap<String, EvolutionLesson> {
        val restored = LinkedHashMap<String, EvolutionLesson>()
        if (!file.exists()) return restored
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val record = try {
                JSONObject(line)
            } catch (_: Exception) {
                return@forEachLine
            }
            when (record.optString("op")) {
                "remember" -> record.optJSONObject("lesson")?.let(EvolutionLesson::from)?.let {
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
}
