package io.github.mangi.eta.agent.tool

import android.graphics.Rect
import io.github.mangi.eta.agent.device.ShellDeviceController.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentStepTargetResolverTest {
    @Test
    fun exactTextBeatsAPartialMatch() {
        val match = AgentStepTargetResolver.resolve(
            listOf(node(0, text = "搜索历史"), node(1, text = "搜索")),
            "搜索",
        )
        assertEquals(1, (match as AgentStepTargetResolver.Match.Found).node.index)
    }

    @Test
    fun partialTextFindsTheOnlyCandidate() {
        val match = AgentStepTargetResolver.resolve(
            listOf(node(0, text = "取消"), node(1, text = "搜索联系人")),
            "联系人",
        )
        assertEquals(1, (match as AgentStepTargetResolver.Match.Found).node.index)
    }

    @Test
    fun twoDifferentPositionsAreAmbiguousInsteadOfGuessed() {
        val match = AgentStepTargetResolver.resolve(
            listOf(
                node(0, text = "确定", top = 0),
                node(1, text = "确定", top = 200),
            ),
            "确定",
        )
        val ambiguous = match as AgentStepTargetResolver.Match.Ambiguous
        assertEquals(2, ambiguous.candidates.size)
        assertEquals(listOf(0, 1), ambiguous.candidates.map { it.index })
    }

    @Test
    fun textInsideItsRowCollapsesToOneTarget() {
        // 同一个落点：文字节点与包住它的容器是同一个目标，不能算歧义。
        val match = AgentStepTargetResolver.resolve(
            listOf(node(0, text = "设置"), node(1, text = "设置")),
            "设置",
        )
        assertTrue(match is AgentStepTargetResolver.Match.Found)
    }

    @Test
    fun disabledPasswordAndZeroSizeNodesAreSkipped() {
        val nodes = listOf(
            node(0, text = "登录", enabled = false),
            node(1, text = "登录", password = true),
            node(2, text = "登录", width = 0),
        )
        assertTrue(AgentStepTargetResolver.resolve(nodes, "登录") is AgentStepTargetResolver.Match.NotFound)
    }

    @Test
    fun actionPreferenceBreaksTiesBetweenNeighbours() {
        // 两处同名、都不「可点」：点击偏好分不出胜负就报歧义，输入偏好则落到输入框上。
        val nodes = listOf(
            node(0, text = "名字", top = 0),
            node(1, text = "名字", top = 200, editable = true),
        )
        assertTrue(
            AgentStepTargetResolver.resolve(nodes, "名字", AgentStepTargetResolver.Preference.CLICK)
                is AgentStepTargetResolver.Match.Ambiguous,
        )
        assertEquals(
            1,
            (AgentStepTargetResolver.resolve(nodes, "名字", AgentStepTargetResolver.Preference.EDIT)
                as AgentStepTargetResolver.Match.Found).node.index,
        )
    }

    @Test
    fun inputHintIsEnoughToFindAnEmptyField() {
        val match = AgentStepTargetResolver.resolve(
            listOf(node(0, text = "取消"), node(1, hint = "搜索联系人", editable = true, top = 200)),
            "搜索联系人",
            AgentStepTargetResolver.Preference.EDIT,
        )
        assertEquals(1, (match as AgentStepTargetResolver.Match.Found).node.index)
    }

    @Test
    fun blankQueryAndMissingTextAreNotFound() {
        val nodes = listOf(node(0, text = "确定"))
        assertTrue(AgentStepTargetResolver.resolve(nodes, "  ") is AgentStepTargetResolver.Match.NotFound)
        assertTrue(AgentStepTargetResolver.resolve(nodes, "取消") is AgentStepTargetResolver.Match.NotFound)
    }

    @Test
    fun labelFallsBackFromTextToDescriptionToHint() {
        assertEquals("确定", AgentStepTargetResolver.labelOf(node(0, text = "确定")))
        assertEquals("关闭", AgentStepTargetResolver.labelOf(node(0, desc = "关闭")))
        assertEquals("搜索", AgentStepTargetResolver.labelOf(node(0, hint = "搜索")))
    }

    private fun node(
        index: Int,
        text: String = "",
        desc: String = "",
        hint: String = "",
        top: Int = 0,
        width: Int = 100,
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        enabled: Boolean = true,
    ) = UiNode(
        index = index, text = text, desc = desc, className = "android.widget.TextView", packageName = "app",
        viewId = "", bounds = Rect(0, top, width, top + 50), clickable = clickable, longClickable = false,
        scrollable = false, focused = false, editable = editable, password = password, enabled = enabled,
        hint = hint,
    )
}
