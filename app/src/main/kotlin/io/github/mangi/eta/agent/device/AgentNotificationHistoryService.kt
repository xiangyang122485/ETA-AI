package io.github.mangi.eta.agent.device

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.NotificationHistoryRepository
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

class AgentNotificationHistoryService : NotificationListenerService() {
    private val repository by lazy { NotificationHistoryRepository(this) }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val (title, text) = record(sbn)
        dispatchNotificationEvent(sbn.packageName, title, text)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connectedService = this
        activeNotifications?.forEach(::record)
    }

    override fun onListenerDisconnected() {
        if (connectedService === this) connectedService = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (connectedService === this) connectedService = null
        super.onDestroy()
    }

    private fun record(sbn: StatusBarNotification): Pair<String?, String?> {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        repository.record(
            key = sbn.key,
            packageName = sbn.packageName,
            title = title,
            text = text,
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            postedAt = sbn.postTime,
        )
        return title to text
    }

    /** 通知触发的定时任务；跳过本包，避免结果通知再触发下一轮。 */
    private fun dispatchNotificationEvent(packageName: String, title: String?, text: String?) {
        if (packageName == this.packageName) return
        val appContext = applicationContext ?: return
        thread(name = "eta-notification-event") {
            runCatching {
                runBlocking {
                    ScheduledTaskRunner.onEventFired(
                        context = appContext,
                        eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
                        packageName = packageName,
                        title = title,
                        text = text,
                    )
                }
            }.onFailure {
                AndroidAgentLogger.warn("Notification event dispatch failed: type=${it.safeLogType()}")
            }
        }
    }

    companion object {
        @Volatile
        private var connectedService: AgentNotificationHistoryService? = null

        internal fun currentNotifications(): Array<StatusBarNotification>? {
            val service = connectedService ?: return null
            return try {
                service.activeNotifications
            } catch (_: RuntimeException) {
                null
            }
        }

        fun isEnabled(context: Context): Boolean {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
                ?: return false
            return manager.isNotificationListenerAccessGranted(
                ComponentName(context, AgentNotificationHistoryService::class.java),
            )
        }
    }
}
