package io.github.mangi.eta.core

import android.app.NotificationManager

/**
 * 勿扰在机上有两套编号，以前被当成一张表写，于是"仅闹钟"和"全部静音"在模型看到的数字里对调。
 *
 * - **判定只用公开常量那一套**：`NotificationManager.currentInterruptionFilter`
 *   （本机 `javap -constants android.jar` 实测：ALL=1、PRIORITY=2、NONE=3、ALARMS=4、UNKNOWN=0）。
 *   写通道 `cmd notification set_dnd` 改的也是这一档，所以写入前后都读它，`expected` 与 `before/after` 才在同一根轴上。
 * - **系统列 `zen_mode` 只当原始诊断值带着走，不从这里翻译**：它的数值档位（`ZEN_MODE_*`）在 android-36 的 `android.jar`
 *   里**不是公开成员**（同一次 javap 里只查得到 `INTERRUPTION_FILTER_*`）。但本机 `dumpsys notification` 会把
 *   `mInterruptionFilter` 与 `mZenMode` **并排印出来**，2026-10-30 逐档设一遍量到对照：
 *   `zen_mode` 0=ZEN_MODE_OFF、1=ZEN_MODE_IMPORTANT_INTERRUPTIONS、2=ZEN_MODE_NO_INTERRUPTIONS、3=ZEN_MODE_ALARMS
 *   （对应公开档位 1/2/3/4）。也就是说这两套编号**顺序都不一样**——以前代码正是拿公开那张表去念内部的数字，
 *   于是"仅闹钟"被念成"全部静音"。对照表写进 [legendNote] 给模型看，判定仍只走公开那一套。
 *
 * 命令词按本机 `cmd notification help` 的原文：
 * `set_dnd [on|none (same as on)|priority|alarms|all|off (same as all)]`——`none` 是全静音、`all`/`off` 是放开。
 */
object DeviceDisturbLegend {

    /** 工具入参与结果里共用的四个档位名。 */
    val MODES = listOf("off", "priority", "alarms", "silent")

    /** `mode` → `cmd notification set_dnd` 的命令词（照本机 help 原文）。 */
    fun commandToken(mode: String): String? = when (mode) {
        "off" -> "all"
        "priority" -> "priority"
        "alarms" -> "alarms"
        "silent" -> "none"
        else -> null
    }

    /** `mode` → 应当读回来的 `currentInterruptionFilter` 档位，用公开常量而不是数字。 */
    fun filterFor(mode: String): Int? = when (mode) {
        "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
        "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
        "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
        "silent" -> NotificationManager.INTERRUPTION_FILTER_NONE
        else -> null
    }

    /** 读回来的档位 → 档位名；UNKNOWN 与自定义返回 null（说明这一档我们不认识，不猜）。 */
    fun filterName(filter: Int?): String? = when (filter) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "silent"
        else -> null
    }

    /** 档位名 → 给人看的词（写进 App 的文案走这里，别在调用处再抄一份数字表）。 */
    fun label(mode: String?): String? = when (mode) {
        "off" -> "关闭"
        "priority" -> "优先事项"
        "alarms" -> "仅闹钟"
        "silent" -> "全部静音"
        else -> null
    }

    /** 给模型看的口径说明：数字列是什么轴、另一套编号的实测对照、以及两套为什么不许互相代入。 */
    fun legendNote(): String =
        "判定用的数字是系统 currentInterruptionFilter 档位：1=全部放开、2=优先事项、3=全部静音、4=仅闹钟、0=未知；" +
            "带 _mode 后缀的列是同一档位的名称。" +
            "zen_mode 列是系统另一套内部编号，本机逐档实测对照：0=关闭、1=优先事项、2=全部静音、3=仅闹钟。" +
            "两套编号不同序——公开档位 3 对应 zen_mode 2、公开档位 4 对应 zen_mode 3——把一套的数字当成另一套会得到相邻档位；" +
            "判定以 currentInterruptionFilter 为准，zen_mode 只作原始诊断值。"
}
