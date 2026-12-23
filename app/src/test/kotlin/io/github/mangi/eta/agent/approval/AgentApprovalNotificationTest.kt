package io.github.mangi.eta.agent.approval

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import io.github.mangi.eta.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentApprovalNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun savedAllowButtonStillTargetsAAfterPublishingB() {
        val allowA = publish(request("request-A")).actions[1].actionIntent
        publish(request("request-B"))

        assertReply(shadowOf(allowA).savedIntent, "request-A", true)
    }

    @Test
    fun savedDenyButtonStillTargetsAAfterPublishingB() {
        val denyA = publish(request("request-A")).actions[0].actionIntent
        publish(request("request-B"))

        assertReply(shadowOf(denyA).savedIntent, "request-A", false)
    }

    @Test
    fun sendingOldAllowButtonStillTargetsAAfterPublishingB() {
        val allowA = publish(request("request-A")).actions[1].actionIntent
        publish(request("request-B"))

        assertReply(send(allowA), "request-A", true)
    }

    @Test
    fun sendingOldDenyButtonStillTargetsAAfterPublishingB() {
        val denyA = publish(request("request-A")).actions[0].actionIntent
        publish(request("request-B"))

        assertReply(send(denyA), "request-A", false)
    }

    @Test
    fun republishingSameRequestKeepsStableDistinctImmutableButtons() {
        val request = request("request-A")
        val first = publish(request).actions
        val updated = publish(request.copy(detail = "updated detail")).actions

        assertEquals(2, updated.size)
        assertNotEquals(updated[0].actionIntent, updated[1].actionIntent)
        updated.forEachIndexed { index, action ->
            assertEquals(first[index].actionIntent, action.actionIntent)
            assertTrue(action.actionIntent.isImmutable)
            assertReply(shadowOf(action.actionIntent).savedIntent, request.id, index == 1)
        }
    }

    @Test
    fun handoverButtonsStillOfferFinishAndContinue() {
        val handover = request("handover-A").copy(category = AgentApprovalCategory.HANDOVER_RESUME)
        val notification = publish(handover)

        assertEquals(2, notification.actions.size)
        assertEquals(context.getString(R.string.agent_approval_finish), notification.actions[0].title.toString())
        assertEquals(context.getString(R.string.agent_approval_continue), notification.actions[1].title.toString())
        notification.actions.forEachIndexed { index, action ->
            assertTrue(action.actionIntent.isImmutable)
            assertReply(shadowOf(action.actionIntent).savedIntent, handover.id, index == 1)
        }
    }

    /**
     * 通知栏出口在安卓 16 以前的系统上也要真的出现。
     * `Build.VERSION.SDK_INT_FULL` 是 16 才加上去的字段：条件还没判就先读它，16 以下会当场抛错，
     * 而 publish() 把异常收成一条 warn——用户看到的不是崩溃，而是"这张审批通知从来不出现过"。
     */
    @Test
    @Config(sdk = [34])
    fun approvalExitIsPostedOnSystemsWithoutThePromotedOngoingField() {
        AgentApprovalNotification.ensureChannel(context)
        AgentApprovalNotification.publish(context, request("request-legacy"))
        val shown = context.getSystemService(NotificationManager::class.java).activeNotifications
        assertEquals("安卓 16 以下也必须收得到这张审批通知", 1, shown.size)
        assertEquals(2, shown.single().notification.actions.size)
    }

    /** 两条 Live Update 出口（这张审批卡和执行中那张）必须用同一个判据，否则同一台机器上一张提升、一张不提升。 */
    @Test
    @Config(sdk = [36])
    fun approvalCardAsksForPromotionTheSameWayTheRunNotificationDoes() {
        val notification = publish(request("request-promotion"))
        assertEquals(true, notification.extras.getBoolean("android.requestPromotedOngoing"))
        assertEquals(context.getString(R.string.agent_approval_chip), notification.extras.getString("android.shortCriticalText"))
    }

    /** 升到 API 37 的沙箱上再走一遍：判据不因为 targetSdk 抬高而换路。 */
    @Test
    @Config(sdk = [37])
    fun approvalCardStillAsksForPromotionOnAndroid17() {
        val notification = publish(request("request-promotion-37"))
        assertEquals(true, notification.extras.getBoolean("android.requestPromotedOngoing"))
        assertEquals(context.getString(R.string.agent_approval_chip), notification.extras.getString("android.shortCriticalText"))
    }

    /**
     * 多条同时在等时必须报数。只显示第一条而不说还有几条，用户按完这一条会以为事情完了，
     * 后面几条继续停到十分钟超时。
     */
    @Test
    fun theWaitingCountIsVisibleInsteadOfSilentlyShowingOnlyTheFirst() {
        val notification = publish(request("request-A"), pendingTotal = 3)
        val expected = context.getString(R.string.agent_approval_pending_more, 2)

        val collapsed = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue("收起状态也要看得到还有几条：$collapsed", collapsed.contains(expected))
        assertEquals(
            Notification.ProgressStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
    }

    /**
     * 第一条答复完、下一条顶上来时必须再提醒一次。
     * 同一个通知 ID 上挂着 `FLAG_ONLY_ALERT_ONCE` 时，新请求会静默换掉旧卡——人不在跟前就永远不会知道。
     */
    @Test
    fun aDifferentRequestAlertsAgainInsteadOfReplacingTheOldOneSilently() {
        publish(request("request-A"))
        val next = publish(request("request-B"))

        assertEquals(
            "换了请求就不是「同一张卡的更新」，必须重新提醒",
            0,
            next.flags and Notification.FLAG_ONLY_ALERT_ONCE,
        )
    }

    /** 同一个请求的正文更新（比如旁边又排了一条）不该重复响铃。 */
    @Test
    fun republishingTheSameRequestStaysSilent() {
        val request = request("request-A")
        publish(request)
        val updated = publish(request.copy(detail = "updated detail"))

        assertNotEquals(
            "同一条请求的更新要静默，否则每加一条都在响",
            0,
            updated.flags and Notification.FLAG_ONLY_ALERT_ONCE,
        )
    }

    private fun publish(request: AgentApprovalRequest, pendingTotal: Int = 1): Notification {
        AgentApprovalNotification.ensureChannel(context)
        AgentApprovalNotification.publish(context, request, pendingTotal)
        return context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
    }

    private fun request(id: String) = AgentApprovalRequest(
        id = id,
        runId = "run-$id",
        toolName = "terminal",
        category = AgentApprovalCategory.COMMAND,
        detail = "test command",
        createdAt = 1L,
    )

    private fun send(button: PendingIntent): Intent {
        button.send()
        return shadowOf(context).broadcastIntents.single { it.action == AgentApprovalNotification.ACTION_REPLY }
    }

    private fun assertReply(intent: Intent, requestId: String, allow: Boolean) {
        assertEquals(
            "A saved notification button must retain its original approval request",
            requestId,
            intent.getStringExtra(AgentApprovalNotification.EXTRA_REQUEST_ID),
        )
        assertEquals(allow, intent.getBooleanExtra(AgentApprovalNotification.EXTRA_ALLOW, !allow))
        assertEquals(AgentApprovalNotification.ACTION_REPLY, intent.action)
        assertEquals(ComponentName(context, AgentApprovalReplyReceiver::class.java), intent.component)
    }
}
