package io.github.mangi.eta.data.repository.catalog

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.repository.RemoteModelSyncResult

internal data class RemoteModelReconciliation(
    val models: List<Model>,
    val result: RemoteModelSyncResult,
)

/** 同一模型保留本地身份与用户覆盖；账号目录可删除旧自动目录，手工配置始终保留。删除只对应服务商本次未列出的标识。 */
internal fun reconcileRemoteModels(
    existing: List<Model>,
    fetched: List<Model>,
    adoptedModelIds: Set<String>,
    authMode: String,
    listedModelIds: Set<String> = emptySet(),
): RemoteModelReconciliation {
    val accountCatalog = ProviderAuthModes.isOAuth(authMode)
    val adopted = adoptedModelIds.mapTo(mutableSetOf()) { it.normalizedModelId() }
    val listed = listedModelIds.mapTo(mutableSetOf()) { it.normalizedModelId() }
    val remoteByKey = fetched.asSequence()
        .filter { it.modelId.isNotBlank() }
        .distinctBy { it.modelId.normalizedModelId() }
        .associateBy { it.modelId.normalizedModelId() }
    if (remoteByKey.isEmpty() && !accountCatalog) {
        return RemoteModelReconciliation(existing, RemoteModelSyncResult(applied = false))
    }
    val consumed = mutableSetOf<String>()
    val merged = buildList {
        existing.forEach { stored ->
            val key = stored.modelId.normalizedModelId()
            val remote = remoteByKey[key]
            when {
                remote != null -> {
                    consumed += key
                    // 预填进 contextWindowOverride 的旧目录/旧同步值不能覆盖供应商最新窗口。
                    val preservedUserWindow = stored.contextWindowOverride.takeUnless {
                        stored.source != ModelSource.MANUAL && it == stored.contextWindow
                    }
                    val remoteName = remote.displayName.trim().ifBlank { remote.modelId.trim() }
                    val displayName = if (remoteName == remote.modelId.trim() &&
                        stored.displayName.isNotBlank() && stored.displayName != stored.modelId
                    ) stored.displayName else remoteName
                    add(remote.copy(
                        id = stored.id,
                        modelId = remote.modelId.trim(),
                        displayName = displayName,
                        ownedBy = remote.ownedBy ?: stored.ownedBy,
                        isEnabled = stored.isEnabled,
                        isBuiltIn = stored.isBuiltIn || remote.isBuiltIn,
                        freeTier = stored.freeTier ?: remote.freeTier,
                        customHeaders = stored.customHeaders,
                        customBody = stored.customBody,
                        // 供应商/网关本次明确返回的值优先于内置库；用户手填覆盖值仍然最高优先。
                        contextWindow = remote.contextWindow ?: stored.contextWindow,
                        contextWindowOverride = preservedUserWindow,
                        maxOutputTokens = remote.maxOutputTokens ?: stored.maxOutputTokens,
                        maxOutputTokensOverride = stored.maxOutputTokensOverride,
                        inputModalities = remote.inputModalities.ifEmpty { stored.inputModalities },
                        outputModalities = remote.outputModalities.ifEmpty { stored.outputModalities },
                        attachment = remote.attachment ?: stored.attachment,
                        toolCall = remote.toolCall ?: stored.toolCall,
                        reasoning = remote.reasoning ?: stored.reasoning,
                        reasoningCapabilities = when {
                            remote.reasoning == false -> null
                            remote.reasoningCapabilities != null -> remote.reasoningCapabilities
                            else -> stored.reasoningCapabilities
                        },
                        structuredOutput = remote.structuredOutput ?: stored.structuredOutput,
                        supportsTemperature = remote.supportsTemperature ?: stored.supportsTemperature,
                        reasoningField = remote.reasoningField ?: stored.reasoningField,
                        reasoningOverride = stored.reasoningOverride,
                        reasoningCapabilitiesOverride = stored.reasoningCapabilitiesOverride,
                        apiProtocolOverride = stored.apiProtocolOverride,
                        baseUrlOverride = stored.baseUrlOverride,
                        source = if (stored.source == ModelSource.MANUAL) ModelSource.MANUAL else ModelSource.REMOTE,
                        createdAt = stored.createdAt,
                    ))
                }
                stored.source == ModelSource.MANUAL || (!accountCatalog && stored.source != ModelSource.REMOTE) ||
                    // 服务商仍列出、只是被本机的对话能力筛掉：保留原条目，不能当成"已下线"删除。
                    key in listed -> add(stored)
            }
        }
        remoteByKey.forEach { (key, remote) ->
            if (key !in consumed && key in adopted) {
                require(remote.id.isNotBlank()) {
                    AppStrings.get(
                        R.string.repo_err_remote_model_missing_local_id,
                        "远端模型缺少本地标识",
                    )
                }
                add(remote.copy(
                    modelId = remote.modelId.trim(),
                    displayName = remote.displayName.trim().ifBlank { remote.modelId.trim() },
                    isBuiltIn = false,
                    contextWindowOverride = null,
                    source = ModelSource.REMOTE,
                ))
            }
        }
    }.mapIndexed { index, model -> model.copy(sortOrder = index) }
    val existingIds = existing.mapTo(mutableSetOf()) { it.id }
    val mergedIds = merged.mapTo(mutableSetOf()) { it.id }
    return RemoteModelReconciliation(merged, RemoteModelSyncResult(
        applied = true,
        fetchedCount = remoteByKey.size,
        addedCount = merged.count { it.id !in existingIds },
        removedCount = existing.count { it.id !in mergedIds },
    ))
}

internal fun String.normalizedModelId(): String = trim().lowercase()
