package io.github.mangi.eta.data.provider

import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.kernel.EtaSidecarManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把侧车 V8 中 DSH 插件通过 `ctx.llm.registerAdapter(...)` 公布的 Provider / 模型目录，
 * 同步为 Eta 的“DSH 插件模型”内置 Provider。模型目录完全动态读取，不写死插件名或版本；
 * 插件升级、重载、换模型后只需重新同步即可更新，不把插件运行时或 React 设置页搬进 APK。
 */
internal object DshSidecarModelSync {
    const val ROUTE_DELIMITER = "::"
    private const val OWNER_ID = "eta-dsh-model-catalog"
    private const val SYNC_TTL_MS = 10_000L

    private val syncMutex = Mutex()

    @Volatile
    private var lastSyncedAt: Long = 0L

    suspend fun syncIfStale() {
        if (System.currentTimeMillis() - lastSyncedAt < SYNC_TTL_MS) return
        syncNow()
    }

    suspend fun syncNow(): Int = syncMutex.withLock {
        val config = EtaSidecarManager.currentConfig()
        if (!config.enabled) return@withLock -1
        val providersJson = runCatching {
            JSONObject(EtaSidecarManager.call(OWNER_ID, "llm.providers", "{}"))
        }.getOrNull() ?: return@withLock -1

        ProviderRepository.ensureBuiltInsMerged()
        val provider = ProviderRepository.providerById(BuiltinProviders.DSH_SIDECAR_ID)
            ?: return@withLock -1
        val routes = providersJson.optJSONArray("routes")
            ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
            .orEmpty()
        if (routes.isEmpty()) {
            if (provider.models.isNotEmpty()) {
                ProviderRepository.replaceModels(provider.id, emptyList())
                ProviderRepository.repairSelection()
            }
            lastSyncedAt = System.currentTimeMillis()
            return@withLock 0
        }

        val previousByModel = provider.models.associateBy { it.modelId }
        val nextModels = mutableListOf<Model>()
        var successfulRoutes = 0
        var order = 0
        for (route in routes) {
            val params = JSONObject().put("provider", route).toString()
            val payload = runCatching {
                JSONObject(EtaSidecarManager.call(OWNER_ID, "llm.models", params))
            }.getOrNull() ?: continue
            val models = payload.optJSONArray("models") ?: continue
            successfulRoutes += 1
            for (index in 0 until models.length()) {
                val item = models.optJSONObject(index) ?: continue
                val remoteId = item.optString("id").takeIf(String::isNotBlank) ?: continue
                val encodedId = "$route$ROUTE_DELIMITER$remoteId"
                val prior = previousByModel[encodedId]
                val displayName = item.optString("name").takeIf(String::isNotBlank) ?: remoteId
                val modalities = item.optJSONArray("inputModalities")
                    ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf(Model.TEXT_MODALITY)
                val contextWindow = firstPositiveInt(item, "contextWindow")
                    ?: item.optJSONObject("context")?.let { firstPositiveInt(it, "contextWindow") }
                val maxOutput = firstPositiveInt(item, "maxOutput", "maxTokens", "defaultMaxTokens")
                val hasReasoning = item.optBoolean("reasoning", false) ||
                    (item.optJSONArray("efforts")?.length() ?: 0) > 0 ||
                    item.has("effortDefault")
                val efforts = parseReasoningCapabilities(item)
                nextModels += Model(
                    id = "dsh:$route:$remoteId",
                    modelId = encodedId,
                    displayName = displayName,
                    ownedBy = route,
                    isEnabled = prior?.isEnabled ?: true,
                    isBuiltIn = false,
                    sortOrder = order++,
                    contextWindow = contextWindow,
                    maxOutputTokens = maxOutput,
                    inputModalities = modalities,
                    outputModalities = listOf(Model.TEXT_MODALITY),
                    attachment = modalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) },
                    toolCall = true,
                    reasoning = hasReasoning,
                    reasoningCapabilities = efforts,
                    structuredOutput = false,
                    supportsTemperature = true,
                    source = ModelSource.CATALOG,
                    createdAt = prior?.createdAt ?: System.currentTimeMillis(),
                )
            }
        }
        if (successfulRoutes == 0) return@withLock -1
        if (provider.models != nextModels) {
            ProviderRepository.replaceModels(provider.id, nextModels)
            ProviderRepository.repairSelection()
        }
        lastSyncedAt = System.currentTimeMillis()
        nextModels.size
    }

    private fun parseReasoningCapabilities(item: JSONObject): ModelReasoningCapabilities? {
        val raw = item.optJSONArray("efforts") ?: return null
        val supported = mutableListOf<ReasoningEffort>()
        var canDisable = false
        for (index in 0 until raw.length()) {
            val effort = parseEffort(raw.optString(index)) ?: continue
            if (effort == ReasoningEffort.OFF) {
                canDisable = true
            } else if (effort != ReasoningEffort.DEFAULT && effort !in supported) {
                supported.add(effort)
            }
        }
        val defaultEffort = parseEffort(item.optString("effortDefault"))
        if (supported.isEmpty() && !canDisable && defaultEffort == null) return null
        return ModelReasoningCapabilities(
            supportedEfforts = supported,
            defaultEffort = defaultEffort,
            defaultEnabled = defaultEffort?.enablesReasoning,
            canDisable = canDisable,
            mandatory = false,
        )
    }

    private fun parseEffort(raw: String): ReasoningEffort? {
        val normalized = raw.trim().lowercase()
        if (normalized == "disabled") return ReasoningEffort.OFF
        return ReasoningEffort.fromWireValue(normalized)
    }

    private fun firstPositiveInt(obj: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val value = when (val raw = obj.opt(key)) {
                is Number -> raw.toInt()
                is String -> raw.toIntOrNull()
                else -> null
            }
            if (value != null && value > 0) return value
        }
        return null
    }
}
