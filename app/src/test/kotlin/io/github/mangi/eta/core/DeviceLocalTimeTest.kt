package io.github.mangi.eta.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #146 的地基：把裸 epoch 换成设备时区的成品本地时间。
 *
 * 这一层只该做两件事——按登记好的单位换算、以及"没有值就别造一个时刻"。
 * 换算口径要和日历、通话记录、便签原有的 `*_local` 完全一致，否则模型在同一轮里会看到两种写法。
 */
class DeviceLocalTimeTest {
    @Test
    fun millisAndSecondsEachRoundTripToTheInstantTheyStandFor() {
        val epochMillis = 1_764_123_456_000L

        assertEquals(epochMillis, parse(DeviceLocalTime.of(epochMillis, DeviceLocalTime.Unit.MILLISECONDS)))
        assertEquals(
            "10 位秒按秒换算，结果要等于同一个时刻",
            epochMillis / 1_000L * 1_000L,
            parse(DeviceLocalTime.of(epochMillis / 1_000L, DeviceLocalTime.Unit.SECONDS)) / 1_000L * 1_000L,
        )
    }

    @Test
    fun localValuesCarryTheDeviceZoneOffsetInsteadOfLeavingItToTheModel() {
        val local = DeviceLocalTime.of(1_764_123_456_000L, DeviceLocalTime.Unit.MILLISECONDS)

        assertTrue("本地列必须带偏移，光给日期还是得猜时区：$local", LOCAL_SHAPE.matches(local))
        assertEquals(
            "偏移要等于设备时区在这一点上的真实偏移",
            Instant.ofEpochMilli(1_764_123_456_000L).atZone(ZoneId.systemDefault()).offset,
            parseOffset(local),
        )
    }

    @Test
    fun theUnitRegistrationIsWhatDrivesTheAnswerAndAWrongOneStaysVisible() {
        val epochSeconds = 1_764_123_456L

        val asSeconds = JSONObject().put("t", epochSeconds).also { DeviceLocalTime.attachSeconds(it, "t") }
        val asMillis = JSONObject().put("t", epochSeconds).also { DeviceLocalTime.attachMillis(it, "t") }

        assertEquals(epochSeconds * 1_000L, parse(asSeconds.getString("t_local")))
        assertTrue(
            "把秒当成毫秒只会得到一个 1970 年的荒谬值——这里不许圆回来，看得见才查得动：${asMillis.getString("t_local")}",
            asMillis.getString("t_local").startsWith("1970-"),
        )
        assertEquals(
            "荒谬值也要原样算，只许丢掉格式里没写的亚秒",
            epochSeconds / 1_000L * 1_000L,
            parse(asMillis.getString("t_local")),
        )
        assertEquals("原始列不许被动过", epochSeconds, asMillis.getLong("t"))
    }

    @Test
    fun providerCellsArriveAsStringsAndStillGetTheirLocalTwin() {
        val row = JSONObject().put("date_added", "1764123456")

        DeviceLocalTime.attachSeconds(row, "date_added")

        assertEquals(1_764_123_456_000L, parse(row.getString("date_added_local")))
        assertEquals("1764123456", row.getString("date_added"))
    }

    @Test
    fun absentZeroAndUnparsableValuesGetNoLocalColumn() {
        listOf(
            "0 是 MediaStore 表示\"没有这个时间\"的写法" to JSONObject().put("datetaken", 0L),
            "负数同理" to JSONObject().put("datetaken", -1L),
            "NULL 单元格" to JSONObject().put("datetaken", JSONObject.NULL),
            "非数字内容" to JSONObject().put("datetaken", "unknown"),
            "根本没有这一列" to JSONObject(),
        ).forEach { (why, row) ->
            DeviceLocalTime.attachMillis(row, "datetaken")

            assertFalse("$why：不该凭空造出一个时刻，实际=$row", row.has("datetaken_local"))
        }
    }

    @Test
    fun theLocalSuffixIsTheOneAlreadyUsedAcrossTheDeviceTools() {
        assertEquals("_local", DeviceLocalTime.SUFFIX)
    }

    /**
     * 发出去和收回来必须是同一个口径。
     *
     * #145/#146 把模型可见的时间列统一成本家写法之后，各条 `start_time`/`end_time`/`since` 的解析
     * 还只认带 `T` 的 ISO：模型照抄自己在结果里看到的那一列回填，反被我们判成非法参数——
     * 报错看上去像它写错了，真原因是我们自己收了又不敢认。
     */
    @Test
    fun everyShapeWeEmitReadsBackToTheInstantItStandFor() {
        listOf(
            "整分钟（ISO 在这个点上会省掉秒，本家写法不许）" to 1_764_123_420_000L,
            "带毫秒" to 1_764_123_456_789L,
            "普通一刻" to 1_764_123_456_000L,
        ).forEach { (which, millis) ->
            val house = DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS)
            val expected = millis - millis % 1_000L

            assertEquals("$which：本家写法读回来要等于同一个时刻，只丢格式里没写的亚秒：$house", expected, DeviceLocalTime.parse(house)?.toEpochMilli())
            assertEquals("$which：Instant 重载与本家输出同一时刻", expected, DeviceLocalTime.parse(DeviceLocalTime.of(Instant.ofEpochMilli(expected)))?.toEpochMilli())
            // 整分钟时 ISO 自己会把秒省掉，这条正好按它本来的样子喂回去。
            val iso = OffsetDateTime.ofInstant(Instant.ofEpochMilli(expected), ZoneId.systemDefault())
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            assertEquals("$which：承诺过的 ISO 仍然照收，不能因为新增本家写法就把它挤掉：$iso", expected, DeviceLocalTime.parse(iso)?.toEpochMilli())
        }
    }

    /**
     * 没写偏移的一律拒，不许按设备时区补。
     *
     * `search_personal_data` 从上游起就拒没偏移的时间；地基要是替它补一个时区，同一串在日历这边是合法、
     * 在那边是非法——模型看到的"合法写法"只剩一半，而且补出来的窗口一旦跨时区就是整段平移，结果看着正常。
     */
    @Test
    fun aTimeWithoutItsOwnOffsetIsRefusedRatherThanGuessedInTheDeviceZone() {
        listOf(
            "本家写法没写偏移" to "2026-10-05 08:00:00",
            "带 T 没写偏移" to "2026-10-05T08:00:00",
            "只到分钟没写偏移" to "2026-10-05 08:00",
        ).forEach { (which, value) ->
            assertNull("$which：宁可报参数无效，也不替它选时区，输入=「$value」", DeviceLocalTime.parse(value))
        }
        assertEquals(
            "写了偏移就照它算，不许换成设备时区",
            Instant.parse("2026-10-05T08:00:00Z").toEpochMilli(),
            DeviceLocalTime.parse("2026-10-05 08:00:00 +00:00")?.toEpochMilli(),
        )
    }

    /** 认得太多比认不得更难查：只给日期或给裸数字时宁缺勿假，理由写在 parse 的注释里。 */
    @Test
    fun bareNumbersDateOnlyAndGarbageAreRefusedRatherThanGuessed() {
        listOf(
            "只给日期：当作 00:00 会让窗口终点把那一天整段抹掉" to "2026-10-05",
            "裸 epoch 毫秒：位数猜错就是另一个时刻" to "1764123456789",
            "裸 epoch 秒" to "1764123456",
            "只有日期加 T" to "2026-10-05T",
            "时刻超出日历" to "2026-13-45 08:00:00 +08:00",
            "空串" to "",
            "纯空白" to "   ",
            "自然语言" to "昨天下午三点",
        ).forEach { (why, value) ->
            assertNull("$why：宁可报参数无效，也不猜一个时刻，输入=「$value」", DeviceLocalTime.parse(value))
        }
    }

    /**
     * 时刻自带时区时不许按设备时区重写：`get_current_context` 的 `datetime` 是按注入 clock 取出的，
     * 同一份结果里还有一列 `timezone`——偏移按设备时区写会让两条列互相打对，而模型没有第二条路可核对。
     */
    @Test
    fun aMomentThatAlreadyCarriesItsZoneKeepsThatZoneWhileTheShapeStaysHouseStyle() {
        val kathmandu = ZonedDateTime.of(LocalDateTime.of(2026, 1, 1, 5, 45, 0), ZoneId.of("Asia/Kathmandu"))

        val house = DeviceLocalTime.of(kathmandu)

        assertEquals(
            "偏移照值自己的时区写；按设备时区重写会变成 +08:00 的另一个时刻",
            "2026-01-01 05:45:00 +05:45",
            house,
        )
        assertEquals(
            "本家写法仍然读得回来，且读回的是同一刻",
            kathmandu.toInstant().toEpochMilli(),
            DeviceLocalTime.parse(house)?.toEpochMilli(),
        )
    }

    /**
     * 读我们自己发出去的那一列，要把当时写下来的偏移一起带回来。
     *
     * 只还 `Instant` 的话，读的一方只能再按设备时区展开：历史行若是在别的时区记下的，折叠行就会把它的时刻
     * 显示成本地的另一个点，而那一行用户每轮都看得见。
     */
    @Test
    fun readingOurOwnShapeBackHandsTheWrittenOffsetToTheCaller() {
        val kathmandu = DeviceLocalTime.of(
            ZonedDateTime.of(LocalDateTime.of(2026, 1, 1, 5, 45), ZoneId.of("Asia/Kathmandu")),
        )

        assertEquals(
            "偏移照写下来的那份读，不许换成设备时区：$kathmandu",
            ZoneOffset.ofHoursMinutes(5, 45),
            DeviceLocalTime.readHouse(kathmandu)?.offset,
        )
        assertEquals(
            "与 parse 同一个口径：本家写法两条读法要落在同一刻",
            DeviceLocalTime.parse(kathmandu),
            DeviceLocalTime.readHouse(kathmandu)?.toInstant(),
        )
        listOf(
            "没写偏移" to "2026-01-01 05:45:00",
            "只给日期" to "2026-01-01",
            "偏移紧贴秒的紧凑 ISO（历史行那一版由读的一方自己兜）" to "2026-01-01T05:45:00+05:45",
        ).forEach { (which, value) ->
            assertNull("$which：本家读法不认，输入=「$value」", DeviceLocalTime.readHouse(value))
        }
    }

    private fun parse(text: String): Long = OffsetDateTime.parse(text, FORMAT).toInstant().toEpochMilli()

    private fun parseOffset(text: String) = OffsetDateTime.parse(text, FORMAT).offset

    private companion object {
        /** 与 CalendarOperations、NativePersonalQueries、NotesCliProtocol 同一份格式：偏移前有一个空格。 */
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        val LOCAL_SHAPE = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")
    }
}
