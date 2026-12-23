package io.github.mangi.eta.config

/**
 * 模型回复期间用户再次发送消息时的处理方式。
 *
 * 只影响输入框的发送键；长按打断作为显式覆盖始终可用。
 * [SYSTEM] 下消息先入队，由排队横幅里的「打断 / 引导 / 排队」按条决定。
 */
internal enum class AgentSendMode(
    val persistedValue: String,
) {
    /** 入队后不自动处理，由排队横幅逐条选择打断、引导或排队。 */
    SYSTEM("system"),

    /** 直接停止当前这一轮，把新消息作为下一轮的用户输入。 */
    INTERRUPT("interrupt"),

    /** 等当前任务结束后按顺序发出。 */
    QUEUE("queue"),

    /** 交给正在运行的那一轮作为补充指令，不中断它。 */
    GUIDE("guide"),
    ;

    companion object {
        val DEFAULT: AgentSendMode = SYSTEM

        fun resolve(persistedValue: String?): AgentSendMode =
            entries.firstOrNull { it.persistedValue == persistedValue } ?: DEFAULT
    }
}
