package io.github.mangi.eta.plugin


/**
 * 外部插件可接管的网页搜索服务。
 *
 * 这不是给模型多包一层工具：宿主把核心 `web_search` 的搜索出口路由到所选插件，
 * 插件失败、停用或崩溃时由宿主回退到已配置的内置搜索。
 */
internal data class PluginWebSearchRequest(
    val query: String,
    val maxResults: Int,
)

internal data class PluginWebSearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val summary: String? = null,
    val siteName: String? = null,
    val date: String? = null,
    val authority: Int? = null,
    val rerankScore: Double? = null,
)

internal fun interface PluginWebSearchProvider {
    fun search(request: PluginWebSearchRequest, isCancelled: () -> Boolean): List<PluginWebSearchResult>
}

internal data class WebSearchProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginWebSearchProvider,
) {
    init {
        require(ID.matches(id)) { "web search provider id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none(Char::isISOControl)) {
            "web search provider name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

internal data class ActiveWebSearchProvider(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object WebSearchProviders {
    internal fun active(): List<ActiveWebSearchProvider> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.WEB_SEARCH_PROVIDERS).map { (ownerId, contribution) ->
            ActiveWebSearchProvider(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, WebSearchProviderContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.WEB_SEARCH_PROVIDERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}