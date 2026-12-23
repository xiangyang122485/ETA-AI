package io.github.mangi.eta.agent.evolution

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import io.github.mangi.eta.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentEvolutionNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetNotification() {
        AgentEvolutionNotification.ensureChannel(context)
        AgentEvolutionNotification.cancel(context)
    }

    @Test
    fun theChannelUsesHighImportanceSoItCanAppearAsAHeadsUp() {
        val channel = context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel("eta_evolution_suggestion_v2")

        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    @Test
    fun theNotificationNamesTheSuggestionAndCarriesItsSummary() {
        val notification = publish(suggestion("s1"))

        assertEquals(
            "Skill suggestion ready",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("日志排错流程"))
        assertTrue(text, text.contains("按顺序读取日志"))
        assertEquals(Notification.CATEGORY_RECOMMENDATION, notification.category)
        assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun aLongSuggestionLineIsTruncatedWithAnEllipsis() {
        val notification = publish(
            suggestion("s1").copy(
                name = "n".repeat(400),
                summary = "s".repeat(400),
            ),
        )

        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue("截断处要有省略号：${text.takeLast(20)}", text.endsWith("…"))
    }

    @Test
    fun tappingTheNotificationOpensTheSuggestionPage() {
        val notification = publish(suggestion("s1"))

        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_OPEN_EVOLUTION, intent.action)
        assertEquals("s1", intent.getStringExtra(AgentEvolutionNotification.EXTRA_SUGGESTION_ID))
        assertEquals(ComponentName(context, MainActivity::class.java), intent.component)
        assertTrue(notification.contentIntent.isImmutable)
    }

    @Test
    fun theDismissActionTargetsExactlyThisSuggestion() {
        val first = publish(suggestion("s1")).actions.single().actionIntent
        val second = publish(suggestion("s2")).actions.single().actionIntent

        val intent = shadowOf(first).savedIntent
        assertEquals(AgentEvolutionNotification.ACTION_DISMISS, intent.action)
        assertEquals(
            ComponentName(context, EvolutionSuggestionActionReceiver::class.java),
            intent.component,
        )
        assertNotEquals(
            "两条建议的通知按钮必须能分辨，否则后一条会覆盖前一条的答复目标",
            intent.data,
            shadowOf(second).savedIntent.data,
        )
        assertEquals("s1", intent.getStringExtra(AgentEvolutionNotification.EXTRA_SUGGESTION_ID))
        assertTrue(first.isImmutable)
    }

    @Test
    fun theNotificationActionReallyDismissesTheSuggestion() {
        val store = EvolutionRuntime.createSuggestionStore(context)
        val stored = store.remember(
            proposal = EvolutionSkillProposal(
                name = "日志排错流程",
                summary = "按顺序读取日志",
                whenToUse = "定位报错时",
                whyReusable = "只依赖日志读取",
                steps = listOf("读取日志", "筛选错误行", "写出建议"),
                evidenceRefs = listOf("run:r1/tool:read_file"),
                confidence = 0.8,
            ),
            review = EvolutionProposalReview(true, "每一步都有证据", "reusable_method", 0.86),
            evidenceRefs = listOf("run:r1/tool:read_file"),
            sourceRunId = "r1",
            conversationId = "c1",
            installedSkillKeys = emptySet(),
        ) as EvolutionSuggestionResult.Stored
        publish(stored.suggestion)

        val intent = shadowOf(activeNotifications().single().notification.actions.single().actionIntent)
            .savedIntent
        EvolutionSuggestionActionReceiver().onReceive(context, intent)

        assertEquals(
            EvolutionSuggestionStatus.Dismissed,
            EvolutionRuntime.createSuggestionStore(context).get(stored.suggestion.id)!!.status,
        )
        assertTrue(
            "忽略后通知应当收起，否则会一直留一张已经处理过的卡",
            activeNotifications().isEmpty(),
        )
    }

    @Test
    fun aForeignActionNeverDismissesAnything() {
        val store = EvolutionRuntime.createSuggestionStore(context)
        val stored = store.remember(
            proposal = EvolutionSkillProposal(
                name = "日志排错流程",
                summary = "按顺序读取日志",
                whenToUse = "定位报错时",
                whyReusable = "只依赖日志读取",
                steps = listOf("读取日志", "筛选错误行"),
                evidenceRefs = listOf("run:r1/tool:read_file"),
                confidence = 0.8,
            ),
            review = EvolutionProposalReview(true, "每一步都有证据", "reusable_method", 0.86),
            evidenceRefs = listOf("run:r1/tool:read_file"),
            sourceRunId = "r1",
            conversationId = "c1",
            installedSkillKeys = emptySet(),
        ) as EvolutionSuggestionResult.Stored

        EvolutionSuggestionActionReceiver().onReceive(
            context,
            android.content.Intent(AgentEvolutionNotification.ACTION_DISMISS)
                .putExtra(AgentEvolutionNotification.EXTRA_SUGGESTION_ID, stored.suggestion.id)
                .putExtra("unexpected", true)
                .apply { action = "other.action" },
        )

        assertFalse(store.pending().isEmpty())
    }

    private fun publish(suggestion: EvolutionSkillSuggestion): Notification {
        AgentEvolutionNotification.publish(context, suggestion)
        return activeNotifications().single().notification
    }

    private fun activeNotifications() =
        context.getSystemService(NotificationManager::class.java).activeNotifications

    private fun suggestion(id: String) = EvolutionSkillSuggestion(
        id = id,
        skillId = "log-triage",
        name = "日志排错流程",
        summary = "按顺序读取日志、定位报错并给出修复",
        whenToUse = "需要从应用日志里定位报错原因时",
        whyReusable = "只依赖日志读取与终端命令",
        steps = listOf("读取日志", "筛选错误行", "写出修复建议"),
        evidenceRefs = listOf("run:r1/tool:read_file"),
        sourceRunId = "r1",
        sourceConversationId = "c1",
        createdAtMillis = 1L,
        confidence = 0.82,
        reviewReason = "每一步都有成功证据",
    )
}
