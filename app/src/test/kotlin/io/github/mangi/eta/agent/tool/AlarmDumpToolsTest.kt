package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.core.AgentLogger
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析规则全部对著本机（vivo 测试机）2026-10-27 22:45 抓到的真实 `dumpsys alarm` 行写：
 * 那三行里他设的 09:00 闹钟只出现过一次，另外两行分别是 vivo 的 08:30 提前提醒和同一条闹钟的
 * "Next wake from idle" 重复段——不滤掉就会把一个人的一个闹钟报成三个。
 */
class AlarmDumpToolsTest {
    @Test
    fun realDeviceLinesYieldOneAlarmPerRealAlarm() {
        val alarms = JSONObject(
            tools(RTC_WAKEUP, PRE_ALERT, NEXT_WAKE).listAlarms(JSONObject()),
        )
        assertTrue(alarms.getBoolean("ok"))
        assertEquals("dumpsys_alarm", alarms.getString("backend"))
        assertEquals("live", alarms.getString("freshness"))
        assertEquals(1, alarms.getInt("count"))
        val alarm = alarms.getJSONArray("items").getJSONObject(0)
        assertEquals(9, alarm.getInt("hour"))
        assertEquals(0, alarm.getInt("minute"))
        assertEquals(1793149200000L, alarm.getLong("next_fire_epoch_ms"))
        // #146/#147：全树成品时间统一这一种写法，模型同一轮里不该见到带 T 的另一种。
        val nextFire = alarm.getString("next_fire")
        assertTrue(
            "next_fire 不是本家写法（yyyy-MM-dd HH:mm:ss ＋带冒号的偏移）：$nextFire",
            HOUSE_SHAPE.matches(nextFire),
        )
        assertEquals(
            "next_fire 必须与裸毫秒对上同一个时刻：$nextFire",
            1793149200000L,
            java.time.OffsetDateTime.parse(nextFire, HOUSE_FORMAT).toInstant().toEpochMilli(),
        )
        assertTrue(alarm.getBoolean("enabled"))
        assertEquals("com.android.BBKClock", alarm.getString("clock_package"))
        assertFalse(alarms.getBoolean("truncated"))
        // 这条来源看不见标签、重复星期和已停用的闹钟，模型必须读到这句才不会断言"没设过"。
        assertTrue(alarms.getString("notice").contains("看不到"))
    }

    @Test
    fun sortedByNextFireAndPaged() {
        val parsed = JSONObject(
            tools(RTC_WAKEUP, EVENING).listAlarms(JSONObject().put("limit", 1)),
        )
        val items = parsed.getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals(9, items.getJSONObject(0).getInt("hour"))
        assertTrue(parsed.getBoolean("truncated"))
    }

    /**
     * 目录里写着 `offset`（"分页起点"）和「可筛选并分页」，offset 被吞时第二页照抄第一页：
     * 模型翻几次都只看见最早那一条，还会据此报"你只有一个闹钟"。
     */
    @Test
    fun offsetContinuesWhereThePreviousPageStopped() {
        val source = tools(MORNING, RTC_WAKEUP, EVENING)
        val first = JSONObject(source.listAlarms(JSONObject().put("limit", 1)))
        assertEquals("这页起点要回显，模型才知道自己读到哪了", 0, first.optInt("offset", -1))
        assertTrue("空结果不许冒充读完了", first.optBoolean("has_more"))
        assertEquals(1, first.optInt("next_offset", -1))

        val second = JSONObject(
            source.listAlarms(JSONObject().put("limit", 1).put("offset", first.getInt("next_offset"))),
        )
        assertEquals(9, second.getJSONArray("items").getJSONObject(0).getInt("hour"))

        val third = JSONObject(
            source.listAlarms(JSONObject().put("limit", 1).put("offset", second.getInt("next_offset"))),
        )
        assertEquals(18, third.getJSONArray("items").getJSONObject(0).getInt("hour"))
        assertFalse("最后一页不许再留一个把模型绕回去的游标", third.has("next_offset"))
        assertFalse(third.optBoolean("has_more"))
    }

    /** 翻过头是"这一页没有"，不是"这条路读不动"，更不是把整份登记表判成空。 */
    @Test
    fun offsetPastTheEndIsEmptyPageNotUnreadableRegistry() {
        val parsed = JSONObject(
            tools(RTC_WAKEUP, EVENING).listAlarms(JSONObject().put("offset", 5)),
        )
        assertTrue(parsed.toString(), parsed.getBoolean("ok"))
        assertEquals(0, parsed.getInt("count"))
        assertFalse(parsed.optBoolean("has_more"))
    }

    @Test
    fun hourAndMinuteFilterTheWayTheSchemaAdvertises() {
        val source = tools(MORNING, RTC_WAKEUP, EVENING)
        assertEquals(1, JSONObject(source.listAlarms(JSONObject().put("hour", 18))).getInt("count"))
        val byMinute = JSONObject(source.listAlarms(JSONObject().put("minute", 30)))
        assertEquals(1, byMinute.getInt("count"))
        assertEquals(7, byMinute.getJSONArray("items").getJSONObject(0).getInt("hour"))
    }

    /** 越界的筛选条件悄悄放行等于把"没筛"当成"筛过"，模型会据此报出一个不存在的时间。 */
    @Test
    fun outOfRangeFiltersAreRefusedNotSilentlyIgnored() {
        val parsed = JSONObject(tools(MORNING).listAlarms(JSONObject().put("hour", 25)))
        assertFalse(parsed.toString(), parsed.optBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", parsed.getString("code"))
        assertEquals(
            "INVALID_ARGUMENT",
            JSONObject(tools(MORNING).listAlarms(JSONObject().put("offset", -1))).getString("code"),
        )
    }

    @Test
    fun repeatIntervalBecomesHumanField() {
        val alarm =
            JSONObject(tools(EVENING).listAlarms(JSONObject()))
                .getJSONArray("items")
                .getJSONObject(0)
        assertEquals(18, alarm.getInt("hour"))
        assertEquals(86400000L, alarm.getLong("repeat_interval_ms"))
    }

    @Test
    fun queryFiltersLocallyButNeverReachesTheShellCommand() {
        val channel = FakeChannel(RTC_WAKEUP, PRE_ALERT)
        val parsed =
            JSONObject(
                tools(channel)
                    .listAlarms(JSONObject().put("query", "deskclock")),
            )
        assertEquals(0, parsed.getInt("count"))
        assertTrue(parsed.getBoolean("ok"))
        // 命令是固定串：模型的关键词绝不能拼进 shell。
        assertEquals(
            "dumpsys alarm 2>/dev/null | grep -E 'procName=[A-Za-z0-9._]*[Cc]lock'",
            channel.command,
        )
        assertFalse(channel.command!!.contains("deskclock"))
    }

    @Test
    fun unreadableRegistryReportsUnavailable() {
        val parsed =
            JSONObject(
                tools(FakeChannel(RTC_WAKEUP, exitCode = 1)).listAlarms(JSONObject()),
            )
        assertFalse(parsed.getBoolean("ok"))
        assertEquals("CLOCK_DATA_UNAVAILABLE", parsed.getString("code"))
    }

    /**
     * 认不出来 ≠ 没有。这两族在真机上长得一模一样（`ok=true` + 空 `items`），
     * 但模型据此说出的话完全不同：一句是"你没设闹钟"，一句是"这条源今天读不动"。
     */
    @Test
    fun linesWeCannotParseAreNeverReportedAsNoAlarms() {
        // 系统格式漂了：procName 里有 clock（grep 命中），但没有 `origWhen N`。
        val drifted = "  RTC_WAKEUP #1: Alarm{deadbeef type 0 triggerAt 1793149200000 " +
            "tag=*walarm*:com.android.deskclock.ALARM procName=com.android.BBKClock}"
        val parsed = JSONObject(tools(drifted).listAlarms(JSONObject()))
        assertFalse(parsed.toString(), parsed.optBoolean("ok"))
        assertEquals("CLOCK_ROWS_UNRECOGNIZED", parsed.getString("code"))

        // 全是 vivo 的提前提醒行：真闹钟行一条没出现——这恰恰说明"有一个闹钟"，不是"没有"。
        val onlyPreAlert = JSONObject(tools(PRE_ALERT).listAlarms(JSONObject()))
        assertFalse(onlyPreAlert.toString(), onlyPreAlert.optBoolean("ok"))
        assertEquals("CLOCK_ROWS_UNRECOGNIZED", onlyPreAlert.getString("code"))
        assertTrue(onlyPreAlert.getString("message").contains("不能断定"))
    }

    /** 登记表真的没有时钟类 App 的行时，要照实说"这一路看不到"，而不是含糊成读不到。 */
    @Test
    fun anEmptyRegistryStillSaysWhatItCannotSee() {
        val parsed = JSONObject(tools("").listAlarms(JSONObject()))
        assertTrue(parsed.getString("notice"), parsed.getBoolean("ok"))
        assertEquals(0, parsed.getInt("count"))
        assertTrue(parsed.getString("notice"), parsed.getString("notice").contains("没有时钟类 App 登记的闹钟行"))
    }

    private fun tools(vararg lines: String) = tools(FakeChannel(*lines))

    private fun tools(channel: FakeChannel) =
        AlarmDumpTools(
            BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { false }, channel = channel),
            zone = { ZoneOffset.ofHours(8) },
        )

    private class FakeChannel(
        vararg lines: String,
        private val exitCode: Int = 0,
    ) : PrivilegedCommandChannel {
        private val output = lines.joinToString("\n")
        var command: String? = null
        override val name = "fake-adb"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            this.command = command
            return BoundedRootCommandExecutor.Result(
                exitCode = exitCode,
                stdout = output,
                stderr = "",
                timedOut = false,
                truncated = false,
            )
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private companion object {
        /** 与日历、便签、`DeviceLocalTime` 同一份格式：偏移前有一个空格。 */
        val HOUSE_FORMAT: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
        val HOUSE_SHAPE = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")

        // 他设的 09:00 闹钟，逐字来自真机。
        val RTC_WAKEUP =
            "  RTC_WAKEUP #165: Alarm{77ac6ea type 0 origWhen 1793149200000 flags 3 windowLength 0 " +
                "whenElapsed 849037592 maxWhenElapsed 849037592 repeatInterval 0 " +
                "tag=*walarm*:com.cn.google.AlertClock.ALARM_ALERT originWhenElapsed 849037592 " +
                "originWindowLength 0 setAtTime=2026-10-27 00:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"

        // vivo 替同一个闹钟另登记的 08:30 提前提醒，逐字来自真机。
        val PRE_ALERT =
            "  RTC_WAKEUP #159: Alarm{ca0024a type 0 origWhen 1793147400000 flags 5 windowLength 0 " +
                "whenElapsed 847237592 maxWhenElapsed 847237592 repeatInterval 0 " +
                "tag=*walarm*:com.vivo.bbkclock.pre.alert originWhenElapsed 847237592 " +
                "originWindowLength 0 setAtTime=2026-10-27 00:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"

        // 同一条 09:00 闹钟在"下一次唤醒"段落里又出现一次。
        val NEXT_WAKE =
            "  Next wake from idle: Alarm{77ac6ea type 0 origWhen 1793149200000 flags 3 windowLength 0 " +
                "whenElapsed 849037592 maxWhenElapsed 849037592 repeatInterval 0 " +
                "tag=*walarm*:com.cn.google.AlertClock.ALARM_ALERT originWhenElapsed 849037592 " +
                "originWindowLength 0 setAtTime=2026-10-27 00:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"

        // 合成的一条每天 18:00 的闹钟，用来验证排序与重复间隔。
        val EVENING =
            "  RTC_WAKEUP #12: Alarm{1c9f001 type 0 origWhen 1793181600000 flags 3 windowLength 0 " +
                "whenElapsed 881437592 maxWhenElapsed 881437592 repeatInterval 86400000 " +
                "tag=*walarm*:com.android.deskclock.ALARM originWhenElapsed 881437592 " +
                "originWindowLength 0 setAtTime=2026-10-27 00:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"

        // 再合成一条 07:30：分页要走三页、hour/minute 各有唯一命中才分得开。
        val MORNING =
            "  RTC_WAKEUP #7: Alarm{2b7d114 type 0 origWhen 1793143800000 flags 3 windowLength 0 " +
                "whenElapsed 843637592 maxWhenElapsed 843637592 repeatInterval 0 " +
                "tag=*walarm*:com.android.deskclock.ALARM originWhenElapsed 843637592 " +
                "originWindowLength 0 setAtTime=2026-10-27 00:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"
    }
}
