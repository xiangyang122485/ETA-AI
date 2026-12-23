package io.github.mangi.eta.core

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 勿扰在机上有**两套编号**，#149 抓到的就是把两套抄成了一张表：
 * 本机 2026-10-30 逐档 `cmd notification set_dnd` 一遍、同时读 `dumpsys notification` 量到的对照是
 * `zen_mode` 0=OFF、1=IMPORTANT（优先事项）、**2=NO_INTERRUPTIONS（全部静音）**、**3=ALARMS（仅闹钟）**，
 * 而公开档位是 1=ALL、2=PRIORITY、3=NONE、4=ALARMS——顺序都不一样。
 * 旧代码拿公开那张表去念内部的数字，于是"设为仅闹钟"读回 3 被念成"全部静音"、判成失败，反之亦然。
 *
 * 这张表只解释 `currentInterruptionFilter`。下面的判据全部围绕"两套不许再混"来钉，
 * 数字逐个写死：它们出自本机 android-36 `javap -constants`，平台一旦改了档位，这条要红在这里，
 * 而不是让工具悄悄给出反的结论。
 */
class DeviceDisturbLegendTest {

    @Test
    fun everyModeRoundTripsThroughThePublicFilterAxis() {
        DeviceDisturbLegend.MODES.forEach { mode ->
            val filter = DeviceDisturbLegend.filterFor(mode)
            assertTrue("$mode 没有对应的公开档位", filter != null)
            assertEquals("$mode 写下去再读回来不是同一档", mode, DeviceDisturbLegend.filterName(filter))
            assertTrue("$mode 缺了给人看的档位名", DeviceDisturbLegend.label(mode) != null)
        }
    }

    @Test
    fun theNumbersAreTheOnesThisDeviceActuallyUses() {
        val expected = mapOf(
            "off" to 1,
            "priority" to 2,
            "silent" to 3,
            "alarms" to 4,
        )
        expected.forEach { (mode, number) ->
            val filter = requireNotNull(DeviceDisturbLegend.filterFor(mode))
            assertEquals("$mode 的档位数字不符", number, filter)
        }
        // 同一批数字也必须是平台常量本身——常量改了就说明这张表该重抄，别拿旧印象继续判。
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, requireNotNull(DeviceDisturbLegend.filterFor("off")))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_NONE, requireNotNull(DeviceDisturbLegend.filterFor("silent")))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, requireNotNull(DeviceDisturbLegend.filterFor("priority")))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, requireNotNull(DeviceDisturbLegend.filterFor("alarms")))
    }

    @Test
    fun commandTokensAreTheWordsThisDeviceAccepts() {
        // 本机 `cmd notification help` 原文：set_dnd [on|none (same as on)|priority|alarms|all|off (same as all)]
        // 注意方向：要"放开"发的是 all，要"全部静音"发的是 none。填反一次就是整条勿扰判错。
        assertEquals("all", DeviceDisturbLegend.commandToken("off"))
        assertEquals("none", DeviceDisturbLegend.commandToken("silent"))
        assertEquals("priority", DeviceDisturbLegend.commandToken("priority"))
        assertEquals("alarms", DeviceDisturbLegend.commandToken("alarms"))
        // help 里的 `on` 与 `off` 是同义词，但我们的入参只认四个档名：认不出的词要拒绝，不许顺手猜一个档位。
        assertNull(DeviceDisturbLegend.commandToken("on"))
        assertNull(DeviceDisturbLegend.commandToken(""))
        assertNull(DeviceDisturbLegend.filterFor("OFF"))
    }

    @Test
    fun aFilterWeDoNotRecogniseGetsNoInventedName() {
        listOf(null, 0, 5, -1).forEach { filter ->
            assertNull("档位 $filter 本机没有定义，不该被翻译成名字", DeviceDisturbLegend.filterName(filter))
        }
        assertNull(DeviceDisturbLegend.label("alarms "))
    }

    /**
     * 地基里再长出"按 zen_mode 的数字翻译档位"的成员，就是第二次踩同一个坑。
     * 这条走反射而不是扫源码：注释里讨论 `ZEN_MODE_*` 是必要的（它记着为什么不许翻译），扫文本会假红。
     */
    @Test
    fun nothingInThisLegendDecodesTheInternalZenNumbers() {
        val members = buildList {
            DeviceDisturbLegend::class.java.declaredMethods.forEach { add(it.name.lowercase()) }
            DeviceDisturbLegend::class.java.declaredFields.forEach { add(it.name.lowercase()) }
        }
        assertTrue("这套图只许解释公开档位，不该有按 zen_mode 数字翻译的入口：$members", members.none { "zen" in it })
    }

    @Test
    fun theNoteNamesBothAxesAndCarriesTheMeasuredZenTable() {
        val note = DeviceDisturbLegend.legendNote()
        // 口径写成客观陈述（「不同序」＋把数字代入的后果），不写成命令式：#176 之后说明里不留「不许」。
        listOf("currentInterruptionFilter", "zen_mode", "两套编号不同序").forEach {
            assertTrue("给模型的口径里少了「$it」：$note", it in note)
        }
        // 内部那套编号的对照是本机逐档量出来的，写进口径就要钉住：念反一次，模型看到的"仅闹钟"其实是"全部静音"。
        assertTrue("zen_mode 2 应是全部静音：$note", "2=全部静音" in note)
        assertTrue("zen_mode 3 应是仅闹钟：$note", "3=仅闹钟" in note)
        assertTrue("公开档位 4 应是仅闹钟：$note", "4=仅闹钟" in note)
        assertTrue("公开档位 3 应是全部静音：$note", "3=全部静音" in note)
        // 判定只认公开那一套：这句不许被删掉，删了就等于把翻译权又交回给内部数字。
        assertTrue("口径没写明以哪套为准：$note", "判定以 currentInterruptionFilter 为准" in note)
    }
}
