package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.AgentAssistantBlock
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.AgentUserContentPart
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.DshSidecarModelSync
import io.github.mangi.eta.kernel.EtaSidecarManager
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把 Eta 的模型请求桥接到 V8 侧车里由 DSH 插件注册的 `ctx.llm` adapter。
 * 只依赖 DSH 的公开协议（listModels / prepareCall / StreamChunk），不写死任何插件或模型名，
 * 插件升级后只要继续遵守 DSH 适配器契约即可直接工作。
 */
private val RETRYABLE_FAILURE_CODES = setOf("TIMEOUT", "TRANSPORT", "SERVER", "STREAM_CUT", "EMPTY_RESPONSE")

internal object DshSidecarProvider : AgentProviderClient {
    private const val OWNER_ID = "eta-agent-model"
    private const val METHOD_STREAM = "llm.stream"

    override val id: String = "dsh_sidecar"

    override val capabilities: ProviderCapabilities = ProviderCapabilities(
        endpoint = EndpointKind.CHAT_COMPLETIONS,
        toolResultImages = false,
    )

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val options = DshRequestProjection.generateOptions(request)
        runController.throwIfCancelled()
        onEvent(ProviderEvent.RequestStarted)
        onEvent(ProviderEvent.ResponseHeaders(200))
        val assembler = DshStreamAssembler(runController, onEvent, request.messages)
        var sawDone = false
        EtaSidecarManager.stream(OWNER_ID, METHOD_STREAM, options.toString()) { rawLine ->
            if (rawLine.isBlank()) return@stream
            val event = runCatching { JSONObject(rawLine) }.getOrElse {
                throw AgentModelFailure("DSH_STREAM_INVALID", true, "DSH 模型插件返回了无法解析的流事件。")
            }
            when (event.optString("type")) {
                "chunk" -> event.optJSONObject("chunk")?.let { assembler.onChunk(it) }
                "error" -> {
                    val error = event.optJSONObject("error")
                    throw AgentModelFailure(
                        code = error?.optString("code")?.takeIf(String::isNotBlank) ?: "DSH_LLM_ERROR",
                        retryable = false,
                        message = error?.optString("message")?.takeIf(String::isNotBlank) ?: "DSH 模型插件调用失败。",
                    )
                }
                "done" -> sawDone = true
            }
        }
        if (!assembler.finished) {
            throw AgentModelFailure.incompleteStream(
                if (sawDone) "DSH 模型插件流已关闭，但未返回 finish 事件。"
                else "DSH 模型插件响应流提前中断。"
            )
        }
        val assistantMessage = assembler.buildAssistantMessage()
        onEvent(ProviderEvent.Completed(assistantMessage.rawStopReason.ifBlank { null }))
        return ProviderResponse(assistantMessage)
    }
}

internal object DshRequestProjection {
    fun generateOptions(request: ProviderRequest): JSONObject {
        val config = request.effectiveConfig
        val delimiter = config.model.indexOf(DshSidecarModelSync.ROUTE_DELIMITER)
        if (delimiter <= 0 || delimiter + DshSidecarModelSync.ROUTE_DELIMITER.length >= config.model.length) {
            throw AgentModelFailure(
                "DSH_MODEL_ROUTE_INVALID",
                false,
                "当前模型缺少 DSH 路由前缀，请在“DSH 插件模型”中选择插件提供的模型。",
            )
        }
        val route = config.model.substring(0, delimiter)
        val modelId = config.model.substring(delimiter + DshSidecarModelSync.ROUTE_DELIMITER.length)
        val options = JSONObject()
            .put("provider", route)
            .put("model", modelId)
            .put("sessionId", request.sessionId)
            .put("messages", projectMessages(legacyMessagesJson(request.messages)))
        if (request.purpose.allowsTools) {
            val tools = projectTools(request.effectiveTools)
            if (tools.length() > 0) options.put("tools", tools)
        }
        config.knownMaxOutputTokens?.let { options.put("maxTokens", it) }
        val effort = config.effectiveReasoningEffort
        if (effort != ReasoningEffort.DEFAULT) options.put("reasoningEffort", effort.wireValue)
        return options
    }

    private fun legacyMessagesJson(messages: List<AgentMessage>): JSONArray {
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
                            calls.put(JSONObject()
                                .put("id", block.id)
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", block.name)
                                    .put("arguments", block.argumentsJson)))
                        }
                    }
                    val item = JSONObject()
                        .put("role", "assistant")
                        .put("content", message.textContent)
                        .put("reasoning_content", message.reasoningContent)
                    if (calls.length() > 0) item.put("tool_calls", calls)
                    result.put(item)
                }
                is AgentMessage.ToolResult -> result.put(JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", message.toolCallId)
                    .put("name", message.toolName)
                    .put("content", message.content)
                    .put("is_error", message.isError))
            }
        }
        return result
    }

    private fun projectMessages(source: JSONArray): JSONArray {
        val result = JSONArray()
        for (index in 0 until source.length()) {
            val message = source.optJSONObject(index) ?: continue
            val role = message.optString("role").trim().lowercase()
            if (role.isEmpty()) continue
            when (role) {
                "tool" -> {
                    val callId = message.optString("tool_call_id").trim()
                    if (callId.isEmpty()) continue
                    val blocks = contentBlocks(message.opt("content"))
                    result.put(JSONObject()
                        .put("role", "tool")
                        .put("toolCallId", callId)
                        .put("content", blocks)
                        .put("isError", message.optBoolean("is_error", false)))
                }
                "assistant" -> {
                    val blocks = contentBlocks(message.opt("content"))
                    val reasoning = message.optString("reasoning_content")
                        .ifBlank { message.optString("reasoning") }
                    if (reasoning.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "reasoning").put("text", reasoning))
                    }
                    val calls = message.optJSONArray("tool_calls")
                    if (calls != null) {
                        for (callIndex in 0 until calls.length()) {
                            val call = calls.optJSONObject(callIndex) ?: continue
                            val function = call.optJSONObject("function") ?: continue
                            val name = function.optString("name").trim()
                            if (name.isEmpty()) continue
                            val arguments = when (val raw = function.opt("arguments")) {
                                is JSONObject -> raw.toString()
                                is JSONArray -> raw.toString()
                                is String -> raw.takeIf(String::isNotBlank) ?: "{}"
                                else -> "{}"
                            }
                            blocks.put(JSONObject()
                                .put("type", "tool-call")
                                .put("id", call.optString("id"))
                                .put("name", name)
                                .put("arguments", arguments))
                        }
                    }
                    val projected = JSONObject().put("role", "assistant").put("content", blocks)
                    if (reasoning.isNotEmpty()) projected.put("reasoning_content", reasoning)
                    result.put(projected)
                }
                else -> {
                    val blocks = contentBlocks(message.opt("content"))
                    if (blocks.length() == 0 && role == "system") continue
                    result.put(JSONObject().put("role", role).put("content", blocks))
                }
            }
        }
        return result
    }

    private fun contentBlocks(content: Any?): JSONArray {
        val blocks = JSONArray()
        when (content) {
            is String -> if (content.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", content))
            is JSONArray -> for (index in 0 until content.length()) {
                val part = content.opt(index)
                if (part is String) {
                    if (part.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", part))
                    continue
                }
                val item = part as? JSONObject ?: continue
                when (item.optString("type")) {
                    "text", "input_text", "output_text" -> {
                        val text = item.optString("text")
                        if (text.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", text))
                    }
                    "image_url", "input_image" -> {
                        val url = imageUrl(item)
                        if (url.isNotEmpty()) {
                            blocks.put(JSONObject()
                                .put("type", "image")
                                .put("attachment", JSONObject().put("url", url)))
                        }
                    }
                    "image" -> {
                        val url = imageUrl(item)
                        if (url.isNotEmpty()) {
                            blocks.put(JSONObject()
                                .put("type", "image")
                                .put("attachment", JSONObject().put("url", url)))
                        }
                    }
                }
            }
            is JSONObject -> {
                val text = content.optString("text")
                if (text.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", text))
            }
        }
        return blocks
    }

    private fun imageUrl(part: JSONObject): String {
        val snake = part.opt("image_url")
        val url = when (snake) {
            is JSONObject -> snake.optString("url")
            is String -> snake
            else -> ""
        }
        if (url.isNotBlank()) return url
        val inline = part.optString("url").ifBlank { part.optString("image_url") }
        if (inline.isNotBlank()) return inline
        val source = part.optJSONObject("source") ?: return ""
        return source.optString("url").ifBlank { source.optString("data") }
    }

    private fun projectTools(source: List<AgentToolDefinition>): JSONArray {
        val result = JSONArray()
        for (definition in source) {
            val name = definition.name.trim()
            if (name.isEmpty()) continue
            val parameters = runCatching { definition.parametersObject() }
                .getOrElse { JSONObject().put("type", "object").put("properties", JSONObject()) }
            result.put(JSONObject()
                .put("name", name)
                .put("description", definition.description)
                .put("parameters", parameters))
        }
        return result
    }
}

internal class DshStreamAssembler(
    private val runController: AgentRunController,
    private val onEvent: (ProviderEvent) -> Unit,
    private val requestMessages: List<AgentMessage>,
) {
    var finished: Boolean = false
        private set
    private var finishReason: String? = null
    private var usage: AgentTokenUsage? = null
    private var nextContentIndex = 0
    private val kinds = mutableMapOf<Int, AssistantBlockKind>()
    private val contentIndexes = mutableMapOf<Int, Int>()
    private val ended = mutableSetOf<Int>()
    private val textBlocks = mutableMapOf<Int, StringBuilder>()
    private val reasoningBlocks = mutableMapOf<Int, StringBuilder>()
    private val toolBlocks = mutableMapOf<Int, ToolBlockState>()

    fun onChunk(chunk: JSONObject) {
        when (chunk.optString("type")) {
            "block-start" -> {
                val index = chunk.optInt("index", -1)
                if (index < 0) return
                kindOf(chunk.optString("blockType"))?.let { ensureBlock(index, it) }
            }
            "text-delta" -> {
                val index = chunk.optInt("index", -1)
                val delta = chunk.optString("text")
                if (index >= 0 && delta.isNotEmpty()) {
                    ensureBlock(index, AssistantBlockKind.TEXT)
                    textBlocks.getOrPut(index) { StringBuilder() }.append(delta)
                    onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, requireContentIndex(index), delta))
                }
            }
            "reasoning-delta" -> {
                val index = chunk.optInt("index", -1)
                val delta = chunk.optString("text")
                if (index >= 0 && delta.isNotEmpty()) {
                    ensureBlock(index, AssistantBlockKind.THINKING)
                    reasoningBlocks.getOrPut(index) { StringBuilder() }.append(delta)
                    onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, requireContentIndex(index), delta))
                }
            }
            "tool-call-delta" -> {
                val index = chunk.optInt("index", -1)
                if (index < 0) return
                ensureBlock(index, AssistantBlockKind.TOOL_CALL)
                val state = toolBlocks.getOrPut(index) { ToolBlockState(requireContentIndex(index)) }
                chunk.optString("id").takeIf(String::isNotBlank)?.let { state.id = it }
                val nameDelta = chunk.optString("name")
                if (nameDelta.isNotEmpty()) state.name.append(nameDelta)
                val argsDelta = chunk.optString("argumentsDelta").ifEmpty { chunk.optString("delta") }
                if (argsDelta.isNotEmpty()) {
                    state.arguments.append(argsDelta)
                    onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TOOL_CALL, state.contentIndex, argsDelta))
                }
            }
            "block-end" -> {
                val index = chunk.optInt("index", -1)
                val block = chunk.optJSONObject("block")
                if (index >= 0 && block != null) onBlockEnd(index, block)
            }
            "usage" -> parseUsage(chunk.optJSONObject("usage"))?.let {
                usage = it
                onEvent(ProviderEvent.Usage(it))
            }
            "finish" -> onFinish(chunk.optJSONObject("reason"))
        }
    }

    private fun onBlockEnd(index: Int, block: JSONObject) {
        val kind = kindOf(block.optString("type")) ?: return
        ensureBlock(index, kind)
        when (kind) {
            AssistantBlockKind.TEXT -> {
                val finalText = block.optString("text")
                val current = textBlocks.getOrPut(index) { StringBuilder() }
                if (current.isEmpty() && finalText.isNotEmpty()) {
                    current.append(finalText)
                    onEvent(ProviderEvent.BlockDelta(kind, requireContentIndex(index), finalText))
                }
                emitBlockEndOnce(index, kind, content = current.toString())
            }
            AssistantBlockKind.THINKING -> {
                val finalText = block.optString("text").ifBlank { block.optString("reasoning") }
                val current = reasoningBlocks.getOrPut(index) { StringBuilder() }
                if (current.isEmpty() && finalText.isNotEmpty()) {
                    current.append(finalText)
                    onEvent(ProviderEvent.BlockDelta(kind, requireContentIndex(index), finalText))
                }
                emitBlockEndOnce(index, kind, content = current.toString())
            }
            AssistantBlockKind.TOOL_CALL -> {
                val state = toolBlocks.getOrPut(index) { ToolBlockState(requireContentIndex(index)) }
                block.optString("id").takeIf(String::isNotBlank)?.let { state.id = it }
                block.optString("name").takeIf(String::isNotBlank)?.let {
                    if (state.name.isEmpty()) state.name.append(it)
                }
                val finalArgs = when (val raw = block.opt("arguments")) {
                    is String -> raw
                    is JSONObject -> raw.toString()
                    else -> ""
                }
                if (state.arguments.isEmpty() && finalArgs.isNotEmpty()) {
                    state.arguments.append(finalArgs)
                    onEvent(ProviderEvent.BlockDelta(kind, state.contentIndex, finalArgs))
                }
                emitBlockEndOnce(
                    index,
                    kind,
                    blockId = state.id.takeIf(String::isNotBlank),
                    name = state.name.toString().trim().ifBlank { null },
                    content = state.arguments.toString(),
                )
            }
        }
    }

    private fun onFinish(reason: JSONObject?) {
        if (finished) return
        val kind = reason?.optString("kind").orEmpty()
        finishReason = when (kind) {
            "stop" -> "stop"
            "tool-calls", "tool_calls", "tool_use" -> "tool_calls"
            "max-tokens", "max_tokens", "length" -> "length"
            "content-filter", "content_filter", "refusal" -> "content_filter"
            "aborted" -> {
                runController.throwIfCancelled()
                val message = reason?.optJSONObject("failure")?.optString("message")
                    ?.takeIf(String::isNotBlank) ?: "模型生成已中止。"
                throw AgentModelFailure("DSH_ABORTED", false, message)
            }
            "error" -> {
                val failure = reason?.optJSONObject("failure")
                val code = failure?.optString("code")?.takeIf(String::isNotBlank) ?: "DSH_LLM_ERROR"
                val message = failure?.optString("message")?.takeIf(String::isNotBlank) ?: "DSH 模型插件返回错误。"
                throw AgentModelFailure(
                    code = code,
                    retryable = code in RETRYABLE_FAILURE_CODES,
                    message = message,
                )
            }
            "" -> "stop"
            else -> throw AgentModelFailure(
                "DSH_FINISH_UNSUPPORTED",
                false,
                "DSH 模型插件返回了当前不支持的结束原因：$kind",
            )
        }
        finalizeBlocks()
        finished = true
    }

    private fun finalizeBlocks() {
        kinds.keys.filterNot(ended::contains).sortedBy(::requireContentIndex).forEach { index ->
            when (kinds.getValue(index)) {
                AssistantBlockKind.TEXT -> emitBlockEndOnce(
                    index,
                    AssistantBlockKind.TEXT,
                    content = textBlocks[index]?.toString().orEmpty(),
                )
                AssistantBlockKind.THINKING -> emitBlockEndOnce(
                    index,
                    AssistantBlockKind.THINKING,
                    content = reasoningBlocks[index]?.toString().orEmpty(),
                )
                AssistantBlockKind.TOOL_CALL -> toolBlocks[index]?.let { state ->
                    emitBlockEndOnce(
                        index,
                        AssistantBlockKind.TOOL_CALL,
                        blockId = state.id.takeIf(String::isNotBlank),
                        name = state.name.toString().trim().ifBlank { null },
                        content = state.arguments.toString(),
                    )
                }
            }
        }
    }

    private fun ensureBlock(index: Int, kind: AssistantBlockKind) {
        if (kinds.containsKey(index)) return
        val contentIndex = nextContentIndex++
        kinds[index] = kind
        contentIndexes[index] = contentIndex
        when (kind) {
            AssistantBlockKind.TEXT -> textBlocks[index] = StringBuilder()
            AssistantBlockKind.THINKING -> reasoningBlocks[index] = StringBuilder()
            AssistantBlockKind.TOOL_CALL -> {}
        }
        onEvent(ProviderEvent.BlockStart(kind, contentIndex))
    }

    private fun emitBlockEndOnce(
        index: Int,
        kind: AssistantBlockKind,
        blockId: String? = null,
        name: String? = null,
        content: String = "",
    ) {
        if (!ended.add(index)) return
        onEvent(ProviderEvent.BlockEnd(
            kind = kind,
            index = requireContentIndex(index),
            blockId = blockId,
            name = name,
            content = content,
        ))
    }

    private fun requireContentIndex(index: Int): Int =
        contentIndexes[index] ?: error("missing content index for DSH block $index")

    private fun kindOf(type: String): AssistantBlockKind? = when (type) {
        "text" -> AssistantBlockKind.TEXT
        "reasoning" -> AssistantBlockKind.THINKING
        "tool-call", "tool_call" -> AssistantBlockKind.TOOL_CALL
        else -> null
    }

    private fun parseUsage(raw: JSONObject?): AgentTokenUsage? {
        raw ?: return null
        fun int(key: String): Int? = when (val value = raw.opt(key)) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }
        val parsed = AgentTokenUsage(
            contextTokens = int("totalTokens"),
            inputTokens = int("inputTokens"),
            outputTokens = int("outputTokens"),
            reasoningTokens = int("reasoningTokens"),
            cachedTokens = int("cacheReadTokens"),
            cacheWriteTokens = int("cacheWriteTokens"),
        )
        return parsed.takeUnless { it.isEmpty }
    }

    fun buildAssistantMessage(): AgentMessage.Assistant {
        val existingIds = requestMessages.asSequence()
            .filterIsInstance<AgentMessage.Assistant>()
            .flatMap { it.blocks.asSequence() }
            .filterIsInstance<AgentAssistantBlock.ToolCall>()
            .map { it.id }
            .toMutableSet()
        val prefix = "call_dsh_${UUID.randomUUID().toString().replace("-", "")}_"
        val combined = mutableListOf<Pair<Int, AgentAssistantBlock>>()
        textBlocks.forEach { (index, text) ->
            if (text.isNotEmpty()) combined += requireContentIndex(index) to AgentAssistantBlock.Text(text.toString())
        }
        reasoningBlocks.forEach { (index, text) ->
            if (text.isNotEmpty()) combined += requireContentIndex(index) to AgentAssistantBlock.Thinking(text.toString())
        }
        toolBlocks.entries.sortedBy { it.value.contentIndex }.forEachIndexed { index, (_, state) ->
            var id = state.id.trim()
            if (id.isEmpty() || id in existingIds) {
                var candidate: String
                var suffix = index
                do {
                    candidate = "$prefix${suffix++}"
                } while (!existingIds.add(candidate))
                id = candidate
            } else {
                existingIds.add(id)
            }
            combined += state.contentIndex to AgentAssistantBlock.ToolCall(
                id = id,
                name = state.name.toString().trim(),
                argumentsJson = state.arguments.toString().ifBlank { "{}" },
            )
        }
        return AgentMessage.Assistant(
            blocks = combined.sortedBy { it.first }.map { it.second },
            stopReason = AssistantStopReason.fromWireValue(finishReason),
            rawStopReason = finishReason.orEmpty(),
        )
    }

    private data class ToolBlockState(
        val contentIndex: Int,
        var id: String = "",
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
    )
}
