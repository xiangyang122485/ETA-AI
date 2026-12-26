package io.github.mangi.eta.plugin

/** 外部插件生成上下文摘要时收到的有界输入。 */
data class PluginCompactionRequest(
    val transcript: String,
    val previousSummary: String = "",
    val targetChars: Int = 20_000,
    val roleplay: Boolean = false,
)

data class PluginCompactionResult(
    val summary: String,
)

fun interface PluginCompactionProvider {
    fun summarize(request: PluginCompactionRequest, isCancelled: () -> Boolean): PluginCompactionResult
}

data class CompactionProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginCompactionProvider,
) {
    init {
        require(ID.matches(id)) { "compaction provider id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none { it.isISOControl() }) {
            "compaction provider name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

data class EtapCompactionProviderDefinition(
    val id: String,
    val name: String,
    val script: String,
)

interface EtapCompactionProviderRegistrar {
    fun register(definition: EtapCompactionProviderDefinition)
}

data class ActiveCompactionProvider(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object CompactionProviders {
    internal fun active(): List<ActiveCompactionProvider> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.COMPACTION_PROVIDERS).map { (ownerId, contribution) ->
            ActiveCompactionProvider(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, CompactionProviderContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.COMPACTION_PROVIDERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}
