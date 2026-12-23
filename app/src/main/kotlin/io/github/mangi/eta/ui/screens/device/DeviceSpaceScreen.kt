package io.github.mangi.eta.ui.screens.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Wifi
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.openDeviceSession
import io.github.mangi.eta.agent.device.parseBridgeAddress
import io.github.mangi.eta.data.model.DeviceEndpoint
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.SshAuth
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private sealed interface DeviceProbe {
    data object Checking : DeviceProbe
    data class Online(val admin: Boolean) : DeviceProbe
    data object Offline : DeviceProbe
}

@Composable
internal fun DeviceSpaceScreen(onNavigate: (AppRoute) -> Unit, onBack: () -> Unit) {
    val devices by remember { DeviceSpaceRepository.devicesFlow() }.collectAsState(initial = emptyList())
    val sshHosts by remember { DeviceSpaceRepository.sshHostsFlow() }.collectAsState(initial = emptyList())
    var probes by remember { mutableStateOf<Map<String, DeviceProbe>>(emptyMap()) }
    val homeAccounts by remember { HomeDeviceRepository.accountsFlow() }.collectAsState(initial = emptyList())
    val homeDevices by remember { HomeDeviceRepository.devicesFlow() }.collectAsState(initial = emptyList())
    var showAdd by remember { mutableStateOf(false) }
    var showSshAdd by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    val visibleHomeDevices = remember(homeDevices, query) {
        if (query.isBlank()) {
            homeDevices
        } else {
            homeDevices.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.room.contains(query, ignoreCase = true)
            }
        }
    }
    val visibleBridgeDevices = remember(devices, query) {
        if (query.isBlank()) {
            devices
        } else {
            devices.filter { it.name.contains(query, ignoreCase = true) || it.host.contains(query) }
        }
    }

    // 每次清单变化都重新探活；结果只代表最近一次探测，页面离开后不再刷新。
    LaunchedEffect(devices) {
        val ids = devices.map { it.id }
        probes = probes.filterKeys { it in ids } + ids.associateWith { DeviceProbe.Checking }
        for (device in devices) {
            val token = DeviceSpaceRepository.token(device.id)
            val probe = if (token.isNullOrBlank()) {
                DeviceProbe.Offline
            } else {
                val session = runCatching {
                    openDeviceSession(device, token, DeviceSpaceRepository.privateKey(device.id))
                }.getOrNull()
                val health = session?.let { runCatching { it.client.health() }.getOrNull() }
                session?.close()
                when {
                    health == null -> DeviceProbe.Offline
                    else -> DeviceProbe.Online(admin = health.elevated == true)
                }
            }
            probes = probes + (device.id to probe)
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.route_device_space),
        onBack = onBack,
    ) {
        item(key = "search") {
            TextField(
                value = query,
                onValueChange = { query = it },
                label = stringResource(R.string.home_platform_search_hint),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }

        val hasConnected = homeAccounts.isNotEmpty() ||
            visibleHomeDevices.isNotEmpty() ||
            visibleBridgeDevices.isNotEmpty() ||
            sshHosts.isNotEmpty()
        if (!hasConnected && query.isBlank()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.device_space_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp),
                )
            }
        }

        if (homeAccounts.isNotEmpty()) {
            item(key = "home_accounts_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.home_platform_accounts))
            }
            item(key = "home_accounts") {
                EtaPreferenceGroup {
                    homeAccounts.forEachIndexed { index, account ->
                        if (index > 0) EtaPreferenceDivider()
                        val count = homeDevices.count { it.accountId == account.id }
                        val summary = listOfNotNull(
                            account.platform.displayName,
                            stringResource(R.string.home_device_count, count),
                            account.lastError?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        EtaArrowPreference(
                            title = account.name,
                            summary = summary,
                            startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                            onClick = { onNavigate(AppRoute.HomePlatformDetail(account.id)) },
                        )
                    }
                }
            }
        }

        if (visibleHomeDevices.isNotEmpty()) {
            item(key = "home_devices_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.home_platform_my_devices))
            }
            item(key = "home_devices") {
                EtaPreferenceGroup {
                    visibleHomeDevices.forEachIndexed { index, device ->
                        if (index > 0) EtaPreferenceDivider()
                        EtaArrowPreference(
                            title = device.name,
                            summary = homeDeviceSummary(device),
                            startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                            onClick = { onNavigate(AppRoute.HomeDeviceDetail(device.id)) },
                        )
                    }
                }
            }
        }

        if (visibleBridgeDevices.isNotEmpty()) {
            item(key = "bridge_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.home_platform_my_computers))
            }
            item(key = "bridge_devices") {
                DeviceGroup(
                    devices = visibleBridgeDevices,
                    probes = probes,
                    onOpen = { device -> onNavigate(AppRoute.DeviceDetail(device.id)) },
                )
            }
        }

        if (sshHosts.isNotEmpty()) {
            item(key = "ssh_hosts") {
                EtaPreferenceGroup {
                    sshHosts.forEachIndexed { index, sshHost ->
                        if (index > 0) EtaPreferenceDivider()
                        EtaArrowPreference(
                            title = sshHost.name,
                            summary = "${sshHost.user}@${sshHost.host}:${sshHost.port}",
                            startAction = { EtaPreferenceIcon(Icons.Rounded.Terminal) },
                            onClick = { onNavigate(AppRoute.DeviceSshHost(sshHost.id)) },
                        )
                    }
                }
            }
        }

        if (query.isBlank()) {
            item(key = "add_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.device_space_add_section))
            }
            item(key = "add_group") {
                EtaPreferenceGroup {
                    EtaArrowPreference(
                        title = stringResource(R.string.home_platform_connect_third),
                        summary = stringResource(R.string.home_platform_entry_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Link) },
                        onClick = { onNavigate(AppRoute.HomePlatformMarket) },
                    )
                    EtaPreferenceDivider()
                    EtaArrowPreference(
                        title = stringResource(R.string.lan_discovery_title),
                        summary = stringResource(R.string.lan_discovery_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Wifi) },
                        onClick = { onNavigate(AppRoute.DeviceLanDiscovery) },
                    )
                    EtaPreferenceDivider()
                    EtaArrowPreference(
                        title = stringResource(R.string.print_service_title),
                        summary = stringResource(R.string.print_service_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Print) },
                        onClick = { onNavigate(AppRoute.DevicePrintServices) },
                    )
                }
            }
            item(key = "pair_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.device_space_pair_computer))
            }
            item(key = "pair_group") {
                EtaPreferenceGroup {
                    EtaArrowPreference(
                        title = stringResource(R.string.device_space_scan),
                        summary = stringResource(R.string.device_space_scan_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.QrCodeScanner) },
                        onClick = { onNavigate(AppRoute.DevicePairScan) },
                    )
                    EtaPreferenceDivider()
                    EtaArrowPreference(
                        title = stringResource(R.string.device_space_pair_code),
                        summary = stringResource(R.string.device_space_pair_code_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Dialpad) },
                        onClick = { onNavigate(AppRoute.DevicePairCode) },
                    )
                }
            }
            item(key = "advanced_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.device_space_advanced))
            }
            item(key = "advanced_group") {
                EtaPreferenceGroup {
                    EtaArrowPreference(
                        title = stringResource(R.string.device_ssh_add),
                        summary = stringResource(R.string.device_ssh_add_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Terminal) },
                        onClick = { showSshAdd = true },
                    )
                    EtaPreferenceDivider()
                    EtaArrowPreference(
                        title = stringResource(R.string.device_space_add),
                        summary = stringResource(R.string.device_space_add_summary),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Key) },
                        onClick = { showAdd = true },
                    )
                }
            }
        }
    }

    if (showAdd) {
        AddDeviceDialog(onDismiss = { showAdd = false })
    }
    if (showSshAdd) {
        AddSshHostDialog(onDismiss = { showSshAdd = false })
    }
}

@Composable
private fun homeDeviceSummary(device: HomeDevice): String {
    val online = stringResource(
        if (device.online) R.string.home_device_online else R.string.home_device_offline,
    )
    val primary = device.capability("power")
        ?: device.capability("temperature")
        ?: device.capability("state")
        ?: return online
    val value = when (primary.key) {
        "power" -> if (primary.value == "true") {
            stringResource(R.string.home_option_on)
        } else {
            stringResource(R.string.home_option_off)
        }
        "temperature" -> "${primary.value}${primary.unit}"
        else -> primary.value
    }
    return "$online · $value"
}

@Composable
private fun AddSshHostDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var user by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val hostValue = address.trim().substringBefore(':').trim()
    // 端口留空按 22；只有地址和用户名是连接必需项，密码/私钥可以之后补。
    val portValue = port.trim().toIntOrNull() ?: 22
    val canSave = hostValue.isNotBlank() && portValue in 1..65535 &&
        user.isNotBlank() && !busy

    fun save() {
        if (!canSave) return
        busy = true
        scope.launch {
            try {
                val auth = if (secret.trimStart().startsWith("-----BEGIN")) SshAuth.KEY else SshAuth.PASSWORD
                DeviceSpaceRepository.addSshHost(name, hostValue, portValue, user, auth, secret.trim())
                onDismiss()
            } finally {
                busy = false
            }
        }
    }

    MiuixDialogHost(
        title = stringResource(R.string.device_ssh_add),
        confirmText = stringResource(R.string.device_space_save),
        cancelText = stringResource(R.string.device_space_cancel),
        confirmEnabled = canSave,
        busy = busy,
        onDismiss = onDismiss,
        onConfirm = ::save,
    ) {
        TextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.device_space_name),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )
        TextField(
            value = address,
            onValueChange = { address = it },
            label = stringResource(R.string.device_ssh_host),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )
        TextField(
            value = port,
            onValueChange = { port = it.filter { ch -> ch.isDigit() }.take(5) },
            label = stringResource(R.string.device_ssh_port),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )
        TextField(
            value = user,
            onValueChange = { user = it },
            label = stringResource(R.string.device_ssh_user),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        )
        TextField(
            value = secret,
            onValueChange = { secret = it },
            label = stringResource(R.string.device_ssh_secret),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.device_ssh_secret_hint),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp),
        )
    }
}

/** 简单对话框外壳（Miuix 窗口）。 */
@Composable
private fun MiuixDialogHost(
    title: String,
    confirmText: String,
    cancelText: String,
    confirmEnabled: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    EtaWindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column {
            content()
            DialogActions(
                confirmText = confirmText,
                cancelText = cancelText,
                cancelEnabled = !busy,
                confirmEnabled = confirmEnabled,
                onCancel = onDismiss,
                onConfirm = onConfirm,
            )
        }
    }
}

@Composable
private fun DeviceGroup(
    devices: List<DeviceEndpoint>,
    probes: Map<String, DeviceProbe>,
    onOpen: (DeviceEndpoint) -> Unit,
) {
    EtaPreferenceGroup {
        devices.forEachIndexed { index, device ->
            if (index > 0) EtaPreferenceDivider()
            val probe = probes[device.id] ?: DeviceProbe.Checking
            val summary = when (probe) {
                DeviceProbe.Checking -> stringResource(R.string.device_space_checking)
                DeviceProbe.Offline -> stringResource(R.string.device_space_offline)
                is DeviceProbe.Online -> stringResource(
                    if (probe.admin) R.string.device_space_online_admin else R.string.device_space_online_user,
                )
            }
            EtaArrowPreference(
                title = device.name,
                summary = summary,
                startAction = { EtaPreferenceIcon(Icons.Rounded.Computer) },
                onClick = { onOpen(device) },
            )
        }
    }
}

@Composable
private fun AddDeviceDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val parsed = parseBridgeAddress(address, "")
    val invalidAddress = address.isNotBlank() && parsed == null
    val missingToken = parsed != null && token.isBlank()
    val canSave = parsed != null && token.isNotBlank() && !busy

    fun save() {
        val target = parsed ?: return
        if (token.isBlank() || busy) return
        busy = true
        scope.launch {
            try {
                DeviceSpaceRepository.addDevice(name, target.host, target.port, token)
                onDismiss()
            } finally {
                busy = false
            }
        }
    }

    val title = stringResource(R.string.device_space_add)
    val saveText = stringResource(R.string.device_space_save)
    val cancelText = stringResource(R.string.device_space_cancel)

    EtaWindowDialog(
        show = true,
        title = title,
        onDismissRequest = onDismiss,
    ) {
        Column {
            TextField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(R.string.device_space_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            )
            TextField(
                value = address,
                onValueChange = { address = it },
                label = stringResource(R.string.device_space_host),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = if (invalidAddress) 4.dp else 12.dp),
            )
            if (invalidAddress) {
                DialogHint(stringResource(R.string.device_add_invalid))
            }
            TextField(
                value = token,
                onValueChange = { token = it },
                label = stringResource(R.string.device_space_token),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().padding(bottom = if (missingToken) 4.dp else 12.dp),
            )
            if (missingToken) {
                DialogHint(stringResource(R.string.device_add_token_required))
            }
            DialogActions(
                confirmText = saveText,
                cancelText = cancelText,
                cancelEnabled = !busy,
                confirmEnabled = canSave,
                onCancel = onDismiss,
                onConfirm = ::save,
            )
        }
    }
}

@Composable
private fun DialogHint(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp)
            .padding(bottom = 8.dp),
    )
}
