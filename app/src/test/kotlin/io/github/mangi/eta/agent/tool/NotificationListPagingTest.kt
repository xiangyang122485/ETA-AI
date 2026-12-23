package io.github.mangi.eta.agent.tool

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.data.repository.NotificationHistoryRepository
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * #136：通知这两条列表（7 天历史、当前通知栏）过去只报 `truncated`（监听版连它都没有），
 * 却没有续读口子——模型要 `limit` 之外的内容时翻不了页，只能断言"一共就这些"。
 *
 * 这里把四件事钉在返回的那份 JSON 上：offset 真被实现读到（第二页是下一批、不是重放）、
 * 翻完真的没有 `next_offset`、越界页是空页而不是报错、非法 offset 在挑支路之前就被拒。
 * `recent_notifications` 的两条支路（特权通道 / 通知监听）各跑一遍；并在 36/37 两档上核对
 * 17 那条"读不到≠没收到"的提示没有因为翻页改道而丢掉——包括**空页**也要带。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37])
class NotificationListPagingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val sdk: Int get() = android.os.Build.VERSION.SDK_INT

    private var executor: BoundedRootCommandExecutor? = null

    @Before
    fun setUp() {
        context.deleteDatabase(NotificationHistoryRepository.DATABASE_NAME)
    }

    @After
    fun tearDown() {
        executor?.close()
        executor = null
        context.deleteDatabase(NotificationHistoryRepository.DATABASE_NAME)
    }

    // ---------------------------------------------------------------- search_notification_history

    @Test
    fun searchNotificationHistoryWalksPagesWithItsOwnCursor() {
        grantNotificationAccess()
        NotificationHistoryRepository(context).run {
            repeat(3) { index ->
                record(
                    "history-$index",
                    "com.example.synthetic",
                    "历史标题 $index",
                    null,
                    null,
                    System.currentTimeMillis() - index * 1_000L,
                )
            }
        }
        val tools = AgentPersonalContextTools(context)

        val first = execute(tools, "search_notification_history", JSONObject().put("limit", 2))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertTrue("还有一条没给，就必须报 has_more：$first", first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals(setOf("历史标题 0", "历史标题 1"), titles(first))

        val second =
            execute(
                tools,
                "search_notification_history",
                JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")),
            )
        assertEquals(1, second.getInt("count"))
        assertEquals(2, second.getInt("offset"))
        assertFalse(second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))
        assertEquals(setOf("历史标题 0", "历史标题 1", "历史标题 2"), titles(first) + titles(second))
        listOf(first, second).forEach(::assertNotice)
    }

    @Test
    fun searchNotificationHistoryRejectsOffsetsThatWouldInventAPage() {
        grantNotificationAccess()
        val tools = AgentPersonalContextTools(context)

        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result =
                JSONObject(
                    requireNotNull(
                        tools.execute("search_notification_history", JSONObject().put("offset", bad)),
                    ).content,
                )
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
            assertTrue("拒绝语要告诉模型怎么接着翻：$result", result.getString("message").contains("offset"))
        }
    }

    // ---------------------------------------------------------------- recent_notifications（通知监听支路）

    @Test
    fun recentNotificationsListenerPagesAndKeepsTheSeventeenNotice() {
        val serviceController = connectNotificationListener()
        try {
            val service = serviceController.get()
            listOf("监听通知一", "监听通知二", "监听通知三").forEachIndexed { index, title ->
                shadowOf(service).addActiveNotification(
                    "com.example.listener",
                    index + 1,
                    Notification.Builder(context, "test").setContentTitle(title).build(),
                )
            }
            val tools = deviceTools(rootlessExecutor(), rootAvailable = false)

            val first = execute(tools, "recent_notifications", JSONObject().put("limit", 2))
            assertEquals("notification_listener", first.getString("source"))
            assertEquals(2, first.getInt("count"))
            assertEquals("total 是过滤后总数，翻页时不能跟着这一页缩水：$first", 3, first.getInt("total"))
            assertTrue(first.getBoolean("has_more"))
            assertEquals(2, first.getInt("next_offset"))

            val second = execute(tools, "recent_notifications", JSONObject().put("limit", 2).put("offset", 2))
            assertEquals(1, second.getInt("count"))
            assertFalse(second.getBoolean("has_more"))
            assertFalse(second.has("next_offset"))
            assertEquals(setOf("监听通知一", "监听通知二", "监听通知三"), titles(first) + titles(second))

            val past = execute(tools, "recent_notifications", JSONObject().put("offset", 5))
            assertEquals(0, past.getInt("count"))
            assertFalse(past.getBoolean("has_more"))

            // 17 的提示不许挂在"结果为空"上：空页、非空格都要有。
            listOf(first, second, past).forEach(::assertNotice)
        } finally {
            serviceController.destroy()
        }
    }

    // ---------------------------------------------------------------- recent_notifications（特权通道支路）

    @Test
    fun recentNotificationsPrivilegedBranchPagesAndKeepsTheSeventeenNotice() {
        val keys =
            listOf(
                "0|com.example.one|1|null|10101",
                "0|com.example.two|2|null|10102",
                "0|com.example.three|3|null|10103",
            )
        val canned =
            listOf("cmd notification list" to keys.joinToString("\n") + "\n") +
                keys.mapIndexed { index, key -> key to notificationRecord(key, 248157 + index) }
        val root =
            BoundedRootCommandExecutor(
                NoOpLogger,
                rootAvailable = { true },
                channel = CannedChannel(canned),
            )
        executor = root
        val tools = deviceTools(root, rootAvailable = true)

        val first = execute(tools, "recent_notifications", JSONObject().put("limit", 2))
        assertEquals(2, first.getInt("count"))
        assertEquals(3, first.getInt("total"))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals(listOf("验证码 248157", "验证码 248158"), titlesInOrder(first))

        val second = execute(tools, "recent_notifications", JSONObject().put("limit", 2).put("offset", 2))
        assertEquals(1, second.getInt("count"))
        assertFalse(second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))
        assertEquals(listOf("验证码 248159"), titlesInOrder(second))

        listOf(first, second).forEach(::assertNotice)
    }

    @Test
    fun recentNotificationsRejectsUnusableOffsetsBeforeChoosingABranch() {
        val tools = deviceTools(rootlessExecutor(), rootAvailable = false)

        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result =
                JSONObject(
                    requireNotNull(tools.execute("recent_notifications", JSONObject().put("offset", bad))).content,
                )
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
        }
    }

    // ---------------------------------------------------------------- 装配

    private fun grantNotificationAccess() {
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .setNotificationListenerAccessGranted(
                ComponentName(context, AgentNotificationHistoryService::class.java),
                true,
            )
    }

    private fun connectNotificationListener(): org.robolectric.android.controller.ServiceController<AgentNotificationHistoryService> {
        grantNotificationAccess()
        val controller = Robolectric.buildService(AgentNotificationHistoryService::class.java).create()
        controller.get().onListenerConnected()
        return controller
    }

    private fun deviceTools(root: BoundedRootCommandExecutor, rootAvailable: Boolean) =
        AgentStructuredDeviceTools(
            context = context,
            logger = NoOpLogger,
            root = root,
            rootAvailable = { rootAvailable },
            colorOs = { false },
        )

    private fun rootlessExecutor(): BoundedRootCommandExecutor =
        BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { false }).also { executor = it }

    private fun execute(tools: AgentPersonalContextTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content).also {
            assertTrue("档位 $sdk 的 $name 没有成功返回：$it", it.optBoolean("ok"))
        }

    private fun execute(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content).also {
            assertTrue("档位 $sdk 的 $name 没有成功返回：$it", it.optBoolean("ok"))
        }

    private fun titles(json: JSONObject): Set<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("title") }
            .toSet()

    private fun titlesInOrder(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("title") }

    private fun assertNotice(json: JSONObject) {
        if (sdk >= 37) {
            assertTrue("17 上这份 JSON 没有 notice：$json", json.has("notice"))
            assertTrue("提示里不再讲延迟量级：$json", json.optString("notice").contains("3 小时"))
        } else {
            assertFalse("36 上不该讲 17 的系统行为：$json", json.has("notice"))
        }
    }

    private fun notificationRecord(key: String, code: Int) =
        """
        NotificationRecord($key): pkg=com.example.notification
            id=1 channelId=test
            android.title=Msg (验证码 $code)
            android.text=Str (您的验证码是 $code)
        """.trimIndent() + "\n"

    private class CannedChannel(private val canned: List<Pair<String, String>>) : PrivilegedCommandChannel {
        override val name: String get() = "canned"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            val hit = canned.firstOrNull { (needle, _) -> needle in command }
                ?: throw AssertionError("探针没有为这条命令准备输出：$command")
            return BoundedRootCommandExecutor.Result(0, hit.second, "", false, false)
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
