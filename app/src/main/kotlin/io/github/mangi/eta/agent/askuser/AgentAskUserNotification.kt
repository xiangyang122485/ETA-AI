package io.github.mangi.eta.agent.askuser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.promoteLiveUpdate
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity

/**
 * 「等你回答」的悬浮通知出口。
 *
 * 问题会一直阻塞到有人答复或等待上限；用户切到别的应用或熄屏时只有弹窗是看不见的，
 * 所以每张新问题都要以高优先级渠道叫一声。回答不带快捷按钮：选项与自由输入要在同一张卡上完成。
 */
internal object AgentAskUserNotification {
    private const val CHANNEL = "eta_ask_user_v1"
    private const val NOTIFICATION_ID = 1110

    internal const val EXTRA_SHOWN_REQUEST_ID = "eta_ask_user_shown_request_id"

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.agent_ask_user_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.agent_ask_user_channel_description)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setShowBadge(false)
            },
        )
    }

    fun publish(context: Context, request: AgentAskUserRequest?, pendingTotal: Int = 1) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (request == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        runCatching {
            val shownId = manager.activeNotifications
                .firstOrNull { it.id == NOTIFICATION_ID }
                ?.notification?.extras?.getString(EXTRA_SHOWN_REQUEST_ID)
            manager.notify(
                NOTIFICATION_ID,
                build(context, request, pendingTotal, alertOnlyOnce = shownId == request.id),
            )
        }.onFailure { AndroidAgentLogger.warn("Ask-user notification failed: type=${it.safeLogType()}") }
    }

    private fun build(
        context: Context,
        request: AgentAskUserRequest,
        pendingTotal: Int,
        alertOnlyOnce: Boolean,
    ): Notification {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val more = if (pendingTotal > 1) {
            context.getString(R.string.agent_ask_user_pending_more, pendingTotal - 1)
        } else {
            null
        }
        // 岛上的展开态只读 contentText：所有问题压进这一行，后面的计数也带上。
        val contentText = buildString {
            append(request.questions.joinToString(" · ") { it.question })
            more?.let { append(" · ").append(it) }
        }
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                context.getString(
                    if (request.questions.any { it.multiSelect }) {
                        R.string.agent_ask_user_notification_title_multi
                    } else {
                        R.string.agent_ask_user_notification_title
                    },
                ),
            )
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(alertOnlyOnce)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
        builder.promoteLiveUpdate(
            context.getString(R.string.agent_ask_user_chip),
            bigText = buildString {
                append(request.questions.joinToString("\n") { it.question })
                more?.let { append('\n').append(it) }
            },
        )
        builder.extras.putString(EXTRA_SHOWN_REQUEST_ID, request.id)
        return builder.build()
    }
}
