package io.github.mangi.eta.agent.scheduler

import io.github.mangi.eta.data.model.ScheduledTaskSchedule

/**
 * 事件触发源。
 *
 * 只收系统广播能直达、且不需要额外运行时授权的几类；通知触发复用已授予的通知读取权限。
 */
internal object ScheduledTaskEvents {
    const val POWER_CONNECTED = "power_connected"
    const val POWER_DISCONNECTED = "power_disconnected"
    const val BATTERY_LOW = "battery_low"
    const val BOOT_COMPLETED = "boot_completed"
    const val NOTIFICATION_POSTED = "notification_posted"

    val all: Set<String> = setOf(
        POWER_CONNECTED,
        POWER_DISCONNECTED,
        BATTERY_LOW,
        BOOT_COMPLETED,
        NOTIFICATION_POSTED,
    )

    /** 通知匹配：包名必须相等，关键词为空表示该 App 的任意通知。 */
    fun notificationMatches(
        schedule: ScheduledTaskSchedule,
        packageName: String,
        title: String?,
        text: String?,
    ): Boolean {
        val target = schedule.eventPackage.trim()
        if (target.isEmpty()) return false
        if (!target.equals(packageName, ignoreCase = true)) return false
        val keyword = schedule.eventKeyword.trim()
        if (keyword.isEmpty()) return true
        return (title.orEmpty() + "\n" + text.orEmpty()).contains(keyword, ignoreCase = true)
    }
}
