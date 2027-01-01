package io.github.mangi.eta.ui.screens.settings

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import io.github.mangi.eta.R
import io.github.mangi.eta.config.DeviceSecurityMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.EtaRadioButtonPreference
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SwitchPref
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设备安全保护：独立于访问审批的三档规则。
 *
 * 规则判定在工具调用进入审批门之前执行，所以这里改的是真正会拦住 root/ADB 危险命令的档位，
 * 不是聊天输入框上的审批盾牌。
 */
@Composable
internal fun DeviceSecuritySettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Prefs.localAgentPreferences() }
    val writeFailed = stringResource(R.string.settings_write_failed)
    var mode by remember(prefs) { mutableStateOf(Prefs.deviceSecurityMode(prefs)) }
    var securityEnabled by remember(prefs) { mutableStateOf(Prefs.deviceSecurityEnabled(prefs)) }
    DisposableEffect(prefs) {
        val target = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            when (key) {
                Prefs.Keys.AGENT_DEVICE_SECURITY_MODE -> mode = Prefs.deviceSecurityMode(changed)
                Prefs.Keys.AGENT_DEVICE_SECURITY_ENABLED -> securityEnabled = Prefs.deviceSecurityEnabled(changed)
            }
        }
        target.registerOnSharedPreferenceChangeListener(listener)
        onDispose { target.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val selectMode: (DeviceSecurityMode) -> Unit = { picked ->
        if (prefs == null) {
            Toast.makeText(context.applicationContext, writeFailed, Toast.LENGTH_SHORT).show()
        } else if (prefs.edit().putString(Prefs.Keys.AGENT_DEVICE_SECURITY_MODE, picked.persistedValue).commit()) {
            mode = picked
        } else {
            Toast.makeText(context.applicationContext, writeFailed, Toast.LENGTH_SHORT).show()
        }
    }
    ScaffoldPage(
        title = stringResource(R.string.device_security_screen_title),
        onBack = onBack,
    ) {
        item(key = "device_security_master_switch") {
            SmallTitle(stringResource(R.string.device_security_group_switch))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPref(
                    context = context,
                    prefs = prefs,
                    title = stringResource(R.string.device_security_enabled_title),
                    summary = stringResource(R.string.device_security_enabled_summary),
                    key = Prefs.Keys.AGENT_DEVICE_SECURITY_ENABLED,
                    icon = Icons.Rounded.Security,
                    iconTint = MiuixTheme.colorScheme.primary,
                )
            }
        }
        if (!securityEnabled) {
            item(key = "device_security_disabled") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.device_security_disabled_title),
                        summary = stringResource(R.string.device_security_disabled_summary),
                    )
                }
            }
        }
        if (securityEnabled) item(key = "device_security_mode") {
            SmallTitle(stringResource(R.string.device_security_group_mode))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column {
                    EtaRadioButtonPreference(
                        title = stringResource(R.string.device_security_mode_conservative),
                        summary = stringResource(R.string.device_security_mode_conservative_desc),
                        selected = mode == DeviceSecurityMode.CONSERVATIVE,
                        onClick = { selectMode(DeviceSecurityMode.CONSERVATIVE) },
                    )
                    EtaRadioButtonPreference(
                        title = stringResource(R.string.device_security_mode_balanced),
                        summary = stringResource(R.string.device_security_mode_balanced_desc),
                        selected = mode == DeviceSecurityMode.BALANCED,
                        onClick = { selectMode(DeviceSecurityMode.BALANCED) },
                    )
                    EtaRadioButtonPreference(
                        title = stringResource(R.string.device_security_mode_aggressive),
                        summary = stringResource(R.string.device_security_mode_aggressive_desc),
                        selected = mode == DeviceSecurityMode.AGGRESSIVE,
                        onClick = { selectMode(DeviceSecurityMode.AGGRESSIVE) },
                    )
                }
            }
        }
        item(key = "device_security_rules") {
            SmallTitle(stringResource(R.string.device_security_group_rules))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column {
                    SecureRuleRow(
                        R.string.device_security_rule_network_title,
                        R.string.device_security_rule_network_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_system_title,
                        R.string.device_security_rule_system_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_delete_title,
                        R.string.device_security_rule_delete_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_core_app_title,
                        R.string.device_security_rule_core_app_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_shell_title,
                        R.string.device_security_rule_shell_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_file_title,
                        R.string.device_security_rule_file_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_settings_title,
                        R.string.device_security_rule_settings_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_privilege_title,
                        R.string.device_security_rule_privilege_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_lock_title,
                        R.string.device_security_rule_lock_desc,
                    )
                    SecureRuleRow(
                        R.string.device_security_rule_storage_title,
                        R.string.device_security_rule_storage_desc,
                    )
                }
            }
        }
        item(key = "device_security_note") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 16.dp),
            ) {
                BasicComponent(
                    title = stringResource(R.string.device_security_note_title),
                    summary = stringResource(R.string.device_security_note_summary),
                )
            }
        }
    }
}

@Composable
private fun SecureRuleRow(titleRes: Int, summaryRes: Int) {
    BasicComponent(
        title = stringResource(titleRes),
        summary = stringResource(summaryRes),
    )
}
