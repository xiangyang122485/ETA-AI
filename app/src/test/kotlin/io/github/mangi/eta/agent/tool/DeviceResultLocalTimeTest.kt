package io.github.mangi.eta.agent.tool

import android.app.Notification
import android.content.ComponentName
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.core.AgentLogger
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import org.json.JSONArray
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
 * #146：通知与验证码这两条出口过去只给裸 epoch（`recent_notifications` 甚至连时间列都没有）。
 *
 * 模型拿到的是"这一条排在前面"，说不出一句"几点来的"；`read_sms_code` 在安卓 17 上还要靠时间判断
 * 是不是过期码，裸毫秒换算错就把过期码当现行码。这里核对每条通道给出的时间列与它的本地孪生列一致。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceResultLocalTimeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun privilegedNotificationDumpCarriesItsPostTimeWhenTheSystemPrintsOne() {
        val tools =
            privilegedTools(
                "cmd notification list" to "$KEY\n",
                "cmd notification get" to DUMP_WITH_POST_TIME,
            )

        val row = execute(tools, "recent_notifications", JSONObject()).getJSONArray("items").getJSONObject(0)

        assertEquals("包名解析没跟上转储格式：$row", "com.example.app", row.getString("package_name"))
        assertEquals(POST_TIME, row.getLong("posted_at"))
        assertLocalOf(row, "posted_at", "posted_at_local")
    }

    @Test
    fun aDumpWithoutAPostTimeGetsNoTimeColumnInsteadOfAFabricatedOne() {
        val tools =
            privilegedTools(
                "cmd notification list" to "$KEY\n",
                "cmd notification get" to DUMP_WITHOUT_POST_TIME,
            )

        val row = execute(tools, "recent_notifications", JSONObject()).getJSONArray("items").getJSONObject(0)

        assertFalse("系统没打印发布时间就不许凭空造一列：$row", row.has("posted_at"))
        assertFalse(row.has("posted_at_local"))
        assertEquals("正文照旧要给：$row", "午饭到了", row.getString("text"))
    }

    @Test
    fun listenerNotificationsShipTheirPostTime() {
        val serviceController = connectNotificationListener()
        try {
            val posted = Notification.Builder(context, "test").setContentText("午饭到了").setWhen(POST_TIME).build()
            shadowOf(serviceController.get()).addActiveNotification("com.example.app", 1, posted)

            val row = execute(listenerTools(), "recent_notifications", JSONObject()).getJSONArray("items").getJSONObject(0)

            assertTrue("监听这一路必须给出发布时间列：$row", row.has("posted_at"))
            assertLocalOf(row, "posted_at", "posted_at_local")
        } finally {
            serviceController.destroy()
        }
    }

    @Test
    fun smsCodesComeBackWithALocalTimeNextToTheRawMillis() {
        val sentAt = System.currentTimeMillis() - 60_000L
        val tools =
            privilegedTools(
                "content query --uri content://sms/inbox" to
                    "Row: 0 address=10690012345, body=您的验证码是 248157，5 分钟内有效, date=$sentAt\n",
            )

        val row = execute(tools, "read_sms_code", JSONObject()).getJSONArray("items").getJSONObject(0)

        assertEquals("原始毫秒列要留着：$row", sentAt, row.getLong("timestamp_ms"))
        assertLocalOf(row, "timestamp_ms", "timestamp_local")
    }

    /** 这几条走系统 UsageStats / PackageManager，离机造不出样本，至少把"说明有没有交代新列"钉住。 */
    @Test
    fun everyToolThatGainedALocalColumnSaysSoToTheModel() {
        val tools = JSONArray()
        AgentDeviceToolCatalog.appendTo(tools, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)

        mapOf(
            "recent_app_activity" to "resumed_at_local",
            "app_usage_summary" to "last_used_at_local",
            "get_current_location" to "fix_at_local",
            "read_sms_code" to "timestamp_local",
            "inspect_app" to "first_install_time_ms_local",
            "search_notification_history" to "posted_at_local",
            "recent_notifications" to "posted_at_local",
        ).forEach { (tool, column) ->
            assertTrue("$tool 的说明没提 $column：${describe(tools, tool)}", column in describe(tools, tool))
        }
    }

    @Test
    fun providerSearchesTellTheModelWhichColumnsAreAlreadyLocalTimes() {
        val tools = JSONArray()
        AgentDeviceToolCatalog.appendTo(tools, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)

        setOf(
            "search_media",
            "search_files",
            "search_audio",
            "search_recordings",
            "search_contacts",
            "search_messages",
            "search_call_history",
            "search_downloads",
            "search_notes",
            "search_coloros_recordings",
            "search_qq_chat_images",
            "search_wechat_chat_images",
        ).forEach { tool ->
            val description = describe(tools, tool)
            assertTrue("$tool 的说明没提 _local：$description", "_local" in description)
            assertTrue("$tool 的说明该叫模型别换算裸值：$description", "do not" in description)
        }

        val noTime = describe(tools, "search_recording_summaries")
        assertFalse("这一路根本没有可靠时间字段，不该说 _local：$noTime", "_local" in noTime)
    }

    private fun describe(tools: JSONArray, name: String): String =
        (0 until tools.length())
            .map { tools.getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }
            ?.getString("description")
            ?: throw AssertionError("$name 没有出现在工具目录里")

    /** 本地列只到秒（格式里没有小数秒），所以按秒抹平再比——换算自哪一列这件事不受影响。 */
    private fun assertLocalOf(row: JSONObject, column: String, localColumn: String) {
        val raw = row.getLong(column)
        assertTrue("$localColumn 没有出现在结果里：$row", row.has(localColumn))
        assertEquals(
            "$localColumn 必须换算自 $column 本身",
            raw - raw % 1_000L,
            localMillis(row, localColumn),
        )
    }

    private fun localMillis(row: JSONObject, key: String): Long {
        assertTrue("$key 没有出现在结果里：$row", row.has(key))
        return OffsetDateTime.parse(row.getString(key), FORMAT).toInstant().toEpochMilli()
    }

    private fun connectNotificationListener(): org.robolectric.android.controller.ServiceController<AgentNotificationHistoryService> {
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
            .setNotificationListenerAccessGranted(ComponentName(context, AgentNotificationHistoryService::class.java), true)
        val controller = Robolectric.buildService(AgentNotificationHistoryService::class.java).create()
        controller.get().onListenerConnected()
        return controller
    }

    private fun privilegedTools(vararg canned: Pair<String, String>): AgentStructuredDeviceTools = deviceTools(true, canned.toList())

    private fun listenerTools(): AgentStructuredDeviceTools = deviceTools(false, emptyList())

    private fun deviceTools(root: Boolean, canned: List<Pair<String, String>>): AgentStructuredDeviceTools =
        AgentStructuredDeviceTools(
            context = context,
            logger = NoOpLogger,
            root = BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { root }, channel = CannedChannel(canned)),
            rootAvailable = { root },
            colorOs = { false },
        )

    private fun execute(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)) { "$name 没有路由到实现" }.content)
            .also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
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
                ?: throw AssertionError("夹具没有为这条命令准备输出：$command")
            return BoundedRootCommandExecutor.Result(0, hit.second, "", false, false)
        }
    }

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        const val POST_TIME = 1_764_123_456_789L
        const val KEY = "0|com.example.app|1|null|10123"
        val DUMP_WITH_POST_TIME =
            """
            NotificationRecord(0, com.example.app,|$KEY): pkg=com.example.app
              when=$POST_TIME
              android.text=String(午饭到了)
            """.trimIndent() + "\n"
        val DUMP_WITHOUT_POST_TIME =
            """
            NotificationRecord(0, com.example.app,|$KEY): pkg=com.example.app
              android.text=String(午饭到了)
            """.trimIndent() + "\n"
    }
}
