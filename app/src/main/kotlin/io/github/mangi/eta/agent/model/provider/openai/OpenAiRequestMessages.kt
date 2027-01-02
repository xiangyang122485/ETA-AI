package io.github.mangi.eta.agent.model.provider.openai

import io.github.mangi.eta.agent.model.AgentAssistantBlock
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentMessageTransforms
import io.github.mangi.eta.agent.model.AgentUserContentPart
import io.github.mangi.eta.agent.model.ProviderReplayOrigin
import io.github.mangi.eta.agent.model.ProviderReplayState
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.OpenAiChatProtocolCompat
import io.github.mangi.eta.agent.model.provider.OpenAiChatThinkingFormat
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.ChatToolCallHistory
import io.github.mangi.eta.agent.model.provider.OpenAiChatProtocolCompat
import io.github.mangi.eta.agent.model.provider.OpenAiChatToolCallIdFormat
import io.github.mangi.eta.agent.model.provider.providerMessageText
import java.security.MessageDigest

/** 将 Eta 会话消息投影为 OpenAI-compatible 请求所需的系统指令结构。 */
internal object OpenAiRequestMessages {
    private const val ALNUM_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val CHAT_MAX_PIPE_TOOL_ID_LEN = 40
    private val ALNUM_9_TOOL_ID_REGEX = Regex("^[a-zA-Z0-9]{9}$")
    private const val NON_VISION_USER_IMAGE_PLACEHOLDER = "[模型不支持图片输入，图片已省略]"

    private val STRIP_FIELDS = listOf(
        "_eta_context_summary",
        "_eta_compacted_users",
        "_eta_summary_through_user",
        "_eta_compaction_archive_id",
        "_eta_compaction_prompt",
        "_eta_observation",
        "_eta_steering",
        "_eta_message_id",
        "_eta_character_profile",
        "_eta_assistant_screen_context",
    )

    fun forChatCompletions(
        source: JSONArray,
        compat: OpenAiChatProtocolCompat? = null,
        supportsImages: Boolean = true,
        compat: OpenAiChatProtocolCompat = DEFAULT_CHAT_COMPAT,
        toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    ): JSONArray {
        val normalized = AgentMessageTransforms.prepareForProvider(
            messages = source,
            targetOrigin = targetOrigin,
            supportsImages = supportsImages,
            toolResultImages = toolResultImages,
            chatToolCallIdFormat = compat.toolCallIdFormat,
        )
        return forNormalizedChatCompletions(normalized, compat)
    }

    fun forNormalizedChatCompletions(
        normalized: List<AgentMessage>,
        compat: OpenAiChatProtocolCompat = DEFAULT_CHAT_COMPAT,
    ): JSONArray {
        val system = collectInstructions(normalized)
        val instructionRole = if (compat.supportsDeveloperRole) "developer" else "system"
        return JSONArray().also { out ->
            if (system.isNotBlank()) {
                messages.put(JSONObject().put("role", instructionRole).put("content", system))
            }
            var index = 0
            while (index < normalized.size) {
                when (val message = normalized[index]) {
                    is AgentMessage.System -> index++
                    is AgentMessage.User -> {
                        out.put(serializeChatUser(message))
                        index++
                    }
                    is AgentMessage.Assistant -> {
                        out.put(serializeChatAssistant(message, compat))
                        index++
                    }
                    is AgentMessage.ToolResult -> {
                        val batchImages = mutableListOf<AgentModelClient.ModelImage>()
                        while (index < normalized.size && normalized[index] is AgentMessage.ToolResult) {
                            val toolMsg = normalized[index] as AgentMessage.ToolResult
                            val content = if (toolMsg.content.isBlank() && toolMsg.images.isNotEmpty()) {
                                "(see attached image)"
                            } else {
                                toolMsg.content
                            }
                            out.put(
                                JSONObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", toolMsg.toolCallId)
                                    .put("content", content),
                            )
                            toolMsg.images.filterTo(batchImages) { it.reference.isNotBlank() }
                            index++
                        }
                        if (batchImages.isNotEmpty()) {
                            out.put(serializeToolResultImagesUser(batchImages))
                        }
                    }
                }
            }
        }
    }

    fun responsesInstructions(source: JSONArray): String =
        collectInstructions(source, RESPONSES_INSTRUCTION_ROLES)

    private fun adaptAssistantMessage(message: JSONObject, compat: OpenAiChatProtocolCompat) {
        if (message.optString("role") != "assistant") return
        if (compat.normalizeOpencodeReasoningField &&
            message.has("reasoning") &&
            !message.has("reasoning_content")
        ) {
            message.put("reasoning_content", message.optString("reasoning"))
            message.remove("reasoning")
        }
        if (compat.requiresReasoningContentOnAssistantMessages && !message.has("reasoning_content")) {
            message.put("reasoning_content", "")
        }
        val calls = message.optJSONArray("tool_calls") ?: return
        for (i in 0 until calls.length()) {
            val function = calls.optJSONObject(i)?.optJSONObject("function") ?: continue
            if (function.optString("arguments").isBlank()) function.put("arguments", "{}")
        }
    }

    private fun downgradeUserImageParts(message: JSONObject) {
        if (message.optString("role") != "user") return
        val content = message.opt("content") as? JSONArray ?: return
        val converted = JSONArray()
        var previousWasPlaceholder = false
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            when (part.optString("type")) {
                "image_url", "input_image" -> {
                    if (!previousWasPlaceholder) {
                        converted.put(JSONObject().put("type", "text").put("text", NON_VISION_USER_IMAGE_PLACEHOLDER))
                        previousWasPlaceholder = true
                    }
                }
                "text", "input_text" -> {
                    val text = part.optString("text")
                    converted.put(part)
                    previousWasPlaceholder = text == NON_VISION_USER_IMAGE_PLACEHOLDER
                }
                else -> converted.put(part)
            }
        }
        message.put("content", converted)
    }

    private fun normalizeToolCallIds(messages: JSONArray, compat: OpenAiChatProtocolCompat) {
        val format = compat.toolCallIdFormat
        val reserved = ChatToolCallHistory.referencedIds(messages).toMutableSet()
        val idMap = linkedMapOf<String, String>()
        var changed = false
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optString("role") != "assistant") continue
            val calls = message.optJSONArray("tool_calls") ?: continue
            for (callIndex in 0 until calls.length()) {
                val call = calls.optJSONObject(callIndex) ?: continue
                val original = call.optString("id")
                if (original.isBlank()) continue
                val candidate = when (format) {
                    OpenAiChatToolCallIdFormat.STANDARD -> normalizeChatToolCallId(original)
                    OpenAiChatToolCallIdFormat.ALNUM_9 -> normalizeAlnum9ToolCallId(original)
                }
                if (candidate == original) continue
                changed = true
                val resolved = idMap.getOrPut(original) {
                    when (format) {
                        OpenAiChatToolCallIdFormat.STANDARD ->
                            allocateUniqueNormalizedId(candidate, original, reserved, CHAT_MAX_PIPE_TOOL_ID_LEN)
                        OpenAiChatToolCallIdFormat.ALNUM_9 ->
                            allocateUniqueAlnum9Id(candidate, original, reserved)
                    }
                }
                call.put("id", resolved)
            }
        }
        if (!changed) return
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optString("role") != "tool") continue
            val original = message.optString("tool_call_id")
            val mapped = idMap[original] ?: continue
            message.put("tool_call_id", mapped)
        }
    }

    private fun serializeToolResultImagesUser(images: List<AgentModelClient.ModelImage>): JSONObject {
        val parts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "Attached image(s) from tool result:"))
        images.forEach { image ->
            parts.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", image.reference)),
            )
        }
        return JSONObject()
            .put("role", "user")
            .put("content", parts)
    }

    private val DEFAULT_CHAT_COMPAT = OpenAiChatProtocolCompat(
        sourceType = "",
        dialectLabel = "OpenAI",
        thinkingFormat = OpenAiChatThinkingFormat.OPENAI_EFFORT,
    )

    private fun serializeChatAssistant(
        message: AgentMessage.Assistant,
        compat: OpenAiChatProtocolCompat,
    ): JSONObject {
        val text = message.textContent
        val calls = message.blocks.filterIsInstance<AgentAssistantBlock.ToolCall>()
        val replay = message.replayState as? ProviderReplayState.OpenAiChatReasoning
        return JSONObject()
            .put("role", "assistant")
            .also { target ->
                val detailsArray = replay?.detailsJson
                    ?.let { raw -> runCatching { JSONArray(raw) }.getOrNull() }
                    ?.takeIf { it.length() > 0 }
                val reasoning = message.reasoningContent
                if (replay?.contentThinkingChunks == true && reasoning.isNotBlank()) {
                    val parts = JSONArray().put(
                        JSONObject()
                            .put("type", "thinking")
                            .put(
                                "thinking",
                                JSONArray().put(JSONObject().put("type", "text").put("text", reasoning)),
                            ),
                    )
                    if (text.isNotEmpty()) {
                        parts.put(JSONObject().put("type", "text").put("text", text))
                    }
                    target.put("content", parts)
                } else {
                    target.put("content", text)
                    // 仅按同源流式观测到的线协议格式回放思考，不从历史或跨模型文本臆造额外字段。
                    if (detailsArray != null) {
                        target.put("reasoning_details", detailsArray)
                    } else if (reasoning.isNotBlank()) {
                        val rawField = replay?.field
                        if (rawField != null) {
                            val field = if (compat.normalizeOpencodeReasoningField && rawField == "reasoning") {
                                "reasoning_content"
                            } else {
                                rawField
                            }
                            target.put(field, reasoning)
                        }
                    }
                }
                if (compat.requiresReasoningContentOnAssistantMessages && !target.has("reasoning_content")) {
                    target.put("reasoning_content", "")
                }
                if (calls.isNotEmpty()) {
                    target.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            calls.forEachIndexed { index, call ->
                                array.put(
                                    JSONObject()
                                        .put("id", call.id.ifBlank { "tool_call_$index" })
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", call.name)
                                                .put("arguments", call.argumentsJson.ifBlank { "{}" }),
                                        ),
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    private fun allocateUniqueAlnum9Id(
        candidate: String,
        original: String,
        reserved: MutableSet<String>,
    ): String {
        if (reserved.add(candidate)) return candidate
        var attempt = 1
        while (true) {
            val next = normalizeAlnum9ToolCallId(original, attempt)
            if (reserved.add(next)) return next
            attempt++
        }
    }

    private fun shortHexHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(8) {
            for (i in 0 until 4) {
                append(String.format("%02x", digest[i].toInt() and 0xff))
            }
        }
    }

    private fun collectInstructions(source: JSONArray, roles: Set<String>): String =
        buildList {
            for (index in 0 until source.length()) {
                val message = source.optJSONObject(index) ?: continue
                if (message.optString("role") !in roles) continue
                providerMessageText(message.opt("content"))
                    .trim()
                    .takeIf(String::isNotEmpty)
                    ?.let(::add)
            }
        }.joinToString("\n\n")

    private val SYSTEM_ROLES = setOf("system")
    private val RESPONSES_INSTRUCTION_ROLES = setOf("system", "developer")
}
