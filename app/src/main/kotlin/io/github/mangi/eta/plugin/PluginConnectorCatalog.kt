package io.github.mangi.eta.plugin

/** 外部插件返回的一份连接器目录；宿主会按内置规则校验并接管目录展示。 */
fun interface PluginConnectorCatalogProvider {
    fun load(isCancelled: () -> Boolean): List<ConnectorCatalogContribution>
}

data class ConnectorCatalogProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginConnectorCatalogProvider,
) {
    init {
        require(id.matches(Regex("^[a-z][a-z0-9._-]{1,63}$"))) { "invalid connector catalog provider id: $id" }
        require(name.isNotBlank() && name.length <= 48 && name.none { it.isISOControl() }) {
            "invalid connector catalog provider name"
        }
    }
}

data class EtapConnectorCatalogProviderDefinition(
    val id: String,
    val name: String,
    val script: String,
)

interface EtapConnectorCatalogProviderRegistrar {
    fun register(definition: EtapConnectorCatalogProviderDefinition)
}

/** 已激活的目录提供者，key 使用 owner/id 以便多个插件共存。 */
object ConnectorCatalogProviders {
    data class Binding(
        val key: String,
        val ownerId: String,
        val id: String,
        val name: String,
        val label: String,
        val provider: PluginConnectorCatalogProvider,
    )

    fun active(): List<Binding> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.extensionsWithOwner(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS).map { (ownerId, contribution) ->
            Binding(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                id = contribution.id,
                name = contribution.name,
                label = "$ownerId · ${contribution.name}",
                provider = contribution.provider,
            )
        }
    }

    fun find(key: String): Binding? = active().firstOrNull { it.key == key }
}
