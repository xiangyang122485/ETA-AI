package io.github.mangi.eta.agent.tool

import android.content.Intent
import android.provider.AlarmClock
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import java.util.Calendar
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `set_alarm` 在他这台 vivo 上走的是**标准时钟意图**，不是 `ClockOperations` 那个 OPPO 专有接口
 * （`PhoneAppTools.kt:43-45` 对 `set_alarm`／`list_alarms` 返回 null，落回 `AgentStructuredDeviceTools`）。
 * 所以这条能力的死活只取决于：意图能不能被本机时钟页面认走。
 *
 * 装机版两处都偏了：
 * 1. 兜底"打开闹钟页面"的两条候选（带包名的 intent、`getLaunchIntentForPackage`）**都钉在
 *    `com.coloros.alarmclock`** 上——本机没这个包，两条永远解析不到，于是回一句
 *    "没有可处理该请求的时钟应用"，说的其实是"我们钉的那个包名不在这台机上"。
 * 2. 直达成功只给 `verified=false`，没有任何一句话告诉模型"受理≠建成、该去哪核对"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClockIntentRoutingTest {

    @Test
    fun thePageFallbackKeepsAnUnpinnedCandidateForOtherManufacturers() {
        val routes = ClockIntentRouting.page(AlarmClock.ACTION_SHOW_ALARMS, OPPO_CLOCK)
        assertEquals(2, routes.size)
        assertEquals(OPPO_CLOCK, routes[0].`package`)
        assertNull("钉不住厂商包名时还必须给一次隐式解析的机会", routes[1].`package`)
        assertEquals(AlarmClock.ACTION_SHOW_ALARMS, routes[1].action)
        assertTrue(
            routes[1].flags and Intent.FLAG_ACTIVITY_NEW_TASK == Intent.FLAG_ACTIVITY_NEW_TASK,
        )
    }

    @Test
    fun theCreateIntentTriesThePinnedClockBeforeFallingBackToImplicitResolution() {
        val setAlarm =
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, 9)
                .putExtra(AlarmClock.EXTRA_MINUTES, 30)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .putIntegerArrayListExtra(
                    AlarmClock.EXTRA_DAYS,
                    arrayListOf(Calendar.MONDAY, Calendar.FRIDAY),
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val routes = ClockIntentRouting.direct(setAlarm, OPPO_CLOCK)
        assertEquals(2, routes.size)
        assertEquals(OPPO_CLOCK, routes[0].`package`)
        assertNull(routes[1].`package`)
        // 复制意图不能丢参数：丢了时间就等于把"9:30"发成了一个没有任何 extra 的空请求，
        // 丢了 EXTRA_DAYS 就等于把"每周一和周五"发成只响一次。
        routes.forEach { route ->
            assertEquals(9, route.extras?.getInt(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(30, route.extras?.getInt(AlarmClock.EXTRA_MINUTES, -1))
            assertEquals(true, route.extras?.getBoolean(AlarmClock.EXTRA_SKIP_UI))
            assertEquals(
                listOf(Calendar.MONDAY, Calendar.FRIDAY),
                route.extras?.getIntegerArrayList(AlarmClock.EXTRA_DAYS),
            )
        }
    }

    @Test
    fun anAcceptedIntentSaysWhereToVerifyInsteadOfLeavingVerifiedFalseAlone() {
        val alarm = ClockIntentRouting.acknowledgement("set_alarm")
        assertTrue(alarm, alarm.contains("list_alarms"))
        assertTrue(alarm, alarm.contains("受理"))
        // 计时器在本机没有可读的列表（list_active_timers 判死），不许把它指到一条查不到的工具上。
        val timer = ClockIntentRouting.acknowledgement("set_timer")
        assertTrue(timer, !timer.contains("list_active_timers"))
    }

    @Test
    fun repeatDaysAcceptTheWaysAModelActuallyWritesThem() {
        // 目录里只声明三位缩写，实际收到的写法是全称和中文；这些都必须落回正确的 Calendar 常量。
        assertEquals(Calendar.MONDAY, ClockIntentRouting.calendarDay("mon") ?: -1)
        assertEquals(Calendar.MONDAY, ClockIntentRouting.calendarDay(" Monday ") ?: -1)
        assertEquals(Calendar.TUESDAY, ClockIntentRouting.calendarDay("Tuesday") ?: -1)
        assertEquals(Calendar.WEDNESDAY, ClockIntentRouting.calendarDay("周三") ?: -1)
        assertEquals(Calendar.SATURDAY, ClockIntentRouting.calendarDay("星期六") ?: -1)
        assertEquals(Calendar.SUNDAY, ClockIntentRouting.calendarDay("星期天") ?: -1)
        assertEquals(Calendar.SUNDAY, ClockIntentRouting.calendarDay("礼拜日") ?: -1)
        // 数字两边都说得通（1 既像周日又像周一），猜错就是把闹钟设到别的日子；认不出宁可让调用方拒掉。
        assertNull(ClockIntentRouting.calendarDay("1"))
        assertNull(ClockIntentRouting.calendarDay("周末"))
        assertNull(ClockIntentRouting.calendarDay(""))
    }

    /**
     * 写后读回比的是"某个 `(tag, origWhen)` 多出一条"，不是"这个键在不在"。
     *
     * 他原来就有 09:00，再设一个 09:00 时登记表里的键一模一样：只看存在性会把真建成的一次读成"没变化"，
     * 模型接着就去劝用户重设——那会设出第三个。
     */
    @Test
    fun theSameTimeTwiceStillCountsAsANewRegistration() {
        val key = "*walarm*:com.cn.google.AlertClock.ALARM_ALERT@1793149200000"
        assertFalse(ClockIntentRouting.registrationAppeared(mapOf(key to 1), mapOf(key to 1)))
        assertTrue(ClockIntentRouting.registrationAppeared(mapOf(key to 1), mapOf(key to 2)))
        assertTrue(ClockIntentRouting.registrationAppeared(emptyMap(), mapOf(key to 1)))
        assertFalse(
            "读回时少了一条不算「多了一条」，那是系统自己清掉了登记",
            ClockIntentRouting.registrationAppeared(mapOf(key to 2), mapOf(key to 1)),
        )
    }

    /** 只有读回确认过的那一档准给出"可以报已设好"的许可；另外两档说的是"没核对"，不是"没建成"。 */
    @Test
    fun onlyAConfirmedReadbackIsAllowedToSayTheAlarmIsSet() {
        // 判据是"有没有给出可报成功的许可"这句话，不能只查"已设好"四个字：
        // 未核对那句写的是「核对不到就别说已设好」——它含同样的字，意思正相反，一刀切会把自己拦掉。
        val permission = "可以直接向用户报已设好"
        val confirmed = ClockIntentRouting.outcomeMessage("set_alarm", CONFIRMED)
        assertTrue(confirmed, confirmed.contains(permission))
        assertTrue(confirmed, confirmed.contains("核对过"))
        listOf(NOT_SEEN, REGISTRY_UNREACHABLE).forEach { outcome ->
            val message = ClockIntentRouting.outcomeMessage("set_alarm", outcome)
            assertFalse(outcome.name, message.contains(permission))
        }
        assertTrue(
            ClockIntentRouting.outcomeMessage("set_alarm", REGISTRY_UNREACHABLE).contains("读不到"),
        )
        // 贪睡/关铃没有可读回的凭据，那两句话也不许给出报成功的许可。
        listOf("dismiss_alarm", "snooze_alarm", "set_timer").forEach { tool ->
            assertFalse(tool, ClockIntentRouting.acknowledgement(tool).contains(permission))
        }
        assertTrue(ClockIntentRouting.acknowledgement("snooze_alarm").contains("受理"))
        // 本机 DISMISS_ALARM 的实现是删行（HandleApiCalls.a → c.z），不是"只关这一次响铃"：
        // 受理话术必须把这层风险说出来，否则模型会把"已受理"讲成"明早还会响"。
        assertTrue(ClockIntentRouting.acknowledgement("dismiss_alarm").contains("删除"))
    }

    /**
     * 结果里给模型的三个字符串是对外契约，目录描述教给模型的也是它们。
     *
     * 枚举常量改名不该顺带把契约改掉（所以值写死在 `verificationValue` 里），这一条保证两边不打架。
     */
    @Test
    fun theCatalogTeachesExactlyTheVerificationValuesTheToolEmits() {
        val description = catalogDescription("set_alarm")
        listOf(
            ClockIntentRouting.verificationValue(CONFIRMED),
            ClockIntentRouting.verificationValue(NOT_SEEN),
            ClockIntentRouting.verificationValue(REGISTRY_UNREACHABLE),
        ).forEach { value ->
            assertTrue("目录里没教模型认 $value", description.contains(value))
        }
        assertFalse(
            "关铃这条没有读回，目录里不许提登记表核对",
            catalogDescription("dismiss_alarm").contains("registry_row_added"),
        )
        // 目录描述同样是对外契约：本机 DISMISS_ALARM 会删行，且唯一能核对的是 list_alarms。
        val dismissDescription = catalogDescription("dismiss_alarm")
        assertTrue("目录没讲 DISMISS_ALARM 会删行", dismissDescription.contains("deletes"))
        assertTrue("目录没把核对指向 list_alarms", dismissDescription.contains("list_alarms"))
    }

    private fun catalogDescription(name: String): String =
        JSONArray()
            .also {
                AgentDeviceToolCatalog.appendTo(
                    it,
                    directTools = true,
                    sensitiveReadTools = false,
                    sensitiveActionTools = false,
                )
            }
            .let { tools ->
                (0 until tools.length())
                    .map(tools::getJSONObject)
                    .firstOrNull { it.getJSONObject("function").optString("name") == name }
                    ?.getJSONObject("function")
                    ?.getString("description")
                    ?: error("目录里没有 $name 这条工具")
            }

    private companion object {
        /** 合成包名：只用来检查"钉住"和"放开"两档候选的差别，不是他手机上的任何应用。 */
        const val OPPO_CLOCK = "com.example.clock"

        val CONFIRMED = ClockIntentRouting.Verification.CONFIRMED
        val NOT_SEEN = ClockIntentRouting.Verification.NOT_SEEN
        val REGISTRY_UNREACHABLE = ClockIntentRouting.Verification.REGISTRY_UNREACHABLE
    }
}
