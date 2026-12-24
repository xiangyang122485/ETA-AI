package io.github.mangi.eta.kernel

import org.json.JSONObject

/** Agent 中间件阶段 payload 的统一构造与裁剪，避免超大请求/结果触碰 512 KB 上限。 */
object EtaMiddlewarePayloads {
    const val MAX_EMBEDDED_TEXT_CHARS: Int = 8_000

    fun beforeRun(
        runId: String,
        sessionId: String,
        operation: String,
        prompt: String,
    ): String = JSONObject()
        .put("runId", runId)
        .put("sessionId", sessionId)
        .put("operation", operation)
        .put("prompt", clip(prompt))
        .toString()

    fun afterRun(
        runId: String,
        ok: Boolean,
        error: String?,
        contentChars: Int,
        rounds: Int? = null,
    ): String = JSONObject()
        .put("runId", runId)
        .put("ok", ok)
        .put("error", clip(error.orEmpty()))
        .put("contentChars", contentChars)
        .apply { rounds?.let { put("rounds", it) } }
        .toString()

    fun beforeTool(
        runId: String,
        round: Int,
        toolName: String,
        argumentsJson: String,
    ): String {
        val payload = JSONObject()
            .put("runId", runId)
            .put("round", round)
            .put("tool", toolName)
        embedArguments(payload, argumentsJson)
        return payload.toString()
    }

    fun afterTool(
        runId: String,
        round: Int,
        toolName: String,
        argumentsJson: String,
        resultContent: String,
    ): String {
        val payload = JSONObject()
            .put("runId", runId)
            .put("round", round)
            .put("tool", toolName)
            .put("resultPreview", clip(resultContent))
            .put("resultChars", resultContent.length)
        embedArguments(payload, argumentsJson)
        return payload.toString()
    }

    fun beforeModel(
        runId: String,
        round: Int,
        attempt: Int,
        model: String,
        provider: String,
        purpose: String,
        messageCount: Int,
        toolCount: Int,
    ): String = JSONObject()
        .put("runId", runId)
        .put("round", round)
        .put("attempt", attempt)
        .put("model", model)
        .put("provider", provider)
        .put("purpose", purpose)
        .put("messageCount", messageCount)
        .put("toolCount", toolCount)
        .toString()

    fun afterModel(
        runId: String,
        round: Int,
        stopReason: String,
        content: String,
        hasToolCalls: Boolean,
    ): String = JSONObject()
        .put("runId", runId)
        .put("round", round)
        .put("stopReason", stopReason)
        .put("content", clip(content))
        .put("hasToolCalls", hasToolCalls)
        .toString()

    private fun embedArguments(payload: JSONObject, argumentsJson: String) {
        val parsed = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
        if (parsed != null && argumentsJson.length <= MAX_EMBEDDED_TEXT_CHARS * 4) {
            payload.put("arguments", parsed)
        } else {
            payload.put("argumentsPreview", clip(argumentsJson))
        }
    }

    private fun clip(text: String): String =
        if (text.length <= MAX_EMBEDDED_TEXT_CHARS) text
        else text.take(MAX_EMBEDDED_TEXT_CHARS) + "…[truncated]"
}

/** 中间件在 BEFORE_RUN / AFTER_RUN 阶段主动拒绝本次 run。 */
class EtaMiddlewareDeniedException(val code: String, message: String) : RuntimeException(message)
