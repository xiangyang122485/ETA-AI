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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * #141：聊天图列表把候选截在 120 条、`truncated` 是猜的，订单通知那一路连 offset 都没有——
 * 都是"模型拿不到下一批，只能断言就这些"。
 *
 * 这里钉四件事：聊天图按修改时间在**全部缓存文件**上翻页（第二页不是重放、翻到底没有 `next_offset`）、
 * 带关键词时分页仍然推进（游标落在原始文件流上，一页匹配少不等于后面没有）、
 * 订单通知的游标落在**已扫描的通知条数**上（只挑订单，但不跳过夹在中间的订单）、
 * 非法参数在任何一次 shell/数据库动作之前就被拒。
 *
 * 夹具全部是合成文件名与合成通知文案，不读真机上的聊天记录。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatImageAndOrderPagingTest {
    private val context get() = RuntimeEnvironment.getApplication()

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

    // ---------------------------------------------------------------- 聊天图

    @Test
    fun qqChatImagesWalkEveryFileExactlyOnce() {
        val channel = SedWindowChannel(qqRows("a1", "a2", "a3", "a4", "a5"))
        val tools = deviceTools(channel)

        val first = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2))
        assertEquals(listOf("a1.jpg", "a2.jpg"), names(first))
        assertEquals(0, first.getInt("offset"))
        assertTrue("还有三条没给，必须报 has_more：$first", first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))

        val second = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")))
        assertEquals(listOf("a3.jpg", "a4.jpg"), names(second))
        assertEquals(2, second.getInt("offset"))
        assertTrue(second.getBoolean("has_more"))
        assertEquals(4, second.getInt("next_offset"))

        val third = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2).put("offset", 4))
        assertEquals(listOf("a5.jpg"), names(third))
        assertFalse("翻到底就不该再报还有更多：$third", third.getBoolean("has_more"))
        assertFalse("翻到底就不该再给游标：$third", third.has("next_offset"))

        val past = execute(tools, "search_qq_chat_images", JSONObject().put("offset", 9))
        assertEquals(0, past.getInt("count"))
        assertFalse(past.getBoolean("has_more"))
        assertFalse(past.has("next_offset"))

        val union = names(first) + names(second) + names(third)
        assertEquals("翻页出现重复或漏条：$union", 5, union.toSet().size)
    }

    @Test
    fun chatImageKeywordFiltersInsideThePageWithoutStallingTheCursor() {
        val channel = SedWindowChannel(qqRows("x1", "cat2", "x3", "x4", "cat5"))
        val tools = deviceTools(channel)

        val first = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2).put("query", "cat"))
        assertEquals("这一页只有 cat2 命中：$first", listOf("cat2.jpg"), names(first))
        assertTrue("游标落在原始文件流上，后面还有：$first", first.getBoolean("has_more"))
        assertEquals("跳过的条数是文件条数，不是命中条数", 2, first.getInt("next_offset"))
        assertTrue("带关键词时要说清 query 只筛当前页：$first", first.optString("notice").contains("query"))

        val second = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2).put("offset", 2).put("query", "cat"))
        assertEquals("这一页没有命中，但后面还有 cat5：$second", 0, second.getInt("count"))
        assertTrue(second.getBoolean("has_more"))
        assertEquals(4, second.getInt("next_offset"))

        val third = execute(tools, "search_qq_chat_images", JSONObject().put("limit", 2).put("offset", 4).put("query", "cat"))
        assertEquals(listOf("cat5.jpg"), names(third))
        assertFalse(third.getBoolean("has_more"))

        assertEquals(setOf("cat2.jpg", "cat5.jpg"), (names(first) + names(second) + names(third)).toSet())
    }

    @Test
    fun wechatChatImagesUseTheSameContract() {
        val rows =
            listOf("1700000002.000000|800|$WECHAT_DIRECTORY/image/w2.jpg", "1700000001.000000|700|$WECHAT_DIRECTORY/image/w1.jpg")
        val tools = deviceTools(SedWindowChannel(rows))

        val first = execute(tools, "search_wechat_chat_images", JSONObject().put("limit", 1))
        assertEquals(listOf("w2.jpg"), names(first))
        assertEquals("image", first.getJSONArray("items").getJSONObject(0).getString("kind"))
        assertTrue(first.getBoolean("has_more"))

        val second = execute(tools, "search_wechat_chat_images", JSONObject().put("limit", 1).put("offset", 1))
        assertEquals(listOf("w1.jpg"), names(second))
        assertFalse(second.getBoolean("has_more"))
    }

    @Test
    fun chatImagesRejectUnusablePagingBeforeRunningFind() {
        // 通道一被调用就抛：探针要证明这些参数根本没走到 find。
        val channel = ThinkingChannel()
        val tools = deviceTools(channel)

        listOf("search_qq_chat_images", "search_wechat_chat_images").forEach { name ->
            listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
                val result = call(tools, name, JSONObject().put("offset", bad))
                assertFalse("$name offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
                assertEquals("INVALID_ARGUMENT", result.getString("code"))
            }
            listOf<Any>(0, 31, "2").forEach { bad ->
                val result = call(tools, name, JSONObject().put("limit", bad))
                assertFalse("$name limit=$bad 被当成合法值了：$result", result.getBoolean("ok"))
                assertEquals("INVALID_ARGUMENT", result.getString("code"))
            }
        }
        assertEquals("参数错误不该先跑一遍 find", emptyList<String>(), channel.commands)
    }

    // ---------------------------------------------------------------- 订单通知

    @Test
    fun orderNotificationsPageOverTheRawStreamInsteadOfDroppingRows() {
        grantNotificationAccess()
        val repository = NotificationHistoryRepository(context)
        recordOrders(repository)

        val tools = deviceTools(SedWindowChannel(emptyList()))

        val first = execute(tools, "search_personal_orders", JSONObject().put("limit", 2))
        assertEquals("ADB_IDENTITY_REQUIRED", first.getJSONObject("system_memory").getString("code"))
        val firstNotifications = first.getJSONObject("notification_history")
        assertTrue("$firstNotifications", firstNotifications.getBoolean("ok"))
        assertEquals(listOf("外卖订单已送达", "快递已到驿站"), titles(firstNotifications))
        assertEquals("扫描位置要走过那条不匹配的通知：$firstNotifications", 3, firstNotifications.getInt("scanned"))
        assertEquals(3, firstNotifications.getInt("next_offset"))
        assertTrue(firstNotifications.getBoolean("has_more"))

        val second =
            execute(
                tools,
                "search_personal_orders",
                JSONObject().put("limit", 2).put("offset", firstNotifications.getInt("next_offset")),
            )
        val secondNotifications = second.getJSONObject("notification_history")
        assertEquals(listOf("车票出票成功"), titles(secondNotifications))
        assertEquals("这一页从第 3 条扫到流末尾：$secondNotifications", 3, secondNotifications.getInt("scanned"))
        assertFalse("通知流已经扫完，没填满也不能说后面还有：$secondNotifications", secondNotifications.getBoolean("has_more"))
        assertFalse("流到底就不该再给游标：$secondNotifications", secondNotifications.has("next_offset"))

        val past = execute(tools, "search_personal_orders", JSONObject().put("offset", 6))
        val pastNotifications = past.getJSONObject("notification_history")
        assertEquals(0, pastNotifications.getInt("count"))
        assertFalse(pastNotifications.getBoolean("has_more"))
        assertFalse(pastNotifications.has("next_offset"))

        val union = titles(firstNotifications) + titles(secondNotifications)
        assertEquals("订单被漏掉或重复：$union", setOf("外卖订单已送达", "快递已到驿站", "车票出票成功"), union.toSet())
    }

    @Test
    fun orderNotificationsWorkEvenWhenTheMemorySourceIsUnavailable() {
        grantNotificationAccess()
        recordOrders(NotificationHistoryRepository(context))
        val tools = deviceTools(SedWindowChannel(emptyList()))

        val result = execute(tools, "search_personal_orders", JSONObject().put("limit", 10))
        assertEquals("ADB_IDENTITY_REQUIRED", result.getJSONObject("system_memory").getString("code"))
        val notifications = result.getJSONObject("notification_history")
        assertTrue(notifications.getBoolean("ok"))
        assertEquals(3, notifications.getInt("count"))
        assertFalse(notifications.getBoolean("has_more"))
    }

    @Test
    fun searchPersonalOrdersRejectsUnusableArgumentsBeforeReadingAnySource() {
        // 未授予通知使用权：参数如果没先被拒，结果会是 NOTIFICATION_HISTORY_ACCESS_REQUIRED。
        val tools = deviceTools(SedWindowChannel(emptyList()))

        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result = call(tools, "search_personal_orders", JSONObject().put("offset", bad))
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
        }
        val badSort = call(tools, "search_personal_orders", JSONObject().put("sort", "sideways"))
        assertFalse(badSort.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", badSort.getString("code"))
    }

    @Test
    fun sortIsReportedAsNotAppliedToTheNotificationHalf() {
        grantNotificationAccess()
        recordOrders(NotificationHistoryRepository(context))
        val tools = deviceTools(SedWindowChannel(emptyList()))

        val result = execute(tools, "search_personal_orders", JSONObject().put("limit", 10).put("sort", "oldest"))
        val notifications = result.getJSONObject("notification_history")
        assertFalse("通知那一路固定按新到旧，不能装成按 oldest 排过：$notifications", notifications.getBoolean("sort_applied"))
        assertTrue("要说清 sort 只作用于 system_memory：$notifications", notifications.optString("notice").contains("sort"))
    }

    // ---------------------------------------------------------------- 装配

    private fun qqRows(vararg names: String): List<String> =
        names.mapIndexed { index, name -> "${1_700_000_000 - index}.000000|${1_000 + index}|$QQ_DIRECTORY/chatimg/2026/10/$name.jpg" }

    private fun recordOrders(repository: NotificationHistoryRepository) {
        val now = System.currentTimeMillis()
        listOf(
            "外卖订单已送达" to true,
            "周末去哪里玩" to false,
            "快递已到驿站" to true,
            "在吗" to false,
            "车票出票成功" to true,
            "晚安" to false,
        ).forEachIndexed { index, (title, _) ->
            repository.record(
                key = "synthetic-$index",
                packageName = "com.example.synthetic",
                title = title,
                text = null,
                subText = null,
                postedAt = now - index * 1_000L,
            )
        }
    }

    private fun grantNotificationAccess() {
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .setNotificationListenerAccessGranted(
                ComponentName(context, AgentNotificationHistoryService::class.java),
                true,
            )
    }

    private fun deviceTools(channel: PrivilegedCommandChannel): AgentStructuredDeviceTools {
        val root =
            BoundedRootCommandExecutor(
                NoOpLogger,
                rootAvailable = { false },
                channel = channel,
            )
        executor = root
        return AgentStructuredDeviceTools(
            context = context,
            logger = NoOpLogger,
            root = root,
            rootAvailable = { false },
            colorOs = { false },
        )
    }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content)

    private fun execute(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        call(tools, name, args).also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private fun names(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("name") }

    private fun titles(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("title") }

    /** 像真的 `find … | sort -rn | sed -n 'X,Yp'` 一样，只回这一段。 */
    private class SedWindowChannel(private val rows: List<String>) : PrivilegedCommandChannel {
        override val name: String get() = "sed-window"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            val range =
                Regex("""sed -n '(\d+),(\d+)p'""").find(command)
                    ?: throw AssertionError("命令里没有分页区间：$command")
            val first = range.groupValues[1].toInt()
            val last = range.groupValues[2].toInt()
            val slice = rows.drop(first - 1).take((last - first + 1).coerceAtLeast(0))
            return BoundedRootCommandExecutor.Result(
                0,
                slice.joinToString("\n").let { if (it.isEmpty()) it else "$it\n" },
                "",
                false,
                false,
            )
        }
    }

    private class ThinkingChannel : PrivilegedCommandChannel {
        val commands = mutableListOf<String>()
        override val name: String get() = "thinking"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            commands += command
            throw AssertionError("参数错误不该执行命令：$command")
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private companion object {
        const val QQ_DIRECTORY =
            "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic"
        const val WECHAT_DIRECTORY =
            "/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg"
    }
}
