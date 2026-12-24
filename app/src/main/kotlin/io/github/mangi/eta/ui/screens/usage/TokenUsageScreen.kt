package io.github.mangi.eta.ui.screens.usage

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.TokenUsageEntity
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.text.NumberFormat
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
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

@Composable
internal fun TokenUsageScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val rows by remember(context) {
        EtaDatabase.get(context.applicationContext).tokenUsageDao().observeAll()
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val todayKey = remember { LocalDate.now().toString() }
    val today = rows.filter { it.dayKey == todayKey }
    val todayTotals = today.totals()
    val allTotals = rows.totals()
    val numberFormat = remember { NumberFormat.getIntegerInstance() }

    ScaffoldPage(
        title = stringResource(R.string.token_usage_title),
        onBack = onBack,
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
                    Text(
                        text = stringResource(R.string.token_usage_last_7_days),
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    val todayDate = LocalDate.now()
                    val days = remember(rows, todayDate) {
                        (6 downTo 0).map { offset ->
                            val date = todayDate.minusDays(offset.toLong())
                            val key = date.toString()
                            date to rows.filter { it.dayKey == key }.sumOf { it.totalTokens }
                        }
                    }
                    val maxValue = days.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
                    val dayFormatter = remember { DateTimeFormatter.ofPattern("M/d") }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(132.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        days.forEach { (date, value) ->
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = if (value > 0) formatCompactTokens(value) else "",
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                )
                                val barHeight = (value.toFloat() / maxValue * 76f).coerceAtLeast(if (value > 0) 4f else 2f)
                                Box(
                                    modifier = Modifier
                                        .width(18.dp)
                                        .height(barHeight.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(
                                            if (value > 0) MiuixTheme.colorScheme.primary
                                            else MiuixTheme.colorScheme.surfaceContainerHigh
                                        ),
                                )
                                Text(
                                    text = date.format(dayFormatter),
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
                grouped.forEach { (label, entries) ->
                    val totals = entries.totals()
                    BasicComponent(
                        title = label,
                        summary = stringResource(
                            R.string.token_usage_model_summary,
                            totals.requests,
                            numberFormat.format(totals.total),
                        ),
                    )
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
                rows.take(30).forEach { row ->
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
            style = MiuixTheme.textStyles.title2,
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