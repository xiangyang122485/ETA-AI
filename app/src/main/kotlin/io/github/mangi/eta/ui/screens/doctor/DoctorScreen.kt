package io.github.mangi.eta.ui.screens.doctor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashJournal
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val DoctorWarnColor = Color(0xFFE09B18)

@Composable
internal fun DoctorScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val pluginHost = remember { EtaKernel.pluginHost() }
    var snapshot by remember { mutableStateOf(collectDoctorSnapshot(context)) }
    var logRaw by remember { mutableStateOf(DiagnosticFileLog.tail(20_000)) }
    var filter by remember { mutableStateOf(DoctorLogFilter.ALL) }
    var query by remember { mutableStateOf("") }
    val shareLogTitle = stringResource(R.string.doctor_share_log)
    val logUnavailable = stringResource(R.string.doctor_log_unavailable)
    val safeModeOnToast = stringResource(R.string.doctor_safe_mode_on_toast)
    val safeModeOffToast = stringResource(R.string.doctor_safe_mode_off_toast)
    val reportCopied = stringResource(R.string.doctor_report_copied)
    val crashCopied = stringResource(R.string.doctor_crash_copied)
    val logCopied = stringResource(R.string.doctor_log_copied)

    fun refresh() {
        snapshot = collectDoctorSnapshot(context)
        logRaw = DiagnosticFileLog.tail(20_000)
    }

    val filteredLog = remember(logRaw, filter, query) {
        filterDoctorLog(logRaw, filter, query, maxLines = 40)
    }

    ScaffoldPage(
        title = stringResource(R.string.doctor_title),
        onBack = onBack,
        actions = {
            EtaTextButton(
                text = stringResource(R.string.doctor_refresh),
                onClick = { refresh() },
            )
        },
    ) {
        item(key = "doctor_overview_title") {
            SmallTitle(stringResource(R.string.doctor_section_overview))
        }
        item(key = "doctor_overview") {
            val summary = when {
                snapshot.errorCount > 0 -> stringResource(R.string.doctor_health_error, snapshot.errorCount)
                snapshot.warnCount > 0 -> stringResource(R.string.doctor_health_warn, snapshot.warnCount)
                else -> stringResource(R.string.doctor_health_ok)
            }
            val summaryColor = when {
                snapshot.errorCount > 0 -> MiuixTheme.colorScheme.error
                snapshot.warnCount > 0 -> DoctorWarnColor
                else -> MiuixTheme.colorScheme.primary
            }
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = summary,
                        style = MiuixTheme.textStyles.title4,
                        color = summaryColor,
                    )
                    Text(
                        text = stringResource(
                            R.string.doctor_health_summary,
                            snapshot.checks.size,
                            summary,
                            snapshot.generatedAt,
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "Eta ${snapshot.versionName} (${snapshot.versionCode}) · Android ${snapshot.androidVersion} (SDK ${snapshot.sdkInt}) · ${snapshot.abi}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = snapshot.deviceModel,
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }

        item(key = "doctor_checks") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                snapshot.checks.forEachIndexed { index, check ->
                    if (index > 0) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 40.dp)
                                .height(1.dp)
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh),
                        )
                    }
                    DoctorCheckRow(check)
                }
            }
        }

        item(key = "doctor_status_title") {
            SmallTitle(stringResource(R.string.doctor_section_status))
        }
        item(key = "doctor_status") {
            val report = remember(snapshot) { buildDoctorReport(context, snapshot) }
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.doctor_safe_mode),
                    summary = if (snapshot.safeMode) {
                        stringResource(R.string.doctor_safe_mode_on_summary)
                    } else {
                        stringResource(R.string.doctor_safe_mode_off_summary)
                    },
                    endActions = {
                        Text(
                            text = if (snapshot.safeMode) {
                                stringResource(R.string.doctor_status_on)
                            } else {
                                stringResource(R.string.doctor_status_off)
                            },
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = if (snapshot.safeMode) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                    enabled = pluginHost != null,
                    onClick = {
                        val next = !snapshot.safeMode
                        if (EtaKernel.setSafeMode(next)) {
                            refresh()
                            Toast.makeText(
                                context,
                                if (next) safeModeOnToast else safeModeOffToast,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_copy_report),
                    summary = stringResource(R.string.doctor_copy_report_summary),
                    onClick = {
                        copyToClipboard(context, "Eta diagnostic report", report)
                        Toast.makeText(context, reportCopied, Toast.LENGTH_SHORT).show()
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_share_report),
                    summary = stringResource(R.string.doctor_share_report_summary),
                    onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.doctor_report_header))
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        runCatching {
                            context.startActivity(
                                Intent.createChooser(intent, context.getString(R.string.doctor_share_report)),
                            )
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_share_log),
                    summary = stringResource(R.string.doctor_share_log_summary),
                    onClick = {
                        val intent = DiagnosticFileLog.exportIntent(context)
                        if (intent == null) {
                            Toast.makeText(context, logUnavailable, Toast.LENGTH_SHORT).show()
                        } else {
                            runCatching {
                                context.startActivity(Intent.createChooser(intent, shareLogTitle))
                            }
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_clear_log),
                    summary = stringResource(R.string.doctor_clear_log_summary),
                    onClick = {
                        DiagnosticFileLog.clear()
                        refresh()
                    },
                )
            }
        }

        item(key = "doctor_crash_title") {
            SmallTitle(stringResource(R.string.doctor_section_crash))
        }
        item(key = "doctor_crash") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                val fatalCrash = snapshot.fatalCrash
                if (fatalCrash == null) {
                    Text(
                        text = stringResource(R.string.doctor_no_fatal_crash),
                        modifier = Modifier.padding(16.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                } else {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(
                                R.string.doctor_fatal_crash_header,
                                fatalCrash.timestamp,
                                fatalCrash.thread,
                            ),
                            style = MiuixTheme.textStyles.title4,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = fatalCrash.detail.take(3000),
                            modifier = Modifier.padding(top = 8.dp),
                            style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                ArrowPreference(
                    title = stringResource(R.string.doctor_copy_crash),
                    summary = stringResource(R.string.doctor_copy_crash_summary),
                    enabled = fatalCrash != null,
                    onClick = {
                        fatalCrash?.let { crash ->
                            copyToClipboard(context, "Eta crash", crash.detail)
                            Toast.makeText(context, crashCopied, Toast.LENGTH_SHORT).show()
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.doctor_clear_crash),
                    summary = stringResource(R.string.doctor_clear_crash_summary),
                    enabled = fatalCrash != null,
                    onClick = {
                        CrashJournal.clear()
                        refresh()
                    },
                )
                snapshot.lastPluginCrash?.takeIf { it.isNotBlank() }?.let { crash ->
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.doctor_last_plugin_crash),
                            style = MiuixTheme.textStyles.title4,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = crash.take(2000),
                            modifier = Modifier.padding(top = 8.dp),
                            style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item(key = "doctor_log_title") {
            SmallTitle(stringResource(R.string.doctor_section_log))
        }
        item(key = "doctor_log") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SettingsTextField(
                    label = stringResource(R.string.doctor_log_search_hint),
                    value = query,
                    singleLine = true,
                    onChange = { query = it },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DoctorLogFilter.entries.forEach { item ->
                        val selected = filter == item
                        val label = stringResource(
                            when (item) {
                                DoctorLogFilter.ALL -> R.string.doctor_log_filter_all
                                DoctorLogFilter.WARN -> R.string.doctor_log_filter_warn
                                DoctorLogFilter.ERROR -> R.string.doctor_log_filter_error
                            },
                        )
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { filter = item },
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = label,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                style = MiuixTheme.textStyles.footnote1,
                                color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            R.string.doctor_log_stats,
                            countDoctorLogLines(logRaw),
                            countDoctorLogLines(filteredLog),
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f),
                    )
                    EtaTextButton(
                        text = stringResource(R.string.doctor_log_copy),
                        enabled = filteredLog.isNotBlank(),
                        onClick = {
                            copyToClipboard(context, "Eta diagnostic log", filteredLog)
                            Toast.makeText(context, logCopied, Toast.LENGTH_SHORT).show()
                        },
                    )
                }
                Text(
                    text = filteredLog.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.doctor_log_empty),
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun DoctorCheckRow(check: DoctorHealthCheck) {
    val levelColor = when (check.level) {
        DoctorCheckLevel.OK -> MiuixTheme.colorScheme.primary
        DoctorCheckLevel.WARN -> DoctorWarnColor
        DoctorCheckLevel.ERROR -> MiuixTheme.colorScheme.error
    }
    val levelLabel = stringResource(
        when (check.level) {
            DoctorCheckLevel.OK -> R.string.doctor_level_ok
            DoctorCheckLevel.WARN -> R.string.doctor_level_warn
            DoctorCheckLevel.ERROR -> R.string.doctor_level_error
        },
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .background(levelColor),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = check.title,
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = levelLabel,
                    style = MiuixTheme.textStyles.footnote2,
                    color = levelColor,
                )
            }
            Text(
                text = check.value,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (check.detail.isNotBlank()) {
                Text(
                    text = check.detail,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                )
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}