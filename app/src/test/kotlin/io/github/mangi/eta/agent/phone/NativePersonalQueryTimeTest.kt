package io.github.mangi.eta.agent.phone

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #146：provider 查询的通用列循环把每一列原样吐给模型，其中时间列是裸 epoch。
 *
 * 缺陷形状是"一处放大成一片"——过去只有通话记录和下载两条各自手写了一遍换算，其余来源都走通用路径，
 * 于是模型拿到的是 10 位秒与 13 位毫秒混着的裸值。现在换算由来源登记的 `time`/`extraTimes` 统一驱动，
 * 这里逐条核对登记是否真在结果里落了地，以及原始列是否一根没动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NativePersonalQueryTimeTest {
    @Test
    fun mediaRowsCarryEveryRegisteredTimeColumn() {
        val row = singleRow(
            "search_media",
            "datetaken" to DATETAKEN,
            "date_added" to DATE_ADDED,
            "date_modified" to DATE_MODIFIED,
        )

        assertEquals("拍摄时间是毫秒档", DATETAKEN.toLong(), localMillis(row, "datetaken_local"))
        assertEquals("入库时间登记为秒", DATE_ADDED.toLong() * 1_000L, localMillis(row, "date_added_local"))
        assertEquals("修改时间登记为秒", DATE_MODIFIED.toLong() * 1_000L, localMillis(row, "date_modified_local"))
        assertEquals("原始列一条都不许被替换掉", DATETAKEN, row.getString("datetaken"))
        assertEquals(DATE_ADDED, row.getString("date_added"))
    }

    @Test
    fun aMissingCaptureTimeStaysMissingInsteadOfBecomingYearNineteenSeventy() {
        // 非相机来源的 datetaken 是 0：这不代表"1970 年拍的"，而是"没有这个时间"。
        val row = singleRow(
            "search_media",
            "datetaken" to "0",
            "date_added" to DATE_ADDED,
        )

        assertFalse("没有拍摄时间却补出一个时刻：$row", row.has("datetaken_local"))
        assertTrue("入库时间照样该给本地值：$row", row.has("date_added_local"))
    }

    @Test
    fun secondsSourcesAreNotReadAsMillisAndMillisSourcesNotAsSeconds() {
        val download = singleRow("search_downloads", "date_modified" to DATE_MODIFIED)
        val call = singleRow("search_call_history", "date" to CALL_DATE, "type" to "3")

        assertEquals(
            "下载目录的 date_modified 登记为秒：按秒换算才落在本世纪",
            DATE_MODIFIED.toLong() * 1_000L,
            localMillis(download, "date_modified_local"),
        )
        assertEquals("通话记录的 date 登记为毫秒", CALL_DATE.toLong(), localMillis(call, "date_local"))
        assertEquals("手写分支撤掉后 type_label 仍在：$call", "missed", call.getString("type_label"))
    }

    @Test
    fun notesCarryBothRegisteredTimes() {
        val row = singleRow("search_notes", "update_time" to UPDATE_TIME, "create_time" to CREATE_TIME)

        assertEquals(UPDATE_TIME.toLong(), localMillis(row, "update_time_local"))
        assertEquals(CREATE_TIME.toLong(), localMillis(row, "create_time_local"))
    }

    @Test
    fun aSourceWithNoRegisteredTimeGetsNoLocalColumnAtAll() {
        // search_recording_summaries 的来源没有可靠时间字段（带时间窗只会回 TIME_FILTER_UNSUPPORTED），
        // 所以这一路不该出现任何看着像成品时刻的列。
        val row = singleRow("search_recording_summaries", "media_path" to "/sdcard/x.m4a")

        assertFalse(
            "没有登记时间却冒出本地列：${row.keys().asSequence().toList()}",
            row.keys().asSequence().any { it.endsWith(DeviceLocalTime.SUFFIX) },
        )
    }

    /** 夹具按列名给值，位置由来源自己的声明决定——声明一改，这里立刻跟着变。 */
    private fun singleRow(tool: String, vararg cells: Pair<String, String>): JSONObject {
        val columns = NativePersonalQueries.sources.getValue(tool).columns
        val byName = cells.toMap()
        val cursor = MatrixCursor(columns.toTypedArray())
        cursor.addRow(columns.map { byName[it] ?: "" }.toTypedArray<Any>())
        val items = NativePersonalQueries(FakeProvider(cursor), 0).execute(tool, JSONObject()).getJSONArray("items")
        assertEquals("$tool 的夹具只该返回一行：$items", 1, items.length())
        return items.getJSONObject(0)
    }

    private fun localMillis(row: JSONObject, key: String): Long {
        assertTrue("$key 没有出现在结果里：$row", row.has(key))
        return OffsetDateTime.parse(row.getString(key), FORMAT).toInstant().toEpochMilli()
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

    private companion object {
        /** 与 CalendarOperations、NotesCliProtocol 同一份格式：偏移前带一个空格。 */
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        /** 本地列是秒级精度（格式里没有小数秒），夹具就按整秒给，免得断言里混进截断。 */
        const val DATETAKEN = "1764123456000"
        const val DATE_ADDED = "1764000000"
        const val DATE_MODIFIED = "1764100000"
        const val CALL_DATE = "1764129999000"
        const val UPDATE_TIME = "1764100000000"
        const val CREATE_TIME = "1763000000000"
    }
}
