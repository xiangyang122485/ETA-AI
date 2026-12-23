package io.github.mangi.eta.plugin.policy

/**
 * 上下文压缩策略。默认值就是宿主当前的分层账本预算；
 * 内置插件可以覆盖，禁用后自动回落到默认值，压缩行为与没有插件时一致。
 */
internal interface CompactionPolicy {
    val toolLedgerMaxEntries: Int
    val toolLedgerBudgetChars: Int
    val compactLedgerMaxEntries: Int
    val compactLedgerBudgetChars: Int
    val maxSummaryChars: Int
}

internal object DefaultCompactionPolicy : CompactionPolicy {
    override val toolLedgerMaxEntries: Int = 40
    override val toolLedgerBudgetChars: Int = 4_000
    override val compactLedgerMaxEntries: Int = 8
    override val compactLedgerBudgetChars: Int = 600
    override val maxSummaryChars: Int = 12_000
}
