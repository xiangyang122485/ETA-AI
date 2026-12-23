package io.github.mangi.eta.agent.model

import io.github.mangi.eta.core.AndroidAgentLogger
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog

/**
 * 请求投影：上下文体积超过预算后，把较早的大块工具结果收缩成"头尾片段 + 取回指引"。
 *
 * 只改发给模型的请求，不改 [AgentLoop] 的 messages 与持久 transcript；模型能做的事不变——
 * 原文仍在会话历史里，可用 conversation_history 按 query 或 message_index 取回，工具也照样能重跑。
 * 检索门不在本轮目录时（例如子代理）不收缩，避免出现取不回来的空洞。
 *
 * 只收缩明确成功的结果（ok:true 且无失败信号）；失败与状态未知的结果保留原文，诊断不能丢。
 */
internal object AgentStaleToolResultProjection {
    /** 历史 token 水位：与 dsh-live-compact 的 48k 云端紧急线同口径。 */
    private const val BUDGET_TOKENS = 48_000
    /** 已知窗口时给系统提示、工具目录和本轮输出预留的空间。 */
    private const val RESERVED_TOKENS = 48_000
    private const val MIN_BUDGET_TOKENS = 8_000
    private const val MIN_ELIDE_CHARS = 4_000
    private const val KEEP_RECENT_RESULTS = 6
    private const val HEAD_CHARS = 400
    private const val TAIL_CHARS = 300

    fun project(
        messages: JSONArray,
        retrievalAvailable: Boolean,
        contextWindowTokens: Int? = null,
    ): JSONArray {
        if (!retrievalAvailable) return messages
        val budget = budgetTokens(contextWindowTokens)
        val total = estimateTokens(messages)
        if (total <= budget) return messages
        val lastAssistant = (0 until messages.length())
            .lastOrNull { messages.getJSONObject(it).optString("role") == "assistant" }
            ?: return messages
        val toolIndices = (0 until messages.length())
            .filter { messages.getJSONObject(it).optString("role") == "tool" }
        val recent = toolIndices.takeLast(KEEP_RECENT_RESULTS).toSet()
        val names = toolNames(messages)
        var elided = 0
        val projected = JSONArray()
        for (index in 0 until messages.length()) {
            val original = messages.getJSONObject(index)
            val candidate = index < lastAssistant && index !in recent &&
                original.optString("role") == "tool" && isElidable(original.optString("content"))
            if (!candidate) {
                projected.put(original)
                continue
            }
            elided++
            projected.put(
                JSONObject(original.toString()).put(
                    "content",
                    shortened(
                        content = original.optString("content"),
                        toolName = names[original.optString("tool_call_id")] ?: "unknown",
                    ),
                ),
            )
        }
        if (elided == 0) return messages
        val after = estimateTokens(projected)
        AndroidAgentLogger.info(
            "Stale tool result projection: tokens $total -> $after (budget $budget), results $elided"
        )
        return projected
    }

    private fun budgetTokens(contextWindowTokens: Int?): Int =
        contextWindowTokens
            ?.let { (it - RESERVED_TOKENS).coerceIn(MIN_BUDGET_TOKENS, BUDGET_TOKENS) }
            ?: BUDGET_TOKENS

    /**
     * 工具目录等不进 messages 的前缀文本：按与历史同一口径折算
     * （CJK 1 token/字，其余 4 字符/token），否则整体压缩线会系统性后移。
     */
    internal fun estimateTextTokens(text: CharSequence): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF) cjk++ else other++
        }
        return cjk + (other + 3) / 4
    }

    /** 与前缀预算测试同口径：CJK 按 1 token/字，其余按 4 字符/token。 */
    internal fun estimateTokens(messages: JSONArray): Int {
        var cjk = 0
        var other = 0
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            // 临时观察（截图观察等）不会随下一次请求发送；算进水位会把真实前缀抬高，
            // 导致本可保留的旧结果被误削，裁剪边界还会随截图增删来回移动、击穿上游缓存。
            if (message.optBoolean("_eta_observation")) continue
            val content = message.optString("content")
            for (ch in content) {
                if (ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF) cjk++ else other++
            }
        }
        return cjk + (other + 3) / 4
    }

    private fun isElidable(content: String): Boolean {
        if (content.length < MIN_ELIDE_CHARS) return false
        if (content.contains("\"ui_nodes\"") ||
            content.contains("\"observation_id\"") ||
            content.contains("\"change_verdict\"") ||
            content.contains("data:image")
        ) {
            return false
        }
        val parsed = try {
            JSONObject(content)
        } catch (_: Exception) {
            return false
        }
        if (!parsed.optBoolean("ok")) return false
        return !hasNonZeroExit(parsed) && !hasFailureSignal(content)
    }

    private fun hasNonZeroExit(parsed: JSONObject): Boolean =
        listOf("exit_code", "exitCode").any { key ->
            if (!parsed.has(key) || parsed.isNull(key)) return@any false
            val value = parsed.opt(key)
            value is Number && value.toInt() != 0
        }

    private fun hasFailureSignal(content: String): Boolean =
        NON_ZERO_EXIT_MARKERS.any { it.containsMatchIn(content) }

    private fun shortened(content: String, toolName: String): String {
        var head = content.take(HEAD_CHARS)
        if (head.length < content.length && head.last().isHighSurrogate()) head = head.dropLast(1)
        var tail = content.takeLast(TAIL_CHARS)
        if (tail.length < content.length && tail.first().isLowSurrogate()) tail = tail.drop(1)
        return "$head\n…\n$tail\n[Older tool result shortened to save context: $toolName, ${content.length} characters in total." +
            " The complete original is stored in this conversation's history; retrieve it with " +
            "${AgentConversationToolCatalog.READ_HISTORY} by query or message_index. Re-run the tool only if the data may have changed; " +
            "this shortening is not a tool failure.]"
    }

    private fun toolNames(messages: JSONArray): Map<String, String> {
        val names = HashMap<String, String>()
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optString("role") != "assistant") continue
            val calls = message.optJSONArray("tool_calls") ?: continue
            for (callIndex in 0 until calls.length()) {
                val call = calls.optJSONObject(callIndex) ?: continue
                val id = call.optString("id")
                if (id.isEmpty()) continue
                val name = call.optJSONObject("function")?.optString("name")?.takeIf { it.isNotBlank() }
                    ?: call.optString("name")
                if (name.isNotEmpty()) names[id] = name
            }
        }
        return names
    }

    private val NON_ZERO_EXIT_MARKERS = listOf(
        Regex("\\[exit code:\\s*-?[1-9]\\d*\\s*]"),
        Regex("\\[Command finished with exit code\\s+[1-9]\\d*]"),
        Regex("\\bexit_code=\\s*-?[1-9]\\d*"),
    )
}
