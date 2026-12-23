package io.github.mangi.eta.agent.device

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import io.github.mangi.eta.agent.phone.NativePersonalQueries
import io.github.mangi.eta.agent.phone.PhoneProviderAccess
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools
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
import org.robolectric.annotation.Config

/**
 * #128：把 17 的验证码提示从「判据对、路由形状对」钉到「**模型读到的那份 JSON 里真有 `notice`**」。
 *
 * [Android17DecisionDifferentialTest] 已经钉住 `Android17OtpDelay.applies` 在 36/37 两侧的结果、
 * 调用点仍走这两个口子、以及源码字面量里的措辞。它盖不住的是这一族真正出过事的地方：
 * 提示被挂在某个分支上（§九十六 的 `read_sms_code` 就是挂在"结果为空"上），或者组装点的
 * 早退把它整个跳过。所以这里跑**每一条能离机跑通的工具出口**，各跑空结果与非空结果两次。
 *
 * 档位靠 `Build.VERSION.SDK_INT` 自己说，不靠 Robolectric 的 `name[37]` 后缀猜；每条断言的消息里
 * 都带档位，这样红了以后知道是哪一档。36 侧同样有断言：那条系统行为是 17 才有的，
 * 16 上带上就是叫模型去解释一个不存在的限制。
 *
 * 覆盖 4 个出口（通知历史库、`read_sms_code`、特权通道版 `recent_notifications`、`search_messages`）。
 * 第 5 个出口——通知监听版 `recent_notifications`——离机构不出来：它要
 * `AgentNotificationHistoryService` 真连上（`connectedService` 是私有静态），所以只算源码级覆盖，
 * 装机后要在 17 上亲眼读一次那条 JSON。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = android.app.Application::class)
class Android17OtpNoticeJsonTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val sdk: Int get() = android.os.Build.VERSION.SDK_INT
    private val expectNotice: Boolean get() = sdk >= 37

    private lateinit var repository: NotificationHistoryRepository
    private var executor: BoundedRootCommandExecutor? = null

    @Before
    fun setUp() {
        context.deleteDatabase(NotificationHistoryRepository.DATABASE_NAME)
        repository = NotificationHistoryRepository(context)
    }

    @After
    fun tearDown() {
        executor?.close()
        executor = null
        context.deleteDatabase(NotificationHistoryRepository.DATABASE_NAME)
    }

    // ---------------------------------------------------------------- 通知历史库

    @Test
    fun notificationHistoryWithRowsCarriesTheNoticeInItsJson() {
        val now = System.currentTimeMillis()
        repository.record("one", "com.example.sms", "验证码 123456", "您的验证码是 123456", null, now)

        val result = JSONObject(repository.search("验证码", "", 24, 20))

        assertEquals("现场没造出数据，这条差分等于没跑：$result", 1, result.getInt("count"))
        assertNotice(result)
    }

    /** §九十六 那条缺陷的正面：空结果与非空结果都得有提示，而**非空**才是更难发现的一半。 */
    @Test
    fun notificationHistoryWithNoRowsCarriesTheNoticeInItsJson() {
        val result = JSONObject(repository.search("验证码", "", 24, 20))

        assertEquals(0, result.getInt("count"))
        assertNotice(result)
    }

    // ---------------------------------------------------------------- read_sms_code

    @Test
    fun readSmsCodeWithAMatchCarriesTheNoticeInItsJson() {
        val tools = deviceTools(
            "content query --uri content://sms/inbox" to smsRows(
                "address=10690012345, body=您的验证码是 248157，5 分钟内有效, date=${System.currentTimeMillis()}",
            ),
        )

        val result = call(tools, "read_sms_code", JSONObject())

        assertEquals("短信没被解析出来，这条差分等于没跑：$result", 1, result.getInt("count"))
        assertEquals("248157", result.getJSONArray("items").getJSONObject(0).getString("code"))
        assertNotice(result)
    }

    @Test
    fun readSmsCodeWithNoMatchCarriesTheNoticeInItsJson() {
        val tools = deviceTools(
            "content query --uri content://sms/inbox" to smsRows(
                "address=10086, body=您的流量已用完, date=${System.currentTimeMillis()}",
            ),
        )

        val result = call(tools, "read_sms_code", JSONObject())

        assertEquals(0, result.getInt("count"))
        assertNotice(result)
    }

    // ---------------------------------------------------------------- recent_notifications（特权通道那一支）

    @Test
    fun recentNotificationsWithItemsCarriesTheNoticeInItsJson() {
        val key = "0|com.example.sms|1|null|10101"
        val tools = deviceTools(
            "cmd notification list" to key,
            "cmd notification get" to notificationRecord(key),
        )

        val result = call(tools, "recent_notifications", JSONObject())

        assertEquals("通知没被解析出来，这条差分等于没跑：$result", 1, result.getInt("count"))
        val item = result.getJSONArray("items").getJSONObject(0)
        assertEquals("com.example.sms", item.getString("package_name"))
        assertEquals("验证码 248157", item.getString("title"))
        assertNotice(result)
    }

    @Test
    fun recentNotificationsWithNoItemsCarriesTheNoticeInItsJson() {
        val tools = deviceTools("cmd notification list" to "")

        val result = call(tools, "recent_notifications", JSONObject())

        assertEquals(0, result.getInt("count"))
        assertNotice(result)
    }

    // ---------------------------------------------------------------- search_messages

    @Test
    fun searchMessagesWithRowsCarriesTheNoticeInItsJson() {
        val cursor = MatrixCursor(SMS_COLUMNS)
        cursor.addRow(arrayOf("7", "3", "10690012345", "您的验证码是 248157", System.currentTimeMillis().toString(), "1", "0"))

        val result = NativePersonalQueries(FakeProvider(cursor), 0).execute("search_messages", JSONObject())

        assertEquals("provider 没回行，这条差分等于没跑：$result", 1, result.getInt("count"))
        assertNotice(result)
    }

    @Test
    fun searchMessagesWithNoRowsCarriesTheNoticeInItsJson() {
        val result = NativePersonalQueries(FakeProvider(MatrixCursor(SMS_COLUMNS)), 0)
            .execute("search_messages", JSONObject())

        assertEquals(0, result.getInt("count"))
        assertNotice(result)
    }

    // ---------------------------------------------------------------- 组装

    /**
     * 三句都得在：延迟量级（不然模型不知道要等多久）、"读不到≠没收到"（不然空结果被当成否定答案）、
     * "按时间字段判断新旧"（不然非空时过期码被当成现行码）。
     */
    private fun assertNotice(result: JSONObject) {
        val label = "档位 $sdk（应当带提示=${expectNotice}）工具=${result.optString("tool")} 计数=${result.opt("count")}"
        if (!expectNotice) {
            assertFalse("16 及以下不该讲 17 的系统行为：$label -> $result", result.has("notice"))
            return
        }
        val notice = result.optString("notice")
        assertTrue("17 上这份 JSON 没有 notice 字段：$label -> $result", result.has("notice"))
        assertTrue("提示里不再有延迟量级：$label -> $notice", "3 小时" in notice)
        assertTrue("提示里不再讲「读不到不等于没有」：$label -> $notice", "不等于" in notice)
        assertTrue("提示里不再教模型判断新旧：$label -> $notice", "判断新旧" in notice)
    }

    private fun deviceTools(vararg canned: Pair<String, String>): AgentStructuredDeviceTools {
        val root = BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { true }, channel = CannedChannel(canned.toList()))
        executor = root
        return AgentStructuredDeviceTools(
            context = context,
            logger = NoOpLogger,
            root = root,
            rootAvailable = { true },
            colorOs = { false },
        )
    }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject {
        val result = tools.execute(name, args)
        assertTrue("档位 $sdk 的 $name 没有走到任何出口（返回 null）", result != null)
        return JSONObject(requireNotNull(result).content).also {
            assertTrue("档位 $sdk 的 $name 返回不是成功结果：$it", it.optBoolean("ok"))
        }
    }

    /** `content query` 本机就是每行一条 `Row: n key=value, ...`。 */
    private fun smsRows(vararg rows: String) =
        rows.mapIndexed { index, row -> "Row: $index $row" }.joinToString("\n") + "\n"

    private fun notificationRecord(key: String) =
        """
        NotificationRecord($key): pkg=com.example.sms
            id=1 channelId=sms
            android.title=Msg (验证码 248157)
            android.text=Str (您的验证码是 248157)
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
