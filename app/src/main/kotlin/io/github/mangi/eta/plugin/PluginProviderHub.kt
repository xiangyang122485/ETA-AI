package io.github.mangi.eta.plugin

import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.WebToolsSettings
import io.github.mangi.eta.data.repository.CompactionRepository
import io.github.mangi.eta.data.repository.ConnectorCatalogRepository
import io.github.mangi.eta.data.repository.KnowledgeRepository
import io.github.mangi.eta.data.repository.MemoryArchiveRepository
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.data.repository.WebToolsSettingsRepository
import java.util.concurrent.ConcurrentHashMap

/**
 * 核心链路的插件接管中心：统一列出可选插件、当前选择与最近运行健康状态。
 * 选择仍写回各业务原有设置，业务侧回退与权限校验保持原样，避免中心成为新的单点。
 */
object PluginProviderHub {
    enum class Domain(val id: String, val titleRes: Int) {
        WEB_SEARCH("web_search", R.string.provider_hub_domain_web_search),
        WEB_FETCH("web_fetch", R.string.provider_hub_domain_web_fetch),
        TTS("tts", R.string.provider_hub_domain_tts),
        ASR("asr", R.string.provider_hub_domain_asr),
        KNOWLEDGE("knowledge", R.string.provider_hub_domain_knowledge),
        MEMORY("memory", R.string.provider_hub_domain_memory),
        CONNECTOR_CATALOG("connector_catalog", R.string.provider_hub_domain_connector_catalog),
        COMPACTION("compaction", R.string.provider_hub_domain_compaction),
    }

    data class Option(val key: String, val label: String)

    data class Health(
        val lastSuccessAt: Long? = null,
        val lastSuccessMs: Long? = null,
        val lastFailureAt: Long? = null,
        val lastFailureMs: Long? = null,
        val lastError: String? = null,
        val consecutiveFailures: Int = 0,
    )

    data class State(
        val domain: Domain,
        val selectedKey: String,
        val providers: List<Option>,
        val health: Health? = null,
    ) {
        val selectedAvailable: Boolean
            get() = selectedKey.isBlank() || providers.any { it.key == selectedKey }
    }

    private val healthByKey = ConcurrentHashMap<String, Health>()

    suspend fun snapshot(): List<State> {
        val web = runCatching { WebToolsSettingsRepository.settings() }.getOrNull() ?: WebToolsSettings()
        val speech = runCatching { SpeechSettingsRepository.settings() }.getOrNull() ?: SpeechSettings()
        val host = EtaKernel.pluginHost()
        val ttsProviders = host?.activeExtensionsWithOwner(ExtensionPoints.TTS_PROVIDERS).orEmpty().map { (ownerId, contribution) ->
            Option("$ownerId/${contribution.id}", "$ownerId · ${contribution.id}")
        }
        val entries = listOf(
            Domain.WEB_SEARCH to (web.searchPluginKey.trim() to WebSearchProviders.active().map { Option(it.key, it.label) }),
            Domain.WEB_FETCH to (web.fetchPluginKey.trim() to WebFetchProviders.active().map { Option(it.key, it.label) }),
            Domain.TTS to (speech.ttsPluginKey.trim() to ttsProviders),
            Domain.ASR to (speech.asrPluginKey.trim() to AsrProviders.active().map { Option(it.key, it.label) }),
            Domain.KNOWLEDGE to (KnowledgeRepository.parserKey() to KnowledgeParsers.active().map { Option(it.key, it.label) }),
            Domain.MEMORY to (MemoryArchiveRepository.memoryPluginKey() to MemoryProviders.active().map { Option(it.key, it.label) }),
            Domain.CONNECTOR_CATALOG to (
                ConnectorCatalogRepository.providerKey() to ConnectorCatalogProviders.active().map { Option(it.key, it.label) }
                ),
            Domain.COMPACTION to (
                CompactionRepository.providerKey().trim() to CompactionProviders.active().map { Option(it.key, it.label) }
                ),
        )
        return entries.map { (domain, pair) ->
            State(domain, pair.first, pair.second, health(domain, pair.first))
        }
    }

    suspend fun select(domain: Domain, key: String): Result<Unit> = runCatching {
        val normalized = key.trim()
        when (domain) {
            Domain.WEB_SEARCH -> {
                val current = WebToolsSettingsRepository.settings()
                WebToolsSettingsRepository.save(current.copy(searchPluginKey = normalized))
            }
            Domain.WEB_FETCH -> {
                val current = WebToolsSettingsRepository.settings()
                WebToolsSettingsRepository.save(current.copy(fetchPluginKey = normalized))
            }
            Domain.TTS -> {
                val current = SpeechSettingsRepository.settings()
                SpeechSettingsRepository.save(current.copy(ttsPluginKey = normalized))
            }
            Domain.ASR -> {
                val current = SpeechSettingsRepository.settings()
                SpeechSettingsRepository.save(current.copy(asrPluginKey = normalized))
            }
            Domain.KNOWLEDGE -> check(KnowledgeRepository.setParserKey(normalized)) { "KNOWLEDGE_PARSER_SAVE_FAILED" }
            Domain.MEMORY -> check(MemoryArchiveRepository.setMemoryPluginKey(normalized)) { "MEMORY_PLUGIN_SAVE_FAILED" }
            Domain.CONNECTOR_CATALOG -> check(ConnectorCatalogRepository.setProviderKey(normalized)) { "CONNECTOR_CATALOG_SAVE_FAILED" }
            Domain.COMPACTION -> check(CompactionRepository.setProviderKey(normalized)) { "COMPACTION_SAVE_FAILED" }
        }
    }

    internal fun recordSuccess(domain: Domain, key: String, durationMs: Long = 0L) {
        val normalized = key.trim()
        if (normalized.isEmpty()) return
        healthByKey[healthKey(domain, normalized)] = synchronized(healthByKey) {
            val previous = healthByKey[healthKey(domain, normalized)]
            Health(
                lastSuccessAt = System.currentTimeMillis(),
                lastSuccessMs = durationMs.coerceAtLeast(0L),
                lastFailureAt = previous?.lastFailureAt,
                lastFailureMs = previous?.lastFailureMs,
                lastError = previous?.lastError,
                consecutiveFailures = 0,
            )
        }
    }

    internal fun recordFailure(domain: Domain, key: String, message: String, durationMs: Long = 0L) {
        val normalized = key.trim()
        if (normalized.isEmpty()) return
        synchronized(healthByKey) {
            val previous = healthByKey[healthKey(domain, normalized)]
            healthByKey[healthKey(domain, normalized)] = Health(
                lastSuccessAt = previous?.lastSuccessAt,
                lastSuccessMs = previous?.lastSuccessMs,
                lastFailureAt = System.currentTimeMillis(),
                lastFailureMs = durationMs.coerceAtLeast(0L),
                lastError = message.trim().take(240).ifBlank { "PROVIDER_FAILED" },
                consecutiveFailures = (previous?.consecutiveFailures ?: 0) + 1,
            )
        }
    }

    fun health(domain: Domain, key: String): Health? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        return healthByKey[healthKey(domain, normalized)]
    }

    internal fun clearHealthForTest() {
        healthByKey.clear()
    }

    private fun healthKey(domain: Domain, key: String): String = "${domain.id}|$key"
}
