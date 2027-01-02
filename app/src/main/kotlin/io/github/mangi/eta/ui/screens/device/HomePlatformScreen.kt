package io.github.mangi.eta.ui.screens.device

import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import androidx.compose.foundation.layout.fillMaxWidth
import top.yukonga.miuix.kmp.icon.MiuixIcons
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomeDeviceCategory
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CATEGORY_ORDER = listOf(
    HomeDeviceCategory.AIR_CONDITIONER,
    HomeDeviceCategory.CLIMATE,
    HomeDeviceCategory.LIGHT,
    HomeDeviceCategory.SWITCH,
    HomeDeviceCategory.COVER,
    HomeDeviceCategory.FAN,
    HomeDeviceCategory.LOCK,
    HomeDeviceCategory.VACUUM,
    HomeDeviceCategory.MEDIA,
    HomeDeviceCategory.SENSOR,
    HomeDeviceCategory.CAMERA,
    HomeDeviceCategory.OTHER,
)

@Composable
internal fun HomePlatformScreen(
    accountId: String,
    onOpenDevice: (String) -> Unit,
    onBack: () -> Unit,
) {
    val accounts by HomeDeviceRepository.accountsFlow().collectAsState(initial = emptyList())
    val devices by HomeDeviceRepository.devicesFlow().collectAsState(initial = emptyList())
    val account = accounts.firstOrNull { it.id == accountId }
    val accountDevices = devices.filter { it.accountId == accountId }
    val scope = rememberCoroutineScope()
    var syncing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var autoSynced by remember(accountId) { mutableStateOf(false) }

    suspend fun sync() {
        if (syncing) return
        syncing = true
        error = null
        try {
            HomeDeviceRepository.refreshAccount(accountId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error = failure.message ?: failure.javaClass.simpleName
        } finally {
            syncing = false
        }
    }

    LaunchedEffect(account) {
        if (account != null && !autoSynced) {
            autoSynced = true
            sync()
        }
    }

    ScaffoldPage(
        title = account?.name ?: stringResource(R.string.home_section_title),
        onBack = onBack,
    ) {
        item(key = "account_status") {
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.home_sync),
                    summary = when {
                        syncing -> stringResource(R.string.home_syncing)
                        !account?.lastError.isNullOrBlank() -> account?.lastError
                        account?.lastSyncAt != null -> stringResource(
                            R.string.home_last_sync,
                            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                                .format(Date(account.lastSyncAt ?: 0L)),
                        )
                        else -> stringResource(R.string.home_never_synced)
                    },
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                    enabled = !syncing,
                    onClick = { scope.launch { sync() } },
                )
                EtaPreferenceDivider()
                EtaArrowPreference(
                    title = stringResource(R.string.home_device_count, accountDevices.size),
                    summary = account?.platform?.displayName.orEmpty(),
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                    enabled = false,
                    onClick = {},
                )
            }
        }

        if (error != null) {
            item(key = "error") {
                Text(
                    text = stringResource(R.string.home_read_failed, error.orEmpty()),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .padding(horizontal = 28.dp)
                        .padding(top = 12.dp),
                )
            }
        }

        val grouped = CATEGORY_ORDER.mapNotNull { category ->
            accountDevices.filter { it.category == category }
                .takeIf { it.isNotEmpty() }
                ?.let { category to it }
        }
        if (grouped.isEmpty()) {
            item(key = "empty") {
                ListEmptyState(
                    title = stringResource(R.string.home_no_devices),
                    summary = stringResource(R.string.home_no_devices_summary),
                    icon = MiuixIcons.Symbol.MyDevice,
                )
            }
        } else {
            grouped.forEach { (category, list) ->
                item(key = "title_${category.name}") {
                    EtaPreferenceGroupTitle(categoryTitle(category))
                }
                item(key = "group_${category.name}") {
                    EtaPreferenceGroup {
                        list.forEachIndexed { index, device ->
                            if (index > 0) EtaPreferenceDivider()
                            EtaArrowPreference(
                                title = device.name,
                                summary = deviceSummary(device),
                                startAction = { EtaPreferenceIcon(Icons.Rounded.Home) },
                                onClick = { onOpenDevice(device.id) },
                            )
                        }
                    }
                }
            }
        }

        item(key = "remove") {
            EtaTextButton(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .padding(top = 24.dp)
                    .fillMaxWidth(),
                text = stringResource(R.string.home_remove_account),
                onClick = { confirmDelete = true },
            )
        }
    }

    if (confirmDelete && account != null) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.home_remove_account),
            summary = stringResource(R.string.home_remove_confirm, account.name),
            onDismissRequest = { confirmDelete = false },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.home_remove_account),
                destructive = true,
                onCancel = { confirmDelete = false },
                onConfirm = {
                    confirmDelete = false
                    scope.launch {
                        HomeDeviceRepository.removeAccount(accountId)
                        onBack()
                    }
                },
            )
        }
    }
}

@Composable
private fun categoryTitle(category: HomeDeviceCategory): String = when (category) {
    HomeDeviceCategory.AIR_CONDITIONER -> stringResource(R.string.home_category_air_conditioner)
    HomeDeviceCategory.CLIMATE -> stringResource(R.string.home_category_climate)
    HomeDeviceCategory.LIGHT -> stringResource(R.string.home_category_light)
    HomeDeviceCategory.SWITCH -> stringResource(R.string.home_category_switch)
    HomeDeviceCategory.SENSOR -> stringResource(R.string.home_category_sensor)
    HomeDeviceCategory.COVER -> stringResource(R.string.home_category_cover)
    HomeDeviceCategory.FAN -> stringResource(R.string.home_category_fan)
    HomeDeviceCategory.LOCK -> stringResource(R.string.home_category_lock)
    HomeDeviceCategory.VACUUM -> stringResource(R.string.home_category_vacuum)
    HomeDeviceCategory.MEDIA -> stringResource(R.string.home_category_media)
    HomeDeviceCategory.CAMERA -> stringResource(R.string.home_category_camera)
    HomeDeviceCategory.OTHER -> stringResource(R.string.home_category_other)
}

@Composable
private fun deviceSummary(device: HomeDevice): String {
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
