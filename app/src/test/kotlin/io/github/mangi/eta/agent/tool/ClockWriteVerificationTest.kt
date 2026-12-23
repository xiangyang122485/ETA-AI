package io.github.mangi.eta.agent.tool

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * `set_alarm` 说"已设好"之前必须能读出证据。
 *
 * 时钟是 `startActivity` 受理的：`EXTRA_SKIP_UI` 下 Activity 起来就算成功，系统不给任何回执。
 * 装机版把 `verified` 硬写成 false、又把"受理"讲得像结果，模型照着就报"闹钟设好了"——
 * 这台机今天靠 `dumpsys alarm` 的登记表读得到新增登记（2026-10-28 实测：用对 extra 之后
 * 2 秒内该时刻的登记从 0 行变 3 行），所以这里把写后读回接上，并把三种落点分开说。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClockWriteVerificationTest {

    @Test
    fun aFreshRegistrationIsTheOnlyThingThatLetsUsSayTheAlarmIsSet() {
        val registry = RegistryChannel(EMPTY, ALARM_ROW)
        val result =
            dispatch("set_alarm", JSONObject().put("hour", 9).put("minute", 0), registry, privileged = true)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue(result.getBoolean("verified"))
        assertEquals("registry_row_added", result.getString("verification"))
        assertTrue(result.getString("message"), result.getString("message").contains("核对过"))
        // 登记表里的 tag 带着用户写的闹钟标签：那份计数只在内存里比大小，一个字都不许流进结果。
        assertFalse(result.toString(), result.toString().contains(USER_LABEL_IN_TAG))
    }

    /** 没人读回就等于没建成：受理过、但登记表没动静，这句就不能说成"已设好"。 */
    @Test
    fun aDispatchThatChangedNothingInTheRegistryStaysUnverified() {
        val registry = RegistryChannel(EMPTY, EMPTY, EMPTY, EMPTY)
        val result =
            dispatch("set_alarm", JSONObject().put("hour", 9).put("minute", 0), registry, privileged = true)
        assertTrue(result.getBoolean("ok"))
        assertFalse(result.getBoolean("verified"))
        assertEquals("not_seen", result.getString("verification"))
        // 判据是"有没有给出可报成功的许可"：未核对那句里也出现"已设好"三个字，但它是"别说已设好"。
        assertFalse(result.getString("message"), result.getString("message").contains("可以直接向用户报已设好"))
        assertTrue(result.getString("message"), result.getString("message").contains("list_alarms"))
        // 一次写后读回最多三趟：写侧等久了，模型那轮就白占着通道。
        assertTrue("写前一次 + 读回三次", registry.calls == 4)
    }

    /**
     * 读不到登记表 ≠ 闹钟没建成，这两件事必须各说各的。
     *
     * 这条是"读不到当成没有"那一族缺陷的第五形态：拿 false 当证据，模型就会去劝用户"你没设上"。
     */
    @Test
    fun anUnreadableRegistryIsReportedAsUnreadableNotAsFailure() {
        val result =
            dispatch("set_alarm", JSONObject().put("hour", 9).put("minute", 0), null, privileged = false)
        assertTrue("受理这件事仍然成立，不许因为读不回就改口说失败", result.getBoolean("ok"))
        assertFalse(result.getBoolean("verified"))
        assertEquals("registry_unreachable", result.getString("verification"))
        assertTrue(result.getString("message"), result.getString("message").contains("读不到"))
        assertFalse(result.getString("message"), result.getString("message").contains("已设好"))
    }

    /** 计时器没有对应登记表（`list_active_timers` 判死）：不许为它白等三趟读回。 */
    @Test
    fun aTimerDoesNotWaitOnARegistryItCannotRead() {
        val registry = RegistryChannel(EMPTY)
        val result =
            dispatch("set_timer", JSONObject().put("duration_seconds", 600), registry, privileged = true)
        assertTrue(result.getBoolean("ok"))
        assertTrue("计时器一条都不该读登记表", registry.calls == 0)
        assertFalse(result.toString(), result.has("verification"))
        assertFalse(result.getBoolean("verified"))
        assertTrue(result.getString("message"), result.getString("message").contains("时钟应用界面"))
    }

    /** 关铃/贪睡是真接口，但没有可读回的响铃状态：受理不许被读成"已经关掉了"。 */
    @Test
    fun dismissingARingingAlarmReportsAcceptanceNotClosure() {
        val registry = RegistryChannel(EMPTY)
        val result = dispatch("dismiss_alarm", JSONObject(), registry, privileged = true)
        assertEquals("direct", result.getString("mode"))
        assertTrue(result.getBoolean("ok"))
        assertFalse(result.getBoolean("verified"))
        assertTrue("关铃不该去轮询闹钟登记表", registry.calls == 0)
        // 本机 DISMISS_ALARM 是删行：受理话术要说清这层风险，并把核对指向 list_alarms。
        assertTrue(result.getString("message"), result.getString("message").contains("受理"))
        assertTrue(result.getString("message"), result.getString("message").contains("list_alarms"))
        assertFalse(result.getString("message"), result.getString("message").contains("已设好"))
    }

    /**
     * 一次真实的派发：本机没有 `com.coloros.alarmclock`，钉包名那一档解析不到，
     * 只有放开后的隐式解析能命中——这里挂一个包名不是 OPPO 那个的合成时钟页面。
     */
    private fun dispatch(
        tool: String,
        args: JSONObject,
        channel: PrivilegedCommandChannel?,
        privileged: Boolean,
    ): JSONObject {
        val context: Context = RuntimeEnvironment.getApplication()
        val clock = ComponentName("com.example.clock", "com.example.clock.AlarmActivity")
        val packageManager = shadowOf(context.packageManager)
        packageManager.addActivityIfNotPresent(clock)
        listOf(
            AlarmClock.ACTION_SET_ALARM,
            AlarmClock.ACTION_SET_TIMER,
            AlarmClock.ACTION_SHOW_ALARMS,
            AlarmClock.ACTION_SHOW_TIMERS,
            AlarmClock.ACTION_DISMISS_ALARM,
            AlarmClock.ACTION_SNOOZE_ALARM,
        ).forEach { action ->
            // 真机时钟页面都带 DEFAULT 这条类别：`Intent.resolveActivity` 用的是 MATCH_DEFAULT_ONLY，
            // 少了它这里就永远解析不到，测试会变成"验不了"而不是"代码有问题"。
            packageManager.addIntentFilterForActivity(
                clock,
                IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) },
            )
        }
        BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { privileged }, channel = channel).use { root ->
            val content =
                AgentStructuredDeviceTools(
                    context,
                    NoOpLogger,
                    root,
                    rootAvailable = { privileged },
                ).execute(tool, args)!!.content
            return JSONObject(content)
        }
    }

    /** 按调用次序依次吐出给定的输出，用完重复最后一条；`calls` 用来量这条能力花了多少趟通道。 */
    private class RegistryChannel(private val outputs: List<String>) : PrivilegedCommandChannel {
        constructor(vararg outputs: String) : this(outputs.toList())

        var calls = 0
        override val name = "fake-adb"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            val stdout = outputs[minOf(calls, outputs.lastIndex)]
            calls++
            return BoundedRootCommandExecutor.Result(
                exitCode = 0,
                stdout = stdout,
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
        const val EMPTY = ""

        /** 他原来没有闹钟，是我们刚设的那条让登记表多出一行；行式逐字照本机 2026-10-27 的写法。 */
        const val USER_LABEL_IN_TAG = "接小孩"
        val ALARM_ROW =
            "  RTC_WAKEUP #165: Alarm{77ac6ea type 0 origWhen 1793149200000 flags 3 windowLength 0 " +
                "whenElapsed 849037592 maxWhenElapsed 849037592 repeatInterval 0 " +
                "tag=*walarm*:闹钟-$USER_LABEL_IN_TAG originWhenElapsed 849037592 " +
                "originWindowLength 0 setAtTime=2026-10-28 17:40:48 " +
                "procName=com.android.BBKClock com.android.BBKClock}"
    }
}
