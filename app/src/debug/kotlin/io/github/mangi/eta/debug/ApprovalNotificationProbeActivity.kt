package io.github.mangi.eta.debug

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.os.Bundle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.approval.AgentApprovalCategory
import io.github.mangi.eta.agent.approval.AgentApprovalCenter
import io.github.mangi.eta.agent.approval.AgentApprovalNotification
import io.github.mangi.eta.agent.approval.AgentApprovalRequest
import java.io.File

/**
 * 审批通知的投递探针：按生产代码发两张合成通知，再从系统里读回来核对报数与提醒标志。
 *
 * 不经过模型，也不产生真实的待答请求——正文全是自造的合成串，不碰档案、数据库或他的任何内容。
 * 有真实请求在等时直接 `skipped`：合成通知与生产通知共用同一个通知 ID，这时候发出去会顶掉他正要答复的那张卡。
 *
 * am start -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.ApprovalNotificationProbeActivity
 * 读数：run-as io.github.mangi.eta.dev cat files/approval-notification-probe.txt
 */
class ApprovalNotificationProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val lines = runCatching { probe() }
                .getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            runCatching { File(filesDir, OUT_FILE).writeText(lines.joinToString("\n") + "\n") }
            runOnUiThread { finish() }
        }.start()
    }

    private fun probe(): List<String> {
        if (AgentApprovalCenter.pending.value.isNotEmpty()) {
            return listOf("skipped=真实审批正在等待答复，探针不覆盖那张通知")
        }
        val manager = getSystemService(NotificationManager::class.java)
        AgentApprovalNotification.ensureChannel(this)
        val first = synthetic("probe-a")
        val second = synthetic("probe-b")
        val out = mutableListOf<String>()
        try {
            AgentApprovalNotification.publish(this, first, pendingTotal = 3)
            val afterFirst = await(manager, first.id) {
                text(it).contains(getString(R.string.agent_approval_pending_more, 2))
            } ?: return out + "missing=第一张通知没有出现在系统里"
            out += "count_text=${afterFirst.extras.getCharSequence(Notification.EXTRA_TEXT)}"
            out += "count_expected=${getString(R.string.agent_approval_pending_more, 2)}"
            out += "count_visible=${text(afterFirst).contains(getString(R.string.agent_approval_pending_more, 2))}"
            out += "actions=${afterFirst.actions.size}"
            out += "first_alert_once=${afterFirst.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0}"

            AgentApprovalNotification.publish(this, second, pendingTotal = 1)
            val afterSecond = await(manager, second.id) {
                val shownText = text(it)
                !shownText.contains(getString(R.string.agent_approval_pending_more, 1)) &&
                    !shownText.contains(getString(R.string.agent_approval_pending_more, 2))
            } ?: return out + "missing=第二张通知没有出现在系统里"
            out += "next_alert_once=${afterSecond.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0}"
            out += "next_text=${afterSecond.extras.getCharSequence(Notification.EXTRA_TEXT)}"

            AgentApprovalNotification.publish(this, second, pendingTotal = 2)
            val afterUpdate = await(manager, second.id) {
                text(it).contains(getString(R.string.agent_approval_pending_more, 1))
            } ?: return out + "missing=更新后的通知没有出现在系统里"
            out += "same_update_alert_once=${afterUpdate.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0}"

            AgentApprovalNotification.publish(this, null)
            out += "cleared=${awaitGone(manager)}"
            return out
        } finally {
            // 早退也不许把合成通知留在他的通知栏里。
            AgentApprovalNotification.publish(this, null)
        }
    }

    /** vivo 上 notify 返回后系统侧还没入表，读得太早会误报“没发出去”；按请求身份与正文等它出现。 */
    private fun await(
        manager: NotificationManager,
        requestId: String,
        matches: (Notification) -> Boolean,
    ): Notification? {
        repeat(POLL_ATTEMPTS) {
            val notification = shown(manager)
            if (notification != null &&
                notification.extras.getString(AgentApprovalNotification.EXTRA_SHOWN_REQUEST_ID) == requestId &&
                matches(notification)
            ) {
                return notification
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return null
    }

    private fun awaitGone(manager: NotificationManager): Boolean {
        repeat(POLL_ATTEMPTS) {
            if (shown(manager) == null) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun shown(manager: NotificationManager): Notification? = manager.activeNotifications
        .firstOrNull { it.notification.channelId == CHANNEL }
        ?.notification

    private fun text(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() +
            notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()

    private fun synthetic(id: String) = AgentApprovalRequest(
        id = id,
        runId = "probe-$id",
        toolName = "run_command",
        category = AgentApprovalCategory.COMMAND,
        detail = "probe echo synthetic",
        createdAt = System.currentTimeMillis(),
    )

    private companion object {
        const val CHANNEL = "eta_approval"
        const val OUT_FILE = "approval-notification-probe.txt"
        const val POLL_ATTEMPTS = 100
        const val POLL_INTERVAL_MS = 50L
    }
}
