package io.github.mangi.eta.ui.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.termux.TermuxAccess
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionStatusUi
import io.github.mangi.eta.ui.model.TERMUX_PERMISSION_ITEM_ID
import top.yukonga.miuix.kmp.glass.GlassDialog

private const val TERMUX_FDROID_URL = "https://f-droid.org/packages/com.termux/"

internal fun termuxPermissionHealthItem(context: Context): PermissionHealthItemUi {
    val installed = TermuxAccess.isInstalled(context)
    val granted = installed && TermuxAccess.hasPermission(context)
    return PermissionHealthItemUi(
        id = TERMUX_PERMISSION_ITEM_ID,
        title = context.getString(R.string.permission_termux_title),
        summary = when {
            !installed -> context.getString(R.string.permission_termux_not_installed)
            granted -> context.getString(R.string.permission_termux_granted)
            else -> context.getString(R.string.permission_termux_summary)
        },
        status = when {
            !installed -> PermissionStatusUi.Disabled
            granted -> PermissionStatusUi.Available
            else -> PermissionStatusUi.Missing
        },
        primaryActionLabel = context.getString(
            when {
                !installed -> R.string.permission_termux_open_download
                granted -> R.string.permission_termux_open_app
                else -> R.string.state_ui_to_authorize_762ec4
            },
        ),
    )
}

@Composable
internal fun rememberTermuxPermissionRequest(onResult: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var guide by remember { mutableStateOf(TermuxGuide.None) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onResult()
        if (!granted) guide = TermuxGuide.Denied
    }
    val onConfirm: () -> Unit = {
        val target = guide
        guide = TermuxGuide.None
        when (target) {
            TermuxGuide.NotInstalled -> openUrl(context, TERMUX_FDROID_URL)
            TermuxGuide.Denied -> openAppSettings(context)
            TermuxGuide.None -> Unit
        }
    }
    GlassDialog(
        show = guide != TermuxGuide.None,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.permission_termux_title),
        summary = stringResource(
            when (guide) {
                TermuxGuide.NotInstalled -> R.string.permission_termux_install_guide
                else -> R.string.permission_termux_denied_guide
            },
        ),
        onDismissRequest = { guide = TermuxGuide.None },
    ) {
        DialogActions(
            confirmText = stringResource(
                if (guide == TermuxGuide.NotInstalled) {
                    R.string.permission_termux_open_download
                } else {
                    R.string.state_ui_go_to_settings_1f2998
                },
            ),
            onCancel = { guide = TermuxGuide.None },
            onConfirm = onConfirm,
        )
    }
    return {
        when {
            !TermuxAccess.isInstalled(context) -> guide = TermuxGuide.NotInstalled
            TermuxAccess.hasPermission(context) -> openTermux(context)
            else -> launcher.launch(TermuxAccess.PERMISSION)
        }
    }
}

private enum class TermuxGuide { None, NotInstalled, Denied }

private fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.permission_termux_download_unavailable, Toast.LENGTH_LONG).show()
    }
}

private fun openTermux(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(TermuxAccess.PACKAGE_NAME)
    if (intent == null) {
        openAppSettings(context)
        return
    }
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        openAppSettings(context)
    }
}

private fun openAppSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.permission_local_network_settings_unavailable, Toast.LENGTH_LONG).show()
    }
}
