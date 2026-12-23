package io.github.mangi.eta.ui.screens.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class InstalledPrintService(
    val label: String,
    val packageName: String,
    val enabled: Boolean,
)

/**
 * 打印服务：读取系统里已安装的 PrintService（Mopria、厂商插件、IPP），
 * 并提供系统打印设置入口。Eta 自己不实现打印协议，出纸统一走 Android 打印对话框。
 */
@Composable
internal fun PrintServiceScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var services by remember { mutableStateOf(emptyList<InstalledPrintService>()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        services = withContext(Dispatchers.IO) {
            runCatching { loadPrintServices(context) }.getOrDefault(emptyList())
        }
        loading = false
    }

    ScaffoldPage(title = stringResource(R.string.print_service_title), onBack = onBack) {
        item(key = "intro") {
            Text(
                text = stringResource(R.string.print_service_summary),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
        }
        when {
            loading -> item(key = "loading") {
                Text(
                    text = stringResource(R.string.print_service_loading),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
                )
            }

            services.isEmpty() -> item(key = "empty") {
                Text(
                    text = stringResource(R.string.print_service_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
                )
            }

            else -> item(key = "services") {
                EtaPreferenceGroup {
                    services.forEachIndexed { index, service ->
                        if (index > 0) EtaPreferenceDivider()
                        val state = stringResource(
                            if (service.enabled) {
                                R.string.print_service_enabled
                            } else {
                                R.string.print_service_disabled
                            },
                        )
                        EtaPreference(
                            title = service.label,
                            summary = "${service.packageName} · $state",
                        )
                    }
                }
            }
        }
        item(key = "settings") {
            EtaTextButton(
                text = stringResource(R.string.print_service_open_settings),
                onClick = { openSystemPrintSettings(context) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
        item(key = "note") {
            Text(
                text = stringResource(R.string.print_service_note),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp),
            )
        }
    }
}

@Suppress("DEPRECATION")
private fun loadPrintServices(context: Context): List<InstalledPrintService> {
    val manager = context.packageManager
    val intent = Intent("android.printservice.PrintService")
    return manager.queryIntentServices(intent, PackageManager.MATCH_ALL)
        .mapNotNull { info ->
            val service = info.serviceInfo ?: return@mapNotNull null
            val component = ComponentName(service.packageName, service.name)
            val setting = manager.getComponentEnabledSetting(component)
            val enabled = service.enabled &&
                setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
            InstalledPrintService(
                label = service.loadLabel(manager).toString().ifBlank { service.packageName },
                packageName = service.packageName,
                enabled = enabled,
            )
        }
        .distinctBy { "${it.packageName}/${it.label}" }
}

private fun openSystemPrintSettings(context: Context) {
    val opened = runCatching {
        context.startActivity(
            Intent(Settings.ACTION_PRINT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
