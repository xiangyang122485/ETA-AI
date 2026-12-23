package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentTaskCompletionNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    @Test
    fun theChannelIsHighImportanceSoTheResultCanPopUp() {
        AgentTaskCompletionNotification.ensureChannel(context)

        val channel = context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel("eta_task_done_v1")

        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    @Test
    fun onlyAppChatRunsNotifyAndOnlyWhileTheAppIsNotVisible() {
        assertTrue(AgentTaskCompletionNotification.shouldNotify(request("c1"), uiVisible = false))
        assertFalse("对话流看得见时结果已经在那儿了", AgentTaskCompletionNotification.shouldNotify(request("c1"), uiVisible = true))
        assertFalse("定时任务有自己的结果通知", AgentTaskCompletionNotification.shouldNotify(request("c1", source = null), uiVisible = false))
        assertFalse("语音助手有自己的结果出口", AgentTaskCompletionNotification.shouldNotify(request("c1", source = "eta_voice"), uiVisible = false))
        assertFalse(AgentTaskCompletionNotification.shouldNotify(request("  "), uiVisible = false))
    }

    @Test
    fun successCarriesTheAnswerSummaryAndOpensThatConversation() {
        AgentTaskCompletionNotification.show(
            context,
            request("conv-9"),
            result(ok = true, content = "整理完了\n共 3 步", error = null),
        )

        val notification = active().single().notification
        assertEquals(
            "Task finished",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(
            "整理完了 共 3 步",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(ComponentName(context, MainActivity::class.java), intent.component)
        assertEquals(MainActivity.ACTION_OPEN_CONVERSATION_ID, intent.action)
        assertEquals("conv-9", intent.getStringExtra(MainActivity.EXTRA_CONVERSATION_ID))
        assertTrue(notification.contentIntent.isImmutable)
        // 结果上岛：常驻 + 30 秒后由系统收回，不再依赖点击自取消。
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(30_000L, notification.timeoutAfter)
        assertEquals(
            Notification.ProgressStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertEquals(
            context.getString(R.string.agent_task_done_chip),
            notification.extras.getString("android.shortCriticalText"),
        )
    }

    @Test
    fun failureNamesTheReasonAndKeepsTheRunOutcomeHonest() {
        AgentTaskCompletionNotification.show(
            context,
            request("conv-9"),
            result(ok = false, content = "", error = "模型连接超时"),
        )

        val notification = active().single().notification
        assertEquals(
            "Task failed",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals("模型连接超时", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun emptyOutcomeFallsBackToTheGenericBody() {
        AgentTaskCompletionNotification.show(context, request("c1"), result(ok = true, content = "  ", error = null))
        assertEquals(
            "The run finished. Open Eta to see the result.",
            active().single().notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    @Test
    fun aRunTheUserStoppedDoesNotRaiseANotification() {
        AgentTaskCompletionNotification.show(
            context,
            request("c1"),
            result(ok = false, content = "", error = "已停止"),
        )

        assertTrue(active().isEmpty())
    }

    @Test
    fun repeatingAChatReplacesItsOwnNotification() {
        AgentTaskCompletionNotification.show(context, request("c1"), result(true, "第一轮", null))
        AgentTaskCompletionNotification.show(context, request("c1"), result(true, "第二轮", null))

        assertEquals(1, active().size)
        assertEquals(
            "第二轮",
            active().single().notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    private fun active() =
        context.getSystemService(NotificationManager::class.java).activeNotifications

    private fun request(payload: String, source: String? = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) =
        AgentRuntimeWire.RunRequest(
            runId = "run-1",
            prompt = "整理一下文件",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "key",
                model = "model",
                systemPrompt = "",
            ),
            images = emptyList(),
            handoff = source?.let { AgentRuntimeWire.EntryHandoff(id = "run-1", source = it, payload = payload) },
        )

    private fun result(ok: Boolean, content: String, error: String?) =
        AgentRuntimeWire.RunResult(runId = "run-1", ok = ok, content = content, error = error)
}
