package io.github.mangi.eta.agent.phone

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #144：日程说明原来分别被静默截到 1 500（列表）和 8 000（单条读取），模型会把前缀当全文。
 * 这里钉住三件事：读取能分段续读并给出游标、列表点名被截的列、没截就不许多出标记。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CalendarFieldPagingTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun readPagesTheDescriptionAndHandsOutTheNextCursor() {
        val description = buildString { repeat(20_000) { append('0' + it % 10) } }
        val tools = CalendarOperations(context, access = CalendarProvider(listOf(event(description))))

        val first = tools.execute("read_calendar_event", JSONObject().put("event_id", "7"))
        val firstEvent = first.getJSONObject("event")
        assertEquals(8_000, firstEvent.getString("description").length)
        assertEquals(20_000, firstEvent.getInt("description_chars"))
        assertEquals(0, firstEvent.getInt("description_offset"))
        assertTrue(firstEvent.getBoolean("description_truncated"))
        assertEquals(8_000, firstEvent.getInt("description_next_offset"))
        assertEquals("标题不该被说明分页牵连", "长说明日程", firstEvent.getString("title"))

        val second =
            tools.execute(
                "read_calendar_event",
                JSONObject().put("event_id", "7").put("offset", firstEvent.getInt("description_next_offset")),
            ).getJSONObject("event")
        assertEquals(8_000, second.getInt("description_offset"))
        assertEquals(16_000, second.getInt("description_next_offset"))

        val third =
            tools.execute(
                "read_calendar_event",
                JSONObject().put("event_id", "7").put("offset", second.getInt("description_next_offset")),
            ).getJSONObject("event")
        assertEquals(4_000, third.getString("description").length)
        assertEquals(16_000, third.getInt("description_offset"))
        assertFalse("最后一页不许留一个绕回去的游标", third.has("description_next_offset"))
        assertFalse(third.getBoolean("description_truncated"))

        val past =
            tools.execute(
                "read_calendar_event",
                JSONObject().put("event_id", "7").put("offset", 20_000),
            ).getJSONObject("event")
        assertEquals("", past.getString("description"))
        assertFalse(past.getBoolean("description_truncated"))

        assertEquals(
            "分段读回来的说明拼不回原文",
            description,
            firstEvent.getString("description") + second.getString("description") + third.getString("description"),
        )
    }

    @Test
    fun readKeepsShortDescriptionsUntouched() {
        val tools = CalendarOperations(context, access = CalendarProvider(listOf(event("短说明"))))

        val result = tools.execute("read_calendar_event", JSONObject().put("event_id", "7")).getJSONObject("event")

        assertEquals("短说明", result.getString("description"))
        assertFalse("没截断就不该多出分页字段", result.has("description_truncated"))
        assertFalse(result.has("description_next_offset"))
    }

    @Test
    fun searchNamesTheClippedFieldInsteadOfSilentlyCuttingIt() {
        val tools =
            CalendarOperations(
                context,
                access = CalendarProvider(
                    listOf(
                        event("a".repeat(2_000)).also { it.put("title", "长说明日程") },
                        event("短说明").also { it.put("title", "短说明日程") },
                    ),
                ),
            )

        val result = tools.execute("search_calendar_events", JSONObject())

        assertTrue(result.getBoolean("ok"))
        assertFalse(result.getBoolean("has_more"))
        assertTrue("截了字段就必须报 truncated：$result", result.getBoolean("truncated"))
        assertEquals(
            "必须点名是哪一列被截：$result",
            listOf("description"),
            (0 until result.getJSONArray("truncated_fields").length())
                .map { result.getJSONArray("truncated_fields").getString(it) },
        )
        val items = result.getJSONArray("items")
        assertEquals(1_500, items.getJSONObject(0).getString("description").length)
        assertEquals(
            listOf("description"),
            (0 until items.getJSONObject(0).getJSONArray("truncated_fields").length())
                .map { items.getJSONObject(0).getJSONArray("truncated_fields").getString(it) },
        )
        assertEquals("短说明原样返回", "短说明", items.getJSONObject(1).getString("description"))
        assertFalse("没被截的那条不带标记", items.getJSONObject(1).has("truncated_fields"))
    }

    @Test
    fun searchLeavesTheMarkerEmptyWhenNothingWasClipped() {
        val tools = CalendarOperations(context, access = CalendarProvider(listOf(event("短说明"))))

        val result = tools.execute("search_calendar_events", JSONObject())

        assertFalse(result.getBoolean("truncated"))
        assertEquals(0, result.getJSONArray("truncated_fields").length())
    }

    private fun event(description: String): JSONObject =
        JSONObject()
            .put("_id", "7")
            .put("calendar_id", "1")
            .put("title", "长说明日程")
            .put("description", description)
            .put("eventLocation", "")
            .put("dtstart", 1_700_000_000_000L)
            .put("dtend", 1_700_000_600_000L)
            .put("eventTimezone", "Asia/Shanghai")
            .put("allDay", 0)
            .put("rrule", "")
            .put("deleted", 0)
            .put("hasAlarm", 1)

    /** 每次 query 按请求的列现造一份游标：读取会先查 events 再查 reminders，搜索只有一次。 */
    private class CalendarProvider(private val events: List<JSONObject>) : PhoneProviderAccess {
        override val callerPackage: String get() = "io.github.mangi.eta.test"

        override fun query(
            uri: Uri,
            columns: Array<String>,
            selection: String?,
            args: Array<String>?,
            sort: String?,
        ): Cursor {
            val rows = if (uri.toString().contains("reminders")) emptyList() else events
            return MatrixCursor(columns).also { cursor ->
                rows.forEach { row ->
                    cursor.addRow(columns.map { name -> if (row.has(name)) row.opt(name) else null })
                }
            }
        }

        override fun insert(uri: Uri, values: ContentValues): Uri? = null

        override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

        override fun call(uri: Uri, method: String, arg: String?, extras: Bundle): Bundle? = null

        override fun applyBatch(
            authority: String,
            operations: ArrayList<ContentProviderOperation>,
        ): Array<ContentProviderResult> = emptyArray()
    }
}
