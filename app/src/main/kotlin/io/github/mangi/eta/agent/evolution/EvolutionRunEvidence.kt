package io.github.mangi.eta.agent.evolution

import org.json.JSONArray
import org.json.JSONObject

internal data class EvolutionToolEvent(
    val toolName: String,
    val ok: Boolean,
    val errorCode: String?,
    val exitCode: Int?,
    val durationMillis: Long,
    /** 截断后的调用参数摘要，供复盘判断这一步在做什么；敏感键的值已被抹掉。 */
    val argumentsHint: String? = null,
    val round: Int = 0,
)

/**
 * 一次 run 的证据账：提炼轮的唯一事实来源，也是教训 evidence_refs 的校验基准。
 *
 * 只装结构化统计与截断后的用户原文，不装完整聊天记录——提炼请求的 token 成本要可控。
 */
internal data class EvolutionRunEvidence(
    val runId: String,
    val status: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long,
    val turns: Int,
    val toolEvents: List<EvolutionToolEvent>,
    val approvalWaits: Int,
    val approvalWaitMillis: Long,
    val userCorrection: String?,
    val firstUserMessage: String?,
) {
    /** 归一化失败键；同键累计 ≥2 次是「重复失败」触发的判据。 */
    fun failureKeys(): List<String> =
        toolEvents.filter { !it.ok }.map { failureKey(it) }.distinct()

    /** 本次运行允许模型引用的证据指针全集。 */
    fun evidenceIds(): Set<String> {
        val ids = linkedSetOf("run:$runId")
        toolEvents.forEach {
            ids += "tool:${it.toolName}"
            ids += "run:$runId/tool:${it.toolName}"
        }
        return ids
    }

    fun toolCallCounts(): Map<String, Int> =
        toolEvents.groupingBy { it.toolName }.eachCount()

    fun toolFailureCounts(): Map<String, Int> =
        toolEvents.filter { !it.ok }.groupingBy { it.toolName }.eachCount()

    fun durationMillis(): Long = (finishedAtMillis - startedAtMillis).coerceAtLeast(0)

    /** 提炼轮的输入；已经按契约截断，不把任意长度的用户原话喂进去。 */
    fun toPromptJson(): JSONObject {
        val failures = JSONArray()
        toolEvents.filter { !it.ok }.forEach { event ->
            failures.put(
                JSONObject()
                    .put("tool", event.toolName)
                    .put("reason", failureKey(event).substringAfterLast(':'))
                    .put("evidence_ref", "run:$runId/tool:${event.toolName}")
            )
        }
        val toolCounts = JSONObject()
        toolCallCounts().forEach { (name, count) ->
            toolCounts.put(
                name,
                JSONObject()
                    .put("calls", count)
                    .put("failures", toolFailureCounts()[name] ?: 0)
            )
        }
        val timeline = JSONArray()
        toolEvents.forEach { event ->
            timeline.put(
                JSONObject()
                    .put("round", event.round)
                    .put("tool", event.toolName)
                    .put("ok", event.ok)
                    .put("args", event.argumentsHint)
                    .put("evidence_ref", "run:$runId/tool:${event.toolName}")
            )
        }
        return JSONObject()
            .put("run_id", runId)
            .put("status", status)
            .put("duration_ms", durationMillis())
            .put("turns", turns)
            .put("timeline", timeline)
            .put("tools", toolCounts)
            .put("failures", failures)
            .put("approval_waits", approvalWaits)
            .put("approval_wait_ms", approvalWaitMillis)
            .put("user_correction", userCorrection?.take(MAX_USER_TEXT_CHARS))
            .put("first_user_message", firstUserMessage?.take(MAX_USER_TEXT_CHARS))
    }

    companion object {
        const val MAX_USER_TEXT_CHARS = 500

        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"

        /** 归一化失败键形如 `tool:terminal:exit=1`，同类失败可以跨 run 计数。 */
        fun failureKey(event: EvolutionToolEvent): String {
            val reason = event.errorCode?.takeIf { it.isNotBlank() }?.let { "error=$it" }
                ?: event.exitCode?.let { "exit=$it" }
                ?: "failed"
            return "tool:${event.toolName}:$reason"
        }
    }
}
