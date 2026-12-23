package io.github.mangi.eta.agent.tool

import android.graphics.Rect
import io.github.mangi.eta.agent.device.ShellDeviceController.ElementObservation
import io.github.mangi.eta.agent.device.ShellDeviceController.ElementSource
import io.github.mangi.eta.agent.device.ShellDeviceController.Observation
import io.github.mangi.eta.agent.device.ShellDeviceController.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentAfterActionSummaryTest {
    @Test
    fun unchangedScreenIsReportedSoTheModelDoesNotRepeatTheSameAction() {
        val before = observation("o1", "app.a", listOf(node(0, "搜索")))
        val summary = summarize(before, observation("o2", "app.a", listOf(node(0, "搜索"))))
        assertFalse(summary.getBoolean("screen_changed"))
        assertFalse(summary.getBoolean("package_changed"))
        assertEquals("o2", summary.getString("observation_id"))
    }

    @Test
    fun changedScreenCarriesCompactNodesAndPackageSwitch() {
        val before = observation("o1", "app.a", listOf(node(0, "搜索")))
        val after = observation("o2", "app.b", listOf(node(0, "结果", clickable = true)))
        val summary = summarize(before, after)
        assertTrue(summary.getBoolean("screen_changed"))
        assertTrue(summary.getBoolean("package_changed"))
        val compact = summary.getJSONArray("ui_nodes").getJSONObject(0)
        assertEquals("结果", compact.getString("text"))
        assertEquals("TextView", compact.getString("class"))
        assertTrue(compact.getBoolean("clickable"))
        // 默认值为 false 的字段不输出，节省 token。
        assertFalse(compact.has("editable"))
        assertFalse(compact.has("password"))
    }

    @Test
    fun toggleStateAndHintAreVisibleToTheModel() {
        val toggle = node(0, "蓝牙").copy(checked = false)
        val field = node(1, "").copy(editable = true, hint = "搜索联系人")
        val nodes = summarize(null, observation("o1", "app", listOf(toggle, field)))
            .getJSONArray("ui_nodes")
        assertFalse(nodes.getJSONObject(0).getBoolean("checked"))
        assertEquals("搜索联系人", nodes.getJSONObject(1).getString("hint"))
        assertFalse(nodes.getJSONObject(1).has("checked"))
    }

    @Test
    fun midBatchSummaryKeepsTheChangeVerdictButWithholdsNodes() {
        val before = observation("o1", "app.a", listOf(node(0, "搜索")))
        val after = observation("o2", "app.a", listOf(node(0, "结果", clickable = true)))
        val summary = AgentAfterActionSummary.build(before, after, includeNodes = false)
        assertTrue(summary.getBoolean("screen_changed"))
        assertEquals("o2", summary.getString("observation_id"))
        assertFalse(summary.has("ui_nodes"))
        assertTrue(summary.getString("note").contains("最后一条"))
    }

    @Test
    fun truncatedSnapshotWithIdenticalPrefixIsUnknownNotChanged() {
        val nodes = (0 until 40).map { node(it, "项$it") }
        val before = observation("o1", "app", nodes, maxNodes = 60)
        val after = observation("o2", "app", nodes.take(30), maxNodes = 30, truncated = true)
        val summary = AgentAfterActionSummary.build(before, after)
        assertEquals("unknown", summary.getString("change_verdict"))
        // 字段缺席就是"不知道"，不能被模型读成"没变化"。
        assertFalse(summary.has("screen_changed"))
        assertTrue(summary.getString("note").contains("截断"))
    }

    @Test
    fun truncationStillReportsAChangeSeenInTheVisiblePortion() {
        val nodes = (0 until 40).map { node(it, "项$it") }
        val changed = nodes.take(30).toMutableList().also { it[5] = node(5, "已变化") }
        val summary = AgentAfterActionSummary.build(
            observation("o1", "app", nodes, maxNodes = 60),
            observation("o2", "app", changed, maxNodes = 30, truncated = true),
        )
        assertEquals("changed", summary.getString("change_verdict"))
        assertTrue(summary.getBoolean("screen_changed"))
    }

    @Test
    fun missingBaselineIsUnknownInsteadOfClaimingAChange() {
        val summary = AgentAfterActionSummary.build(null, observation("o1", "app", listOf(node(0, "搜索"))))
        assertEquals("unknown", summary.getString("change_verdict"))
        assertFalse(summary.has("screen_changed"))
        assertTrue(summary.getString("note").contains("没有动作前"))
    }

    @Test
    fun textWriteIntoFieldThatHidesItsContentIsUnknown() {
        // 计算器显示框：树里始终是空串，写完与没写在节点上无法区分。
        val field = node(0, "").copy(editable = true)
        val summary = AgentAfterActionSummary.build(
            observation("o1", "app", listOf(field)),
            observation("o2", "app", listOf(field)),
            textWrite = true,
        )
        assertEquals("unknown", summary.getString("change_verdict"))
        assertFalse(summary.has("screen_changed"))
        assertTrue(summary.getString("note").contains("输入框"))
    }

    @Test
    fun textWriteComparisonIgnoresBlankFieldsWhenNothingWasTyped() {
        val field = node(0, "").copy(editable = true)
        val summary = AgentAfterActionSummary.build(
            observation("o1", "app", listOf(field)),
            observation("o2", "app", listOf(field)),
            textWrite = false,
        )
        assertEquals("same", summary.getString("change_verdict"))
    }

    @Test
    fun batchVerdictCountsAToggledSwitchAsAChange() {
        // 开关只翻 checked，文字一个字都不变；批量执行靠这一条判断「上一步到底生效没有」。
        val before = observation("o1", "app", listOf(node(0, "蓝牙").copy(checked = false)))
        val after = observation("o2", "app", listOf(node(0, "蓝牙").copy(checked = true)))
        assertEquals("changed", AgentAfterActionSummary.changeVerdict(before, after))
        assertEquals("same", AgentAfterActionSummary.changeVerdict(before, before))
    }

    @Test
    fun batchVerdictDoesNotTurnMissingEvidenceIntoNoChange() {
        val after = observation("o1", "app", listOf(node(0, "蓝牙")))
        assertEquals("unknown", AgentAfterActionSummary.changeVerdict(null, after))
        assertEquals("unknown", AgentAfterActionSummary.changeVerdict(after, null))
        val truncated = observation("o2", "app", after.nodes.take(1), maxNodes = 30, truncated = true)
        assertEquals("unknown", AgentAfterActionSummary.changeVerdict(after, truncated))
    }

    @Test
    fun projectionLimitsModelNodesButKeepsTheFullComparison() {
        val nodes = (0 until 3).map { node(it, "项$it") }
        val summary = AgentAfterActionSummary.build(
            observation("o1", "app", nodes),
            observation("o2", "app", nodes),
            nodeLimit = 2,
        )
        assertEquals("same", summary.getString("change_verdict"))
        assertEquals(2, summary.getJSONArray("ui_nodes").length())
        assertTrue(summary.getBoolean("ui_tree_truncated"))
    }

    @Test
    fun emptyTreeDoesNotClaimTheScreenIsUnchangedOrOfferActionableIndices() {
        val before = observation("o1", "app", emptyList())
        val summary = summarize(before, observation("o2", "app", emptyList()))

        assertEquals("empty", summary.getString("ui_tree_status"))
        assertTrue(summary.isNull("screen_changed"))
        assertFalse(summary.getString("note").contains("继续操作"))
        assertTrue(summary.getString("note").contains("截图"))
    }

    @Test
    fun failedObservationRetainsItsReasonAndDoesNotReusePreviousNodes() {
        val summary = AgentAfterActionSummary.build(
            before = observation("o1", "app", listOf(node(0, "旧节点"))),
            observation = Observation(
                content = JSONObject()
                    .put("ui_tree_status", "timeout")
                    .put("ui_tree_note", "节点查询超时；可请求截图确认当前界面")
                    .put("code", "OBSERVATION_FAILED")
                    .put("focus", JSONObject().put("source", "unavailable"))
                    .toString(),
                image = null,
                elementObservation = null,
                coordinateSpace = null,
            ),
        )

        assertEquals("timeout", summary.getString("ui_tree_status"))
        assertEquals("OBSERVATION_FAILED", summary.getString("code"))
        assertEquals("unavailable", summary.getJSONObject("focus").getString("source"))
        assertTrue(summary.isNull("observation_id"))
        assertTrue(summary.isNull("screen_changed"))
        assertEquals(0, summary.getJSONArray("ui_nodes").length())
        assertTrue(summary.getString("note").contains("超时"))
    }

    private fun summarize(before: ElementObservation?, after: ElementObservation) =
        AgentAfterActionSummary.build(before, Observation("{}", null, after, null))

    private fun observation(
        id: String,
        pkg: String,
        nodes: List<UiNode>,
        maxNodes: Int = 30,
        truncated: Boolean = false,
    ) = ElementObservation(
        id = id, source = ElementSource.ACCESSIBILITY, packageName = pkg, windowId = 1,
        nodes = nodes, maxNodes = maxNodes, truncated = truncated,
    )

    private fun node(index: Int, text: String, clickable: Boolean = false) = UiNode(
        index = index, text = text, desc = "", className = "android.widget.TextView", packageName = "app",
        viewId = "", bounds = Rect(0, 0, 100, 50), clickable = clickable, longClickable = false,
        scrollable = false, focused = false, editable = false, password = false, enabled = true,
    )
}
