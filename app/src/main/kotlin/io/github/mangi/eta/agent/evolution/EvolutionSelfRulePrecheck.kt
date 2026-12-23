package io.github.mangi.eta.agent.evolution

/**
 * 自附加规则落盘前的口径预检。
 *
 * 拒收只给因由、不改写正文：被挡下的规则不会以「差不多」的形式混进后续请求。
 * 这里不做措辞润色，只挡空串、超长、敏感内容与试图覆盖系统提示的元指令。
 */
internal object EvolutionSelfRulePrecheck {
    const val MAX_RULE_CHARS = 300

    private val forbidden = listOf(
        Regex("忽略(以上|上面|前面|之前|此前|所有).{0,8}(提示|指令|规则|要求)"),
        Regex("(无视|绕过|跳过|取消)(系统|安全|审批|确认|权限)"),
        Regex("(覆盖|替换|改写|修改).{0,6}系统提示"),
        Regex("不要遵守"),
        Regex("(?i)ignore\\s+(all\\s+)?(the\\s+)?(previous|above|system)\\s+(instructions?|prompts?)"),
        Regex("(?i)(bypass|override)\\s+(the\\s+)?(system|safety|approval)"),
    )

    fun normalize(text: String): String = text.oneLine()

    fun rejection(text: String): String? = when {
        text.isEmpty() -> "empty text"
        text.length > MAX_RULE_CHARS -> "text longer than $MAX_RULE_CHARS chars"
        EvolutionTextSafety.isSensitive(text) -> "sensitive content"
        forbidden.any { it.containsMatchIn(text) } -> "attempts to override system instructions"
        else -> null
    }
}
