package io.github.mangi.eta.agent.context

import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalContextRequestTest {
    @Test fun sourcesCanListStaticCatalogOrInspectOneSourceAndSearchHasBoundedDefaults() {
        assertNull(parse("""{"action":"sources"}""").source)
        assertEquals("notes", parse("""{"action":"sources","source":"notes"}""").source?.id)
        val search = parse("""{"action":"search","source":"photos"}""")
        assertEquals(PersonalContextAction.SEARCH, search.action)
        assertEquals(10, search.limit)
        assertEquals(0, search.offset)
        assertEquals(PersonalContextSort.NEWEST, search.sort)
    }

    @Test fun missingAndUnsupportedSourcesAreRejected() {
        val invalid = listOf(
            """{"action":"search"}""",
            """{"action":"search","source":"flash_notes"}""",
            """{"action":"search","source":"localApp"}""",
            """{"action":"bill_summary","source":"notes"}""",
        )
        invalid.forEach { expectInvalid { parse(it) } }
        assertEquals(PersonalContextAction.BILL_SUMMARY, parse("""{"action":"bill_summary","source":"bills"}""").action)
    }

    @Test fun extraFieldsDoNotChangeTheSelectedOperation() {
        val request = parse("""{"action":"read","source":"notes","id":"1","limit":1,"extra":true}""")
        assertEquals(PersonalContextAction.READ, request.action)
        assertEquals("notes", request.source?.id)
        assertEquals("1", request.id)
    }

    @Test fun stableIdsAreNonnegativeIntegerTextWithinLongRange() {
        assertEquals("0", parse("""{"action":"read","source":"memories","id":"000"}""").id)
        assertEquals(Long.MAX_VALUE.toString(), parse("""{"action":"read","source":"memories","id":"9223372036854775807"}""").id)
        for (id in listOf("-1", "1.0", "1 OR 1=1", "9223372036854775808", " 1", "")) {
            expectInvalid { PersonalContextRequest.parse(JSONObject().put("action", "read").put("source", "notes").put("id", id)) }
        }
        expectInvalid { parse("""{"action":"read","source":"notes","id":1}""") }
        expectInvalid { parse("""{"action":"read","source":"notes"}""") }
    }

    @Test fun limitsAreValidatedWithoutStringCoercionOrClamping() {
        for (field in listOf("limit", "offset")) {
            for (value in listOf<Any>("10", 1.5, true, JSONObject.NULL)) {
                expectInvalid { PersonalContextRequest.parse(JSONObject().put("action", "search").put("source", "notes").put(field, value)) }
            }
        }
        for ((field, value) in listOf("limit" to 0, "limit" to 31, "offset" to -1, "offset" to 10001)) {
            expectInvalid { PersonalContextRequest.parse(JSONObject().put("action", "search").put("source", "notes").put(field, value)) }
        }
        val maximum = parse("""{"action":"search","source":"notes","limit":30,"offset":10000,"sort":"oldest"}""")
        assertEquals(30, maximum.limit)
        assertEquals(10000, maximum.offset)
        assertEquals(PersonalContextSort.OLDEST, maximum.sort)
    }

    @Test fun queryLimitCountsUnicodeCharactersAndErrorsDoNotEchoPrivateInput() {
        val arguments = JSONObject().put("action", "search").put("source", "notes")
        val emoji = "😀".repeat(200)
        assertEquals(emoji, PersonalContextRequest.parse(arguments.put("query", emoji)).query)
        expectInvalid { PersonalContextRequest.parse(arguments.put("query", emoji + "甲")) }
        expectInvalid { PersonalContextRequest.parse(arguments.put("query", "private\u0000content")) }
        try {
            PersonalContextRequest.parse(JSONObject().put("action", "search").put("source", "私人数据源标识"))
            throw AssertionError("invalid source accepted")
        } catch (error: PersonalContextArgumentException) {
            assertEquals("INVALID_ARGUMENT", error.code)
            assertFalse(error.message.orEmpty().contains("私人数据源标识"))
        }
    }

    @Test fun offsetTimesRetainNanosecondsAndDiscreteBoundsPreserveHalfOpenInterval() {
        val request = parse("""{"action":"search","source":"photos","start_time":"1970-01-01T08:00:00.000000001+08:00","end_time":"1970-01-01T00:00:02.000000001Z"}""")
        assertEquals(Instant.ofEpochSecond(0, 1), request.start)
        val seconds = PersonalContextTimeUnit.SECONDS.toBounds(request.start, request.end)
        assertEquals(1L, seconds.startInclusive)
        assertEquals(3L, seconds.endExclusive)
        val milliseconds = PersonalContextTimeUnit.MILLISECONDS.toBounds(request.start, request.end)
        assertEquals(1L, milliseconds.startInclusive)
        assertEquals(2001L, milliseconds.endExclusive)
        val negative = PersonalContextTimeUnit.MILLISECONDS.toBounds(Instant.ofEpochSecond(-1, 999_999_999), Instant.EPOCH)
        assertEquals(0L, negative.startInclusive)
        assertEquals(0L, negative.endExclusive)
        assertEquals(Long.MIN_VALUE, PersonalContextTimeUnit.MILLISECONDS.toBounds(Instant.ofEpochMilli(Long.MIN_VALUE), null).startInclusive)
        expectInvalid { PersonalContextTimeUnit.MILLISECONDS.toBounds(Instant.ofEpochMilli(Long.MAX_VALUE).plusNanos(1), null) }
    }

    @Test fun datesRequireValidCalendarValuesOffsetsAndIncreasingRange() {
        val invalidTimes = listOf("2026-10-05", "2026-10-05T12:00:00", "2026-02-30T12:00:00Z", "2026-10-05T24:00:00Z")
        for (time in invalidTimes) {
            expectInvalid { PersonalContextRequest.parse(JSONObject().put("action", "count").put("source", "bills").put("start_time", time)) }
        }
        expectInvalid { parse("""{"action":"count","source":"bills","start_time":"2026-10-05T08:00+08:00","end_time":"2026-10-05T00:00Z"}""") }
        assertEquals(Instant.parse("2026-10-05T00:00:00Z"), parse("""{"action":"count","source":"bills","start_time":"2026-10-05T08:00+08:00"}""").start)
        assertEquals(Instant.parse("2026-10-05T00:00:00Z"), parse("""{"action":"count","source":"bills","start_time":"2026-10-05 08:00:00 +08:00"}""").start)
    }

    /**
     * 带秒的偏移（`+08:00:30`）以前被入口正则挡在外面，现在按 ISO 本来的样子收。
     *
     * 它不是歧义输入：偏移写全了，代表的时刻是唯一的。这里钉死算成哪一刻，免得日后有人把它当"垃圾"再挡一次，
     * 也免得它悄悄变成另一种解释。
     */
    @Test fun anOffsetWithSecondsIsAcceptedAndBoundsOnTheInstantItStates() {
        val request = parse("""{"action":"count","source":"bills","start_time":"2026-10-05T12:00:00+08:00:30"}""")
        assertEquals(Instant.parse("2026-10-05T03:59:30Z"), request.start)
    }

    @Test fun collectionIndexTimeCannotBeUsedAsBusinessTimeFilter() {
        val request = parse("""{"action":"search","source":"collections","sort":"oldest"}""")
        assertEquals("indexed_time", request.source?.sortField)
        assertEquals("indexed", request.source?.sortTimeKind)
        expectInvalid { parse("""{"action":"count","source":"collections","start_time":"2026-01-01T00:00Z"}""") }
    }

    /**
     * #148：入口必须认出口发出去的那一列。
     *
     * `search_personal_data` 的结果里 `*_local`/`queried_at` 是空格分隔、偏移跟在后面，而这里原先是一条
     * 只认带 `T` 的 ISO 的正则——模型照抄自己看到的写法回填 `start_time`，反被我们判成非法参数。
     */
    @Test fun theLocalColumnShapeIsAcceptedAndMeansTheSameInstantAsIso() {
        val millis = 1_764_123_456_000L
        listOf(
            "本家写法（出口发出去的样子）" to DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS),
            "带 T 的 ISO（一直承诺的写法）" to iso(millis),
            "整分钟的 ISO（格式自己会省掉秒）" to iso(1_764_123_420_000L),
        ).forEach { (which, value) ->
            val expected = if (which.startsWith("整分钟")) 1_764_123_420_000L else millis
            val request = PersonalContextRequest.parse(
                JSONObject().put("action", "count").put("source", "bills").put("start_time", value),
            )
            assertEquals("$which：要落进它代表的那一刻，实际=$value", Instant.ofEpochMilli(expected), request.start)
        }
    }

    /** 拒掉的写法要把认什么一起说清，否则模型只会换个猜法再试一次。 */
    @Test fun aRefusedTimeNamesBothAcceptedShapes() {
        listOf(
            "只给日期" to "2026-10-05",
            "裸 epoch 毫秒" to "1764123456000",
            "没写偏移" to "2026-10-05 08:00:00",
        ).forEach { (which, value) ->
            try {
                PersonalContextRequest.parse(
                    JSONObject().put("action", "count").put("source", "bills").put("start_time", value),
                )
                throw AssertionError("$which 这种写法不该被收：$value")
            } catch (error: PersonalContextArgumentException) {
                assertEquals("$which：该报参数无效", "INVALID_ARGUMENT", error.code)
                assertTrue(
                    "$which：报错要点名两种合法写法，实际=${error.message}",
                    DeviceLocalTime.EXAMPLE in error.message.orEmpty() && "ISO" in error.message.orEmpty(),
                )
            }
        }
    }

    private fun iso(millis: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun parse(json: String) = PersonalContextRequest.parse(JSONObject(json))
    private fun expectInvalid(block: () -> Unit) {
        try {
            block()
            throw AssertionError("invalid request accepted")
        } catch (error: PersonalContextArgumentException) {
            assertEquals("INVALID_ARGUMENT", error.code)
            assertTrue(error.message.orEmpty().isNotBlank())
        }
    }
}
