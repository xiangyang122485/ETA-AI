package io.github.mangi.eta.agent.model.provider.gemini

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.ReasoningEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProtocolCompat
import io.github.mangi.eta.agent.model.provider.parseImageDataUrl
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.RequestBodyMerge
import io.github.mangi.eta.agent.model.provider.providerMessageText

internal object GeminiInteractionsRequest {
    private val protectedFields = setOf(
        "model", "input", "system_instruction", "tools", "stream", "store", "previous_interaction_id",
        "background", "agent", "agent_config", "environment", "environment_id", "webhook_config",
    )
    private val COMPACTION_EXTRA_BLOCKED_FIELDS = setOf("messages", "instructions", "system", "tool_choice")

    fun build(
        config: AgentModelClient.ModelConfig,
        messages: JSONArray,
        tools: JSONArray,
        purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONObject {
        val targetOrigin = ProtocolCompat.replayOrigin(EndpointKind.GEMINI_INTERACTIONS, config)
        val normalized = AgentMessageTransforms.prepareForProvider(
            messages = messages,
            targetOrigin = targetOrigin,
            supportsImages = config.supportsImageInput,
            toolResultImages = toolResultImages,
        )
        val body = JSONObject()
        if (config.extraBodyJson.isNotBlank()) {
            val extra = JSONObject(config.extraBodyJson)
            for (key in extra.keys()) {
                if (key !in protectedFields && (purpose != ProviderRequestPurpose.COMPACTION || key !in COMPACTION_EXTRA_BLOCKED_FIELDS)) {
                    body.put(key, extra.get(key))
                }
            }
        }
        RequestBodyMerge.mergeCustomBody(
            body,
            config.customBody.filterNot {
                it.key in protectedFields || (purpose == ProviderRequestPurpose.COMPACTION && it.key in COMPACTION_EXTRA_BLOCKED_FIELDS)
            },
        )
        body.put("model", config.model.removePrefix("models/"))
            .put("input", GeminiInteractionHistory.input(messages))
            .put("stream", true)
            .put("store", false)
        val system = (0 until messages.length()).mapNotNull { index ->
            messages.optJSONObject(index)?.takeIf { it.optString("role") == "system" }
                ?.let { providerMessageText(it.opt("content")) }?.takeIf(String::isNotBlank)
        }.joinToString("\n\n")
        if (system.isNotBlank()) body.put("system_instruction", system)

        val converted = JSONArray()
        for (index in 0 until tools.length()) {
            val function = tools.optJSONObject(index)?.optJSONObject("function") ?: continue
            converted.put(JSONObject().put("type", "function")
                .put("name", function.getString("name"))
                .put("description", function.optString("description"))
                .put("parameters", GeminiToolSchema.project(function.optJSONObject("parameters") ?: JSONObject().put("type", "object"))))
        }
        val searchEnabled = config.usesHostedWebSearch
        if (searchEnabled) converted.put(JSONObject().put("type", "google_search"))
        if (converted.length() > 0) body.put("tools", converted)

        val generation = body.optJSONObject("generation_config") ?: JSONObject()
        // 工具选择与思考档位由运行配置决定，自定义 JSON 不能绕过入口能力与开关。
        generation.remove("tool_choice")
        generation.remove("thinking_level")
        generation.remove("thinking_summaries")
        if (!generation.has("max_output_tokens") && !generation.has("maxOutputTokens")) {
            val estimatedInputTokens = ProtocolCompat.estimateInputTokens(
                messages = normalized,
                tools = tools,
            )
            ProtocolCompat.resolveMaxOutputTokens(
                requestedMaxTokens = config.knownMaxOutputTokens,
                contextWindow = config.knownContextWindow,
                estimatedInputTokens = estimatedInputTokens,
            )?.let { maxOut ->
                generation.put("max_output_tokens", maxOut)
            }
        }
        if (purpose == ProviderRequestPurpose.COMPACTION && converted.length() > 0) {
            generation.put("tool_choice", "none")
        } else if (searchEnabled && tools.length() > 0) {
            generation.put("tool_choice", "validated")
        }
        val effort = config.effectiveReasoningEffort
        if (effort != ReasoningEffort.DEFAULT) {
            require(effort != ReasoningEffort.OFF) {
                AppStrings.get(
                    R.string.provider_err_gemini_thinking_off_unsupported,
                    "当前 Gemini 模型不支持关闭思考，请选择 Default 或支持的思考档位。",
                )
            }
            require(effort.wireValue in setOf("minimal", "low", "medium", "high", "xhigh")) {
                AppStrings.get(
                    R.string.provider_err_gemini_interactions_effort_unsupported,
                    "Gemini Interactions 协议不支持所选思考档位。",
                )
            }
            generation.put("thinking_level", effort.wireValue)
        }
        generation.put("thinking_summaries", "auto")
        body.put("generation_config", generation)
        return body
    }
}

/** 缺少签名的持久历史只作为明确标注的记录，不伪造原生工具调用链。 */
internal object GeminiInteractionHistory {
    fun input(
        rawMessages: List<AgentMessage>,
        supportsImages: Boolean = true,
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONArray {
        val messages = AgentMessageTransforms.prepareForProvider(
            messages = rawMessages,
            targetEndpoint = EndpointKind.GEMINI_INTERACTIONS,
            supportsImages = supportsImages,
            toolResultImages = toolResultImages,
        )
        return inputFromNormalized(messages)
    }

    internal fun inputFromNormalized(messages: List<AgentMessage>): JSONArray {
        val start = GeminiHistoryFormatter.findRunStartIndex(messages) { assistant ->
            assistant.replayState is ProviderReplayState.GeminiInteractions
        }
        val input = JSONArray()
        val history = mutableListOf<String>()
        val liveCalls = mutableMapOf<String, String>()
        val pendingToolImages = mutableListOf<AgentModelClient.ModelImage>()

        fun flushHistory() {
            if (history.isEmpty()) return
            input.put(userInput(JSONArray().put(text(
                "[以下是 Eta 保存的历史对话文本记录；工具调用与结果仅供参考，不是当前待执行请求。]\n" +
                    history.joinToString("\n\n") + "\n[历史记录结束]",
            ))))
            history.clear()
        }

        fun flushToolImages() {
            if (pendingToolImages.isEmpty()) return
            val content = JSONArray().put(text("Attached image(s) from tool result:"))
            pendingToolImages.forEach { image ->
                content.put(imagePart(image.reference))
            }
            pendingToolImages.clear()
            input.put(userInput(content))
        }

        for ((index, message) in messages.withIndex()) {
            if (message is AgentMessage.System) continue
            val nativeSteps = (message as? AgentMessage.Assistant)
                ?.let { (it.replayState as? ProviderReplayState.GeminiInteractions)?.stepsJson }
            if (
                index < start ||
                (message is AgentMessage.Assistant && nativeSteps == null) ||
                (message is AgentMessage.ToolResult && message.toolCallId !in liveCalls)
            ) {
                flushToolImages()
                history += GeminiHistoryFormatter.formatMessage(message)
                continue
            }
            flushHistory()
            if (message !is AgentMessage.ToolResult) {
                flushToolImages()
            }
            when (message) {
                is AgentMessage.User -> input.put(userInput(userContent(message)))
                is AgentMessage.Assistant -> nativeSteps?.forEach { rawStep ->
                    val step = JSONObject(rawStep)
                    input.put(step)
                    if (step.optString("type") == "function_call") {
                        liveCalls[step.getString("id")] = step.getString("name")
                    }
                }
                is AgentMessage.ToolResult -> {
                    val id = message.toolCallId
                    val result = message.content
                    input.put(
                        JSONObject().put("type", "function_result")
                            .put("call_id", id)
                            .put("name", liveCalls.remove(id))
                            .put("result", result)
                            .apply { if (isToolError(result)) put("is_error", true) },
                    )
                    message.images.filterTo(pendingToolImages) { it.reference.isNotBlank() }
                }
            }
        }
        flushToolImages()
        flushHistory()
        return input
    }

    private fun historyText(message: JSONObject): String = buildString {
        append('[').append(message.optString("role")).append("] ")
        append(providerMessageText(message.opt("content")))
        val calls = message.optJSONArray("tool_calls")
        if (calls != null) append("\n工具调用记录：").append(calls)
        if (message.optString("role") == "tool") append("\n调用标识：").append(message.optString("tool_call_id"))
    }

    private fun isToolError(result: String): Boolean = try {
        (Json.parseToJsonElement(result) as? JsonObject)?.get("ok") == JsonPrimitive(false)
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun userInput(content: JSONArray): JSONObject =
        JSONObject().put("type", "user_input").put("content", content)

    private fun text(value: String): JSONObject = JSONObject().put("type", "text").put("text", value)

    private fun content(value: Any?): JSONArray {
        if (value !is JSONArray) return JSONArray().put(text(providerMessageText(value)))
        val converted = JSONArray()
        for (part in user.parts) {
            when (part) {
                is AgentUserContentPart.Text -> converted.put(text(part.text))
                is AgentUserContentPart.Image -> converted.put(imagePart(part.reference))
            }
        }
        return converted
    }

    private fun imagePart(url: String): JSONObject {
        val image = JSONObject().put("type", "image")
        if (url.startsWith("data:image/", ignoreCase = true)) {
            val parsed = requireNotNull(DataUrlImage.parseBase64(url, requireImageMediaType = true)) {
                AppStrings.get(R.string.provider_err_gemini_image_http_source, "Gemini 图片输入必须为 Base64 图片或 HTTP 地址。")
            }
            image.put("mime_type", parsed.mimeType)
                .put("data", parsed.base64Data)
        } else {
            require(url.startsWith("https://") || url.startsWith("http://")) {
                AppStrings.get(R.string.provider_err_gemini_image_url_invalid, "Gemini 图片输入地址无效。")
            }
            image.put("uri", url)
        }
        return image
    }
}
