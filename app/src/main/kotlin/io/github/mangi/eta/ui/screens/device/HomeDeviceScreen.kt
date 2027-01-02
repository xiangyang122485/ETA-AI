package io.github.mangi.eta.ui.screens.device

import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import androidx.compose.foundation.layout.Arrangement
import top.yukonga.miuix.kmp.icon.MiuixIcons
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.HomeCapability
import io.github.mangi.eta.data.model.HomeCapabilityKind
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 门锁、扫地机动作、窗帘位置会直接改变现实设备，先确认再下发。 */
private val DANGEROUS_KEYS = setOf("lock", "action", "position")

private val CAPABILITY_ORDER = listOf(
    "power", "temperature", "current_temp", "hvac_mode", "fan", "swing",
    "brightness", "color_temp", "position", "volume", "humidity", "eco",
    "lock", "action", "state", "battery", "pm25",
)

private data class PendingAction(
    val capability: HomeCapability,
    val value: String,
)

@Composable
internal fun HomeDeviceScreen(deviceId: String, onBack: () -> Unit) {
    val devices by HomeDeviceRepository.devicesFlow().collectAsState(initial = emptyList())
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val device = devices.firstOrNull { it.id == deviceId }
    val account = accounts.firstOrNull { it.id == device?.accountId }
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var busyKey by remember { mutableStateOf<String?>(null) }
    var overrides by remember(deviceId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingAction?>(null) }
    var autoRead by remember(deviceId) { mutableStateOf(false) }

    suspend fun read() {
        if (reading) return
        reading = true
        error = null
        try {
            HomeDeviceRepository.refreshDevice(deviceId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error = failure.message ?: failure.javaClass.simpleName
        } finally {
            reading = false
        }
    }

    fun apply(capability: HomeCapability, value: String) {
        if (busyKey != null) return
        busyKey = capability.key
        overrides = overrides + (capability.key to value)
        error = null
        scope.launch {
            try {
                HomeDeviceRepository.control(deviceId, capability.key, value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                error = failure.message ?: failure.javaClass.simpleName
            } finally {
                overrides = overrides - capability.key
                busyKey = null
            }
        }
    }

    fun request(capability: HomeCapability, value: String) {
        if (capability.key in DANGEROUS_KEYS) {
            pending = PendingAction(capability, value)
        } else {
            apply(capability, value)
        }
    }

    LaunchedEffect(device?.id) {
        if (device != null && !autoRead) {
            autoRead = true
            read()
        }
    }

    ScaffoldPage(
        title = device?.name ?: stringResource(R.string.home_device_title),
        onBack = onBack,
    ) {
        if (device == null) {
            item(key = "missing") {
                ListEmptyState(
                    title = stringResource(R.string.home_no_devices),
                    summary = stringResource(R.string.home_no_devices_summary),
                    icon = MiuixIcons.Symbol.MyDevice,
                )
            }
            return@ScaffoldPage
        }

        item(key = "status") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = stringResource(R.string.home_device_title),
                    endActions = {
                        Text(
                            text = account?.platform?.displayName.orEmpty(),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
                EtaPreferenceDivider()
                EtaPreference(
                    title = stringResource(R.string.home_cap_state),
                    endActions = {
                        Text(
                            text = stringResource(
                                if (device.online) {
                                    R.string.home_device_online
                                } else {
                                    R.string.home_device_offline
                                },
                            ),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.home_refresh),
                    summary = if (reading) stringResource(R.string.home_reading) else device.remoteId,
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                    enabled = !reading,
                    onClick = { scope.launch { read() } },
                )
            }
        }

        val capabilities = device.capabilities.sortedBy { capability ->
            CAPABILITY_ORDER.indexOf(capability.key)
                .let { index -> if (index < 0) CAPABILITY_ORDER.size else index }
        }
        if (capabilities.isNotEmpty()) {
            item(key = "controls") {
                EtaPreferenceGroup {
                    capabilities.forEachIndexed { index, capability ->
                        if (index > 0) EtaPreferenceDivider()
                        CapabilityRow(
                            capability = capability,
                            displayValue = overrides[capability.key] ?: capability.value,
                            busy = busyKey != null,
                            onRequest = { value -> request(capability, value) },
                        )
                    }
                }
            }
        }

        if (error != null) {
            item(key = "error") {
                Text(
                    text = stringResource(R.string.home_control_failed, error.orEmpty()),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(horizontal = 28.dp)
                        .padding(top = 12.dp),
                )
            }
        }
    }

    if (pending != null) {
        val action = pending ?: return
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.home_confirm_action_title),
            summary = stringResource(
                R.string.home_confirm_action_summary,
                capabilityLabel(action.capability),
                optionLabel(action.value),
                device?.name.orEmpty(),
            ),
            onDismissRequest = { pending = null },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.home_confirm_action_title),
                destructive = true,
                onCancel = { pending = null },
                onConfirm = {
                    pending = null
                    apply(action.capability, action.value)
                },
            )
        }
    }
}

@Composable
private fun CapabilityRow(
    capability: HomeCapability,
    displayValue: String,
    busy: Boolean,
    onRequest: (String) -> Unit,
) {
    val label = capabilityLabel(capability)
    when (capability.kind) {
        HomeCapabilityKind.TOGGLE -> EtaSwitchPreference(
            title = label,
            summary = if (displayValue == "true") {
                stringResource(R.string.home_option_on)
            } else {
                stringResource(R.string.home_option_off)
            },
            checked = displayValue == "true",
            enabled = !busy && capability.writable,
            onCheckedChange = { checked -> onRequest(checked.toString()) },
        )
        HomeCapabilityKind.ENUM -> {
            val index = capability.options.indexOf(displayValue).coerceAtLeast(0)
            EtaDropdownPreference(
                title = label,
                items = capability.options.map { option ->
                    DropdownItem(text = optionLabel(option))
                },
                selectedIndex = index,
                enabled = !busy && capability.writable && capability.options.isNotEmpty(),
                summary = capability.options.getOrNull(index)?.let { optionLabel(it) },
                onSelectedIndexChange = { selected ->
                    val value = capability.options.getOrNull(selected) ?: return@EtaDropdownPreference
                    if (value != displayValue) onRequest(value)
                },
            )
        }
        HomeCapabilityKind.RANGE -> EtaPreference(
            title = label,
            endActions = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (capability.writable) {
                        EtaTextButton(
                            text = "−",
                            enabled = !busy,
                            onClick = { onRequest(stepped(capability, displayValue, -1.0)) },
                        )
                    }
                    Text(
                        text = valueText(capability, displayValue),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (capability.writable) {
                        EtaTextButton(
                            text = "+",
                            enabled = !busy,
                            onClick = { onRequest(stepped(capability, displayValue, 1.0)) },
                        )
                    }
                }
            },
        )
        HomeCapabilityKind.TEXT -> EtaPreference(
            title = label,
            endActions = {
                Text(
                    text = valueText(capability, displayValue),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            },
        )
    }
}

private fun stepped(capability: HomeCapability, current: String, direction: Double): String {
    val step = capability.step ?: 1.0
    val min = capability.min ?: 0.0
    val max = capability.max ?: 100.0
    val value = ((current.toDoubleOrNull() ?: min) + direction * step)
        .coerceIn(min, max)
    return if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
}

private fun valueText(capability: HomeCapability, value: String): String {
    if (capability.key == "power") {
        return if (value == "true") "On" else "Off"
    }
    return value + capability.unit
}

@Composable
private fun capabilityLabel(capability: HomeCapability): String = when (capability.key) {
    "power" -> stringResource(R.string.home_cap_power)
    "temperature" -> stringResource(R.string.home_cap_temperature)
    "current_temp" -> stringResource(R.string.home_cap_current_temp)
    "hvac_mode" -> stringResource(R.string.home_cap_hvac_mode)
    "fan" -> stringResource(R.string.home_cap_fan)
    "swing" -> stringResource(R.string.home_cap_swing)
    "brightness" -> stringResource(R.string.home_cap_brightness)
    "color_temp" -> stringResource(R.string.home_cap_color_temp)
    "position" -> stringResource(R.string.home_cap_position)
    "eco" -> stringResource(R.string.home_cap_eco)
    "humidity" -> stringResource(R.string.home_cap_humidity)
    "battery" -> stringResource(R.string.home_cap_battery)
    "pm25" -> stringResource(R.string.home_cap_pm25)
    "state" -> stringResource(R.string.home_cap_state)
    "volume" -> stringResource(R.string.home_cap_volume)
    "lock" -> stringResource(R.string.home_cap_lock)
    "action" -> stringResource(R.string.home_cap_action)
    else -> capability.label.ifBlank { capability.key }
}

@Composable
private fun optionLabel(option: String): String = when (option.lowercase()) {
    "on" -> stringResource(R.string.home_option_on)
    "off" -> stringResource(R.string.home_option_off)
    "cool" -> stringResource(R.string.home_option_cool)
    "heat" -> stringResource(R.string.home_option_heat)
    "dry" -> stringResource(R.string.home_option_dry)
    "fan_only" -> stringResource(R.string.home_option_fan_only)
    "auto" -> stringResource(R.string.home_option_auto)
    "heat_cool" -> stringResource(R.string.home_option_heat_cool)
    "low" -> stringResource(R.string.home_option_low)
    "middle" -> stringResource(R.string.home_option_middle)
    "medium" -> stringResource(R.string.home_option_medium)
    "high" -> stringResource(R.string.home_option_high)
    "quiet" -> stringResource(R.string.home_option_quiet)
    "turbo" -> stringResource(R.string.home_option_turbo)
    "locked" -> stringResource(R.string.home_option_locked)
    "unlocked" -> stringResource(R.string.home_option_unlocked)
    "start" -> stringResource(R.string.home_option_start)
    "stop" -> stringResource(R.string.home_option_stop)
    "dock" -> stringResource(R.string.home_option_dock)
    else -> option.replace('_', ' ')
}
