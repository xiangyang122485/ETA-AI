package io.github.mangi.eta.agent.askuser

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

internal data class AgentAskUserOption(
    val label: String,
    val description: String,
)

internal data class AgentAskUserQuestion(
    val question: String,
    val options: List<AgentAskUserOption>,
    val multiSelect: Boolean,
)

internal data class AgentAskUserRequest(
    val id: String,
    val runId: String,
    val questions: List<AgentAskUserQuestion>,
    val createdAt: Long,
)

/** 用户在一道题上的回答；没回答的题不进这个列表，结算时按「跳过」记录。 */
internal data class AgentAskUserResponse(
    val questionIndex: Int,
    val selected: List<String>,
    val otherText: String,
)

/** 侧车插件提问的宿主结果；status 为 answered / dismissed / timeout / cancelled。 */
internal data class AgentAskUserExternalResult(
    val status: String,
    val responses: List<AgentAskUserResponse> = emptyList(),
)

/**
 * 阻塞式提问的等待点。
 *
 * 与审批中心同一条思路：停在两次工具调用之间等答复，socket 上没有在途请求，所以等多久都不撞上游时限。
 * 一次调用可以带多道题，用户在一张卡上翻页作答；关掉卡片等于没有作答，跳过某道题只影响那道题。
 * 用户跳过或超时都不等于拒绝，模型应当带着「没有答复」继续或收尾。
 */
internal object AgentAskUserCenter {
    private const val WAIT_TIMEOUT_MS = 1_800_000L
    private const val POLL_MS = 200L
    private const val MAX_QUESTION_CHARS = 500
    private const val MAX_OPTION_LABEL_CHARS = 80
    private const val MAX_OPTION_DESCRIPTION_CHARS = 200
    private const val MAX_OTHER_CHARS = 1000
    private const val MIN_OPTIONS = 2
    private const val MAX_OPTIONS = 4
    internal const val MAX_QUESTIONS = 3
    private const val MAX_EXTERNAL_QUESTION_CHARS = 1600
    private val EXTERNAL_ID_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{3,79}$")

    private val lock = ReentrantLock()
    private val answered = lock.newCondition()
    private val decisions = mutableMapOf<String, Decision>()

    private val _pending = MutableStateFlow<List<AgentAskUserRequest>>(emptyList())
    val pending = _pending.asStateFlow()

    fun ask(
        runId: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): AgentModelClient.ToolResult {
        val parsed = parse(argumentsJson)
            ?: return AgentModelClient.ToolResult(
                result(
                    ok = false,
                    answered = false,
                    code = "INVALID_ARGUMENT",
                    message = "ask_user 需要 questions：每道题都要有 question 与 2~4 个带 label 的 options；" +
                        "本次没有向用户提问。",
                ),
            )
        val request = AgentAskUserRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            questions = parsed,
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info(
            "Agent ask_user requested: run=$runId, id=${request.id}, questions=${request.questions.size}, " +
                "options=${request.questions.sumOf { it.options.size }}",
        )
        val decision = await(request, isCancelled)
        if (decision == null) {
            val cancelled = isCancelled()
            return AgentModelClient.ToolResult(
                result(
                    ok = true,
                    answered = false,
                    code = if (cancelled) "RUN_CANCELLED" else "ASK_USER_NOT_ANSWERED",
                    message = if (cancelled) {
                        "用户在等待回答期间停止了本次运行；这些问题没有得到答复。"
                    } else {
                        "用户在 ${WAIT_TIMEOUT_MS / 60_000} 分钟内没有回答这些问题。不要重复提问同一问题；" +
                            "按已知信息继续，或如实说明缺少的输入后结束本轮。"
                    },
                ),
            )
        }
        if (decision.dismissed) {
            return AgentModelClient.ToolResult(
                result(
                    ok = true,
                    answered = false,
                    code = "USER_DISMISSED",
                    message = "用户关闭了提问卡片，没有作答。不要重复提问同一问题；按已知信息继续，" +
                        "或如实说明缺少的输入后结束本轮。",
                ),
            )
        }
        val responses = decision.responses.orEmpty()
        val answeredAny = responses.any { it.selected.isNotEmpty() || it.otherText.isNotEmpty() }
        return AgentModelClient.ToolResult(
            JSONObject(
                result(
                    ok = true,
                    answered = answeredAny,
                    code = if (answeredAny) null else "USER_SKIPPED",
                    message = if (answeredAny) {
                        "用户已回答这些问题；未作答的题在 answers 里标为 skipped。"
                    } else {
                        "用户跳过了全部问题。不要重复提问同一问题；按已知信息继续，" +
                            "或如实说明缺少的输入后结束本轮。"
                    },
                ),
            ).apply {
                put(
                    "answers",
                    JSONArray().also { array ->
                        request.questions.forEachIndexed { index, question ->
                            val response = responses.firstOrNull { it.questionIndex == index }
                            val item = JSONObject().put("question", question.question)
                            if (response == null || (response.selected.isEmpty() && response.otherText.isEmpty())) {
                                item.put("skipped", true)
                            } else {
                                item.put("selected", JSONArray().apply { response.selected.forEach(::put) })
                                if (response.otherText.isNotEmpty()) item.put("other", response.otherText)
                            }
                            array.put(item)
                        }
                    },
                )
            }.toString(),
        )
    }

    /**
     * 侧车插件（DSH `ctx.userQuestions` / `userInteraction`）发起的提问：复用同一张提问卡，
     * 允许 0~4 个选项和自由文本，结果按 DSH answer item 语义返回（未作答的题会被标记 skipped）。
     */
    fun askExternal(
        runId: String,
        questions: List<AgentAskUserQuestion>,
        requestId: String? = null,
        isCancelled: () -> Boolean = { false },
    ): AgentAskUserExternalResult {
        require(questions.isNotEmpty()) { "questions must not be empty" }
        val normalized = questions.take(MAX_QUESTIONS).map { question ->
            AgentAskUserQuestion(
                question = question.question.trim().take(MAX_EXTERNAL_QUESTION_CHARS),
                options = question.options
                    .filter { it.label.isNotBlank() }
                    .distinctBy { it.label }
                    .take(MAX_OPTIONS)
                    .map { it.copy(label = it.label.take(MAX_OPTION_LABEL_CHARS), description = it.description.take(MAX_OPTION_DESCRIPTION_CHARS)) },
                multiSelect = question.multiSelect,
            )
        }.filter { it.question.isNotEmpty() }
        require(normalized.isNotEmpty()) { "questions must not be empty" }
        val normalizedId = requestId?.trim()?.takeIf { it.matches(EXTERNAL_ID_PATTERN) }
        val uniqueId = normalizedId?.takeIf { candidate -> lock.withLock { _pending.value.none { it.id == candidate } } }
            ?: UUID.randomUUID().toString()
        val request = AgentAskUserRequest(
            id = uniqueId,
            runId = runId.take(120),
            questions = normalized,
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info("External ask_user requested: id=${request.id}, run=${request.runId}, questions=${request.questions.size}")
        val decision = await(request, isCancelled)
        if (decision == null) {
            return AgentAskUserExternalResult(if (isCancelled()) "cancelled" else "timeout")
        }
        if (decision.cancelled) return AgentAskUserExternalResult("cancelled")
        if (decision.dismissed) return AgentAskUserExternalResult("dismissed")
        return AgentAskUserExternalResult("answered", decision.responses.orEmpty())
    }

    /** 侧车客户端超时/断开时撤回自己的提问。 */
    fun cancelExternal(id: String): Boolean = resolve(id, Decision(responses = null, dismissed = false, cancelled = true))

    /** 用户按下卡片右上角的关闭：整张卡收起，算作没有作答。 */
    fun dismiss(id: String): Boolean = resolve(id, Decision(responses = null, dismissed = true))

    /**
     * 用户递交答案。没作答的题会被记成跳过；同一 id 只认第一次递交。
     */
    fun answer(id: String, responses: List<AgentAskUserResponse>): Boolean {
        val request = lock.withLock { _pending.value.firstOrNull { it.id == id } } ?: return false
        val normalized = responses.asSequence()
            .filter { it.questionIndex in request.questions.indices }
            .distinctBy { it.questionIndex }
            .map { response ->
                val question = request.questions[response.questionIndex]
                val labels = question.options.mapTo(mutableSetOf()) { it.label }
                val chosen = response.selected.asSequence()
                    .map { it.trim() }
                    .filter { it in labels }
                    .distinct()
                    .toList()
                    .let { if (question.multiSelect) it else it.take(1) }
                AgentAskUserResponse(
                    questionIndex = response.questionIndex,
                    selected = chosen,
                    otherText = response.otherText.trim().take(MAX_OTHER_CHARS),
                )
            }
            .toList()
        val answeredCount = normalized.count { it.selected.isNotEmpty() || it.otherText.isNotEmpty() }
        AndroidAgentLogger.info(
            "Agent ask_user answered: id=$id, responses=${normalized.size}, answered=$answeredCount",
        )
        return resolve(id, Decision(responses = normalized, dismissed = false))
    }

    fun clearRun(runId: String) {
        lock.withLock {
            _pending.update { list -> list.filterNot { it.runId == runId } }
        }
    }

    private fun resolve(id: String, decision: Decision): Boolean {
        lock.withLock {
            if (_pending.value.none { it.id == id } || id in decisions) return false
            decisions[id] = decision
            answered.signalAll()
        }
        return true
    }

    private fun await(
        request: AgentAskUserRequest,
        isCancelled: () -> Boolean,
    ): Decision? {
        _pending.update { it + request }
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        try {
            while (true) {
                lock.withLock {
                    decisions.remove(request.id)?.let { return it }
                    if (isCancelled()) return null
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return null
                    runCatching {
                        answered.await(remaining.coerceAtMost(POLL_MS), TimeUnit.MILLISECONDS)
                    }
                }
            }
        } finally {
            lock.withLock { decisions.remove(request.id) }
            _pending.update { list -> list.filterNot { it.id == request.id } }
        }
    }

    private class Decision(
        val responses: List<AgentAskUserResponse>?,
        val dismissed: Boolean,
        val cancelled: Boolean = false,
    )

    private fun parse(argumentsJson: String): List<AgentAskUserQuestion>? {
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: return null
        val rawQuestions = args.optJSONArray("questions")
        val questions = if (rawQuestions != null) {
            (0 until rawQuestions.length()).map { index ->
                parseQuestion(rawQuestions.optJSONObject(index)) ?: return null
            }
        } else {
            // 模型偶尔仍按单问的旧形状调用；同一份解析规则兜住，不至于因为少一层数组就整轮失败。
            listOf(parseSingleQuestion(args) ?: return null)
        }
        if (questions.isEmpty() || questions.size > MAX_QUESTIONS) return null
        return questions
    }

    private fun parseSingleQuestion(args: JSONObject): AgentAskUserQuestion? {
        val question = args.optString("question").trim().take(MAX_QUESTION_CHARS)
        if (question.isEmpty()) return null
        val options = parseOptions(args.optJSONArray("options") ?: return null) ?: return null
        return AgentAskUserQuestion(
            question = question,
            options = options,
            multiSelect = args.optBoolean("multi_select", false),
        )
    }

    private fun parseQuestion(item: JSONObject?): AgentAskUserQuestion? {
        if (item == null) return null
        val question = item.optString("question").trim().take(MAX_QUESTION_CHARS)
        if (question.isEmpty()) return null
        val options = parseOptions(item.optJSONArray("options") ?: return null) ?: return null
        return AgentAskUserQuestion(
            question = question,
            options = options,
            multiSelect = item.optBoolean("multi_select", false),
        )
    }

    private fun parseOptions(rawOptions: JSONArray): List<AgentAskUserOption>? {
        val options = (0 until rawOptions.length())
            .mapNotNull { index ->
                val item = rawOptions.opt(index)
                val label = when (item) {
                    is JSONObject -> item.optString("label")
                    is String -> item
                    else -> ""
                }.trim().take(MAX_OPTION_LABEL_CHARS)
                if (label.isEmpty()) return@mapNotNull null
                val description = (item as? JSONObject)
                    ?.optString("description")
                    ?.trim()
                    ?.take(MAX_OPTION_DESCRIPTION_CHARS)
                    .orEmpty()
                AgentAskUserOption(label, description)
            }
            .distinctBy { it.label }
            .take(MAX_OPTIONS)
        return options.takeIf { it.size >= MIN_OPTIONS }
    }

    private fun result(
        ok: Boolean,
        answered: Boolean,
        code: String?,
        message: String,
    ): String = JSONObject()
        .put("ok", ok)
        .put("answered", answered)
        .apply { code?.let { put("code", it) } }
        .put("message", message)
        .toString()
}