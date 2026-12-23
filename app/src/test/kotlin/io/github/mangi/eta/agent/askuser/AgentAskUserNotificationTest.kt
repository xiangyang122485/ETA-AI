package io.github.mangi.eta.agent.askuser

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import io.github.mangi.eta.ui.MainActivity
import org.junit.Assert.assertEquals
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
class AgentAskUserNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        AgentAskUserNotification.ensureChannel(context)
        AgentAskUserNotification.publish(context, null)
    }

    @Test
    fun theChannelIsHighImportanceSoTheQuestionCanPopUp() {
        val channel = context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel("eta_ask_user_v1")

        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    @Test
    fun theNotificationCarriesTheQuestionAndOpensTheApp() {
        AgentAskUserNotification.publish(context, request(multi = false))

        val notification = active().single().notification
        assertEquals(
            "Eta is waiting for your answer",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(
            "用哪个分支？",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertTrue("问题必须一直挂着直到被答复", notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(
            ComponentName(context, MainActivity::class.java),
            shadowOf(notification.contentIntent).savedIntent.component,
        )
        assertTrue(notification.contentIntent.isImmutable)
    }

    @Test
    fun aMultiSelectQuestionAndExtraPendingQuestionsAreNamed() {
        AgentAskUserNotification.publish(context, request(multi = true), pendingTotal = 2)

        val notification = active().single().notification
        assertEquals(
            "Eta is waiting for your choices",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("1 more questions waiting"))
        assertEquals(
            Notification.ProgressStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
    }

    @Test
    fun aCardWithSeveralQuestionsListsAllOfThem() {
        AgentAskUserNotification.publish(context, request(multi = false, secondQuestion = "要备份吗？"))

        val notification = active().single().notification
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("用哪个分支？"))
        assertTrue(text, text.contains("要备份吗？"))
    }

    @Test
    fun answeringTheLastQuestionClearsTheNotification() {
        AgentAskUserNotification.publish(context, request(multi = false))
        assertEquals(1, active().size)

        AgentAskUserNotification.publish(context, null)
        assertTrue(active().isEmpty())
    }

    private fun active() =
        context.getSystemService(NotificationManager::class.java).activeNotifications

    private fun request(multi: Boolean, secondQuestion: String? = null) = AgentAskUserRequest(
        id = "q1",
        runId = "r1",
        questions = listOfNotNull(
            AgentAskUserQuestion(
                question = "用哪个分支？",
                options = listOf(
                    AgentAskUserOption("main", "稳定"),
                    AgentAskUserOption("dev", ""),
                ),
                multiSelect = multi,
            ),
            secondQuestion?.let {
                AgentAskUserQuestion(
                    question = it,
                    options = listOf(AgentAskUserOption("要", ""), AgentAskUserOption("不要", "")),
                    multiSelect = false,
                )
            },
        ),
        createdAt = 1L,
    )
}
