package io.github.mangi.eta.plugin

/**
 * 外部插件可接管的网页读取服务。
 *
 * 宿主把核心 `fetch_url` 的远程正文抽取路由到所选插件；插件失败、停用或不可用时，
 * 自动回退到已配置的 DeepSeek / 自定义读取或本地抓取。
 */
internal data class PluginWebFetchRequest(
    val url: String,
    val maxChars: Int = 200_000,
)

internal data class PluginWebFetchResult(
    val finalUrl: String,
    val title: String? = null,
    val content: String,
    val contentType: String,
    val truncated: Boolean = false,
)

internal fun interface PluginWebFetchProvider {
    fun fetch(request: PluginWebFetchRequest, isCancelled: () -> Boolean): PluginWebFetchResult
}

internal data class WebFetchProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginWebFetchProvider,
) {
    init {
        require(ID.matches(id)) { "web fetch provider id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none(Char::isISOControl)) {
            "web fetch provider name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

internal data class ActiveWebFetchProvider(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object WebFetchProviders {
    internal fun active(): List<ActiveWebFetchProvider> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.WEB_FETCH_PROVIDERS).map { (ownerId, contribution) ->
            ActiveWebFetchProvider(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, WebFetchProviderContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.WEB_FETCH_PROVIDERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}
