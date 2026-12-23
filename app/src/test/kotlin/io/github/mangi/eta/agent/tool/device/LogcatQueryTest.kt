package io.github.mangi.eta.agent.tool.device

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatQueryTest {
    @Test
    fun filtersWithinSampleAndReportsOmittedMatches() {
        val logText = listOf(
            "1791187200.000 42 43 I EtaTag: before boundary",
            "1791187201.000 42 43 W EtaTag: matching one",
            "1791187202.000 42 43 E EtaTag: matching two",
            "1791187203.000 99 99 E EtaTag: other pid",
            "1791187204.000 42 43 E Other: other tag",
        ).joinToString("\n")
        var command = ""
        val result = LogcatQuery { command = it; output(logText) }.execute(JSONObject()
            .put("pid", 42).put("tag", "EtaTag").put("level", "W")
            .put("since", "2026-10-05T08:00:01Z").put("max_lines", 1).put("scan_lines", 5))
        assertTrue(result.getBoolean("ok"))
        assertEquals(2, result.getInt("matched_lines"))
        assertTrue(result.getJSONArray("lines").getString(0).contains("matching two"))
        assertTrue(result.getBoolean("has_more"))
        assertTrue(result.getBoolean("scan_limited"))
        assertFalse(result.getBoolean("complete_within_scan"))
        assertFalse(result.getBoolean("history_complete"))
        assertTrue(command.contains("--pid=42"))
        assertTrue(command.contains("'EtaTag:W' '*:S'"))
        assertEquals("device", result.getString("scope"))
    }

    @Test
    fun noMatchesNeverClaimsCompleteDeviceHistory() {
        val result = LogcatQuery { output("1791187200.000 42 43 I EtaTag: unrelated") }
            .execute(JSONObject().put("query", "absent").put("scan_lines", 1))
        assertEquals(0, result.getInt("count"))
        assertTrue(result.getBoolean("scan_limited"))
        assertFalse(result.getBoolean("has_more"))
        assertFalse(result.getBoolean("history_complete"))
    }

    @Test
    fun malformedOutputAndClippedTextAreVisibleInCompleteness() {
        val result = LogcatQuery { output("unparsed record\n1791187200.000 42 43 I EtaTag: ${"x".repeat(6000)}") }
            .execute(JSONObject())
        assertEquals(1, result.getInt("unparsed_lines"))
        assertEquals(1, result.getInt("clipped_lines"))
        assertTrue(result.getBoolean("truncated"))
        assertFalse(result.getBoolean("complete_within_scan"))
        assertTrue(result.getJSONArray("lines").getString(0).length <= 4_000)
    }

    @Test
    fun continuationReadWalksOlderMatchesWithoutLoss() {
        val logText = (1..5).joinToString("\n") {
            "179118720$it.000 42 43 I EtaTag: line $it"
        }
        val query = LogcatQuery { output(logText) }
        val first = query.execute(JSONObject().put("tag", "EtaTag").put("max_lines", 2).put("scan_lines", 20))
        assertTrue(first.getBoolean("has_more"))
        // 报了 has_more 就必须给出接着读的路，否则这句话等于承认丢了内容却没法补救。
        assertEquals(2, first.getInt("next_offset_lines"))
        assertEquals(0, first.getInt("offset_lines"))
        val second = query.execute(
            JSONObject().put("tag", "EtaTag").put("max_lines", 2).put("scan_lines", 20)
                .put("offset_lines", first.getInt("next_offset_lines")),
        )
        // 最新在前：第一页是 5、4，第二页该拿到 3、2，第三页才拿到 1。
        assertEquals("line 3", second.getJSONArray("lines").getString(1).substringAfterLast(": "))
        assertEquals(4, second.getInt("next_offset_lines"))
        val third = query.execute(
            JSONObject().put("tag", "EtaTag").put("max_lines", 2).put("scan_lines", 20).put("offset_lines", 4),
        )
        assertFalse(third.getBoolean("has_more"))
        assertFalse(third.has("next_offset_lines"))
        assertEquals(1, third.getInt("count"))
        val walked = first.getJSONArray("lines").length() + second.getJSONArray("lines").length() +
            third.getJSONArray("lines").length()
        assertEquals(5, walked)
    }

    @Test
    fun invalidFiltersDoNotReachShell() {
        val query = LogcatQuery { error("不应执行命令") }
        listOf(
            JSONObject().put("tag", "x;touch /tmp/test"),
            JSONObject().put("since", "10-05 08:00:00"),
            JSONObject().put("pid", -1),
            JSONObject().put("uid", 0),
            JSONObject().put("scan_lines", 50_001),
            JSONObject().put("exclude_tags", "ok;touch /tmp/test"),
            JSONObject().put("exclude_tags", (1..9).joinToString(",") { "t$it" }),
            JSONObject().put("exclude_pids", "abc"),
        ).forEach { assertEquals("INVALID_ARGUMENT", query.execute(it).getString("code")) }
        assertEquals("USER_SCOPE_UNSUPPORTED", query.execute(JSONObject().put("user_id", 0)).getString("code"))
    }

    @Test
    fun emptySampleWithoutReadableBufferIsNotReportedAsNoMatches() {
        val commands = mutableListOf<String>()
        val result = LogcatQuery { command -> commands += command; output("") }
            .execute(JSONObject().put("tag", "Absent").put("scan_lines", 5))
        // 本机实测：adb 通道刚建立时 logcat 会回 rc=0 但零字节，这不能报成"设备上没有这条日志"。
        assertFalse(result.getBoolean("ok"))
        assertEquals("LOGCAT_SAMPLE_UNREADABLE", result.getString("code"))
        assertEquals(2, commands.size)
        // 探活也按时间取整段：`-t 20` 这种计数线在本机活环形缓冲上会回 0 行，等于把"读得到"误报成"读不到"。
        assertTrue(commands.last(), commands.last().contains("-t '2000-01-01 00:00:00.000'"))
        assertTrue(commands.last(), commands.last().contains("| tail -n 20"))
    }

    @Test
    fun emptyFilterResultWithReadableBufferStaysAnEmptyMatch() {
        val result = LogcatQuery { command ->
            // 只有探活命令带 `tail -n 20`；主查询按 scan_lines=5 收尾，必须回空才算"筛选没命中"。
            output(if (command.contains("| tail -n 20")) "1791187200.000 42 43 I EtaTag: readable" else "")
        }.execute(JSONObject().put("tag", "Absent").put("scan_lines", 5))
        assertTrue(result.getBoolean("ok"))
        assertEquals(0, result.getInt("count"))
        assertEquals(0, result.getInt("scanned_lines"))
    }

    @Test
    fun rootFailureDoesNotBecomeEmptySuccess() {
        val result = LogcatQuery { BoundedRootCommandExecutor.Result.failed("ROOT_REQUIRED") }.execute(JSONObject())
        assertFalse(result.getBoolean("ok"))
        assertEquals("ROOT_REQUIRED", result.getString("code"))
    }

    /**
     * #148：`since` 要收得下结果里 `*_local` 那列的写法，回显也用同一写法。
     *
     * 之前这里只认 `Instant.parse`（连 `+08:00` 都拒），回显又发 UTC 的 ISO：模型下一轮照抄回来的合法值
     * 会被拒，而就算换个写法筛成功了，同一轮里两种时间长相也会让它以为"筛选起点"和"结果里的时间"是两回事。
     */
    @Test
    fun theLocalColumnShapeFiltersTheSameWindowAndIsEchoedBackInThatShape() {
        val logText = listOf(
            "1791187200.000 42 43 I EtaTag: before boundary",
            "1791187201.000 42 43 W EtaTag: matching one",
            "1791187202.000 42 43 E EtaTag: matching two",
            "1791187204.000 42 43 E Other: other tag",
        ).joinToString("\n")
        val iso = "2026-10-05T08:00:01Z"
        val house = DeviceLocalTime.of(Instant.parse(iso))
        val query = LogcatQuery { output(logText) }

        val fromIso = query.execute(JSONObject().put("since", iso).put("scan_lines", 5))
        val fromHouse = query.execute(JSONObject().put("since", house).put("scan_lines", 5))

        assertTrue("本家写法该被收下而不是报参数无效：$fromHouse", fromHouse.optBoolean("ok"))
        assertEquals("两种写法筛出的边界内条数要一致", fromIso.getInt("matched_lines"), fromHouse.getInt("matched_lines"))
        assertEquals(
            "两种写法筛出的行要一致",
            fromIso.getJSONArray("lines").toString(),
            fromHouse.getJSONArray("lines").toString(),
        )
        assertEquals("回显按本家写法，和结果里其他时间列同一个长相", house, fromHouse.getString("since"))
        val lines = fromHouse.getJSONArray("lines")
        assertTrue(
            "起点那一条本身要进来（边界是包含的）：$lines",
            (0 until lines.length()).any { lines.getString(it).contains("matching one") },
        )
        assertFalse(
            "起点之前的那条不该进来：$lines",
            (0 until lines.length()).any { lines.getString(it).contains("before boundary") },
        )
    }

    @Test
    fun sinceIsPushedToTheDeviceInsteadOfOnlyTrimmingTheNewestCount() {
        var command = ""
        val result = LogcatQuery { command = it; output("1791187201.000 42 43 I EtaTag: one") }
            .execute(JSONObject().put("since", "2026-10-05T08:00:01Z").put("scan_lines", 7))
        assertTrue(result.getBoolean("ok"))
        assertEquals("since", result.getString("capture_mode"))
        // 设备自己按时间往回捞；交给 logcat 的是按本机时区换算后的本地时间，tail 只留窗口里最新的 7 行。
        val expected = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
            .format(java.time.Instant.parse("2026-10-05T08:00:01Z").atZone(java.time.ZoneId.systemDefault()))
        assertTrue(command, command.contains("-t '$expected'"))
        assertTrue(command, command.contains("| tail -n 7"))
        assertTrue(command, command.contains("| tail -c "))
    }

    @Test
    fun withoutSinceTheWholeRingIsTheCaptureWindow() {
        var command = ""
        LogcatQuery { command = it; output("1791187201.000 42 43 I EtaTag: one") }
            .execute(JSONObject())
        assertTrue(command, command.contains("-t '2000-01-01 00:00:00.000'"))
    }

    @Test
    fun excludedNoiseIsCountedAndDoesNotHideRealLines() {
        val logText = listOf(
            "1791187201.000 10 10 V ubaoime: noise a",
            "1791187202.000 10 10 V ubaoime: noise b",
            "1791187203.000 20 20 E Wechat: target a",
            "1791187204.000 10 10 V ubaoime: noise c",
            "1791187205.000 20 20 E Wechat: target b",
        ).joinToString("\n")
        val result = LogcatQuery { output(logText) }
            .execute(JSONObject().put("exclude_tags", "ubaoime").put("scan_lines", 10))
        assertTrue(result.getBoolean("ok"))
        assertEquals(3, result.getInt("excluded_lines"))
        assertEquals(2, result.getInt("matched_lines"))
        assertEquals(2, result.getInt("count"))
        assertEquals("""["ubaoime"]""", result.getJSONArray("exclude_tags").toString())
        val lines = result.getJSONArray("lines")
        assertTrue((0 until lines.length()).all { lines.getString(it).contains("Wechat") })
    }

    @Test
    fun uidFilterReachesTheDeviceAndIsEchoed() {
        var command = ""
        val result = LogcatQuery { command = it; output("1791187201.000 42 43 I EtaTag: one") }
            .execute(JSONObject().put("uid", 10123))
        assertTrue(command, command.contains("--uid=10123"))
        assertEquals(10123, result.getInt("uid"))
    }

    @Test
    fun aCaptureCutByTheByteLimitIsNotReportedAsComplete() {
        val result = LogcatQuery { output("x".repeat(1_900_000)) }
            .execute(JSONObject().put("max_lines", 5))
        assertTrue("按字节截断要计入样本不完整", result.getBoolean("capture_byte_capped"))
        assertTrue(result.getBoolean("scan_limited"))
        assertTrue(result.getBoolean("truncated"))
        assertFalse(result.getBoolean("complete_within_scan"))
    }

    private fun output(text: String) = BoundedRootCommandExecutor.Result(0, text, "", false, false)
}
