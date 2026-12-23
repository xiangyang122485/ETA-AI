package io.github.mangi.eta.agent.evolution

import org.json.JSONObject

/**
 * 一次 run 的证据采集器：把工具结果与运行级信号汇成 [EvolutionRunEvidence]。
 *
 * 成败/错误码/退出码一律取自工具结果 JSON 本体，不解析聊天行摘要——摘要为人文化展示，
 * 拿它当证据会把"看起来失败"当成真失败，也会把退出码丢掉。采集器本身不持有 Android 依赖，
 * 计时由调用方量好传入，便于纯 JVM 复算。
 */
internal class EvolutionEvidenceCollector(
    private val runId: String,
    private val startedAtMillis: Long,
) {
    private val lock = Any()
    private val toolEvents = mutableListOf<EvolutionToolEvent>()
    private var turns = 0
    private var approvalWaits = 0
    private var approvalWaitMillis = 0L
    private var userCorrection: String? = null
    private var firstUserMessage: String? = null

    fun firstUserMessage(text: String?) = synchronized(lock) {
        if (firstUserMessage == null) {
            firstUserMessage = text?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun roundStarted(round: Int) = synchronized(lock) {
        if (round > turns) turns = round
    }

    fun approvalWait(millis: Long) = synchronized(lock) {
        approvalWaits += 1
        approvalWaitMillis += millis.coerceAtLeast(0)
    }

    fun userCorrection(text: String?) = synchronized(lock) {
        userCorrection = text?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun recordToolResult(
        toolName: String,
        resultJson: String?,
        durationMillis: Long,
        argumentsJson: String? = null,
        round: Int = 0,
    ) = synchronized(lock) {
        val json = parseObject(resultJson)
        val ok = json?.optBoolean("ok", true) ?: true
        val errorCode = json?.optString("code")?.trim()?.takeIf { it.isNotEmpty() }
        val exitCode = json
            ?.takeIf { it.has("exit_code") && !it.isNull("exit_code") }
            ?.optInt("exit_code")
        toolEvents += EvolutionToolEvent(
            toolName = toolName,
            ok = ok,
            errorCode = errorCode,
            exitCode = exitCode,
            durationMillis = durationMillis.coerceAtLeast(0),
            argumentsHint = argumentsHint(argumentsJson),
            round = round,
        )
    }

    /** 只留理解步骤所需的最小参数面：键名保留、敏感值抹掉、整体截断。 */
    private fun argumentsHint(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val json = parseObject(raw) ?: return null
        val safe = JSONObject()
        json.keys().forEach { key ->
            if (SENSITIVE_KEYS.any { key.contains(it, ignoreCase = true) }) {
                safe.put(key, "<omitted>")
            } else {
                val value = json.opt(key)
                val text = value?.toString().orEmpty()
                safe.put(key, text.take(MAX_ARG_CHARS))
            }
        }
        return safe.toString().take(MAX_ARG_HINT_CHARS)
    }

    fun build(status: String, finishedAtMillis: Long): EvolutionRunEvidence = synchronized(lock) {
        EvolutionRunEvidence(
            runId = runId,
            status = status,
            startedAtMillis = startedAtMillis,
            finishedAtMillis = finishedAtMillis,
            turns = turns,
            toolEvents = toolEvents.toList(),
            approvalWaits = approvalWaits,
            approvalWaitMillis = approvalWaitMillis,
            userCorrection = userCorrection?.take(EvolutionRunEvidence.MAX_USER_TEXT_CHARS),
            firstUserMessage = firstUserMessage?.take(EvolutionRunEvidence.MAX_USER_TEXT_CHARS),
        )
    }

    private fun parseObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private companion object {
        const val MAX_ARG_CHARS = 80
        const val MAX_ARG_HINT_CHARS = 300
        val SENSITIVE_KEYS = listOf("password", "passwd", "token", "secret", "cookie", "authorization", "验证码")
    }
}