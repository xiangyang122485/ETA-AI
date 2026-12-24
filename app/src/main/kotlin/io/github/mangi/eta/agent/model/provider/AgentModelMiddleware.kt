package io.github.mangi.eta.agent.model.provider

/**
 * 模型调用的中间件钩子。
 *
 * 由宿主执行器注入，AgentLoop 不直接依赖插件内核；beforeRequest 每次尝试前执行，
 * afterResponse 在收到完整响应后、写入历史或执行工具前执行。
 */
internal class AgentModelMiddleware(
    val beforeRequest: (ProviderRequest, round: Int, attempt: Int) -> ProviderRequest = { request, _, _ -> request },
    val afterResponse: (ProviderRequest, ProviderResponse, round: Int) -> ProviderResponse = { _, response, _ -> response },
)
