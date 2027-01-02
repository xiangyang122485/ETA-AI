package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentExecutionServiceTest {
    @Test
    @Config(sdk = [34, 36])
    fun agentRunPromotionEndsWhileTerminalSessionRemains() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:terminal-session"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.Reasoning, activeRunCount = 1)
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val notification = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertEquals(Build.VERSION.SDK_INT >= 36, notification.extras.getBoolean("android.requestPromotedOngoing"))
            if (Build.VERSION.SDK_INT >= 36) {
                assertEquals(Notification.ProgressStyle::class.java.name, notification.extras.getString(Notification.EXTRA_TEMPLATE))
                assertEquals(context.getString(R.string.overlay_reasoning), notification.extras.getString("android.shortCriticalText"))
                assertEquals(
                    context.getString(R.string.overlay_reasoning),
                    notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
                )
                assertNull(notification.getLargeIcon())
            }

            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 0)
            shadowOf(Looper.getMainLooper()).idle()
            val remaining = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
            assertFalse(remaining.extras.getBoolean("android.requestPromotedOngoing"))
            assertFalse(remaining.extras.containsKey("android.shortCriticalText"))
            assertNull(remaining.getLargeIcon())
            assertTrue(remaining.flags and Notification.FLAG_ONGOING_EVENT != 0)
        } finally {
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [36])
    fun capsuleFollowsTheActualTaskState() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:state-text"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            fun notification(): Notification =
                context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification

            AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.RunningTool("tap"), activeRunCount = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(context.getString(R.string.tool_tap), notification().extras.getString("android.shortCriticalText"))

            AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.Paused, activeRunCount = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(context.getString(R.string.overlay_paused), notification().extras.getString("android.shortCriticalText"))

            AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.ResultReady, activeRunCount = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(context.getString(R.string.execution_chip_done), notification().extras.getString("android.shortCriticalText"))
        } finally {
            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 0)
            shadowOf(Looper.getMainLooper()).idle()
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    fun everyStartRequestRenewsTheForegroundObligation() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:fgs-renew"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val service = controller.get()
            assertNotNull(shadowOf(service).lastForegroundNotification)
            // 真实系统对每次 startForegroundService 单独计时；用清空通知模拟上一笔义务已被消费。
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            assertNull(shadowOf(service).lastForegroundNotification)
            service.onStartCommand(Intent(), 0, 2)
            assertNotNull(shadowOf(service).lastForegroundNotification)
        } finally {
            AgentExecutionService.release(leaseId)
            controller.destroy()
        }
    }

    @Test
    fun foregroundExecutionUsesOnlyServiceTypesSupportedByThePlatform() {
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val service = controller.get()
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                service.foregroundServiceType,
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [36])
    fun liveUpdateUsesMinimalProgressWithChronometerAndTargetConversationIntent() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:title-run"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateRunStatus(
            context = context,
            status = AgentOverlayStatus.RunningTool("tap_element"),
            activeRunCount = 1,
            conversationId = "conv-42",
            taskTitle = MODEL_TITLE,
        )
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val notification = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertNull(notification.extras.getString(Notification.EXTRA_TEMPLATE))
            assertLiveUpdateEligible(notification)
            assertEquals(MODEL_TITLE, notification.title())
            val expectedText = context.getString(R.string.tool_tap_element)
            assertEquals(expectedText, notification.text())
            assertNull(notification.getLargeIcon())
            // 不启用 Chronometer，避免 ColorOS 流体云用计时器独占正文槽位导致动作文案消失。
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
            assertEquals(context.getString(R.string.execution_chip_running), notification.extras.getString("android.shortCriticalText"))
            assertTrue(notification.actions.isNullOrEmpty())
            assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
            val publicVersion = requireNotNull(notification.publicVersion)
            assertEquals(MODEL_TITLE, publicVersion.title())
            assertEquals(expectedText, publicVersion.text())
            val launchIntent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(MainActivity.ACTION_OPEN_CONVERSATION_ID, launchIntent.action)
            assertEquals("conv-42", launchIntent.getStringExtra(MainActivity.EXTRA_CONVERSATION_ID))

            // GUI 悬浮胶囊与原子岛是两个位置，状态刷新不能撤销 Live Update 提升。
            AgentExecutionService.updateRunStatus(
                context = context,
                status = AgentOverlayStatus.RunningTool("tap_element"),
                activeRunCount = 1,
                conversationId = "conv-42",
                taskTitle = MODEL_TITLE,
                suppressLiveUpdate = true,
            )
            shadowOf(Looper.getMainLooper()).idle()
            val demoted = activeNotification(context)
            assertFalse(demoted.extras.getBoolean("android.requestPromotedOngoing"))
            assertNull(demoted.extras.getString("android.shortCriticalText"))
            assertEquals(MODEL_TITLE, demoted.title())
            assertTrue(demoted.flags and Notification.FLAG_ONGOING_EVENT != 0)
        } finally {
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [36])
    fun lockScreenKeepsModelTitleAndRedactsBackgroundCommandText() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:lock-screen"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateRunStatus(
            context = context,
            status = AgentOverlayStatus.RunningTool("web_search"),
            activeRunCount = 1,
            taskTitle = MODEL_TITLE,
        )
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            val lockedRun = activeNotification(context)
            assertEquals(MODEL_TITLE, lockedRun.title())
            assertEquals(context.getString(R.string.tool_web_search), lockedRun.text())
            assertLiveUpdateEligible(lockedRun)

            // 切回仅后台命令的普通通知时，息屏态仍隐藏原始命令文本，解锁后恢复。
            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 0)
            AgentExecutionService.updateBackgroundCommands(listOf("logcat -f /data/local/tmp/eta/test.log"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(context.getString(R.string.execution_bg_cmd_open_hint), activeNotification(context).text())

            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("logcat -f /data/local/tmp/eta/test.log", activeNotification(context).text())
        } finally {
            AgentExecutionService.updateBackgroundCommands(emptyList())
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [36])
    fun multipleRunsUseTaskCountAsTitle() {
        val context = RuntimeEnvironment.getApplication()
        val content = ExecutionNotificationContent.of(context.resources, AgentOverlayStatus.GeneratingAnswer, 3, MODEL_TITLE)
        assertEquals(context.resources.getQuantityString(R.plurals.execution_title_tasks, 3, 3), content.title)
        assertEquals(content.title, content.publicTitle)
        assertEquals(context.getString(R.string.overlay_generating_answer), content.text)
        assertEquals(context.getString(R.string.execution_chip_answering), content.chipText)
    }

    @Test
    fun modelLabelPrefersDisplayNameAndStripsProviderPrefix() {
        assertEquals("Hy4 Flash", executionModelLabel("Hy4 Flash", "google/hy4-flash"))
        assertEquals("gemini-2.5-flash", executionModelLabel("  ", "models/gemini-2.5-flash"))
        assertEquals("", executionModelLabel("", "  "))
    }

    @Test
    fun taskSummaryUsesFirstLineCollapsedAndTruncatedByCodePoint() {
        assertEquals("", executionTaskSummary(" \n\t "))
        assertEquals("帮我 订票", executionTaskSummary("\n  帮我\t  订票 \n第二行细节"))
        val long = "😀".repeat(60)
        val summary = executionTaskSummary(long)
        assertEquals("😀".repeat(48) + "…", summary)
    }

    /**
     * 逐项核对 Android 16 Live Update 的结构条件；Robolectric 的 aconfig 默认值会让
     * `hasPromotableCharacteristics()` 走旧规格分支，不能代表真实设备。
     */
    private fun assertLiveUpdateEligible(notification: Notification) {
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse(notification.title().isNullOrBlank())
        assertFalse(notification.text().isNullOrBlank())
        assertNull(notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_COLORIZED))
        assertTrue(notification.flags and Notification.FLAG_GROUP_SUMMARY == 0)
        assertNull(notification.contentView)
        assertNull(notification.bigContentView)
    }

    @Test
    @Config(sdk = [36])
    fun backgroundCommandsDescribeThemselvesAndOpenTheTerminal() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:background-commands"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateBackgroundCommands(listOf("抓取系统日志", "logcat -b all\n-f /data/local/tmp/eta/test.log"))
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val notification = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertEquals(context.resources.getQuantityString(R.plurals.execution_bg_cmd_running, 2, 2), notification.title())
            assertEquals("抓取系统日志 · logcat -b all", notification.text())
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
            assertEquals(MainActivity.ACTION_OPEN_TERMINAL, shadowOf(notification.contentIntent).savedIntent.action)
            assertEquals(
                listOf(context.getString(R.string.execution_action_open), context.getString(R.string.execution_action_stop)),
                notification.actions.map { it.title.toString() },
            )
            shadowOf(Looper.getMainLooper()).idle()
            val refreshed = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
            assertTrue(refreshed.extras.getBoolean("android.requestPromotedOngoing"))
            assertTrue(refreshed.extras.containsKey("android.shortCriticalText"))
            assertTrue(refreshed.flags and Notification.FLAG_ONGOING_EVENT != 0)
        } finally {
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    private fun activeNotification(context: Application): Notification =
        context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private companion object {
        const val MODEL_TITLE = "Hy4 Flash"
    }
}
