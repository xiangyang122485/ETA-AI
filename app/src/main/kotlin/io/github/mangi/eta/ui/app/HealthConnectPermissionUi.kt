package io.github.mangi.eta.ui.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.HealthConnectAccess
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.model.HEALTH_CONNECT_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionStatusUi
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 健康数据的授权入口。
 *
 * 这台机器上 healthconnect.db 在 /data/system_ce 下，uid 2000 读不到；读健康数据只能由 App 自己
 * 带着用户逐项授予的 READ_STEPS/READ_SLEEP/READ_HEART_RATE 去问 Health Connect。
 */
internal fun healthConnectPermissionHealthItem(context: Context): PermissionHealthItemUi {
    val availability = HealthConnectAccess.availability(context)
    val granted = availability == HealthConnectAccess.Availability.AVAILABLE && HealthConnectAccess.granted(context)
    val summary = when (availability) {
        HealthConnectAccess.Availability.UPDATE_REQUIRED -> "系统的健康连接版本过旧，请先更新它；当前读不到健康数据。"
        HealthConnectAccess.Availability.UNAVAILABLE -> "这台设备没有健康连接，读不到步数、睡眠和心率。"
        HealthConnectAccess.Availability.AVAILABLE -> context.getString(R.string.permission_health_connect_summary)
    }
    return PermissionHealthItemUi(
        id = HEALTH_CONNECT_PERMISSION_ITEM_ID,
        title = context.getString(R.string.permission_health_connect_title),
        summary = summary,
        status = when {
            granted -> PermissionStatusUi.Available
            availability == HealthConnectAccess.Availability.AVAILABLE -> PermissionStatusUi.Missing
            else -> PermissionStatusUi.Disabled
        },
        primaryActionLabel = when {
            granted -> null
            availability == HealthConnectAccess.Availability.AVAILABLE -> context.getString(R.string.state_ui_to_authorize_762ec4)
            else -> context.getString(R.string.state_ui_go_to_settings_1f2998)
        },
    )
}

@Composable
internal fun rememberHealthConnectPermissionRequest(onResult: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var showDeniedGuide by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
    ) { grantedPermissions ->
        onResult()
        showDeniedGuide = HealthConnectAccess.permissions.any { it !in grantedPermissions }
    }
    if (showDeniedGuide) {
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.permission_health_connect_title),
            summary = stringResource(R.string.permission_health_connect_denied),
            onDismissRequest = { showDeniedGuide = false },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.state_ui_go_to_settings_1f2998),
                onCancel = { showDeniedGuide = false },
                onConfirm = {
                    showDeniedGuide = false
                    openHealthConnectSettings(context)
                },
            )
        }
    }
    return {
        when (HealthConnectAccess.availability(context)) {
            HealthConnectAccess.Availability.AVAILABLE -> launcher.launch(HealthConnectAccess.permissions)
            else -> openHealthConnectSettings(context)
        }
    }
}

private fun openHealthConnectSettings(context: Context) {
    try {
        context.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
    } catch (failure: ActivityNotFoundException) {
        Toast.makeText(context, R.string.permission_health_connect_summary, Toast.LENGTH_SHORT).show()
    }
}