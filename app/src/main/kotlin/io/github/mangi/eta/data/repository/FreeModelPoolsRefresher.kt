package io.github.mangi.eta.data.repository

import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.repository.catalog.RemoteModelFetcher

/**
 * 免费池名单随上游变动；启动时按 provider 各自节流对齐，失败不写时间戳，
 * 下次进入应用自然重试。
 */
internal object FreeModelPoolsRefresher {
    private const val KEYLESS_INTERVAL_MS = 12 * 60 * 60 * 1000L

    suspend fun refreshIfStale() {
        refreshPool(BuiltinProviders.KILO_ID, KEYLESS_INTERVAL_MS)
        refreshPool(BuiltinProviders.POLLINATIONS_ID, KEYLESS_INTERVAL_MS)
    }

    private suspend fun refreshPool(providerId: String, intervalMs: Long) {
        val provider = ProviderRepository.providerById(providerId) ?: return
        if (!provider.isEnabled) return
        val now = System.currentTimeMillis()
        if (now - SettingsDataStore.freePoolSyncedAt(providerId) < intervalMs) return
        val catalog = RemoteModelFetcher.fetchCatalog(provider).getOrElse { failure ->
            AndroidAgentLogger.warn(
                "Free catalog refresh failed: provider=$providerId type=${failure.javaClass.simpleName}"
            )
            return
        }
        if (catalog.models.isEmpty()) return
        val applied = runCatching { ModelRepository.syncRemoteCatalog(catalog) }
        if (applied.isFailure) {
            AndroidAgentLogger.warn(
                "Free catalog apply failed: provider=$providerId type=${applied.exceptionOrNull()?.javaClass?.simpleName}"
            )
            return
        }
        SettingsDataStore.setFreePoolSyncedAt(providerId, now)
    }
}
