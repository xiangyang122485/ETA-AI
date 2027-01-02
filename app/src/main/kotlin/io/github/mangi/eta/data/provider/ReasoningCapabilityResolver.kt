package io.github.mangi.eta.data.provider

import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelMetadataCatalog
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ReasoningEffort

internal object ReasoningCapabilityResolver {
    private val lowToMax = listOf(
        ReasoningEffort.LOW,
        ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH,
        ReasoningEffort.XHIGH,
        ReasoningEffort.MAX,
    )
    private val lowToXHigh = listOf(
        ReasoningEffort.LOW,
        ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH,
        ReasoningEffort.XHIGH,
    )

    fun resolve(
        sourceType: String,
        model: Model,
        inferExactCatalogModel: Boolean = false,
    ): ModelReasoningCapabilities? {
        // 用户手动关闭，或供应商/网关明确声明不支持思考时，直接关闭。
        val explicitReasoning = model.reasoningOverride ?: model.reasoning
        if (explicitReasoning == false) return null

        // 1) 用户手动设置 / 供应商、网关显式返回的思考能力，优先级最高。
        val explicit = when (model.reasoningOverride) {
            false -> null
            true -> model.reasoningCapabilitiesOverride ?: model.reasoningCapabilities
            null -> model.reasoningCapabilities
        }
        if (explicit != null) return explicit

        // 2) 厂商协议/内置官方目录的精确能力（优先于全局数据库的粗略推断）。
        val providerCapabilities = catalogCapabilities(sourceType, model.modelId)
            ?: familyCapabilities(sourceType, model.modelId)
        if (providerCapabilities != null) return providerCapabilities

        // 3) 全局模型元数据数据库（按模型 id 家族/别名匹配，兼容网关前缀与改名）。
        val metadataCapabilities = ModelMetadataCatalog.reasoningCapabilities(model.modelId)
        if (metadataCapabilities != null) return metadataCapabilities

        // 4) 明确标记支持思考但无更细信息时给通用档位，避免只能开/关却没有档位可选。
        if (model.effectiveReasoning == true) {
            return ModelMetadataCatalog.defaultReasoningCapabilities()
        }

        return if (inferExactCatalogModel) catalogCapabilities(sourceType, model.modelId) else null
    }

    fun catalogCapabilities(
        sourceType: String,
        modelId: String,
    ): ModelReasoningCapabilities? {
        val model = modelId.trim().lowercase()
        return when (sourceType) {
            ProviderSourceTypes.OPENAI -> when {
                model == "gpt-6.3-astra" || model == "gpt-6-astra" -> capabilities(lowToMax, mandatory = true)
                model == "gpt-6.2-sol" || model == "gpt-6.1-sol" -> capabilities(
                    lowToMax, mandatory = true, defaultEffort = ReasoningEffort.MEDIUM,
                )
                model == "gpt-6.1-terra" || model == "gpt-6-sol" || model == "gpt-6-luna" -> capabilities(
                    lowToMax,
                    canDisable = true,
                    defaultEffort = ReasoningEffort.MEDIUM,
                )
                model == "gpt-5.6" || model in setOf(
                    "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
                ) -> capabilities(
                    lowToMax,
                    canDisable = true,
                    defaultEffort = ReasoningEffort.MEDIUM,
                )
                model == "gpt-5.5" ->
                    capabilities(
                        lowToXHigh,
                        canDisable = true,
                        defaultEffort = ReasoningEffort.MEDIUM,
                    )
                else -> null
            }

            ProviderSourceTypes.GEMINI -> GeminiModelCapabilities.reasoningCapabilities(model)

            ProviderSourceTypes.ANTHROPIC -> when (model) {
                "claude-fable-5", "claude-fable-5-1", "claude-fable-5-2" ->
                    capabilities(
                        lowToMax,
                        mandatory = true,
                        defaultEffort = ReasoningEffort.HIGH,
                    )
                "claude-opus-5-5", "claude-opus-5-6", "claude-sonnet-5-6" ->
                    capabilities(
                        lowToMax,
                        mandatory = true,
                        defaultEffort = ReasoningEffort.MEDIUM,
                    )
                "claude-opus-4-8", "claude-sonnet-5", "claude-haiku-5-5" ->
                    capabilities(
                        lowToMax,
                        canDisable = true,
                        defaultEffort = ReasoningEffort.HIGH,
                    )
                else -> null
            }

            ProviderSourceTypes.BAILIAN -> when {
                model.startsWith("qwen4-") -> capabilities(
                    supported = listOf(
                        ReasoningEffort.LOW,
                        ReasoningEffort.HIGH,
                        ReasoningEffort.XHIGH,
                    ),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.XHIGH,
                )
                model.startsWith("qwen3.8-") -> capabilities(
                    supported = listOf(
                        ReasoningEffort.LOW,
                        ReasoningEffort.MEDIUM,
                        ReasoningEffort.XHIGH,
                    ),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.XHIGH,
                )
                model.startsWith("qwen3.7-") -> capabilities(
                    supported = lowToMax,
                    canDisable = true,
                    supportsBudget = true,
                    maxBudgetTokens = 262_144,
                    defaultEffort = ReasoningEffort.MAX,
                )
                model.startsWith("deepseek-v4.1-flash") -> capabilities(
                    supported = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.HIGH,
                )
                model.startsWith("kimi-k3") -> capabilities(
                    supported = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MAX,
                )
                model.startsWith("kimi-k2.7-code") -> mandatoryDefault()
                model.startsWith("kimi-k2.6") -> capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.VOLCENGINE -> when {
                model.startsWith("doubao-seed-") || "deepseek" in model -> capabilities(
                    supported = listOf(
                        ReasoningEffort.MINIMAL,
                        ReasoningEffort.LOW,
                        ReasoningEffort.MEDIUM,
                        ReasoningEffort.HIGH,
                    ),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.HIGH,
                )
                else -> null
            }

            ProviderSourceTypes.ZHIPU -> when {
                model == "glm-5.4" -> capabilities(
                    supported = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    mandatory = true,
                    defaultEffort = ReasoningEffort.HIGH,
                )
                model.startsWith("glm-5.2") || model.startsWith("glm-5.3") -> capabilities(
                    supported = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.HIGH,
                )
                model.startsWith("glm-5") ||
                    model.startsWith("glm-4.7") ||
                    model.startsWith("glm-4.6") ||
                    model.startsWith("glm-4.5") -> capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.HUNYUAN -> when {
                model == "hy4" || model.startsWith("hy4-") || "deepseek" in model ->
                    capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.DEEPSEEK -> when {
                model == "deepseek-flash" ->
                    capabilities(
                        listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                        canDisable = true,
                        defaultEffort = ReasoningEffort.HIGH,
                    )
                model.startsWith("deepseek-v4-flash") ->
                    capabilities(
                        listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                        canDisable = true,
                        defaultEffort = ReasoningEffort.HIGH,
                    )
                model.startsWith("deepseek-v4-pro") ->
                    capabilities(
                        listOf(ReasoningEffort.HIGH, ReasoningEffort.MAX),
                        canDisable = true,
                        defaultEffort = ReasoningEffort.HIGH,
                    )
                else -> null
            }

            ProviderSourceTypes.MOONSHOT -> when {
                model.startsWith("kimi-k3.2") -> capabilities(
                    supported = lowToMax,
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MAX,
                )
                model.startsWith("kimi-k3") -> capabilities(
                    supported = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MAX,
                )
                model.startsWith("kimi-k2.7-code") -> mandatoryDefault()
                model.startsWith("kimi-k2.6") || model.startsWith("kimi-k2.5") ->
                    capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.MIMO -> when {
                model.startsWith("mimo-v2.5") || model.startsWith("mimo-v2.6") ->
                    capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.MINIMAX -> when {
                model.startsWith("minimax-m4") || model.startsWith("minimax-m3.1") -> capabilities(
                    supported = lowToMax,
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MAX,
                )
                "deepseek" in model -> capabilities(emptyList(), canDisable = true)
                else -> mandatoryDefault()
            }
            ProviderSourceTypes.STEPFUN -> when {
                model == "step-5-preview" || model == "step-3.7-flash" -> capabilities(
                    listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MEDIUM,
                )
                model.startsWith("step-3.5-flash-2603") -> capabilities(
                    listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
                    mandatory = true,
                )
                else -> mandatoryDefault()
            }

            else -> null
        }
    }

    private fun familyCapabilities(
        sourceType: String,
        modelId: String,
    ): ModelReasoningCapabilities? {
        val model = modelId.trim().lowercase()
        return when (sourceType) {
            ProviderSourceTypes.BAILIAN -> when {
                model.startsWith("qwen4-") -> catalogCapabilities(sourceType, model)
                model.startsWith("qwen3.7-") -> catalogCapabilities(sourceType, model)
                model.startsWith("qwen3.8-") -> catalogCapabilities(sourceType, model)
                model.startsWith("deepseek-v4.1-flash") -> catalogCapabilities(sourceType, model)
                model == "kimi-k3" -> catalogCapabilities(sourceType, model)
                "deepseek" in model -> capabilities(
                    listOf(ReasoningEffort.HIGH, ReasoningEffort.MAX),
                    canDisable = true,
                    defaultEffort = ReasoningEffort.HIGH,
                )
                model.startsWith("kimi-k3") -> capabilities(
                    listOf(ReasoningEffort.MAX),
                    mandatory = true,
                    defaultEffort = ReasoningEffort.MAX,
                )
                model.startsWith("kimi-k2.7-code") -> mandatoryDefault()
                model.startsWith("kimi-k2.6") -> capabilities(emptyList(), canDisable = true)
                else -> null
            }

            ProviderSourceTypes.DEEPSEEK,
            ProviderSourceTypes.MOONSHOT,
            ProviderSourceTypes.MIMO,
            ProviderSourceTypes.MINIMAX,
            ProviderSourceTypes.STEPFUN -> catalogCapabilities(sourceType, model)

            else -> null
        }
    }

    private fun mandatoryDefault() = ModelReasoningCapabilities(
        defaultEnabled = true,
        mandatory = true,
    )

    private fun capabilities(
        supported: List<ReasoningEffort>,
        canDisable: Boolean = false,
        mandatory: Boolean = false,
        supportsBudget: Boolean = false,
        maxBudgetTokens: Int? = null,
        defaultEffort: ReasoningEffort? = null,
    ) = ModelReasoningCapabilities(
        supportedEfforts = supported,
        defaultEffort = defaultEffort,
        defaultEnabled = true,
        mandatory = mandatory,
        canDisable = canDisable,
        supportsBudget = supportsBudget,
        maxBudgetTokens = maxBudgetTokens,
    )
}
