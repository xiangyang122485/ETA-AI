package io.github.mangi.eta.ui.screens.usage

import android.content.Context

internal data class TokenUsageBudget(
    val dailyTokens: Long = 0L,
    val monthlyTokens: Long = 0L,
) {
    val hasAny: Boolean get() = dailyTokens > 0L || monthlyTokens > 0L
}

internal object TokenUsageBudgetStore {
    private const val PREFS_NAME = "eta_token_usage_budget"
    private const val KEY_DAILY = "daily_tokens"
    private const val KEY_MONTHLY = "monthly_tokens"

    fun load(context: Context): TokenUsageBudget {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return TokenUsageBudget(
            dailyTokens = prefs.getLong(KEY_DAILY, 0L).coerceAtLeast(0L),
            monthlyTokens = prefs.getLong(KEY_MONTHLY, 0L).coerceAtLeast(0L),
        )
    }

    fun save(context: Context, budget: TokenUsageBudget) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_DAILY, budget.dailyTokens.coerceAtLeast(0L))
            .putLong(KEY_MONTHLY, budget.monthlyTokens.coerceAtLeast(0L))
            .apply()
    }
}
