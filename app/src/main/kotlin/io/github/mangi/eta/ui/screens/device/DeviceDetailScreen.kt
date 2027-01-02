package io.github.mangi.eta.ui.screens.device

import top.yukonga.miuix.kmp.icon.symbol.Computer
import androidx.compose.foundation.layout.fillMaxWidth
import top.yukonga.miuix.kmp.icon.MiuixIcons
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.enableDeviceSsh
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private sealed interface DetailStatus {
    data object Checking : DetailStatus
    data object Offline : DetailStatus
    data class Online(val elevated: Boolean, val remoteEnabled: Boolean) : DetailStatus
}

private const val SWITCH_POLL_TIMEOUT_MS = 25_000L

@Composable
internal fun DeviceDetailScreen(
    deviceId: String,
    onOpenRemote: (String) -> Unit,
    onBack: () -> Unit,
) {
    val devices by DeviceSpaceRepository.devicesFlow().collectAsState(initial = emptyList())
    val device = devices.firstOrNull { it.id == deviceId }
    val token = remember(deviceId) { DeviceSpaceRepository.token(deviceId) }
    val clientState = rememberDeviceClient(device, token)
    val client = (clientState as? DeviceClientState.Ready)?.client
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<DetailStatus>(DetailStatus.Checking) }
    var switching by remember { mutableStateOf(false) }
    var sshBusy by remember { mutableStateOf(false) }
    var awaitingApproval by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    suspend fun refresh() {
        val active = client ?: return
        status = try {
            val health = active.health()
            DetailStatus.Online(elevated = health.elevated == true, remoteEnabled = health.remoteEnabled != false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DetailStatus.Offline
        }
    }

    LaunchedEffect(client) {
        if (client == null && clientState is DeviceClientState.Failed) {
            status = DetailStatus.Offline
        } else {
            refresh()
        }
    }

    fun setSshEnabled(enabled: Boolean) {
        val target = device ?: return
        if (sshBusy) return
        if (enabled && client == null) return
        sshBusy = true
        errorText = null
        scope.launch {
            try {
                if (enabled) {
                    // 开启需要一条现成的直连/会话去交公钥和试连；关闭只改本地设置。
                    val active = client ?: return@launch
                    val keyPem = ensureSshPrivateKey(target.id)
                    val enablement = enableDeviceSsh(target, active, keyPem)
                    DeviceSpaceRepository.updateSsh(
                        deviceId = target.id,
                        enabled = true,
                        port = enablement.port,
                        user = enablement.user,
                        fingerprint = enablement.fingerprint,
                        privateKeyPem = enablement.privateKeyPem,
                    )
                } else {
                    DeviceSpaceRepository.updateSsh(
                        deviceId = target.id,
                        enabled = false,
                        port = target.sshPort,
                        user = target.sshUser,
                        fingerprint = null,
                        privateKeyPem = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                errorText = failure.message ?: failure.javaClass.simpleName
            } finally {
                sshBusy = false
            }
        }
    }

    fun setAdminMode(enabled: Boolean) {
        val active = client ?: return
        if (switching) return
        switching = true
        errorText = null
        scope.launch {
            try {
                val result = active.setAdminMode(enabled)
                if (result.setup == "awaiting_approval") {
                    awaitingApproval = true
                }
                // 静默切换会重启桥，轮询到目标模式出现或超时为止。
                val deadline = System.currentTimeMillis() + SWITCH_POLL_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    delay(800)
                    val health = runCatching { active.health() }.getOrNull() ?: continue
                    if ((health.elevated == true) == enabled) {
                        awaitingApproval = false
                        break
                    }
                }
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                errorText = failure.message ?: failure.javaClass.simpleName
                refresh()
            } finally {
                switching = false
            }
        }
    }

    ScaffoldPage(
        title = device?.name ?: stringResource(R.string.route_device_space),
        onBack = onBack,
    ) {
        if (device == null) {
            item(key = "missing") {
                ListEmptyState(
                    title = stringResource(R.string.device_space_empty_title),
                    summary = stringResource(R.string.device_space_empty_summary),
                    icon = MiuixIcons.Symbol.Computer,
                )
            }
            return@ScaffoldPage
        }

        val online = status as? DetailStatus.Online
        item(key = "status") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.device_status_host),
                    endActions = {
                        Text(
                            text = "${device.host}:${device.port}",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.device_status_summary),
                    endActions = {
                        Text(
                            text = when (status) {
                                DetailStatus.Checking -> stringResource(R.string.device_space_checking)
                                DetailStatus.Offline -> stringResource(R.string.device_space_offline)
                                is DetailStatus.Online -> stringResource(
                                    if (online?.elevated == true) {
                                        R.string.device_run_mode_elevated
                                    } else {
                                        R.string.device_run_mode_user
                                    },
                                )
                            },
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
            }
        }

        item(key = "admin") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.device_admin_mode),
                    summary = when {
                        switching -> stringResource(R.string.device_admin_switching)
                        awaitingApproval -> stringResource(R.string.device_admin_setup_hint)
                        else -> stringResource(R.string.device_admin_mode_summary)
                    },
                    checked = online?.elevated == true,
                    enabled = online != null && !switching,
                    startAction = { EtaPreferenceIcon(Icons.Rounded.AdminPanelSettings) },
                    onCheckedChange = ::setAdminMode,
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.device_remote_screen),
                    summary = stringResource(R.string.device_remote_screen_summary),
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Computer) },
                    enabled = online?.remoteEnabled == true,
                    onClick = { onOpenRemote(device.id) },
                )
            }
        }

        item(key = "ssh") {
            EtaPreferenceGroup {
                EtaSwitchPreference(
                    title = stringResource(R.string.device_ssh_title),
                    summary = when {
                        sshBusy -> stringResource(R.string.device_ssh_working)
                        device.sshEnabled -> stringResource(
                            R.string.device_ssh_on,
                            device.sshUser,
                            device.host,
                            device.sshPort,
                        )
                        else -> stringResource(R.string.device_ssh_summary)
                    },
                    checked = device.sshEnabled,
                    // SSH 自身出问题时也要能关掉，否则只能删设备重加。
                    enabled = !sshBusy && (online != null || device.sshEnabled),
                    startAction = { EtaPreferenceIcon(Icons.Rounded.VpnKey) },
                    onCheckedChange = ::setSshEnabled,
                )
            }
        }

        val sshFailure = (clientState as? DeviceClientState.Failed)?.detail
        if (device.sshEnabled && sshFailure != null) {
            item(key = "ssh_error") {
                Text(
                    text = stringResource(R.string.device_action_failed, sshFailure),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(horizontal = 28.dp)
                        .padding(top = 12.dp),
                )
            }
        }

        errorText?.let { message ->
            item(key = "error") {
                Text(
                    text = stringResource(R.string.device_action_failed, message),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(horizontal = 28.dp)
                        .padding(top = 12.dp),
                )
            }
        }

        item(key = "actions") {
            EtaTextButton(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .padding(top = 24.dp)
                    .fillMaxWidth(),
                text = stringResource(R.string.device_space_delete),
                onClick = { confirmDelete = true },
            )
        }
    }

    if (confirmDelete && device != null) {
        val message = stringResource(R.string.device_space_delete_confirm, device.name)
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.device_space_delete),
            summary = message,
            onDismissRequest = { confirmDelete = false },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.device_space_delete),
                destructive = true,
                onCancel = { confirmDelete = false },
                onConfirm = {
                    confirmDelete = false
                    scope.launch {
                        DeviceSpaceRepository.removeDevice(device.id)
                        onBack()
                    }
                },
            )
        }
    }
}
