package io.github.mangi.eta.config

/**
 * 代理动用设备能力前，要不要先问用户。
 *
 * 默认 [AUTO]（他 2026-10-26 23:40 的要求）：新装和没动过这一项的用户从下一轮起就会看到风险线询问。
 * 自动这一档只踩到风险线才问，屏幕点击、只读命令、搜索都不打断，所以默认设在这里不会让日常任务卡住。
 */
internal enum class AgentApprovalMode(
    val persistedValue: String,
) {
    /** 每次执行命令、每次读取设备上的东西都先问。 */
    ASK_EVERY("ask_every"),

    /** 按规则判定风险，只有踩到风险线、或代理自己觉得这一步不对劲，才问。 */
    AUTO("auto"),

    /** 都不问。 */
    FULL_ACCESS("full_access"),
    ;

    companion object {
        val DEFAULT: AgentApprovalMode = AUTO

        /** 认不准的值（旧备份、手改）退回默认档，不猜中间档。 */
        fun resolve(persistedValue: String?): AgentApprovalMode =
            entries.firstOrNull { it.persistedValue == persistedValue } ?: DEFAULT
    }
}
