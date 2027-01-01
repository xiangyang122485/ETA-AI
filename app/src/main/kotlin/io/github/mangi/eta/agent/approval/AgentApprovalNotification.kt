package io.github.mangi.eta.agent.approval

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.ReadAloudPlaybackService
import io.github.mangi.eta.agent.overlay.promoteLiveUpdate
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.screens.browser.AgentBrowserActivity

/**
 * 审批请求的通知栏出口。
 *
 * 任务是停在两次动作之间等这一声的，App 不在前台或屏幕熄了时弹窗根本看不见，一等就是十分钟上限。
 * 通知上的「允许/拒绝」直接答复，不用先把 App 点开。
 */
internal object AgentApprovalNotification {

    const val ACTION_REPLY = "io.github.mangi.eta.action.REPLY_AGENT_APPROVAL"
    const val EXTRA_REQUEST_ID = "approval_request_id"
    const val EXTRA_ALLOW = "approval_allow"
    const val EXTRA_ASSISTANCE_SESSION = "approval_assistance_session"

    private const val CHANNEL = "eta_approval"
    private const val NOTIFICATION_ID = 1109
    private const val REQUEST_CODE_DENY = 20
    private const val REQUEST_CODE_ALLOW = 21
    private const val REQUEST_CODE_READ = 22

    /** 当前这张通知上挂着的是哪一条请求：答复完换下一条时靠它判断"该不该重新提醒"。 */
    internal const val EXTRA_SHOWN_REQUEST_ID = "eta_approval_shown_request_id"

    /** 高优先级 + 锁屏可见：这一条要能主动把人叫回来，而不是躺在下拉栏里等人翻。 */
    fun ensureChannel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.agent_approval_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            },
        )
    }

    /** 队列为空传 null：通知跟着请求一起消失，答复完不该留一张按不动的卡。 */
    fun publish(context: Context, request: AgentApprovalRequest?, pendingTotal: Int = 1) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (request == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        runCatching {
            // 换请求要重新提醒，同一条请求的更新要静默。靠"现在挂着的是谁"判断，而不是进程内记一个变量：
            // 进程被回收过之后变量是空的，晚到的那一条会白响一次；存进通知 extras 则跟着系统状态走。
            val shownId = manager.activeNotifications
                .firstOrNull { it.id == NOTIFICATION_ID }
                ?.notification?.extras?.getString(EXTRA_SHOWN_REQUEST_ID)
            manager.notify(
                NOTIFICATION_ID,
                build(context, request, pendingTotal, alertOnlyOnce = shownId == request.id),
            )
        }.onFailure { AndroidAgentLogger.warn("Approval notification failed: type=${it.safeLogType()}") }
    }

    private fun build(
        context: Context,
        request: AgentApprovalRequest,
        pendingTotal: Int,
        alertOnlyOnce: Boolean,
    ): Notification {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val handover = request.category == AgentApprovalCategory.HANDOVER_RESUME
        val category = context.getString(request.category.titleRes())
        val detail = request.detail.ifBlank { context.getString(R.string.agent_approval_no_detail) }
        // 只显示第一条却不报数，按完这一条的人会以为事情完了，后面几条继续停到超时。
        val more = if (pendingTotal > 1) {
            context.getString(R.string.agent_approval_pending_more, pendingTotal - 1)
        } else {
            null
        }
        // 岛上的展开态只读 contentText：把类别、剩余条数和细节的首行压进这一行。
        val detailLine = detail.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(120)
        val contentText = listOfNotNull(category, more, detailLine).joinToString(" · ")
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                context.getString(
                    if (handover) R.string.agent_approval_notification_title_handover
                    else R.string.agent_approval_notification_title,
                ),
            )
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(alertOnlyOnce)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(request.category.deniedLabelRes()),
                    reply(REQUEST_CODE_DENY, context, request.id, false),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(request.category.affirmedLabelRes()),
                    reply(REQUEST_CODE_ALLOW, context, request.id, true, request.assistanceSessionKey),
                ).build(),
            )
        // 这张通知本身就是"等你答复"，必须上岛；胶囊按请求类别说清楚等的是什么。
        val chip = when (request.category) {
            AgentApprovalCategory.USER_ASSISTANCE -> R.string.agent_approval_chip_assist
            AgentApprovalCategory.HANDOVER_RESUME -> R.string.agent_approval_chip_handover
            else -> R.string.agent_approval_chip
        }
        val readAction = try {
            ReadAloudPlaybackService.readAction(
                context,
                REQUEST_CODE_READ,
                listOfNotNull(category, more, detail).joinToString("。"),
            )
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Approval notification read action failed: type=${failure.safeLogType()}")
            null
        }
        readAction?.let(builder::addAction)
        builder.promoteLiveUpdate(
            context.getString(chip),
            bigText = buildString {
                append(category)
                more?.let { append('\n').append(it) }
                append('\n').append(detail)
            },
        )
        builder.extras.putString(EXTRA_SHOWN_REQUEST_ID, request.id)
        return builder.build()
    }

    private fun reply(
        code: Int,
        context: Context,
        requestId: String,
        allow: Boolean,
        assistanceSession: String = "",
    ): PendingIntent =
        PendingIntent.getBroadcast(
            context, code,
            Intent(context, AgentApprovalReplyReceiver::class.java)
                .setAction(ACTION_REPLY)
                // extras 不参与 PendingIntent 身份；旧按钮必须始终绑定原来的审批请求。
                .setData(Uri.fromParts("eta-approval", requestId, null))
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .putExtra(EXTRA_ALLOW, allow)
                .putExtra(EXTRA_ASSISTANCE_SESSION, assistanceSession),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

/** 通知按钮的落点：把答复交回 [AgentApprovalCenter.answer]，等待中的那一条自己收尾。 */
internal class AgentApprovalReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra(AgentApprovalNotification.EXTRA_REQUEST_ID) ?: return
        val allow = intent.getBooleanExtra(AgentApprovalNotification.EXTRA_ALLOW, false)
        val assistanceSession = intent
            .getStringExtra(AgentApprovalNotification.EXTRA_ASSISTANCE_SESSION)
            .orEmpty()
        if (allow && assistanceSession.isNotBlank()) {
            // 从通知栏答应协助时也必须把页面交给用户；只答复不跳转，代理会以为用户在操作、用户却看不见页面。
            runCatching {
                context.startActivity(
                    AgentBrowserActivity.createIntent(context, assistanceSession)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                AndroidAgentLogger.warn("Assistance browser launch failed: type=${it.safeLogType()}")
            }
        }
        AndroidAgentLogger.info("Approval answered from notification: id=$requestId, allow=$allow")
        AgentApprovalCenter.answer(requestId, allow)
    }
}

/** 弹窗与通知共用的那一行类别说法（原来的归属地是 UI 文件，通知这一头不能反向依赖 UI）。 */
internal fun AgentApprovalCategory.titleRes(): Int = when (this) {
    AgentApprovalCategory.COMMAND -> R.string.agent_approval_category_command
    AgentApprovalCategory.FILE_READ -> R.string.agent_approval_category_file_read
    AgentApprovalCategory.FILE_WRITE -> R.string.agent_approval_category_file_write
    AgentApprovalCategory.PERSONAL_DATA -> R.string.agent_approval_category_personal_data
    AgentApprovalCategory.SEARCH -> R.string.agent_approval_category_search
    AgentApprovalCategory.NETWORK -> R.string.agent_approval_category_network
    AgentApprovalCategory.SYSTEM_SETTING -> R.string.agent_approval_category_system_setting
    AgentApprovalCategory.BASIC_ACTION -> R.string.agent_approval_category_basic_action
    AgentApprovalCategory.EXTERNAL_ACTION -> R.string.agent_approval_category_external_action
    AgentApprovalCategory.CLIPBOARD_READ -> R.string.agent_approval_category_clipboard_read
    AgentApprovalCategory.MAIN_SCREEN_RETURN -> R.string.agent_approval_category_main_screen_return
    AgentApprovalCategory.HANDOVER_RESUME -> R.string.agent_approval_category_handover_resume
    AgentApprovalCategory.MODEL_RISK -> R.string.agent_approval_category_model_risk
    AgentApprovalCategory.EXTENSION_INSTALL -> R.string.agent_approval_category_extension_install
    AgentApprovalCategory.OUTGOING_MESSAGE -> R.string.agent_approval_category_outgoing_message
    AgentApprovalCategory.EVOLUTION_WRITE -> R.string.agent_approval_category_evolution_write
    AgentApprovalCategory.DYNAMIC_INSTRUMENT -> R.string.agent_approval_category_dynamic_instrument
    AgentApprovalCategory.MCP_READ -> R.string.agent_approval_category_mcp_read
    AgentApprovalCategory.MCP_WRITE -> R.string.agent_approval_category_mcp_write
    AgentApprovalCategory.BROWSER_SCRIPT -> R.string.agent_approval_category_browser_script
    AgentApprovalCategory.BROWSER_REQUEST -> R.string.agent_approval_category_browser_request
    AgentApprovalCategory.USER_ASSISTANCE -> R.string.agent_approval_category_user_assistance
    AgentApprovalCategory.PLUGIN_READ_ONLY -> R.string.agent_approval_category_plugin_read_only
    AgentApprovalCategory.PLUGIN_ACTION -> R.string.agent_approval_category_plugin_action
    AgentApprovalCategory.PLUGIN_HIGH_RISK -> R.string.agent_approval_category_plugin_high_risk
    AgentApprovalCategory.DEVICE_SECURITY -> R.string.agent_approval_category_device_security
}

/** 右边那一个词：审批问的是"准不准"，交接问的是"接着不接着做"，协助问的是"你自己去处理"。 */
internal fun AgentApprovalCategory.affirmedLabelRes(): Int = when (this) {
    AgentApprovalCategory.HANDOVER_RESUME -> R.string.agent_approval_continue
    AgentApprovalCategory.USER_ASSISTANCE -> R.string.agent_approval_go_assist
    else -> R.string.agent_approval_allow
}

/** 左边那一个词。「结束」按**完成**递信号，不是中止——见 [AgentApprovalCategory.HANDOVER_RESUME]。 */
internal fun AgentApprovalCategory.deniedLabelRes(): Int =
    if (this == AgentApprovalCategory.HANDOVER_RESUME) R.string.agent_approval_finish else R.string.agent_approval_deny
