package io.github.mangi.eta.ui.app

import android.content.Context
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.boot.AutostartVerification
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.model.AUTOSTART_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionStatusUi

/**
 * 权限健康页里的自启动条目。
 *
 * 白名单状态查不到，状态只按证据分三档：没请求、已请求但本次开机没被拉起（需关注）、
 * 本次开机确实被系统拉起（已就绪）。不把「已请求」当成「已生效」。
 */
internal fun autostartPermissionHealthItem(context: Context): PermissionHealthItemUi {
    val requested = Prefs.bootAutostartEnabled()
    val verified = requested && AutostartVerification.verifiedThisBoot()
    // 已经历过一次没被拉起的重启：系统大概率还在拦，提示去白名单里确认，而不是让人干等。
    val blocked = requested && !verified && AutostartVerification.silentRebootObserved()
    return PermissionHealthItemUi(
        id = AUTOSTART_PERMISSION_ITEM_ID,
        title = context.getString(R.string.settings_autostart),
        summary = context.getString(
            when {
                !requested -> R.string.permission_autostart_summary_off
                verified -> R.string.permission_autostart_summary_ready
                blocked -> R.string.permission_autostart_summary_blocked
                else -> R.string.permission_autostart_summary_pending
            },
        ),
        status = when {
            !requested -> PermissionStatusUi.Missing
            verified -> PermissionStatusUi.Available
            else -> PermissionStatusUi.Warning
        },
        primaryActionLabel = context.getString(
            if (requested) R.string.state_ui_go_to_settings_1f2998 else R.string.state_ui_to_authorize_762ec4,
        ),
    )
}

/** 与设置页开关同一条路径：先写请求，再打开系统的自启动管理。 */
internal fun requestBootAutostart(context: Context) {
    val message = when (AutostartVerification.requestEnabled(context)) {
        AutostartVerification.RequestResult.Opened -> R.string.settings_autostart_pending
        AutostartVerification.RequestResult.OpenFailed -> R.string.settings_autostart_open_failed
        AutostartVerification.RequestResult.ReceiverBlocked -> R.string.settings_autostart_blocked
        AutostartVerification.RequestResult.SaveFailed -> R.string.page_save_failed_40525a
    }
    Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
}
