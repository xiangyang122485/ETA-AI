package io.github.mangi.eta.agent.tool

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * `set_alarm` 的星期参数在装机版上有两种错法，都会把一次本该成功的设置变成用户看不懂的失败：
 *
 * 1. 只认三位缩写（"mon"…），别的写法一律抛 IllegalArgumentException——模型写 "Monday"／"周一"
 *    是常态，于是整条工具调用报错。
 * 2. `optJSONArray` 对"传了但不是数组"给 null，原来只判 null 就当没这个参数，结果是
 *    **静默把重复设置丢掉**：给用户设成一个只响一次的闹钟，还回一句 ok=true。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClockRepeatDaysTest {

    @Test
    fun chineseAndFullEnglishDaysDoNotBreakTheDispatch() {
        val result =
            JSONObject(
                dispatch(JSONObject().put("repeat_days", JSONArray().put("周一").put(" Tuesday"))),
            )
        // 这两条写法在装机版上都会整条报错（前者中文、后者全称），这里只要求一件事：
        // 校验放行、并且真的发给了一个认这个动作的时钟页面。星期本身能不能带到时钟那里，
        // 由 ClockIntentRoutingTest 在意图复制那一层验（Robolectric 记录的意图会丢 ArrayList 型 extra，
        // 在这一层读回来只能是 null，那不是缺陷）。
        assertEquals("direct", result.getString("mode"))
        assertTrue(result.getBoolean("ok"))
        assertEquals("dispatched", result.getString("status"))
    }

    @Test
    fun anUnrecognizedDayIsRefusedBeforeTheClockIsAskedToCreateAnything() {
        val result =
            JSONObject(dispatch(JSONObject().put("repeat_days", JSONArray().put("周八"))))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
        // 这句必须点名可用写法：只说"参数无效"的话，模型会原样再发一次。
        assertTrue(result.getString("message"), result.getString("message").contains("sun"))
        assertNull("被拒的请求不许已经把意图发出去", startedActivity())
    }

    @Test
    fun repeatDaysWrittenAsAStringIsNotSilentlyDroppedIntoASingleShotAlarm() {
        val result = JSONObject(dispatch(JSONObject().put("repeat_days", "mon,wed")))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
        assertNull("丢掉重复设置照样报 ok，就是把'只响一次'当成用户要的结果", startedActivity())
    }

    /**
     * 走真机那条路：本机没有 `com.coloros.alarmclock`，钉包名那一档解析不到，
     * 只有放开后的隐式解析能命中——这里挂一个**包名不是 OPPO 那个**的合成时钟页面。
     */
    private fun dispatch(args: JSONObject): String {
        val context = RuntimeEnvironment.getApplication()
        val clock = ComponentName("com.example.clock", "com.example.clock.AlarmActivity")
        val packageManager = shadowOf(context.packageManager)
        packageManager.addActivityIfNotPresent(clock)
        // 真机上的时钟页面都带 DEFAULT 这条类别——`Intent.resolveActivity` 用的是 MATCH_DEFAULT_ONLY，
        // 少了它这里就永远解析不到，测试会变成"验不了"而不是"代码有问题"。
        val alarmFilter =
            IntentFilter(AlarmClock.ACTION_SET_ALARM).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        packageManager.addIntentFilterForActivity(clock, alarmFilter)
        args.put("hour", 7).put("minute", 0)
        BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { false }).use { root ->
            return AgentStructuredDeviceTools(
                    context,
                    NoOpLogger,
                    root,
                    rootAvailable = { false },
                    colorOs = { false },
                )
                .execute("set_alarm", args)!!
                .content
        }
    }

    private fun startedActivity(): Intent? =
        shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit

        override fun info(message: String) = Unit

        override fun warn(message: String) = Unit

        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
