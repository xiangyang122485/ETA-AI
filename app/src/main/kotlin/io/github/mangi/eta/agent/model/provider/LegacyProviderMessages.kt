package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentAssistantBlock
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.AgentUserContentPart
import org.json.JSONArray
import org.json.JSONObject

/** 旧式插件/代理协议仍使用 OpenAI 风格 JSON 消息，宿主边界统一在此转换。 */
internal fun legacyMessagesJson(messages: List<AgentMessage>): JSONArray {
    val result = JSONArray()
    for (message in messages) {
        when (message) {
            is AgentMessage.System -> result.put(JSONObject().put("role", "system").put("content", message.content))
            is AgentMessage.User -> {
                val parts = JSONArray()
                for (part in message.parts) {
                    when (part) {
                        is AgentUserContentPart.Text -> parts.put(JSONObject().put("type", "text").put("text", part.text))
                        is AgentUserContentPart.Image -> parts.put(
                            JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", part.reference)),
                        )
                    }
                }
                result.put(JSONObject().put("role", "user").put("content", parts))
            }
            is AgentMessage.Assistant -> {
                val calls = JSONArray()
                for (block in message.blocks) {
                    if (block is AgentAssistantBlock.ToolCall) {
                        calls.put(
                            JSONObject()
                                .put("id", block.id)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", block.name).put("arguments", block.argumentsJson),
                                ),
                        )
                    }
                }
                val item = JSONObject()
                    .put("role", "assistant")
                    .put("content", message.textContent)
                    .put("reasoning_content", message.reasoningContent)
                if (calls.length() > 0) item.put("tool_calls", calls)
                result.put(item)
            }
            is AgentMessage.ToolResult -> result.put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", message.toolCallId)
                    .put("name", message.toolName)
                    .put("content", message.content)
                    .put("is_error", message.isError),
            )
        }
    }
    return result
}

internal fun legacyToolsJson(tools: List<AgentToolDefinition>): JSONArray =
    JSONArray().also { array -> tools.forEach { array.put(it.toOpenAiToolJson()) } }

internal fun legacyAssistantMessageFromJson(raw: JSONObject): AgentMessage.Assistant =
    legacyProviderMessagesToTyped(JSONArray().put(raw)).filterIsInstance<AgentMessage.Assistant>().firstOrNull()
        ?: AgentMessage.Assistant(blocks = emptyList())
