package io.github.mangi.eta.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「窗口树/前台窗口没读到」的回执形状：读失败不许写成一个空的读数。
 *
 * 旧写法把 `dumpsys window` 的失败与「没有焦点窗口」都摊成 `package=""`，把 `uiautomator dump`
 * 的失败摊成空节点列表；模型据此判断「前台没有应用」「屏上没有可交互节点」，接着重复等待
 * 或按上一次坐标重试。这里钉住四种回执各自长什么样。
 */
class ScreenReadOutcomeTest {

    @Test
    fun focusedWindowReadCarriesTheChannelAndNoEmptyReading() {
        val failed = FocusWindowRead.commandFailed("adb", exitCode = 1, outputChars = 0)
        assertEquals("adb", failed.getString("source"))
        assertEquals("command_failed", failed.getString("read_status"))
        assertFalse("读失败仍写出 package，等于给模型一条「前台包名为空」的读数", failed.has("package"))
        assertFalse(failed.has("component"))
        assertFalse(failed.has("raw"))
        assertTrue(failed.getString("note").contains("dumpsys window"))

        val noLine = FocusWindowRead.noFocusedWindowLine("root")
        assertEquals("no_focused_window", noLine.getString("read_status"))
        assertFalse("有输出但没焦点行，与命令失败是两种情况", noLine.getString("read_status") == failed.getString("read_status"))
        assertFalse(noLine.has("package"))

        val unavailable = FocusWindowRead.channelUnavailable()
        assertEquals("unavailable", unavailable.getString("source"))
        assertTrue(unavailable.getString("note").isNotBlank())
        assertFalse(unavailable.has("package"))
    }

    @Test
    fun successfulFocusReadKeepsTheEstablishedColumns() {
        val focused = FocusWindowRead.focused("adb", "mCurrentFocus=Window{abc}", "abc/.Main", "abc")
        assertEquals("abc/.Main", focused.getString("component"))
        assertEquals("abc", focused.getString("package"))
        assertEquals("mCurrentFocus=Window{abc}", focused.getString("raw"))
        assertFalse("读到就不该带失败标记", focused.has("read_status"))
        assertFalse(focused.has("note"))
    }

    @Test
    fun longFocusLineIsStillBounded() {
        val raw = "x".repeat(400)
        assertEquals(240, FocusWindowRead.focused("adb", raw, "c", "p").getString("raw").length)
    }

    @Test
    fun treeFailureNoteKeepsTheExitCodeInsteadOfFlatteningIt() {
        val note = ScreenReadNotes.treeDumpFailed(exitCode = 137, outputChars = 0)
        assertTrue("返回码是判断「被系统杀掉」还是「命令不存在」的唯一依据：\n$note", note.contains("137"))
        assertTrue(note.contains("uiautomator"))
        assertTrue(ScreenReadNotes.treeDumpFailed(exitCode = 1, outputChars = 24).contains("24"))
        assertTrue(ScreenReadNotes.focusReadFailed(exitCode = 127, outputChars = 0).contains("127"))
    }

    @Test
    fun distinctReasonsForDistinctTreeFailures() {
        val backend = ScreenReadNotes.TREE_BACKEND_MISSING
        val agentDisplay = ScreenReadNotes.TREE_AGENT_DISPLAY
        val dump = ScreenReadNotes.treeDumpFailed(0, 0)
        assertTrue("三条各有各的原因，摊成一句就没法区分", backend != agentDisplay && agentDisplay != dump && backend != dump)
        assertTrue(agentDisplay.contains("uiautomator"))
        assertTrue(backend.contains("执行身份"))
    }
}
