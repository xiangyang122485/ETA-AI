package io.github.mangi.eta.agent.memory

/**
 * 「说了记下」和「真的记下」之间的接缝。
 *
 * 装机实测（vivo 测试机，同一 model_id、同一句话）：用户只陈述偏好时，
 * 即使系统提示已写明"本轮就调用 memory_write 或 memory_remember"，
 * 服务商仍返回 content 有正文、tools=0 的回复——模型在思考里点名了工具，手上没动。
 * 提示词推不动最后一步，所以由运行收尾处核对一次：正文声称已记录、本轮却没有记忆写入工具
 * 真正执行，就补一轮明确指令，让模型要么现在调用、要么明说没记。
 */
internal object AgentMemoryCommitGuard {
    /** 只有这两个算"真的记下了"；memory_recall / memory_get 是读，兑现不了记录的承诺。 */
    val writeToolNames = setOf("memory_write", "memory_remember")

    private val commitVerbs = "记下|记住|记录|记进|记到|写入|存进|存到|保存|添加|记入|存下"

    private val claimPatterns = listOf(
        Regex("(?:我|已|已经|刚刚|刚才|这就|马上|帮你|给你|替你)[^，。;；,.]{0,8}(?:$commitVerbs)"),
        Regex("(?:$commitVerbs)(?:了|好了|完成)"),
        // "recorded/stored" 单独出现时更可能是录屏或存档，只认第一人称说法，免得白补一轮。
        Regex("(?i)\\b(?:noted|remembered)\\b"),
        Regex("(?i)\\b(?:i|i've|i have|i'll|i will|we'll|we will)\\b[^.\\n]{0,40}\\b(?:note|noted|remember|record|save|store)\\w*"),
        Regex("(?i)\\bsaved?\\s+(?:to|in)\\s+memory\\b"),
    )

    /** 否认句里同样出现"记/保存"，必须先把它们摘掉，否则会把诚实的"我没记"再拖一轮。 */
    private val denialPatterns = listOf(
        Regex("(?:没|没有|未|不会|不需要|无需|别|不)[^，。;；,.]{0,6}(?:${commitVerbs}|存|记)"),
        Regex("(?i)\\b(?:not|never)\\s+(?:be\\s+)?(?:saved|save|recorded|noted|stored|written|remembered)\\b"),
        Regex("(?i)\\b(?:didn'?t|don'?t|won'?t|haven'?t|hasn'?t)\\s+(?:save|note|remember|record|store|write)\\w*"),
    )

    fun claimsCommit(text: String): Boolean {
        if (text.isBlank()) return false
        if (denialPatterns.any { it.containsMatchIn(text) }) return false
        return claimPatterns.any { it.containsMatchIn(text) }
    }

    fun nudgeMessage(): String =
        "系统核对：上一条回复声称已经把信息记进长期记忆，但本轮没有任何记忆写入工具被真正调用，" +
            "那条信息此刻既不在 MEMORY.md，也不在记忆档案里。" +
            "如果确实要记，就在此刻调用 memory_write（核心层）或 memory_remember（档案层）；" +
            "密钥、验证码这类内容不要写进去。" +
            "如果该信息不需要长期保存，请直接说明本次未记录，不要重复先前的表述。"
}
