package io.github.mangi.eta.agent.model.provider.openai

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
    ): JSONArray {
        val system = collectInstructions(source, SYSTEM_ROLES)
        val copied = JSONArray().also { messages ->
            for (index in 0 until source.length()) {
                val item = source.opt(index)
                messages.put(if (item is JSONObject) JSONObject(item.toString()) else item)
            }
        }
        // system 合并前保留原始边界，不能把跨消息的工具结果误配为完整批次。
        ChatToolCallHistory.repairCompleteBatches(copied)
        if (compat != null) {
            normalizeToolCallIds(copied, compat)
        }
        val instructionRole = if (compat?.supportsDeveloperRole == true) "developer" else "system"
        return JSONArray().also { messages ->
            if (system.isNotBlank()) {
                messages.put(JSONObject().put("role", instructionRole).put("content", system))
            }
            for (index in 0 until copied.length()) {
                val message = copied.optJSONObject(index) ?: continue
                if (message.optString("role") !in SYSTEM_ROLES) {
                    STRIP_FIELDS.forEach(message::remove)
                    if (!supportsImages) downgradeUserImageParts(message)
                    if (compat != null) adaptAssistantMessage(message, compat)
                    messages.put(message)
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

    private fun normalizeChatToolCallId(id: String): String {
        if (!id.contains('|')) return id
        val callId = id.substringBefore('|').replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
        val itemId = id.substringAfter('|').replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
        val combined = when {
            callId.isNotEmpty() && itemId.isNotEmpty() -> "${callId}_$itemId"
            callId.isNotEmpty() -> callId
            itemId.isNotEmpty() -> itemId
            else -> "call"
        }
        if (combined.length <= CHAT_MAX_PIPE_TOOL_ID_LEN) return combined
        val hash = shortHexHash(id)
        val prefix = callId.ifEmpty { combined }
            .take((CHAT_MAX_PIPE_TOOL_ID_LEN - hash.length - 1).coerceAtLeast(1))
            .trimEnd('_')
            .ifEmpty { "call" }
        return "${prefix}_$hash"
    }

    private fun allocateUniqueNormalizedId(
        candidate: String,
        original: String,
        reserved: MutableSet<String>,
        maxLength: Int,
    ): String {
        if (reserved.add(candidate)) return candidate
        val hash = shortHexHash(original)
        var attempt = 0
        while (true) {
            val suffix = if (attempt == 0) "_$hash" else "_${hash}_$attempt"
            val maxPrefix = (maxLength - suffix.length).coerceAtLeast(1)
            val basePrefix = candidate.take(maxPrefix).trimEnd('_')
                .ifEmpty { "call".take(maxPrefix) }
            val candidateWithHash = basePrefix + suffix
            if (reserved.add(candidateWithHash)) return candidateWithHash
            attempt++
        }
    }

    private fun normalizeAlnum9ToolCallId(id: String, attempt: Int = 0): String {
        if (attempt == 0 && ALNUM_9_TOOL_ID_REGEX.matches(id)) return id
        val input = if (attempt == 0) id else "$id#$attempt"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(9) {
            for (i in 0 until 9) {
                val value = digest[i].toInt() and 0xff
                append(ALNUM_ALPHABET[value % ALNUM_ALPHABET.length])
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
