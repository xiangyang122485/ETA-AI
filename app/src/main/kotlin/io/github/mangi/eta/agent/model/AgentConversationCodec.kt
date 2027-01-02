package io.github.mangi.eta.agent.model

import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AnthropicEphemeralState
import io.github.mangi.eta.agent.model.provider.gemini.GeminiEphemeralState
import io.github.mangi.eta.agent.model.provider.openai.ResponsesEphemeralState

/** Provider JSON 与 Eta 稳定会话 DTO 之间的转换；脱敏不改变普通文本与工具批次。 */
internal object AgentConversationCodec {

    /**
     * 持久 journal 的硬预算。journal 是原始 transcript，只用于恢复与改写；
     * 模型上下文由已压缩的 history 承载，因此尾部窗口之外的旧事件可以安全丢弃。
     */
    const val MAX_JOURNAL_MESSAGES = 400
    const val MAX_JOURNAL_CHARS = 1_500_000

    /**
     * 持久 history 的硬预算。history 是下一次请求的模型上下文，正常由自动压缩控制；
     * 这里只是最后一道保险，避免压缩失灵时长会话无限增长到 OOM。
     */
    const val MAX_HISTORY_CHARS = 8_000_000

    private const val IMAGE_OMITTED_TEXT = "[图片观察已在当前回合使用，未写入持久会话]"
    private const val SENSITIVE_TOOL_OMITTED_TEXT =
        "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encodeTranscriptForStorage(messages: List<AgentModelClient.ConversationMessage>): String =
        json.encodeToString(messages.map(::sanitizeMessage))

    /**
     * 只保留 journal 尾部窗口，避免长会话无限增长。
     *
     * 未超限时原样返回；超限时从尾部向前累计，并把切点对齐到最近的 user 消息，
     * 保证不切断一轮对话。已有压缩摘要始终保留在结果首位。
     */
    fun trimJournal(
        messages: List<AgentModelClient.ConversationMessage>,
        maxMessages: Int = MAX_JOURNAL_MESSAGES,
        maxChars: Int = MAX_JOURNAL_CHARS,
    ): List<AgentModelClient.ConversationMessage> =
        trimToBudget(messages, maxMessages, maxChars)

    /**
     * history 只按字符预算裁剪，条数不设上限；切点仍对齐到 user，避免拆散工具批次。
     */
    fun trimHistory(
        messages: List<AgentModelClient.ConversationMessage>,
        maxChars: Int = MAX_HISTORY_CHARS,
    ): List<AgentModelClient.ConversationMessage> =
        trimToBudget(messages, Int.MAX_VALUE, maxChars)

    private fun trimToBudget(
        messages: List<AgentModelClient.ConversationMessage>,
        maxMessages: Int,
        maxChars: Int,
    ): List<AgentModelClient.ConversationMessage> {
        if (messages.isEmpty()) return messages
        var total = 0L
        for (message in messages) total += message.estimatedChars()
        if (messages.size <= maxMessages && total <= maxChars) return messages

        // 摘要会额外占一条，尾部预算先让出一格。
        val summary = messages.firstOrNull { it.contextSummary }
        val messageBudget = if (summary == null) maxMessages else (maxMessages - 1).coerceAtLeast(1)

        var start = messages.size
        var chars = 0L
        while (start > 0) {
            val candidate = messages[start - 1]
            val nextChars = chars + candidate.estimatedChars()
            val nextCount = messages.size - (start - 1)
            // 至少保留最后一条：单条消息本身超预算时不能把它拆开。
            if (nextCount > messageBudget || (nextChars > maxChars && start < messages.size)) break
            chars = nextChars
            start--
        }

        var aligned = start
        while (aligned < messages.size && messages[aligned].role != "user") aligned++
        // 尾部没有 user 时：优先回退到最后一个 user，保住完整的一轮（即使它单独超预算），
        // 否则有限条数预算回退到最后 N 条；只有字符预算时保留按字符算出的窗口。
        val lastUser = messages.indexOfLast { it.role == "user" }
        val fallbackStart = if (messageBudget >= messages.size) start
        else maxOf(0, messages.size - messageBudget)
        start = when {
            aligned < messages.size -> aligned
            lastUser >= 0 -> minOf(lastUser, start)
            else -> fallbackStart
        }

        val tail = messages.subList(start, messages.size).toList()
        return if (summary != null && tail.none { it.contextSummary }) listOf(summary) + tail else tail
    }

    private fun AgentModelClient.ConversationMessage.estimatedChars(): Long =
        content.length.toLong() + contentJson.length + reasoningContent.length +
            toolCallsJson.length + toolCallId.length + 64L

    /**
     * 流式读取 JSON 数组，只保留尾部窗口，避免把整份 41MB journal 解成对象图。
     * 纯 Kotlin 扫描，不依赖 Android API；单条坏消息跳过，不阻断其余消息。
     */
    fun decodeTranscriptTail(
        input: InputStream,
        maxMessages: Int = MAX_JOURNAL_MESSAGES,
        maxChars: Int = MAX_JOURNAL_CHARS,
    ): List<AgentModelClient.ConversationMessage> {
        val retained = ArrayDeque<String>()
        var retainedChars = 0
        val current = StringBuilder()
        var depth = 0
        var inString = false
        var escaped = false
        var inArray = false
        val reader = input.bufferedReader(Charsets.UTF_8)
        val buffer = CharArray(8_192)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            for (index in 0 until read) {
                val char = buffer[index]
                if (!inArray) {
                    if (char == '[') inArray = true
                    continue
                }
                if (depth == 0) {
                    if (char == '{') {
                        depth = 1
                        current.setLength(0)
                        current.append(char)
                        inString = false
                        escaped = false
                    }
                    continue
                }
                current.append(char)
                if (inString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> inString = false
                    }
                    continue
                }
                when (char) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) {
                            val raw = current.toString()
                            retained.addLast(raw)
                            retainedChars += raw.length
                            // 条数与字符预算都按整轮丢弃：新的队首必须是 user；只剩最后一轮时宁可超预算，
                            // 也不能留下没有提问、只有结果的孤立 assistant / tool（部分服务商会直接拒绝）。
                            while ((retained.size > maxMessages || retainedChars > maxChars) && retained.size > 1) {
                                var turnSize = 1
                                while (turnSize < retained.size &&
                                    !retained.elementAt(turnSize).isUserMessageRaw()
                                ) {
                                    turnSize++
                                }
                                if (turnSize >= retained.size) break
                                repeat(turnSize) { retainedChars -= retained.removeFirst().length }
                            }
                        }
                    }
                }
            }
        }
        return buildList {
            retained.forEach { raw ->
                runCatching { json.decodeFromString<AgentModelClient.ConversationMessage>(raw) }
                    .getOrNull()
                    ?.let(::add)
            }
        }
    }

    /** 轻量判断原始 JSON 的 role；只扫描 role 附近，不解析整条大消息。 */
    private fun String.isUserMessageRaw(): Boolean {
        val index = indexOf("\"role\"")
        if (index < 0) return false
        return substring(index, minOf(length, index + 24)).contains("\"user\"")
    }

    fun encodeConversationCheckpoint(messages: List<AgentModelClient.ConversationMessage>): String =
        encodeTranscriptForStorage(messages)

    /**
     * 旧版本运行时会往用户消息里塞入伪造的“系统核对/收尾自检/预算提醒/反思”提示；
     * 这些消息的正文会被模型当作用户亲口要求，导致莫名总结或续写。新请求里不再注入，
     * 同时把旧会话历史里的这类残留过滤掉，避免污染继续传播。
     */
    fun isLegacyInjectedNudge(message: AgentModelClient.ConversationMessage): Boolean {
        if (message.role != "user") return false
        val id = message.messageId
        if (id.isBlank()) return false
        return id.contains("-memory-check-") ||
            id.contains("-final-check-") ||
            id.contains("-reflection-") ||
            id.contains("-budget-") ||
            id.endsWith("-compaction-warning")
    }

    fun decodeTranscript(raw: String?): List<AgentModelClient.ConversationMessage> =
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            json.decodeFromString<List<AgentModelClient.ConversationMessage>>(raw)
        }

    @OptIn(ExperimentalSerializationApi::class)
    fun decodeTranscript(input: InputStream): List<AgentModelClient.ConversationMessage> =
        json.decodeFromStream(input)

    fun toJsonObject(message: AgentModelClient.ConversationMessage): JSONObject =
        JSONObject()
            .put("role", message.role)
            .also { target ->
                if (message.messageId.isNotBlank()) target.put("_eta_message_id", message.messageId)
                if (message.contextSummary) target.put("_eta_context_summary", true)
                if (message.compactedUserTurns > 0) target.put("_eta_compacted_users", message.compactedUserTurns)
                if (message.summaryThroughUserTurn > 0) target.put("_eta_summary_through_user", message.summaryThroughUserTurn)
                if (message.compactionArchiveId.isNotBlank()) {
                    target.put("_eta_compaction_archive_id", message.compactionArchiveId)
                }
                when {
                    message.contentJson.isNotBlank() ->
                        target.put("content", JSONTokener(message.contentJson).nextValue())
                    else -> target.put("content", message.content)
                }
                if (message.toolCallId.isNotBlank()) {
                    target.put("tool_call_id", message.toolCallId)
                }
                if (message.reasoningContent.isNotBlank()) {
                    target.put("reasoning_content", message.reasoningContent)
                }
                if (message.toolCallsJson.isNotBlank()) {
                    target.put("tool_calls", JSONTokener(message.toolCallsJson).nextValue())
                }
            }

    fun fromJsonObject(message: JSONObject): AgentModelClient.ConversationMessage {
        val contentValue = message.opt("content")
        return AgentModelClient.ConversationMessage(
            messageId = message.optString("_eta_message_id"),
            role = message.optString("role"),
            contextSummary = message.optBoolean("_eta_context_summary"),
            compactedUserTurns = message.optInt("_eta_compacted_users"),
            summaryThroughUserTurn = message.optInt("_eta_summary_through_user"),
            compactionArchiveId = message.optString("_eta_compaction_archive_id"),
            content = (contentValue as? String).orEmpty(),
            contentJson = if (
                contentValue == null ||
                contentValue == JSONObject.NULL ||
                contentValue is String
            ) {
                ""
            } else {
                contentValue.toString()
            },
            toolCallId = message.optString("tool_call_id"),
            reasoningContent = message.optString("reasoning_content"),
            toolCallsJson = message.optJSONArray("tool_calls")?.toString().orEmpty(),
        )
    }

    fun userTextMessage(text: String): JSONObject =
        JSONObject()
            .put("role", "user")
            .put("content", text)

    fun userMessage(
        text: String,
        images: List<AgentModelClient.ModelImage>,
    ): JSONObject {
        if (images.isEmpty()) return userTextMessage(text)

        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", text)
        )
        images.forEach { image ->
            require(image.reference.isProviderImageReference()) {
                "模型图片尚未在 Agent Runtime 中物化"
            }
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", image.reference))
            )
        }
        return JSONObject()
            .put("role", "user")
            .put("content", content)
    }

    private fun String.isProviderImageReference(): Boolean =
        startsWith("https://", ignoreCase = true) ||
            startsWith("http://", ignoreCase = true) ||
            startsWith("data:image/", ignoreCase = true)

    fun assistantHistoryMessage(
        source: JSONObject,
        toolCalls: List<AgentModelClient.ToolCall>,
    ): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", source.opt("content") ?: JSONObject.NULL)
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.forEach { call -> array.put(call.toHistoryJson()) }
                        },
                    )
                }
                if (source.has("reasoning_content") && !source.isNull("reasoning_content")) {
                    message.put("reasoning_content", source.optString("reasoning_content"))
                }
                ResponsesEphemeralState.copyOutputItems(source, message)
                AnthropicEphemeralState.copyContentBlocks(source, message)
                GeminiEphemeralState.copyAssistantState(source, message)
            }

    fun toolResultMessage(
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", toolCall.id)
            .put("content", result.content)

    fun parseToolCalls(message: JSONObject): List<AgentModelClient.ToolCall> {
        val rawCalls = message.optJSONArray("tool_calls") ?: return emptyList()
        val usedIds = mutableSetOf<String>()
        return buildList {
            for (index in 0 until rawCalls.length()) {
                val rawCall = rawCalls.optJSONObject(index) ?: JSONObject()
                val function = rawCall.optJSONObject("function")
                val arguments = function?.opt("arguments")
                val candidateId = rawCall.optString("id").ifBlank { "tool_call_$index" }
                val stableId = if (usedIds.add(candidateId)) {
                    candidateId
                } else {
                    generateSequence(1) { it + 1 }
                        .map { suffix -> "${candidateId}_$suffix" }
                        .first(usedIds::add)
                }
                add(
                    AgentModelClient.ToolCall(
                        id = stableId,
                        name = function?.optString("name")?.trim().orEmpty().ifBlank { "unknown_tool" },
                        argumentsJson = when (arguments) {
                            is JSONObject -> arguments.toString()
                            is String -> arguments.ifBlank { "{}" }
                            else -> "{}"
                        },
                    )
                )
            }
        }
    }

    private fun AgentModelClient.ToolCall.toHistoryJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("arguments", argumentsJson),
            )

    fun transcript(
        messages: JSONArray,
        startIndex: Int,
        sensitiveToolCallIds: Set<String> = emptySet(),
    ): List<AgentModelClient.ConversationMessage> {
        val redactedIds = sensitiveToolCallIds.toMutableSet()
        for (index in startIndex until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            parseToolCalls(message).filter { AgentSensitiveToolPolicy.isPrivateAtRest(it.name, it.argumentsJson) }
                .forEach { redactedIds += it.id }
        }
        return buildList {
            for (index in startIndex until messages.length()) {
                messages.optJSONObject(index)
                    ?.let { redactSensitiveToolData(it, redactedIds) }
                    ?.let(::fromJsonObject)
                    ?.let(::sanitizeMessage)
                    ?.let(::add)
            }
        }
    }

    private fun redactSensitiveToolData(
        source: JSONObject,
        sensitiveToolCallIds: Set<String>,
    ): JSONObject {
        if (sensitiveToolCallIds.isEmpty()) return source
        val copy = JSONObject(source.toString())
        if (
            copy.optString("role") == "tool" &&
            copy.optString("tool_call_id") in sensitiveToolCallIds
        ) {
            copy.put("content", SENSITIVE_TOOL_OMITTED_TEXT)
        }
        val calls = copy.optJSONArray("tool_calls") ?: return copy
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            if (call.optString("id") !in sensitiveToolCallIds) continue
            call.optJSONObject("function")
                ?.put("arguments", JSONObject().put("redacted", true).toString())
        }
        return copy
    }

    fun durableMessage(message: JSONObject): AgentModelClient.ConversationMessage =
        sanitizeMessage(fromJsonObject(message))

    fun encodedSize(messages: List<AgentModelClient.ConversationMessage>): Int =
        json.encodeToString(messages).length

    private fun sanitizeMessage(
        message: AgentModelClient.ConversationMessage,
    ): AgentModelClient.ConversationMessage =
        message.copy(
            role = message.role,
            content = message.content,
            contentJson = sanitizeContentJson(message.contentJson),
            toolCallId = message.toolCallId,
            reasoningContent = message.reasoningContent,
            toolCallsJson = sanitizeToolCallsJson(message.toolCallsJson),
        )

    /** 防止生图工具调用误传内联 data URL 或原始本地文件路径落入持久 transcript。 */
    private fun sanitizeToolCallsJson(raw: String): String {
        if (raw.isBlank() || !raw.contains("generate_image")) return raw
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return raw
        var modified = false
        for (index in 0 until array.length()) {
            val call = array.optJSONObject(index) ?: continue
            val fn = call.optJSONObject("function") ?: continue
            if (fn.optString("name") != "generate_image") continue
            val argsRaw = fn.optString("arguments")
            val args = runCatching { JSONObject(argsRaw) }.getOrNull() ?: continue
            val refs = args.optJSONArray("reference_images") ?: continue
            val sanitizedRefs = JSONArray()
            var refsChanged = false
            for (i in 0 until refs.length()) {
                val item = refs.optString(i).trim()
                val safe = when {
                    item.startsWith("data:", ignoreCase = true) -> {
                        refsChanged = true
                        "<redacted_inline_image>"
                    }
                    item.startsWith("/") || item.startsWith("file://", ignoreCase = true) -> {
                        refsChanged = true
                        "<redacted_local_path>"
                    }
                    else -> item
                }
                sanitizedRefs.put(safe)
            }
            if (refsChanged) {
                args.put("reference_images", sanitizedRefs)
                fn.put("arguments", args.toString())
                modified = true
            }
        }
        return if (modified) array.toString() else raw
    }

    private fun sanitizeContentJson(raw: String): String {
        if (raw.isBlank()) return ""
        val content = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        val sanitized = when (content) {
            is JSONArray -> sanitizeContentArray(content)
            is JSONObject -> sanitizeContentObject(content)
            else -> return ""
        }
        return sanitized.toString()
    }

    private fun sanitizeContentArray(source: JSONArray): JSONArray {
        val target = JSONArray()
        var omittedImage = false
        for (index in 0 until source.length()) {
            val item = source.optJSONObject(index) ?: continue
            if (item.optString("type") in setOf("image_url", "input_image", "image") || item.has("source")) {
                omittedImage = true
                continue
            }
            target.put(sanitizeContentObject(item))
        }
        if (omittedImage) {
            target.put(JSONObject().put("type", "text").put("text", IMAGE_OMITTED_TEXT))
        }
        return target
    }

    private fun sanitizeContentObject(source: JSONObject): JSONObject =
        JSONObject(source.toString()).also { target ->
            target.remove("image_url")
            target.remove("source")
            if (target.has("text")) {
                target.put("text", target.optString("text"))
            }
        }

}
