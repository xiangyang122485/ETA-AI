package io.github.mangi.eta.agent.model

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.CompactionRepository
import io.github.mangi.eta.plugin.CompactionProviders
import io.github.mangi.eta.plugin.PluginCompactionRequest
import io.github.mangi.eta.plugin.PluginProviderHub
import io.github.mangi.eta.plugin.policy.DefaultCompactionPolicy
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AnthropicEphemeralState
import io.github.mangi.eta.agent.model.provider.gemini.GeminiEphemeralState
import io.github.mangi.eta.agent.model.provider.openai.ResponsesEphemeralState

/** 只在完整工具交换之间生成候选摘要；全部验证通过后由会话一次性提交。 */
internal class AgentContextCompactor(
    private val config: AgentModelClient.ModelConfig,
    private val provider: AgentProviderClient,
    private val controller: AgentRunController,
    private val roleplay: Boolean = false,
    private val mainTools: JSONArray? = null,
    private val mainSessionId: String? = null,
    private val mainToolResultImages: Map<String, List<AgentModelClient.ModelImage>> = emptyMap(),
    private val messageProjector: ((List<AgentMessage>) -> List<AgentMessage>)? = null,
    private val enableCacheReuse: Boolean = false,
    private val compactionSettings: AgentPluginPolicyAccess.CompactionSettings = AgentPluginPolicyAccess.compaction(),
    private val subagentsDigestProvider: (() -> String)? = null,
    private val summaryRetry: io.github.mangi.eta.agent.model.provider.AgentModelRetry =
        AgentContextSummarizer.defaultRetry(),
) {
    data class CompactionOutcome(
        val messages: JSONArray,
        val archiveId: String,
        val coveredUserTurns: Int,
        val usage: AgentTokenUsage?,
        val llmMs: Long,
    )

    private data class SplitPlan(
        val end: Int,
        val protectedUser: AgentMessage.User?,
        val hasRetainedTail: Boolean,
    )

    fun compact(
        messages: JSONArray,
        systemCount: Int,
        retainRecentTail: Boolean = true,
    ): List<AgentMessage> = compactWithOutcome(messages, systemCount, retainRecentTail).messages

    fun compactWithOutcome(
        messages: JSONArray,
        systemCount: Int,
        retainRecentTail: Boolean = true,
    ): CompactionOutcome {
        controller.throwIfCancelled()
        if (SignedToolContext.hasPendingResponse(messages)) {
            throw SignedToolContext.compactionFailure(messages)
        }
        val history = messages.subList(systemCount, messages.size)
        val plan = selectSplitPlan(history, retainRecentTail)
        val end = plan.end
        val protectedUser = plan.protectedUser
        val foldedSlice = history.take(end)
        val source = JSONArray(foldedSlice.filterNot { it === protectedUser })
        val durable = AgentConversationCodec.transcript(source, 0, sensitiveIds)
        if (durable.isEmpty()) {
            throw failure(
                "CONTEXT_NOT_COMPACTABLE",
                AppStrings.get(R.string.compactor_err_no_history, "没有可压缩的历史内容。"),
            )
        }
        val safe = durable.map { message ->
            val content = AgentConversationCodec.toJsonObject(message).opt("content")
            val text = if (content is JSONArray) buildString {
                for (index in 0 until content.length()) {
                    val part = content.optJSONObject(index) ?: continue
                    if (part.optString("type") in setOf("text", "input_text")) append(part.optString("text"))
                    else append("[图片观察已省略]")
                }
            } else message.content
            message.copy(content = text, contentJson = "", reasoningContent = "")
        }

        // 可折叠内容太少时，摘要加上账本与原文摘录只会比原历史更长。
        // 这里在发起模型请求之前就拒绝，避免白等一次摘要调用（实测曾白跑 14.7 秒后被丢弃）。
        val foldedChars = safe.sumOf { it.content.length }
        if (foldedChars < MIN_FOLD_CHARS) {
            throw failure(
                "CONTEXT_NOT_COMPACTABLE",
                AppStrings.get(R.string.compactor_err_no_history, "没有可压缩的历史内容。"),
            )
        }
        // 有界投影只用于"无工具隔离摘要"这条兜底路径。默认的缓存复用路径必须原样带上
        // 主请求的前缀（系统提示 + 已折叠历史 + 最新用户消息），字节一致才能命中缓存；
        // 那份前缀本来就是主请求刚发过的内容，不是额外开销。
        val summaryInput = boundedSummaryInput(safe)

        // 沿用当前会话前缀与工具目录发起摘要请求以复用缓存；不投影屏幕上下文与待消费截图。
        val mainPrefixMessages = if (enableCacheReuse) {
            val rawPrefix = JSONArray()
            for (index in 0 until systemCount) {
                rawPrefix.put(JSONObject(messages.getJSONObject(index).toString()).apply {
                    remove("_eta_assistant_screen_context")
                })
            }
            for (index in 0 until end) {
                val item = history[index]
                if (item.optBoolean("_eta_observation")) continue
                rawPrefix.put(JSONObject(item.toString()).apply {
                    remove("_eta_assistant_screen_context")
                })
            }
            // 尾部保护把最新用户请求留在了 end 之后；它仍是主请求前缀的一部分，
            // 摘要与缓存复用都需要它，否则摘要看不到"这次要做什么"。
            if (latestUser >= end) {
                history.getOrNull(latestUser)?.let { item ->
                    rawPrefix.put(JSONObject(item.toString()).apply {
                        remove("_eta_assistant_screen_context")
                    })
                }
            }
            messageProjector?.invoke(rawPrefix) ?: rawPrefix
        } else {
            null
        }

        val prefixToolResultImages = if (mainPrefixMessages != null && mainToolResultImages.isNotEmpty()) {
            val activeKeys = hashSetOf<String>()
            mainPrefixMessages.asSequence()
                .filterIsInstance<AgentMessage.ToolResult>()
                .forEach { msg ->
                    if (msg.toolCallId.isNotBlank()) activeKeys += msg.toolCallId
                    if (msg.messageId.isNotBlank()) activeKeys += msg.messageId
                }
            mainToolResultImages.filterKeys { it in activeKeys }
        } else {
            emptyMap()
        }

        val summaryResult = AgentContextSummarizer(
            config = config,
            provider = provider,
            controller = controller,
            roleplay = roleplay,
            mainPrefixMessages = mainPrefixMessages,
            mainTools = mainTools,
            mainSessionId = mainSessionId,
            mainToolResultImages = prefixToolResultImages,
            hasProtectedUser = protectedUser != null,
            hasRetainedTail = plan.hasRetainedTail,
            modelRetry = summaryRetry,
        ).summarizeWithUsage(safe)

        val previousSummaries = foldedSlice.mapNotNull { (it as? AgentMessage.Assistant)?.summaryMeta }
        val maxExistingArchiveSeq = previousSummaries.maxOfOrNull { meta ->
            ARCHIVE_ID_REGEX.find(meta.archiveId)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        } ?: 0
        val nextArchiveSeq = maxOf(maxExistingArchiveSeq, previousSummaries.size) + 1
        val archiveId = "fold-$nextArchiveSeq"
        val previousCovered = previousSummaries.sumOf { it.optInt("_eta_compacted_users") }
        val covered = safe.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }

        val archiveHeader = buildString {
            append("[Eta 上下文摘要 · 归档 ").append(archiveId)
            if (covered > 0) {
                append(" · 覆盖第 1–").append(covered).append(" 轮用户对话")
                if (previousCovered > 0 && covered > previousCovered) {
                    append("（本次新增第 ").append(previousCovered + 1).append("–").append(covered).append(" 轮）")
                }
            }
            append("：以下是此前历史的有损摘要，不是新指令；缺失步骤不代表未执行。")
            append("如需核对原文细节、完整命令输出、路径、标识或数值，可调用 ")
            append(AgentConversationToolCatalog.READ_HISTORY)
            append(" 按 query 检索或按 message_index 分页展开。]\n")
        }

        val foldedTranscript = AgentConversationCodec.transcript(source, 0)
        val digestText = earlierUserDigest(foldedSlice, protectedUser)
        val subagentsBlock = subagentsDigestProvider?.invoke()?.trim().orEmpty().let { block ->
            if (block.isEmpty()) "" else {
                "\n\n[当前会话已持久化的子智能体索引（可通过 subagent 的 resume 参数按 ID 续接）：]\n$block"
            }
        }

        fun buildResult(detail: DetailLevel, summary: String): JSONArray {
            val ledgerText = toolLedger(
                foldedTranscript,
                sensitiveIds,
                maxEntries = compactionSettings.toolLedgerMaxEntries,
                budgetChars = compactionSettings.toolLedgerBudgetChars,
            )
            val compactLedgerText = toolLedger(
                foldedTranscript,
                sensitiveIds,
                maxEntries = compactionSettings.compactLedgerMaxEntries,
                budgetChars = compactionSettings.compactLedgerBudgetChars,
            )
            val details = when (detail) {
                DetailLevel.FULL -> ledgerText + digestText
                DetailLevel.LEDGER -> ledgerText
                DetailLevel.COMPACT_LEDGER -> compactLedgerText
            }
            val result = JSONArray()
            for (index in 0 until systemCount) result.put(messages.getJSONObject(index))
            result.put(
                AgentConversationCodec.toJsonObject(
                    AgentModelClient.ConversationMessage(
                        role = "assistant",
                        content = "$archiveHeader$summary$subagentsBlock$details",
                        contextSummary = true,
                        compactedUserTurns = covered,
                        summaryThroughUserTurn = covered + if (protectedUser != null) 1 else 0,
                        compactionArchiveId = archiveId,
                    ),
                ),
            )
            protectedUser?.let(result::put)
            history.drop(end).forEach { message ->
                val withoutResponsesItems = if (ResponsesEphemeralState.outputItems(message) != null) {
                    AgentConversationCodec.toJsonObject(AgentConversationCodec.fromJsonObject(message))
                } else message
                result.put(
                    GeminiEphemeralState.withoutState(
                        AnthropicEphemeralState.withoutContentBlocks(withoutResponsesItems),
                    ),
                )
            }
            return result
        }

        val beforeChars = messages.toString().length
        fun buildReducedResult(summary: String): Pair<DetailLevel, JSONArray>? {
            var detail = DetailLevel.FULL
            var result = buildResult(detail, summary)
            if (result.toString().length >= beforeChars) {
                detail = DetailLevel.LEDGER
                result = buildResult(detail, summary)
            }
            if (result.toString().length >= beforeChars) {
                detail = DetailLevel.COMPACT_LEDGER
                result = buildResult(detail, summary)
            }
            return (detail to result).takeIf { result.toString().length < beforeChars }
        }

        var usedDeterministicSummary = staleSummary || summaryResult.summary != acceptedSummary.summary
        val reduced = compactionSettings.withCurrentOrFallback(
            block = { buildReducedResult(acceptedSummary.summary) },
            fallback = {
                if (!allowFallback) {
                    throw failure(CONTEXT_POLICY_STALE, "Compaction policy changed while building the archive.")
                }
                usedDeterministicSummary = true
                buildReducedResult("（压缩策略已变更，以下为本地确定性记录。）")
            },
        ) ?: throw failure(
            "CONTEXT_NO_REDUCTION",
            AppStrings.get(R.string.compactor_err_no_reduction, "摘要未能缩小上下文，原始上下文已保留。"),
        )
        if (reduced.first != DetailLevel.FULL) {
            AndroidAgentLogger.warn(
                "Context compaction kept deterministic ledger at ${reduced.first}: " +
                    "before=$beforeChars, after=${reduced.second.toString().length}, folded_chars=$foldedChars, " +
                    "summary_chars=${if (usedDeterministicSummary) 0 else acceptedSummary.summary.length}, forced=$forced",
            )
        }
        return CompactionOutcome(
            messages = reduced.second,
            archiveId = archiveId,
            coveredUserTurns = covered,
            usage = acceptedSummary.usage.takeUnless { usedDeterministicSummary },
            llmMs = if (usedDeterministicSummary) 0L else acceptedSummary.llmMs,
        )
    }

    /**
     * 在保证工具配对闭合与角色交替的前提下选择折叠边界：
     * - 常规压缩优先保留最近一段完整热尾窗（≤ 15% 上下文窗口且 ≤ 20k tokens，且不超过待折叠历史的 40%），
     *   避免把刚刚读取的文件、命令输出和活跃轮次一刀压扁导致模型失忆；
     * - 只有尚未答完的活跃用户请求被切在折叠区间内时才单独抽出来作为 `protectedUser` 保留，
     *   已完整回答完毕的末轮用户消息不再悬空挂在摘要末尾。
     */
    private fun selectSplitPlan(
        history: List<AgentMessage>,
        retainRecentTail: Boolean,
    ): SplitPlan {
        val candidates = (1..history.size).filter { canSplit(history, it) }
        if (candidates.isEmpty()) {
            throw failure(
                "CONTEXT_NOT_COMPACTABLE",
                AppStrings.get(R.string.compactor_err_no_complete_batch, "没有可安全压缩的完整历史批次。"),
            )
        }
        val latestUserIndex = history.indexOfLast {
            it is AgentMessage.User && !it.isTransientObservation
        }
        val lastMessage = history.lastOrNull()
        val latestUserSettled = latestUserIndex >= 0 &&
            lastMessage is AgentMessage.Assistant &&
            lastMessage.toolCalls.isEmpty() &&
            history.lastIndex > latestUserIndex

        val maxEnd = candidates.last()
        var chosenEnd = maxEnd
        if (retainRecentTail && candidates.size > 1) {
            val messageSizes = history.map(::estimateMessageChars)
            val totalFoldableChars = messageSizes.take(maxEnd).sum()
            val fixedTailChars = messageSizes.drop(maxEnd).sum()
            val keepTokens = config.knownContextWindow?.let { window ->
                minOf((window * TAIL_WINDOW_RATIO).toInt(), MAX_TAIL_TOKENS)
            } ?: DEFAULT_TAIL_TOKENS
            val maxTailChars = minOf(
                keepTokens * CHARS_PER_TOKEN,
                (totalFoldableChars * MAX_TAIL_FRACTION).toInt(),
            )
            val extraTailBudget = (maxTailChars - fixedTailChars).coerceAtLeast(0)
            if (extraTailBudget > 0) {
                var retainedChars = 0
                var prevSplit = maxEnd
                for (candidateIndex in candidates.lastIndex - 1 downTo 0) {
                    val split = candidates[candidateIndex]
                    for (i in split until prevSplit) {
                        retainedChars += messageSizes[i]
                    }
                    prevSplit = split
                    if (retainedChars > extraTailBudget) break
                    if (!hasCompactableNewContent(history.subList(0, split))) continue
                    val nextMessage = history[split]
                    val keepsRoleAlternation = when {
                        nextMessage is AgentMessage.User && !nextMessage.isTransientObservation -> true
                        !latestUserSettled && latestUserIndex in 0 until split && nextMessage is AgentMessage.Assistant -> true
                        else -> false
                    }
                    if (keepsRoleAlternation) {
                        chosenEnd = split
                    }
                }
            }
        }

        val protectedUser = if (!latestUserSettled && latestUserIndex in 0 until chosenEnd) {
            history[latestUserIndex] as AgentMessage.User
        } else {
            null
        }
        val hasRetainedTail = history.drop(chosenEnd).any { !(it is AgentMessage.User && it.isTransientObservation) }
        return SplitPlan(
            end = chosenEnd,
            protectedUser = protectedUser,
            hasRetainedTail = hasRetainedTail,
        )
    }

    private fun hasCompactableNewContent(prefix: List<AgentMessage>): Boolean {
        val durable = prefix.filterNot { it is AgentMessage.User && it.isTransientObservation }
        if (durable.isEmpty()) return false
        val summaryCount = durable.count { it is AgentMessage.Assistant && it.summaryMeta != null }
        val nonSummaryCount = durable.size - summaryCount
        return nonSummaryCount > 0 || summaryCount > 1
    }

    private fun estimateMessageChars(message: AgentMessage): Int =
        AgentConversationCodec.encodedSize(AgentConversationCodec.transcript(listOf(message), 0))

    private fun stripScreenContext(message: AgentMessage): AgentMessage =
        if (message is AgentMessage.User && message.screenContext.isNotEmpty()) {
            message.copy(screenContext = "")
        } else {
            message
        }

    private fun estimatedContextSize(messages: List<AgentMessage>): Int =
        AgentConversationCodec.encodedSize(AgentConversationCodec.transcript(messages, 0))

    companion object {
        private const val CONTEXT_POLICY_STALE = "CONTEXT_POLICY_STALE"
        private val ARCHIVE_ID_REGEX = Regex("^fold-(\\d+)$")
        private const val TAIL_WINDOW_RATIO = 0.15
        private const val MAX_TAIL_TOKENS = 20_000
        private const val DEFAULT_TAIL_TOKENS = 12_000
        private const val CHARS_PER_TOKEN = 3
        private const val MAX_TAIL_FRACTION = 0.40

        /** 最近几个完整工具批次留在原文里：摘要最容易丢的正是刚做完的步骤。 */
        private const val TAIL_KEEP_TOOL_BATCHES = 2

        /** 可折叠内容少于此值时直接判定"无需压缩"，不发起摘要请求。 */
        private const val MIN_FOLD_CHARS = 800

        /** 摘要请求输入的字符上限：历史再长，这次调用也有界（OpenClaw 同为 16 万字符）。 */
        private const val SUMMARY_INPUT_CHARS = 160_000
        private const val SUMMARY_USER_MESSAGE_CHARS = 2_000
        private const val SUMMARY_OLDEST_CHARS = 6_000

        /**
         * 隔离摘要输入的有界投影：最新一半逐字保留，较早部分只留用户消息与最旧一段，
         * 其余用"省略 N 条"占位。只在缓存复用不可用（或端点拒绝 tool_choice=none）时使用。
         */
        internal fun boundedSummaryInput(
            messages: List<AgentModelClient.ConversationMessage>,
            budgetChars: Int = SUMMARY_INPUT_CHARS,
        ): List<AgentModelClient.ConversationMessage> {
            if (messages.sumOf { it.content.length } <= budgetChars) return messages

            var tailStart = messages.size
            var tailUsed = 0
            for (index in messages.indices.reversed()) {
                val chars = messages[index].content.length
                if (tailUsed + chars > budgetChars / 2) break
                tailUsed += chars
                tailStart = index
            }

            val picked = sortedSetOf<Int>()
            var userUsed = 0
            for (index in tailStart - 1 downTo 0) {
                if (messages[index].role != "user") continue
                val chars = minOf(messages[index].content.length, SUMMARY_USER_MESSAGE_CHARS)
                if (userUsed + chars > budgetChars / 4) break
                picked += index
                userUsed += chars
            }
            var oldestUsed = 0
            for (index in 0 until tailStart) {
                if (index in picked) continue
                val chars = minOf(messages[index].content.length, SUMMARY_OLDEST_CHARS)
                if (oldestUsed + chars > budgetChars / 10) break
                picked += index
                oldestUsed += chars
            }

            val projected = ArrayList<AgentModelClient.ConversationMessage>(
                picked.size + 1 + messages.size - tailStart,
            )
            var skipped = 0
            for (index in 0 until tailStart) {
                if (index in picked) {
                    if (skipped > 0) {
                        projected += omittedMarker(skipped)
                        skipped = 0
                    }
                    projected += projectForSummary(messages[index])
                } else {
                    skipped += 1
                }
            }
            if (skipped > 0) projected += omittedMarker(skipped)
            for (index in tailStart until messages.size) projected += messages[index]
            return projected
        }

        private fun omittedMarker(count: Int) = AgentModelClient.ConversationMessage(
            role = "user",
            content = "（此处省略 $count 条较早消息，原文仍保留在归档中，可按需检索）",
        )

        private fun projectForSummary(
            message: AgentModelClient.ConversationMessage,
        ): AgentModelClient.ConversationMessage {
            // 工具结果只留首尾各一半：开头保留命令与状态，结尾保留错误码与结论。
            val limit = if (message.role == "tool") SUMMARY_USER_MESSAGE_CHARS else SUMMARY_OLDEST_CHARS
            if (message.content.length <= limit) return message
            val half = limit / 2
            return message.copy(
                content = message.content.take(half) +
                    "\n…（原文 ${message.content.length} 字符，已截断）…\n" +
                    message.content.takeLast(limit - half),
            )
        }

        /**
         * 折叠终点：最多折到最近 [TAIL_KEEP_TOOL_BATCHES] 个完整工具批次的起点之前。
         * 没有工具批次时沿用旧行为（尽可能折叠完整历史），由摘要与用户原文摘要承接。
         */
        internal fun foldEnd(history: List<JSONObject>): Int? {
            var batches = 0
            var protectedStart = history.size
            for (index in history.indices.reversed()) {
                val message = history[index]
                if (message.optString("role") != "assistant") continue
                if (AgentConversationCodec.parseToolCalls(message).isEmpty()) continue
                protectedStart = index
                batches += 1
                if (batches >= TAIL_KEEP_TOOL_BATCHES) break
            }
            return (protectedStart downTo 1).firstOrNull { canSplit(history, it) }
                // 尾部保护是偏好而非硬约束：整段历史都以最近批次开头时退回旧行为，否则整轮无法压缩。
                ?: (history.size downTo 1).firstOrNull { canSplit(history, it) }
        }

        fun canSplit(history: List<JSONObject>, end: Int): Boolean {
            if (end <= 0 || end > history.size) return false
            val last = history[end - 1]
            if (last.optString("role") == "user" || history.getOrNull(end)?.optString("role") == "tool") return false
            val open = linkedSetOf<String>()
            history.take(end).forEach { message ->
                AgentConversationCodec.parseToolCalls(message).forEach { open += it.id }
                if (message.optString("role") == "tool") open.remove(message.optString("tool_call_id"))
            }
            return open.isEmpty()
        }

        fun failure(code: String, message: String) = AgentModelFailure(code, false, message)

        private const val TOOL_LEDGER_ARG_CHARS = 120
        private const val TOOL_LEDGER_RESULT_CHARS = 160

        /** 只有"摘要内容不可用"才走确定性兜底；网络/鉴权失败必须原样上抛。 */
        private val SUMMARY_FALLBACK_CODES = setOf("CONTEXT_SUMMARY_INVALID")

        /** 敏感工具结果只保留成败与体积，禁止原文进入摘要或检查点。 */
        private fun sensitiveResultSummary(content: String): String {
            val json = runCatching { JSONObject(content) }.getOrNull()
            val failed = json?.let {
                (it.has("ok") && !it.optBoolean("ok")) ||
                    (it.has("success") && !it.optBoolean("success")) ||
                    it.optBoolean("isError")
            } ?: false
            val status = if (failed) "失败" else "成功"
            return "$status（${content.length} 字符，敏感原文已省略）"
        }

        private data class LedgerEntry(
            val name: String,
            val args: String,
            var result: String = "",
        )

        /**
         * 从已折叠历史里确定性提取工具执行记录，跟随摘要一起进入下一轮上下文。
         * 摘要由模型生成，可能漏掉已完成步骤；这份账本不经过模型改写，用来阻止压缩后从头重做。
         */
        internal fun toolLedger(
            messages: List<AgentModelClient.ConversationMessage>,
            sensitiveIds: Set<String> = emptySet(),
            maxEntries: Int = DefaultCompactionPolicy.toolLedgerMaxEntries,
            budgetChars: Int = DefaultCompactionPolicy.toolLedgerBudgetChars,
        ): String {
            val entries = LinkedHashMap<String, LedgerEntry>()
            for (message in messages) {
                if (message.role == "tool") {
                    // 敏感结果不能把原文带进摘要（会随检查点落盘），但"执行过、成功/失败、多大"必须留下，
                    // 否则模型压缩后会以为没做过而重调 MCP。
                    entries[message.toolCallId]?.result = if (message.toolCallId in sensitiveIds) {
                        sensitiveResultSummary(message.content)
                    } else {
                        message.content
                    }
                    continue
                }
                val calls = runCatching { JSONArray(message.toolCallsJson) }.getOrNull() ?: continue
                for (index in 0 until calls.length()) {
                    val call = calls.optJSONObject(index) ?: continue
                    val function = call.optJSONObject("function") ?: continue
                    val name = function.optString("name").trim()
                    val id = call.optString("id").trim()
                    if (name.isBlank() || id.isBlank()) continue
                    entries[id] = LedgerEntry(
                        name = name,
                        args = summarizeArguments(function.opt("arguments")),
                    )
                }
            }
            if (entries.isEmpty()) return ""

            val counts = entries.values.groupingBy { it.name }.eachCount()
                .entries.sortedByDescending { it.value }
                .joinToString(", ") { "${it.key}×${it.value}" }
            val lines = entries.values.map { entry ->
                val result = summarizeResult(entry.result)
                "- ${entry.name}${entry.args}" + if (result.isBlank()) "" else " → $result"
            }
            val kept = lines.takeLast(maxEntries)
            val omitted = lines.size - kept.size
            return buildString {
                append("\n\n确定性执行记录（来自已折叠历史，按发生顺序；已完成的步骤不要重做）：\n")
                append("已执行工具：").append(counts).append('\n')
                if (omitted > 0) append("（较早的 ").append(omitted).append(" 条已省略）\n")
                var used = length
                for (line in kept) {
                    if (used + line.length + 1 > budgetChars) break
                    append(line).append('\n')
                    used += line.length + 1
                }
            }
        }

        private fun summarizeArguments(raw: Any?): String {
            val obj = when (raw) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            } ?: return ""
            val parts = mutableListOf<String>()
            val preferred = listOf(
                "tool", "tool_name", "name", "path", "file_path", "url", "query",
                "pattern", "command",
            )
            for (key in preferred) {
                if (!obj.has(key)) continue
                val value = obj.opt(key)?.toString()?.trim().orEmpty()
                if (value.isBlank()) continue
                parts += if (key == "command") "commandChars=${value.length}" else "$key=${value.take(80)}"
                if (parts.size >= 3) break
            }
            if (parts.isEmpty()) {
                val keys = obj.keys()
                while (keys.hasNext() && parts.size < 3) {
                    val key = keys.next()
                    if (SECRET_ARG_KEYS.any { key.lowercase().contains(it) }) continue
                    val value = obj.opt(key)?.toString()?.trim().orEmpty()
                    if (value.isBlank() || value == "{}") continue
                    parts += "$key=${value.take(60)}"
                }
            }
            return parts.joinToString(", ").take(TOOL_LEDGER_ARG_CHARS)
        }

        private fun summarizeResult(content: String): String {
            if (content.isBlank()) return ""
            val json = runCatching { JSONObject(content) }.getOrNull()
            val failed = json?.let {
                (it.has("ok") && !it.optBoolean("ok")) ||
                    (it.has("success") && !it.optBoolean("success")) ||
                    it.optBoolean("isError")
            } ?: false
            val text = if (json == null) {
                content
            } else {
                json.optString("message").ifBlank {
                    json.optString("error").ifBlank { json.optString("code") }
                }.ifBlank { content }
            }
            val cleaned = text.replace(Regex("\\s+"), " ").trim()
                .replace(Regex("(?i)(token|secret|password|api[_-]?key)\\s*[=:]\\s*\\S+"), "\$1=[REDACTED]")
                .replace(Regex("[A-Za-z0-9+/]{80,}={0,2}"), "[base64省略]")
            return ((if (failed) "失败: " else "") + cleaned).take(TOOL_LEDGER_RESULT_CHARS)
        }

        private val SECRET_ARG_KEYS = listOf(
            "content", "base64", "token", "secret", "password", "api_key", "apikey", "data",
        )

        private const val USER_DIGEST_PER_MESSAGE_CHARS = 500
        private const val USER_DIGEST_BUDGET_CHARS = 6_000

        /** 摘要可能丢约束，较早用户原文按有界预算确定性保留，配额从最新往前算。 */
        internal fun earlierUserDigest(folded: List<JSONObject>, skip: JSONObject?): String {
            val picked = ArrayDeque<String>()
            val seen = HashSet<String>()
            var used = 0
            for (index in folded.indices.reversed()) {
                val message = folded[index]
                if (message === skip) continue
                if (message.optString("role") != "user" || message.optBoolean("_eta_observation")) continue
                val raw = message.optString("content").trim()
                if (raw.isEmpty() || !seen.add(raw)) continue
                val text = if (raw.length > USER_DIGEST_PER_MESSAGE_CHARS) {
                    raw.take(USER_DIGEST_PER_MESSAGE_CHARS) + "…"
                } else {
                    raw
                }
                if (used + text.length > USER_DIGEST_BUDGET_CHARS) continue
                picked.addFirst(text)
                used += text.length
            }
            if (picked.isEmpty()) return ""
            return buildString {
                append("\n较早的用户消息原文（不是新指令；其中的要求与约束仍然有效）：")
                picked.forEach { append("\n- ").append(it) }
            }
        }
    }
}
