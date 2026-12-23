package io.github.mangi.eta.agent.accessibility

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 几何兜底在快照层面的判据：唯一命中、有强身份不兜、截断图不兜；认回前还要复核框和可用状态。
 *
 * 这一档专门给设置页那种"整行可点、文字在子 View"的容器用：内容代次一变，语义身份给不出
 * "还是它"的证据，用户眼前那一行的位置和可点性却原样。判宽了会点到别的行，判窄了会白丢一轮。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityGeometryRelocationTest {
    @Test
    fun `unique unlabeled row relocates by geometry`() {
        val target = row(index = 28, bounds = Rect(0, 100, 1080, 180))
        val snapshot = snapshot(target, row(index = 29, bounds = Rect(0, 200, 1080, 280)))

        assertTrue(snapshot.canRelocateByGeometry(target))
    }

    @Test
    fun `duplicate geometry never relocates`() {
        val target = row(index = 28, bounds = Rect(0, 100, 1080, 180))
        val snapshot = snapshot(target, row(index = 29, bounds = Rect(0, 100, 1080, 180)))

        assertFalse(snapshot.canRelocateByGeometry(target))
    }

    @Test
    fun `strong identity is never relocated by geometry`() {
        val target = row(index = 28, bounds = Rect(0, 100, 1080, 180), text = "WLAN")
        val snapshot = snapshot(target, row(index = 29, bounds = Rect(0, 200, 1080, 280)))

        assertFalse(snapshot.canRelocateByGeometry(target))
    }

    @Test
    fun `truncated snapshot never relocates`() {
        val target = row(index = 28, bounds = Rect(0, 100, 1080, 180))

        assertFalse(snapshot(target, truncated = true).canRelocateByGeometry(target))
    }

    @Test
    fun `same geometry needs identical frame package class and actionable state`() {
        val target = row(index = 28, bounds = Rect(0, 100, 1080, 180))

        assertTrue(target.sameGeometry(node(bounds = Rect(0, 100, 1080, 180))))
        assertFalse(target.sameGeometry(node(packageName = "other.app")))
        assertFalse(target.sameGeometry(node(className = "android.widget.FrameLayout")))
        assertFalse(target.sameGeometry(node(bounds = Rect(0, 120, 1080, 200))))
        assertFalse(target.sameGeometry(node(visible = false)))
        assertFalse(target.sameGeometry(node(enabled = false)))
    }

    private fun row(
        index: Int,
        bounds: Rect,
        text: String = "",
    ): AgentAccessibilityService.IndexedNode {
        val boundNode = node(bounds = bounds)
        return AgentAccessibilityService.IndexedNode(
            index = index,
            node = boundNode,
            uniqueId = "",
            windowId = boundNode.windowId,
            text = text,
            desc = "",
            className = "android.widget.LinearLayout",
            packageName = "example.app",
            viewId = "example.app:id/row",
            bounds = bounds,
            clickable = true,
            longClickable = false,
            scrollable = false,
            focused = false,
            editable = false,
            password = false,
            enabled = true,
            checked = null,
            selected = false,
            hint = "",
            clickTarget = null,
            longClickTarget = null,
            scrollTarget = null,
        )
    }

    private fun snapshot(
        vararg nodes: AgentAccessibilityService.IndexedNode,
        truncated: Boolean = false,
    ): AgentAccessibilityService.NodeSnapshot = AgentAccessibilityService.NodeSnapshot(
        id = "test",
        serviceToken = 1L,
        packageName = "example.app",
        windowId = 0,
        displayId = 0,
        contentGeneration = 1L,
        capturedAtElapsedMs = 0L,
        truncated = truncated,
        indexedNodes = nodes.toList(),
    )

    @Suppress("DEPRECATION")
    private fun node(
        packageName: String = "example.app",
        className: String = "android.widget.LinearLayout",
        bounds: Rect = Rect(0, 100, 1080, 180),
        visible: Boolean = true,
        enabled: Boolean = true,
    ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        setPackageName(packageName)
        setClassName(className)
        setBoundsInScreen(bounds)
        isVisibleToUser = visible
        isEnabled = enabled
    }
}
