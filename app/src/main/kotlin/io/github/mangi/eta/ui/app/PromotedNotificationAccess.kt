package io.github.mangi.eta.ui.app

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * 系统的「实时显示」（提升通知 / 原子岛）开关。
 *
 * 应用重装后系统会把它重置为关闭，而它不属于任何常规运行时权限，
 * 所以单独做成可查询、可跳转的一项，供权限健康页与设置页共用。
 *
 * 跳转目标必须是应用通知设置页而不是 APP_NOTIFICATION_PROMOTION_SETTINGS：
 * 本机 OriginOS 把后者放进一个打开即退出的容器，用户看不到任何东西；
 * 应用通知设置页里就有「显示实时活动」这一个开关。
 */
internal object PromotedNotificationAccess {
    const val PERMISSION_ITEM_ID = "promoted_notifications"

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    fun isEnabled(context: Context): Boolean = supported && runCatching {
        context.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
    }.getOrDefault(false)

    fun openSettings(context: Context) {
        runCatching { context.startActivity(settingsIntent(context)) }
    }

    internal fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
