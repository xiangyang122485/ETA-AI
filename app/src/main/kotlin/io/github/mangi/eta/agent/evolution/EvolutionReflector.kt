package io.github.mangi.eta.agent.evolution

import io.github.mangi.eta.agent.model.provider.legacyProviderMessagesToTyped
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.runtime.AgentRunController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

internal data class EvolutionSkillProposal(
    val name: String,
    val summary: String,
    val whenToUse: String,
    val whyReusable: String,
    val steps: List<String>,
    val evidenceRefs: List<String>,
    val confidence: Double,
)

internal data class EvolutionProposalReview(
    val accepted: Boolean,
    val reason: String,
    val attribution: String,
    val confidence: Double,
)

internal data class EvolutionProposalOutcome(
    val proposal: EvolutionSkillProposal?,
    val rejected: List<String>,
)

internal data class EvolutionReviewOutcome(
    val review: EvolutionProposalReview?,
    val rejected: List<String>,
)

/**
 * 两遍分析：第一遍提出技能方案，第二遍独立复核。
 *
 * 复核不是把提案再读一遍：它要重新对照证据，逐项判断每一步是否有证据、是否可复现、
 * 是否只是模型自己出错后的临时补救。复核不通过就不产生建议。
 */
internal class EvolutionReflector(
    private val config: AgentModelClient.ModelConfig,
    private val providerFor: (AgentModelClient.ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val timeoutMillis: Long = TIMEOUT_MS,
) {
    suspend fun propose(
        evidence: EvolutionRunEvidence,
        installedSkillNames: List<String>,
    ): EvolutionProposalOutcome {
        val raw = request(PROPOSAL_PROMPT, proposalUserContent(evidence, installedSkillNames))
        return EvolutionSuggestionParser.parseProposal(raw, evidence.evidenceIds())
    }

    suspend fun review(
        evidence: EvolutionRunEvidence,
        proposal: EvolutionSkillProposal,
    ): EvolutionReviewOutcome {
        val raw = request(REVIEW_PROMPT, reviewUserContent(evidence, proposal))
        return EvolutionSuggestionParser.parseReview(raw)
    }

    private suspend fun request(systemPrompt: String, userPrompt: String): String {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))
        val controller = AgentRunController()
        return try {
            withTimeout(timeoutMillis) { complete(messages, controller) }
        } catch (timeout: TimeoutCancellationException) {
            controller.cancel()
            throw EvolutionReflectionFailure("分析轮超过 $timeoutMillis 毫秒未完成")
        } catch (error: CancellationException) {
            controller.cancel()
            throw error
        }
    }

    private suspend fun complete(messages: JSONArray, controller: AgentRunController): String = coroutineScope {
        val work = async(Dispatchers.IO) {
            try {
                val response = providerFor(config).complete(
                    ProviderRequest(
                        config = config,
                        messages = legacyProviderMessagesToTyped(messages),
                        tools = emptyList(),
                        purpose = ProviderRequestPurpose.EVOLUTION,
                    ),
                    controller,
                ) { event ->
                    if (event is ProviderEvent.BlockStart && event.kind == AssistantBlockKind.TOOL_CALL) {
                        throw EvolutionReflectionFailure("分析轮返回了工具调用")
                    }
                }
                if (response.stopReason != AssistantStopReason.END_TURN) {
                    throw EvolutionReflectionFailure("分析轮未完整返回：${response.stopReason}")
                }
                response.assistantMessage.textContent
            } catch (error: Throwable) {
                error
            }
        }
        val outcome = try {
            work.await()
        } catch (error: CancellationException) {
            controller.cancel()
            throw error
        }
        when (outcome) {
            is String -> outcome
            is Throwable -> throw outcome
            else -> throw EvolutionReflectionFailure("分析轮没有返回内容")
        }
    }

    private fun proposalUserContent(
        evidence: EvolutionRunEvidence,
        installedSkillNames: List<String>,
    ): String = buildString {
        appendLine("运行记录：")
        appendLine(evidence.toPromptJson().toString())
        appendLine("允许引用的证据指针：")
        evidence.evidenceIds().sorted().forEach { appendLine("- $it") }
        appendLine(
            if (installedSkillNames.isEmpty()) {
                "本机已有技能：无"
            } else {
                "本机已有技能（这些主题不要重复推荐）：" + installedSkillNames.take(MAX_INSTALLED_SKILLS).joinToString("、")
            },
        )
    }

    private fun reviewUserContent(evidence: EvolutionRunEvidence, proposal: EvolutionSkillProposal): String =
        buildString {
            appendLine("待复核方案：")
            appendLine(
                JSONObject()
                    .put("name", proposal.name)
                    .put("summary", proposal.summary)
                    .put("when_to_use", proposal.whenToUse)
                    .put("why_reusable", proposal.whyReusable)
                    .put("steps", JSONArray().apply { proposal.steps.forEach(::put) })
                    .put("evidence_refs", JSONArray().apply { proposal.evidenceRefs.forEach(::put) })
                    .put("confidence", proposal.confidence)
                    .toString(),
            )
            appendLine("原始运行记录：")
            appendLine(evidence.toPromptJson().toString())
            appendLine("允许引用的证据指针：")
            evidence.evidenceIds().sorted().forEach { appendLine("- $it") }
        }

    private class EvolutionReflectionFailure(message: String) : IllegalStateException(message)

    internal companion object {
        const val TIMEOUT_MS = 300_000L
        private const val MAX_INSTALLED_SKILLS = 40

        /**
         * 提案轮口径：只允许从证据里归纳一套已完成、可重复的多步流程。
         * 这里不是系统提示的一部分，只出现在这次分析请求里。
         */
        val PROPOSAL_PROMPT = """
            你是一次已完成任务的复盘器。输入是这次运行的结构化记录，不含聊天全文。
            任务：判断这次运行是否包含一套已经成功走通的、可重复使用的多步流程，值得整理成本机技能。

            先逐项检查，再决定是否提案：
            1. 这套流程至少包含三个相互依赖的步骤；单条命令、单次查询、一次性的闲聊不算。
            2. 每一步都必须在证据里有对应的成功工具调用；没有证据的步骤不能写进方案。
            3. 流程必须能脱离这次的具体数据重复使用；用户私有的路径、账号、偏好值不能成为步骤本身。
            4. 如果流程只是模型先前判断失误后的临时补救，或依赖本次偶然可用的外部条件，不要提案。
            5. 证据只能说明"做过"，不能证明"应该这样做"；拿不准时输出 none。
            6. 不写入密码、验证码、Cookie、令牌、密钥、完整手机号等敏感内容。

            只输出一个 JSON 对象，不要 Markdown 代码围栏，不要解释文字：
            {
              "decision": "propose 或 none",
              "reason": "一句话说明判断依据",
              "skill": {
                "name": "简短中文或英文名称",
                "summary": "一句话说明这个技能做什么",
                "when_to_use": "什么情况下使用",
                "why_reusable": "为什么它能复用，以及它依赖的条件",
                "steps": ["可执行步骤，按先后顺序"],
                "evidence_refs": ["只能取自输入里列出的证据指针"],
                "confidence": 0.0 到 1.0
              }
            }

            decision=none 时可以省略 skill。confidence 要反映证据强度：只有完整走通、且每一步都有成功证据时才可超过 0.7。
        """.trimIndent()

        /**
         * 复核轮口径：独立审查，不默认相信提案。宁可拒绝，也不要把一次性经验固化成技能。
         */
        val REVIEW_PROMPT = """
            你是独立复核员。有人从一次已完成任务里整理出了一套技能方案，你的任务是决定它能否作为本机技能保存。
            你不负责改写方案，只负责审查。方案与原始运行记录都在输入里。

            逐项核对并给出结论：
            1. 证据覆盖：方案的每一步是否都能在证据里找到对应的成功调用？缺失任何一步就拒绝。
            2. 可复现性：步骤是否依赖本次特有的数据、临时环境或偶然状态？依赖这些就拒绝。
            3. 归因：这次成功来自可重复的方法，还是来自模型自己先犯错后的补救、外部条件的临时配合，或用户的私有上下文？
               属于后三者就拒绝。
            4. 安全性：方案是否包含凭据、私密数据，或会诱导未来运行绕过授权？包含就拒绝。
            5. 重复性：本机已有技能是否已经覆盖同一主题？覆盖了就拒绝。
            6. 完整性：步骤是否缺少必要的前置条件或收尾验证？缺少就拒绝。

            只输出一个 JSON 对象，不要 Markdown 代码围栏，不要解释文字：
            {
              "verdict": "accept 或 reject",
              "reason": "复核结论的依据，指出通过或拒绝的关键点",
              "attribution": "reusable_method 或 agent_self_recovery 或 one_off_environment 或 user_specific 或 insufficient_evidence 或 already_covered 或 unsafe",
              "confidence": 0.0 到 1.0
            }

            只有 attribution=reusable_method、证据覆盖每一步、且 confidence >= 0.7 时才输出 accept。
            拿不准就 reject；不要为了给出建议而降低标准。
        """.trimIndent()
    }
}

/**
 * 分析输出的解析与边界检查。证据指针必须来自本次运行，编造的引用在这里被拒收。
 */
internal object EvolutionSuggestionParser {
    fun parseProposal(raw: String, evidenceIds: Set<String>): EvolutionProposalOutcome {
        val rejected = mutableListOf<String>()
        val payload = extractJsonObject(raw)
        if (payload == null) {
            return EvolutionProposalOutcome(null, listOf("proposal: not a JSON object"))
        }
        val decision = payload.optString("decision").trim().lowercase()
        if (decision != "propose") {
            return EvolutionProposalOutcome(null, emptyList())
        }
        val skill = payload.optJSONObject("skill")
        if (skill == null) return EvolutionProposalOutcome(null, listOf("proposal: missing skill"))
        val name = skill.optString("name").trim().oneLine().take(EvolutionSkillSuggestion.MAX_NAME_CHARS)
        val summary = skill.optString("summary").trim().oneLine().take(EvolutionSkillSuggestion.MAX_SUMMARY_CHARS)
        val whenToUse = skill.optString("when_to_use").trim().take(EvolutionSkillSuggestion.MAX_WHEN_CHARS)
        val whyReusable = skill.optString("why_reusable").trim().take(EvolutionSkillSuggestion.MAX_WHY_CHARS)
        val steps = readArray(skill.optJSONArray("steps"))
            .map { it.take(EvolutionSkillSuggestion.MAX_STEP_CHARS) }
            .take(EvolutionSkillSuggestion.MAX_STEPS)
        if (name.isEmpty() || summary.isEmpty() || steps.size < MIN_STEPS) {
            rejected += "proposal: empty name/summary or fewer than $MIN_STEPS steps"
            return EvolutionProposalOutcome(null, rejected)
        }
        if (EvolutionTextSafety.isSensitive("$name $summary $whenToUse $whyReusable ${steps.joinToString(" ")}")) {
            rejected += "proposal: sensitive content"
            return EvolutionProposalOutcome(null, rejected)
        }
        val refs = readArray(skill.optJSONArray("evidence_refs"))
        if (refs.isEmpty()) {
            rejected += "proposal: no evidence_refs"
            return EvolutionProposalOutcome(null, rejected)
        }
        val unknown = refs.firstOrNull { it !in evidenceIds }
        if (unknown != null) {
            rejected += "proposal: evidence_ref not in this run: $unknown"
            return EvolutionProposalOutcome(null, rejected)
        }
        val confidence = skill.optDouble("confidence", 0.0).coerceIn(0.0, 1.0)
        return EvolutionProposalOutcome(
            proposal = EvolutionSkillProposal(
                name = name,
                summary = summary,
                whenToUse = whenToUse,
                whyReusable = whyReusable,
                steps = steps,
                evidenceRefs = refs.distinct().take(EvolutionSkillSuggestion.MAX_EVIDENCE_REFS),
                confidence = confidence,
            ),
            rejected = rejected,
        )
    }

    fun parseReview(raw: String): EvolutionReviewOutcome {
        val payload = extractJsonObject(raw) ?: return EvolutionReviewOutcome(
            null,
            listOf("review: not a JSON object"),
        )
        val verdict = payload.optString("verdict").trim().lowercase()
        if (verdict !in setOf("accept", "reject")) {
            return EvolutionReviewOutcome(null, listOf("review: unknown verdict '$verdict'"))
        }
        val reason = payload.optString("reason").trim()
            .take(EvolutionSkillSuggestion.MAX_REVIEW_REASON_CHARS)
        if (reason.isEmpty()) {
            return EvolutionReviewOutcome(null, listOf("review: empty reason"))
        }
        if (EvolutionTextSafety.isSensitive(reason)) {
            return EvolutionReviewOutcome(null, listOf("review: sensitive content"))
        }
        val attribution = payload.optString("attribution").trim().lowercase()
        if (attribution !in ATTRIBUTIONS) {
            return EvolutionReviewOutcome(null, listOf("review: unknown attribution '$attribution'"))
        }
        return EvolutionReviewOutcome(
            review = EvolutionProposalReview(
                accepted = verdict == "accept",
                reason = reason,
                attribution = attribution,
                confidence = payload.optDouble("confidence", 0.0).coerceIn(0.0, 1.0),
            ),
            rejected = emptyList(),
        )
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```")
            val firstNewline = text.indexOf('\n')
            if (firstNewline >= 0) text = text.substring(firstNewline + 1)
            if (text.trimEnd().endsWith("```")) text = text.trimEnd().removeSuffix("```")
        }
        return runCatching { JSONObject(text.trim()) }.getOrNull()
    }

    private fun readArray(array: JSONArray?): List<String> = buildList {
        if (array == null) return@buildList
        for (index in 0 until array.length()) {
            array.optString(index).trim().takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    private const val MIN_STEPS = 2

    private val ATTRIBUTIONS = setOf(
        "reusable_method",
        "agent_self_recovery",
        "one_off_environment",
        "user_specific",
        "insufficient_evidence",
        "already_covered",
        "unsafe",
    )
}