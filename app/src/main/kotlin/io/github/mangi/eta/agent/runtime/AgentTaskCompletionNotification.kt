package io.github.mangi.eta.agent.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.promoteLiveUpdate
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire

/**
 * 对话任务的终态通知出口。
 *
 * 结果本身已经写进会话，用户回到 App 就能看到全过程；只有他不在 App 里时才会弹出来提醒这一轮结束了。
 * 停在对话流里再给一条悬浮通知只会打断阅读。
 */
internal object AgentTaskCompletionNotification {
    private const val CHANNEL = "eta_task_done_v1"
    private const val DWELL_MS = 30_000L
    private const val STOPPED_ERROR = "已停止"

    /** 只关心从 App 对话流发起的运行：定时任务、语音助手等入口各有自己的结果出口。 */
    fun shouldNotify(request: AgentRuntimeWire.RunRequest, uiVisible: Boolean): Boolean =
        !uiVisible &&
            request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
            request.handoff.payload.isNotBlank()

    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.agent_task_done_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.agent_task_done_channel_description)
            },
        )
    }

    fun show(context: Context, request: AgentRuntimeWire.RunRequest, result: AgentRuntimeWire.RunResult) {
        if (result.error == STOPPED_ERROR) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context)
        val conversationId = request.effectiveModelSessionId
        val open = PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_CONVERSATION_ID)
                .putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = (if (result.ok) result.content else result.error)
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" ")
            ?.takeIf { it.isNotEmpty() }
            ?: context.getString(
                if (result.ok) R.string.agent_task_done_body else R.string.agent_task_failed_body,
            )
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                context.getString(
                    if (result.ok) R.string.agent_task_done_title else R.string.agent_task_failed_title,
                ),
            )
            .setContentText(body.take(200))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA)
            .setCategory(Notification.CATEGORY_STATUS)
        // 结果通知同样上岛：提升要求常驻语义，停留 30 秒后由系统收回，不在岛上和下拉栏里长期占位。
        builder.promoteLiveUpdate(
            context.getString(
                if (result.ok) R.string.agent_task_done_chip else R.string.agent_task_failed_chip,
            ),
            bigText = body.take(1_000),
            dwellMs = DWELL_MS,
        )
        manager.notify("eta_task_done:$conversationId".hashCode(), builder.build())
    }
}
