package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository
internal object McpServerManager {
    // legacy/SSE 服务器不给目录 TTL；不给个默认值的话 toolsExpireAt 永远是 null，
    // 首次同步之后就再也不会刷新，服务端新增或改名的工具永远看不到。
    private const val DEFAULT_TOOLS_TTL_MS = 24 * 60 * 60 * 1000L

    fun discover(
        server: McpServerSetting,
        bearerToken: String?,
        environment: Map<String, String> = emptyMap(),
        customHeaders: Map<String, String> = emptyMap(),
        urlKeyValue: String? = null,
        followRedirects: Boolean = true,
        controller: AgentRunController? = null,
    ): McpServerSetting {
        val resolvedUrlKey = urlKeyValue ?: if (
            !server.isStdio &&
            server.authorizationType == McpAuthorizationType.URL_KEY &&
            server.id.isNotBlank()
        ) {
            McpServerRepository.urlKey(server.id)
        } else {
            null
        }
        val client = McpClientFactory.open(
            server = server,
            bearerToken = bearerToken,
            environment = environment,
            customHeaders = customHeaders,
            tokenRefresher = if (server.authorizationType == McpAuthorizationType.OAUTH2) {
                { rejected -> McpServerRepository.freshOAuthToken(server.id, rejected) }
            } else {
                null
            },
            urlKeyValue = resolvedUrlKey,
            followRedirects = followRedirects,
        )
        val cancellationBinding = controller?.register { client.close() }
        try {
            // 与官方一致：不加额外的总时限，只依赖各传输自己的请求超时。
            controller?.throwIfCancelled()
            val discovery = client.discoverTools()
            controller?.throwIfCancelled()
            val availableNames = discovery.tools.mapTo(mutableSetOf()) { it.name }
            val refreshedAt = System.currentTimeMillis()
            return server.copy(
                tools = discovery.tools,
                enabledToolNames = enabledToolNamesAfterDiscovery(
                    previousEnabled = server.enabledToolNames,
                    previousAvailable = server.tools.mapTo(mutableSetOf()) { it.name },
                    firstDiscovery = server.tools.isEmpty(),
                    available = availableNames,
                ),
                lastRefreshedAt = refreshedAt,
                lastProtocolVersion = discovery.protocolVersion,
                serverInstructions = discovery.instructions,
                toolsExpireAt = (discovery.cacheTtlMs ?: DEFAULT_TOOLS_TTL_MS).let { ttl ->
                    if (ttl > Long.MAX_VALUE - refreshedAt) Long.MAX_VALUE else refreshedAt + ttl
                },
                // 这一次连上了，旧失败原因就不再成立；留着会让设置页一直报过期的错。
                lastSyncError = null,
                lastSyncErrorAt = null,
            )
        } finally {
            cancellationBinding?.close()
            runCatching { client.close() }
        }
    }

    suspend fun refresh(serverId: String): McpServerSetting {
        val server = requireNotNull(McpServerRepository.serverById(serverId)) {
            AppStrings.get(R.string.mcp_err_server_not_found, "MCP 服务器不存在")
        }
        val refreshed = try {
            discover(
                server,
                McpServerRepository.connectToken(server),
                McpServerRepository.environment(serverId),
                if (server.isStdio) emptyMap() else McpServerRepository.headers(serverId),
            )
        } catch (failure: Throwable) {
            runCatching {
                McpServerRepository.recordSyncFailure(serverId, syncFailureSummary(failure))
            }
            throw failure
        }
        // 同步可能跑几十秒：这期间用户可能改过工具开关或别的字段，
        // 用最新一行重新算启用集合，不拿开始同步时的快照盖掉。
        val latest = McpServerRepository.serverById(serverId) ?: server
        val merged = refreshed.copy(
            enabledToolNames = enabledToolNamesAfterDiscovery(
                previousEnabled = latest.enabledToolNames,
                previousAvailable = latest.tools.mapTo(mutableSetOf()) { it.name },
                firstDiscovery = latest.tools.isEmpty(),
                available = refreshed.tools.mapTo(mutableSetOf()) { it.name },
            ),
        )
        McpServerRepository.updateDiscovery(merged)
        return merged
    }

    /**
     * 新建服务器第一次发现目录时，默认把全部工具打开。
     *
     * 之前这里无条件求交，新服务器的启用集合本来就是空集，求完还是空集：用户看到"已添加，发现 N 个工具"，
     * 而 Agent 侧一个工具都拿不到。刷新已有服务器时仍按用户的选择求交。
     */
    internal fun enabledToolNamesAfterDiscovery(
        previousEnabled: Set<String>,
        firstDiscovery: Boolean,
        available: Set<String>,
        previousAvailable: Set<String> = emptySet(),
    ): Set<String> = when {
        firstDiscovery -> available
        // 上次是全开状态（例如目录曾被截断、或服务器新增了工具）：新出现的工具也默认打开，
        // 否则用户只会看到"已连接 136 个工具，启用 128 个"，还找不到刚缺的那几个。
        previousAvailable.isNotEmpty() && previousEnabled.containsAll(previousAvailable) -> available
        else -> previousEnabled.intersect(available)
    }

    /** 给用户看的一句话原因：不带堆栈，太长的交给仓库统一截断。 */
    internal fun syncFailureSummary(failure: Throwable): String =
        failure.message?.trim().orEmpty().ifBlank { failure.javaClass.simpleName }
}
