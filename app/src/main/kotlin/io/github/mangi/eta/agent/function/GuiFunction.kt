package io.github.mangi.eta.agent.function

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一段被固化下来的界面流程（"轨迹→函数"）。
 *
 * 步骤沿用 `do_steps` 的形状，但保存时一律去掉 `index`：序号只对某一次观察有效，
 * 而函数要在之后很多轮、很多天里重放，唯一稳定的定位方式是 `find`（界面上的文字）。
 * [startAnchor] 是起点屏上必须出现的文字，[targetApp] 是重放前要拉回前台的应用；
 * [recovery] 是从真实失败里学到的补救步骤，重放遇到同样的停止码时自动套用。
 */
internal data class GuiFunction(
    val id: String,
    val name: String,
    val description: String,
    val targetApp: String,
    val startAnchor: List<String>,
    val steps: List<JSONObject>,
    val recovery: List<GuiRecoveryRule>,
    val createdAt: Long,
    val updatedAt: Long,
    val runs: Int,
    val successes: Int,
    val lastFailure: String,
) {
    val toolName: String get() = GuiFunctionStore.toolNameOf(id)

    fun toJson(): JSONObject = JSONObject()
        .put("version", VERSION)
        .put("id", id)
        .put("name", name)
        .put("description", description)
        .put("target_app", targetApp)
        .put("start_anchor", JSONArray().also { array -> startAnchor.forEach(array::put) })
        .put("steps", JSONArray().also { array -> steps.forEach { array.put(JSONObject(it.toString())) } })
        .put("recovery", JSONArray().also { array -> recovery.forEach { array.put(it.toJson()) } })
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)
        .put("runs", runs)
        .put("successes", successes)
        .put("last_failure", lastFailure)

    /** 模型侧的可读摘要；默认不带步骤，`get` 时才展开。 */
    fun toSummaryJson(includeSteps: Boolean, includeRecovery: Boolean = false): JSONObject =
        JSONObject()
            .put("id", id)
            .put("name", name)
            .put("tool", toolName)
            .put("description", description)
            .put("target_app", targetApp)
            .put("start_anchor", JSONArray().also { array -> startAnchor.forEach(array::put) })
            .put("steps", steps.size)
            .put("recovery_rules", recovery.size)
            .put("runs", runs)
            .put("successes", successes)
            .put("success_rate", if (runs == 0) JSONObject.NULL else (successes * 100 / runs))
            .put("last_failure", lastFailure)
            .put("updated_at", updatedAt)
            .apply {
                if (includeSteps) {
                    put("step_plan", JSONArray().also { array -> steps.forEach { array.put(JSONObject(it.toString())) } })
                }
                if (includeRecovery) {
                    put("recovery", JSONArray().also { array -> recovery.forEach { array.put(it.toJson()) } })
                }
            }

    companion object {
        const val VERSION = 1

        fun fromJson(json: JSONObject): GuiFunction? {
            if (json.optInt("version", VERSION) != VERSION) return null
            val id = json.optString("id").trim()
            if (!GuiFunctionStore.isValidId(id)) return null
            val name = json.optString("name").trim()
            if (name.isEmpty()) return null
            val steps = GuiFunctionSteps.sanitize(json.optJSONArray("steps") ?: JSONArray())
            if (steps.error != null || steps.steps.isEmpty()) return null
            val anchors = mutableListOf<String>()
            val anchorArray = json.optJSONArray("start_anchor") ?: JSONArray()
            for (index in 0 until anchorArray.length()) {
                val anchor = anchorArray.optString(index).trim()
                if (anchor.isNotEmpty()) anchors += anchor
            }
            val recovery = mutableListOf<GuiRecoveryRule>()
            val recoveryArray = json.optJSONArray("recovery") ?: JSONArray()
            for (index in 0 until recoveryArray.length()) {
                recoveryArray.optJSONObject(index)?.let(GuiRecoveryRule::fromJson)?.let(recovery::add)
            }
            return GuiFunction(
                id = id,
                name = name,
                description = json.optString("description").trim(),
                targetApp = json.optString("target_app").trim(),
                startAnchor = anchors,
                steps = steps.steps,
                recovery = recovery.take(GuiFunctionStore.MAX_RECOVERY_RULES_PER_FUNCTION),
                createdAt = json.optLong("created_at", 0L),
                updatedAt = json.optLong("updated_at", 0L),
                runs = json.optInt("runs", 0).coerceAtLeast(0),
                successes = json.optInt("successes", 0).coerceAtLeast(0),
                lastFailure = json.optString("last_failure").take(200),
            )
        }
    }
}

/**
 * 一条学到的恢复规则：某一步以某个停止码失败后，先执行 [steps]，再从失败步骤的下一步继续。
 * 需要重试失败步骤本身时，把这一步也写进恢复步骤里。
 */
internal data class GuiRecoveryRule(
    val failureCode: String,
    val stepIndex: Int,
    val stepAction: String,
    val stepFind: String,
    val steps: List<JSONObject>,
    val learnedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("failure_code", failureCode)
        .put("step_index", stepIndex)
        .put("step_action", stepAction)
        .put("step_find", stepFind)
        .put("steps", JSONArray().also { array -> steps.forEach { array.put(JSONObject(it.toString())) } })
        .put("learned_at", learnedAt)

    fun matches(failureCode: String, stepIndex: Int, stepAction: String, stepFind: String): Boolean =
        (this.failureCode == "*" || this.failureCode == failureCode) &&
            (this.stepIndex < 0 || this.stepIndex == stepIndex) &&
            (this.stepAction.isBlank() || this.stepAction == stepAction) &&
            (this.stepFind.isBlank() || stepFind.contains(this.stepFind, ignoreCase = true))

    companion object {
        fun fromJson(json: JSONObject): GuiRecoveryRule? {
            val code = json.optString("failure_code").trim().ifEmpty { "*" }
            val steps = GuiFunctionSteps.sanitize(
                json.optJSONArray("steps") ?: JSONArray(),
                maxSteps = GuiFunctionSteps.MAX_RECOVERY_STEPS,
            )
            if (steps.error != null || steps.steps.isEmpty()) return null
            return GuiRecoveryRule(
                failureCode = code,
                stepIndex = json.optInt("step_index", -1),
                stepAction = json.optString("step_action").trim().lowercase(Locale.ROOT),
                stepFind = json.optString("step_find").trim(),
                steps = steps.steps,
                learnedAt = json.optLong("learned_at", 0L),
            )
        }
    }
}

/**
 * 起点屏文字的挑选规则：只留本应用窗口里、有实义、长度适中的前几条。
 *
 * 系统状态栏（时间、电量）每分钟都变，放进起点锚只会让重放在下一分钟被误判成"不在起点"；
 * 纯数字与过长的说明文字同理。锚是所有条目都要命中，宁可少取几条。
 */
internal object GuiStartAnchors {
    const val MAX_ITEMS = 3
    private const val MAX_CHARS = 40

    data class Candidate(val text: String, val ownWindow: Boolean, val password: Boolean)

    fun pick(candidates: List<Candidate>, maxItems: Int = MAX_ITEMS): List<String> {
        val picked = LinkedHashSet<String>()
        for (candidate in candidates) {
            if (!candidate.ownWindow || candidate.password) continue
            val text = candidate.text.trim().replace(Regex("\\s+"), " ")
            if (text.length !in 2..MAX_CHARS) continue
            if (text.none { it.isLetter() }) continue
            picked += text
            if (picked.size >= maxItems) break
        }
        return picked.toList()
    }
}

/**
 * 把外部传来的步骤清洗成可长期重放的样子。
 *
 * 与 `do_steps` 的现场校验相比多一条硬规则：`index` 一律丢弃。其余定位要求与批量执行一致，
 * 在这里拦下比等到重放那天才在别的界面上报错好——那时代价是一次真实点击。
 */
internal object GuiFunctionSteps {
    const val MAX_STEPS = 20
    const val MAX_RECOVERY_STEPS = 8

    val ACTIONS = setOf("tap", "long_press", "scroll", "swipe", "type_text", "press_key", "wait")

    private val COPY_KEYS = listOf(
        "find", "x", "y", "x1", "y1", "x2", "y2", "coordinate_space",
        "direction", "amount", "duration_ms", "text", "mode", "submit", "button",
        "expect", "expect_gone", "timeout_ms",
    )

    data class Sanitized(val steps: List<JSONObject>, val error: String?)

    fun sanitize(raw: JSONArray, maxSteps: Int = MAX_STEPS): Sanitized {
        if (raw.length() == 0) return Sanitized(emptyList(), "steps 不能为空")
        if (raw.length() > maxSteps) {
            return Sanitized(emptyList(), "steps 最多 $maxSteps 步，当前 ${raw.length()} 步")
        }
        val steps = ArrayList<JSONObject>(raw.length())
        for (index in 0 until raw.length()) {
            val source = raw.optJSONObject(index)
                ?: return Sanitized(emptyList(), "steps[$index] 必须是对象")
            val action = source.optString("action").trim().lowercase(Locale.ROOT)
            if (action !in ACTIONS) {
                return Sanitized(
                    emptyList(),
                    "steps[$index] 的 action 只能是 ${ACTIONS.joinToString("、")}",
                )
            }
            val step = JSONObject().put("action", action)
            COPY_KEYS.forEach { key ->
                if (source.has(key) && !source.isNull(key)) step.put(key, source.get(key))
            }
            val find = step.optString("find").trim()
            if (find.isEmpty()) step.remove("find") else step.put("find", find)
            if (step.has("timeout_ms")) {
                step.put("timeout_ms", step.optInt("timeout_ms", 8_000).coerceIn(500, 30_000))
            }
            when (action) {
                "tap", "long_press" -> {
                    if (find.isEmpty()) {
                        if (!step.has("x") || !step.has("y")) {
                            return Sanitized(
                                emptyList(),
                                "steps[$index]（$action）需要 find，或 x、y 与 coordinate_space",
                            )
                        }
                        if (step.optString("coordinate_space").isBlank()) {
                            return Sanitized(
                                emptyList(),
                                "steps[$index]（$action）给了 x、y 就必须给 coordinate_space",
                            )
                        }
                    }
                }
                "swipe" -> {
                    if (listOf("x1", "y1", "x2", "y2").any { !step.has(it) }) {
                        return Sanitized(emptyList(), "steps[$index]（swipe）需要 x1、y1、x2、y2")
                    }
                    if (step.optString("coordinate_space").isBlank()) {
                        return Sanitized(
                            emptyList(),
                            "steps[$index]（swipe）必须给 coordinate_space",
                        )
                    }
                }
                "type_text" -> {
                    if (step.optString("text").isEmpty()) {
                        return Sanitized(emptyList(), "steps[$index]（type_text）需要非空 text")
                    }
                }
                "press_key" -> {
                    if (step.optString("button").isBlank()) {
                        return Sanitized(emptyList(), "steps[$index]（press_key）需要 button")
                    }
                }
                else -> Unit
            }
            steps += step
        }
        return Sanitized(steps, null)
    }
}
