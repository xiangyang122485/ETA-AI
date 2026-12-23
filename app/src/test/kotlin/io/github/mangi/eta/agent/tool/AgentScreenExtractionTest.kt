package io.github.mangi.eta.agent.tool

import android.graphics.Rect
import io.github.mangi.eta.agent.device.ShellDeviceController.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentScreenExtractionTest {
    @Test
    fun textModeKeepsVisibleTextOncePerNode() {
        val result = AgentScreenExtraction.extract(
            "text",
            listOf(
                node(0, "设置", rect = Rect(0, 0, 1080, 100)),
                node(1, "设置", desc = "设置", rect = Rect(0, 100, 1080, 200)),
                node(2, "", rect = Rect(0, 200, 1080, 300)),
            ),
        )

        val items = result.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("设置", items.getJSONObject(0).getString("text"))
        assertEquals(0, items.getJSONObject(0).getInt("index"))
        assertEquals(1, items.getJSONObject(1).getInt("index"))
        assertEquals(2, result.getInt("count"))
        assertFalse(result.getBoolean("truncated"))
    }

    @Test
    fun formModeNeverExposesPasswordValue() {
        val result = AgentScreenExtraction.extract(
            "form",
            listOf(
                node(4, "", editable = true, hint = "用户名", rect = Rect(0, 0, 500, 100)),
                node(5, "hunter2", editable = true, password = true, rect = Rect(0, 100, 500, 200)),
            ),
        )

        val items = result.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("用户名", items.getJSONObject(0).getString("hint"))
        val password = items.getJSONObject(1)
        assertTrue(password.getBoolean("secret"))
        assertTrue(password.getBoolean("filled"))
        assertFalse(password.has("value"))
        assertFalse(items.getJSONObject(0).has("value"))
    }

    @Test
    fun listModeMergesVerticallyOverlappingNodesIntoOneRow() {
        val result = AgentScreenExtraction.extract(
            "list",
            listOf(
                node(0, "", scrollable = true, rect = Rect(0, 0, 1080, 800)),
                node(1, "北京", rect = Rect(40, 10, 500, 80)),
                node(2, "晴 26°", rect = Rect(600, 20, 900, 90)),
                node(3, "上海", rect = Rect(40, 110, 500, 180)),
                node(4, "雨 22°", rect = Rect(600, 120, 900, 190)),
            ),
        )

        val items = result.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals(0, items.getJSONObject(0).getInt("container"))
        val firstRow = items.getJSONObject(0).getJSONArray("texts")
        assertEquals(2, firstRow.length())
        assertEquals("北京", firstRow.getString(0))
        assertEquals("晴 26°", firstRow.getString(1))
        assertEquals("上海", items.getJSONObject(1).getJSONArray("texts").getString(0))
    }

    private fun node(
        index: Int,
        text: String = "",
        desc: String = "",
        rect: Rect,
        scrollable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        hint: String = "",
    ): UiNode = UiNode(
        index = index,
        text = text,
        desc = desc,
        className = "android.widget.TextView",
        packageName = "app.test",
        viewId = "",
        bounds = rect,
        clickable = false,
        longClickable = false,
        scrollable = scrollable,
        focused = false,
        editable = editable,
        password = password,
        enabled = true,
        checked = null,
        selected = false,
        hint = hint,
    )
}
