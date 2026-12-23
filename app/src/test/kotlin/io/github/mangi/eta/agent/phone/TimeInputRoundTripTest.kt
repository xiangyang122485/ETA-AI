package io.github.mangi.eta.agent.phone

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #148：模型照着结果里的 `*_local` 把时间填回 `start_time`/`end_time`，而 #145–#147 只统一了出口，
 * 各入口仍只认带 `T` 的 ISO——等于我们自己发出去的写法自己不收，报错看上去还像模型写错了。
 *
 * 这里钉的是闭环而不是单边：同一时刻，本家写法与 ISO 写法必须落进同一个筛选、同一个边界值。
 * 只测出口会漏掉"发出去收不回来"，只测入口会漏掉"两种写法各算各的"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TimeInputRoundTripTest {
    @Test
    fun aWindowWrittenFromTheLocalColumnMatchesTheWindowWrittenAsIso() {
        listOf(
            "整秒（两种写法只差分隔符）" to 1_764_123_456_000L,
            "整分钟（ISO 在这个点上会把秒省掉，本家写法不会）" to 1_764_123_420_000L,
        ).forEach { (which, millis) ->
            val house = DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS)
            val iso = iso(millis)

            val fromHouse = window("start_time" to house)
            val fromIso = window("start_time" to iso)

            assertEquals(
                "$which：筛选条件不该随写法变，本家=$house ISO=$iso",
                fromIso.selection,
                fromHouse.selection,
            )
            assertEquals("$which：边界值不该随写法变", fromIso.args, fromHouse.args)
            assertEquals(
                "$which：search_media 的时间列登记为秒，边界要按秒给（按毫秒给等于把窗口挪了一千倍）",
                listOf((millis / 1_000L).toString()),
                fromHouse.args,
            )
            assertTrue("$which：下界该是 >= 而不是 <：${fromHouse.selection}", "date_added >= ?" in fromHouse.selection.orEmpty())
        }
    }

    @Test
    fun anEndBoundWrittenFromTheLocalColumnStaysExclusiveAndOnTheSameInstant() {
        val millis = 1_764_123_456_000L
        val fromHouse = window("end_time" to DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS))
        val fromIso = window("end_time" to iso(millis))

        assertEquals("终点写法不同不该改条件形状", fromIso.selection, fromHouse.selection)
        assertEquals("终点写法不同不该改边界", fromIso.args, fromHouse.args)
        assertEquals("终点仍按排他上界下发：${fromHouse.selection}", "date_added < ?", fromHouse.selection)
    }

    /** 写路径（日历建/改）和读路径共用同一把解析，两处都要认——只有读侧认了会让模型"能筛不能建"。 */
    @Test
    fun theWritePathTakesTheSameTwoShapesToTheSameInstant() {
        val millis = 1_764_123_456_000L
        val house = DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS)

        assertEquals("本家写法要还原成它代表的这一刻", millis, PhoneOperation.time(JSONObject().put("start_time", house), "start_time"))
        assertEquals("ISO 不能因为新增本家写法被挤掉", millis, PhoneOperation.time(JSONObject().put("start_time", iso(millis)), "start_time"))
        assertEquals(
            "整分钟的 ISO 就按它自己省掉秒的样子收",
            1_764_123_420_000L,
            PhoneOperation.time(JSONObject().put("end_time", iso(1_764_123_420_000L)), "end_time"),
        )
    }

    /** 不认的写法要把认什么一起说清，否则模型只会换个猜法再试一次。 */
    @Test
    fun everyRefusedShapeSaysWhichShapesItAccepts() {
        listOf(
            "只给日期" to "2026-10-05",
            "裸 epoch 毫秒" to "1764123456000",
            "裸 epoch 秒" to "1764123456",
            "自然语言" to "上周五下午",
        ).forEach { (which, value) ->
            val read = rejected { window("start_time" to value) }
            assertEquals("$which：读路径该报参数无效", "INVALID_ARGUMENT", read.code)
            assertTrue(
                "$which：读路径的报错要点名两种合法写法，实际=${read.message}",
                DeviceLocalTime.EXAMPLE in read.message.orEmpty() && "ISO" in read.message.orEmpty(),
            )

            val write = rejected { PhoneOperation.time(JSONObject().put("start_time", value), "start_time") }
            assertEquals("$which：写路径该报参数无效", "INVALID_ARGUMENT", write.code)
            assertTrue(
                "$which：写路径的报错也要点名两种合法写法，实际=${write.message}",
                DeviceLocalTime.EXAMPLE in write.message.orEmpty() && "ISO" in write.message.orEmpty(),
            )
        }
    }

    /** 一个窗口都不许因为"结束不晚于开始"之外的原因被吞掉：裸值仍要能被换算成边界。 */
    @Test
    fun aWholeWindowWrittenInMixedShapesStillBoundsOnBothEnds() {
        val start = 1_764_100_000_000L
        val end = 1_764_200_000_000L

        val bounds = window(
            "start_time" to DeviceLocalTime.of(start, DeviceLocalTime.Unit.MILLISECONDS),
            "end_time" to iso(end),
        )

        assertEquals("两头都要下推", "date_added >= ? AND date_added < ?", bounds.selection)
        assertEquals(listOf((start / 1_000L).toString(), (end / 1_000L).toString()), bounds.args)
    }

    private fun iso(millis: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private class Recorded(
        val selection: String?,
        val args: List<String>,
    )

    private fun window(vararg args: Pair<String, String>): Recorded {
        val provider = RecordingProvider()
        val result = NativePersonalQueries(provider, 0).execute("search_media", JSONObject(args.toMap()))

        assertTrue("查询没成功：$result", result.optBoolean("ok"))
        return provider.recorded!!
    }

    private fun rejected(block: () -> Unit): PhoneOperationFailure {
        try {
            block()
        } catch (failure: PhoneOperationFailure) {
            return failure
        }
        throw AssertionError("这条写法本该被拒，却按它建出了窗口")
    }

    /** 只记 `query` 收到的条件与边界，其余接口照空实现。 */
    private class RecordingProvider : PhoneProviderAccess {
        var recorded: Recorded? = null

        override val callerPackage: String get() = "io.github.mangi.eta.test"

        override fun query(
            uri: Uri,
            columns: Array<String>,
            selection: String?,
            args: Array<String>?,
            sort: String?,
        ): Cursor {
            recorded = Recorded(selection, args?.toList() ?: emptyList())
            return MatrixCursor(columns)
        }

        override fun insert(uri: Uri, values: android.content.ContentValues): Uri? = null

        override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

        override fun call(
            uri: Uri,
            method: String,
            arg: String?,
            extras: android.os.Bundle,
        ): android.os.Bundle? = null

        override fun applyBatch(
            authority: String,
            operations: ArrayList<android.content.ContentProviderOperation>,
        ): Array<android.content.ContentProviderResult> = emptyArray()
    }
}
