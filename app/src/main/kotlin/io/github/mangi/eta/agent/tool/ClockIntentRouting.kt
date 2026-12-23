package io.github.mangi.eta.agent.tool

import android.content.Intent
import java.util.Calendar
import java.util.Locale

/**
 * 时钟意图的路由契约。
 *
 * 为什么单独拿出来：`set_alarm`、`set_timer` 在**非 ColorOS 机上根本不走** [io.github.mangi.eta.agent.phone.ClockOperations]
 * （`PhoneAppTools` 对这两条直接返回 null，落回这里的标准意图），所以"设闹钟"这条能力的死活取决于
 * 意图能不能被本机时钟页面认走，而不取决于那个 OPPO 专有的 provider 存在不存在。
 *
 * 钉包名和放开隐式解析是两件事：OPPO 包名在 vivo 上永远解析不到，只留钉住那一档，
 * 结果就是我们对自己手机说一句"没有可处理该请求的时钟应用"。
 *
 * **本机（vivo 测试机）实测到的时钟契约**（2026-10-28 反编译 `com.android.BBKClock` + 真机发意图）：
 * - 应答者是 `com.android.BBKClock/.alarmclock.HandleApiCalls`，清单里声明 `SET_ALARM/SHOW_ALARMS/DISMISS_ALARM/`
 *   `SNOOZE_ALARM/SET_TIMER/SHOW_TIMERS/DISMISS_TIMER` 七个标准动作，并要求调用方持
 *   `com.android.alarm.permission.SET_ALARM`（我们的清单已声明，属 normal 权限，装上即有）。
 * - 它读的 extra 键**就是** `AlarmClock.EXTRA_*` 的字面值（`javap -constants` 读 `android.jar` 与 dex 里的
 *   `const-string` 逐条对过：`EXTRA_HOUR = "android.intent.extra.alarm.HOUR"`）。**不存在"vivo 另有一套键名"**，
 *   所以这里不许再加一份"厂商别名"——那份是空动作，真正发错键名的是手工 adb 探针。
 * - 星期走 `getIntegerArrayListExtra`，取值就是 `Calendar.MONDAY…Calendar.SUNDAY`，内部再做
 *   `((d+5)%7)+1` 换成"周一=1"口径——与我们发的常量一致。这一段整体被 `try/catch` 包住，
 *   类型不对时只打一行日志就**静默不设重复**，所以星期必须在发意图之前校验掉（见 `AgentStructuredDeviceTools`）。
 * - dex 里还有一套 `alarm.operate_alarm／modify_alarm／shut_alarm／skip_once` 的私有动作（语音助手用的），
 *   本机 `cmd package query-activities/receivers/services` 查下来**一个应答者都没有**：
 *   改与删只能落到时钟 App 的界面上，别照着这些字符串造一条注定没人认的工具。
 */
internal object ClockIntentRouting {

    /** 直达创建的候选：先钉厂商标包名，钉不住再放开让系统按动作自己解析。 */
    fun direct(directIntent: Intent, clockPackage: String): List<Intent> =
        listOf(Intent(directIntent).setPackage(clockPackage), Intent(directIntent))

    /** 兜底"把页面打开"的候选，最后一条必须不带包名——vivo 的时钟认这个动作，但包名不是 OPPO 那个。 */
    fun page(action: String, clockPackage: String): List<Intent> =
        listOf(
            Intent(action)
                .setPackage(clockPackage)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )

    /** 写后读回的落点；只有 [CONFIRMED] 允许对用户说"已设好"。 */
    enum class Verification { CONFIRMED, NOT_SEEN, REGISTRY_UNREACHABLE }

    /**
     * 结果里给模型看的字段值。单独写死而不是 `name.lowercase()`：目录描述里教给模型的正是这三个字符串，
     * 以后谁改了枚举常量名，也不该把模型已经学会的契约一起改掉。
     */
    fun verificationValue(verification: Verification): String =
        when (verification) {
            Verification.CONFIRMED -> "registry_row_added"
            Verification.NOT_SEEN -> "not_seen"
            Verification.REGISTRY_UNREACHABLE -> "registry_unreachable"
        }

    /**
     * 系统闹钟登记表里是否多出一条新登记（按 `tag@origWhen` 计数比较，任一键的计数变大即算多出来）。
     *
     * 用计数而不是"after 里有没有这个键"：同一个时刻重复设时，写前写后键名完全一样，
     * 只看存在性会把"真的多建了一个"读成"没变化"。
     *
     * 键里带着 `tag`，vivo 的 tag 含用户写的标签文字——这份计数只在内存里比大小，
     * 既不进工具结果，也不进日志与 trace。
     */
    fun registrationAppeared(before: Map<String, Int>, after: Map<String, Int>): Boolean =
        after.entries.any { (key, count) -> count > (before[key] ?: 0) }

    /**
     * 受理之后该对模型说什么，取决于有没有做写后读回。
     *
     * `EXTRA_SKIP_UI` 下 Activity 起来就算 startActivity 成功，没有任何回执说明库里多了一条；
     * `verified=false` 那个字段模型很容易读成"设好了"，所以这句话要和它一起返回。
     *
     * 计时器不给核对工具是**有意的**：本机读不到计时器列表（`list_active_timers` 判死），
     * 指过去只会让模型白撞一轮。贪睡/关铃同样没有可读回的状态——登记表看不出"正在响"。
     */
    fun acknowledgement(tool: String): String =
        when (tool) {
            "set_alarm" ->
                "时钟应用已受理这次请求，但没有回执说明闹钟真的写进去了；先用 list_alarms 核对，" +
                    "未核对到不得表述为已设置成功，也不要重复设置。"
            "dismiss_alarm" ->
                "时钟应用已受理这次关铃请求；本机的 DISMISS_ALARM 会删除按启用状态匹配到的闹钟（只有一条启用时直接删），" +
                    "用 list_alarms 核对该闹钟是否存在，不要重复发送。"
            "snooze_alarm" ->
                "时钟应用已受理这次贪睡请求；本机没有能读回的响铃状态，这条不算已确认贪睡，" +
                    "如需确认请查看用户界面或屏幕，不要重复发送。"
            else ->
                "时钟应用已受理这次请求，但没有回执说明它真的建好了；这台机读不到计时器列表，" +
                    "确认结果请查看时钟应用界面，不要重复设置。"
        }

    /** [verification] 为 null 表示这条工具没有可读回的凭据（计时器、关铃、贪睡），只说受理。 */
    fun outcomeMessage(tool: String, verification: Verification?): String =
        when (verification) {
            Verification.CONFIRMED ->
                "系统闹钟登记表里已新增这条登记（写后读回核对过），可以直接向用户报已设好。"
            Verification.REGISTRY_UNREACHABLE ->
                "时钟应用已受理这次请求；此刻读不到系统闹钟登记表（要有一条特权通道），" +
                    "所以是否真写进去未经核对，用 list_alarms 核对后再报结果。"
            else -> acknowledgement(tool)
        }

    /** 直达没被认走时的兜底：打开页面这件事对"设闹钟"和"关闹钟"不是一句承诺。 */
    fun fallbackHint(tool: String): String =
        when (tool) {
            "dismiss_alarm", "snooze_alarm" ->
                "系统未确认这次关铃/贪睡，已打开时钟页面，请让用户在页面上处理"
            else -> "系统未确认直接创建，已打开时钟页面，请让用户完成确认"
        }

    /**
     * 把模型写的星期换回 Calendar 常量（周日起算 1..7，与 `AlarmClock.EXTRA_DAYS` 同一口径）；认不出返回 null。
     *
     * 目录里只声明了三位缩写，但模型写 "Monday"／"周一" 是常态。只认三位时整条 set_alarm 抛
     * IllegalArgumentException，用户看到的是"工具报错"，而不是"哪一天没听懂"。
     * 数字不收：1 既可能被当周日（Calendar 口径）也可能被当周一（ISO 口径），猜哪一种都可能把闹钟设错天。
     */
    fun calendarDay(token: String): Int? =
        CALENDAR_DAYS.entries
            .firstOrNull { (_, names) ->
                names.contains(
                    token.trim()
                        .lowercase(Locale.ROOT)
                        .removePrefix("星期")
                        .removePrefix("礼拜")
                        .removePrefix("周"),
                )
            }
            ?.key

    private val CALENDAR_DAYS = mapOf(
        Calendar.SUNDAY to setOf("sun", "sunday", "su", "日", "天"),
        Calendar.MONDAY to setOf("mon", "monday", "mo", "一"),
        Calendar.TUESDAY to setOf("tue", "tuesday", "tu", "二"),
        Calendar.WEDNESDAY to setOf("wed", "wednesday", "we", "三"),
        Calendar.THURSDAY to setOf("thu", "thursday", "th", "四"),
        Calendar.FRIDAY to setOf("fri", "friday", "fr", "五"),
        Calendar.SATURDAY to setOf("sat", "saturday", "sa", "六"),
    )
}
