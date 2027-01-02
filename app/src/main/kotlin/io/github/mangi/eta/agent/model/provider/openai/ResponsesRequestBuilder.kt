package io.github.mangi.eta.agent.model.provider.openai

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProtocolCompat
import io.github.mangi.eta.agent.model.provider.ProviderReasoning
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.RequestBodyMerge
import io.github.mangi.eta.data.model.ProviderTypes

internal object ResponsesRequestBuilder {
    private const val IMAGE_NOT_SENT_TEXT = "[附件图片未随本次请求发送：图片引用为空]"
    private const val NON_VISION_USER_IMAGE_PLACEHOLDER = "[模型不支持图片输入，图片已省略]"
    private const val NON_VISION_TOOL_IMAGE_PLACEHOLDER = "[模型不支持图片输入，工具图片已省略]"
    private const val DEFAULT_PROMPT_CACHE_KEY_MAX_LENGTH = 64

    fun build(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
        sessionId: String = "",
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONObject {
        val compat = ProtocolCompat.openAiResponses(config)
        val input = buildInput(messages, config.supportsImageInput, toolResultImages)
        val responseTools = buildTools(tools, config.usesHostedWebSearch)
        val instructions = OpenAiRequestMessages.responsesInstructions(messages)
            .ifBlank { config.systemPrompt }
        val request = JSONObject()
        mergeExtraBody(request, config.extraBodyJson)
        RequestBodyMerge.mergeCustomBody(request, config.customBody)

        // 这些字段决定协议正确性、隐私边界和 Eta 本轮行为，必须由运行时最终写入。
        if (purpose == ProviderRequestPurpose.COMPACTION) {
            listOf("messages", "system", "system_instruction").forEach(request::remove)
        }
        request.put("model", config.model)
        request.put("instructions", instructions)
        request.put("input", input)
        request.put("stream", true)
        request.put("store", false)
        if (responseTools.length() > 0) {
            request.put("tools", responseTools)
            request.put("tool_choice", if (purpose == ProviderRequestPurpose.COMPACTION) "none" else "auto")
            if (purpose != ProviderRequestPurpose.COMPACTION) request.put("parallel_tool_calls", true)
        } else {
            request.remove("tools")
            request.remove("tool_choice")
        }
        request.remove("previous_response_id")
        request.remove("reasoning")
        ProviderReasoning.applyResponsesRequest(request, config)
        SubscriptionResponsesRequest.configure(request, config)
        if (compat.supportsMaxOutputTokens && !request.has("max_output_tokens")) {
            val fallbackInstructions = if (normalized.any { it is AgentMessage.System && it.content.isNotBlank() }) {
                ""
            } else {
                instructions
            }
            val estimatedInputTokens = ProtocolCompat.estimateInputTokens(
                messages = normalized,
                tools = tools,
                extraText = fallbackInstructions,
            )
            ProtocolCompat.resolveMaxOutputTokens(
                requestedMaxTokens = config.knownMaxOutputTokens,
                contextWindow = config.knownContextWindow,
                estimatedInputTokens = estimatedInputTokens,
                minFloor = ProtocolCompat.OPENAI_RESPONSES_MIN_OUTPUT_TOKENS,
            )?.let { limit ->
                request.put("max_output_tokens", limit)
            }
        }
        val sentEffort = request.optJSONObject("reasoning")?.optString("effort")?.takeIf(String::isNotBlank)
        if (!ProtocolCompat.allowsTemperature(compat.supportsTemperature, sentEffort)) {
            request.remove("temperature")
        }

        // store=false 无状态多轮调用中，启用标准 reasoning 时显式请求 encrypted_content，保持多轮思考连续性。
        val activeReasoning = request.optJSONObject("reasoning")
        if (compat.requestsEncryptedReasoningInStatelessMode &&
            activeReasoning != null &&
            activeReasoning.optString("effort") != "none"
        ) {
            ensureEncryptedReasoningIncluded(request)
        }

        // 会话级提示缓存亲和键：仅在非订阅连接、存在稳定会话 ID 且用户未显式覆盖时附加。
        if (
            compat.supportsPromptCacheKey &&
            sessionId.isNotBlank() &&
            (purpose == ProviderRequestPurpose.CHAT || purpose == ProviderRequestPurpose.COMPACTION) &&
            !request.has("prompt_cache_key")
        ) {
            request.put("prompt_cache_key", clampPromptCacheKey(sessionId, compat.promptCacheKeyMaxLength))
        }
        if (config.fastMode && config.providerType == ProviderTypes.OPENAI_COMPATIBLE) {
            request.put("service_tier", "fast")
        }
        return request
    }

    internal fun clampPromptCacheKey(
        sessionId: String,
        maxLength: Int = DEFAULT_PROMPT_CACHE_KEY_MAX_LENGTH,
    ): String {
        val codePoints = sessionId.codePoints().toArray()
        if (codePoints.size <= maxLength) return sessionId
        return String(codePoints, 0, maxLength)
    }

    private fun ensureEncryptedReasoningIncluded(request: JSONObject) {
        val include = request.optJSONArray("include") ?: JSONArray()
        if ((0 until include.length()).none { include.optString(it) == "reasoning.encrypted_content" }) {
            include.put("reasoning.encrypted_content")
        }
        request.put("include", include)
    }

    private fun buildInput(
        messages: JSONArray,
        supportsImages: Boolean,
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>>,
    ): JSONArray = JSONArray().also { input ->
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            ResponsesEphemeralState.outputItems(message)?.let { items ->
                for (itemIndex in 0 until items.length()) input.put(deepCopy(items.opt(itemIndex)))
                continue
            }
            when (message.optString("role")) {
                "tool" -> {
                    val callId = message.optString("tool_call_id")
                    val images = toolResultImages[callId].orEmpty()
                    input.put(
                        JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", callId)
                            .put("output", convertToolResultOutput(message.optString("content"), images, supportsImages)),
                    )
                }
                "assistant" -> appendAssistantInput(input, message)
                "system", "developer" -> Unit
                else -> input.put(
                    JSONObject()
                        .put("type", "message")
                        .put("role", "user")
                        .put("content", convertUserContent(message.opt("content"), supportsImages)),
                )
            }
        }
    }

    private fun convertToolResultOutput(
        content: String,
        images: List<AgentModelClient.ModelImage>,
        supportsImages: Boolean,
    ): Any {
        if (images.isEmpty()) return content
        if (!supportsImages) {
            return content.takeIf { it.isNotBlank() }?.plus("\n$NON_VISION_TOOL_IMAGE_PLACEHOLDER")
                ?: NON_VISION_TOOL_IMAGE_PLACEHOLDER
        }
        return JSONArray().also { output ->
            val text = content.ifBlank { "(see attached image)" }
            output.put(JSONObject().put("type", "input_text").put("text", text))
            images.forEach { image ->
                if (image.reference.isNotBlank()) {
                    output.put(JSONObject().put("type", "input_image").put("image_url", image.reference))
                }
            }
        }
    }

    private fun appendAssistantInput(input: JSONArray, message: JSONObject) {
        val content = message.optString("content")
        if (content.isNotBlank() && content != "null") {
            input.put(
                JSONObject()
                    .put("type", "message")
                    .put("role", "assistant")
                    .put("content", content),
            )
        }
        val calls = message.optJSONArray("tool_calls") ?: return
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            val function = call.optJSONObject("function") ?: continue
            input.put(
                JSONObject()
                    .put("type", "function_call")
                    .put("call_id", call.optString("id").ifBlank { "tool_call_$index" })
                    .put("name", function.optString("name"))
                    .put("arguments", function.optString("arguments").ifBlank { "{}" }),
            )
        }
    }

    private fun convertUserContent(raw: Any?, supportsImages: Boolean): Any {
        if (raw is String) return raw
        val source = raw as? JSONArray ?: return ""
        var previousWasPlaceholder = false
        return JSONArray().also { content ->
            for (index in 0 until source.length()) {
                val part = source.optJSONObject(index) ?: continue
                when (part.optString("type")) {
                    "text", "input_text" -> {
                        val text = part.optString("text")
                        content.put(
                            JSONObject().put("type", "input_text").put("text", text),
                        )
                        previousWasPlaceholder = text == NON_VISION_USER_IMAGE_PLACEHOLDER
                    }
                    "image_url", "input_image" -> {
                        if (!supportsImages) {
                            if (!previousWasPlaceholder) {
                                content.put(
                                    JSONObject().put("type", "input_text").put("text", NON_VISION_USER_IMAGE_PLACEHOLDER),
                                )
                                previousWasPlaceholder = true
                            }
                            continue
                        }
                        val url = part.optJSONObject("image_url")?.optString("url")
                            ?: part.optString("image_url")
                        content.put(
                            if (url.isNotBlank()) {
                                JSONObject().put("type", "input_image").put("image_url", url)
                            } else {
                                // 直接丢掉会让这一轮看起来本来就没有附件，模型和用户都无从核对。
                                JSONObject().put("type", "input_text").put("text", IMAGE_NOT_SENT_TEXT)
                            },
                        )
                    }
                }
            }
        }
    }

    private fun buildTools(tools: JSONArray, hostedWebSearchEnabled: Boolean): JSONArray =
        JSONArray().also { result ->
            for (index in 0 until tools.length()) {
                val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
                if (hostedWebSearchEnabled && function.optString("name") == "web_search") continue
                result.put(
                    JSONObject()
                        .put("type", "function")
                        .put("name", function.optString("name"))
                        .put("description", function.optString("description"))
                        .put("parameters", OpenAiToolSchema.normalize(function.optJSONObject("parameters") ?: JSONObject()))
                        .put("strict", false),
                )
            }
            if (hostedWebSearchEnabled) result.put(JSONObject().put("type", "web_search"))
        }
    }

    private fun buildTools(
        tools: List<AgentToolDefinition>,
        hostedWebSearchEnabled: Boolean,
    ): JSONArray = JSONArray().also { result ->
        for (tool in tools) {
            if (hostedWebSearchEnabled && tool.name == "web_search") continue
            result.put(
                JSONObject()
                    .put("type", "function")
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("parameters", OpenAiToolSchema.normalize(tool.parametersObject()))
                    .put("strict", false),
            )
        }
        if (hostedWebSearchEnabled) result.put(JSONObject().put("type", "web_search"))
    }

    private fun mergeExtraBody(request: JSONObject, extraBodyJson: String) {
        if (extraBodyJson.isBlank()) return
        val extra = JSONObject(extraBodyJson)
        extra.keys().forEach { key -> request.put(key, extra.get(key)) }
    }

    private fun deepCopy(value: Any?): Any = when (value) {
        is JSONObject -> JSONObject(value.toString())
        is JSONArray -> JSONArray(value.toString())
        null -> JSONObject.NULL
        else -> JSONObject.wrap(value) ?: JSONObject.NULL
    }
}
