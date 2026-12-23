package io.github.mangi.eta.ui.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.ui.state.TerminalOutputWindow

/**
 * 终端面板一块输出的显示窗口：装不下时留头也留尾，并说清中间少了多少。
 *
 * 只留页首的话有两件事会同时发生：长命令的末尾进不了面板（失败信息一般写在末尾），
 * 而且面板到上限后一个字也不再变——看着像命令卡住。留头留尾各占一份预算，两件事才都不成立。
 */
class TerminalOutputWindowTest {
    @Test
    fun outputWithinBudgetShowsWhole() {
        val window = TerminalOutputWindow(headBudget = 10, tailBudget = 10)
        window.append("alpha\n")
        window.append("beta\n")
        assertEquals("alpha\nbeta\n", window.render(GAP_LINE))
        assertEquals(0, window.droppedChars)
    }

    @Test
    fun theTailWindowFillsBeforeAnythingCountsAsOmitted() {
        val window = TerminalOutputWindow(headBudget = 10, tailBudget = 20)
        window.append("0123456789abcdefghij")
        assertEquals("页首给满之后的那一段先进页尾窗口，此时还什么都没有少", "0123456789abcdefghij", window.render(GAP_LINE))
        assertEquals(0, window.droppedChars)
        assertFalse("没有字符被省略就不许多出一行说明", window.render(GAP_LINE).contains(GAP_LINE))
    }

    @Test
    fun theHeadKeepsTheBeginningAndTheTailTheEnd() {
        val window = TerminalOutputWindow(headBudget = 8, tailBudget = 8)
        "0123456789abcdefghijklmn".chunked(3).forEach(window::append)
        val view = window.render(GAP_LINE)
        assertTrue("页首那段是命令的开头：\n$view", view.startsWith("01234567"))
        assertTrue("命令的末尾必须留在面板里，失败信息一般写在那里：\n$view", view.endsWith("ghijklmn"))
        assertEquals(24 - 8 - 8, window.droppedChars)
    }

    @Test
    fun theGapLineSitsBetweenTheTwoParts() {
        val window = TerminalOutputWindow(headBudget = 4, tailBudget = 4)
        window.append("0123456789ab")
        val view = window.render(GAP_LINE)
        assertEquals("0123\n$GAP_LINE\n89ab", view)
        assertEquals(4, window.droppedChars)
        assertEquals("省略说明只许出现一次", 1, view.split(GAP_LINE).size - 1)
    }

    @Test
    fun laterOutputReplacesTheMiddleNotTheEnd() {
        val window = TerminalOutputWindow(headBudget = 4, tailBudget = 4)
        window.append("01234567")
        window.append("89abcdef")
        val view = window.render(GAP_LINE)
        assertEquals("0123", view.substringBefore(GAP_LINE).trimEnd())
        assertTrue("窗口继续滚动时，最后到达的那一段要一直看得见：\n$view", view.endsWith("cdef"))
        assertEquals(8, window.droppedChars)
    }

    private companion object {
        const val GAP_LINE = "中间若干字符未显示"
    }
}
