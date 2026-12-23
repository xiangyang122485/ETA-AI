package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 观看页那块面靠一条文本命令交给持有者：`surface <令牌>` 挂上，`surface` 收回。
 *
 * 这条判据错一次就是两种事故之一——把 `surfacexxx` 当成"挂面"，或者把一条不相干的命令
 * 当成"收回画面"，两种都会让画面落在用户没指望的地方，所以逐条钉住。
 */
class AdbDisplayHostSurfaceTest {

    @Test
    fun readsTheTokenOutOfASurfaceCommand() {
        assertEquals("abc123", AdbDisplayHost.surfaceTokenOf("surface abc123"))
        assertEquals("只看命令的第一个词", "abc123", AdbDisplayHost.surfaceTokenOf("surface abc123 extra"))
        assertEquals("首尾空白不算令牌的一部分", "abc123", AdbDisplayHost.surfaceTokenOf("surface  abc123 "))
    }

    @Test
    fun anEmptySurfaceCommandMeansGiveTheScreenBack() {
        assertEquals("", AdbDisplayHost.surfaceTokenOf("surface"))
        assertEquals("", AdbDisplayHost.surfaceTokenOf("surface "))
    }

    @Test
    fun otherCommandsAreNotSurfaceCommands() {
        assertNull(AdbDisplayHost.surfaceTokenOf("stop"))
        assertNull(AdbDisplayHost.surfaceTokenOf("hold 600"))
        assertNull("前缀相同不算：surfacexxx 是另一条命令", AdbDisplayHost.surfaceTokenOf("surfacexxx"))
        assertNull(AdbDisplayHost.surfaceTokenOf(""))
    }
}
