package io.github.mangi.eta.plugin

/**
 * 外部插件可接管核心档案记忆工具（memory_remember / memory_recall / memory_forget）。
 * 宿主把工具动作与原始参数交给所选插件，插件返回完整的工具结果对象；失败、停用或卸载时
 * 自动回退到内置本地档案存储，避免记忆工具不可用。
 */
internal fun interface PluginMemoryProvider {
    fun execute(action: String, argumentsJson: String, isCancelled: () -> Boolean): String
}

internal data class MemoryProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginMemoryProvider,
) {
    init {
        require(ID.matches(id)) { "memory provider id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none(Char::isISOControl)) {
            "memory provider name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

internal data class ActiveMemoryProvider(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object MemoryProviders {
    internal fun active(): List<ActiveMemoryProvider> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.MEMORY_PROVIDERS).map { (ownerId, contribution) ->
            ActiveMemoryProvider(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, MemoryProviderContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.MEMORY_PROVIDERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}
