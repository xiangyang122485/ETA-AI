package io.github.mangi.eta.ui.screens.tools

import io.github.mangi.eta.agent.display.VirtualScreenCapture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空屏的"同一眼"要不要写进界面状态。
 *
 * 空态下取帧循环每 250ms 确认一次；每次确认都写一遍状态，整页就跟着重组四遍，而画面一个字都没变。
 * 但这几种情况必须写：上一条还贴着一张图（要清掉）、换屏号（新屏的空态）、换原因（从"没屏"变"空屏"，
 * 提示语不一样）。写早了画面不更新，写多了白重组，两头都用断言钉住。
 */
class VirtualScreenViewerEmptyFrameTest {

    private fun frame(displayId: Int, error: String) =
        VirtualScreenCapture.Frame(displayId, null, error)

    @Test
    fun `the first empty confirmation must be written`() {
        // 上一条是"这一帧被限流"，不是空屏：提示语要变，必须写。
        assertFalse(
            repeatedEmptyFrame(
                frame(229, VirtualScreenCapture.ERROR_THROTTLED),
                frame(229, VirtualScreenCapture.ERROR_EMPTY),
            ),
        )
    }

    @Test
    fun `the very first frame has nothing to compare against`() {
        assertFalse(repeatedEmptyFrame(null, frame(229, VirtualScreenCapture.ERROR_EMPTY)))
    }

    @Test
    fun `confirming the same empty screen again writes nothing`() {
        assertTrue(
            repeatedEmptyFrame(
                frame(229, VirtualScreenCapture.ERROR_EMPTY),
                frame(229, VirtualScreenCapture.ERROR_EMPTY),
            ),
        )
    }

    @Test
    fun `a different display is a different empty screen`() {
        // 屏号换了就是另一块屏：旧屏的空态、旧屏的旧帧都不能留在界面上。
        assertFalse(
            repeatedEmptyFrame(
                frame(229, VirtualScreenCapture.ERROR_EMPTY),
                frame(232, VirtualScreenCapture.ERROR_EMPTY),
            ),
        )
    }
}
