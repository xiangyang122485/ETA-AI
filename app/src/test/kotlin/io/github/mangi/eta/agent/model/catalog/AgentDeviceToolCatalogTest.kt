package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentDeviceToolCatalogTest {
    @Test
    fun riskGroupsExposeOnlyTheirOwnToolsAndSubActions() {
        val none = catalog(false, false, false)
        val direct = catalog(true, false, false)
        val reads = catalog(false, true, false)
        val actions = catalog(false, false, true)

        assertFalse("alarm" in none.toolNames())
        assertFalse("device_info" in none.toolNames())
        assertFalse("device_control" in none.toolNames())

        assertTrue("device_info" in direct.toolNames())
        assertTrue("device_control" in direct.toolNames())
        assertTrue("alarm" in direct.toolNames())
        assertEquals(setOf("create_alarm", "create_timer"), direct.enumValues("alarm", "action"))
        assertTrue("dismiss_alarm" in direct.toolNames())
        assertTrue("snooze_alarm" in direct.toolNames())
        assertTrue("app" in direct.enumValues("device_info", "target"))
        assertFalse("logcat" in direct.enumValues("device_info", "target"))
        assertFalse("setting" in direct.enumValues("device_info", "target"))
        assertFalse(direct.properties("device_info").has("scan_lines"))
        assertFalse(direct.properties("device_info").has("since"))
        assertFalse("personal_search" in direct.toolNames())
        assertFalse("read_credentials" in direct.toolNames())

        assertTrue("device_info" in reads.toolNames())
        assertEquals(setOf("setting", "logcat"), reads.enumValues("device_info", "target"))
        assertFalse(reads.properties("device_info").has("package_name"))
        assertTrue("logcat 的过滤/翻页参数不能被归并裁剪掉", reads.properties("device_info").has("offset_lines"))
        assertTrue("logcat 的统计参数不能被归并裁剪掉", reads.properties("device_info").has("stats"))
        assertTrue("personal_search" in reads.toolNames())
        assertTrue("personal_activity" in reads.toolNames())
        assertTrue("read_credentials" in reads.toolNames())
        assertTrue("scan_wifi" in reads.toolNames())
        assertTrue("read_personal_item" in reads.toolNames())
        assertTrue("summarize_bills" in reads.toolNames())
        assertEquals(setOf("list_calendars", "search", "read"), reads.enumValues("calendar", "action"))
        assertEquals(setOf("list_alarms", "list_timers"), reads.enumValues("alarm", "action"))
        assertEquals(setOf("search", "read"), reads.enumValues("note", "action"))
        assertEquals(setOf("sms_code", "wifi"), reads.enumValues("read_credentials", "kind"))
        assertEquals(
            setOf("app_usage", "recent_apps", "health", "location", "environment"),
            reads.enumValues("personal_activity", "kind"),
        )
        assertTrue(
            setOf(
                "notification_history", "active_notifications", "messages", "contacts",
                "clipboard_history", "system_memories", "saved_places", "personal_orders",
                "bills", "flights", "qq_chat_images", "wechat_chat_images",
            ).all { it in reads.enumValues("personal_search", "source") },
        )
        assertFalse("calendar_events" in reads.enumValues("personal_search", "source"))
        assertFalse("notes" in reads.enumValues("personal_search", "source"))
        assertFalse("read_image" in reads.toolNames())
        assertFalse("send_message" in reads.toolNames())
        assertFalse("personal_context" in reads.toolNames())
        assertFalse("device_control" in reads.toolNames())

        assertTrue("device_control" in actions.toolNames())
        assertEquals(
            setOf("sound_mode", "dnd", "hotspot", "switch", "setting", "app_state"),
            actions.enumValues("device_control", "action"),
        )
        assertEquals(
            setOf("create", "batch_create", "update", "delete"),
            actions.enumValues("calendar", "action"),
        )
        assertEquals(setOf("update_time", "set_enabled", "delete"), actions.enumValues("alarm", "action"))
        assertEquals(setOf("create", "delete"), actions.enumValues("note", "action"))
        assertTrue("connect_wifi" in actions.toolNames())
        assertTrue("forget_wifi" in actions.toolNames())
        assertTrue("send_sms" in actions.toolNames())
        assertFalse("send_message" in actions.toolNames())

        val all = catalog(true, true, true).toolNames()
        AgentConsolidatedTools.legacyToolNames.forEach { legacy ->
            assertFalse("遗留拆分子工具不应再出现在模型目录：$legacy", legacy in all)
        }
        assertFalse("search_coloros_notes" in all)
        assertFalse("search_coloros_memories" in all)
    }

    @Test
    fun pagedToolsDeclareTheCursorTheyHonor() {
        val tools = catalog(true, true, true)

        assertTrue("note 的 read/search 应声明 offset", "offset" in tools.parameterKeys("note"))
        assertTrue("note 的说明应讲清正文分页游标 content_next_offset", "content_next_offset" in tools.description("note"))
        val personal = tools.parameterKeys("personal_search")
        assertTrue("personal_search 应声明 offset", "offset" in personal)
        assertTrue("personal_search 应声明 sort", "sort" in personal)
        assertTrue("personal_search 的说明应讲清 next_offset", "next_offset" in tools.description("personal_search"))
        val info = tools.parameterKeys("device_info")
        assertTrue("device_info 的 top_memory/top_storage 应声明 offset", "offset" in info)
        assertTrue("device_info 的说明应讲清 next_offset", "next_offset" in tools.description("device_info"))
        val activity = tools.parameterKeys("personal_activity")
        assertTrue("personal_activity 的 app_usage/recent_apps 应声明 offset", "offset" in activity)
        assertTrue("personal_activity 的说明应讲清 next_offset", "next_offset" in tools.description("personal_activity"))
        val credentials = tools.parameterKeys("read_credentials")
        assertTrue("read_credentials 应声明 offset", "offset" in credentials)
        assertTrue("read_credentials 的说明应讲清 next_offset", "next_offset" in tools.description("read_credentials"))
        assertTrue("scan_wifi 的说明应讲清 next_offset", "next_offset" in tools.description("scan_wifi"))
    }

    @Test
    fun calendarSearchDescriptionTeachesTheTwoShapes() {
        val tools = catalog(true, true, true)
        val description = tools.description("calendar")

        listOf("result_shape", "instances", "event_definitions", "repeating", "dtstart_local", "begin_local")
            .forEach { assertTrue("说明里少了「$it」：$description", it in description) }
        assertTrue("要引导带窗口再查一次：$description", "search again with a window" in description)
        assertTrue("calendar 应声明 start_time/end_time", "start_time" in tools.parameterKeys("calendar") && "end_time" in tools.parameterKeys("calendar"))
        assertTrue("calendar 的 search 应声明 start_time/end_time", "search" in tools.enumValues("calendar", "action"))
    }

    /**
     * #147：这两条给的是"看着像时刻"的裸值，但都不是 epoch。
     *
     * `alarmtime` 是从当天 00:00 起的毫秒偏移，按时刻换算必然落在 1970 年；
     * 计时器那三列的单位这台机证不了（vivo 上整条 ColorOS 支路读不到），所以说明里不许它被当成时刻。
     */
    @Test
    fun alarmAndTimerDescriptionsSayWhichRawValuesAreNotMoments() {
        val tools = catalog(true, true, true)
        val alarms = tools.description("alarm")
        listOf("hour", "alarmtime", "since 00:00 that day", "not an epoch instant", "1970", "next_fire").forEach { phrase ->
            assertTrue("alarm 的说明里少了「$phrase」：$alarms", phrase in alarms)
        }
        listOf("millisecond durations", "alert_time", "not verified on real devices", "do not convert them as epoch times", "remain_time").forEach { phrase ->
            assertTrue("alarm 的说明里少了「$phrase」：$alarms", phrase in alarms)
        }
        assertTrue("alarm 的说明应讲清 next_offset", "next_offset" in alarms)
    }

    private fun catalog(
        direct: Boolean,
        reads: Boolean,
        actions: Boolean,
    ): JSONArray = JSONArray().also { tools ->
        AgentDeviceToolCatalog.appendTo(
            tools,
            directTools = direct,
            sensitiveReadTools = reads,
            sensitiveActionTools = actions,
        )
    }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private fun JSONArray.function(name: String): JSONObject? =
        (0 until length())
            .map { getJSONObject(it).getJSONObject("function") }
            .firstOrNull { it.getString("name") == name }

    private fun JSONArray.properties(name: String): JSONObject =
        requireNotNull(function(name)) { "目录里没有 $name" }
            .getJSONObject("parameters")
            .getJSONObject("properties")

    private fun JSONArray.parameterKeys(name: String): Set<String> =
        function(name)
            ?.optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.keys()
            ?.asSequence()
            ?.toSet()
            .orEmpty()

    private fun JSONArray.enumValues(name: String, property: String): Set<String> {
        val array = properties(name).getJSONObject(property).getJSONArray("enum")
        return (0 until array.length()).mapTo(linkedSetOf()) { array.getString(it) }
    }

    private fun JSONArray.description(name: String): String = function(name)?.optString("description").orEmpty()
}
