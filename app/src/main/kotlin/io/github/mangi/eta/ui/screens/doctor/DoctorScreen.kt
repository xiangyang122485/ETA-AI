package io.github.mangi.eta.ui.screens.doctor

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashJournal
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.components.ScaffoldPage
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun DoctorScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val pluginHost = remember { EtaKernel.pluginHost() }
    var safeMode by remember { mutableStateOf(pluginHost?.safeMode() ?: false) }
    var fatalCrash by remember { mutableStateOf(CrashJournal.lastFatal()) }
    var pluginCrash by remember { mutableStateOf(pluginHost?.lastCrash()) }
    var logTail by remember { mutableStateOf(DiagnosticFileLog.tail(4000)) }
    val shareLogTitle = stringResource(R.string.doctor_share_log)
    val logUnavailable = stringResource(R.string.doctor_log_unavailable)
    val safeModeOnToast = stringResource(R.string.doctor_safe_mode_on_toast)
    val safeModeOffToast = stringResource(R.string.doctor_safe_mode_off_toast)

    ScaffoldPage(
        title = stringResource(R.string.doctor_title),
        onBack = onBack,
    ) {
        item(key = "doctor_status_title") {
            SmallTitle(stringResource(R.string.doctor_section_status))
        }
        item(key = "doctor_status") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.doctor_safe_mode),
                    summary = if (safeMode) {
                        stringResource(R.string.doctor_safe_mode_on_summary)
                    } else {
                        stringResource(R.string.doctor_safe_mode_off_summary)
                    },
                    endActions = {
                        Text(
                            text = if (safeMode) {
                                stringResource(R.string.doctor_status_on)
                            } else {
                                stringResource(R.string.doctor_status_off)
                            },
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = if (safeMode) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                    enabled = pluginHost != null,
                    onClick = {
                        val next = !safeMode
                        if (EtaKernel.setSafeMode(next)) {
                            safeMode = next
                            pluginCrash = pluginHost?.lastCrash()
                            Toast.makeText(
                                context,
                                if (next) safeModeOnToast else safeModeOffToast,
                                Toast.LENGTH_SHORT,
                            ).show()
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
                        logTail = DiagnosticFileLog.tail(4000)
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
                                fatalCrash?.timestamp.orEmpty(),
                                fatalCrash?.thread.orEmpty(),
                            ),
                            style = MiuixTheme.textStyles.title4,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = fatalCrash?.detail.orEmpty().take(3000),
                            modifier = Modifier.padding(top = 8.dp),
                            style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                ArrowPreference(
                    title = stringResource(R.string.doctor_clear_crash),
                    summary = stringResource(R.string.doctor_clear_crash_summary),
                    enabled = fatalCrash != null,
                    onClick = {
                        CrashJournal.clear()
                        fatalCrash = null
                    },
                )
                pluginCrash?.takeIf { it.isNotBlank() }?.let { crash ->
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
                Text(
                    text = logTail.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.doctor_log_empty),
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.footnote2.copy(fontFamily = FontFamily.Monospace),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}