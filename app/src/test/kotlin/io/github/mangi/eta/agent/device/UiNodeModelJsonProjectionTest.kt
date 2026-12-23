package io.github.mangi.eta.agent.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiNodeModelJsonProjectionTest {
    @Test
    fun emptyContainersCollapseAndCountsStayHonest() {
        val projection = UiNodeModelJson.project(
            listOf(
                node(index = 0, className = "FrameLayout"),
                node(index = 1, text = "设置"),
                node(index = 2, className = "LinearLayout"),
                node(index = 3, clickable = true),
            ),
        )

        assertEquals(2, projection.nodes.length())
        assertEquals(1, projection.nodes.getJSONObject(0).getInt("index"))
        assertEquals(3, projection.nodes.getJSONObject(1).getInt("index"))
        assertEquals(4, projection.summary.getInt("native_nodes"))
        assertEquals(2, projection.summary.getInt("shown_nodes"))
        assertEquals(0, projection.summary.getInt("omitted_nodes"))
        assertEquals(2, projection.summary.getInt("collapsed_nodes"))
        assertFalse(projection.omitted)
    }

    @Test
    fun characterBudgetDropsWholeNodesAndReportsOmitted() {
        val nodes = (0 until 5).map { node(index = it, text = "节点$it".padEnd(200, 'x')) }
        val projection = UiNodeModelJson.project(nodes, budget = 600)

        assertEquals(5, projection.summary.getInt("native_nodes"))
        assertTrue(projection.summary.getInt("shown_nodes") in 1..2)
        assertEquals(
            projection.summary.getInt("native_nodes") - projection.summary.getInt("shown_nodes"),
            projection.summary.getInt("omitted_nodes"),
        )
        assertTrue(projection.omitted)
    }

    private fun node(
        index: Int,
        text: String = "",
        className: String = "TextView",
        clickable: Boolean = false,
    ): JSONObject = JSONObject()
        .put("index", index)
        .put("class", className)
        .put("center", JSONObject().put("x", 10).put("y", 10))
        .apply {
            if (text.isNotBlank()) put("text", text)
            if (clickable) put("clickable", true)
        }
}
