package io.github.mangi.eta.agent.phone

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
 * #145：不带时间窗的日程搜索给的是「事件定义」，重复日程的 `dtstart` 只是这个系列第一次开始的时间；
 * 以前两种形状混在一起、时间又是裸毫秒，模型会把「这条定义 10 月 30 日开始」说成「那天只有一件事、
 * 别的日子没安排」，还会自己把 13 位数字换算成别的时区。
 * 这里钉住：形状标出来、重复行逐条标出来、时间给成品，原来的毫秒列一个都不许少。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CalendarScopeHonestyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun searchWithoutATimeWindowSaysItReturnedDefinitionsNotThatDaysSchedule() {
        val tools =
            CalendarOperations(
                context,
                access =
                    FakeCalendarProvider(
                        events =
                            listOf(
                                definition("每周例会", "FREQ=WEEKLY"),
                                definition("搬家", ""),
                            ),
                    ),
            )

        val result = tools.execute("search_calendar_events", JSONObject())
        val items = result.getJSONArray("items")

        assertEquals("event_definitions", result.getString("result_shape"))
        assertTrue("重复日程必须逐行标出来：$items", items.getJSONObject(0).getBoolean("repeating"))
        assertFalse("一次性的那条不许被顺手标成重复", items.getJSONObject(1).getBoolean("repeating"))
        val notice = result.getString("notice")
        listOf("重复日程", "start_time", "实例").forEach {
            assertTrue("说明里少了「$it」：$notice", it in notice)
        }

        val startLocal = items.getJSONObject(0).getString("dtstart_local")
        assertTrue("本地时间要写成能直接读的成品，不能是裸毫秒：$startLocal", LOCAL_TIME.matches(startLocal))
        assertEquals("标注的时间必须指回同一个瞬间", START, local(startLocal).toInstant().toEpochMilli())
        assertEquals(
            "必须按设备时区算，不许偷偷用 UTC",
            Instant.ofEpochMilli(START).atZone(ZoneId.systemDefault()).offset,
            local(startLocal).offset,
        )
        assertEquals(START + 45 * MINUTE, local(items.getJSONObject(0).getString("dtend_local")).toInstant().toEpochMilli())
        assertFalse("定义行没有实例列，不该凭空多出 begin_local", items.getJSONObject(0).has("begin_local"))

        assertEquals("毫秒列要原样留着，加标注不能变成删数据", START, items.getJSONObject(0).getLong("dtstart"))
        assertEquals("7", items.getJSONObject(0).getString("event_id"))
    }

    @Test
    fun searchWithATimeWindowReturnsExpandedInstancesWithLocalTimes() {
        val tools =
            CalendarOperations(
                context,
                access =
                    FakeCalendarProvider(
                        events = listOf(definition("每周例会", "FREQ=WEEKLY")),
                        instances = listOf(instance("901", START, START + 45 * MINUTE)),
                    ),
            )

        val result =
            tools.execute(
                "search_calendar_events",
                JSONObject()
                    .put("start_time", "2026-10-30T00:00:00+08:00")
                    .put("end_time", "2026-10-31T00:00:00+08:00"),
            )
        val items = result.getJSONArray("items")

        assertEquals("instances", result.getString("result_shape"))
        assertFalse("已经展开成实例了就不必再教一次怎么展开", result.has("notice"))
        assertFalse("实例行里没有 rrule，不许假装认得重复", items.getJSONObject(0).has("repeating"))
        assertEquals(START, items.getJSONObject(0).getLong("begin"))
        assertEquals(START, local(items.getJSONObject(0).getString("begin_local")).toInstant().toEpochMilli())
        assertEquals(START + 45 * MINUTE, local(items.getJSONObject(0).getString("end_local")).toInstant().toEpochMilli())
        assertFalse("实例行不该带定义列的时间", items.getJSONObject(0).has("dtstart_local"))
        assertEquals("901", items.getJSONObject(0).getString("event_id"))
    }

    @Test
    fun allDayEventsReadBackAsDatesAndTheExclusiveEndFoldsIntoTheLastCoveredDay() {
        val tools =
            CalendarOperations(
                context,
                access =
                    FakeCalendarProvider(
                        events =
                            listOf(
                                definition(
                                    "出差",
                                    "",
                                    allDay = 1,
                                    start = utcDayStart(2026, 10, 30),
                                    end = utcDayStart(2026, 10, 31),
                                ),
                            ),
                    ),
            )

        val item = tools.execute("search_calendar_events", JSONObject()).getJSONArray("items").getJSONObject(0)

        assertEquals("2026-10-30", item.getString("dtstart_local"))
        assertEquals(
            "Provider 里全天的结束时刻是排他的第二天零点，照直读会多算一天日程",
            "2026-10-30",
            item.getString("dtend_local"),
        )
        assertTrue("全天日程只该给日期：$item", DATE_ONLY.matches(item.getString("dtend_local")))
    }

    @Test
    fun readTheWholeEventCarriesTheSameFlagsAndLocalTimes() {
        val tools =
            CalendarOperations(
                context,
                access = FakeCalendarProvider(events = listOf(definition("每周例会", "FREQ=WEEKLY"))),
            )

        val event = tools.execute("read_calendar_event", JSONObject().put("event_id", "7")).getJSONObject("event")

        assertTrue(event.getBoolean("repeating"))
        assertEquals(START, local(event.getString("dtstart_local")).toInstant().toEpochMilli())
        assertEquals(START + 45 * MINUTE, event.getLong("dtend"))
    }

    private fun definition(
        title: String,
        rrule: String,
        allDay: Int = 0,
        start: Long = START,
        end: Long = START + 45 * MINUTE,
    ) = JSONObject()
        .put("_id", "7")
        .put("calendar_id", "1")
        .put("title", title)
        .put("description", "说明")
        .put("eventLocation", "")
        .put("dtstart", start)
        .put("dtend", end)
        .put("eventTimezone", "Asia/Shanghai")
        .put("allDay", allDay)
        .put("rrule", rrule)
        .put("deleted", 0)
        .put("hasAlarm", 0)

    private fun instance(
        eventId: String,
        begin: Long,
        end: Long,
    ) = JSONObject()
        .put("event_id", eventId)
        .put("title", "每周例会")
        .put("description", "说明")
        .put("eventLocation", "")
        .put("begin", begin)
        .put("end", end)
        .put("allDay", 0)

    private fun utcDayStart(
        year: Int,
        month: Int,
        day: Int,
    ): Long = LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun local(text: String): OffsetDateTime = OffsetDateTime.parse(text, LOCAL_FORMAT)

    /** 按请求的列现造游标：`events` 给定义行，`instances/when/…` 给展开后的实例行。 */
    private class FakeCalendarProvider(
        private val events: List<JSONObject> = emptyList(),
        private val instances: List<JSONObject> = emptyList(),
    ) : PhoneProviderAccess {
        override val callerPackage: String get() = "io.github.mangi.eta.test"

        override fun query(
            uri: Uri,
            columns: Array<String>,
            selection: String?,
            args: Array<String>?,
            sort: String?,
        ): Cursor {
            val path = uri.toString()
            val rows =
                when {
                    "reminders" in path -> emptyList()
                    "instances" in path -> instances
                    else -> events
                }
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

    private companion object {
        const val MINUTE = 60_000L
        val START: Long = OffsetDateTime.parse("2026-10-30T09:00:00+08:00").toInstant().toEpochMilli()

        // 与 NativePersonalQueries、NotesCliProtocol 同一个口径：本地时间带上设备时区的偏移。
        val LOCAL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        val LOCAL_TIME = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")
        val DATE_ONLY = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}
