package io.github.mangi.eta.agent.runtime

import android.os.SystemClock
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

/**
 * 记录首请求关键边界，区分本地准备、网络握手和模型首 Token 延迟。
 *
 * 这几行抬到 info 而不是留成 debug：info 才会同时落进诊断文件，而这台机器上 logcat 按 UID 限流，
 * 关键时刻整段会被挤掉——他要判断"这三四秒到底花在哪"只能靠那份文件。一次运行只写三四行，不在热路径上。
 */
internal class AgentRunTiming(
    private val logger: AgentLogger,
) {
    private val runStartedAt = SystemClock.elapsedRealtime()
    private val requestStartedAt = mutableMapOf<Int, Long>()
    private val responseStartedAt = mutableMapOf<Int, Long>()
    private val firstDeltaRounds = mutableSetOf<Int>()
    private val firstDeltaAt = mutableMapOf<Int, Long>()
    private val toolStartedAt = mutableMapOf<String, Long>()
    private var messageCount = -1

    fun preparationFinished(skillCount: Int) {
        logger.info(
            "Agent runtime preparation finished: elapsed_ms=${elapsedSince(runStartedAt)}, " +
                "skills=$skillCount",
        )
    }

    /** 准备阶段的分步边界：准备整体变慢时靠这几行判断卡在建屏、MCP、技能还是内存。 */
    fun mark(label: String) {
        logger.info("Agent runtime stage: label=$label, elapsed_ms=${elapsedSince(runStartedAt)}")
    }

    fun accept(event: AgentEvent) {
        when (event) {
            is AgentEvent.RoundStarted -> {
                messageCount = event.messageCount
            }

            is AgentEvent.ProviderRequestStarted -> {
                requestStartedAt[event.round] = SystemClock.elapsedRealtime()
                logger.info(
                    "Agent provider request started: round=${event.round}, " +
                        "run_elapsed_ms=${elapsedSince(runStartedAt)}, messages=$messageCount",
                )
            }

            is AgentEvent.ProviderResponseStarted -> {
                responseStartedAt[event.round] = SystemClock.elapsedRealtime()
                logger.info(
                    "Agent provider response headers received: round=${event.round}, " +
                        "http_code=${event.httpCode}, " +
                        "request_elapsed_ms=${elapsedSince(requestStartedAt[event.round])}",
                )
            }

            is AgentEvent.AssistantBlockDelta -> {
                if (firstDeltaRounds.add(event.round)) {
                    firstDeltaAt[event.round] = SystemClock.elapsedRealtime()
                    logger.info(
                        "Agent provider first delta received: round=${event.round}, " +
                            "request_elapsed_ms=${elapsedSince(requestStartedAt[event.round])}, " +
                            "headers_elapsed_ms=${elapsedSince(responseStartedAt[event.round])}",
                    )
                }
            }

            is AgentEvent.AssistantReceived -> {
                logger.info(
                    "Agent provider assistant received: round=${event.round}, " +
                        "request_elapsed_ms=${elapsedSince(requestStartedAt[event.round])}, " +
                        "first_delta_elapsed_ms=${elapsedSince(firstDeltaAt[event.round])}, " +
                        "content_chars=${event.contentChars}, reasoning_chars=${event.reasoningContent.length}, " +
                        "tools=${event.toolNames.size}",
                )
            }

            is AgentEvent.ToolStarted -> {
                toolStartedAt[event.toolCallId] = SystemClock.elapsedRealtime()
            }

            is AgentEvent.ToolFinished -> {
                // 只写成败标记，不写摘要正文：摘要里可能带终端输出、搜索词或页面标题。
                // 没有这个标记时，装机验收只能拿摘要长度去反推"成功还是效果未确认"，那是猜。
                // 摘要长度和交给模型的那份结果是两个数：真机上出现过摘要 27 字、模型实际读到 10 万字，
                // 混成一个字段会把"分页没读完"读成"工具没输出"。
                logger.info(
                    "Agent tool finished: round=${event.round}, name=${event.name}, " +
                        "elapsed_ms=${elapsedSince(toolStartedAt.remove(event.toolCallId))}, " +
                        "success=${if (event.success == null) "unknown" else event.success}, " +
                        "summary_chars=${event.resultSummary.length}, " +
                        "payload_chars=${event.resultChars ?: "unknown"}, " +
                        "images=${event.imageCount}, " +
                        "image_bytes=${event.imageBytes}",
                )
            }

            is AgentEvent.ModelRetryScheduled -> {
                logger.info(
                    "Agent provider retry scheduled: round=${event.round}, " +
                        "attempt=${event.attempt}/${event.maxAttempts}, " +
                        "delay_ms=${event.delayMs}, code=${event.reasonCode}",
                )
            }

            is AgentEvent.ContextCompaction -> {
                logger.info(
                    "Agent context compaction: phase=${event.phase}, " +
                        "run_elapsed_ms=${elapsedSince(runStartedAt)}, " +
                        "tokens_before=${event.tokensBefore}, tokens_after=${event.tokensAfter}, " +
                        "code=${event.reasonCode}",
                )
            }

            is AgentEvent.UsageReceived -> {
                // 上下文大小只有在用量回执里才有；把它和下一轮的首字耗时排在一起，才能看出"越聊越慢"是不是真的。
                logger.info(
                    "Agent provider usage: round=${event.round}, " +
                        "context_tokens=${event.usage.contextTokens}, in=${event.usage.inputTokens}, " +
                        "out=${event.usage.outputTokens}, reasoning=${event.usage.reasoningTokens}, " +
                        "cached=${event.usage.cachedTokens}",
                )
            }

            is AgentEvent.RunFinished -> {
                logger.info(
                    "Agent run finished: round=${event.round}, " +
                        "run_elapsed_ms=${elapsedSince(runStartedAt)}, content_chars=${event.contentChars}",
                )
            }

            is AgentEvent.RunFailed -> {
                logger.info(
                    "Agent run failed: run_elapsed_ms=${elapsedSince(runStartedAt)}, " +
                        "reason_chars=${event.reason.length}",
                )
            }

            else -> Unit
        }
    }

    private fun elapsedSince(startedAt: Long?): Long =
        startedAt?.let { SystemClock.elapsedRealtime() - it } ?: -1L
}
