package io.github.mangi.eta.agent.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.promoteLiveUpdate

/**
 * 网页媒体下载的通知栏出口：进行中挂在通知栏（可停止），终态提示一次。
 *
 * 进度更新由任务自己节流；这里只负责把任务当前状态摊成一行能读懂的话。
 */
internal object BrowserDownloadNotification {
    const val CHANNEL = "eta_browser_downloads"
    const val ACTION_CANCEL = "io.github.mangi.eta.action.CANCEL_BROWSER_DOWNLOAD"
    const val EXTRA_TASK_ID = "task_id"

    fun update(task: BrowserDownloadTask) {
        val context = task.appContext
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "网页下载", NotificationManager.IMPORTANCE_LOW),
            )
        }
        if (!manager.areNotificationsEnabled()) return
        val running = task.state == BrowserDownloadTask.STATE_RUNNING
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title(task))
            .setContentText(body(task))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(!running)
            .setOngoing(running)
        if (running) {
            val stop = Intent(context, BrowserDownloadCancelReceiver::class.java)
                .setAction(ACTION_CANCEL)
                .putExtra(EXTRA_TASK_ID, task.id)
            val pending = PendingIntent.getBroadcast(
                context,
                task.id.hashCode(),
                stop,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.promoteLiveUpdate(
                context.getString(
                    if (task.live) R.string.browser_download_chip_live else R.string.browser_download_chip_running,
                ),
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_notification),
                    "停止",
                    pending,
                ).build(),
            )
        } else {
            openIntent(context, task.contentUri, task.mimeType)?.let(builder::setContentIntent)
            val chip = when (task.state) {
                BrowserDownloadTask.STATE_COMPLETED -> R.string.browser_download_chip_done
                BrowserDownloadTask.STATE_CANCELLED -> R.string.browser_download_chip_stopped
                else -> R.string.browser_download_chip_failed
            }
            builder.promoteLiveUpdate(context.getString(chip), dwellMs = DWELL_MS)
        }
        runCatching { manager.notify(task.id, NOTIFICATION_ID, builder.build()) }
    }

    private fun title(task: BrowserDownloadTask): String = when (task.state) {
        BrowserDownloadTask.STATE_RUNNING -> if (task.live) "正在录制直播" else "正在下载"
        BrowserDownloadTask.STATE_COMPLETED -> "下载完成"
        BrowserDownloadTask.STATE_CANCELLED -> "下载已停止"
        else -> "下载失败"
    }

    private fun body(task: BrowserDownloadTask): String {
        val name = task.name.ifBlank { "网页媒体" }
        return when (task.state) {
            BrowserDownloadTask.STATE_RUNNING -> {
                val progress = when {
                    task.totalSegments > 0 -> "${task.segments}/${task.totalSegments} 段"
                    task.segments > 0 -> "已录 ${task.segments} 段"
                    else -> task.phase
                }
                "$name · $progress · ${size(task.bytes)}"
            }
            BrowserDownloadTask.STATE_COMPLETED ->
                "$name · ${task.segments} 段 · ${size(task.bytes)}" +
                    if (task.warning.isBlank()) "" else " · ${task.warning.take(80)}"
            BrowserDownloadTask.STATE_CANCELLED ->
                "$name · ${task.segments} 段 · ${size(task.bytes)}"
            else -> "$name · ${task.message.ifBlank { task.code }}"
        }
    }

    private fun openIntent(context: Context, uri: Uri?, mimeType: String): PendingIntent? {
        val target = uri ?: return null
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(target, mimeType.ifBlank { "video/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            0,
            view,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun size(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
        else -> "${bytes / 1024} KB"
    }

    private const val NOTIFICATION_ID = 1125
    private const val DWELL_MS = 30_000L
}
