package io.github.mangi.eta.data.model

/**
 * 全局模型能力与上下文数据库。
 *
 * 覆盖主流厂商、开源模型家族以及常见聚合/本地网关的模型名变体：
 * - 用于 `/models` 只返回 id、模型编辑页未填写任何参数时的自动识别与预填；
 * - 只在供应商/网关没有提供对应字段时补位，任何远端或用户覆盖值都优先。
 */
internal object ModelMetadataCatalog {

    data class ModelMetadata(
        val displayName: String? = null,
        val ownedBy: String? = null,
        val contextWindow: Int? = null,
        val maxOutputTokens: Int? = null,
        val inputModalities: List<String> = emptyList(),
        val outputModalities: List<String> = emptyList(),
        val attachment: Boolean? = null,
        val toolCall: Boolean? = null,
        val reasoning: Boolean? = null,
        val reasoningCapabilities: ModelReasoningCapabilities? = null,
        val structuredOutput: Boolean? = null,
        val supportsTemperature: Boolean? = null,
    )

    private val lowToHigh = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)
    private val lowToXHigh = lowToHigh + ReasoningEffort.XHIGH
    private val lowToMax = lowToXHigh + ReasoningEffort.MAX
    private val minimalToHigh = listOf(ReasoningEffort.MINIMAL) + lowToHigh
    private val minimalToXHigh = minimalToHigh + ReasoningEffort.XHIGH
    private val lowHighMax = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX)

    fun defaultReasoningCapabilities(): ModelReasoningCapabilities = ModelReasoningCapabilities(
        supportedEfforts = lowToHigh,
        defaultEffort = ReasoningEffort.MEDIUM,
        defaultEnabled = true,
        mandatory = false,
        canDisable = true,
    )

    fun reasoningCapabilities(modelId: String): ModelReasoningCapabilities? {
        val metadata = resolve(modelId) ?: return null
        if (metadata.reasoning != true) return null
        return metadata.reasoningCapabilities ?: defaultReasoningCapabilities()
    }

    fun contextWindow(modelId: String): Int? = resolve(modelId)?.contextWindow

    fun maxOutputTokens(modelId: String): Int? = resolve(modelId)?.maxOutputTokens

    /** 只在原始字段缺失时补全，绝不覆盖供应商/网关或用户给出的值。 */
    fun enrich(model: Model): Model {
        val metadata = resolve(model.modelId) ?: return model
        // 远端/网关模型只持久化供应商本次明确返回的字段，其余由 Model 的计算属性实时查全局库。
        // 这样下次同步时供应商新返回的窗口/能力不会被旧的内置兜底值反向遮挡。
        if (model.source == ModelSource.REMOTE) {
            return model.copy(
                displayName = model.displayName.takeUnless { it.isBlank() || it == model.modelId }
                    ?: metadata.displayName
                    ?: model.displayName,
                ownedBy = model.ownedBy ?: metadata.ownedBy,
            )
        }
        val effectiveReasoning = model.reasoning ?: metadata.reasoning
        val manualDefaultTextOnly = model.source == ModelSource.MANUAL &&
            model.inputModalities == listOf(Model.TEXT_MODALITY)
        val providerExplicitModalities = model.source == ModelSource.REMOTE && model.inputModalities.isNotEmpty()
        val inputModalities = when {
            model.inputModalities.isEmpty() -> metadata.inputModalities.ifEmpty { model.inputModalities }
            manualDefaultTextOnly && metadata.inputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) } ->
                metadata.inputModalities
            else -> model.inputModalities
        }
        val resolvedAttachment = model.attachment ?: when {
            providerExplicitModalities -> model.inputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) }
            else -> metadata.attachment ?: inputModalities.takeIf {
                it.any { modality -> modality.equals(Model.IMAGE_MODALITY, ignoreCase = true) }
            }?.let { true }
        }
        val outputModalities = when {
            model.outputModalities.isEmpty() -> metadata.outputModalities.ifEmpty { model.outputModalities }
            model.outputModalities == listOf(Model.TEXT_MODALITY) && metadata.outputModalities.isNotEmpty() ->
                metadata.outputModalities
            else -> model.outputModalities
        }
        return model.copy(
            displayName = model.displayName.takeUnless { it.isBlank() || it == model.modelId }
                ?: metadata.displayName
                ?: model.displayName,
            ownedBy = model.ownedBy ?: metadata.ownedBy,
            contextWindow = model.contextWindow ?: metadata.contextWindow,
            maxOutputTokens = model.maxOutputTokens ?: metadata.maxOutputTokens,
            inputModalities = inputModalities,
            outputModalities = outputModalities,
            attachment = resolvedAttachment,
            toolCall = model.toolCall ?: metadata.toolCall,
            reasoning = effectiveReasoning,
            // 这里只补模型是否支持思考；思考档位在解析时按“厂商/网关显式能力 > 官方目录 > 全局数据库”动态计算，
            // 避免把内置数据库的通用档位提前固化到字段里，反过来挡住厂商更精确或更新的信息。
            reasoningCapabilities = if (model.reasoning == false) null else model.reasoningCapabilities,
            structuredOutput = model.structuredOutput ?: metadata.structuredOutput,
            supportsTemperature = model.supportsTemperature ?: metadata.supportsTemperature,
        )
    }

    fun resolve(modelId: String): ModelMetadata? {
        val metadata = resolveBase(modelId) ?: return null
        // 模型名自带 `32k` / `128k` / `1m` 等窗口标记时，以显式标记为准（兼容网关改名后的别名）。
        val explicitWindow = explicitContextFromId(modelId) ?: return metadata
        return metadata.copy(contextWindow = explicitWindow)
    }

    private fun explicitContextFromId(modelId: String): Int? {
        val raw = modelId.trim().lowercase().substringAfterLast('/').substringBefore(':')
        val kMatch = Regex("""(?<![0-9a-z])(\d{1,4})k(?![a-z0-9])""").findAll(raw).lastOrNull()
        if (kMatch != null) {
            val number = kMatch.groupValues[1].toIntOrNull() ?: return null
            if (number > 0) return number * 1024
        }
        val mMatch = Regex("""(?<![0-9a-z])(\d{1,2})m(?![a-z0-9])""").findAll(raw).lastOrNull()
        if (mMatch != null) {
            val number = mMatch.groupValues[1].toIntOrNull() ?: return null
            if (number > 0) return number * 1_048_576
        }
        return null
    }

    private fun resolveBase(modelId: String): ModelMetadata? {
        val raw = modelId.trim()
        if (raw.isEmpty()) return null
        val id = raw.lowercase()
        val key = compactKey(id)
        val pretty = prettyName(raw)

        // 网关/路由器占位模型名。
        when {
            id == "kilo-auto/free" || key == "kiloautofree" ||
                (key == "kiloauto" && "free" in id) -> return ModelMetadata(
                displayName = "Auto Free", ownedBy = "kilo", contextWindow = 256_000,
                maxOutputTokens = 32_768, inputModalities = textOnly(), attachment = false,
                toolCall = true, reasoning = true, reasoningCapabilities = genericCaps(lowToHigh),
                structuredOutput = true, supportsTemperature = true,
            )
            id == "openrouter/free" || key == "openrouterfree" ||
                (key == "openrouter" && "free" in id) -> return ModelMetadata(
                displayName = "OpenRouter Free Router", ownedBy = "openrouter", contextWindow = 200_000,
                maxOutputTokens = 32_768, inputModalities = textImage(), attachment = true,
                toolCall = true, reasoning = true, reasoningCapabilities = genericCaps(lowToHigh),
                structuredOutput = true, supportsTemperature = true,
            )
            id == "openai-fast" || key == "openaifast" -> return ModelMetadata(
                displayName = "GPT-OSS 20B", ownedBy = "ovh", contextWindow = 131_072,
                maxOutputTokens = 32_768, inputModalities = textOnly(), attachment = false,
                toolCall = true, reasoning = true, reasoningCapabilities = genericCaps(lowToHigh),
                structuredOutput = true, supportsTemperature = true,
            )
        }

        // 显式的三方免费/ stealth 模型。
        when {
            "gptoss" in key || "gpt-oss" in id -> return ModelMetadata(
                displayName = pretty, ownedBy = "openai", contextWindow = 131_072, maxOutputTokens = 32_768,
                inputModalities = textOnly(), attachment = false, toolCall = true,
                reasoning = true, reasoningCapabilities = genericCaps(lowToHigh), structuredOutput = true,
                supportsTemperature = true,
            )
            "particle1" in key || "particle-1" in id -> return ModelMetadata(
                displayName = "Particle-1", contextWindow = 1_048_576, maxOutputTokens = 65_536,
                inputModalities = textImage(), attachment = true, toolCall = true,
                reasoning = true, reasoningCapabilities = genericCaps(lowToHigh), structuredOutput = true,
                supportsTemperature = true,
            )
            "dots3note" in key || "dots-3-note" in id -> return ModelMetadata(
                displayName = "Dots3-Note", contextWindow = 512_000, maxOutputTokens = 32_768,
                inputModalities = textImage(), attachment = true, toolCall = true,
                reasoning = true, reasoningCapabilities = genericCaps(lowToHigh), structuredOutput = true,
                supportsTemperature = true,
            )
            "beamfree" in key || "beam-free" in id -> return ModelMetadata(
                displayName = "Beam 1.0", contextWindow = 1_048_576, maxOutputTokens = 65_536,
                inputModalities = textOnly(), attachment = false, toolCall = true,
                reasoning = true, reasoningCapabilities = genericCaps(lowToHigh), structuredOutput = true,
                supportsTemperature = true,
            )
            "glyphcluster" in key || "glyph-cluster" in id -> return ModelMetadata(
                displayName = "Glyph Cluster", contextWindow = 256_000, maxOutputTokens = 32_768,
                inputModalities = textOnly(), attachment = false, toolCall = true,
                reasoning = true, reasoningCapabilities = genericCaps(lowToHigh), structuredOutput = true,
                supportsTemperature = true,
            )
        }

        // OpenAI
        when {
            key.startsWith("gpt6") || "gpt6" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 1_050_000, maxOut = 128_000,
                vision = true, reasoning = true, caps = genericCaps(lowToMax, default = ReasoningEffort.MEDIUM),
            )
            key.startsWith("gpt5") || "gpt5" in key -> {
                val chatOnly = "chat" in key && "codex" !in key
                return common(
                    id = id, pretty = pretty, ownedBy = "openai", context = 400_000, maxOut = 128_000,
                    vision = true, reasoning = !chatOnly,
                    caps = if (!chatOnly) genericCaps(lowToMax, default = ReasoningEffort.MEDIUM) else null,
                )
            }
            key.startsWith("gpt45") || "gpt45" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 128_000, maxOut = 16_384,
                vision = true, reasoning = false,
            )
            "gpt41" in key || "gpt4dot1" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 1_047_576, maxOut = 32_768,
                vision = true, reasoning = false,
            )
            "gpt4o" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 128_000, maxOut = 16_384,
                vision = true, reasoning = false,
            )
            "gpt4turbo" in key || "gpt4vision" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 128_000, maxOut = 4_096,
                vision = true, reasoning = false,
            )
            key.startsWith("gpt4") || "gpt4" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 32_768, maxOut = 4_096,
                vision = false, reasoning = false,
            )
            key.startsWith("gpt35") || "gpt35" in key -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 16_385, maxOut = 4_096,
                vision = false, reasoning = false,
            )
            key.startsWith("o1") || key.startsWith("o3") || key.startsWith("o4") ||
                "-o1" in id || "-o3" in id || "-o4" in id -> return common(
                id = id, pretty = pretty, ownedBy = "openai", context = 200_000, maxOut = 100_000,
                vision = true, reasoning = true,
                caps = genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM, canDisable = false, mandatory = true),
            )
        }

        // Anthropic Claude
        if ("claude" in key) {
            val isOld = "claude2" in key || "claudeinstant" in key
            val claudeTail = key.substringAfter("claude").removePrefix("sonnet")
                .removePrefix("opus").removePrefix("haiku")
            val is37 = !isOld && claudeTail.startsWith("37")
            val isNew = !isOld && (
                is37 || claudeTail.startsWith("4") || claudeTail.startsWith("5") ||
                    claudeTail.startsWith("fable") || "thinking" in key
                )
            val isMillionContext = !isOld && !is37 && (
                claudeTail.startsWith("4") || claudeTail.startsWith("5") ||
                    claudeTail.startsWith("fable")
                )
            val context = when {
                isOld -> 100_000
                isMillionContext -> 1_000_000
                else -> 200_000
            }
            val mandatoryThinking = claudeTail.startsWith("fable5") ||
                key.startsWith("claudefable5") || key.startsWith("claudeopus55")
            val caps = if (isNew) {
                genericCaps(
                    lowToMax,
                    default = ReasoningEffort.HIGH,
                    canDisable = !mandatoryThinking,
                    mandatory = mandatoryThinking,
                )
            } else null
            return common(
                id = id, pretty = pretty, ownedBy = "anthropic", context = context,
                maxOut = if (isOld) 4_096 else 64_000, vision = !isOld, reasoning = isNew, caps = caps,
            )
        }

        // Google Gemini / Gemma
        if ("gemini" in key) {
            val context = when {
                "gemini10" in key || "gemini1pro" in key || key == "geminipro" -> 32_768
                "gemini15pro" in key -> 2_097_152
                else -> 1_048_576
            }
            val hasThinking = "gemini25" in key || "gemini3" in key || "gemini4" in key || "thinking" in key
            val caps = when {
                "gemini25pro" in key -> genericCaps(
                    minimalToHigh, default = ReasoningEffort.HIGH, canDisable = false, mandatory = true,
                    supportsBudget = true, maxBudgetTokens = 32_768,
                )
                "gemini25flash" in key -> genericCaps(
                    minimalToHigh, default = ReasoningEffort.MEDIUM, canDisable = true,
                    supportsBudget = true, maxBudgetTokens = 24_576,
                )
                "gemini3" in key || "gemini4" in key -> genericCaps(
                    minimalToXHigh, default = ReasoningEffort.HIGH, canDisable = false, mandatory = true,
                )
                else -> if (hasThinking) genericCaps(minimalToHigh, default = ReasoningEffort.MEDIUM, canDisable = true) else null
            }
            return common(
                id = id, pretty = pretty, ownedBy = "google", context = context, maxOut = 65_536,
                vision = true, reasoning = hasThinking, caps = caps,
            )
        }
        if ("gemma" in key) {
            val v3 = "gemma3" in key || "gemma4" in key
            return common(
                id = id, pretty = pretty, ownedBy = "google", context = if (v3) 128_000 else 8_192,
                maxOut = 8_192, vision = v3, reasoning = "gemma4" in key,
                caps = if ("gemma4" in key) genericCaps(lowToHigh) else null,
            )
        }

        // DeepSeek
        if ("deepseek" in key) {
            val v4 = "v4" in key || "deepseek4" in key
            val v3 = "v3" in key || "deepseek3" in key
            val r1 = key.startsWith("r1") || "-r1" in id || "deepseekr1" in key || "reasoner" in key
            val context = when {
                v4 -> 1_048_576
                "v32" in key || "v31" in key || "v3" in key -> 128_000
                "distill" in key -> 131_072
                r1 -> 65_536
                else -> 128_000
            }
            val reasoning = r1 || v4 || "v31" in key || "v32" in key || "thinking" in key
            return common(
                id = id, pretty = pretty, ownedBy = "deepseek", context = context, maxOut = 65_536,
                vision = "vl" in key || "vision" in key || "v41flash" in key || "deepseekflash" in key,
                reasoning = reasoning,
                caps = if (reasoning) {
                    if (r1) genericCaps(lowHighMax, default = ReasoningEffort.HIGH, canDisable = false, mandatory = true)
                    else genericCaps(lowHighMax, default = ReasoningEffort.HIGH, canDisable = true)
                } else null,
            )
        }

        // Alibaba Qwen
        if ("qwen" in key || "qwq" in key) {
            val isVl = "vl" in key || "omni" in key || "qvq" in key || "vision" in key
            val context = when {
                "qwenlong" in key -> 10_000_000
                "qwen38" in key || "qwen37" in key -> 1_000_000
                "qwen35" in key || "qwen3" in key -> 262_144
                "qwen25" in key || "qwen2" in key -> 131_072
                "qwq" in key -> 131_072
                else -> 131_072
            }
            val reasoning = "qwq" in key || "qwen3" in key || "qwen37" in key || "qwen38" in key || "thinking" in key
            val vision = isVl || "qwen37" in key || "qwen38" in key
            val video = "qwen38" in key || "omni" in key
            return common(
                id = id, pretty = pretty, ownedBy = "qwen", context = context, maxOut = 65_536,
                vision = vision, reasoning = reasoning,
                extraInputModalities = if (video) listOf("video") else emptyList(),
                caps = if (reasoning) genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM, canDisable = true) else null,
            )
        }

        // Moonshot Kimi
        if ("kimi" in key || "moonshot" in key) {
            val k3 = "k3" in key || "kimi3" in key
            val k2 = "k2" in key || "kimi2" in key
            val context = when {
                k3 -> 1_048_576
                k2 -> 256_000
                else -> 128_000
            }
            val vision = k3 || "k26" in key || "k27" in key || "vision" in key || "vl" in key
            val reasoning = k3 || "k25" in key || "k26" in key || "k27" in key || "thinking" in key
            val video = "k26" in key || "k27" in key
            return common(
                id = id, pretty = pretty, ownedBy = "moonshot", context = context, maxOut = 65_536,
                vision = vision, reasoning = reasoning,
                extraInputModalities = if (video) listOf("video") else emptyList(),
                caps = if (reasoning) genericCaps(lowHighMax, default = ReasoningEffort.HIGH, canDisable = true) else null,
            )
        }

        // Zhipu GLM
        if ("glm" in key || "chatglm" in key) {
            val glm5 = "glm5" in key
            val glm45 = "glm45" in key || "glm46" in key
            val context = if (glm5 || glm45) 200_000 else 128_000
            val vision = "glm4v" in key || key.endsWith("v") || "vision" in key || "omni" in key
            val reasoning = glm5 || glm45 || "z1" in key || "thinking" in key || "reasoning" in key
            return common(
                id = id, pretty = pretty, ownedBy = "zhipu", context = context, maxOut = 65_536,
                vision = vision, reasoning = reasoning,
                caps = if (reasoning) genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM, canDisable = true) else null,
            )
        }

        // ByteDance Doubao
        if ("doubao" in key || "seed" in key) {
            return common(
                id = id, pretty = pretty, ownedBy = "bytedance", context = 256_000, maxOut = 32_768,
                vision = "vision" in key || "seed" in key || "omni" in key || "vl" in key,
                reasoning = "seed" in key || "thinking" in key || "reasoner" in key,
                caps = if ("seed" in key || "thinking" in key) genericCaps(lowToHigh) else null,
            )
        }

        // Baidu ERNIE
        if ("ernie" in key) {
            val ernie55 = "ernie55" in key || "ernie5" in key
            return common(
                id = id, pretty = pretty, ownedBy = "baidu", context = if (ernie55) 1_024_000 else 128_000,
                maxOut = 65_536, vision = "vl" in key || "vision" in key,
                reasoning = ernie55 || "ernie45" in key || "thinking" in key,
                caps = if (ernie55 || "ernie45" in key) genericCaps(lowToHigh) else null,
            )
        }

        // Tencent Hunyuan
        if ("hunyuan" in key) {
            val reason = "t1" in key || "thinking" in key || "reasoner" in key
            val context = if ("turbos" in key || "hunyuan-turbo" in id) 128_000 else 256_000
            return common(
                id = id, pretty = pretty, ownedBy = "tencent", context = context, maxOut = 32_768,
                vision = "vision" in key || "vl" in key || "omni" in key, reasoning = reason,
                caps = if (reason) genericCaps(lowToHigh) else null,
            )
        }

        // Xiaomi MiMo
        if ("mimo" in key) {
            val v26 = "v26" in key || "mimo26" in key
            val v25 = "v25" in key || "mimo25" in key
            val v25OrNewer = v25 || v26 || "mimo2" in key
            val pro = "pro" in key
            // MiMo v2.5 Pro 是纯文本，v2.5/v2.6 标准版和 v2.6 Pro 支持图像/视频/音频。
            val vision = v26 || (v25 && !pro) || "vl" in key || "omni" in key
            val omni = v26 || (v25 && !pro)
            return common(
                id = id, pretty = pretty, ownedBy = "xiaomi", context = if (v25OrNewer) 1_000_000 else 128_000,
                maxOut = 65_536, vision = vision, reasoning = true,
                extraInputModalities = if (omni) listOf("video", "audio") else emptyList(),
                caps = genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM),
            )
        }

        // MiniMax
        if ("minimax" in key || key.startsWith("abab")) {
            val m3 = "m3" in key || "minimax3" in key
            val m2 = "m2" in key || "minimax2" in key
            val context = when {
                m3 || "text01" in key -> 1_000_000
                m2 -> 204_800
                else -> 245_760
            }
            val reasoning = m3 || m2 || "thinking" in key
            val vision = m3 || "vl" in key || "vision" in key || "omni" in key
            return common(
                id = id, pretty = pretty, ownedBy = "minimax", context = context, maxOut = 65_536,
                vision = vision, reasoning = reasoning,
                extraInputModalities = if (m3) listOf("video") else emptyList(),
                caps = if (reasoning) genericCaps(lowToHigh, canDisable = false, mandatory = true) else null,
            )
        }

        // StepFun
        if (key.startsWith("step")) {
            val reasoning = true
            val step5 = key.startsWith("step5")
            val vision = step5 || "vl" in key || "vision" in key || "3" in key || "37" in key
            return common(
                id = id, pretty = pretty, ownedBy = "stepfun", context = if (step5) 1_000_000 else 256_000,
                maxOut = 32_768, vision = vision, reasoning = reasoning,
                extraInputModalities = if (vision) listOf("video") else emptyList(),
                caps = genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM, canDisable = false, mandatory = true),
            )
        }

        // Meta Llama
        if ("llama" in key) {
            val llama4 = "llama4" in key || "llama-4" in id
            val llama32 = "llama32" in key
            val llama31 = "llama31" in key
            val llama33 = "llama33" in key
            val context = when {
                llama4 && "scout" in key -> 10_000_000
                llama4 -> 1_048_576
                llama33 || llama31 || llama32 -> 131_072
                else -> 8_192
            }
            return common(
                id = id, pretty = pretty, ownedBy = "meta", context = context, maxOut = 16_384,
                vision = llama4 || ("llama32" in key && ("11b" in key || "90b" in key)) || "vision" in key,
                reasoning = false,
            )
        }

        // Mistral
        if ("mistral" in key || "mixtral" in key || "codestral" in key || "pixtral" in key || "magistral" in key) {
            val reasoning = "magistral" in key || "reasoning" in key
            val context = when {
                "codestral" in key -> 256_000
                "mixtral" in key && "8x22" in key -> 65_536
                "large" in key || "pixtral" in key || "medium" in key || "small" in key || "ministral" in key -> 128_000
                else -> 32_768
            }
            return common(
                id = id, pretty = pretty, ownedBy = "mistral", context = context, maxOut = 32_768,
                vision = "pixtral" in key, reasoning = reasoning,
                caps = if (reasoning) genericCaps(lowToHigh, canDisable = true) else null,
            )
        }

        // xAI Grok
        if ("grok" in key) {
            val grok4 = "grok4" in key || "grok41" in key
            val context = when {
                "grok4fast" in key || "grok41fast" in key -> 2_000_000
                grok4 -> 256_000
                else -> 131_072
            }
            val reasoning = grok4 || "grok3" in key || "mini" in key || "reasoning" in key
            return common(
                id = id, pretty = pretty, ownedBy = "xai", context = context, maxOut = 65_536,
                vision = grok4 || "vision" in key, reasoning = reasoning,
                caps = if (reasoning) genericCaps(lowToHigh, default = ReasoningEffort.MEDIUM, canDisable = true) else null,
            )
        }

        // Cohere Command
        if ("command" in key && ("cohere" in key || "command" in id || "north" in key)) {
            val hasVision = "vision" in key || "omni" in key
            val context = if ("command-a" in id || "commanda" in key || "north" in key) 256_000 else 128_000
            return common(
                id = id, pretty = pretty, ownedBy = "cohere", context = context, maxOut = 32_768,
                vision = hasVision, reasoning = "reasoning" in key,
                caps = if ("reasoning" in key) genericCaps(lowToHigh) else null,
            )
        }
        if ("northmini" in key || "north-mini" in id) {
            return common(
                id = id, pretty = pretty, ownedBy = "cohere", context = 256_000, maxOut = 32_768,
                vision = false, reasoning = true, caps = genericCaps(lowToHigh),
            )
        }

        // NVIDIA Nemotron / Cohere etc.
        if ("nemotron" in key) {
            val v3 = "nemotron3" in key || "nemotron35" in key
            val nano = "nano" in key
            val omni = "omni" in key
            val vl = "vl" in key
            val vision = vl || omni
            val reasoning = v3 || "reasoning" in key || "ultra" in key || "lightning" in key
            val video = vl || omni
            return common(
                id = id, pretty = pretty, ownedBy = "nvidia", context = if (v3) if (nano) 256_000 else 1_000_000 else 128_000,
                maxOut = 65_536, vision = vision, reasoning = reasoning,
                extraInputModalities = if (omni) listOf("video", "audio")
                    else if (video) listOf("video") else emptyList(),
                caps = if (reasoning) genericCaps(lowToHigh) else null,
            )
        }

        // Microsoft Phi
        if ("phi4" in key || "phi-4" in id || "phi3" in key) {
            val multimodal = "multimodal" in key || "vision" in key
            val reasoning = "reasoning" in key
            return common(
                id = id, pretty = pretty, ownedBy = "microsoft", context = if (reasoning) 32_768 else 16_384,
                maxOut = 16_384, vision = multimodal, reasoning = reasoning,
                caps = if (reasoning) genericCaps(lowToHigh) else null,
            )
        }

        // Liquid LFM
        if ("lfm" in key) {
            val lfm3 = "lfm3" in key || "lfm35" in key
            return common(
                id = id, pretty = pretty, ownedBy = "liquid", context = if (lfm3) 262_144 else 32_768,
                maxOut = 32_768, vision = "vl" in key, reasoning = lfm3 || "thinking" in key || "reasoning" in key,
                caps = if (lfm3 || "thinking" in key || "reasoning" in key) genericCaps(lowToHigh) else null,
            )
        }

        // Generic open weights / local models
        return when {
            "yi" in key && (key.startsWith("yi") || "-yi" in id) -> common(
                id = id, pretty = pretty, ownedBy = "01-ai", context = 32_768, maxOut = 8_192,
                vision = "vision" in key || "vl" in key, reasoning = false,
            )
            "baichuan" in key -> common(
                id = id, pretty = pretty, ownedBy = "baichuan", context = 32_768, maxOut = 8_192,
                vision = false, reasoning = false,
            )
            else -> fallback(pretty, key)
        }
    }

    private fun fallback(pretty: String, key: String): ModelMetadata {
        val reasoning = "reasoning" in key || "thinking" in key || "reasoner" in key || key.endsWith("r1")
        return ModelMetadata(
            displayName = pretty,
            toolCall = true,
            structuredOutput = true,
            supportsTemperature = true,
            reasoning = if (reasoning) true else null,
            reasoningCapabilities = if (reasoning) defaultReasoningCapabilities() else null,
        )
    }

    private fun common(
        id: String,
        pretty: String,
        ownedBy: String,
        context: Int,
        maxOut: Int,
        vision: Boolean,
        reasoning: Boolean,
        caps: ModelReasoningCapabilities? = null,
        extraInputModalities: List<String> = emptyList(),
    ): ModelMetadata = ModelMetadata(
        displayName = pretty,
        ownedBy = ownedBy,
        contextWindow = context,
        maxOutputTokens = maxOut,
        inputModalities = (
            if (vision) textImage() else textOnly()
            ) + extraInputModalities.filterNot { it == Model.TEXT_MODALITY || it == Model.IMAGE_MODALITY },
        outputModalities = listOf(Model.TEXT_MODALITY),
        attachment = vision,
        toolCall = true,
        reasoning = reasoning,
        reasoningCapabilities = if (reasoning) caps ?: defaultReasoningCapabilities() else null,
        structuredOutput = true,
        supportsTemperature = !reasoning || caps?.mandatory != true,
    )

    private fun textOnly() = listOf(Model.TEXT_MODALITY)

    private fun textImage() = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY)

    private fun genericCaps(
        efforts: List<ReasoningEffort>,
        default: ReasoningEffort = ReasoningEffort.MEDIUM,
        canDisable: Boolean = true,
        mandatory: Boolean = false,
        supportsBudget: Boolean = false,
        maxBudgetTokens: Int? = null,
    ): ModelReasoningCapabilities = ModelReasoningCapabilities(
        supportedEfforts = efforts,
        defaultEffort = default,
        defaultEnabled = true,
        mandatory = mandatory,
        canDisable = canDisable && !mandatory,
        supportsBudget = supportsBudget,
        maxBudgetTokens = maxBudgetTokens,
    )

    /** `claude-3.5-sonnet`、`claude-3-5-sonnet`、`claude35sonnet` 统一成 compact key。 */
    internal fun compactKey(modelId: String): String {
        var value = modelId.trim().lowercase()
        value = value.substringAfterLast('/')
        value = value.substringBefore(':')
        value = value.substringBefore('@')
        value = value.removeSuffix("-free")
        value = value.replace(Regex("""[-_]\d{8}$"""), "")
        value = value.replace(Regex("""(?:[-_]\d{4})?[-_]\d{6}$"""), "")
        value = value.replace(Regex("""[-_](latest|instruct|chat|it|preview|beta|alpha|exp)$"""), "")
        value = value.replace(Regex("""[-_](q\d.*|awq|gptq|fp8|fp16|bf16|int4|int8|gguf)$"""), "")
        value = value.replace(Regex("""(?<=\d)p(?=\d)"""), ".")
        return value.replace(Regex("""[^a-z0-9]"""), "")
    }

    private fun prettyName(raw: String): String {
        val base = raw.trim().substringAfterLast('/').substringBefore(':').substringBefore('@')
        if (base.isBlank()) return raw.trim()
        val cleaned = base
            .replace(Regex("""[-_]\d{8}$"""), "")
            .replace(Regex("""(?:[-_]\d{4})?[-_]\d{6}$"""), "")
            .replace(Regex("""[-_](latest|instruct|chat|preview|free)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""(\d)[-_](\d)"""), "$1.$2")
            .replace(Regex("""(?<=\d)p(?=\d)"""), ".")
        return cleaned.split('-', '_').filter { it.isNotBlank() }.joinToString(" ") { token ->
            when (token.lowercase()) {
                "gpt" -> "GPT"
                "glm" -> "GLM"
                "qwq" -> "QwQ"
                "vl" -> "VL"
                "r1" -> "R1"
                "moe" -> "MoE"
                "it" -> "IT"
                else -> if (token.first().isDigit()) token else token.replaceFirstChar { it.uppercase() }
            }
        }.ifBlank { raw.trim() }
    }
}
