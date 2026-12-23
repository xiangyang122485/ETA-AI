package io.github.mangi.eta.ui.screens.enhance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.state.description
import io.github.mangi.eta.ui.state.rememberDeviceCapabilities
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AgentSystemEnhanceAction
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
fun SystemEnhanceScreen(
    onAction: (AgentSystemEnhanceAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val capabilities = rememberDeviceCapabilities()
    var showPairingDialog by remember { mutableStateOf(false) }
    var pairingCode by remember { mutableStateOf("") }
    // 进页面时先落在 root 分类（有 su 就说明这台机器能 root），没有 su 才直接看 adb。
    var identity by rememberSaveable {
        mutableStateOf(
            if (capabilities.root.suPresent) EnhanceIdentity.ROOT else EnhanceIdentity.ADB,
        )
    }
    // root 永远保留一个检测入口：没有 su 也能点“重新检测”，检测到并授权后按 root 走。
    val rootGranted = capabilities.root.isGranted
    val canRequestRoot = capabilities.root.suPresent && !rootGranted
    val rootButtonText = stringResource(
        if (canRequestRoot) R.string.capability_root_request else R.string.capability_root_refresh,
    )
    val onRootAction: () -> Unit = {
        onAction(
            if (canRequestRoot) AgentSystemEnhanceAction.RequestRoot
            else AgentSystemEnhanceAction.RefreshRoot,
        )
    }

    ScaffoldPage(
        title = stringResource(R.string.settings_system_enhance_title),
        onBack = { onAction(AgentSystemEnhanceAction.NavigateBack) },
        modifier = modifier,
        overlay = {
            GlassDialog(
                show = showPairingDialog,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.capability_adb_pair_title),
                summary = stringResource(R.string.capability_adb_pair_summary),
                onDismissRequest = { showPairingDialog = false },
            ) {
                Column {
                    SettingsTextField(
                        label = stringResource(R.string.capability_adb_pair_code),
                        value = pairingCode,
                        inputTransformation = null,
                        onChange = { input -> pairingCode = input.filter { it.isDigit() }.take(6) },
                    )
                    DialogActions(
                        confirmText = stringResource(R.string.capability_adb_pair_confirm),
                        confirmEnabled = pairingCode.length == 6,
                        onCancel = { showPairingDialog = false },
                        onConfirm = {
                            onAction(AgentSystemEnhanceAction.PairAdb(pairingCode))
                            showPairingDialog = false
                        },
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
            }
        },
    ) {
        item(key = "identity-tabs") {
            GlassSegmentedTabRow(
                tabs = listOf("Root", "ADB"),
                selectedIndex = identity.ordinal,
                onSelect = { identity = EnhanceIdentity.entries[it] },
                backdrop = rememberLayerBackdrop(),
                surfaceAlpha = 0f,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        when (identity) {
            EnhanceIdentity.ROOT -> {
                item(key = "access") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(top = 8.dp, bottom = 12.dp),
                    ) {
                        BasicComponent(
                            title = "Root",
                            summary = capabilities.root.description(context),
                            endActions = {
                                TextButton(
                                    text = rootButtonText,
                                    enabled = !capabilities.root.isChecking,
                                    minWidth = 0.dp,
                                    minHeight = 32.dp,
                                    insideMargin = PaddingValues(
                                        horizontal = 12.dp,
                                        vertical = 6.dp,
                                    ),
                                    onClick = onRootAction,
                                )
                            },
                        )
                        if (rootGranted) {
                            BasicComponent(
                                title = stringResource(R.string.capability_xposed_service),
                                summary = stringResource(
                                    if (capabilities.xposedConnected) {
                                        R.string.capability_xposed_connected
                                    } else {
                                        R.string.capability_xposed_disconnected
                                    },
                                ),
                            )
                        }
                    }
                }
                if (rootGranted) {
                    item(key = "framework-help") {
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            BasicComponent(
                                title = stringResource(R.string.capability_xposed_help),
                                summary = stringResource(
                                    R.string.capability_xposed_help_summary,
                                ),
                            )
                        }
                    }
                    item(key = "root-features") {
                        SmallTitle(stringResource(R.string.capability_root_features))
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            BasicComponent(
                                title = stringResource(R.string.capability_root_device),
                                summary = stringResource(
                                    R.string.capability_root_device_summary,
                                ),
                            )
                            BasicComponent(
                                title = stringResource(R.string.capability_root_data),
                                summary = stringResource(
                                    R.string.capability_root_data_summary,
                                ),
                            )
                            BasicComponent(
                                title = stringResource(R.string.capability_root_linux),
                                summary = stringResource(
                                    R.string.capability_root_linux_summary,
                                ),
                            )
                        }
                    }
                }
            }

            EnhanceIdentity.ADB -> {
                item(key = "access") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(top = 8.dp, bottom = 12.dp),
                    ) {
                        SwitchPreference(
                            title = stringResource(R.string.capability_adb),
                            summary = capabilities.adb.description(context),
                            checked = capabilities.adb.enabled,
                            onCheckedChange = {
                                onAction(AgentSystemEnhanceAction.ToggleAdb(it))
                            },
                        )
                        if (capabilities.adb.enabled) {
                            // 端口每次重连都会换，"重新连接"永远是重新发现一次，而不是复用旧端口。
                            Row(
                                modifier = Modifier.padding(
                                    horizontal = 16.dp,
                                    vertical = 4.dp,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                TextButton(
                                    text = stringResource(R.string.capability_adb_pair),
                                    minWidth = 0.dp,
                                    minHeight = 32.dp,
                                    insideMargin = PaddingValues(
                                        horizontal = 12.dp,
                                        vertical = 6.dp,
                                    ),
                                    onClick = { showPairingDialog = true },
                                )
                                TextButton(
                                    text = stringResource(R.string.capability_adb_retry),
                                    enabled = !capabilities.adb.isBusy,
                                    minWidth = 0.dp,
                                    minHeight = 32.dp,
                                    insideMargin = PaddingValues(
                                        horizontal = 12.dp,
                                        vertical = 6.dp,
                                    ),
                                    onClick = {
                                        onAction(AgentSystemEnhanceAction.ReconnectAdb)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        // 框架、模块作用域与系统助手接管都依赖 LSPosed，ADB 身份无法提供，只放在 Root 页。
        if (identity == EnhanceIdentity.ROOT) {
            item(key = "hook-features") {
                SmallTitle(stringResource(R.string.capability_system_features))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.capability_hook_google),
                        summary = stringResource(R.string.capability_hook_google_summary),
                    )
                    BasicComponent(
                        title = stringResource(R.string.capability_hook_accessibility),
                        summary = stringResource(R.string.capability_hook_accessibility_summary),
                    )
                }
            }
        }
    }
}

/** 系统增强下的两条特权身份：Root 与无线调试 ADB。 */
private enum class EnhanceIdentity { ROOT, ADB }
