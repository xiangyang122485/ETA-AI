package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger

/** 重试只包围模型请求；完整响应返回前不提交历史或执行本地工具。 */
internal class AgentModelRetry(
    private val waitBeforeRetry: (AgentRunController, Long) -> Unit = { controller, delay ->
        controller.awaitRetryDelay(delay)
    },
) {
    data class Result(val round: Int, val response: ProviderResponse, val request: ProviderRequest)

    fun complete(
        initialRound: Int,
        request: ProviderRequest,
        provider: AgentProviderClient,
        controller: AgentRunController,
        onEvent: (AgentEvent) -> Unit,
        onProviderEvent: (Int, ProviderEvent) -> Unit,
        discardAttemptReasoning: () -> Unit,
        beforeAttempt: () -> Unit = {},
        transformRequest: (ProviderRequest, Int, Int) -> ProviderRequest = { request, _, _ -> request },
    ): Result {
        var round = initialRound
        var retries = 0
        while (true) {
            controller.throwIfCancelled()
            beforeAttempt()
            var hostedToolStarted = false
            var callbackFailed = false
            try {
                val activeRequest = transformRequest(request, round, retries + 1)
                onEvent(AgentEvent.RoundStarted(round, activeRequest.messages.length()))
                val response = provider.complete(activeRequest, controller) { event ->
                    if (event is ProviderEvent.HostedToolStarted) hostedToolStarted = true
                    try {
                        onProviderEvent(round, event)
                    } catch (failure: Exception) {
                        callbackFailed = true
                        throw failure
                    }
                }
                return Result(round, response, activeRequest)
            } catch (failure: Exception) {
                controller.throwIfCancelled()
                if (callbackFailed || Thread.currentThread().isInterrupted) throw failure
                val classified = AgentModelFailure.transport(failure) ?: throw failure
                if (hostedToolStarted) throw AgentModelFailure(
                    classified.code, false, classified.message.orEmpty(), classified,
                    diagnostic = classified.diagnostic,
                )
                if (!classified.retryable) throw classified
                if (retries == MAX_RETRIES) {
                    AndroidAgentLogger.warn(
                        "Model retry exhausted: round=$round, retries=$MAX_RETRIES, code=${classified.code}",
                    )
                    throw AgentModelFailure(
                        classified.code, false,
                        "${classified.message} 已重试 $MAX_RETRIES 次仍未恢复，已保留此前完成的工具结果。",
                        classified,
                        diagnostic = classified.diagnostic,
                    )
                }
                retries += 1
                // 服务商点名要等多久就等多久（上限见 `Retry-After` 的解析）：它说 1 秒时不用白等 2 秒，
                // 说 30 秒时提前 2 秒重试只会再撞一次，三轮预算白白烧完。
                val retryAfterMs = classified.retryAfterMs
                val delayMs = when {
                    retryAfterMs != null -> retryAfterMs.coerceAtMost(MAX_DELAY_MS)
                    // 实测：池里那条被 NAT 悄悄断掉的连接 3 毫秒就报 IOException，剩下的 2 秒全是白等；
                    // 立刻重试拿到的是一条新 socket，同一轮里省掉整段退避。只放第一次，后面照常退避。
                    retries == 1 && classified.code == AgentModelFailure.CONNECTION_FAILED -> 0L
                    else -> minOf(BASE_DELAY_MS shl (retries - 1), MAX_DELAY_MS)
                }
                AndroidAgentLogger.warn(
                    "Model retry scheduled: round=$round, retries=$retries/$MAX_RETRIES, " +
                        "delay_ms=$delayMs, code=${classified.code}",
                )
                onEvent(AgentEvent.ModelRetryScheduled(round, retries, MAX_RETRIES, delayMs.toInt(), classified.code))
                waitBeforeRetry(controller, delayMs)
                controller.throwIfCancelled()
                // 展示保留失败尝试，模型上下文与最终思考摘要只接纳成功尝试。
                discardAttemptReasoning()
                round += 1
            }
        }
    }

    companion object {
        internal const val MAX_RETRIES = 8
        private const val BASE_DELAY_MS = 2_000L
        private const val MAX_DELAY_MS = 30_000L
    }
}
