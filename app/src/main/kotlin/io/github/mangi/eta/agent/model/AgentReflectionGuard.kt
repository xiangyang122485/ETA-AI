package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.AgentAfterActionSummary
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentModelClient

/**
 * 重复无效动作的识别与反思注入。
 *
 * 模型在失败后常把同一个动作原样再发一次：坐标只差一两像素，或者重新观察后点回同一个元素。
 * 这一步既浪费一整轮往返，也容易把"没生效"重复成"连续失败"。宿主记录每个界面动作与效果，
 * 当同一动作再次出现且上次判定为无效时，注入一条反思消息，要求换目标或换方式；
 * 同一动作最多提醒一次，整轮运行另有总次数上限。
 */
internal object AgentReflectionGuard {
    /** 一次运行最多注入几条反思；超过后交给模型自行收敛，避免提示词风暴。 */
    const val MAX_INJECTIONS = 3

    /** 只观察界面动作：终端、文件等工具的重试语义不同，不能按同一把尺子判"无效果"。 */
    private val GUI_ACTIONS = setOf(
        "tap", "tap_area", "tap_element",
        "long_press", "long_press_element",
        "swipe", "scroll", "scroll_element",
        "type_text", "press_key",
        "launch_app", "open_uri",
        "do_steps",
    )

    /** 这些参数每次观察都会变，或只影响等待策略，不构成"另一个动作"。 */
    private val VOLATILE_ARG_KEYS = setOf(
        "observation_id", "coordinate_space", "expect", "expect_gone", "timeout_ms",
    )

    /** 坐标允许 ±2px 抖动：模型重发时常见的偏移仍视为同一个动作。 */
    private val COORDINATE_KEYS = setOf(
        "x", "y", "x1", "y1", "x2", "y2",
        "from_x", "from_y", "to_x", "to_y",
        "start_x", "start_y", "end_x", "end_y",
        "cx", "cy",
    )

    private const val COORDINATE_TOLERANCE = 2

    fun participates(call: AgentModelClient.ToolCall): Boolean = call.name in GUI_ACTIONS

    /** 两次调用是不是同一个动作：工具相同，参数逐项相同（坐标给容差，易变参数忽略）。 */
    fun isSameAction(first: AgentModelClient.ToolCall, second: AgentModelClient.ToolCall): Boolean {
        if (first.name != second.name || !participates(first)) return false
        val left = runCatching { JSONObject(first.argumentsJson) }.getOrNull() ?: return false
        val right = runCatching { JSONObject(second.argumentsJson) }.getOrNull() ?: return false
        return argumentsMatch(left, right)
    }

    /**
     * 一次调用的结果是否算"无效"：明确失败，或动作后观察判定界面没有变化。
     * 结果未知（ACTION_OUTCOME_UNKNOWN、截断、没有基线）不算，宁可漏报也不能把不确定当失败。
     */
    fun isIneffective(result: AgentModelClient.ToolResult): Boolean {
        val json = runCatching { JSONObject(result.content) }.getOrNull() ?: return false
        if (!json.optBoolean("ok", false)) return true
        val after = json.optJSONObject("after") ?: return false
        return after.optString("change_verdict") == AgentAfterActionSummary.VERDICT_SAME
    }

    fun reflectionMessage(attempt: Int, toolName: String): String =
        "REFLECTION REQUIRED：你刚刚重复了此前已判定为「无效果或未成功」的动作（工具 $toolName）。" +
            "宿主据此要求换一种做法：不要原样重放；可以先重新观察、改用界面文字或元素定位、滚动后再找，" +
            "或者换一条路径。如果该动作其实已经生效，直接继续下一步。本次第 $attempt 次提醒。"

    /** 非界面工具连续失败到此数时提醒一次换路；成功后清零。 */
    const val FAILURE_STREAK_THRESHOLD = 3

    /**
     * 写文本或提交远端文件的工具：失败时最常见的错误是继续在终端里手工拼 base64。
     * 这些工具的换路提醒要直接点名可替代的写法，否则模型只会再换一次编码。
     */
    private val WRITE_OR_COMMIT_TOOLS = setOf(
        "terminal", "terminal_job", "terminal_daemon", "termux_run",
        "write_file", "edit_file", "write_document", "edit_document",
        "mcp_call", "mcp_tools",
    )

    /**
     * 非界面工具的连续失败跟踪：
     * 同一工具连续失败 [FAILURE_STREAK_THRESHOLD] 次就提醒一次，成功后清零；
     * 每段连续失败只提醒一次，避免提示词风暴，也不阻断调用。
     */
    class FailureStreakTracker(
        private val threshold: Int = FAILURE_STREAK_THRESHOLD,
    ) {
        private val counts = LinkedHashMap<String, Int>()
        private val reminded = HashSet<String>()

        /** @return 本次需要提醒时返回连续失败次数，否则 null。 */
        fun record(toolName: String, succeeded: Boolean): Int? {
            if (succeeded) {
                counts.remove(toolName)
                reminded.remove(toolName)
                return null
            }
            val count = (counts[toolName] ?: 0) + 1
            counts[toolName] = count
            if (count < threshold) return null
            return if (reminded.add(toolName)) count else null
        }
    }

    fun failureReminderMessage(attempt: Int, toolName: String, failures: Int): String = buildString {
        append("REFLECTION REQUIRED：工具 ").append(toolName).append(" 已连续失败 ")
        append(failures).append(" 次。不要再原样重试同一路径：先读清最近的错误信息，确认参数、路径与环境。")
        if (toolName in WRITE_OR_COMMIT_TOOLS) {
            append("写文本文件用 write_file/edit_file 直接写入，不要在终端手工拼 base64；")
            append("同一个单文件接口失败两次就换一种方法（本地写入后再提交、换用另一个工具、或先读回核对），")
            append("不要把第三次重试当作修复。")
        } else {
            append("同一调用失败两次就换参数、换工具或换路径，而不是第三次原样重试。")
        }
        append("本次第 ").append(attempt).append(" 次提醒。")
    }

    private fun argumentsMatch(left: JSONObject, right: JSONObject): Boolean {
        val keys = (left.keys().asSequence() + right.keys().asSequence())
            .filterNot { it in VOLATILE_ARG_KEYS }
            .toSet()
        return keys.all { key ->
            val a = left.opt(key)
            val b = right.opt(key)
            when {
                key in COORDINATE_KEYS && a is Number && b is Number ->
                    kotlin.math.abs(a.toDouble() - b.toDouble()) <= COORDINATE_TOLERANCE
                a is JSONObject && b is JSONObject -> argumentsMatch(a, b)
                a is JSONArray && b is JSONArray -> arraysMatch(a, b)
                else -> a?.toString() == b?.toString()
            }
        }
    }

    private fun arraysMatch(left: JSONArray, right: JSONArray): Boolean {
        if (left.length() != right.length()) return false
        return (0 until left.length()).all { index ->
            val a = left.opt(index)
            val b = right.opt(index)
            when {
                a is JSONObject && b is JSONObject -> argumentsMatch(a, b)
                a is JSONArray && b is JSONArray -> arraysMatch(a, b)
                else -> a?.toString() == b?.toString()
            }
        }
    }
}
