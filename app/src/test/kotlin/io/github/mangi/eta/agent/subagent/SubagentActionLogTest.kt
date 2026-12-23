package io.github.mangi.eta.agent.subagent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentActionLogTest {
    @Test
    fun terminalStateKeepsObservationActivityAndFocusedNode() {
        val log = SubagentActionLog()
        log.record(
            "observe_screen",
            JSONObject()
                .put("ok", true)
                .put("observation_id", "obs-7")
                .put(
                    "focus",
                    JSONObject()
                        .put("package", "com.android.settings")
                        .put("component", "com.android.settings/.Settings"),
                )
                .put(
                    "ui_nodes",
                    JSONArray()
                        .put(JSONObject().put("index", 2).put("text", "搜索设置"))
                        .put(
                            JSONObject()
                                .put("index", 5)
                                .put("text", "WLAN")
                                .put("view_id", "search_input")
                                .put("focused", true),
                        ),
                )
                .toString(),
        )

        val result = JSONObject().also(log::putInto)
        val terminal = result.getJSONObject("terminal")
        assertEquals("obs-7", terminal.getString("observation_id"))
        assertEquals("com.android.settings", terminal.getString("package"))
        assertEquals("com.android.settings.Settings", terminal.getString("activity"))
        val focused = terminal.getJSONObject("focused_node")
        assertEquals(5, focused.getInt("index"))
        assertEquals("WLAN", focused.getString("text"))
        assertEquals("search_input", focused.getString("view_id"))
        assertEquals("observe_screen", result.getJSONArray("action_log").getJSONObject(0).getString("tool"))
    }

    @Test
    fun passwordFieldNeverLeaksItsTextIntoTheLog() {
        val log = SubagentActionLog()
        log.record(
            "type_text",
            JSONObject()
                .put("ok", true)
                .put("observation_id", "obs-8")
                .put(
                    "ui_nodes",
                    JSONArray().put(
                        JSONObject()
                            .put("index", 3)
                            .put("text", "hunter2")
                            .put("password", true)
                            .put("focused", true),
                    ),
                )
                .toString(),
        )

        val text = JSONObject().also(log::putInto).toString()
        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("\"password\":true"))
    }

    @Test
    fun failuresCarryTheCodeAndMessage() {
        val log = SubagentActionLog()
        log.record(
            "tap_element",
            JSONObject()
                .put("ok", false)
                .put("code", "STALE_OBSERVATION")
                .put("message", "观察已过期，请重新观察")
                .toString(),
        )

        val action = JSONObject().also(log::putInto).getJSONArray("action_log").getJSONObject(0)
        assertFalse(action.getBoolean("ok"))
        assertEquals("STALE_OBSERVATION: 观察已过期，请重新观察", action.getString("detail"))
    }

    @Test
    fun successfulActionsSummarizeTheOutcome() {
        val log = SubagentActionLog()
        log.record("tap_element", JSONObject().put("ok", true).put("change_verdict", "changed").toString())
        log.record("observe_screen", JSONObject().put("ok", true).put("shown_nodes", 12).toString())
        log.record("set_wheel", JSONObject().put("ok", true).put("reached", true).put("value", "2026").toString())

        val actions = JSONObject().also(log::putInto).getJSONArray("action_log")
        assertEquals("changed", actions.getJSONObject(0).getString("detail"))
        assertEquals("nodes=12", actions.getJSONObject(1).getString("detail"))
        assertEquals("value=2026", actions.getJSONObject(2).getString("detail"))
    }

    @Test
    fun logIsBoundedToTheMostRecentActions() {
        val log = SubagentActionLog(limit = 3)
        repeat(5) { index ->
            log.record("tap", JSONObject().put("ok", true).put("change_verdict", "v$index").toString())
        }

        val actions = JSONObject().also(log::putInto).getJSONArray("action_log")
        assertEquals(3, actions.length())
        assertEquals("v2", actions.getJSONObject(0).getString("detail"))
        assertEquals("v4", actions.getJSONObject(2).getString("detail"))
    }

    @Test
    fun plainTextResultsCountAsSuccess() {
        val log = SubagentActionLog()
        log.record("observe_screen", "not json")
        val action = JSONObject().also(log::putInto).getJSONArray("action_log").getJSONObject(0)
        assertTrue(action.getBoolean("ok"))
        assertFalse(action.has("detail"))
    }
}
