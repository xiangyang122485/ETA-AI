package io.github.mangi.eta.agent.browser

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 通知栏「停止」：只接受本包自己发出的 PendingIntent（`exported=false`）。 */
class BrowserDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BrowserDownloadNotification.ACTION_CANCEL) return
        val id = intent.getStringExtra(BrowserDownloadNotification.EXTRA_TASK_ID).orEmpty()
        if (id.isNotEmpty()) BrowserDownloadTasks.cancel(id)
    }
}
