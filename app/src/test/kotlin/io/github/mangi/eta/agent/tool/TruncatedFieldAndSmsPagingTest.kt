package io.github.mangi.eta.agent.tool

import android.app.Notification
import android.content.ComponentName
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.agent.phone.NativePersonalQueries
import io.github.mangi.eta.agent.phone.PhoneProviderAccess
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * #137：三种"内容被截了却不说截在哪儿"的出口。
 *
 * 1. `search_messages` 等 provider 查询把单元格截到 1500 字，只回一个 `truncated=true`——
 *    模型知道"某处被截"，却不知道是哪一列，容易把被截断的正文当成完整内容。
 * 2. 通知监听支路把 title/text/sub_text 截到 8000 字，同样不说哪一项。
 * 3. `read_sms_code` 原来固定只回 10 条，第 11 条起**静默消失**，连 `has_more` 都没有。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TruncatedFieldAndSmsPagingTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private var executor: BoundedRootCommandExecutor? = null

    // ---------------------------------------------------------------- provider 单元格

    @Test
    fun searchMessagesNamesTheClippedColumn() {
        val cursor = MatrixCursor(SMS_COLUMNS)
        cursor.addRow(arrayOf("1", "1", "10690012345", "您的验证码是 248157。" + "补".repeat(1_600), "1700000000000", "1", "0"))

        val result = NativePersonalQueries(FakeProvider(cursor), 0).execute("search_messages", JSONObject())

        assertEquals(1, result.getInt("count"))
        assertTrue("截了内容就必须报 truncated：$result", result.getBoolean("truncated"))
        val items = result.getJSONArray("items")
        assertEquals("被截的正文长度不对：$result", 1_500, items.getJSONObject(0).getString("body").length)
        assertEquals(
            "必须点名是哪一列被截：$result",
            listOf("body"),
            (0 until result.getJSONArray("truncated_fields").length())
                .map { result.getJSONArray("truncated_fields").getString(it) },
        )
    }

    @Test
    fun searchMessagesLeavesTheFieldListEmptyWhenNothingWasClipped() {
        val cursor = MatrixCursor(SMS_COLUMNS)
        cursor.addRow(arrayOf("1", "1", "10690012345", "您的验证码是 248157", "1700000000000", "1", "0"))

        val result = NativePersonalQueries(FakeProvider(cursor), 0).execute("search_messages", JSONObject())

        assertEquals(1, result.getInt("count"))
        assertFalse("没截内容不该报 truncated：$result", result.getBoolean("truncated"))
        assertEquals("没截内容时名单必须是空的：$result", 0, result.getJSONArray("truncated_fields").length())
    }

    // ---------------------------------------------------------------- 通知监听支路

    @Test
    fun listenerNotificationsNameTheClippedExtras() {
        val serviceController = connectNotificationListener()
        try {
            val service = serviceController.get()
            // Builder 的 setContentTitle 会被平台的 safeCharSequence 截到 1024 字（AOSP 行为），
            // 走不到 8000 这一档；只有直接往 extras 写长文本的通知（第三方 App 可以这样做）
            // 才会带着超长字段进到监听服务里。
            val posted =
                Notification.Builder(context, "test")
                    .setContentText("正文")
                    .build()
            posted.extras.putCharSequence(Notification.EXTRA_TITLE, "标".repeat(8_100))
            assertEquals(
                "夹具本身就没造出超长标题，这条用例等于没跑",
                8_100,
                posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.length,
            )
            shadowOf(service).addActiveNotification("com.example.long", 1, posted)
            val tools = deviceTools()

            val result = execute(tools, "recent_notifications", JSONObject().put("limit", 5))

            assertEquals(1, result.getInt("count"))
            assertFalse("只有一条，没有下一页：$result", result.getBoolean("has_more"))
            assertTrue("字段被截了也要报 truncated：$result", result.getBoolean("truncated"))
            assertEquals(
                "必须点名哪一项被截：$result",
                listOf("title"),
                (0 until result.getJSONArray("truncated_fields").length())
                    .map { result.getJSONArray("truncated_fields").getString(it) },
            )
            assertEquals(
                "被截后的 title 长度不对：$result",
                8_000,
                result.getJSONArray("items").getJSONObject(0).getString("title").length,
            )
            assertEquals("正文没超限，不该被动过", "正文", result.getJSONArray("items").getJSONObject(0).getString("text"))
        } finally {
            serviceController.destroy()
        }
    }

    // ---------------------------------------------------------------- read_sms_code

    @Test
    fun readSmsCodePagesInsteadOfSilentlyDroppingPastTen() {
        val now = System.currentTimeMillis()
        val codes = (0 until 12).map { 248157 + it }
        val tools = deviceTools(
            "content query --uri content://sms/inbox" to
                codes
                    .mapIndexed { index, code ->
                        "Row: $index address=10690012345, body=您的验证码是 $code，5 分钟内有效, date=${now - index * 1_000L}"
                    }
                    .joinToString("\n") + "\n",
        )

        val first = execute(tools, "read_sms_code", JSONObject())
        assertEquals("默认一页 10 条：$first", 10, first.getInt("count"))
        assertEquals("total 是被窗口筛过的总数：$first", 12, first.getInt("total"))
        assertEquals(10, first.getInt("window_minutes"))
        assertTrue("第 11 条起过去是静默丢掉的，现在必须能续读：$first", first.getBoolean("has_more"))
        assertEquals(10, first.getInt("next_offset"))

        val second = execute(tools, "read_sms_code", JSONObject().put("offset", first.getInt("next_offset")))
        assertEquals(2, second.getInt("count"))
        assertEquals(12, second.getInt("total"))
        assertFalse(second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))

        val union = codes(first) + codes(second)
        assertEquals("翻页出现重复或丢条：$union", 12, union.toSet().size)
        assertEquals("翻页拿到的验证码集合不对：$union", codes.map(Int::toString).toSet(), union.toSet())
    }

    @Test
    fun readSmsCodeRespectsLimitAndShowsPastTheEndAsAnEmptyPage() {
        val now = System.currentTimeMillis()
        val tools = deviceTools(
            "content query --uri content://sms/inbox" to
                (0 until 3)
                    .map { index ->
                        "Row: $index address=10086, body=您的验证码是 ${300000 + index}, date=${now - index * 1_000L}"
                    }
                    .joinToString("\n") + "\n",
        )

        val two = execute(tools, "read_sms_code", JSONObject().put("limit", 2))
        assertEquals(2, two.getInt("count"))
        assertEquals(3, two.getInt("total"))
        assertTrue(two.getBoolean("has_more"))

        val past = execute(tools, "read_sms_code", JSONObject().put("offset", 10))
        assertEquals(0, past.getInt("count"))
        assertEquals(3, past.getInt("total"))
        assertFalse(past.getBoolean("has_more"))
        assertFalse(past.has("next_offset"))
    }

    @Test
    fun readSmsCodeRejectsUnusableOffsetsBeforeRunningAnyCommand() {
        // 通道里没有准备任何输出：只要它真的去执行命令，CannedChannel 就会抛出来。
        val tools = deviceTools()

        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result = call(tools, "read_sms_code", JSONObject().put("offset", bad))
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
        }
    }

    // ---------------------------------------------------------------- 组装

    private fun connectNotificationListener():
        org.robolectric.android.controller.ServiceController<AgentNotificationHistoryService> {
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
            .setNotificationListenerAccessGranted(
                ComponentName(context, AgentNotificationHistoryService::class.java),
                true,
            )
        val controller = Robolectric.buildService(AgentNotificationHistoryService::class.java).create()
        controller.get().onListenerConnected()
        return controller
    }

    private fun deviceTools(vararg canned: Pair<String, String>): AgentStructuredDeviceTools {
        val root =
            BoundedRootCommandExecutor(
                NoOpLogger,
                rootAvailable = { false },
                channel = CannedChannel(canned.toList()),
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

    private fun execute(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        call(tools, name, args).also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content)

    private fun codes(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("code") }

    private class FakeProvider(private val cursor: Cursor) : PhoneProviderAccess {
        override val callerPackage: String get() = "io.github.mangi.eta.test"

        override fun query(uri: Uri, columns: Array<String>, selection: String?, args: Array<String>?, sort: String?): Cursor = cursor

        override fun insert(uri: Uri, values: android.content.ContentValues): Uri? = null

        override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

        override fun call(uri: Uri, method: String, arg: String?, extras: android.os.Bundle): android.os.Bundle? = null

        override fun applyBatch(
            authority: String,
            operations: ArrayList<android.content.ContentProviderOperation>,
        ): Array<android.content.ContentProviderResult> = emptyArray()
    }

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

    private companion object {
        val SMS_COLUMNS = arrayOf("_id", "thread_id", "address", "body", "date", "type", "read")
    }
}
