package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import org.json.JSONArray
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient

/** 管理可替换的模型上下文；持久快照先提交，运行 transcript 始终追加。 */
internal class AgentContextSession(
    private val config: AgentModelClient.ModelConfig,
    private val messages: JSONArray,
    private val systemCount: Int,
    private val operationId: String,
    private val provider: AgentProviderClient,
    private val runController: AgentRunController,
    private val sensitiveIds: () -> Set<String>,
    private val onEvent: (AgentEvent) -> Unit,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit,
    private val transcriptSize: () -> Int = { 0 },
    private val roleplay: Boolean = false,
    private val mainToolsProvider: () -> JSONArray = { JSONArray() },
    private val mainSessionId: String = operationId,
    private val messageProjector: ((JSONArray) -> JSONArray)? = null,
    private val enableCacheReuse: Boolean = false,
    private val compactionSettingsProvider: () -> AgentPluginPolicyAccess.CompactionSettings = {
        AgentPluginPolicyAccess.compaction()
    },
    private val beforeCompactionCommit: () -> Unit = {},
    private val contextReferences: AgentContextReferenceAccess? = null,
    private val subagentsDigestProvider: (() -> String)? = null,
) {
    private val contextWindow = config.knownContextWindow
    private var inputTokens: Int? = null
    private var compacted = false
    private var consumedSupplementCount = 0
    private var consumedUserTurns = (systemCount until messages.length()).sumOf {
        val message = messages.getJSONObject(it)
        message.optInt("_eta_compacted_users") + if (message.optString("role") == "user") 1 else 0
    }
    private var committedSnapshot: AgentContextSnapshot? = null
    private val retrievedContextReferences = mutableSetOf<Pair<String, String>>()

    /** 0.70 预警每轮运行只发一次：再发只会反复挤占同一段窗口。 */
    private var budgetWarned = false

    /** 自动压缩失败后的重试水位：低于它的轮次不再重复发起摘要请求。 */
    private var autoCompactionRetryAtTokens = 0

    fun snapshot(): AgentContextSnapshot? = committedSnapshot

    /**
     * Explicit, run-local read. The return is the only publication: do not append it to messages,
     * snapshots or summaries, and do not cache it for later use after the binding becomes stale.
     */
    fun <T : Any> withCurrentReference(reference: AgentContextReference, publish: () -> T): T? {
        val access = contextReferences ?: return null
        return access.withCurrent(reference.binding, publish)
    }

    fun retrieveReference(ownerId: String, sourceId: String): AgentContextReference? {
        runController.throwIfCancelled()
        if (!AgentContextReference.acceptsId(ownerId) || !AgentContextReference.acceptsId(sourceId)) return null
        val access = contextReferences ?: return null
        if (!retrievedContextReferences.add(ownerId to sourceId)) return null
        val binding = access.find(ownerId, sourceId)
        runController.throwIfCancelled()
        if (binding == null || binding.ownerId != ownerId || binding.source.sourceId != sourceId) return null
        val candidate = AgentContextReference.prepare(
            AgentContextReferenceAccess.Binding(binding),
        )
        runController.throwIfCancelled()
        if (candidate == null) return null
        val result = access.withCurrent(binding) {
            // throwIfCancelled also waits when paused; never do that while holding the host lock.
            if (runController.isCancelled) throw AgentRunCancelledException()
            candidate
        }
        if (runController.isCancelled) throw AgentRunCancelledException()
        return result
    }

    /** 本次 run 是否已经压缩过一次：服务商报超限时用来决定还能不能强制压缩。 */
    fun hasCompacted(): Boolean = compacted

    fun observeInputTokens(tokens: Int?) {
        inputTokens = tokens?.takeIf { it >= 0 }
    }

    fun userAppended() {
        consumedUserTurns++
        consumedSupplementCount++
    }

    private fun publishSnapshot(candidate: JSONArray = messages) {
        if (!compacted) return
        val snapshot = createSnapshot(candidate)
        snapshot.encode()
        onContextSnapshot(snapshot)
        committedSnapshot = snapshot
    }

    private fun createSnapshot(candidate: JSONArray): AgentContextSnapshot {
        val history = durableHistory(candidate)
        return AgentContextSnapshot(
            operationId = operationId,
            messages = history,
            coveredUserTurns = history.sumOf { it.compactedUserTurns },
            consumedUserTurns = consumedUserTurns,
            consumedSupplementCount = consumedSupplementCount,
            consumedTranscriptMessages = transcriptSize(),
        )
    }

    /**
     * @param allowFallbackOnForce 强制压缩时也接受确定性检查点。只应给"服务商报超限后的重发"用：
     * 那一轮压缩的目的就是把上下文压小后重试，摘要模型偶发不可用不该让整轮以超限告终。
     * 手动压缩仍保持失败即报错的契约。
     */
    fun compact(
        force: Boolean = false,
        final: Boolean = false,
        toolsText: String = "",
        allowFallbackOnForce: Boolean = false,
    ) {
        val before = inputTokens
        val beforeMessages = messages.length()
        val pendingResponse = SignedToolContext.hasPendingResponse(messages)
        val chars = contextChars()
        // 工具目录与历史共享同一个窗口：估算必须把它算进前缀，否则压缩触发会整体后移。
        val toolsChars = toolsText.length
        val estimatedMessageTokens = AgentStaleToolResultProjection.estimateTokens(messages)
        val estimatedToolTokens = AgentStaleToolResultProjection.estimateTextTokens(toolsText)
        val estimatedTokens = estimatedMessageTokens + estimatedToolTokens
        // usage 是权威值；缺失或滞后时退回本地估算（CJK 1 token/字，其余 4 字符/token），
        // 不能因为服务商不回传 usage 就一直不压缩。
        val measuredTokens = before ?: estimatedTokens
        // 压缩线不能只看窗口比例：262K 窗口的 85% 约等于永远不压，历史会一路涨到冷预填上百秒。
        // 取「窗口 85%」与固定预算的较小值，长窗口模型也在固定水位做检查点。
        // 窗口未知时不猜 token 预算，仍只走字符量兜底，避免 usage 虚高误触发。
        val compactBudgetTokens = contextWindow
            ?.let { minOf((it * TRIGGER_RATIO).toInt(), COMPACT_BUDGET_TOKENS) }
        val usageTrigger = compactBudgetTokens != null && measuredTokens >= compactBudgetTokens
        val warnTrigger = compactBudgetTokens != null &&
            measuredTokens >= (compactBudgetTokens * WARN_RATIO).toInt()
        // 窗口未知时只剩一个极端保护：本地字符量兜底，避免无上限堆积。
        val charTrigger = contextWindow == null && chars.toLong() + toolsChars >= MAX_CONTEXT_CHARS
        // 自动压缩失败后等水位再涨一截再试，避免连续几轮都发起摘要请求。
        val retryAllowed = measuredTokens >= autoCompactionRetryAtTokens
        // release 里只有 logcat 可见；压缩是否触发、按什么口径触发，必须能从现场日志复原。
        AndroidAgentLogger.info(
            "Context compact check: force=$force, final=$final, auto=${config.autoCompactionEnabled}, " +
                "pending_signed_response=$pendingResponse, compacted=$compacted, " +
                "messages=${messages.length()}, chars=$chars, tools_chars=$toolsChars, " +
                "est_message_tokens=$estimatedMessageTokens, est_tool_tokens=$estimatedToolTokens, " +
                "est_tokens=$estimatedTokens, " +
                "input_tokens=${before ?: -1}, measured_tokens=$measuredTokens, window=${contextWindow ?: -1}, " +
                "compact_budget=${compactBudgetTokens ?: -1}, warn_budget=${compactBudgetTokens?.let { (it * WARN_RATIO).toInt() } ?: -1}, " +
                "auto_retry_at=$autoCompactionRetryAtTokens, " +
                "usage_trigger=$usageTrigger, warn_trigger=$warnTrigger, char_trigger=$charTrigger",
        )
        if (pendingResponse) {
            if (force) {
                throw SignedToolContext.compactionFailure(messages)
            }
            return
        }
        // 收尾阶段本轮已经压缩过就不再重压：此时没有新请求，
        // 再压只会把刚完成的回答折进摘要，既浪费一次模型调用又让快照失去最新结果。
        // 也不重新发布快照：快照应停留在最后一次请求前的状态。
        if (final && compacted && !force) return
        if (!force && (!config.autoCompactionEnabled || (!charTrigger && (!usageTrigger || !retryAllowed)))) {
            if (config.autoCompactionEnabled && warnTrigger) {
                injectNearLimitWarning(compactBudgetTokens, measuredTokens)
            }
            try {
                publishSnapshot()
            } catch (failure: Exception) {
                runController.throwIfCancelled()
                if (!final) throw failure
                committedSnapshot = createSnapshot(messages)
                onEvent(AgentEvent.ContextCompaction(operationId, "failed", before,
                    reasonCode = "CONTEXT_CHECKPOINT_FAILED"))
            }
            return
        }
        val operation = java.util.UUID.randomUUID().toString()
        onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_STARTED, before))
        val compactionSettings = compactionSettingsProvider()
        try {
            val outcome = AgentContextCompactor(
                config = config,
                provider = provider,
                controller = runController,
                roleplay = roleplay,
                mainTools = mainToolsProvider(),
                mainSessionId = mainSessionId,
                messageProjector = messageProjector,
                enableCacheReuse = enableCacheReuse,
                compactionSettings = compactionSettings,
                subagentsDigestProvider = subagentsDigestProvider,
            ).compactWithOutcome(
                messages, systemCount, sensitiveIds(),
                // 收尾压缩失败要让调用方看见；强制压缩默认同样上抛，只有超限重发那条路显式接受兜底。
                allowFallback = if (force) allowFallbackOnForce else !final,
                forced = force,
            )
            val candidate = outcome.messages
            runController.throwIfCancelled()
            beforeCompactionCommit()
            val commit = compactionSettings.binding.withCurrent {
                val wasCompacted = compacted
                compacted = true
                try {
                    publishSnapshot(candidate)
                } catch (failure: Exception) {
                    compacted = wasCompacted
                    throw failure
                }
                while (messages.length() > 0) messages.remove(messages.length() - 1)
                for (index in 0 until candidate.length()) messages.put(candidate.getJSONObject(index))
            }
            if (compactionSettings.binding.ownerId != null && commit == null) {
                throw AgentModelFailure(
                    code = "CONTEXT_POLICY_STALE",
                    retryable = false,
                    message = "Compaction policy changed before the archive could be committed.",
                )
            }
            inputTokens = null
            AndroidAgentLogger.info(
                "Context compact done: before_tokens=${before ?: -1}, before_chars=$chars, tools_chars=$toolsChars, " +
                    "after_chars=${contextChars()}, after_est_tokens=${AgentStaleToolResultProjection.estimateTokens(messages)}, " +
                    "before_messages=${beforeMessages}, after_messages=${messages.length()}, " +
                    "summary_in=${outcome.usage?.inputTokens ?: -1}, summary_out=${outcome.usage?.outputTokens ?: -1}",
            )
            onEvent(
                AgentEvent.ContextCompaction(
                    operationId = operation,
                    phase = AgentEvent.ContextCompaction.PHASE_COMPLETED,
                    tokensBefore = before,
                    usage = outcome.usage,
                    archiveId = outcome.archiveId,
                ),
            )
        } catch (failure: Exception) {
            runController.throwIfCancelled()
            val reasonCode = (failure as? AgentModelFailure)?.code ?: "CONTEXT_SUMMARY_FAILED"
            // 自动压缩失败不该终止整轮：确定性投影仍在兜底，等水位再涨一截再试。
            if (!force) autoCompactionRetryAtTokens = measuredTokens + AUTO_COMPACTION_RETRY_DELTA_TOKENS
            AndroidAgentLogger.warn(
                "Context compact failed: reason=$reasonCode, final=$final, force=$force, " +
                    "before_tokens=${before ?: -1}, chars=$chars, messages=${messages.length()}, " +
                    "retry_at=$autoCompactionRetryAtTokens",
            )
            onEvent(AgentEvent.ContextCompaction(operation, "failed", before,
                reasonCode = reasonCode))
            if (force && !final) throw failure
            // 已完成的回答仍成功交付；完整快照随终态 outbox 保存，不依赖先前检查点写入成功。
            if (final) committedSnapshot = createSnapshot(messages)
        }
    }

    /**
     * 0.70 水位预警：插入一条只存在于本次运行的提示消息，让模型收束任务，
     * 而不是等到 0.85 强制压缩时才发现前一阶段的工作要重新梳理。
     *
     * 用 `_eta_observation` 标记：不进持久 transcript，也不进压缩快照，避免影响用户回合计数。
     */
    private fun injectNearLimitWarning(windowTokens: Int, usedTokens: Int) {
        if (budgetWarned) return
        budgetWarned = true
        val percent = ((usedTokens.toLong() * 100) / windowTokens).coerceIn(0, 100)
        messages.put(
            AgentConversationCodec.userTextMessage(
                "上下文用量已接近本轮的上下文预算（约 $percent%）。请收束当前任务：优先完成并交付核心结果，" +
                    "把关键结论与未完成项简明记录，避免再展开新的长链路。",
            )
                .put("_eta_message_id", "user-$operationId-compaction-warning")
                .put("_eta_observation", true),
        )
        AndroidAgentLogger.info(
            "Context compact warning injected: used_tokens=$usedTokens, window=$windowTokens, percent=$percent, " +
                "messages=${messages.length()}",
        )
    }

    private fun durableHistory(source: JSONArray): List<AgentModelClient.ConversationMessage> {
        val durable = JSONArray()
        for (index in systemCount until source.length()) {
            val message = source.getJSONObject(index)
            if (!message.optBoolean("_eta_observation")) durable.put(message)
        }
        return AgentConversationCodec.transcript(durable, 0, sensitiveIds())
    }

    /**
     * token 计数可能缺失或滞后（部分服务商不回传 usage）。本地字符量是另一种口径：
     * 每轮都算一次总量，压缩判定与现场日志共用同一个数。
     */
    private fun contextChars(): Int {
        var total = 0L
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            total += message.optString("content").length
            // 思考内容同样占窗口；漏算会让"字符量兜底"在推理模型上低报。
            total += message.optString("reasoning_content").length
            val calls = message.optJSONArray("tool_calls")
            if (calls != null) {
                for (callIndex in 0 until calls.length()) {
                    total += calls.optJSONObject(callIndex)?.toString()?.length ?: 0
                }
            }
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        /** 预警线相对压缩预算，不再相对模型窗口。 */
        const val WARN_RATIO = 0.85
        const val TRIGGER_RATIO = 0.85
        /** 固定压缩预算（历史 + 工具目录）：长窗口模型也按这个水位做检查点。 */
        private const val COMPACT_BUDGET_TOKENS = 64_000
        /** 自动压缩失败后，上下文再涨这么多 token 才重试。 */
        private const val AUTO_COMPACTION_RETRY_DELTA_TOKENS = 8_000
        /** 窗口未知时的极端保护，只用于避免本地无限堆积；窗口已知时一律按 token 比例触发。 */
        const val MAX_CONTEXT_CHARS = 2_000_000L
    }
}
