package io.github.mangi.eta.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolResultViewTest {
    @Test
    fun largeToolResultsReachTheModelUnchanged() {
        val content = "{\"ok\":true,\"log\":\"" + "x".repeat(300_000) + "\"}"
        val (model, _) = AgentToolResultView.decorate("read_file", content, null)
        // 与官方一致：包装层不按字符预算截断工具结果。
        assertEquals(content, model)
    }

    @Test
    fun existingCommandChannelWinsOverTheEnvelope() {
        val (model, display) = AgentToolResultView.decorate(
            "app_usage_summary",
            """{"ok":true,"items":[{"app_name":"微信","foreground_ms":1000}]}""",
            "adb shell am start -n com.example/.Main",
        )
        assertTrue(model.contains("\"ok\":true"))
        assertEquals("adb shell am start -n com.example/.Main", display)
        assertNull(AgentToolResultView.decode(display))
    }

    @Test
    fun usageSummaryDecodesIntoPrimaryAndSecondaryRows() {
        val content = """
            {"ok":true,"items":[
              {"app_name":"微信","foreground_ms":3900000,
               "last_used_at_local":"2026-11-10 18:30:15 +08:00"},
              {"package_name":"com.example.mail","foreground_ms":65000}
            ]}
        """.trimIndent()
        val (model, display) = AgentToolResultView.decorate("app_usage_summary", content, null)
        assertEquals(content, model)

        val view = AgentToolResultView.decode(display)!!
        assertEquals(2, view.rows.size)
        assertEquals("微信", view.rows[0].primary)
        assertEquals("1:05:00 · 2026-11-10 18:30", view.rows[0].secondary)
        assertEquals("com.example.mail", view.rows[1].primary)
        assertEquals("1:05", view.rows[1].secondary)
        assertEquals(content, view.resultData)
    }

    @Test
    fun recentActivityShowsTheShortActivityNameAndMinute() {
        val content = """
            {"ok":true,"items":[
              {"app_name":"设置","activity":"com.android.settings.SettingsActivity",
               "resumed_at_local":"2026-11-09 08:05:59 +08:00"}
            ]}
        """.trimIndent()
        val (_, display) = AgentToolResultView.decorate("recent_app_activity", content, null)
        val view = AgentToolResultView.decode(display)!!
        assertEquals("设置", view.rows[0].primary)
        assertEquals("SettingsActivity · 2026-11-09 08:05", view.rows[0].secondary)
    }

    @Test
    fun unexpectedShapesFallBackToPlainText() {
        val failed = AgentToolResultView.decorate(
            "app_usage_summary",
            """{"ok":false,"items":[{"app_name":"微信"}]}""",
            null,
        )
        assertNull(AgentToolResultView.decode(failed.second))

        val unknownTool = AgentToolResultView.decorate(
            "search_personal_orders",
            """{"ok":true,"items":[{"app_name":"微信"}]}""",
            null,
        )
        assertNull(AgentToolResultView.decode(unknownTool.second))

        val itemsWithoutNames = AgentToolResultView.decorate(
            "app_usage_summary",
            """{"ok":true,"items":[{"foreground_ms":1000}]}""",
            null,
        )
        assertNull(AgentToolResultView.decode(itemsWithoutNames.second))
    }

    @Test
    fun oversizedDisplayDataKeepsTheDeclarationOnly() {
        val padding = "b".repeat(AgentToolResultView.MAX_DISPLAY_DATA_CHARS)
        val content = """{"ok":true,"padding":"$padding","items":[{"app_name":"微信","foreground_ms":1000}]}"""
        val (_, display) = AgentToolResultView.decorate("app_usage_summary", content, null)
        val json = JSONObject(display!!)
        assertFalse(json.has("result_data"))
        val view = AgentToolResultView.decode(display)!!
        assertEquals("微信", view.rows[0].primary)
        assertNull(view.resultData)
    }
}
