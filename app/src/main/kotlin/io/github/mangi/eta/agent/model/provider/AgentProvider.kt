package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentUserContentPart
import io.github.mangi.eta.agent.model.AgentAssistantBlock
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.format.CitationSource
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.data.provider.ProviderConnectionProfile

internal interface AgentProviderClient {
    val id: String
    val capabilities: ProviderCapabilities

    fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit = {}
    ): ProviderResponse
}

internal data class ProviderCapabilities(
    val endpoint: EndpointKind,
    val toolResultImages: Boolean = false,
)

internal enum class EndpointKind {
    CHAT_COMPLETIONS,
    RESPONSES,
    ANTHROPIC_MESSAGES,
    GEMINI_INTERACTIONS,
    GEMINI_GENERATE_CONTENT,
    VERTEX_GENERATE_CONTENT,
}

internal enum class ProviderRequestPurpose {
    CHAT, COMPACTION, REPLY_REWRITE, TRANSCRIPT_REFINE, TITLE_GENERATION, AUTO_REVIEW, EVOLUTION;

    val allowsTools: Boolean get() = this == CHAT
}

internal data class ProviderRequest(
    val config: AgentModelClient.ModelConfig,
    val messages: List<AgentMessage>,
    val tools: List<AgentToolDefinition> = emptyList(),
    val sessionId: String = java.util.UUID.randomUUID().toString(),
    val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    val toolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
) {
    val effectiveConfig: AgentModelClient.ModelConfig get() {
        val connected = ProviderConnectionProfile.forAuthMode(config.authMode)?.let { profile ->
            config.copy(
                baseUrl = profile.baseUrl,
                providerType = profile.providerType,
                providerSourceType = profile.sourceType,
                openAiEndpointMode = profile.endpointMode,
                apiKey = "",
            )
        } ?: config
        return if (!purpose.allowsTools && purpose != ProviderRequestPurpose.COMPACTION) {
            connected.copy(hostedWebSearchEnabled = false, extraBodyJson = "", customBody = emptyList())
        } else connected
    }

    val effectiveTools: List<AgentToolDefinition> get() =
        if (purpose.allowsTools || purpose == ProviderRequestPurpose.COMPACTION) tools else emptyList()
}

internal data class ProviderResponse(
    val assistantMessage: AgentMessage.Assistant,
) {
    val stopReason: AssistantStopReason
        get() = assistantMessage.stopReason
}

internal enum class AssistantStopReason {
    END_TURN,
    TOOL_USE,
    OUTPUT_LIMIT,
    CONTENT_FILTER,
    UNKNOWN;

    companion object {
        fun fromWireValue(value: String?): AssistantStopReason =
            when (value?.trim()?.lowercase()) {
                "stop", "end_turn" -> END_TURN
                "tool_calls", "tool_use" -> TOOL_USE
                "length", "max_tokens" -> OUTPUT_LIMIT
                "content_filter", "refusal" -> CONTENT_FILTER
                else -> UNKNOWN
            }
    }
}

internal enum class AssistantBlockKind {
    TEXT,
    THINKING,
    TOOL_CALL,
}

internal sealed interface ProviderEvent {
    data object RequestStarted : ProviderEvent

    data class ResponseHeaders(
        val httpCode: Int
    ) : ProviderEvent

    data class BlockStart(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
    ) : ProviderEvent

    data class BlockDelta(
        val kind: AssistantBlockKind,
        val index: Int,
        val delta: String,
    ) : ProviderEvent

    data class BlockEnd(
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
        val content: String = "",
        val replaceContent: Boolean = false,
        val sources: List<CitationSource> = emptyList(),
    ) : ProviderEvent

    data class Usage(
        val usage: AgentTokenUsage,
        val contextInputTokens: Int? = usage.inputTokens,
    ) : ProviderEvent

    data class HostedToolStarted(
        val id: String,
        val name: String,
    ) : ProviderEvent

    data class HostedToolFinished(
        val id: String,
        val name: String,
        val success: Boolean,
    ) : ProviderEvent

    data class Completed(
        val reason: String?
    ) : ProviderEvent
}


/** 将旧式 JSON 消息数组转换为运行时强类型消息，供审查/进化/宿主等内部一次性调用复用。 */
internal fun legacyProviderMessagesToTyped(source: org.json.JSONArray): List<AgentMessage> {
    val result = ArrayList<AgentMessage>(source.length())
    for (index in 0 until source.length()) {
        val item = source.optJSONObject(index) ?: continue
        val role = item.optString("role").trim().lowercase()
        val content = item.opt("content")
        val text = when (content) {
            is String -> content
            is org.json.JSONArray -> buildString {
                for (partIndex in 0 until content.length()) {
                    when (val part = content.opt(partIndex)) {
                        is String -> append(part)
                        is org.json.JSONObject -> append(part.optString("text"))
                    }
                }
            }
            is org.json.JSONObject -> content.optString("text")
            else -> ""
        }
        when (role) {
            "system", "developer" -> result += AgentMessage.System(content = text)
            "assistant" -> {
                val blocks = ArrayList<AgentAssistantBlock>()
                if (text.isNotEmpty()) blocks += AgentAssistantBlock.Text(text)
                val reasoning = item.optString("reasoning_content").ifBlank { item.optString("reasoning") }
                if (reasoning.isNotEmpty()) blocks += AgentAssistantBlock.Thinking(reasoning)
                item.optJSONArray("tool_calls")?.let { calls ->
                    for (callIndex in 0 until calls.length()) {
                        val call = calls.optJSONObject(callIndex) ?: continue
                        val function = call.optJSONObject("function") ?: continue
                        val name = function.optString("name").trim()
                        if (name.isEmpty()) continue
                        val arguments = when (val raw = function.opt("arguments")) {
                            is org.json.JSONObject -> raw.toString()
                            is org.json.JSONArray -> raw.toString()
                            is String -> raw.ifBlank { "{}" }
                            else -> "{}"
                        }
                        blocks += AgentAssistantBlock.ToolCall(call.optString("id"), name, arguments)
                    }
                }
                result += AgentMessage.Assistant(blocks = blocks)
            }
            "tool" -> result += AgentMessage.ToolResult(
                toolCallId = item.optString("tool_call_id"),
                content = text,
                toolName = item.optString("name"),
                isError = item.optBoolean("is_error", false),
            )
            else -> result += AgentMessage.User(parts = listOf(AgentUserContentPart.Text(text)))
        }
    }
    return result
}
