package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.ToolRiskGroup
import io.github.mangi.eta.agent.tool.device.SystemStateControls
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/** 常用设备能力的结构化 schema；按风险组决定是否向模型公开。 */
internal object AgentDeviceToolCatalog {
    /**
     * 权限与能力快照留在核心目录里，不属于 `device` 组：目录收窄之后，模型更需要随时读到
     * "为什么某个工具不在目录里"（`unavailable_tools` 按原因码给出）。
     */
    fun appendCapabilityStatus(tools: JSONArray) {
        tools.put(
            emptyFunction(
                "capability_status",
                "Read which permissions and capabilities Eta currently holds. Read-only snapshot: it triggers no authorization and changes no settings. " +
                    "permission_health lists item, status (available/missing/warning/disabled) and detail for background run, boot autostart, overlay, app list access, LAN, health connect, notes, calendar, DND access, location, " +
                    "notification access, usage access, accessibility, Eta notifications and elevated identity (root or adb). " +
                    "adb and root report the real execution identity state (enabled, connected, status, principal); " +
                    "privileged_channel is none or adb. " +
                    "capabilities lists virtual_screen, lsposed, flashlight, hotspot, nfc, night_light, color_os. " +
                    "unavailable_tools groups tools absent from the catalog by reason code, e.g. ADB_IDENTITY_REQUIRED, " +
                    "HEALTH_CONNECT_PERMISSION_REQUIRED, NOTES_CLI_ACCESS_REQUIRED, ACCESSIBILITY_UNAVAILABLE, " +
                    "APP_USAGE_ACCESS_REQUIRED, NOTIFICATION_ACCESS_REQUIRED, LOCATION_PERMISSION_REQUIRED, " +
                    "CALENDAR_PERMISSION_REQUIRED, DEVICE_UNSUPPORTED, UNSUPPORTED_ON_DEVICE, VIRTUAL_SCREEN_OFF, " +
                    "LSPOSED_REQUIRED, VENDOR_API_ABSENT, CLOCK_NO_EXTERNAL_ACTION, NOTES_NO_DELETE_API, " +
                    "PERSONAL_DATA_PERMISSION_REQUIRED (no ADB and the contacts/SMS/call-log/media runtime permission is not granted). " +
                    "unavailable_tool_hints gives one sentence per reason code. " +
                    "VENDOR_API_ABSENT means this device has no such vendor data source (not a missing permission); " +
                    "CLOCK_NO_EXTERNAL_ACTION means the clock only accepts the standard SET_ALARM intent (create/disable/snooze); changing the time or deleting an alarm is protected by the clock app's signature permission and is not open to third-party apps or adb; " +
                    "NOTES_NO_DELETE_API means the user must delete the note manually. " +
                    "Trust this tool; do not run commands, read system properties or open settings pages to verify.",
            ),
        )
    }

    fun appendTo(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        appendConsolidatedTools(
            tools = tools,
            directTools = directTools,
            sensitiveReadTools = sensitiveReadTools,
            sensitiveActionTools = sensitiveActionTools,
        )
        if (directTools) appendLocalDirectTools(tools)
        if (sensitiveReadTools) {
            appendLocalSensitiveReadTools(tools)
            AgentPersonalSearchToolCatalog.appendTo(tools)
        }
        if (sensitiveActionTools) appendLocalSensitiveActionTools(tools)
    }

    /** 本地扩展的闹钟直达动作：上游归并表未收录，继续按旧风险组单独公开。 */
    private fun appendLocalDirectTools(tools: JSONArray) {
        tools
            .put(
                emptyFunction(
                    "dismiss_alarm",
                    "Dismiss the alarm ringing right now (standard action DISMISS_ALARM, handled by the system clock page); do not use the GUI. " +
                        "This device's clock implements it as delete-by-enabled-state: with a single enabled alarm it deletes that one (whether or not it is ringing); " +
                        "with several it only opens the clock page for the user to choose, since the parameters cannot say which one. " +
                        "ok=true only means the clock page accepted the request; check with list_alarms whether it still exists and tell the user honestly if it was deleted.",
                ),
            )
            .put(
                emptyFunction(
                    "snooze_alarm",
                    "Snooze the alarm ringing right now (standard action SNOOZE_ALARM, handled by the system clock page); do not use the GUI. " +
                        "The snooze duration comes from the clock app's own settings and is unreadable here; with no alarm ringing this has no effect.",
                ),
            )
    }

    /** 本地扩展的 Wi‑Fi 扫描：上游归并表未收录，仍作为敏感只读工具单独公开。 */
    private fun appendLocalSensitiveReadTools(tools: JSONArray) {
        tools
            .put(
                function(
                    "scan_wifi",
                    "Scan nearby Wi‑Fi networks; returns name, signal strength, band, security and whether saved. Read-only: it does not connect or change settings; fresh=false means the result may come from the previous scan. When the saved list is unreadable the saved field is omitted, which does not mean the network was never saved; WIFI_SCAN_UNRECOGNIZED means the system produced output we cannot parse, not that no networks are nearby. " +
                        "Results are sorted by signal strength descending, one page at a time: with has_more=true continue with offset=next_offset. Paging is based on this scan (pagination_consistency=live_scan); if pagination triggers another scan the two pages may come from different network batches; pass refresh=false for stable paging. Results are not written to the persistent session.",
                    properties(
                        "limit" to integer("Max returned, default 20", 1, 50),
                        "offset" to integer("Rows to skip after sorting by signal strength, for paging, default 0", 0, 10000),
                        "refresh" to boolean("Trigger a new scan, default true"),
                    ),
                ),
            )
    }

    /** 本地扩展的 Wi‑Fi 连接/删除与短信发送：上游归并表未收录，仍按敏感动作单独公开。 */
    private fun appendLocalSensitiveActionTools(tools: JSONArray) {
        tools
            .put(
                function(
                    "connect_wifi",
                    "Connect to the given Wi‑Fi and wait for confirmation. The password may only come from what the user explicitly provided or a saved password read via wifi_credentials; never guess. The password never enters the persistent session. Switching networks briefly drops the current connection.",
                    properties(
                        "ssid" to string("Exact Wi‑Fi name", 64),
                        "security" to enumString("Security type", "open", "owe", "wpa2", "wpa3", "wep"),
                        "password" to string("Network password; not needed for open/owe", 64),
                        "hidden" to boolean("Whether it is a hidden network, default false"),
                    ),
                    "ssid", "security",
                ),
            )
            .put(
                function(
                    "forget_wifi",
                    "Remove the given network from the system's saved Wi‑Fi and verify it is really gone. Deletion also disconnects that network; do not delete the network currently in use unless the user explicitly asks. WIFI_NETWORKS_UNREADABLE means the saved list was unreadable this time and nothing changed — not that the network is absent; WIFI_FORGET_UNCONFIRMED means the delete was submitted but the recheck was unreadable — not that it was deleted.",
                    properties("ssid" to string("Exact Wi‑Fi name", 64)),
                    "ssid",
                ),
            )
            .put(
                function(
                    "send_sms",
                    "Send one SMS directly. Use only when the user explicitly gives both recipient and text; sending is externally visible and cannot be undone. submitted only means it was handed to the system with no delivery receipt; do not send it again.",
                    properties(
                        "to" to string("Recipient phone number", 40),
                        "text" to string("Message text, up to 1000 chars", 1000),
                    ),
                    "to", "text",
                ),
            )
    }

    private fun appendConsolidatedTools(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        fun isRiskAllowed(group: ToolRiskGroup): Boolean = when (group) {
            ToolRiskGroup.DIRECT -> directTools
            ToolRiskGroup.SENSITIVE_READ -> sensitiveReadTools
            ToolRiskGroup.SENSITIVE_ACTION -> sensitiveActionTools
        }
        listOf(
            deviceInfoSchema(),
            deviceControlSchema(),
            calendarSchema(),
            alarmSchema(),
            noteSchema(),
            personalSearchSchema(),
            personalActivitySchema(),
            readCredentialsSchema(),
        ).forEach { schema ->
            AgentConsolidatedTools.filterTool(schema) { member ->
                isRiskAllowed(member.riskGroup)
            }?.let(tools::put)
        }
    }

    private fun deviceInfoSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_INFO.name,
        description = "Read device status, network, app details, hardware toggles, display/sound state, top memory/storage apps, Android Settings, or logcat. Select by target and pass only its parameters.",
        properties = properties(
            "target" to enumString(
                "Query target: status (battery/RAM/storage/OS); network (connectivity & Wi-Fi, no passwords); app (package version/permissions); " +
                    "flashlight; display (brightness/rotation/timeout); sound (volume/ringer/DND); switch (system toggle); " +
                    "hotspot; top_memory; top_storage; setting (Android Settings); logcat (system logs).",
                *AgentConsolidatedTools.DEVICE_INFO.selectors.toTypedArray(),
            ),
            "package_name" to string("Exact Android package name for target=app", 255),
            "permission_offset" to integer("Starting index of requested permissions for target=app (default 0)", 0, Int.MAX_VALUE),
            "permission_limit" to integer("Max permissions returned for target=app (default 100)", 1, 200),
            "switch_target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "System toggle to query for target=switch"),
            "limit" to integer("Max entries for target=top_memory/top_storage (default 10)", 1, 30),
            "namespace" to enumString("Settings namespace for target=setting", "system", "secure", "global"),
            "key" to string("Exact Settings key for target=setting", 200),
            "user_id" to userId(),
            "query" to string("Optional text filter for target=logcat", 200),
            "max_lines" to integer("Max matching lines for target=logcat (default 200; also char-capped)", 1, 500),
            "scan_lines" to integer("Max recent lines to scan for target=logcat (default 2000)", 1, 10_000),
            "pid" to integer("Filter by process PID for target=logcat", 1, Int.MAX_VALUE),
            "tag" to string("Exact logcat tag for target=logcat", 100)
                .put("pattern", "^[A-Za-z0-9_.-]{1,100}$"),
            "level" to enumString("Minimum log level for target=logcat (default V)", "V", "D", "I", "W", "E", "F"),
            "buffer" to enumString("Log buffer for target=logcat (default default)", "main", "system", "crash", "events", "radio", "all", "default"),
            "since" to string("Start time (ISO 8601 with offset) for target=logcat", 64),
        ),
        "target",
    )

    private fun deviceControlSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_CONTROL.name,
        description = "Control device volume, media, flashlight, brightness, screen timeout, ringer, DND, hotspot, system toggles, Android Settings, or app state (force_stop/freeze/unfreeze) directly without GUI. Check state before retrying on verified=false or unconfirmed.",
        properties = properties(
            "action" to enumString(
                "Control action: volume (stream+percent); media (media_action); flashlight (enabled); brightness (percent); " +
                    "screen_timeout (seconds); sound_mode (mode); dnd (mode); hotspot (enabled); switch (target+enabled); " +
                    "setting (namespace+key+value); app_state (package_name+app_action).",
                *AgentConsolidatedTools.DEVICE_CONTROL.selectors.toTypedArray(),
            ),
            "stream" to enumString("Volume stream for action=volume", "media", "alarm", "ring", "notification", "voice_call", "system"),
            "percent" to integer("Percentage 0–100 for action=volume/brightness", 0, 100),
            "media_action" to enumString("Media key action for action=media", "play", "pause", "play_pause", "next", "previous", "stop"),
            "enabled" to boolean("true to enable, false to disable for flashlight/hotspot/switch"),
            "seconds" to integer("Screen timeout in seconds for action=screen_timeout", 15, 1800),
            "mode" to string("sound_mode: normal/silent/vibrate; dnd: off/priority/alarms/silent", 32),
            "target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "System toggle target for action=switch"),
            "namespace" to enumString("Settings namespace for action=setting", "system", "secure", "global"),
            "key" to string("Exact Settings key for action=setting", 200),
            "value" to string("New value for action=setting", 2_000),
            "package_name" to string("Exact Android package name for action=app_state", 255),
            "app_action" to enumString("App state action for action=app_state", "force_stop", "freeze", "unfreeze"),
            "user_id" to userId(),
        ),
        "action",
    )

    private fun calendarSchema(): JSONObject {
        val batchItemSchema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                properties(
                    "title" to string("Event title", 200),
                    "start_time" to string("Start time (ISO 8601 with offset)", 64),
                    "end_time" to string("End time (ISO 8601 with offset)", 64),
                    "timezone" to string("IANA timezone, e.g. Asia/Shanghai", 80),
                    "all_day" to boolean("All-day event flag"),
                    "location" to string("Event location", 500),
                    "description" to string("Event notes", 8_000),
                    "reminder_minutes" to JSONObject()
                        .put("type", "array")
                        .put("items", integer("Reminder minutes before start", 0, 40_320))
                        .put("maxItems", 5)
                        .put("description", "Reminder lead times in minutes"),
                ),
            )
            .put("required", JSONArray(listOf("title", "start_time", "end_time")))
            .put("additionalProperties", false)
        return strictFunction(
            name = AgentConsolidatedTools.CALENDAR.name,
            description = "Manage local device calendar directly without GUI. Use real calendar_id/event_id returned by live calls (never index refs); query before retrying unconfirmed creates.",
            properties = properties(
                "action" to enumString(
                    "Action: list_calendars; search (requires both start_time and end_time, max 366 days); read (by event_id); " +
                        "create (all-day events use UTC midnight start and exclusive UTC midnight end); batch_create (up to 30); " +
                        "update (pass both start_time and end_time when changing time; non-recurring only); delete (pass scope=series for recurring).",
                    *AgentConsolidatedTools.CALENDAR.selectors.toTypedArray(),
                ),
                "calendar_id" to string("Writable calendar ID for create/batch_create (optional when only one exists)", 19),
                "event_id" to string("Live event ID for read/update/delete", 36),
                "title" to string("Event title (required for create)", 200),
                "start_time" to string("Start time (ISO 8601 with offset) for search/create/update", 64),
                "end_time" to string("End time (ISO 8601 with offset) for search/create/update", 64),
                "timezone" to string("IANA timezone, e.g. Asia/Shanghai", 80),
                "all_day" to boolean("All-day event flag"),
                "location" to string("Event location", 500),
                "description" to string("Event notes", 8_000),
                "reminder_minutes" to JSONObject()
                    .put("type", "array")
                    .put("items", integer("Reminder minutes before start", 0, 40_320))
                    .put("maxItems", 5)
                    .put("description", "Reminder lead times for create/update"),
                "events" to JSONObject()
                    .put("type", "array")
                    .put("minItems", 1)
                    .put("maxItems", 30)
                    .put("items", batchItemSchema)
                    .put("description", "Events list for batch_create (up to 30)"),
                "scope" to enumString("Deletion scope for delete (series required for recurring events)", "event", "series"),
                "query" to string("Optional keyword for search", 200),
                "limit" to integer("Max results for search", 1, 30),
                "offset" to integer("Pagination offset for search", 0, 10_000),
                "sort" to enumString("Sort order for search", "newest", "oldest"),
            ),
            "action",
        )
    }

    private fun alarmSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.ALARM.name,
        description = "Manage device alarms and timers directly without GUI. Call get_current_context first for relative times; fetch exact alarm_id via list_alarms before modifying or deleting.",
        properties = properties(
            "action" to enumString(
                "Action: list_alarms; list_timers; create_alarm (hour+minute); create_timer (duration_seconds); " +
                    "update_time (alarm_id+hour+minute); set_enabled (alarm_id+enabled); delete (alarm_id).",
                *AgentConsolidatedTools.ALARM.selectors.toTypedArray(),
            ),
            "alarm_id" to string("Live alarm ID for update_time/set_enabled/delete", 36),
            "hour" to integer("Local hour 0–23 (required for create_alarm/update_time; optional filter for list_alarms)", 0, 23),
            "minute" to integer("Minute 0–59 (required for create_alarm/update_time; optional filter for list_alarms)", 0, 59),
            "label" to string("Label for create_alarm/create_timer (max 100 chars)", 100),
            "repeat_days" to stringArray(
                "Repeat weekdays for create_alarm; omit for one-shot",
                "mon", "tue", "wed", "thu", "fri", "sat", "sun",
            ),
            "vibrate" to boolean("Vibrate for create_alarm (default true)"),
            "duration_seconds" to integer("Timer duration in seconds for create_timer (1–86400)", 1, 86_400),
            "enabled" to boolean("Target enabled state for set_enabled"),
            "enabled_only" to boolean("Return only enabled alarms for list_alarms (default true)"),
            "query" to string("Optional label filter for list_alarms", 200),
            "offset" to integer("Pagination offset for list_alarms", 0, 10_000),
            "limit" to integer("Max items for list_alarms/list_timers (default 20)", 1, 50),
        ),
        "action",
    )

    private fun noteSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.NOTE.name,
        description = "Manage ColorOS system notes. search prefers live storage and falls back to history index (pass current_only=true for live only). read/delete require raw note_id UUID (never index refs); delete moves to trash.",
        properties = properties(
            "action" to enumString(
                "Action: search; read (by note_id); create (content); delete (move to trash by note_id).",
                *AgentConsolidatedTools.NOTE.selectors.toTypedArray(),
            ),
            "note_id" to string("Raw note UUID for read/delete", 36),
            "title" to string("Optional note title for create", 200),
            "content" to string("Note body for create", 20_000),
            "query" to string("Optional keyword for search", 200),
            "start_time" to string("Inclusive start time (ISO 8601 with offset) for search", 64),
            "end_time" to string("Exclusive end time (ISO 8601 with offset) for search", 64),
            "limit" to integer("Max results for search", 1, 30),
            "offset" to integer("Pagination offset for search", 0, 10_000),
            "sort" to enumString("Sort order for search", "newest", "oldest"),
            "current_only" to boolean("Use live notes source only without index fallback"),
        ),
        "action",
    )

    private fun personalSearchSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_SEARCH.name,
        description = "Search personal data on the phone by source. For notifications, prefer notification_history (last 7 days including dismissed) over active_notifications (current status bar only). Index sources return refs readable via read_personal_item. Use memory_get for MEMORY.md, calendar/note for calendar and notes.",
        properties = properties(
            "source" to enumString(
                "Data source: notification_history (7d notifications); active_notifications (status bar); messages (SMS); contacts; call_history; " +
                    "media (gallery photos; match=content searches semantic index); audio; recordings; files (match=content searches content index); " +
                    "downloads; clipboard_history; qq_chat_images/wechat_chat_images; coloros_recordings/recording_summaries; " +
                    "system_memories (Breeno/system memories); saved_places; personal_orders (deliveries/tickets); bills; " +
                    "todos/calendar_todos; memory_collections; daily_events; flights/hotels/trains.",
                *AgentConsolidatedTools.PERSONAL_SEARCH.selectors.toTypedArray(),
            ),
            "query" to string("Optional keyword", 200),
            "package_name" to string("Optional exact package filter for notification_history/active_notifications", 255),
            "max_age_hours" to integer("Lookback window in hours for notification_history (default 24)", 1, 168),
            "start_time" to string("Inclusive start time (ISO 8601 with offset)", 64),
            "end_time" to string("Exclusive end time (ISO 8601 with offset)", 64),
            "limit" to integer("Max results", 1, 50),
            "offset" to integer("Pagination offset for indexed sources", 0, 10_000),
            "sort" to enumString("Sort order for indexed sources", "newest", "oldest"),
            "match" to enumString("For media/files: name matches current filenames; content searches indexed content", "name", "content"),
        ),
        "source",
    )

    private fun personalActivitySchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_ACTIVITY.name,
        description = "Read phone activity stats, health summary, last known location, or current device environment.",
        properties = properties(
            "kind" to enumString(
                "Kind: app_usage (foreground duration by app); recent_apps (chronological recent launches); " +
                    "health (steps/sleep/workouts/heart rate/weight/SpO2); location (last known system location, no GPS wake); " +
                    "environment (lock/DND/ringer/audio route/external display).",
                *AgentConsolidatedTools.PERSONAL_ACTIVITY.selectors.toTypedArray(),
            ),
            "max_age_hours" to integer("Lookback hours for app_usage/recent_apps (default 24)", 1, 168),
            "package_name" to string("Optional exact package filter for recent_apps", 255),
            "days" to integer("Recent days for health summary (default 7)", 1, 30),
            "limit" to integer("Max items for app_usage/recent_apps (default 20)", 1, 50),
        ),
        "kind",
    )

    private fun readCredentialsSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.READ_CREDENTIALS.name,
        description = "Read sensitive device credentials: recent 4–8 digit SMS verification codes (without full SMS body) or saved Wi-Fi SSIDs and passwords.",
        properties = properties(
            "kind" to enumString(
                "Kind: sms_code (recent SMS verification code); wifi (saved Wi-Fi credentials).",
                *AgentConsolidatedTools.READ_CREDENTIALS.selectors.toTypedArray(),
            ),
            "max_age_minutes" to integer("Lookback minutes for kind=sms_code (default 10)", 1, 1_440),
            "ssid" to string("Optional exact Wi-Fi SSID filter for kind=wifi", 128),
            "limit" to integer("Max entries for kind=wifi (default 20)", 1, 50),
        ),
        "kind",
    )

    private fun emptyFunction(name: String, description: String): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties())
                .put("required", JSONArray()),
        )

    private fun function(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .also { schema ->
                    if (required.isNotEmpty()) schema.put("required", JSONArray(required.toList()))
                },
        )

    private fun strictFunction(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false),
        )

    private fun properties(vararg entries: Pair<String, JSONObject>): JSONObject =
        JSONObject().also { target -> entries.forEach { (name, schema) -> target.put(name, schema) } }

    private fun string(description: String, maxLength: Int? = null): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("description", description)
            .also { schema -> maxLength?.let { schema.put("maxLength", it) } }

    private fun boolean(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun userId(): JSONObject =
        integer("Android user ID (default Eta's user; other users/work profiles return USER_SCOPE_UNSUPPORTED)", 0, Int.MAX_VALUE)

    private fun integer(description: String, minimum: Int, maximum: Int): JSONObject =
        JSONObject()
            .put("type", "integer")
            .put("minimum", minimum)
            .put("maximum", maximum)
            .put("description", description)

    private fun enumString(description: String, vararg values: String): JSONObject =
        string(description).put("enum", JSONArray(values.toList()))

    private fun stringArray(description: String, vararg values: String): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("items", enumString(description, *values))
            .put("uniqueItems", true)
            .put("maxItems", 7)
            .put("description", description)
}
