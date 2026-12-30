package io.github.mangi.eta.ui.screens.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.TokenUsageEntity
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class TokenUsageTotals(
    val requests: Int = 0,
    val input: Int = 0,
    val output: Int = 0,
    val reasoning: Int = 0,
    val cached: Int = 0,
    val cacheWrite: Int = 0,
    val decodeTokens: Int = 0,
    val decodeMs: Long = 0,
    val ttftMs: Long = 0,
    val ttftSteps: Int = 0,
) {
    val total: Int get() = input + output
    val speed: Double? get() = if (decodeMs > 0) decodeTokens * 1000.0 / decodeMs else null
    val averageTtftMs: Long? get() = if (ttftSteps > 0) ttftMs / ttftSteps else null
    val cacheHitRate: Double? get() = if (input > 0) cached * 100.0 / input else null
}

private fun List<TokenUsageEntity>.totals(): TokenUsageTotals = TokenUsageTotals(
    requests = size,
    input = sumOf { it.inputTokens },
    output = sumOf { it.outputTokens },
    reasoning = sumOf { it.reasoningTokens },
    cached = sumOf { it.cachedTokens },
    cacheWrite = sumOf { it.cacheWriteTokens },
    decodeTokens = sumOf { it.decodeTokens },
    decodeMs = sumOf { it.decodeMs },
    ttftMs = sumOf { it.ttftMs },
    ttftSteps = sumOf { it.ttftSteps },
)

private fun parseBudgetInput(text: String): Long? {
    val normalized = text.trim().replace(",", "").replace("，", "").replace("_", "")
    if (normalized.isEmpty()) return 0L
    return normalized.toLongOrNull()?.takeIf { it >= 0L }
}

@Composable
internal fun TokenUsageScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val rows by remember(context) {
        EtaDatabase.get(context.applicationContext).tokenUsageDao().observeAll()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var budget by remember(context) { mutableStateOf(TokenUsageBudgetStore.load(context)) }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var budgetError by remember { mutableStateOf(false) }
    val dailyBudgetState = remember { TextFieldState() }
    val monthlyBudgetState = remember { TextFieldState() }
    val backdrop = currentGlassOverlayBackdrop()
    var rangeDays by remember { mutableIntStateOf(7) }

    val todayDate = LocalDate.now()
    val todayKey = todayDate.toString()
    val monthPrefix = todayDate.format(DateTimeFormatter.ofPattern("yyyy-MM"))
    val today = rows.filter { it.dayKey == todayKey }
    val month = rows.filter { it.dayKey.startsWith(monthPrefix) }
    val rangeStartKey = todayDate.minusDays((rangeDays - 1).toLong()).toString()
    val rangeRows = rows.filter { it.dayKey >= rangeStartKey && it.dayKey <= todayKey }
    val todayTotals = today.totals()
    val monthTotals = month.totals()
    val allTotals = rows.totals()
    val rangeTotals = rangeRows.totals()
    val daysInMonth = todayDate.lengthOfMonth()
    val elapsedDaysInMonth = todayDate.dayOfMonth.coerceAtLeast(1)
    val dailyAverage = rangeTotals.total / rangeDays.coerceAtLeast(1)
    val monthForecast = (monthTotals.total.toDouble() * daysInMonth / elapsedDaysInMonth).toLong()
    val rangeDaysData = remember(rows, todayDate, rangeDays) {
        ((rangeDays - 1) downTo 0).map { offset ->
            val date = todayDate.minusDays(offset.toLong())
            val key = date.toString()
            date to rows.filter { it.dayKey == key }.sumOf { it.totalTokens }
        }
    }
    val activeRangeDays = rangeDaysData.count { it.second > 0 }
    val peakDay = rangeDaysData.filter { it.second > 0 }.maxByOrNull { it.second }
    val numberFormat = remember { NumberFormat.getIntegerInstance() }
    val dayFormatter = remember { DateTimeFormatter.ofPattern("M/d") }

    ScaffoldPage(
        title = stringResource(R.string.token_usage_title),
        onBack = onBack,
        overlay = {
            GlassDialog(
                show = showBudgetDialog,
                backdrop = backdrop,
                title = stringResource(R.string.token_usage_budget_dialog_title),
                onDismissRequest = { showBudgetDialog = false },
            ) {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassTextField(
                        state = dailyBudgetState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.token_usage_budget_daily_hint),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GlassTextField(
                        state = monthlyBudgetState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.token_usage_budget_monthly_hint),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (budgetError) {
                        Text(
                            text = stringResource(R.string.token_usage_budget_invalid),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                    DialogActions(
                        modifier = Modifier.padding(top = 8.dp),
                        confirmText = stringResource(R.string.action_save),
                        onCancel = { showBudgetDialog = false },
                        onConfirm = {
                            val daily = parseBudgetInput(dailyBudgetState.text.toString())
                            val monthly = parseBudgetInput(monthlyBudgetState.text.toString())
                            if (daily == null || monthly == null) {
                                budgetError = true
                            } else {
                                val next = TokenUsageBudget(daily, monthly)
                                budget = next
                                TokenUsageBudgetStore.save(context, next)
                                budgetError = false
                                showBudgetDialog = false
                            }
                        },
                    )
                }
            }
        },
    ) {
        if (rows.isEmpty()) {
            item(key = "token_usage_empty") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 8.dp, bottom = 12.dp),
                ) {
                    ListEmptyState(
                        title = stringResource(R.string.token_usage_empty),
                        summary = stringResource(R.string.token_usage_empty_summary),
                    )
                }
            }
            return@ScaffoldPage
        }

        item(key = "token_usage_summary") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(top = 8.dp, bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SummaryBlock(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_usage_today),
                            value = numberFormat.format(todayTotals.total),
                            detail = stringResource(R.string.token_usage_requests, todayTotals.requests),
                        )
                        SummaryBlock(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_usage_month),
                            value = numberFormat.format(monthTotals.total),
                            detail = stringResource(R.string.token_usage_requests, monthTotals.requests),
                        )
                        SummaryBlock(
                            modifier = Modifier.weight(1f),
                            label = stringResource(R.string.token_usage_total),
                            value = numberFormat.format(allTotals.total),
                            detail = stringResource(R.string.token_usage_requests, allTotals.requests),
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.token_usage_breakdown,
                            numberFormat.format(allTotals.input),
                            numberFormat.format(allTotals.output),
                            numberFormat.format(allTotals.cached),
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        allTotals.cacheHitRate?.let { rate ->
                            Text(
                                text = stringResource(R.string.token_usage_cache_hit, rate),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        if (allTotals.reasoning > 0) {
                            Text(
                                text = stringResource(R.string.token_usage_reasoning, numberFormat.format(allTotals.reasoning)),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        allTotals.speed?.let { speed ->
                            Text(
                                text = stringResource(R.string.token_usage_avg_speed, speed),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        allTotals.averageTtftMs?.let { ttft ->
                            Text(
                                text = stringResource(R.string.token_usage_avg_ttft, ttft),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }

        item(key = "token_usage_range") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.token_usage_range_overview_title, rangeDays),
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            R.string.token_usage_range_summary,
                            rangeDays,
                            rangeTotals.requests,
                            formatCompactTokens(dailyAverage),
                        ),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    if (peakDay != null) {
                        Text(
                            text = stringResource(
                                R.string.token_usage_range_active,
                                activeRangeDays,
                                formatCompactTokens(peakDay.second),
                                peakDay.first.format(dayFormatter),
                            ),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.token_usage_range_breakdown,
                            formatCompactTokens(rangeTotals.input),
                            formatCompactTokens(rangeTotals.output),
                            formatCompactTokens(rangeTotals.cached),
                            formatCompactTokens(rangeTotals.reasoning),
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    val rangeMetrics = buildList {
                        rangeTotals.cacheHitRate?.let {
                            add(stringResource(R.string.token_usage_cache_hit, it))
                        }
                        rangeTotals.speed?.let {
                            add(stringResource(R.string.token_usage_avg_speed, it))
                        }
                        rangeTotals.averageTtftMs?.let {
                            add(stringResource(R.string.token_usage_avg_ttft, it))
                        }
                    }
                    if (rangeMetrics.isNotEmpty()) {
                        Text(
                            text = rangeMetrics.joinToString(" · "),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item(key = "token_usage_budget") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.token_usage_budget),
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(R.string.token_usage_budget_settings),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    dailyBudgetState.setTextAndPlaceCursorAtEnd(
                                        budget.dailyTokens.takeIf { it > 0L }?.toString().orEmpty(),
                                    )
                                    monthlyBudgetState.setTextAndPlaceCursorAtEnd(
                                        budget.monthlyTokens.takeIf { it > 0L }?.toString().orEmpty(),
                                    )
                                    budgetError = false
                                    showBudgetDialog = true
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                    if (!budget.hasAny) {
                        Text(
                            text = stringResource(R.string.token_usage_budget_unset),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (budget.dailyTokens > 0L) {
                        BudgetProgressRow(
                            label = stringResource(R.string.token_usage_budget_daily),
                            used = todayTotals.total.toLong(),
                            limit = budget.dailyTokens,
                            numberFormat = numberFormat,
                        )
                    }
                    if (budget.monthlyTokens > 0L) {
                        BudgetProgressRow(
                            label = stringResource(R.string.token_usage_budget_monthly),
                            used = monthTotals.total.toLong(),
                            limit = budget.monthlyTokens,
                            numberFormat = numberFormat,
                        )
                        val forecastDelta = budget.monthlyTokens - monthForecast
                        Text(
                            text = if (forecastDelta >= 0L) {
                                stringResource(
                                    R.string.token_usage_budget_forecast_ok,
                                    numberFormat.format(monthForecast),
                                    numberFormat.format(forecastDelta),
                                )
                            } else {
                                stringResource(
                                    R.string.token_usage_budget_forecast_over,
                                    numberFormat.format(monthForecast),
                                    numberFormat.format(-forecastDelta),
                                )
                            },
                            style = MiuixTheme.textStyles.footnote2,
                            color = if (forecastDelta < 0L) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item(key = "token_usage_days") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassSegmentedTabRow(
                        tabs = listOf(
                            stringResource(R.string.token_usage_range_7),
                            stringResource(R.string.token_usage_range_30),
                        ),
                        selectedIndex = if (rangeDays == 7) 0 else 1,
                        onSelect = { rangeDays = if (it == 0) 7 else 30 },
                        backdrop = backdrop ?: rememberLayerBackdrop(),
                        surfaceAlpha = 0f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val days = rangeDaysData
                    val maxValue = days.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(132.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (rangeDays > 7) 2.dp else 6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        days.forEachIndexed { index, (date, value) ->
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = if (value > 0 && (rangeDays <= 7 || value == maxValue)) formatCompactTokens(value) else "",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                )
                                val barHeight = (value.toFloat() / maxValue * 76f).coerceAtLeast(if (value > 0) 4f else 2f)
                                Box(
                                    modifier = Modifier
                                        .width(if (rangeDays > 7) 6.dp else 18.dp)
                                        .height(barHeight.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(
                                            if (value > 0) MiuixTheme.colorScheme.primary
                                            else MiuixTheme.colorScheme.surfaceContainerHigh
                                        ),
                                )
                                val showLabel = rangeDays <= 7 || index % 5 == 4 || index == days.lastIndex
                                Text(
                                    text = if (showLabel) date.format(dayFormatter) else "",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "token_usage_models") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.token_usage_by_model),
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp),
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                val grouped = remember(rows) {
                    rows.groupBy { row ->
                        val provider = row.providerName.trim()
                        val model = row.modelName.ifBlank { row.modelId }.trim().ifBlank { "未知模型" }
                        if (provider.isBlank()) model else "$provider · $model"
                    }.entries.sortedByDescending { it.value.sumOf(TokenUsageEntity::totalTokens) }
                }
                val grandTotal = allTotals.total.coerceAtLeast(1)
                grouped.forEach { (label, entries) ->
                    val totals = entries.totals()
                    val share = totals.total * 100.0 / grandTotal
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = label,
                                style = MiuixTheme.textStyles.body1,
                                color = MiuixTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(
                                    R.string.token_usage_model_share,
                                    share,
                                    formatCompactTokens(totals.total),
                                ),
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh),
                        ) {
                            if (share > 0.0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth((share / 100.0).toFloat().coerceIn(0f, 1f))
                                        .height(4.dp)
                                        .background(MiuixTheme.colorScheme.primary),
                                )
                            }
                        }
                        Text(
                            text = stringResource(
                                R.string.token_usage_model_summary,
                                totals.requests,
                                numberFormat.format(totals.total),
                            ),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Text(
                            text = stringResource(
                                R.string.token_usage_model_split,
                                formatCompactTokens(totals.input),
                                formatCompactTokens(totals.output),
                                formatCompactTokens(totals.cached),
                                totals.cacheHitRate ?: 0.0,
                            ),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item(key = "token_usage_recent") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.token_usage_recent),
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp),
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                rows.take(50).forEach { row ->
                    val kindLabel = when (row.requestKind) {
                        AgentTokenUsage.REQUEST_KIND_COMPACTION -> stringResource(R.string.token_usage_request_compaction)
                        else -> stringResource(R.string.token_usage_request_chat)
                    }
                    val modelLabel = row.modelName.ifBlank { row.modelId }.ifBlank { "未知模型" }
                    val time = Instant.ofEpochMilli(row.timestampMs)
                        .atZone(ZoneId.systemDefault())
                        .format(DateTimeFormatter.ofPattern("M/d HH:mm"))
                    BasicComponent(
                        title = modelLabel,
                        summary = stringResource(
                            R.string.token_usage_recent_summary,
                            time,
                            kindLabel,
                            numberFormat.format(row.totalTokens),
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun BudgetProgressRow(
    label: String,
    used: Long,
    limit: Long,
    numberFormat: NumberFormat,
) {
    val ratio = if (limit > 0L) (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0) else 0.0
    val percent = if (limit > 0L) (used * 100.0 / limit).toInt() else 0
    val exceeded = used > limit
    val nearLimit = used * 100.0 / limit.coerceAtLeast(1L) >= 80.0
    val barColor = when {
        exceeded -> MiuixTheme.colorScheme.error
        nearLimit -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.primary
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    R.string.token_usage_budget_progress,
                    numberFormat.format(used),
                    numberFormat.format(limit),
                    percent,
                ),
                style = MiuixTheme.textStyles.body2,
                color = if (exceeded) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MiuixTheme.colorScheme.surfaceContainerHigh),
        ) {
            if (ratio > 0.0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(ratio.toFloat())
                        .height(6.dp)
                        .background(barColor),
                )
            }
        }
        Text(
            text = if (exceeded) {
                stringResource(R.string.token_usage_budget_exceeded, numberFormat.format(used - limit))
            } else {
                stringResource(R.string.token_usage_budget_remaining, numberFormat.format(limit - used))
            },
            style = MiuixTheme.textStyles.footnote2,
            color = if (exceeded) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun SummaryBlock(
    label: String,
    value: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.title4,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = detail,
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

private fun formatCompactTokens(value: Int): String = when {
    value >= 1_000_000 -> "%.1fM".format(value / 1_000_000.0)
    value >= 1_000 -> "%.1fk".format(value / 1_000.0)
    else -> value.toString()
}
