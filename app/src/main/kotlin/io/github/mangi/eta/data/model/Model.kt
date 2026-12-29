package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

@Serializable
data class Model(
    val id: String,
    val modelId: String,
    val displayName: String,
    val ownedBy: String? = null,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    /** null 表示按模型 id 猜（:free/-free 结尾），true/false 是用户在编辑页明确指定的。 */
    val freeTier: Boolean? = null,
    val sortOrder: Int = 0,
    val contextWindow: Int? = null,
    val contextWindowOverride: Int? = null,
    val maxOutputTokens: Int? = null,
    val maxOutputTokensOverride: Int? = null,
    val inputModalities: List<String> = listOf(TEXT_MODALITY),
    val outputModalities: List<String> = listOf(TEXT_MODALITY),
    val attachment: Boolean? = null,
    val toolCall: Boolean? = null,
    val reasoning: Boolean? = null,
    val reasoningCapabilities: ModelReasoningCapabilities? = null,
    val reasoningOverride: Boolean? = null,
    val reasoningCapabilitiesOverride: ModelReasoningCapabilities? = null,
    val structuredOutput: Boolean? = null,
    val supportsTemperature: Boolean? = null,
    val reasoningField: String? = null,
    val apiProtocolOverride: String? = null,
    val baseUrlOverride: String? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val source: ModelSource = ModelSource.MANUAL,
    val createdAt: Long = System.currentTimeMillis()
) {
    /** 用户明确填写的优先；其次是供应商/网关返回值；再其次是全局模型库；最后才是旧版粗粒度兜底。 */
    val effectiveContextWindow: Int?
        get() = contextWindowOverride
            ?: contextWindow
            ?: ModelMetadataCatalog.resolve(modelId)?.contextWindow
            ?: ModelContextWindows.guess(modelId)

    val effectiveMaxOutputTokens: Int?
        get() = maxOutputTokensOverride
            ?: maxOutputTokens
            ?: ModelMetadataCatalog.resolve(modelId)?.maxOutputTokens

    val effectiveReasoning: Boolean?
        get() = reasoningOverride
            ?: reasoning
            ?: ModelMetadataCatalog.resolve(modelId)?.reasoning

    val effectiveReasoningCapabilities: ModelReasoningCapabilities?
        get() = when (reasoningOverride) {
            false -> null
            true -> reasoningCapabilitiesOverride ?: reasoningCapabilities ?: ModelReasoningCapabilities()
            null -> reasoningCapabilities
        }

    val supportsVision: Boolean
        get() = when {
            attachment == true -> true
            attachment == false -> false
            inputModalities.any { it.equals(IMAGE_MODALITY, ignoreCase = true) } -> true
            // 远端/官方目录明确只返回文本模态时，不能被全局数据库反向改成支持识图。
            (source == ModelSource.REMOTE || source == ModelSource.CATALOG) && inputModalities.isNotEmpty() -> false
            else -> ModelMetadataCatalog.resolve(modelId)?.let { metadata ->
                metadata.attachment == true ||
                    metadata.inputModalities.any { it.equals(IMAGE_MODALITY, ignoreCase = true) }
            } ?: false
        }

    /**
     * 权威元数据明确不支持视觉输入时返回 `true`：
     * - 远端/供应商显式标记 `attachment = false` 或只给出文本模态；
     * - 官方目录/全局模型库明确是纯文本模型；
     * 完全未知的模型仍默认放行图片。
     */
    val isKnownTextOnly: Boolean
        get() = attachment == false ||
            ((source == ModelSource.REMOTE || source == ModelSource.CATALOG) &&
                inputModalities.isNotEmpty() && !supportsVision) ||
            (source == ModelSource.CATALOG && !supportsVision) ||
            (attachment == null && ModelMetadataCatalog.resolve(modelId)?.attachment == false)

    val supportsTools: Boolean
        get() = toolCall == true || (toolCall == null && ModelMetadataCatalog.resolve(modelId)?.toolCall == true)

    val supportsReasoning: Boolean
        get() = effectiveReasoning == true

    internal val effectiveApiProtocolOverride: ApiProtocol?
        get() = ApiProtocol.normalizeOverride(apiProtocolOverride)

    val normalizedBaseUrlOverride: String?
        get() = baseUrlOverride?.trim()?.takeIf(String::isNotBlank)

    val normalizedReasoningField: String?
        get() = reasoningField?.trim()?.lowercase()?.takeIf { it in KNOWN_REASONING_FIELDS }

    companion object {
        const val TEXT_MODALITY = "text"
        const val IMAGE_MODALITY = "image"
        val KNOWN_REASONING_FIELDS: Set<String> = setOf(
            "reasoning_content",
            "reasoning",
            "reasoning_text",
            "reasoning_details",
        )
    }
}

@Serializable
enum class ModelSource {
    MANUAL,
    REMOTE,
    CATALOG,
}

/** 目录里只有这两种 id 后缀能证明是免费条目，不做价格猜测。 */
internal fun String.isFreeModelId(): Boolean {
    val normalized = lowercase()
    return normalized.endsWith(":free") || normalized.endsWith("-free")
}
