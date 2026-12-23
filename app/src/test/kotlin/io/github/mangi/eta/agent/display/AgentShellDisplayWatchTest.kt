package io.github.mangi.eta.agent.display

import io.github.mangi.eta.agent.display.AgentShellDisplayWatch.Reading
import io.github.mangi.eta.agent.display.AgentShellDisplayWatch.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 屏侧观察的判定：只有「从有到没有」和「屏整块没了」才出声，其余一律不打扰模型。
 * 这条提醒的全部意义是「别再补一条 Shell 去修」，所以一次误报就会把模型推回它本来就走错的路。
 */
class AgentShellDisplayWatchTest {

    private val calculator = setOf("com.android.bbkcalculator")

    private val withApp = Reading(172, appWindows = 1, packages = calculator)

    @Test
    fun `apps vanished from the agent display is reported`() {
        assertEquals(Verdict.APPS_GONE, AgentShellDisplayWatch.verdict(withApp, Reading(172, 0, emptySet()), false))
    }

    @Test
    fun `display gone is reported`() {
        assertEquals(Verdict.DISPLAY_GONE, AgentShellDisplayWatch.verdict(withApp, null, false))
    }

    @Test
    fun `a parked app does not hide a display that is actually gone`() {
        // 降载只搬任务、不搬屏：屏真没了的时候 parked 不能再把结论吞掉。
        // note() 就是按这条把「一块 eta-vd 屏都不存在」直接判成 DISPLAY_GONE 的。
        assertEquals(Verdict.DISPLAY_GONE, AgentShellDisplayWatch.verdict(withApp, null, true))
    }

    @Test
    fun `a different display id counts as the agent display being gone`() {
        assertEquals(Verdict.DISPLAY_GONE, AgentShellDisplayWatch.verdict(withApp, Reading(173, 1, calculator), false))
    }

    @Test
    fun `apps still there says nothing`() {
        val after = Reading(172, 2, setOf("com.android.bbkcalculator", "com.android.settings"))
        assertNull(AgentShellDisplayWatch.verdict(withApp, after, false))
    }

    @Test
    fun `the app changing identity is normal`() {
        assertNull(AgentShellDisplayWatch.verdict(withApp, Reading(172, 1, setOf("com.tencent.mm")), false))
    }

    @Test
    fun `a window count read without package names is still a live display`() {
        // 包名要额外取根节点，偶发读不到；判据是窗口个数，不能因为名单空就报「应用没了」。
        assertNull(AgentShellDisplayWatch.verdict(Reading(172, 1, emptySet()), Reading(172, 1, emptySet()), false))
    }

    @Test
    fun `an empty display while the user is looking at the parked app says nothing`() {
        // 用户点开「打开虚拟屏」把应用临时搬到主屏：屏上没人是设计如此，不是这条命令干的。
        assertNull(AgentShellDisplayWatch.verdict(withApp, Reading(172, 0, emptySet()), true))
    }

    @Test
    fun `no app on the display before the command has nothing to lose`() {
        // 命令前屏就是空的（还没 launch_app），之后依旧空着，不能算这条命令的账。
        val empty = Reading(172, 0, emptySet())
        assertNull(AgentShellDisplayWatch.verdict(empty, empty, false))
    }
}
